package ru.uzel.bridge.core

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import java.io.File
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** Тесты связки клиент + спул (ТЗ P8, пункт 6). */
class UploaderTest {

    private lateinit var server: HttpServer
    private lateinit var spool: DiskSpool
    private lateinit var uploader: Uploader
    private lateinit var dir: File

    /** Очередь кодов ответов; пустая — отвечаем 202. */
    private val queries = ConcurrentLinkedQueue<String>()
    private val responses = ConcurrentLinkedQueue<Int>()
    private val entered = CountDownLatch(1)
    private val release = CountDownLatch(1)
    @Volatile private var delayFirst = false
    private val bodies = ConcurrentLinkedQueue<ByteArray>()

    @Before
    fun setUp() {
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange: HttpExchange ->
            queries.add(exchange.requestURI.rawQuery.orEmpty())
            bodies.add(exchange.requestBody.readBytes())
            if (delayFirst) {
                delayFirst = false
                entered.countDown()
                release.await(5, TimeUnit.SECONDS)
            }
            val code = responses.poll() ?: 202
            exchange.sendResponseHeaders(code, -1)
            exchange.close()
        }
        server.start()

        dir = Files.createTempDirectory("uzel-uploader-test").toFile()
        spool = DiskSpool(dir)
        uploader = Uploader(
            client = CoreClient(baseUrl = "http://127.0.0.1:${server.address.port}", uid = "phone-1"),
            spool = spool,
        )
    }

    @After
    fun tearDown() {
        server.stop(0)
        dir.deleteRecursively()
    }

    @Test
    fun foregroundAndRecorderDoNotReplayTheSameChunk() {
        val foreground = Uploader(CoreClient("http://127.0.0.1:${server.address.port}", "phone-1"), spool)
        spool.add(byteArrayOf(42), SpoolMeta(999))
        delayFirst = true
        val first = thread { foreground.flush() }
        try {
            assertEquals(true, entered.await(3, TimeUnit.SECONDS))
            val second = thread { uploader.flush() }
            val deadline = System.nanoTime() + 700_000_000L
            while (second.state != Thread.State.BLOCKED && second.isAlive && System.nanoTime() < deadline) Thread.sleep(5)
            val added = CountDownLatch(1)
            val writer = thread { spool.add(byteArrayOf(43), SpoolMeta(1000)); added.countDown() }
            assertEquals("disk cannot wait for the network", true, added.await(1, TimeUnit.SECONDS))
            release.countDown()
            listOf(first, second, writer).forEach { it.join(4000) }
            uploader.flush()
            assertEquals(listOf(42, 43), bodies.map { it[0].toInt() })
            assertEquals(0, spool.count())
        } finally {
            release.countDown()
            first.join(4000)
        }
    }

    @Test
    fun temporaryErrorsKeepDataForRetry() {
        for (code in listOf(401, 403, 404, 408, 425, 429, 502, 503)) {
            responses.add(code)
            assertEquals("HTTP $code", SendResult.FAILED, uploader.submit(byteArrayOf(3), 101L))
            responses.add(code)
            assertEquals(0, uploader.flush())
            assertEquals(1, spool.count())
            assertEquals(1, uploader.flush())
            assertEquals(0, spool.count())
        }
        assertEquals(0, uploader.dropped)
    }

    @Test
    fun delayedAudioIsMarkedEvenIfOldClientLostTimestamp() {
        spool.add(byteArrayOf(3))
        spool.add(byteArrayOf(4), SpoolMeta(12345L))
        responses.add(204)
        assertEquals(1, uploader.flush())
        assertEquals(1, uploader.muted)
        assertEquals(0, spool.count())
        org.junit.Assert.assertTrue(queries.poll().contains("spooled=true"))
        val second = queries.poll()
        org.junit.Assert.assertTrue(second.contains("device_time_ms=12345"))
        org.junit.Assert.assertTrue(second.contains("spooled=true"))
    }

    @Test
    fun afterOutageOldestGoesFirstAndTemporaryErrorsWait() {
        val retry = UploadRetry()
        var now = 0L
        fun tick(n: Int?) = uploader.deliver(
            n?.let { AudioBatch(byteArrayOf(it.toByte()), it * 1000L) }, retry, { now }
        )
        responses.add(503)
        assertEquals(0, tick(1).delivered)
        now = 5_000
        assertEquals(0, tick(2).delivered)
        assertEquals(1, queries.size)
        assertEquals(2, spool.count())
        now = 10_000
        responses.add(202)
        responses.add(429)
        val partial = tick(3)
        assertEquals(1, partial.delivered)
        org.junit.Assert.assertFalse(partial.more)
        assertEquals(2, spool.count())
        now = 11_000
        assertEquals(0, tick(4).delivered)
        assertEquals(3, queries.size)
        now = 41_000
        assertEquals(3, tick(null).delivered)
        assertEquals(0, spool.count())
        assertEquals(listOf(1, 1, 2, 2, 3, 4), bodies.map { it[0].toInt() })
        org.junit.Assert.assertTrue(queries.last().contains("device_time_ms=4000"))
    }

    @Test
    fun replayDoesNotBlockStatusAndCanContinueWithoutNewCapture() {
        repeat(30) { uploader.saveOffline(byteArrayOf(it.toByte()), 5000L * it) }
        val retry = UploadRetry()
        val first = uploader.deliver(null, retry, { 8L })
        org.junit.Assert.assertTrue(first.more)
        org.junit.Assert.assertTrue(first.delivered in 1..16)
        var steps = 0
        while (uploader.deliver(null, retry, { 10L }).more) {
            org.junit.Assert.assertTrue(++steps < 30)
        }
        assertEquals(0, spool.cachedCount)
        assertEquals((0..29).toList(), bodies.map { it[0].toInt() })
    }

    @Test
    fun failedSubmitGoesToSpool() {
        responses.add(500)
        assertEquals(SendResult.FAILED, uploader.submit(byteArrayOf(1), deviceTimeMs = 10L))
        assertEquals(1, spool.count())
        assertEquals(1, uploader.spooled)
        assertEquals(0, uploader.sent)
    }

    @Test
    fun mutedSubmitIsDiscarded() {
        responses.add(204)
        assertEquals(SendResult.MUTED, uploader.submit(byteArrayOf(1)))
        assertEquals(0, spool.count())
        assertEquals(1, uploader.muted)
        assertEquals(0, uploader.spooled)
    }

    @Test
    fun rejectedSubmitIsDiscarded() {
        responses.add(400)
        assertEquals(SendResult.REJECTED, uploader.submit(byteArrayOf(1)))
        assertEquals(0, spool.count())
        assertEquals(1, uploader.dropped)
        assertEquals(0, uploader.spooled)
    }

    @Test
    fun flushAfterRecoverySendsAndClearsSpool() {
        responses.add(500)
        responses.add(500)
        val first = byteArrayOf(1)
        val second = byteArrayOf(2)
        uploader.submit(first, deviceTimeMs = 100L)
        uploader.submit(second, deviceTimeMs = 200L)
        assertEquals(2, spool.count())

        // Ядро ожило — по умолчанию сервер отвечает 202.
        val delivered = uploader.flush()
        assertEquals(2, delivered)
        assertEquals(0, spool.count())
        assertEquals(2, uploader.sent)
        // Порядок сохранён: сначала старый фрагмент, потом новый.
        assertArrayEquals(first, bodies.poll())
        assertArrayEquals(second, bodies.poll())
    }

    @Test
    fun flushStopsOnRepeatedFailureAndKeepsOrder() {
        responses.add(500)
        responses.add(500)
        responses.add(500)
        val first = byteArrayOf(1)
        val second = byteArrayOf(2)
        val third = byteArrayOf(3)
        uploader.submit(first)
        uploader.submit(second)
        uploader.submit(third)

        // Первый уходит (202 из очереди), второй натыкается на 500 — досылка прекращается.
        responses.add(202)
        responses.add(500)
        val delivered = uploader.flush()
        assertEquals(1, delivered)
        assertEquals(2, spool.count())
        assertArrayEquals(first, bodies.poll())
        // В спуле остались второй и третий, в порядке накопления.
        val pending = spool.pending(10)
        assertArrayEquals(second, pending[0].read())
        assertArrayEquals(third, pending[1].read())
    }
}
