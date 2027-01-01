package ru.uzel.bridge.core

import org.junit.Assert.*
import org.junit.Test

class CaptureBreaksTest {
    private val piece = byteArrayOf(1, 2, 3)

    @Test fun пустоеСоединениеНеПрерываетЗапись() {
        val audio = OpusFrameBuffer()
        audio.connectionLost(1_000)
        audio.add(byteArrayOf(), 1_500)
        audio.connectionLost(2_000)
        assertEquals(0, audio.interruptions)
        assertEquals(0L, audio.interruptedAtMs)
    }

    @Test fun каждыйОбрывПослеЗвукаУчитываетсяРовноОдинРаз() {
        val audio = OpusFrameBuffer()
        audio.add(piece, 1_000)
        assertNotNull(audio.drainBatch())
        assertNull(audio.connectionLost(1_600))
        audio.connectionLost(2_000)
        assertEquals(1, audio.interruptions)
        assertEquals(1_600L, audio.interruptedAtMs)
        audio.add(piece, 3_000)
        assertNotNull(audio.connectionLost(4_000))
        assertEquals(2, audio.interruptions)
        assertEquals(4_000L, audio.interruptedAtMs)
    }

    @Test fun послеРазрываНольПропусковНеОбещаетПолноту() {
        val state = BridgeSnapshot(running = true, packets = 20, lost = 0, interruptedAt = 3_000L, interruptions = 2)
        assertFalse(state.showLossPercent)
        val saved = BridgeSnapshot.parse(state.toJson())
        assertEquals(2, saved.interruptions)
        assertFalse(saved.showLossPercent)
        assertTrue(BridgeSnapshot(packets = 10, lost = 1).showLossPercent)
    }

    @Test fun старыйСнимокСодержитТолькоВремяПоследнегоРазрыва() {
        val old = BridgeSnapshot.parse("""{"packets": 10, "interrupted_at": 33}""")
        assertFalse(old.showLossPercent)
        assertEquals(0, old.interruptions)
        assertFalse(BridgeSnapshot().showLossPercent)
    }
}
