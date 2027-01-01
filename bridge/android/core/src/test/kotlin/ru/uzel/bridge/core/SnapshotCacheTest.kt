package ru.uzel.bridge.core

import org.junit.Assert.*
import org.junit.Test

class SnapshotCacheTest {
    @Test fun liveValuesWithoutRewritingEveryFile() {
        for (interval in listOf(2_000L, 8_000L)) {
            val cache = SnapshotCache()
            var writes = 0
            assertNull(cache.latest)
            for (ms in 0L until 3_600_000L step interval) {
                val state = BridgeSnapshot(
                    running = true, connected = true, writtenAt = ms, packets = (ms / 20L).toInt(),
                )
                if (cache.publish(state, ms)) writes++
                assertEquals(state, cache.latest)
                assertTrue(cache.latest!!.isFresh(ms + interval))
            }
            assertTrue("Записей за час: $writes", writes in 56..60)
        }
    }

    @Test fun stopReconnectAndQueueMilestonesAreDurable() {
        val c = SnapshotCache()
        val on = BridgeSnapshot(running = true, startedAt = 30)
        val connected = on.copy(connected = true)
        assertTrue(c.publish(on, 10))
        assertTrue(c.publish(connected, 15))
        assertFalse(c.publish(connected.copy(sent = 1), 20))
        assertTrue(c.publish(connected.copy(spooled = 1), 25))
        assertFalse(c.publish(connected.copy(spooled = 50), 30))
        assertTrue(c.publish(connected, 35))
        assertTrue(c.publish(on, 40))
        assertTrue(c.publish(on.copy(running = false), 41))
        assertFalse(c.latest!!.isFresh(42))
        assertTrue(c.publish(on.copy(startedAt = 42), 42))
    }

    @Test fun clockCorrectionDoesNotDelayWritesOrKeepGhostAlive() {
        val cache = SnapshotCache()
        val state = BridgeSnapshot(running = true, writtenAt = 10_000_000L)
        assertFalse(state.isFresh(1_000L))
        assertTrue(cache.publish(state, 1_000))
        assertFalse(cache.publish(state.copy(writtenAt = 2000), 55_000))
        assertTrue(cache.publish(state.copy(writtenAt = 4000), 61_000))
    }
}
