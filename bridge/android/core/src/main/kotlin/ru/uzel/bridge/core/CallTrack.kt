package ru.uzel.bridge.core

import org.json.JSONObject
import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/*
 * Быстрая дорожка для звонка на телефоне (ТЗ 23.11.2026, раздел 3; контракт
 * v2, пп. 2–3). Карточка звонка в «Дне» появляется, как только телефон нашёл
 * дописанную запись, — ещё до доставки на ПК (D2, правка 4 раунда 4). После
 * доставки — кнопка «Разобрать звонок сейчас», ход и итог в той же карточке.
 */

/**
 * Состояние звонка на ПК (`GET /ui/api/calls/{call_id}`). [status]:
 * `queued|transcribed|processing|analysed|empty|failed`; [reason]:
 * `gpu_busy|already_running|stop_file` или `null`; [message] — текст ядра
 * на языке его интерфейса.
 */
data class CallState(
    val callId: String,
    val status: String,
    val error: String?,
    val conversationId: Long?,
    val summary: String?,
    val canProcess: Boolean,
    val reason: String?,
    val message: String?,
)

/** Ответ `POST /ui/api/calls/{call_id}/process`: 202 — начат, 409 — отказ с причиной. */
data class ProcessStart(val started: Boolean, val reason: String?, val message: String?)

fun parseCallState(body: String): CallState {
    val o = JSONObject(body)
    return CallState(
        callId = o.str("call_id") ?: "",
        status = o.str("status") ?: "",
        error = o.str("error")?.takeIf { it.isNotBlank() },
        conversationId = o.long("conversation_id"),
        summary = o.str("summary")?.takeIf { it.isNotBlank() },
        canProcess = o.optBoolean("can_process", false),
        reason = o.str("reason")?.takeIf { it.isNotBlank() },
        message = o.str("message")?.takeIf { it.isNotBlank() },
    )
}

/** Пустое тело 202 — тоже «начат». */
fun parseProcessStart(body: String, startedByDefault: Boolean = false): ProcessStart {
    if (body.isBlank()) return ProcessStart(startedByDefault, null, null)
    val o = JSONObject(body)
    return ProcessStart(
        started = o.optBoolean("started", startedByDefault),
        reason = o.str("reason")?.takeIf { it.isNotBlank() },
        message = o.str("message")?.takeIf { it.isNotBlank() },
    )
}

/** Что телефон знает о звонке на ПК. */
sealed class CallRemote {
    /** Ещё не спрашивали. */
    data object Unknown : CallRemote()

    /** До ПК не достучались. */
    data object Offline : CallRemote()

    /** 404: такого звонка ПК не знает (ядро старше 1.2.0 или запись не дошла). */
    data object Missing : CallRemote()

    data class Known(val state: CallState) : CallRemote()
}

enum class CallCardKind { WAIT_UPLOAD, CHECKING, OFFLINE, OLD_CORE, READY, PROCESSING, DONE, FAILED, EMPTY, UNKNOWN }

/** Кнопка карточки: «Разобрать звонок сейчас», «Повторить разбор», «Готово. Открыть итог». */
enum class CallButton { NONE, PROCESS, RETRY, OPEN }

/** [polling] — идёт разбор, опрашивать ПК раз в 3–5 с (контракт v2, п. 3). */
data class CallCardView(val kind: CallCardKind, val button: CallButton, val enabled: Boolean, val polling: Boolean = false)

/**
 * Что показать в карточке звонка. Пока телефон не подтвердил доставку, ПК не
 * спрашиваем вовсе: «Ждём запись звонка с телефона», кнопка видна, но недоступна.
 * Можно ли запускать — решает ядро (`can_process`).
 */
fun callCardView(delivered: Boolean, remote: CallRemote): CallCardView {
    if (!delivered) return CallCardView(CallCardKind.WAIT_UPLOAD, CallButton.PROCESS, enabled = false)
    return when (remote) {
        CallRemote.Unknown -> CallCardView(CallCardKind.CHECKING, CallButton.PROCESS, enabled = false)
        CallRemote.Offline -> CallCardView(CallCardKind.OFFLINE, CallButton.PROCESS, enabled = false)
        CallRemote.Missing -> CallCardView(CallCardKind.OLD_CORE, CallButton.NONE, enabled = false)
        is CallRemote.Known -> {
            val s = remote.state
            when (s.status) {
                "queued", "transcribed" -> CallCardView(CallCardKind.READY, CallButton.PROCESS, s.canProcess)
                "processing" -> CallCardView(CallCardKind.PROCESSING, CallButton.NONE, enabled = false, polling = true)
                "analysed" -> CallCardView(CallCardKind.DONE, CallButton.OPEN, s.conversationId != null)
                "failed" -> CallCardView(CallCardKind.FAILED, CallButton.RETRY, s.canProcess)
                "empty" -> CallCardView(CallCardKind.EMPTY, CallButton.NONE, enabled = false)
                else -> CallCardView(CallCardKind.UNKNOWN, CallButton.NONE, enabled = false)
            }
        }
    }
}

/**
 * Найденные телефоном звонки: дописанная запись с метаданными. Журнал
 * отправленного ([CallJournal]) знает только попытки отправки, а карточке в
 * «Дне» нужен звонок с момента, как запись дописана. Один JSON-файл, запись
 * атомарная; старше двух недель — выпадает.
 */
class CallLedger(private val file: File, private val clock: () -> Long = System::currentTimeMillis) {

    data class Entry(
        val callId: String,
        val fileName: String,
        val startedAtMs: Long,
        val name: String?,
        val number: String?,
        val direction: String,
        val durationS: Long?,
    )

    private val entries: MutableMap<String, Entry> = load()

    @Synchronized
    fun all(): List<Entry> = entries.values.sortedBy { it.startedAtMs }

    /** Звонки, начавшиеся в [date] по местному времени, от ранних к поздним. */
    @Synchronized
    fun onDay(date: LocalDate, zone: ZoneId): List<Entry> =
        entries.values.filter { Instant.ofEpochMilli(it.startedAtMs).atZone(zone).toLocalDate() == date }
            .sortedBy { it.startedAtMs }

    /** Добавить найденное (метаданные и имя файла); файл переписывается, только если что-то изменилось. */
    @Synchronized
    fun record(found: List<Pair<CallMeta, String>>, muted: Set<String> = emptySet()) {
        var changed = false
        val cutoff = clock() - FOUND_WINDOW_MS
        for ((m, fileName) in found) {
            // Старое не добавляем вовсе: иначе оно бы тут же выпадало и файл переписывался каждый проход.
            if (m.startedAtMs < cutoff || m.callId in muted) continue
            val e = Entry(m.callId, fileName, m.startedAtMs, m.name, m.number, m.direction, m.durationS)
            if (entries[m.callId] != e) {
                entries[m.callId] = e
                changed = true
            }
        }
        val old = entries.values.filter { it.startedAtMs < cutoff || it.callId in muted }.map { it.callId }
        if (old.isNotEmpty()) {
            old.forEach { entries.remove(it) }
            changed = true
        }
        if (changed) save()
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
                    startedAtMs = e.optLong("started_at_ms"),
                    name = e.str("name"),
                    number = e.str("number"),
                    direction = e.str("direction") ?: "unknown",
                    durationS = e.long("duration_s"),
                )
            }
            out
        } catch (ex: Exception) {
            // Журнал найденного восстанавливается сам следующим проходом синхронизации.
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
                    .put("started_at_ms", e.startedAtMs)
                    .put("name", e.name ?: JSONObject.NULL)
                    .put("number", e.number ?: JSONObject.NULL)
                    .put("direction", e.direction)
                    .put("duration_s", e.durationS ?: JSONObject.NULL),
            )
        }
        val tmp = File(file.parentFile, file.name + ".tmp")
        tmp.writeText(o.toString(), Charsets.UTF_8)
        if (!tmp.renameTo(file)) {
            file.delete()
            check(tmp.renameTo(file)) { "не удалось сохранить журнал найденных звонков" }
        }
    }

}
