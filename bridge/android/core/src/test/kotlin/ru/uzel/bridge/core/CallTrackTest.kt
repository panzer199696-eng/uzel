package ru.uzel.bridge.core

import com.sun.net.httpserver.HttpServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.net.InetSocketAddress
import java.time.LocalDate
import java.time.ZoneId

/**
 * ТЗ 23.11.2026, раздел 3 и контракт v2, пп. 2–3: быстрая дорожка для
 * звонка на телефоне — карточка в «Дне» до доставки (D2), запуск разбора,
 * отказ (D3), ход и ошибка с повтором (D4).
 */
class CallTrackTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val zone: ZoneId = ZoneId.of("Europe/Moscow")

    // ---- разбор ответов ----

    @Test
    fun `состояние звонка — полное и с пустыми полями`() {
        val s = parseCallState(
            """{"call_id": "a1b2c3d4e5f6a7b8c9d0", "status": "failed", "error": "декодер не открыл файл",
            "conversation_id": null, "summary": null, "can_process": true, "reason": null, "message": null}""",
        )
        assertEquals("a1b2c3d4e5f6a7b8c9d0", s.callId)
        assertEquals("failed", s.status)
        assertEquals("декодер не открыл файл", s.error)
        assertNull(s.conversationId)
        assertNull("явный null — не строка «null»", s.summary)
        assertTrue(s.canProcess)
        assertNull(s.reason)
        val done = parseCallState(
            """{"call_id": "x1", "status": "analysed", "error": null, "conversation_id": 160,
            "summary": "Договорились о заявке", "can_process": false, "reason": "gpu_busy",
            "message": "Видеокарта занята. Повторите запуск, когда она освободится."}""",
        )
        assertEquals(160L, done.conversationId)
        assertEquals("Договорились о заявке", done.summary)
        assertFalse(done.canProcess)
        assertEquals("gpu_busy", done.reason)
        assertEquals("Видеокарта занята. Повторите запуск, когда она освободится.", done.message)
    }

    @Test
    fun `ответ запуска — 202 и 409`() {
        assertEquals(ProcessStart(true, null, null), parseProcessStart("""{"started": true}"""))
        assertEquals(ProcessStart(true, null, null), parseProcessStart("", startedByDefault = true))
        val refused = parseProcessStart("""{"started": false, "reason": "gpu_busy", "message": "Видеокарта занята."}""")
        assertFalse(refused.started)
        assertEquals("gpu_busy", refused.reason)
        assertEquals("Видеокарта занята.", refused.message)
    }

    // ---- против настоящего HTTP-сервера из JDK ----

    private lateinit var server: HttpServer
    private var lastMethod: String? = null
    private var lastPath: String? = null
    private var processCode = 202
    private var processBody = """{"started": true}"""

    @Before
    fun up() {
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { ex ->
            lastMethod = ex.requestMethod
            lastPath = ex.requestURI.path
            ex.requestBody.readBytes()
            val (code, body) = when (ex.requestURI.path) {
                "/ui/api/calls/c0ffee0000c0ffee0000" -> 200 to
                    """{"call_id": "c0ffee0000c0ffee0000", "status": "processing", "error": null,
                    "conversation_id": null, "summary": null, "can_process": false, "reason": null, "message": null}"""
                "/ui/api/calls/c0ffee0000c0ffee0000/process" -> processCode to processBody
                else -> 404 to """{"detail": "not found"}"""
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

    @Test
    fun `состояние — GET, неизвестный звонок — NOT_FOUND`() {
        val r = api().callState("c0ffee0000c0ffee0000")
        assertEquals("GET", lastMethod)
        assertEquals("processing", (r as ApiResult.Ok).value.status)
        val missing = api().callState("deadbeefdeadbeefdead")
        assertEquals(FailReason.NOT_FOUND, (missing as ApiResult.Fail).reason)
    }

    @Test
    fun `запуск — 202 начат, 409 отказ с текстом ядра, 404 нет звонка`() {
        val ok = api().processCall("c0ffee0000c0ffee0000")
        assertEquals("POST", lastMethod)
        assertEquals("/ui/api/calls/c0ffee0000c0ffee0000/process", lastPath)
        assertTrue((ok as ApiResult.Ok).value.started)

        processCode = 409
        processBody = """{"started": false, "reason": "gpu_busy", "message": "Видеокарта занята. Повторите запуск, когда она освободится."}"""
        val refused = (api().processCall("c0ffee0000c0ffee0000") as ApiResult.Ok).value
        assertFalse("D3: сам не стартует", refused.started)
        assertEquals("gpu_busy", refused.reason)
        assertEquals("Видеокарта занята. Повторите запуск, когда она освободится.", refused.message)

        processBody = "не json"
        assertEquals(FailReason.BAD_RESPONSE, (api().processCall("c0ffee0000c0ffee0000") as ApiResult.Fail).reason)

        val missing = api().processCall("deadbeefdeadbeefdead")
        assertEquals(FailReason.NOT_FOUND, (missing as ApiResult.Fail).reason)
    }

    @Test
    fun `ядро недоступно — OFFLINE`() {
        val donor = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val port = donor.address.port
        donor.stop(0)
        val dead = CoreApi("http://127.0.0.1:$port")
        assertEquals(FailReason.OFFLINE, (dead.processCall("c0ffee0000c0ffee0000") as ApiResult.Fail).reason)
        assertEquals(FailReason.OFFLINE, (dead.callState("c0ffee0000c0ffee0000") as ApiResult.Fail).reason)
    }

    // ---- что показать в карточке ----

    private fun state(status: String, canProcess: Boolean = true, conv: Long? = null, reason: String? = null) =
        CallState("c1", status, error = null, conversationId = conv, summary = null, canProcess = canProcess, reason = reason, message = null)

    @Test
    fun `D2 — до доставки ждём запись, кнопка недоступна`() {
        // Что бы ни говорил ПК, пока телефон не подтвердил доставку — ждём.
        for (remote in listOf(CallRemote.Unknown, CallRemote.Offline, CallRemote.Missing, CallRemote.Known(state("queued")))) {
            val v = callCardView(delivered = false, remote = remote)
            assertEquals(CallCardKind.WAIT_UPLOAD, v.kind)
            assertEquals(CallButton.PROCESS, v.button)
            assertFalse(v.enabled)
        }
    }

    @Test
    fun `после доставки — кнопка «Разобрать звонок сейчас» доступна`() {
        val v = callCardView(true, CallRemote.Known(state("queued")))
        assertEquals(CallCardKind.READY, v.kind)
        assertEquals(CallButton.PROCESS, v.button)
        assertTrue(v.enabled)
        assertEquals("расшифрован, но не разобран — тоже можно", CallCardKind.READY, callCardView(true, CallRemote.Known(state("transcribed"))).kind)
        val blocked = callCardView(true, CallRemote.Known(state("queued", canProcess = false, reason = "already_running")))
        assertEquals(CallCardKind.READY, blocked.kind)
        assertFalse("ядро сказало «нельзя» — кнопка гаснет", blocked.enabled)
    }

    @Test
    fun `ход, итог, ошибка и повтор`() {
        val running = callCardView(true, CallRemote.Known(state("processing", canProcess = false)))
        assertEquals(CallCardKind.PROCESSING, running.kind)
        assertEquals(CallButton.NONE, running.button)
        assertTrue(running.polling)

        val done = callCardView(true, CallRemote.Known(state("analysed", canProcess = false, conv = 160)))
        assertEquals(CallCardKind.DONE, done.kind)
        assertEquals(CallButton.OPEN, done.button)
        assertTrue(done.enabled)
        assertFalse(done.polling)
        assertFalse("итога без разговора не открыть", callCardView(true, CallRemote.Known(state("analysed", conv = null))).enabled)

        val failed = callCardView(true, CallRemote.Known(state("failed")))
        assertEquals(CallCardKind.FAILED, failed.kind)
        assertEquals(CallButton.RETRY, failed.button)
        assertTrue(failed.enabled)

        assertEquals(CallCardKind.EMPTY, callCardView(true, CallRemote.Known(state("empty"))).kind)
        assertEquals(CallButton.NONE, callCardView(true, CallRemote.Known(state("empty"))).button)
        assertEquals("неизвестный статус (ядро новее)", CallCardKind.UNKNOWN, callCardView(true, CallRemote.Known(state("weird"))).kind)
    }

    @Test
    fun `доставлен, но ПК молчит или не знает звонка`() {
        assertEquals(CallCardKind.CHECKING, callCardView(true, CallRemote.Unknown).kind)
        val off = callCardView(true, CallRemote.Offline)
        assertEquals(CallCardKind.OFFLINE, off.kind)
        assertFalse(off.enabled)
        assertEquals("ядро старше 1.2.0", CallCardKind.OLD_CORE, callCardView(true, CallRemote.Missing).kind)
    }

    // ---- журнал найденных звонков ----

    private fun meta(id: String, startedAt: Long, name: String? = "Абонент") =
        CallMeta(id, startedAt, "mp3", 187, "in", "+70000000000", name)

    @Test
    fun `журнал найденного — по дням, переживает перезапуск, старое чистится`() {
        val file = tmp.root.resolve("calls-ledger.json")
        var now = java.time.ZonedDateTime.of(2026, 11, 23, 15, 0, 0, 0, zone).toInstant().toEpochMilli()
        val ledger = CallLedger(file) { now }
        val day23 = java.time.ZonedDateTime.of(2026, 11, 23, 14, 0, 0, 0, zone).toInstant().toEpochMilli()
        val day22 = day23 - 24 * 3_600_000L
        ledger.record(listOf(meta("aaaa", day23 + 60_000) to "Абонент-2611231401.mp3", meta("bbbb", day22) to "Абонент-2611221400.mp3"))
        ledger.record(listOf(meta("cccc", day23, name = null) to "+70000000000-2611231400.mp3"))
        assertEquals(listOf("cccc", "aaaa"), ledger.onDay(LocalDate.of(2026, 11, 23), zone).map { it.callId })

        val reread = CallLedger(file) { now }
        val e = reread.onDay(LocalDate.of(2026, 11, 22), zone).single()
        assertEquals("bbbb", e.callId)
        assertEquals("Абонент", e.name)
        assertEquals("+70000000000", e.number)
        assertEquals(187L, e.durationS)
        assertEquals("Абонент-2611221400.mp3", e.fileName)

        // Через 15 суток запись старше двух недель выпадает при следующей записи.
        now += 15L * 24 * 3_600_000
        reread.record(listOf(meta("dddd", now) to "x-2612081500.mp3"))
        assertTrue(CallLedger(file) { now }.onDay(LocalDate.of(2026, 11, 22), zone).isEmpty())
    }

    @Test
    fun `журнал найденного — битый файл не роняет`() {
        val file = tmp.root.resolve("calls-ledger.json")
        file.writeText("{битый", Charsets.UTF_8)
        val ledger = CallLedger(file)
        assertTrue(ledger.onDay(LocalDate.of(2026, 11, 23), zone).isEmpty())
        ledger.record(listOf(meta("aaaa", System.currentTimeMillis()) to "a.mp3"))
        assertEquals(1, CallLedger(file).all().size)
    }

    @Test
    fun `проход синхронизации отдаёт найденные звонки — дописанные и доставленные, без приватных`() {
        val journal = CallJournal(tmp.root.resolve("journal.json"))
        val tracker = StabilityTracker(quietMs = 10_000)
        val t0 = java.time.ZonedDateTime.of(2026, 11, 23, 14, 0, 0, 0, zone).toInstant().toEpochMilli()
        val growing = Recording("1", "Абонент-2611231400.mp3", 1000, t0)
        val sent = Recording("2", "Абонент-2611231300.mp3", 2000, t0)
        val muted = Recording("3", "Абонент-2611231200.mp3", 3000, t0)
        journal.markSent(callId(sent.fileName, sent.size), sent.fileName, CallJournal.SENT)
        journal.markSent(callId(muted.fileName, muted.size), muted.fileName, CallJournal.MUTED)

        val first = planCalls(listOf(growing, sent, muted), 0, journal, tracker, emptyList(), t0, zone)
        assertEquals("недописанный ещё не найден", listOf(callId(sent.fileName, sent.size)), first.found.map { it.meta.callId })

        val second = planCalls(listOf(growing, sent, muted), 0, journal, tracker, emptyList(), t0 + 10_000, zone)
        assertEquals(
            setOf(callId(growing.fileName, growing.size), callId(sent.fileName, sent.size)),
            second.found.map { it.meta.callId }.toSet(),
        )
        assertEquals(1, second.ready.size)
    }
}
