package ru.uzel.bridge.core

import org.json.JSONObject
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/** Результат отправки фрагмента в ядро. */
enum class SendResult {
    /** 202 — ядро приняло фрагмент. */
    ACCEPTED,

    /** 204 — запись заглушена приватностью: фрагмент не нужен, выбросить. */
    MUTED,

    /** Непригодный формат или превышение лимита размера тела. */
    REJECTED,

    /** Временная ошибка, включая ошибки привязки и перегрузку ПК. */
    FAILED,
}

/**
 * Отправка в ядро на `java.net.HttpURLConnection` — без внешних
 * зависимостей (как у MCP-сервера в P6: меньше того, что сломается).
 *
 * Контракт — `core/uzel/app.py`:
 * - `POST /ingest/opus?uid=…&source=android&device_time_ms=…&spooled=true`,
 *   тело — кадры Opus с префиксом длины (`opus-frames/1`);
 * - `POST /device/status` — JSON о кулоне и канале;
 * - `GET /health` — проверка доступности.
 *
 * `token` (P11): ядро, слушающее не только localhost, без токена отвечает
 * 401 на всё, кроме `/health`. Пустой токен — локальное ядро без авторизации.
 */
class CoreClient(
    baseUrl: String,
    private val uid: String,
    private val source: String = "android",
    private val token: String? = null,
    private val connectTimeoutMs: Int = 10_000,
    private val readTimeoutMs: Int = 10_000,
    /** Основной и запасной адрес; не задана — только [baseUrl]. */
    route: CoreRoute? = null,
) {
    private val route: CoreRoute = route ?: CoreRoute(baseUrl)

    // Авторизация по заголовку. Старые токены с кириллицей требуют кодирования в URL.
    private val bearer = token?.takeIf { it.isNotBlank() && it.all { c -> c.code in 33..126 } }
    private val legacy = token?.takeIf { it.isNotBlank() && bearer == null }

    /** Отправляет фрагмент (тело `opus-frames/1`). Исключений наружу не даёт. */
    fun sendAudio(payload: ByteArray, deviceTimeMs: Long? = null, spooled: Boolean = false): SendResult {
        val url = buildString {
            append("/ingest/opus?uid=").append(urlEnc(uid))
            append("&source=").append(urlEnc(source))
            if (deviceTimeMs != null) append("&device_time_ms=").append(deviceTimeMs)
            if (spooled) append("&spooled=true")
            legacy?.let { append("&token=").append(urlEnc(it)) }
        }
        val code = post(url, payload, "application/octet-stream")
        return when {
            code == null -> SendResult.FAILED
            code == 202 -> SendResult.ACCEPTED
            code == 204 -> SendResult.MUTED
            code == 400 || code == 413 -> SendResult.REJECTED
            else -> SendResult.FAILED
        }
    }

    /**
     * Запись звонка — `POST /ingest/call` (контракт v1): тело — файл как есть,
     * потоком из [open] длиной [length]. Исключений наружу не даёт.
     */
    fun sendCall(meta: CallMeta, length: Long, open: () -> InputStream): CallSendResult {
        val url = buildString {
            append("/ingest/call?uid=").append(urlEnc(uid))
            append("&call_id=").append(urlEnc(meta.callId))
            append("&started_at_ms=").append(meta.startedAtMs)
            append("&ext=").append(urlEnc(meta.ext))
            meta.durationS?.let { append("&duration_s=").append(it) }
            append("&direction=").append(urlEnc(meta.direction))
            meta.number?.let { append("&number=").append(urlEnc(it)) }
            meta.name?.let { append("&name=").append(urlEnc(it)) }
            legacy?.let { append("&token=").append(urlEnc(it)) }
        }
        val code = route.attempt { base ->
            exchange(base + url, "application/octet-stream", length) { out -> open().use { it.copyTo(out) } }?.code
        }
        return when (code) {
            null -> CallSendResult.FAILED
            202 -> CallSendResult.QUEUED
            200 -> CallSendResult.EXISTS
            204 -> CallSendResult.MUTED
            400, 413 -> CallSendResult.REJECTED
            else -> CallSendResult.FAILED
        }
    }

    /** Сообщает ядру состояние кулона и канала. `true` — отчёт дошёл. */
    fun reportStatus(
        batteryPercent: Int?,
        codec: String?,
        connected: Boolean,
        packets: Long,
        lost: Long,
        spooled: Int,
    ): Boolean = reportStatusReply(batteryPercent, codec, connected, packets, lost, spooled).delivered

    /**
     * То же, что [reportStatus], плюс сигнал хвостов из ответа ядра 1.1.0+, а с
     * ядра 1.2.0 — настройки тревоги и пульс (контракт v2, п. 1).
     * [alertsVersion] — версия настроек, которые телефон сейчас применяет;
     * `null` — с ПК их ещё не получали, поле не шлётся.
     */
    fun reportStatusReply(
        batteryPercent: Int?,
        codec: String?,
        connected: Boolean,
        packets: Long,
        lost: Long,
        spooled: Int,
        alertsVersion: Int? = null,
        interruptions: Int = 0,
    ): StatusReply {
        // JSON собирается строкой: значений с кириллицей нет, но экранирование честное.
        val json = buildString {
            append("{\"uid\":").append(jsonString(uid))
            append(",\"battery_percent\":").append(batteryPercent ?: "null")
            append(",\"codec\":").append(if (codec == null) "null" else jsonString(codec))
            append(",\"connected\":").append(connected)
            append(",\"packets\":").append(packets)
            append(",\"lost\":").append(lost)
            append(",\"spooled\":").append(spooled)
            if (interruptions > 0) append(",\"interruptions\":").append(interruptions)
            if (alertsVersion != null) append(",\"alerts_version\":").append(alertsVersion)
            append("}")
        }
        val url = buildString {
            append("/device/status")
            legacy?.let { append("?token=").append(urlEnc(it)) }
        }
        val reply = postForReply(url, json.toByteArray(Charsets.UTF_8), "application/json; charset=utf-8")
        if (reply == null || reply.code !in 200..299) return StatusReply(delivered = false, tails = null)
        // Странный ответ не отменяет того, что отчёт дошёл; каждый ключ разбирается сам по себе.
        val o = try {
            JSONObject(reply.body)
        } catch (e: Exception) {
            null
        }
        fun <T> part(key: String, parse: (JSONObject) -> T): T? = try {
            o?.optJSONObject(key)?.let(parse)
        } catch (e: Exception) {
            null
        }
        return StatusReply(
            delivered = true,
            tails = part("tails", ::parseTailsSignal),
            alerts = part("alerts", ::parseAlerts),
            pulse = part("pulse", ::parsePulse),
        )
    }

    /** `true`, если ядро ответило на `GET /health` по основному или запасному адресу. */
    fun health(): Boolean =
        route.attempt { base -> if (healthProbe(base, connectTimeoutMs)) true else null } == true

    /**
     * POST с телом по рабочему адресу (при отказе — по другому);
     * `null` — сеть недоступна или другой сбой транспорта.
     */
    private fun post(path: String, body: ByteArray, contentType: String): Int? =
        postForReply(path, body, contentType)?.code

    private fun postForReply(path: String, body: ByteArray, contentType: String): Reply? =
        route.attempt { base -> exchange(base + path, contentType, body.size.toLong()) { it.write(body) } }

    private class Reply(val code: Int, val body: String)

    /** Один POST; `null` — сеть недоступна, файл не открылся или другой сбой транспорта. */
    private fun exchange(url: String, contentType: String, length: Long, write: (OutputStream) -> Unit): Reply? {
        return try {
            val conn = Pairing.open(url)
            try {
                conn.instanceFollowRedirects = false
                bearer?.let { conn.setRequestProperty("Authorization", "Bearer $it") }
                conn.connectTimeout = connectTimeoutMs
                conn.readTimeout = readTimeoutMs
                conn.doOutput = true
                conn.requestMethod = "POST"
                conn.setRequestProperty("Content-Type", contentType)
                conn.setFixedLengthStreamingMode(length)
                conn.outputStream.use(write)
                val code = conn.responseCode
                val stream = if (code in 200..299) conn.inputStream else conn.errorStream
                val text = try {
                    stream?.use { it.readBytes().toString(Charsets.UTF_8) } ?: ""
                } catch (e: Exception) {
                    ""
                }
                Reply(code, text)
            } finally {
                conn.disconnect()
            }
        } catch (e: Exception) {
            null
        }
    }
}

/** Чем кончилась отправка записи звонка (`POST /ingest/call`). */
enum class CallSendResult(val done: Boolean, val retry: Boolean) {
    /** 202 — принят впервые. */
    QUEUED(done = true, retry = false),

    /** 200 — этот `call_id` ядро уже знает, тело отброшено. */
    EXISTS(done = true, retry = false),

    /** 204 — в начале звонка действовала приватность: ядро не пишет, звонок обработан. */
    MUTED(done = true, retry = false),

    /** 400, 413 — пустое тело, плохой параметр, слишком большой файл: повтор не поможет. */
    REJECTED(done = false, retry = false),

    /** Сеть, 5xx, 401 (токен), 404 (ядро старше 1.1.0) — повторить позже. */
    FAILED(done = false, retry = true),
}

/**
 * Ответ на отчёт о состоянии. [tails] — null у ядра старше 1.1.0;
 * [alerts] и [pulse] — null у ядра старше 1.2.0.
 */
data class StatusReply(
    val delivered: Boolean,
    val tails: TailsSignal?,
    val alerts: AlertSettings? = null,
    val pulse: PulseInfo? = null,
)

private fun urlEnc(s: String): String = URLEncoder.encode(s, "UTF-8")

/** Минимальное экранирование строки в JSON-литерал. */
internal fun jsonString(s: String): String {
    val sb = StringBuilder("\"")
    for (c in s) {
        when {
            c == '"' -> sb.append("\\\"")
            c == '\\' -> sb.append("\\\\")
            c == '\n' -> sb.append("\\n")
            c == '\r' -> sb.append("\\r")
            c == '\t' -> sb.append("\\t")
            c < ' ' -> sb.append(String.format(java.util.Locale.ROOT, "\\u%04x", c.code))
            else -> sb.append(c)
        }
    }
    return sb.append('"').toString()
}
