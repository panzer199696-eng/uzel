package ru.uzel.bridge.core

import com.sun.net.httpserver.HttpServer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.net.InetSocketAddress
import java.net.URLDecoder
import java.util.concurrent.atomic.AtomicInteger

/** Пакет Т, пункт 3: `POST /ingest/call` и ответ `/device/status` с сигналом хвостов. */
class CallUploadTest {

    private lateinit var server: HttpServer
    private val code = AtomicInteger(202)
    @Volatile private var replyBody = ""
    @Volatile private var path: String? = null
    @Volatile private var auth: String? = null
    @Volatile private var rawQuery: String? = null
    @Volatile private var body: ByteArray = ByteArray(0)
    @Volatile private var type: String? = null

    @Before
    fun up() {
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { ex ->
            path = ex.requestURI.path
            rawQuery = ex.requestURI.rawQuery
            auth = ex.requestHeaders.getFirst("Authorization")
            type = ex.requestHeaders.getFirst("Content-Type")
            body = ex.requestBody.readBytes()
            val c = code.get()
            if (c == 204) {
                ex.responseHeaders.add("X-Uzel-Muted", "schedule")
                ex.sendResponseHeaders(204, -1)
            } else {
                val bytes = replyBody.toByteArray(Charsets.UTF_8)
                ex.sendResponseHeaders(c, if (bytes.isEmpty()) -1 else bytes.size.toLong())
                if (bytes.isNotEmpty()) ex.responseBody.use { it.write(bytes) }
            }
            ex.close()
        }
        server.start()
    }

    @After
    fun down() = server.stop(0)

    private fun client(token: String? = null) =
        CoreClient("http://127.0.0.1:${server.address.port}", uid = "phone-1", token = token)

    private fun query(): Map<String, String> = rawQuery.orEmpty().split('&').filter { it.isNotEmpty() }.associate {
        val (k, v) = it.split('=', limit = 2)
        k to URLDecoder.decode(v, "UTF-8")
    }

    private val meta = CallMeta(
        callId = "4875b90b823b721179d5",
        startedAtMs = 1_794_813_000_123L,
        ext = "mp3",
        durationS = 187,
        direction = "in",
        number = "+79990001122",
        name = "Абонент (Фирма Отдел)",
    )

    private fun send(bytes: ByteArray, m: CallMeta = meta, c: CoreClient = client()) =
        c.sendCall(m, bytes.size.toLong()) { bytes.inputStream() }

    @Test
    fun `тело — файл как есть, параметры — по контракту`() {
        code.set(202)
        replyBody = """{"call_id": "4875b90b823b721179d5", "status": "queued"}"""
        val bytes = ByteArray(70_000) { (it % 251).toByte() }
        assertEquals(CallSendResult.QUEUED, send(bytes, c = client(token = "s3cret")))
        assertEquals("/ingest/call", path)
        assertEquals("Bearer s3cret", auth)
        assertEquals("application/octet-stream", type)
        assertArrayEquals(bytes, body)
        assertEquals(
            mapOf(
                "uid" to "phone-1",
                "call_id" to "4875b90b823b721179d5",
                "started_at_ms" to "1794813000123",
                "ext" to "mp3",
                "duration_s" to "187",
                "direction" to "in",
                "number" to "+79990001122",
                "name" to "Абонент (Фирма Отдел)",
            ),
            query(),
        )
    }

    @Test
    fun `необязательные параметры не шлются пустыми`() {
        code.set(202)
        send(byteArrayOf(1), meta.copy(durationS = null, direction = "unknown", number = null, name = null))
        val q = query()
        assertFalse(q.containsKey("duration_s"))
        assertFalse(q.containsKey("number"))
        assertFalse(q.containsKey("name"))
        assertFalse(q.containsKey("token"))
        assertEquals("unknown", q["direction"])
    }

    @Test
    fun `коды ответа`() {
        val cases = mapOf(
            202 to CallSendResult.QUEUED,
            200 to CallSendResult.EXISTS,
            204 to CallSendResult.MUTED,
            400 to CallSendResult.REJECTED,
            413 to CallSendResult.REJECTED,
            // Токен или старое ядро без маршрута — поправимо, значит повторять.
            401 to CallSendResult.FAILED,
            404 to CallSendResult.FAILED,
            500 to CallSendResult.FAILED,
            503 to CallSendResult.FAILED,
        )
        for ((c, expected) in cases) {
            code.set(c)
            replyBody = if (c == 200) """{"call_id": "x", "status": "analysed"}""" else ""
            assertEquals("HTTP $c", expected, send(byteArrayOf(1, 2)))
        }
        assertTrue(CallSendResult.QUEUED.done && CallSendResult.EXISTS.done && CallSendResult.MUTED.done)
        assertFalse(CallSendResult.REJECTED.retry)
        assertTrue(CallSendResult.FAILED.retry)
    }

    @Test
    fun `ядро недоступно — FAILED, без исключения`() {
        val donor = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val port = donor.address.port
        donor.stop(0)
        val dead = CoreClient("http://127.0.0.1:$port", uid = "phone-1")
        assertEquals(CallSendResult.FAILED, dead.sendCall(meta, 1) { byteArrayOf(1).inputStream() })
        // Файл не открылся (удалили между проходами) — тоже FAILED.
        code.set(202)
        assertEquals(CallSendResult.FAILED, client().sendCall(meta, 1) { throw java.io.FileNotFoundException() })
    }

    @Test
    fun `отчёт о состоянии отдаёт сигнал хвостов из ответа`() {
        code.set(200)
        replyBody = """{"ok": true, "tails": {"new": 2, "open": 7, "cards_at": 1794900000.5}}"""
        val r = client().reportStatusReply(55, "opus-16k", true, 10, 0, 0)
        assertTrue(r.delivered)
        assertEquals(TailsSignal(2, 7, 1794900000.5), r.tails)
        assertEquals("/device/status", path)
        // Старая форма по-прежнему работает.
        assertTrue(client().reportStatus(55, "opus-16k", true, 10, 0, 0))

        replyBody = """{"ok": true}"""
        assertNull("ядро 1.0.0", client().reportStatusReply(null, null, false, 0, 0, 0).tails)
        replyBody = "не json"
        val broken = client().reportStatusReply(null, null, false, 0, 0, 0)
        assertTrue("отчёт дошёл, хоть ответ и странный", broken.delivered)
        assertNull(broken.tails)
        code.set(500)
        replyBody = ""
        assertFalse(client().reportStatusReply(null, null, false, 0, 0, 0).delivered)
    }
}
