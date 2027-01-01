package ru.uzel.bridge.core

import org.junit.Assert.*
import org.junit.Test

class StatusBackoffTest {
    @Test fun успешныйОтчётНеПодтверждаетДоставкуЗвука() {
        val retry = UploadRetry()
        val attempt = mutableListOf<Int>()
        for (elapsed in 0 until 42 * 60 step 5) {
            if (elapsed % 30 == 0) assertFalse(retry.report(true))
            val now = elapsed * 1_000L
            if (retry.ready(now)) {
                attempt += elapsed
                retry.failed(now)
            }
        }
        assertEquals(listOf(0, 10, 30, 70, 130, 190), attempt.take(6))
        assertEquals(44, attempt.size)
        assertTrue(retry.ready(2_530_000))
        retry.connected()
        retry.failed(2_530_000)
        assertTrue(retry.ready(2_540_000))
    }

    @Test fun приВозвращенииСетиДосылаемСразуОдинРаз() {
        val retry = UploadRetry()
        retry.failed(1_000)
        assertFalse(retry.report(false))
        assertFalse(retry.ready(2_000))
        assertTrue(retry.report(true))
        assertTrue(retry.ready(2_000))
        assertFalse(retry.report(true))
        retry.failed(2_001)
        assertFalse(retry.report(true))
        assertFalse(retry.ready(12_001))
        assertTrue(retry.ready(22_001))
        retry.connected()
        assertTrue(retry.ready(22_002))
    }

    @Test fun отказОтчётаНеМешаетРаботающемуПриёмнику() {
        val retry = UploadRetry()
        assertFalse(retry.report(false))
        assertTrue(retry.ready(10))
        assertFalse(retry.report(true))
        assertFalse(retry.report(false))
        retry.connected()
        retry.failed(100)
        assertFalse(retry.report(true))
        assertFalse(retry.ready(105))
    }
}
