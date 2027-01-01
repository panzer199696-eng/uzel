package ru.uzel.bridge.core

import com.sun.net.httpserver.HttpServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.net.InetSocketAddress
import java.net.URLDecoder

/**
 * Пакет Т, пункт 3: клиент контракта ядро ⇄ телефон v1 — хвосты, действия,
 * карточки, сигнал «есть новое». Ответы — в точности по ТЗ 16.11.2026.
 */
class TailsApiTest {
    @Test fun focusedTasksStayOutOfWidget() {
        val data = parseTails("""{"items":[$tailJson]}""").items.first()
        val mixed = listOf("personal", "review", "filtered", "new", "open", "delegated", "done", "dismissed").map { data.copy(status=it) }
        assertEquals(listOf("new","open","delegated"), TailView.active(mixed).map { it.status })
        assertEquals(listOf("new"), TailView.fresh(mixed).map { it.status })
    }


    private val tailJson = """
        {"id": 501, "text": "скинуть смету до пятницы", "owner": "me", "person": "Имя Контакта",
         "due": "2026-11-20", "status": "new", "source": "call", "conversation_id": 160,
         "call_id": "a1b2c3d4e5f6", "said_at": 1794813000.0, "summary": "итог разговора одной-двумя фразами"}
    """.trimIndent()

    private val bareTail = """
        {"id": 502, "text": "прислать договор", "owner": "them", "person": null, "due": null,
         "status": "open", "source": "pendant", "conversation_id": null, "call_id": null,
         "said_at": null, "summary": null}
    """.trimIndent()

    @Test
    fun `хвост — полный и с пустыми полями`() {
        val t = parseTails("""{"items": [$tailJson, $bareTail], "counts": {"new": 1, "open": 1, "delegated": 0}}""")
        assertEquals(TailCounts(new = 1, open = 1, delegated = 0), t.counts)
        val full = t.items[0]
        assertEquals(501L, full.id)
        assertEquals("скинуть смету до пятницы", full.text)
        assertTrue(full.mine)
        assertEquals("Имя Контакта", full.person)
        assertEquals("2026-11-20", full.due)
        assertEquals("new", full.status)
        assertEquals("call", full.source)
        assertEquals(160L, full.conversationId)
        assertEquals("a1b2c3d4e5f6", full.callId)
        assertEquals(1794813000.0, full.saidAt!!, 1e-6)
        assertEquals("итог разговора одной-двумя фразами", full.summary)
        val bare = t.items[1]
        assertFalse(bare.mine)
        assertNull("явный null — не строка «null»", bare.person)
        assertNull(bare.due)
        assertNull(bare.conversationId)
        assertNull(bare.callId)
        assertNull(bare.saidAt)
        assertNull(bare.summary)
    }

    @Test
    fun `список без counts и пустой — не падает`() {
        val t = parseTails("""{"items": []}""")
        assertTrue(t.items.isEmpty())
        assertEquals(TailCounts(0, 0, 0), t.counts)
    }

    private val cardsJson = """
        {"cards": [{"conversation_id": 160, "call_id": "a1b2c3d4e5f6", "person": "Имя Контакта",
          "direction": "in", "started_at": 1794813000.0, "duration_s": 187, "summary": "…",
          "analysed_at": 1794900000.0, "tails": [$tailJson]},
          {"conversation_id": 161, "call_id": "f6e5d4c3b2a1", "person": null,
          "direction": "out", "started_at": 1794813500.0, "duration_s": null, "summary": null,
          "analysed_at": 1794900001.5, "tails": []}], "latest": 1794900001.5}
    """.trimIndent()

    @Test
    fun `карточки звонков`() {
        val page = parseCards(cardsJson)
        assertEquals(1794900001.5, page.latest!!, 1e-6)
        val c = page.cards[0]
        assertEquals(160L, c.conversationId)
        assertEquals("a1b2c3d4e5f6", c.callId)
        assertEquals("Имя Контакта", c.person)
        assertEquals("in", c.direction)
        assertEquals(187, c.durationS)
        assertEquals(1, c.tails.size)
        assertNull(page.cards[1].person)
        assertNull(page.cards[1].durationS)
        assertNull(page.cards[1].summary)
        assertNull(parseCards("""{"cards": [], "latest": null}""").latest)
    }

    @Test
    fun `сигнал «есть новое» в статусе ядра`() {
        val st = parseStatus(
            """{"version":"1.1.0","queue":{"pending":0},"db":{},
            "tails":{"new":3,"open":5,"cards_at":1794900000.0}}""",
        )
        assertEquals(TailsSignal(new = 3, open = 5, cardsAt = 1794900000.0), st.tails)
        assertNull(parseStatus("""{"tails":{"new":0,"open":0,"cards_at":null}}""").tails!!.cardsAt)
        assertNull("ядро 1.0.0 — ключа нет", parseStatus("""{"version":"1.0.0"}""").tails)
    }

    // ---- разбор на экран ----

    private fun tail(id: Long, status: String, owner: String = "me", call: String? = "c1", person: String? = "Абонент") =
        Tail(id, "дело $id", owner, person, null, status, "call", 1, call, 1000.0 + id, "итог $call")

    @Test
    fun `новые группируются по звонку в порядке ядра`() {
        val items = listOf(
            tail(1, "new", call = "c2"),
            tail(2, "new", call = "c1"),
            tail(3, "new", owner = "them", call = "c2"),
            tail(4, "open"),
            tail(5, "new", call = null, person = null),
        )
        val groups = groupByCall(TailView.fresh(items))
        assertEquals(listOf("c2", "c1", null), groups.map { it.callId })
        assertEquals(listOf(1L, 3L), groups[0].items.map { it.id })
        assertEquals("итог c2", groups[0].summary)
        assertEquals("Абонент", groups[0].person)
    }

    @Test
    fun `мои и мне должны — взятые и порученные`() {
        val items = listOf(
            tail(1, "new"),
            tail(2, "open"),
            tail(3, "delegated"),
            tail(4, "open", owner = "them"),
            tail(5, "done"),
            tail(6, "dismissed"),
        )
        assertEquals(listOf(1L), TailView.fresh(items).map { it.id })
        assertEquals(listOf(2L, 3L), TailView.mine(items).map { it.id })
        assertEquals(listOf(4L), TailView.theirs(items).map { it.id })
    }

    @Test
    fun `карточки-уведомления — точка отсчёта, рост, только с хвостами`() {
        // Разобранных звонков ещё не было: точка отсчёта — ноль, и первая же карточка не потеряется.
        assertEquals(CardWatch.Step.Baseline(0.0), CardWatch.step(seen = null, signal = null))
        assertEquals(CardWatch.Step.Nothing, CardWatch.step(seen = 0.0, signal = null))
        assertEquals(CardWatch.Step.Fetch(since = 0.0), CardWatch.step(seen = 0.0, signal = 100.0))
        assertEquals("первый сигнал — точка отсчёта, без лавины старого", CardWatch.Step.Baseline(100.0), CardWatch.step(null, 100.0))
        assertEquals(CardWatch.Step.Nothing, CardWatch.step(100.0, 100.0))
        assertEquals(CardWatch.Step.Nothing, CardWatch.step(100.0, 90.0))
        assertEquals(CardWatch.Step.Nothing, CardWatch.step(100.0, null))
        assertEquals(CardWatch.Step.Fetch(since = 100.0), CardWatch.step(100.0, 100.5))
        val page = parseCards(cardsJson)
        assertEquals(listOf(160L), CardWatch.notifiable(page.cards).map { it.conversationId })
        val card = page.cards.first { it.tails.isNotEmpty() }
        val tail = card.tails.first()
        val separate = listOf("personal", "review", "filtered", "dismissed", "done").map { tail.copy(status = it) }
        assertEquals(0, CardWatch.notifiable(listOf(card.copy(tails = separate))).size)
        val mixed = card.copy(tails = separate + tail.copy(status = "new"))
        assertEquals(listOf("new"), CardWatch.notifiable(listOf(mixed)).single().tails.map { it.status })
    }

    // ---- против настоящего HTTP-сервера из JDK ----

    private lateinit var server: HttpServer
    private var lastMethod: String? = null
    private var lastQuery: String? = null
    private var lastBody: String? = null
    private var lastAuth: String? = null
    private var lastType: String? = null

    @Before
    fun up() {
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { ex ->
            lastMethod = ex.requestMethod
            lastQuery = ex.requestURI.rawQuery
            lastAuth = ex.requestHeaders.getFirst("Authorization")
            lastType = ex.requestHeaders.getFirst("Content-Type")
            lastBody = ex.requestBody.readBytes().toString(Charsets.UTF_8)
            val path = ex.requestURI.path
            val (code, body) = when {
                path == "/ui/api/tails" -> 200 to """{"items": [$tailJson], "counts": {"new": 1, "open": 0, "delegated": 0}}"""
                path == "/ui/api/tails/501/action" && lastBody!!.contains("\"bogus\"") -> 400 to """{"detail":"x"}"""
                path == "/ui/api/tails/501/action" -> 200 to """{"item": ${tailJson.replace("\"new\"", "\"open\"")}}"""
                path == "/ui/api/cards" -> 200 to cardsJson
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

    private fun api() = CoreApi("http://127.0.0.1:${server.address.port}", "s3cret")

    private fun query(): Map<String, String> = lastQuery.orEmpty().split('&').filter { it.isNotEmpty() }.associate {
        val (k, v) = it.split('=', limit = 2)
        k to URLDecoder.decode(v, "UTF-8")
    }

    @Test
    fun `список — GET с фильтрами`() {
        val r = api().tails()
        assertEquals("GET", lastMethod)
        assertEquals("Bearer s3cret", lastAuth)
        assertEquals(mapOf("status" to "active", "source" to "call", "limit" to "200"), query())
        assertEquals(501L, (r as ApiResult.Ok).value.items.single().id)
        api().tails(status = "all", source = "pendant", limit = 5)
        assertEquals(mapOf("status" to "all", "source" to "pendant", "limit" to "5"), query())
    }

    @Test
    fun `действие — POST с JSON, ответ — обновлённый хвост`() {
        val r = api().tailAction(501, TailAction.ACCEPT)
        assertEquals("POST", lastMethod)
        assertEquals("""{"action":"accept"}""", lastBody)
        assertTrue(lastType!!.startsWith("application/json"))
        assertEquals("open", (r as ApiResult.Ok).value.status)
        assertEquals(
            listOf("accept", "dismiss", "delegate", "done", "reopen", "flip"),
            TailAction.entries.map { it.wire },
        )
    }

    @Test
    fun `С1–С3 — «Поменять сторону» шлёт flip, ответ — тот же хвост с другой стороной`() {
        val r = api().tailAction(501, TailAction.FLIP)
        assertEquals("""{"action":"flip"}""", lastBody)
        assertTrue(r is ApiResult.Ok)
        // Раскладка: новый хвост после смены стороны остаётся в «Новых», открытый — переезжает.
        val fresh = tail(7, "new", owner = "me")
        val flippedFresh = fresh.copy(owner = "them")
        assertEquals(listOf(7L), TailView.fresh(listOf(flippedFresh)).map { it.id })
        val open = tail(8, "open", owner = "me")
        assertEquals(listOf(8L), TailView.mine(listOf(open)).map { it.id })
        assertEquals(listOf(8L), TailView.theirs(listOf(open.copy(owner = "them"))).map { it.id })
        assertTrue(TailView.mine(listOf(open.copy(owner = "them"))).isEmpty())
    }

    @Test
    fun `С4 — нет связи с ПК — OFFLINE, а не исключение`() {
        val donor = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val port = donor.address.port
        donor.stop(0)
        val r = CoreApi("http://127.0.0.1:$port").tailAction(501, TailAction.FLIP)
        assertEquals(FailReason.OFFLINE, (r as ApiResult.Fail).reason)
    }

    @Test
    fun `действие — неизвестный id и плохое действие`() {
        val missing = api().tailAction(999, TailAction.DONE)
        assertEquals(FailReason.NOT_FOUND, (missing as ApiResult.Fail).reason)
        // 400 ядро вернёт на неизвестное действие; клиентские действия все известны,
        // но ответ всё равно должен стать Fail, а не исключением.
        val bad = api().postJson("/ui/api/tails/501/action", """{"action":"bogus"}""")
        assertEquals(400, (bad as ApiResult.Fail).code)
    }

    @Test
    fun `карточки — since без экспоненты`() {
        val r = api().cards(since = 1794900000.25)
        assertEquals("GET", lastMethod)
        val q = query()
        assertEquals("20", q["limit"])
        assertFalse("1.79E9 ядро не разберёт", q["since"]!!.contains('E'))
        assertEquals(1794900000.25, q["since"]!!.toDouble(), 1e-6)
        assertEquals(2, (r as ApiResult.Ok).value.cards.size)
    }
}
