package ru.uzel.bridge.core

import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/** Разговор в ленте дня — без дословных реплик (как `/ui/api/day`). */
data class ConversationCard(
    val id: Long,
    val startedAt: Double,
    val endedAt: Double,
    val started: String,
    val ended: String,
    val duration: String,
    val status: String,
    val summary: String?,
    val tags: List<String>,
    val participants: List<String>,
    val utterances: Int,
    val facts: Int,
    val tasks: Int,
    val source: String = "pendant",
)

data class TaskItem(
    val id: Long,
    val text: String,
    val assignee: String?,
    val due: String?,
    val status: String?,
    val conversationId: Long?,
)

data class FactItem(
    val id: Long,
    val text: String,
    val said: String?,
    val conversationId: Long?,
)

data class DayFeed(
    val date: String,
    val conversations: List<ConversationCard>,
    val tasks: List<TaskItem>,
    val facts: List<FactItem>,
    val speech: String,
    val error: String?,
    val latest: String? = null,
    val agent: String? = null,
    val freshText: Boolean = false,
)

data class RecentSpeech(val lines: List<SpeechLine>, val pending: Int, val truncated: Boolean)
data class SpeechLine(val id: Long, val started: String, val text: String, val call: Boolean)

data class Utterance(
    val id: Long,
    val started: String,
    val speaker: String?,
    val text: String,
    val isPrivate: Boolean,
)

data class ConversationDetail(
    val card: ConversationCard,
    val tasks: List<TaskItem>,
    val facts: List<FactItem>,
    val transcript: List<Utterance>,
)

data class SearchHit(
    val utteranceId: Long,
    val conversationId: Long?,
    val started: String,
    val speaker: String?,
    val text: String,
    val score: Double?,
    val isPrivate: Boolean,
)

data class SearchResult(val origin: String, val hits: List<SearchHit>, val error: String?)

/** Состояние приватности ядра (`/privacy`): ключи в ответе — русские. */
data class PrivacyState(
    val recording: Boolean,
    val reason: String?,
    val code: String?,
    val until: String?,
)

/** Чем кончилась последняя расшифровка (`batch.last`). */
data class BatchLast(
    /** Эпоха, секунды. */
    val finishedAt: Double?,
    val origin: String?,
    val ok: Boolean,
    val stoppedBy: String?,
    val durationS: Double?,
    /** `transcribed`, `conversations`, `analysed`, `exported_tasks`, `failed`… — как прислало ядро. */
    val stats: Map<String, Int>,
    /** Готовый текст на языке интерфейса ядра. */
    val summary: String?,
) {
    val finishedAtMs: Long? get() = finishedAt?.let { (it * 1000).toLong() }
}

/**
 * Расшифровка по кнопке (`batch` в `/ui/api/status`, ядро 1.0.0+).
 * [origin]: `manual` | `nightly` | `cli`; [stage]: `starting`, `ingest`, `recover`,
 * `stitch`, `transcribe`, `group`, `analyse`, `export`, `purge`.
 */
data class BatchState(
    val running: Boolean,
    val origin: String?,
    val stage: String?,
    val done: Int?,
    val total: Int?,
    /** Эпоха, секунды. */
    val startedAt: Double?,
    val elapsedS: Double?,
    val canStart: Boolean,
    /** `stop_file` — владелец приостановил обработку на ПК. */
    val blocked: String?,
    val last: BatchLast?,
    /** «02:00» или null, если ночного запуска нет. */
    val nightlyAt: String?,
) {
    /** Доля этапа 0..1, если ядро прислало счётчик; иначе null — индикатор неопределённый. */
    val progress: Float?
        get() {
            val d = done ?: return null
            val t = total ?: return null
            if (t <= 0) return null
            return (d.toFloat() / t).coerceIn(0f, 1f)
        }

    /** Сколько идёт, целых минут. */
    val elapsedMinutes: Int? get() = elapsedS?.let { (it / 60).toInt() }
}

/** Ответ `POST /ui/api/batch/start`; [reason]: `already_running`, `stop_file`, `spawn_failed`. */
data class BatchStartResult(val started: Boolean, val reason: String?, val batch: BatchState?)

/** Ответ `POST /ui/api/batch/stop`: останавливается только запущенное кнопкой. */
data class BatchStopResult(val stopped: Boolean, val batch: BatchState?)

/** Что видит ядро в шапке окна (`/ui/api/status`) — нужное телефону. */
data class CoreStatus(
    val version: String?,
    val pending: Int,
    val conversations: Int,
    val tasks: Int,
    val facts: Int,
    val privacy: PrivacyState?,
    /** null — ядро старше 1.0.0, кнопки расшифровки нет. */
    val batch: BatchState? = null,
    /** null — ядро старше 1.1.0, хвостов нет. */
    val tails: TailsSignal? = null,
)

/**
 * Почему ядро не ответило. Текст для человека — в ресурсах приложения на языке
 * телефона (`:app`, res/values/strings.xml и переводы): чистый Kotlin ресурсов не видит.
 */
enum class FailReason { UNAUTHORIZED, NOT_FOUND, HTTP_ERROR, OFFLINE, BAD_RESPONSE }

/** Ответ ядра: либо значение, либо причина отказа. */
sealed class ApiResult<out T> {
    data class Ok<T>(val value: T) : ApiResult<T>()
    /** [body] — тело ответа ядра: в отказе 409 там причина и текст (контракт v2, п. 3). */
    data class Fail(val reason: FailReason, val code: Int? = null, val body: String? = null) : ApiResult<Nothing>() {
        /** Для журналов, не для экрана. */
        val message: String get() = if (code != null) "$reason ($code)" else reason.toString()
    }
}

/**
 * Чтение памяти ядра для экрана телефона: лента дня, разговор, поиск,
 * приватность. Тот же `HttpURLConnection`, что у [CoreClient], — без
 * сторонних HTTP-библиотек. Разбор JSON вынесен в функции `parse*`, чтобы
 * их можно было проверить без сети.
 *
 * Токен идёт заголовком `Authorization: Bearer …` — не светится в журналах
 * доступа так, как параметр запроса.
 */
class CoreApi(
    baseUrl: String,
    private val token: String? = null,
    private val timeoutMs: Int = 8_000,
    /** Основной и запасной адрес; не задана — только [baseUrl]. */
    route: CoreRoute? = null,
) {
    private val route: CoreRoute = route ?: CoreRoute(baseUrl)

    fun status(): ApiResult<CoreStatus> = get("/ui/api/status").map(::parseStatus)

    fun day(date: String? = null): ApiResult<DayFeed> =
        get("/ui/api/day" + (date?.let { "?date=" + enc(it) } ?: "")).map(::parseDay)

    fun recentSpeech(): ApiResult<RecentSpeech> =
        get("/ui/api/live?with_utterances=true").map(::parseRecentSpeech)

    fun conversation(id: Long, withUtterances: Boolean): ApiResult<ConversationDetail> =
        get("/ui/api/conversation/$id?with_utterances=$withUtterances").map(::parseConversation)

    fun search(query: String, limit: Int = 30): ApiResult<SearchResult> =
        get("/ui/api/search?q=" + enc(query) + "&limit=$limit").map(::parseSearch)

    fun privacy(): ApiResult<PrivacyState> = get("/privacy").map(::parsePrivacy)

    /** Заглушить запись на [minutes] минут. */
    fun mute(minutes: Int): ApiResult<PrivacyState> =
        post("/privacy/mute?minutes=$minutes").map(::parsePrivacy)

    /** Бессрочный «приват» — до явного снятия. */
    fun pause(): ApiResult<PrivacyState> = post("/privacy/pause").map(::parsePrivacy)

    fun unmute(): ApiResult<PrivacyState> = post("/privacy/unmute").map(::parsePrivacy)

    /** «Расшифровать сейчас»: ядро запускает обработку накопленного звука. */
    fun startBatch(): ApiResult<BatchStartResult> = post("/ui/api/batch/start").map(::parseBatchStart)

    /** Остановить расшифровку, запущенную кнопкой (ночную и с ПК ядро не трогает). */
    fun stopBatch(): ApiResult<BatchStopResult> = post("/ui/api/batch/stop").map(::parseBatchStop)

    // ---- хвосты (ядро 1.1.0+, контракт v1) ----

    /** [status]: `new|open|delegated|done|dismissed|active|all`; [source]: `call|pendant|all`. */
    fun tails(status: String = "active", source: String = "call", limit: Int = 200): ApiResult<TailsList> =
        get("/ui/api/tails?status=" + enc(status) + "&source=" + enc(source) + "&limit=$limit").map(::parseTails)

    fun tailAction(id: Long, action: TailAction): ApiResult<Tail> =
        postJson("/ui/api/tails/$id/action", "{\"action\":" + jsonString(action.wire) + "}").map(::parseTailItem)

    /** Звонки, разбор которых завершён позже [since] (секунды эпохи), от старых к новым. */
    fun cards(since: Double, limit: Int = 20): ApiResult<CardsPage> =
        // Не Double.toString: 1.7949E9 ядро как число не разберёт.
        get("/ui/api/cards?since=" + java.math.BigDecimal.valueOf(since).toPlainString() + "&limit=$limit")
            .map(::parseCards)

    // ---- быстрая дорожка звонка (ядро 1.2.0+, контракт v2) ----

    /** Состояние звонка на ПК; 404 (`NOT_FOUND`) — такого звонка ПК не знает. */
    fun callState(callId: String): ApiResult<CallState> =
        get("/ui/api/calls/" + enc(callId)).map(::parseCallState)

    /**
     * «Разобрать звонок сейчас». 202 — начат; 409 — отказ: это не сбой связи,
     * а ответ с причиной и текстом, поэтому `Ok(started = false)`.
     */
    fun processCall(callId: String): ApiResult<ProcessStart> =
        when (val r = post("/ui/api/calls/" + enc(callId) + "/process")) {
            is ApiResult.Ok -> r.map { parseProcessStart(it, startedByDefault = true) }
            is ApiResult.Fail -> if (r.code == 409) {
                ApiResult.Ok(r.body.orEmpty()).map { parseProcessStart(it).also { p -> require(!p.started) } }
            } else {
                r
            }
        }

    private fun get(path: String): ApiResult<String> = request("GET", path, null)

    private fun post(path: String): ApiResult<String> = request("POST", path, null)

    internal fun postJson(path: String, json: String): ApiResult<String> = request("POST", path, json)

    private fun request(method: String, path: String, json: String?): ApiResult<String> =
        route.attempt { base -> requestTo(base, method, path, json) } ?: ApiResult.Fail(FailReason.OFFLINE)

    /** `null` — до адреса не достучались (тогда дорога пробует другой). */
    private fun requestTo(base: String, method: String, path: String, json: String?): ApiResult<String>? {
        return try {
            val conn = Pairing.open(base + path)
            try {
                conn.connectTimeout = timeoutMs
                conn.readTimeout = timeoutMs
                conn.requestMethod = method
                conn.useCaches = false
                if (!token.isNullOrBlank()) conn.setRequestProperty("Authorization", "Bearer $token")
                if (method == "POST") {
                    val bytes = json?.toByteArray(Charsets.UTF_8) ?: ByteArray(0)
                    conn.doOutput = true
                    if (json != null) conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                    conn.setFixedLengthStreamingMode(bytes.size)
                    conn.outputStream.use { it.write(bytes) }
                }
                val code = conn.responseCode
                val stream = if (code in 200..299) conn.inputStream else conn.errorStream
                val body = stream?.use { it.readBytes().toString(Charsets.UTF_8) } ?: ""
                when {
                    code in 200..299 -> ApiResult.Ok(body)
                    code == 401 -> ApiResult.Fail(FailReason.UNAUTHORIZED, code)
                    code == 404 -> ApiResult.Fail(FailReason.NOT_FOUND, code, body)
                    else -> ApiResult.Fail(FailReason.HTTP_ERROR, code, body)
                }
            } finally {
                conn.disconnect()
            }
        } catch (e: Exception) {
            null
        }
    }

    private fun enc(s: String): String = URLEncoder.encode(s, "UTF-8")
}

/** Ошибка разбора — тоже `Fail`, а не исключение в экран. */
inline fun <T, R> ApiResult<T>.map(transform: (T) -> R): ApiResult<R> = when (this) {
    is ApiResult.Ok -> try {
        ApiResult.Ok(transform(value))
    } catch (e: Exception) {
        ApiResult.Fail(FailReason.BAD_RESPONSE)
    }
    is ApiResult.Fail -> this
}

// ---- разбор JSON ----
// На Android `optString` у явного null отдаёт строку "null" — поэтому всюду
// сначала `isNull`.

internal fun JSONObject.str(key: String): String? =
    if (!has(key) || isNull(key)) null else optString(key)

internal fun JSONObject.long(key: String): Long? =
    if (!has(key) || isNull(key)) null else optLong(key)

internal fun JSONObject.int(key: String): Int? =
    if (!has(key) || isNull(key)) null else optInt(key)

// optDouble у не-числа отдаёт NaN — это тоже «нет значения».
internal fun JSONObject.dbl(key: String): Double? =
    if (!has(key) || isNull(key)) null else optDouble(key).takeIf { !it.isNaN() }

internal fun JSONArray?.objects(): List<JSONObject> =
    if (this == null) emptyList() else (0 until length()).mapNotNull { optJSONObject(it) }

private fun JSONArray?.strings(): List<String> =
    if (this == null) emptyList() else (0 until length()).mapNotNull { i ->
        if (isNull(i)) null else optString(i)
    }

fun parseCard(o: JSONObject) = ConversationCard(
    id = o.getLong("id"),
    startedAt = o.optDouble("started_at", 0.0),
    endedAt = o.optDouble("ended_at", 0.0),
    started = o.str("started") ?: "",
    ended = o.str("ended") ?: "",
    duration = o.str("duration") ?: "",
    status = o.str("status") ?: "",
    summary = o.str("summary")?.takeIf { it.isNotBlank() },
    tags = o.optJSONArray("tags").strings(),
    participants = o.optJSONArray("participants").strings(),
    utterances = o.optInt("utterances"),
    facts = o.optInt("facts"),
    tasks = o.optInt("tasks"),
    source = o.str("source") ?: "pendant",
)

fun parseTask(o: JSONObject) = TaskItem(
    id = o.getLong("id"),
    text = o.str("text") ?: "",
    assignee = o.str("assignee")?.takeIf { it.isNotBlank() },
    due = o.str("due")?.takeIf { it.isNotBlank() },
    status = o.str("status"),
    conversationId = o.long("conversation_id"),
)

fun parseFact(o: JSONObject) = FactItem(
    id = o.getLong("id"),
    text = o.str("text") ?: "",
    said = o.str("said"),
    conversationId = o.long("conversation_id"),
)

fun parseDay(body: String): DayFeed {
    val o = JSONObject(body)
    return DayFeed(
        date = o.str("date") ?: "",
        conversations = o.optJSONArray("conversations").objects().map(::parseCard),
        tasks = o.optJSONArray("tasks").objects().map(::parseTask),
        facts = o.optJSONArray("facts").objects().map(::parseFact),
        speech = o.optJSONObject("totals")?.str("speech") ?: "",
        latest = o.str("latest"),
        agent = o.str("agent"),
        freshText = o.optBoolean("fresh_text"),
        error = o.str("error"),
    )
}

fun parseRecentSpeech(body: String): RecentSpeech {
    val o = JSONObject(body)
    val raw = o.getJSONArray("transcript").objects()
    val lines = raw.asSequence()
        .filterNot { it.optBoolean("is_private") || it.str("text").isNullOrBlank() }
        .take(60)
        .map { SpeechLine(it.getLong("id"), it.str("started").orEmpty(), it.getString("text"), it.str("source") == "call") }
        .distinctBy { it.id }
        .toList()
    return RecentSpeech(lines, o.optInt("pending").coerceAtLeast(0), o.optBoolean("truncated") || raw.size > 60)
}

fun parseConversation(body: String): ConversationDetail {
    val o = JSONObject(body)
    return ConversationDetail(
        card = parseCard(o),
        tasks = o.optJSONArray("tasks").objects().map(::parseTask),
        facts = o.optJSONArray("facts").objects().map(::parseFact),
        transcript = o.optJSONArray("transcript").objects().map {
            Utterance(
                id = it.getLong("id"),
                started = it.str("started") ?: "",
                speaker = it.str("speaker"),
                text = it.str("text") ?: "",
                isPrivate = it.optBoolean("is_private"),
            )
        },
    )
}

fun parseSearch(body: String): SearchResult {
    val o = JSONObject(body)
    return SearchResult(
        origin = o.str("origin") ?: "",
        hits = o.optJSONArray("results").objects().map {
            SearchHit(
                utteranceId = it.getLong("utterance_id"),
                conversationId = it.long("conversation_id"),
                started = it.str("started") ?: "",
                speaker = it.str("speaker"),
                text = it.str("text") ?: "",
                score = if (it.isNull("score")) null else it.optDouble("score"),
                isPrivate = it.optBoolean("is_private"),
            )
        },
        error = o.str("error"),
    )
}

fun parsePrivacy(body: String): PrivacyState = parsePrivacyObject(JSONObject(body))

// Ключи ответа машинные и от языка ядра не зависят, а значения — по языку
// интерфейса ядра («выключена» / «off»). Поэтому пишется ли запись — по коду.
private fun parsePrivacyObject(o: JSONObject) = PrivacyState(
    recording = o.str("код")?.let { it == "allowed" } ?: (o.str("запись") != "выключена"),
    reason = o.str("причина"),
    code = o.str("код"),
    until = o.str("до"),
)

fun parseStatus(body: String): CoreStatus {
    val o = JSONObject(body)
    val db = o.optJSONObject("db")
    return CoreStatus(
        version = o.str("version"),
        pending = o.optJSONObject("queue")?.optInt("pending") ?: 0,
        conversations = db?.optInt("conversations") ?: 0,
        tasks = db?.optInt("tasks") ?: 0,
        facts = db?.optInt("facts") ?: 0,
        privacy = o.optJSONObject("privacy")?.let(::parsePrivacyObject),
        batch = o.optJSONObject("batch")?.let(::parseBatch),
        tails = o.optJSONObject("tails")?.let(::parseTailsSignal),
    )
}

// Разбор терпим к старому и неполному ответу: нет поля — null или разумное умолчание.
fun parseBatch(o: JSONObject): BatchState {
    val running = o.optBoolean("running", false)
    val blocked = o.str("blocked")
    return BatchState(
        running = running,
        origin = o.str("origin"),
        stage = o.str("stage"),
        done = o.int("done"),
        total = o.int("total"),
        startedAt = o.dbl("started_at"),
        elapsedS = o.dbl("elapsed_s"),
        canStart = if (o.has("can_start") && !o.isNull("can_start")) {
            o.optBoolean("can_start")
        } else {
            !running && blocked == null
        },
        blocked = blocked,
        last = o.optJSONObject("last")?.let(::parseBatchLast),
        nightlyAt = o.str("nightly_at")?.takeIf { it.isNotBlank() },
    )
}

private fun parseBatchLast(o: JSONObject): BatchLast {
    val stats = o.optJSONObject("stats")
    return BatchLast(
        finishedAt = o.dbl("finished_at"),
        origin = o.str("origin"),
        ok = o.optBoolean("ok", true),
        stoppedBy = o.str("stopped_by"),
        durationS = o.dbl("duration_s"),
        stats = stats?.keys()?.asSequence()?.mapNotNull { k -> stats.int(k)?.let { k to it } }?.toMap()
            ?: emptyMap(),
        summary = o.str("summary")?.takeIf { it.isNotBlank() },
    )
}

fun parseBatchStart(body: String): BatchStartResult {
    val o = JSONObject(body)
    return BatchStartResult(
        started = o.optBoolean("started", false),
        reason = o.str("reason"),
        batch = o.optJSONObject("batch")?.let(::parseBatch),
    )
}

fun parseBatchStop(body: String): BatchStopResult {
    val o = JSONObject(body)
    return BatchStopResult(
        stopped = o.optBoolean("stopped", false),
        batch = o.optJSONObject("batch")?.let(::parseBatch),
    )
}
