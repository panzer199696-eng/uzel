package ru.uzel.bridge.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** «Телефон не даёт мосту подняться самому» — признак по молчанию службы. */
class WakeHealthTest {

    private val now = 10_000_000_000L
    private val min = 60_000L
    private val longUptime = 5 * 60 * min

    @Test
    fun `мост молчал дольше обхода сторожа - система не дала подняться`() {
        assertTrue(WakeHealth.blocked(true, false, now - 30 * min, now, longUptime))
    }

    @Test
    fun `короткая пауза - сторож ещё мог не успеть`() {
        assertFalse(WakeHealth.blocked(true, false, now - 4 * min, now, longUptime))
        assertFalse(WakeHealth.blocked(true, false, now - 11 * min, now, longUptime))
    }

    @Test
    fun `мост выключен пользователем или работает - претензий нет`() {
        assertFalse(WakeHealth.blocked(false, false, now - 30 * min, now, longUptime))
        assertFalse(WakeHealth.blocked(true, true, now - 30 * min, now, longUptime))
    }

    @Test
    fun `мост ни разу не запускался - судить не по чему`() {
        assertFalse(WakeHealth.blocked(true, false, 0, now, longUptime))
    }

    @Test
    fun `телефон только что включили - молчание не вина системы`() {
        assertFalse(WakeHealth.blocked(true, false, now - 8 * 60 * min, now, 3 * min))
    }

    @Test
    fun `минуты молчания для текста`() {
        assertEquals(30, WakeHealth.silenceMinutes(now - 30 * min, now))
        assertEquals(0, WakeHealth.silenceMinutes(0, now))
    }

    @Test
    fun `семейство прошивки по производителю`() {
        assertEquals(WakeHealth.Vendor.OPPO, WakeHealth.vendor("OPPO"))
        assertEquals(WakeHealth.Vendor.OPPO, WakeHealth.vendor("realme"))
        assertEquals(WakeHealth.Vendor.XIAOMI, WakeHealth.vendor("Xiaomi"))
        assertEquals(WakeHealth.Vendor.HUAWEI, WakeHealth.vendor("HONOR"))
        assertEquals(WakeHealth.Vendor.SAMSUNG, WakeHealth.vendor("samsung"))
        assertEquals(WakeHealth.Vendor.OTHER, WakeHealth.vendor("Google"))
        assertEquals(WakeHealth.Vendor.OTHER, WakeHealth.vendor(null))
    }
}
