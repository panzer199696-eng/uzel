package ru.uzel.bridge.core

import org.junit.Assert.*
import org.junit.Test

class PendantDiscoveryTest {
    @Test fun старыйСнимокБезПоляЧитается() {
        val old = BridgeSnapshot.parse("""{"running":true,"written_at":10}""")
        assertFalse(old.waitingForBluetooth)
        val blocked = old.copy(bluetoothUnavailable = true)
        assertTrue(blocked.waitingForBluetooth)
        assertEquals(blocked, BridgeSnapshot.parse(blocked.toJson()))
        assertFalse(blocked.copy(connected = true).waitingForBluetooth)
        assertFalse(blocked.copy(running = false).waitingForBluetooth)
        assertFalse(blocked.copy(bluetoothUnavailable = false).waitingForBluetooth)
    }

    @Test fun выключенноеРадиоЖдётСистемыБезТаймера() {
        val scan = PendantDiscovery()
        repeat(30) {
            assertNull(scan.nextDelay(radioOff = true, watching = true))
        }
        assertTrue(scan.fast)
        assertEquals(1_000L, scan.nextDelay(false, true))
        assertFalse(scan.fast)
        scan.reset()
        assertTrue(scan.fast)
    }

    @Test fun резервПриНедоступностиОповещенийИПоискБезКулона() {
        for (off in listOf(true, false)) {
            val scan = PendantDiscovery()
            val waits = listOf(1, 2, 4, 8, 16, 30, 30)
            for (s in waits) assertEquals(s * 1_000L, scan.nextDelay(off, false))
            assertFalse(scan.fast)
            scan.reset()
            assertTrue(scan.fast)
            assertEquals(1_000L, scan.nextDelay(false, true))
        }
    }

    @Test fun наДискПишемОдинРазПриСменеРадио() {
        val cache = SnapshotCache()
        val on = BridgeSnapshot(running = true)
        val off = on.copy(bluetoothUnavailable = true)
        assertTrue(cache.publish(on, 1_000))
        assertTrue(cache.publish(off, 2_000))
        assertFalse(cache.publish(off, 3_000))
        assertTrue(cache.publish(on, 4_000))
    }
}
