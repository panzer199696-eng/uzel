package ru.uzel.bridge.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Дорога до ядра: дом и запасной адрес «вне дома» (1.1.0). */
class CoreRouteTest {

    private val home = "http://192.168.1.10:8770"
    private val away = "http://10.8.0.5:8770"
    private var now = 1_000_000L
    private var homeAlive = true
    private val asked = mutableListOf<String>()

    private fun route() = CoreRoute(home, "$away/", clock = { now }, probe = { homeAlive })

    /** Запрос, который доходит только до живых адресов. */
    private fun CoreRoute.send(alive: Set<String>): String? =
        attempt { base -> asked += base; if (base in alive) "ok via $base" else null }

    @Test
    fun `один адрес - без переключений и без лишних запросов`() {
        val r = CoreRoute(home)
        assertEquals(listOf(home), r.urls)
        assertNull(r.attempt<String> { asked += it; null })
        assertEquals(listOf(home), asked)
        assertFalse(r.onFallback)
    }

    @Test
    fun `пустой и одинаковый запасной адрес не считаются вторым`() {
        assertEquals(1, CoreRoute(home, "  ").urls.size)
        assertEquals(1, CoreRoute(home, "$home/").urls.size)
    }

    @Test
    fun `дома работает основной адрес`() {
        val r = route()
        assertEquals("ok via $home", r.send(setOf(home, away)))
        assertEquals(listOf(home), asked)
        assertFalse(r.onFallback)
    }

    @Test
    fun `ушёл из дома - переключился на запасной и запомнил его`() {
        val r = route()
        homeAlive = false
        assertEquals("ok via $away", r.send(setOf(away)))
        assertTrue(r.onFallback)
        assertEquals(away, r.activeUrl)
        asked.clear()
        now += 5_000
        assertEquals("ok via $away", r.send(setOf(away)))
        assertEquals("следующий фрагмент идёт сразу по запасному", listOf(away), asked)
    }

    @Test
    fun `вернулся домой - не позже минуты снова основной адрес`() {
        val r = route()
        homeAlive = false
        r.send(setOf(away))
        homeAlive = true
        now += 30_000
        r.send(setOf(home, away))
        assertTrue("раньше минуты основной не перепроверяется", r.onFallback)
        now += 31_000
        assertEquals("ok via $home", r.send(setOf(home, away)))
        assertFalse(r.onFallback)
    }

    @Test
    fun `совсем без связи второй адрес не дёргается на каждый фрагмент`() {
        val r = route()
        homeAlive = false
        assertNull(r.send(emptySet()))
        assertEquals(listOf(home, away), asked)
        asked.clear()
        now += 5_000
        assertNull(r.send(emptySet()))
        assertEquals("в пределах 15 с — только текущий адрес", listOf(home), asked)
        now += 15_000
        asked.clear()
        assertNull(r.send(emptySet()))
        assertEquals(listOf(home, away), asked)
    }

    @Test
    fun `отказ ядра - это ответ, адрес не меняется`() {
        val r = route()
        val code = r.attempt { base -> asked += base; 401 }
        assertEquals(401, code)
        assertEquals(listOf(home), asked)
        assertFalse(r.onFallback)
    }

    @Test
    fun `служба и экран делят одну дорогу`() {
        val a = CoreRoute.shared("http://h:1", "http://v:1")
        assertTrue(a === CoreRoute.shared("http://h:1 ", "http://v:1"))
        assertFalse(a === CoreRoute.shared("http://h:1", null))
    }
}
