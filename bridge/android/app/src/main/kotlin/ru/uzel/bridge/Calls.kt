package ru.uzel.bridge

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.provider.CallLog
import android.provider.MediaStore
import android.util.Log
import ru.uzel.bridge.core.CallJournal
import ru.uzel.bridge.core.CallLedger
import ru.uzel.bridge.core.CallLogEntry
import ru.uzel.bridge.core.CallSendResult
import ru.uzel.bridge.core.CallType
import ru.uzel.bridge.core.CoreClient
import ru.uzel.bridge.core.CoreRoute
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
 * Запускается службой раз в минуту и при открытии приложения; два прохода
 * одновременно не идут.
 */
object CallsSync {

    private const val TAG = "UzelCalls"
    private const val DAY_MS = 24 * 3_600_000L

    /** Помнит размеры файлов между проходами — «дописан ли файл». */
    private val tracker = StabilityTracker()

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

    /** Один проход. Сеть — значит, только не на главном потоке. */
    @Synchronized
    fun runOnce(context: Context) {
        val prefs = Prefs(context)
        if (!prefs.callsEnabled || missing(context).isNotEmpty()) return
        val now = System.currentTimeMillis()
        val since = sinceMs(prefs)
        val journal = journal(context)
        try {
            val recordings = readRecordings(context, prefs.callsFolder, since - DAY_MS)
            val log = readCallLog(context, since - DAY_MS)
            val plan = planCalls(recordings, since, journal, tracker, log, now)
            // Карточка звонка в «Дне» — с момента, как запись дописана, ещё до доставки (D2).
            ledger(context).record(plan.found.map { it.meta to it.recording.fileName })
            // Сколько из «ждущих» за проход ушло: отправлено или перешло в ошибки.
            var left = 0
            if (plan.ready.isNotEmpty()) {
                val client = CoreClient(
                    prefs.coreUrl, prefs.uid, token = prefs.apiToken,
                    // Запись звонка — не фрагмент в 5 с: читать ответ дольше.
                    readTimeoutMs = 60_000,
                    route = CoreRoute.shared(prefs.coreUrl, prefs.coreUrlRemote),
                )
                for (up in plan.ready) {
                    val uri = ContentUris.withAppendedId(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, up.recording.key.toLong())
                    val result = client.sendCall(up.meta, up.recording.size) {
                        context.contentResolver.openInputStream(uri) ?: throw java.io.FileNotFoundException(uri.toString())
                    }
                    if (!journal.hasError(up.meta.callId)) left++
                    when {
                        result.done -> {
                            journal.markSent(
                                up.meta.callId, up.recording.fileName,
                                if (result == CallSendResult.MUTED) CallJournal.MUTED else CallJournal.SENT,
                            )
                        }
                        else -> journal.markFailed(up.meta.callId, up.recording.fileName, result.name, permanent = !result.retry)
                    }
                    // Ядро недоступно — остальные подождут следующего прохода.
                    if (result == CallSendResult.FAILED) break
                }
            }
            val counts = journal.counts()
            prefs.callsSent = counts.sent
            prefs.callsErrors = counts.errors
            prefs.callsWaiting = (plan.waiting - left).coerceAtLeast(0)
            prefs.callsCheckedAt = now
        } catch (e: Exception) {
            // SecurityException (отозвали разрешение), сбой провайдера — до следующего прохода.
            Log.w(TAG, "проход синхронизации звонков: $e")
        }
    }

    /**
     * Аудио из MediaStore, чей путь содержит [folder], добавленное не раньше [fromMs].
     * Размер — настоящий, из дескриптора: столбец SIZE у растущего файла может отставать.
     */
    fun readRecordings(context: Context, folder: String, fromMs: Long): List<Recording> {
        val pathColumn = if (Build.VERSION.SDK_INT >= 29) MediaStore.MediaColumns.RELATIVE_PATH else MediaStore.MediaColumns.DATA
        val projection = arrayOf(
            MediaStore.MediaColumns._ID,
            MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.DATE_ADDED,
            pathColumn,
        )
        val like = "%" + folder.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%"
        val out = ArrayList<Recording>()
        context.contentResolver.query(
            MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
            projection,
            "$pathColumn LIKE ? ESCAPE '\\' AND ${MediaStore.MediaColumns.DATE_ADDED} >= ?",
            arrayOf(like, (fromMs / 1000).toString()),
            "${MediaStore.MediaColumns.DATE_ADDED} ASC",
        )?.use { c ->
            while (c.moveToNext()) {
                val id = c.getLong(0)
                val name = c.getString(1) ?: continue
                val uri = ContentUris.withAppendedId(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, id)
                val size = try {
                    context.contentResolver.openFileDescriptor(uri, "r")?.use { it.statSize } ?: continue
                } catch (e: Exception) {
                    continue
                }
                if (size <= 0) continue
                out.add(Recording(id.toString(), name, size, c.getLong(2) * 1000))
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
