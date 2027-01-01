package ru.uzel.bridge.core

import org.junit.Assert.*
import org.junit.Test

class StreamBreakTest {
    @Test fun noWarningWhenNoAudioAndAfterRepeatedDisconnect() {
        val q = OpusFrameBuffer()
        assertNull(q.connectionLost(3_000))
        assertEquals(0L, q.interruptedAtMs)
        q.add(byteArrayOf(11), 4_000)
        q.drainBatch()
        assertNull(q.connectionLost(4_333))
        assertEquals(4_333L, q.interruptedAtMs)
        assertNull(q.connectionLost(4_999))
        assertEquals(4_333L, q.interruptedAtMs)
    }

    @Test fun keepOriginalTimestampsOnBothSidesOfABreak() {
        val q = OpusFrameBuffer()
        q.add(byteArrayOf(7), 5_000)
        val before = q.connectionLost(5_003)!!
        q.add(byteArrayOf(9), 65_000)
        val after = q.drainBatch()!!
        assertEquals(5_000L, before.deviceTimeMs)
        assertEquals(65_000L, after.deviceTimeMs)
        assertArrayEquals(byteArrayOf(7), unpackFrames(before.payload).single())
        assertArrayEquals(byteArrayOf(9), unpackFrames(after.payload).single())
        assertNull(q.drainBatch())
        assertEquals(5_003L, q.interruptedAtMs)
    }

    @Test fun snapshotSurvivesUpgradeAndZeroLossIsNotProofOfContinuity() {
        val legacy = BridgeSnapshot.parse("""{"running":true,"packets":200,"lost":0}""")
        assertEquals(0L, legacy.interruptedAt)
        val now = legacy.copy(interruptedAt = 10_000L)
        assertEquals(0.0, now.lossRatio, 0.0001)
        assertEquals(now, BridgeSnapshot.parse(now.toJson()))
        val cache = SnapshotCache()
        assertTrue(cache.publish(legacy, 0))
        assertTrue(cache.publish(now, 300))
    }
}
