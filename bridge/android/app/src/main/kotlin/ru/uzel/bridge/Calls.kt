package ru.uzel.bridge

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.provider.CallLog
import android.provider.MediaStore
import android.util.Log
import ru.uzel.bridge.core.CallMedia
import ru.uzel.bridge.core.CallMediaIndex
import ru.uzel.bridge.core.normalCallFolder
import ru.uzel.bridge.core.CallJournal
import ru.uzel.bridge.core.CallLedger
import ru.uzel.bridge.core.CallLogEntry
import ru.uzel.bridge.core.CallSendResult
import ru.uzel.bridge.core.CallType
import ru.uzel.bridge.core.Recording
import ru.uzel.bridge.core.StabilityTracker
import ru.uzel.bridge.core.planCalls
import java.io.File
import java.time.ZoneId

/**
 * Записи звонков → ядро (ТЗ 16.11.2026, пакет Т, пункт 1). Здесь только
 * Android: MediaStore, журнал вызовов, разрешения. Что и когда отправлять,
 * решает `planCalls` из `:core`.
 *
 * Запускается при изменении файлов, по резервному таймеру или из приложения.
 * Два прохода одновременно не идут.
 */
object CallsSync {

    private const val TAG = "UzelCalls"
    private const val DAY_MS = 24 * 3_600_000L

    /** Помнит размеры файлов между проходами — «дописан ли файл». */
    private val tracker = StabilityTracker()
    private val index = CallMediaIndex()

    /** Аудио других приложений и журнал вызовов. Спрашиваются только при включении функции. */
    fun permissions(): List<String> = buildList {
        add(if (Build.VERSION.SDK_INT >= 33) Manifest.permission.READ_MEDIA_AUDIO else Manifest.permission.READ_EXTERNAL_STORAGE)
        add(Manifest.permission.READ_CALL_LOG)
    }

    fun missing(context: Context): List<String> =
        permissions().filter { context.checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }

    fun canReadCallLog(context: Context): Boolean =
        context.checkSelfPermission(Manifest.permission.READ_CALL_LOG) == PackageManager.PERMISSION_GRANTED

    fun journal(context: Context) = CallJournal(File(context.filesDir, "calls-journal.json"))

    /** Найденные дописанные звонки — для карточек в «Дне» (1.3.0). */
    fun ledger(context: Context) = CallLedger(File(context.filesDir, "calls-ledger.json"))

    /** С какого момента брать записи: начало дня включения (и ещё 7 дней до него). */
    fun sinceMs(prefs: Prefs, zone: ZoneId = ZoneId.systemDefault()): Long {
        val enabledAt = prefs.callsEnabledAt.takeIf { it > 0 } ?: System.currentTimeMillis()
        var day = java.time.Instant.ofEpochMilli(enabledAt).atZone(zone).toLocalDate()
        if (prefs.callsRange == 1) day = day.minusDays(7)
        return day.atStartOfDay(zone).toInstant().toEpochMilli()
    }

    /** Возвращает true только когда нужно повторно проверить, что диктофон закончил запись. */
    @Synchronized
    fun runOnce(context: Context, active: () -> Boolean = { true }): Boolean {
        val prefs = Prefs(context)
        if (!active() || !prefs.callsEnabled || prefs.coreUrl.isBlank() || missing(context).isNotEmpty()) return false
        val folder = normalCallFolder(prefs.callsFolder) ?: return false
        val enabledAt = prefs.callsEnabledAt
        val range = prefs.callsRange
        val address = prefs.coreUrl
        val alternate = prefs.coreUrlRemote
        val uid = prefs.uid
        val token = prefs.apiToken
        fun current() = active() && prefs.callsEnabled && prefs.callsEnabledAt == enabledAt &&
            prefs.callsRange == range && normalCallFolder(prefs.callsFolder) == folder &&
            prefs.coreUrl == address && prefs.uid == uid && prefs.apiToken == token &&
            prefs.coreUrlRemote == alternate

        try {
            val since = sinceMs(prefs)
            val journal = journal(context)
            val recordings = readRecordings(context, folder, since - DAY_MS, journal, ::current)
            if (!current()) return false
            // Старые подтверждённые файлы не требуют нового запроса журнала вызовов.
            val log = if (recordings.isEmpty()) emptyList() else readCallLog(context, since - DAY_MS)
            val now = System.currentTimeMillis()
            val plan = planCalls(recordings, since, journal, tracker, log, now)
            var recheck = plan.recheck
            var left = 0
            if (plan.ready.isNotEmpty()) {
                val client = prefs.uploadClient(readTimeoutMs = 60_000)
                for (up in plan.ready) {
                    if (!current() || missing(context).isNotEmpty()) break
                    val uri = ContentUris.withAppendedId(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, up.recording.key.toLong())
                    // За время отправки предыдущих записей этот файл мог измениться.
                    if (actualSize(context, uri) != up.recording.size) {
                        tracker.forget(up.recording.key)
                        recheck = true
                        continue
                    }
                    val result = client.sendCall(up.meta, up.recording.size) {
                        if (!current()) throw java.io.IOException("Синхронизация остановлена")
                        context.contentResolver.openInputStream(uri) ?: throw java.io.FileNotFoundException()
                    }
                    if (!journal.hasError(up.meta.callId)) left++
                    when {
                        result.done -> {
                            journal.markSent(
                                up.meta.callId, up.recording.fileName,
                                if (result == CallSendResult.MUTED) CallJournal.MUTED else CallJournal.SENT,
                            )
                            tracker.forget(up.recording.key)
                        }
                        else -> journal.markFailed(up.meta.callId, up.recording.fileName, result.name, permanent = !result.retry)
                    }
                    if (result == CallSendResult.FAILED) break
                }
            }
            // При 204 ни имени, ни номера, ни карточки в «Дне». Чистим и старые карточки.
            val hidden = journal.mutedIds()
            val counts = journal.counts()
            ledger(context).record(plan.found.map { it.meta to it.recording.fileName }, hidden)
            if (!current()) return false
            prefs.setCallCounts(counts.sent - hidden.size, (plan.waiting - left).coerceAtLeast(0), counts.errors, now)
            return recheck
        } catch (e: Exception) {
            // В исключении провайдера может оказаться имя файла.
            Log.w(TAG, "Проход синхронизации звонков отложен: " + e.javaClass.simpleName)
            return false
        }
    }

    private fun actualSize(context: Context, uri: android.net.Uri): Long? = try {
        context.contentResolver.openFileDescriptor(uri, "r")?.use { it.statSize }
    } catch (_: Exception) {
        null
    }

    /** Метаданные MediaStore нужны для отбора. Для нового звука проверяем размер по дескриптору. */
    private fun readRecordings(
        context: Context, folder: String, fromMs: Long, journal: CallJournal, active: () -> Boolean,
    ): List<Recording> {
        val pathColumn = if (Build.VERSION.SDK_INT >= 29) MediaStore.MediaColumns.RELATIVE_PATH else MediaStore.MediaColumns.DATA
        val projection = buildList {
            add(MediaStore.MediaColumns._ID)
            add(MediaStore.MediaColumns.DISPLAY_NAME)
            add(MediaStore.MediaColumns.DATE_ADDED)
            add(pathColumn)
            add(MediaStore.MediaColumns.SIZE)
            add(MediaStore.MediaColumns.DATE_MODIFIED)
            if (Build.VERSION.SDK_INT >= 29) add(MediaStore.MediaColumns.IS_PENDING)
        }.toTypedArray()
        val like = "%" + folder.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%"
        val out = ArrayList<Recording>()
        context.contentResolver.query(
            MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, projection,
            "$pathColumn LIKE ? ESCAPE '\\' AND ${MediaStore.MediaColumns.DATE_ADDED} >= ?",
            arrayOf(like, (fromMs / 1000).toString()),
            "${MediaStore.MediaColumns.DATE_ADDED} ASC",
        )?.use { c ->
            while (c.moveToNext()) {
                val id = c.getLong(0)
                val name = c.getString(1) ?: continue
                val path = c.getString(3) ?: continue
                val directory = if (Build.VERSION.SDK_INT >= 29) path else path.substringBeforeLast('/', "")
                val media = CallMedia(
                    id.toString(), directory, name, c.getLong(4), c.getLong(2) * 1000, c.getLong(5) * 1000,
                    Build.VERSION.SDK_INT >= 29 && c.getInt(6) != 0,
                )
                val recording = index.inspect(media, folder, fromMs, journal) {
                    if (active()) actualSize(context, ContentUris.withAppendedId(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, id))
                    else null
                }
                if (recording != null) out.add(recording)
            }
        }
        return out
    }

    /** Журнал вызовов с [fromMs], от старых к новым. Без разрешения — пусто. */
    fun readCallLog(context: Context, fromMs: Long): List<CallLogEntry> {
        if (!canReadCallLog(context)) return emptyList()
        val out = ArrayList<CallLogEntry>()
        try {
            context.contentResolver.query(
                CallLog.Calls.CONTENT_URI,
                arrayOf(CallLog.Calls.NUMBER, CallLog.Calls.CACHED_NAME, CallLog.Calls.TYPE, CallLog.Calls.DATE, CallLog.Calls.DURATION),
                "${CallLog.Calls.DATE} >= ?",
                arrayOf(fromMs.toString()),
                "${CallLog.Calls.DATE} ASC",
            )?.use { c ->
                while (c.moveToNext()) {
                    out.add(
                        CallLogEntry(
                            number = c.getString(0),
                            name = c.getString(1)?.takeIf { it.isNotBlank() },
                            type = CallType.fromAndroid(c.getInt(2)),
                            dateMs = c.getLong(3),
                            durationS = c.getLong(4),
                        ),
                    )
                }
            }
        } catch (e: SecurityException) {
            return emptyList()
        }
        return out
    }
}
