package ru.uzel.bridge.core

import com.sun.net.httpserver.HttpServer
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.net.InetSocketAddress

class CoreApiTest {

    // Ответ /ui/api/day в точности такой, как отдаёт ядро 23.10.2026.
    private val dayJson = """
        {"date":"2026-10-23","conversations":[{"id":60,"started_at":1792737199.313,
        "ended_at":1792737797.76,"started":"13:33","ended":"13:43","duration":"9 мин",
        "status":"noise","summary":null,"tags":["вид:дело"],"participants":[],
        "utterances":43,"facts":1,"tasks":2}],
        "facts":[{"id":5,"text":"Договорились: КП до пятницы","said":"13:35","conversation_id":60}],
        "tasks":[{"id":9,"text":"Запросить КП","assignee":null,"due":"","status":"open",
        "exported":false,"conversation_id":60}],
        "totals":{"conversations":1,"facts":1,"tasks":1,"speech":"21 мин"}}
    """.trimIndent()

    @Test
    fun `лента дня разбирается, null не превращается в строку`() {
        val day = parseDay(dayJson)
        assertEquals("2026-10-23", day.date)
        assertEquals("21 мин", day.speech)
        val c = day.conversations.single()
        assertEquals(60L, c.id)
        assertNull(c.summary)
        assertEquals(listOf("вид:дело"), c.tags)
        assertEquals(2, c.tasks)
        val t = day.tasks.single()
        assertNull(t.assignee)
        assertNull("пустой срок — не срок", t.due)
        assertEquals(60L, t.conversationId)
        assertEquals("13:35", day.facts.single().said)
        assertNull(day.error)
    }

    @Test
    fun `приватность — русские ключи ответа ядра`() {
        val on = parsePrivacy("""{"запись":"идёт","причина":"разрешено","код":"allowed","до":null}""")
        assertTrue(on.recording)
        assertNull(on.until)
        val off = parsePrivacy("""{"запись":"выключена","причина":"вручную","код":"muted","до":"2026-10-23T18:10:00"}""")
        assertFalse(off.recording)
        assertEquals("2026-10-23T18:10:00", off.until)
    }

    @Test
    fun `приватность — значения на языке ядра, решение по машинному коду`() {
        // Ядро с английским интерфейсом отдаёт «off», а не «выключена» (27.10.2026).
        val off = parsePrivacy("""{"запись":"off","причина":"manual pause","код":"manual","до":null}""")
        assertFalse(off.recording)
        val on = parsePrivacy("""{"запись":"on","причина":"allowed","код":"allowed","до":null}""")
        assertTrue(on.recording)
        val schedule = parsePrivacy("""{"запись":"выключена","причина":"x","код":"schedule","до":null}""")
        assertFalse(schedule.recording)
        // Старое ядро без кода — по-прежнему по слову.
        assertFalse(parsePrivacy("""{"запись":"выключена"}""").recording)
    }

    @Test
    fun `разговор с расшифровкой и поиск`() {
        val d = parseConversation(
            """{"id":7,"started_at":1,"ended_at":2,"started":"10:00","ended":"10:05","duration":"5 мин",
            "status":"closed","summary":"Про кирпич","tags":[],"participants":["Пётр"],"utterances":2,
            "facts":[],"tasks":[],"transcript":[{"id":1,"started":"10:00:01","speaker":null,
            "text":"привет","status":"done","reject_reason":null,"is_private":true}]}""",
        )
        assertEquals("Про кирпич", d.card.summary)
        assertEquals(listOf("Пётр"), d.card.participants)
        assertTrue(d.transcript.single().isPrivate)
        assertNull(d.transcript.single().speaker)

        val s = parseSearch(
            """{"origin":"смысловым поиском","query":"кирпич","results":[{"utterance_id":3,
            "conversation_id":7,"started":"23.10 10:00","speaker":null,"text":"про облицовку",
            "score":0.71,"is_private":false},{"utterance_id":4,"conversation_id":null,
            "started":"23.10 10:01","speaker":"Я","text":"ещё","score":null,"is_private":false}]}""",
        )
        assertEquals(2, s.hits.size)
        assertEquals(0.71, s.hits[0].score!!, 1e-9)
        assertNull(s.hits[1].score)
        assertNull(s.hits[1].conversationId)
    }

    // ---- расшифровка по кнопке (ядро 1.0.0, ключ `batch` в /ui/api/status) ----

    private val idleBatch = """
        {"running":false,"origin":null,"stage":null,"done":null,"total":null,
        "started_at":null,"elapsed_s":null,"can_start":true,"blocked":null,
        "last":{"finished_at":1794268440.5,"origin":"nightly","ok":true,"stopped_by":null,
        "duration_s":840.2,"stats":{"transcribed":120,"conversations":5,"analysed":4,
        "exported_tasks":3,"failed":0},
        "summary":"Расшифровка готова: расшифровано реплик 120, собрано разговоров 5"},
        "nightly_at":"02:00"}
    """.trimIndent()

    private fun statusWith(batch: String?) =
        """{"version":"1.0.0","queue":{"pending":2},"db":{"conversations":5,"tasks":3,"facts":7},""" +
            (if (batch != null) """"batch":$batch,""" else "") +
            """"privacy":{"запись":"идёт","причина":"разрешено","код":"allowed","до":null}}"""

    @Test
    fun `расшифровка — полный ответ ядра в покое`() {
        val st = parseStatus(statusWith(idleBatch))
        assertEquals("1.0.0", st.version)
        val b = st.batch!!
        assertFalse(b.running)
        assertNull("явный null — не строка «null»", b.origin)
        assertNull(b.stage)
        assertNull(b.done)
        assertNull(b.total)
        assertNull(b.progress)
        assertNull(b.startedAt)
        assertNull(b.elapsedS)
        assertTrue(b.canStart)
        assertNull(b.blocked)
        assertEquals("02:00", b.nightlyAt)
        val last = b.last!!
        assertEquals(1794268440.5, last.finishedAt!!, 1e-6)
        assertEquals(1794268440500L, last.finishedAtMs)
        assertEquals("nightly", last.origin)
        assertTrue(last.ok)
        assertNull(last.stoppedBy)
        assertEquals(840.2, last.durationS!!, 1e-9)
        assertEquals(120, last.stats["transcribed"])
        assertEquals(3, last.stats["exported_tasks"])
        assertEquals("Расшифровка готова: расшифровано реплик 120, собрано разговоров 5", last.summary)
    }

    @Test
    fun `расшифровка идёт — этап, прогресс, кто запустил`() {
        val st = parseStatus(
            statusWith(
                """{"running":true,"origin":"manual","stage":"transcribe","done":40,"total":160,
                "started_at":1794300000.25,"elapsed_s":190.7,"can_start":false,"blocked":null,
                "last":null,"nightly_at":null}""",
            ),
        )
        val b = st.batch!!
        assertTrue(b.running)
        assertEquals("manual", b.origin)
        assertEquals("transcribe", b.stage)
        assertEquals(40, b.done)
        assertEquals(160, b.total)
        assertEquals(0.25f, b.progress!!, 1e-6f)
        assertEquals(3, b.elapsedMinutes)
        assertFalse(b.canStart)
        assertNull(b.last)
        assertNull(b.nightlyAt)
    }

    @Test
    fun `расшифровка — этап без чисел и неполный ответ`() {
        // Этап без счётчика: прогресса нет, индикатор неопределённый.
        val b = parseBatch(JSONObject("""{"running":true,"origin":"nightly","stage":"stitch","done":null,"total":null}"""))
        assertNull(b.progress)
        assertNull(b.elapsedMinutes)
        // can_start нет — выводится из running/blocked.
        assertFalse(b.canStart)
        assertTrue(parseBatch(JSONObject("{}")).canStart)
        assertFalse(parseBatch(JSONObject("""{"blocked":"stop_file"}""")).canStart)
        // total = 0 — деления на ноль нет, прогресса тоже.
        assertNull(parseBatch(JSONObject("""{"running":true,"done":0,"total":0}""")).progress)
        // last без stats и без finished_at — не падает.
        val last = parseBatch(JSONObject("""{"last":{"ok":false,"stats":null}}""")).last!!
        assertFalse(last.ok)
        assertTrue(last.stats.isEmpty())
        assertNull(last.finishedAtMs)
        assertNull(last.summary)
    }

    @Test
    fun `старое ядро без batch — кнопки нет`() {
        assertNull(parseStatus(statusWith(null)).batch)
        assertNull(parseStatus(statusWith("null")).batch)
    }

    @Test
    fun `ответ start — уже идёт`() {
        val r = parseBatchStart(
            """{"started":false,"reason":"already_running","batch":{"running":true,"origin":"nightly",
            "stage":"analyse","done":1,"total":4,"can_start":false}}""",
        )
        assertFalse(r.started)
        assertEquals("already_running", r.reason)
        assertEquals("analyse", r.batch!!.stage)
        val ok = parseBatchStart("""{"started":true,"reason":null,"batch":$idleBatch}""")
        assertTrue(ok.started)
        assertNull(ok.reason)
        val stop = parseBatchStop("""{"stopped":false,"batch":null}""")
        assertFalse(stop.stopped)
        assertNull(stop.batch)
    }

    // ---- против настоящего HTTP-сервера из JDK ----

    private lateinit var server: HttpServer
    private var lastAuth: String? = null
    private var lastMethod: String? = null

    @Before
    fun up() {
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { ex ->
            lastAuth = ex.requestHeaders.getFirst("Authorization")
            lastMethod = ex.requestMethod
            val path = ex.requestURI.path
            val (code, body) = when {
                lastAuth != "Bearer s3cret" -> 401 to """{"detail":"нет"}"""
                path == "/ui/api/day" -> 200 to dayJson
                path == "/ui/api/live" && ex.requestURI.rawQuery == "with_utterances=true" ->
                    200 to """{"minutes":30,"pending":1,"truncated":false,"transcript":[{"id":7,"text":"Смета готова","started":"11:35:12","source":"call"},{"id":8,"text":"Скрыто","is_private":true}]}"""
                path == "/privacy/mute" -> 200 to """{"запись":"выключена","причина":"x","код":"muted","до":"2026-10-23T18:00:00"}"""
                path == "/ui/api/batch/start" && lastMethod == "POST" ->
                    200 to """{"started":false,"reason":"stop_file","batch":{"running":false,"can_start":false,"blocked":"stop_file"}}"""
                path == "/ui/api/batch/stop" && lastMethod == "POST" ->
                    200 to """{"stopped":true,"batch":{"running":false,"can_start":true}}"""
                else -> 404 to "{}"
            }
            val bytes = body.toByteArray(Charsets.UTF_8)
            ex.sendResponseHeaders(code, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        server.start()
    }

    @After
    fun down() = server.stop(0)

    private fun url() = "http://127.0.0.1:${server.address.port}/"

    @Test
    fun `новое ядро явно разрешает открыть свежую речь`() {
        assertFalse(parseDay(dayJson).freshText)
        assertTrue(parseDay("""{"fresh_text":true}""").freshText)
        val r = CoreApi(url(), "s3cret").recentSpeech()
        assertTrue(r is ApiResult.Ok)
        val data = (r as ApiResult.Ok).value
        assertEquals(1, data.pending)
        assertEquals("Смета готова", data.lines.single().text)
        assertEquals("11:35:12", data.lines.single().started)
        assertTrue(data.lines.single().call)
        assertFalse(data.truncated)
        assertEquals("Bearer s3cret", lastAuth)
    }

    @Test
    fun `при отказе сервера текст недоступен`() {
        val response = CoreApi(url(), "").recentSpeech()
        assertEquals(FailReason.UNAUTHORIZED, (response as ApiResult.Fail).reason)
    }

    @Test
    fun `токен уходит заголовком, ответ разбирается`() {
        val r = CoreApi(url(), "s3cret").day()
        assertTrue(r is ApiResult.Ok)
        assertEquals("Bearer s3cret", lastAuth)
        assertEquals(1, (r as ApiResult.Ok).value.conversations.size)
    }

    @Test
    fun `без токена — понятная причина, а не исключение`() {
        val r = CoreApi(url(), "").day()
        assertTrue(r is ApiResult.Fail)
        assertEquals(401, (r as ApiResult.Fail).code)
        // Текст причины — в ресурсах приложения на языке телефона, здесь — код.
        assertEquals(FailReason.UNAUTHORIZED, r.reason)
    }

    @Test
    fun `заглушка — POST`() {
        val r = CoreApi(url(), "s3cret").mute(10)
        assertEquals("POST", lastMethod)
        assertFalse((r as ApiResult.Ok).value.recording)
    }

    @Test
    fun `запуск и остановка расшифровки — POST с токеном`() {
        val api = CoreApi(url(), "s3cret")
        val start = api.startBatch()
        assertEquals("POST", lastMethod)
        assertEquals("Bearer s3cret", lastAuth)
        val s = (start as ApiResult.Ok).value
        assertFalse(s.started)
        assertEquals("stop_file", s.reason)
        assertEquals("stop_file", s.batch!!.blocked)
        val stop = (api.stopBatch() as ApiResult.Ok).value
        assertEquals("POST", lastMethod)
        assertTrue(stop.stopped)
        assertTrue(stop.batch!!.canStart)
    }

    @Test
    fun `ядро выключено — Fail без исключения`() {
        val dead = "http://127.0.0.1:1/"
        val r = CoreApi(dead, null, timeoutMs = 500).status()
        assertTrue(r is ApiResult.Fail)
    }

    @Test
    fun `битый JSON — Fail, а не падение экрана`() {
        val r: ApiResult<String> = ApiResult.Ok("не json")
        assertTrue(r.map(::parseDay) is ApiResult.Fail)
    }
}
