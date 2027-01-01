package ru.uzel.bridge.core

import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.ResolverStyle

/*
 * Синхронизация записей звонков (ТЗ 16.11.2026, пакет Т, пункт 1): чистая
 * логика без Android. Сам MediaStore и CallLog читает `:app` и отдаёт сюда
 * готовые списки.
 *
 * Системный диктофон пишет `<метка>-<ггММддЧЧмм>.<ext>`: метка — имя контакта
 * или номер (с пробелами, скобками, дефисами, кириллицей), суффикс — начало
 * звонка по часам телефона с точностью до минуты.
 */

/** Доставленные звонки старше этого в карточки «Дня» не попадают (как и в [CallLedger]). */
internal const val FOUND_WINDOW_MS = 14L * 24 * 3_600_000

/** Расширения, которые принимает `POST /ingest/call`. */
val CALL_EXTS = setOf("mp3", "m4a", "aac", "amr", "wav", "ogg", "opus")

data class RecordingName(val label: String, val startedAtMs: Long, val ext: String)

// Метка жадная: дефисы внутри неё («+7999000-11-22») остаются метке, суффикс — последние 10 цифр.
private val NAME_RE = Regex("^(.+)-(\\d{10})\\.([A-Za-z0-9]+)$")

// uuuu, а не yyyy: строгий разбор без эры. Год в имени двузначный — 20xx.
private val STAMP = DateTimeFormatter.ofPattern("uuuuMMddHHmm").withResolverStyle(ResolverStyle.STRICT)

/** Разбор имени записи; `null` — имя не по образцу или расширение не из контракта. */
fun parseRecordingName(fileName: String, zone: ZoneId = ZoneId.systemDefault()): RecordingName? {
    val m = NAME_RE.matchEntire(fileName.trim()) ?: return null
    val label = m.groupValues[1].trim()
    val ext = m.groupValues[3].lowercase()
    if (label.isEmpty() || ext !in CALL_EXTS) return null
    val local = try {
        LocalDateTime.parse("20" + m.groupValues[2], STAMP)
    } catch (e: Exception) {
        return null
    }
    return RecordingName(label, local.atZone(zone).toInstant().toEpochMilli(), ext)
}

/** Устойчивый `call_id`: первые 20 hex-символов SHA-1 от `имя файла|размер`. */
fun callId(fileName: String, size: Long): String {
    val digest = MessageDigest.getInstance("SHA-1").digest("$fileName|$size".toByteArray(Charsets.UTF_8))
    return digest.joinToString("") { "%02x".format(it) }.take(20)
}

/** Тип звонка из `CallLog.Calls.TYPE`. */
enum class CallType(val direction: String) {
    INCOMING("in"),
    OUTGOING("out"),
    MISSED("in"),
    REJECTED("in"),
    BLOCKED("in"),
    VOICEMAIL("in"),
    OTHER("unknown");

    /** У звонка мог быть разговор, а значит, и запись. */
    val talked: Boolean get() = this == INCOMING || this == OUTGOING

    companion object {
        // Значения констант CallLog.Calls.*_TYPE — без android.* в :core.
        fun fromAndroid(type: Int): CallType = when (type) {
            1, 7 -> INCOMING // 7 — ANSWERED_EXTERNALLY: принят на другом устройстве
            2 -> OUTGOING
            3 -> MISSED
            4 -> VOICEMAIL
            5 -> REJECTED
            6 -> BLOCKED
            else -> OTHER
        }
    }
}

/** Строка журнала вызовов. */
data class CallLogEntry(
    val number: String?,
    /** Имя контакта, как его закэшировал журнал; `null` — номера нет в контактах. */
    val name: String?,
    val type: CallType,
    /** Начало звонка, мс эпохи. */
    val dateMs: Long,
    val durationS: Long,
)

/** Цифры номера; для длинных — последние десять (без кода страны и «8»/«+7»). */
internal fun numberKey(s: String?): String? {
    val digits = s?.filter { it.isDigit() } ?: return null
    if (digits.isEmpty()) return null
    return if (digits.length >= 10) digits.takeLast(10) else digits
}

fun sameNumber(a: String?, b: String?): Boolean {
    val ka = numberKey(a) ?: return false
    return ka == numberKey(b)
}

/** Метка похожа на номер: только цифры, `+`, пробелы, скобки и дефисы. */
internal fun looksLikeNumber(label: String): Boolean =
    label.any { it.isDigit() } && label.all { it.isDigit() || it in "+-() " }

/**
 * Звонок из журнала, которому принадлежит запись: ближайший по началу в
 * пределах [toleranceMs]. Пропущенные и отклонённые не берём — записи у них
 * нет, а по времени они могут оказаться ближе настоящего. Если кандидатов
 * несколько, сначала смотрим на совпавших с меткой (имя или номер).
 */
fun matchCallLog(startedAtMs: Long, label: String?, log: List<CallLogEntry>, toleranceMs: Long = 180_000): CallLogEntry? {
    val near = log.filter { it.type.talked && kotlin.math.abs(it.dateMs - startedAtMs) <= toleranceMs }
    if (near.isEmpty()) return null
    if (label != null && looksLikeNumber(label)) {
        // Явный другой номер — это другой человек, даже в ту же минуту.
        return near.filter { sameNumber(it.number, label) }.minByOrNull { kotlin.math.abs(it.dateMs - startedAtMs) }
    }
    val byLabel = if (label == null) emptyList() else near.filter {
        it.name != null && it.name.trim().equals(label, ignoreCase = true)
    }
    return byLabel.ifEmpty { near }.minByOrNull { kotlin.math.abs(it.dateMs - startedAtMs) }
}

/**
 * «Файл дописан»: размер не менялся не меньше [quietMs]. Диктофон пишет запись
 * всё время разговора; отправить недописанную — получить в ядре обрывок под
 * чужим `call_id` (он зависит от размера). Память — только в процессе: после
 * перезапуска файл просто будет замечен ещё раз.
 */
class StabilityTracker(private val quietMs: Long = CallScanSchedule.STABLE_MS) {
    private data class Seen(val size: Long, val since: Long, val modifiedAtMs: Long)

    private val seen = HashMap<String, Seen>()

    @Synchronized
    fun forget(key: String) { seen.remove(key) }

    @Synchronized
    fun observe(key: String, size: Long, now: Long, modifiedAtMs: Long = 0): Boolean {
        val prev = seen[key]
        if (prev == null || prev.size != size || prev.modifiedAtMs != modifiedAtMs || now < prev.since) {
            seen[key] = Seen(size, now, modifiedAtMs)
            return false
        }
        return now - prev.since >= quietMs
    }
}

data class JournalCounts(val sent: Int, val errors: Int)

/**
 * Журнал отправленного: `call_id` → чем кончилась последняя попытка. Один
 * JSON-файл, запись атомарная (как у заметок). Переживает перезапуск —
 * повторно звонки не уходят, а если и уйдут, ядро ответит 200 и тело отбросит.
 */
class CallJournal(private val file: File, private val clock: () -> Long = System::currentTimeMillis) {

    data class Entry(
        val callId: String,
        val fileName: String,
        val status: String,
        val attempts: Int,
        val nextTryAt: Long,
        val error: String?,
        val at: Long,
    )

    private val entries: MutableMap<String, Entry> = load()

    @Synchronized
    fun entry(callId: String): Entry? = entries[callId]

    @Synchronized
    fun mutedIds(): Set<String> = entries.values.filter { it.status == MUTED }.mapTo(HashSet()) { it.callId }

    @Synchronized
    fun isDone(callId: String): Boolean = entries[callId]?.status.let { it == SENT || it == MUTED }

    /** Пора ли пробовать: нового нет в журнале, ошибку — когда выйдет пауза, отказ — никогда. */
    @Synchronized
    fun isDue(callId: String, now: Long): Boolean {
        val e = entries[callId] ?: return true
        return e.status == FAILED && now >= e.nextTryAt
    }

    @Synchronized
    fun hasError(callId: String): Boolean = entries[callId]?.status.let { it == FAILED || it == REJECTED }

    /** [status] — [SENT] (принят или уже был) или [MUTED] (приватность, ядро не пишет). */
    @Synchronized
    fun markSent(callId: String, fileName: String, status: String) {
        val now = clock()
        val shownName = if (status == MUTED) "" else fileName
        entries[callId] = Entry(callId, shownName, status, (entries[callId]?.attempts ?: 0) + 1, 0, null, now)
        prune(now)
        save()
    }

    /** [permanent] — ядро отвергло формат (400, 413): повтор не поможет. */
    @Synchronized
    fun markFailed(callId: String, fileName: String, error: String, permanent: Boolean) {
        val now = clock()
        val attempts = (entries[callId]?.attempts ?: 0) + 1
        val pause = BACKOFF_MS[(attempts - 1).coerceAtMost(BACKOFF_MS.lastIndex)]
        entries[callId] = Entry(
            callId, fileName, if (permanent) REJECTED else FAILED, attempts,
            if (permanent) Long.MAX_VALUE else now + pause, error, now,
        )
        save()
    }

    @Synchronized
    fun counts(): JournalCounts = JournalCounts(
        sent = entries.values.count { it.status == SENT || it.status == MUTED },
        errors = entries.values.count { it.status == FAILED || it.status == REJECTED },
    )

    /** Старые удачные записи не нужны: файл за ними тоже давно вне окна «с какого дня». */
    private fun prune(now: Long) {
        if (entries.size <= KEEP_MAX) return
        entries.values.filter { (it.status == SENT || it.status == MUTED) && now - it.at > KEEP_MS }
            .forEach { entries.remove(it.callId) }
    }

    private fun load(): MutableMap<String, Entry> {
        if (!file.exists()) return HashMap()
        return try {
            val o = JSONObject(file.readText(Charsets.UTF_8))
            val out = HashMap<String, Entry>()
            for (key in o.keys()) {
                val e = o.getJSONObject(key)
                out[key] = Entry(
                    callId = key,
                    fileName = e.optString("file"),
                    status = e.optString("status"),
                    attempts = e.optInt("attempts"),
                    nextTryAt = e.optLong("next_try_at"),
                    error = if (e.isNull("error")) null else e.optString("error"),
                    at = e.optLong("at"),
                )
            }
            out
        } catch (ex: Exception) {
            // Битый журнал не теряем молча: откладываем рядом. Повторная отправка
            // безопасна — ядро узнает call_id и ответит 200.
            file.renameTo(File(file.parentFile, file.name + ".broken-" + clock()))
            HashMap()
        }
    }

    private fun save() {
        file.parentFile?.mkdirs()
        val o = JSONObject()
        for (e in entries.values) {
            o.put(
                e.callId,
                JSONObject()
                    .put("file", e.fileName)
                    .put("status", e.status)
                    .put("attempts", e.attempts)
                    .put("next_try_at", e.nextTryAt)
                    .put("error", e.error ?: JSONObject.NULL)
                    .put("at", e.at),
            )
        }
        val tmp = File(file.parentFile, file.name + ".tmp")
        tmp.writeText(o.toString(), Charsets.UTF_8)
        if (!tmp.renameTo(file)) {
            file.delete()
            check(tmp.renameTo(file)) { "не удалось сохранить журнал звонков" }
        }
    }

    companion object {
        const val SENT = "sent"
        const val MUTED = "muted"
        const val FAILED = "failed"
        const val REJECTED = "rejected"

        /** Пауза перед повтором: 1, 5, 15 минут, дальше — раз в час. */
        private val BACKOFF_MS = longArrayOf(60_000, 5 * 60_000, 15 * 60_000, 60 * 60_000)
        private const val KEEP_MAX = 2_000
        private const val KEEP_MS = 90L * 24 * 3_600_000
    }
}

/** Аудиофайл из MediaStore. [key] — его id там; [addedAtMs] — когда файл появился. */
data class Recording(
    val key: String, val fileName: String, val size: Long, val addedAtMs: Long,
    val modifiedAtMs: Long = 0,
)

/** Параметры `POST /ingest/call` (контракт v1). */
data class CallMeta(
    val callId: String,
    val startedAtMs: Long,
    val ext: String,
    val durationS: Long?,
    /** `in`, `out`, `unknown`. */
    val direction: String,
    val number: String?,
    val name: String?,
)

data class CallUpload(val recording: Recording, val meta: CallMeta)

/**
 * [ready] — отправить сейчас; [waiting] — ещё не в ядре и без ошибки (включая [ready]);
 * [found] — дописанные записи и уже доставленные (без заглушённых приватностью): по ним
 * карточки звонков в «Дне» (1.3.0).
 */
data class CallPlan(
    val ready: List<CallUpload>, val waiting: Int, val found: List<CallUpload> = emptyList(),
    val recheck: Boolean = false,
)

/**
 * Один проход синхронизации: что из записей не раньше [sinceMs] уже можно
 * отправлять. Метаданные — из журнала вызовов, если запись с ним сопоставилась;
 * иначе из имени файла (метка-номер → `number`, иначе → `name`).
 */
fun planCalls(
    recordings: List<Recording>,
    sinceMs: Long,
    journal: CallJournal,
    tracker: StabilityTracker,
    log: List<CallLogEntry>,
    now: Long,
    zone: ZoneId = ZoneId.systemDefault(),
): CallPlan {
    val ready = ArrayList<CallUpload>()
    val found = ArrayList<CallUpload>()
    var waiting = 0
    var recheck = false
    for (rec in recordings) {
        val parsed = parseRecordingName(rec.fileName, zone)
        val ext = parsed?.ext ?: rec.fileName.substringAfterLast('.', "").lowercase()
        if (ext !in CALL_EXTS) continue
        val startedAt = parsed?.startedAtMs ?: rec.addedAtMs
        if (startedAt < sinceMs) continue
        val id = callId(rec.fileName, rec.size)
        if (journal.isDone(id)) {
            // Заглушённый приватностью звонок на ПК не лёг — карточки ему не нужно; старше
            // двух недель — тоже (столько живёт журнал найденного, а сопоставление не бесплатно).
            if (journal.entry(id)?.status == CallJournal.SENT && now - startedAt <= FOUND_WINDOW_MS) {
                found.add(CallUpload(rec, meta(id, parsed, startedAt, ext, log)))
            }
            continue
        }
        // Ожидаем устойчивый размер и время изменения. Медленный сетевой повтор живёт отдельно.
        val stable = tracker.observe(rec.key, rec.size, now, rec.modifiedAtMs)
        if (!stable && journal.isDue(id, now)) recheck = true
        val upload = if (stable) CallUpload(rec, meta(id, parsed, startedAt, ext, log)) else null
        upload?.let { found.add(it) }
        if (journal.hasError(id)) {
            if (upload != null && journal.isDue(id, now)) ready.add(upload)
            continue
        }
        waiting++
        if (upload != null) ready.add(upload)
    }
    return CallPlan(ready, waiting, found, recheck)
}

private fun meta(id: String, parsed: RecordingName?, startedAt: Long, ext: String, log: List<CallLogEntry>): CallMeta {
    val label = parsed?.label
    val call = if (parsed != null) matchCallLog(startedAt, label, log) else null
    val labelIsNumber = label != null && looksLikeNumber(label)
    return CallMeta(
        callId = id,
        // Журнал знает начало с точностью до миллисекунды, имя файла — до минуты.
        startedAtMs = call?.dateMs ?: startedAt,
        ext = ext,
        durationS = call?.durationS,
        direction = call?.type?.direction ?: "unknown",
        number = call?.number?.takeIf { it.isNotBlank() } ?: label?.takeIf { labelIsNumber },
        name = call?.name?.takeIf { it.isNotBlank() } ?: label?.takeIf { !labelIsNumber },
    )
}
