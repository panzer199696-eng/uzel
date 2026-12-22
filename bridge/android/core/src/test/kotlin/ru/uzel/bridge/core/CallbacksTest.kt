package ru.uzel.bridge.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Пакет Т, пункт 5: «Перезвонить» по журналу вызовов. Номера — выдуманные. */
class CallbacksTest {

    private val day = 24 * 3_600_000L
    private val now = 100 * day
    private val a = "+79990001122"
    private val b = "+79990003344"

    private fun e(type: CallType, agoMs: Long, number: String? = a, name: String? = null) =
        CallLogEntry(number, name, type, now - agoMs, if (type == CallType.INCOMING || type == CallType.OUTGOING) 30 else 0)

    @Test
    fun `пропущенный без ответа — перезвонить`() {
        val list = callbacks(listOf(e(CallType.MISSED, 3_600_000, name = "Абонент")), now)
        val c = list.single()
        assertEquals(a, c.number)
        assertEquals("Абонент", c.name)
        assertEquals(now - 3_600_000, c.lastMissedAtMs)
        assertEquals(1, c.missed)
    }

    @Test
    fun `отклонённый входящий тоже считается`() {
        assertEquals(1, callbacks(listOf(e(CallType.REJECTED, 60_000)), now).size)
    }

    @Test
    fun `после пропущенного был исходящий или принятый — не надо`() {
        assertTrue(callbacks(listOf(e(CallType.MISSED, 7_200_000), e(CallType.OUTGOING, 3_600_000)), now).isEmpty())
        assertTrue(callbacks(listOf(e(CallType.MISSED, 7_200_000), e(CallType.INCOMING, 3_600_000)), now).isEmpty())
        // Номер записан по-разному — это тот же человек.
        assertTrue(
            callbacks(listOf(e(CallType.MISSED, 7_200_000), e(CallType.OUTGOING, 3_600_000, number = "8 (999) 000-11-22")), now)
                .isEmpty(),
        )
    }

    @Test
    fun `исходящий до пропущенного не снимает его`() {
        val list = callbacks(listOf(e(CallType.OUTGOING, 7_200_000), e(CallType.MISSED, 3_600_000)), now)
        assertEquals(1, list.size)
    }

    @Test
    fun `старше семи дней — не показываем`() {
        assertTrue(callbacks(listOf(e(CallType.MISSED, 7 * day + 1)), now).isEmpty())
        assertEquals(1, callbacks(listOf(e(CallType.MISSED, 7 * day - 1)), now).size)
    }

    @Test
    fun `несколько пропущенных — одна строка, свежие сверху`() {
        val list = callbacks(
            listOf(
                e(CallType.MISSED, 5 * 3_600_000),
                e(CallType.MISSED, 2 * 3_600_000),
                e(CallType.MISSED, 3 * 3_600_000, number = b),
            ),
            now,
        )
        assertEquals(listOf(a, b), list.map { it.number })
        assertEquals(2, list[0].missed)
        assertEquals(now - 2 * 3_600_000, list[0].lastMissedAtMs)
    }

    @Test
    fun `заблокированные и скрытые номера не показываем`() {
        assertTrue(callbacks(listOf(e(CallType.BLOCKED, 60_000)), now).isEmpty())
        assertTrue(callbacks(listOf(e(CallType.MISSED, 60_000, number = null)), now).isEmpty())
        assertTrue(callbacks(listOf(e(CallType.MISSED, 60_000, number = "")), now).isEmpty())
    }

    @Test
    fun `«Скрыть» прячет до следующего пропущенного`() {
        val first = callbacks(listOf(e(CallType.MISSED, 7_200_000)), now).single()
        val hidden = setOf(first.hideKey)
        assertTrue(callbacks(listOf(e(CallType.MISSED, 7_200_000)), now, hidden).isEmpty())
        // Позвонил ещё раз — снова видно.
        val again = callbacks(listOf(e(CallType.MISSED, 7_200_000), e(CallType.MISSED, 600_000)), now, hidden)
        assertEquals(1, again.size)
    }

    @Test
    fun `скрытые ключи чистятся только когда вышли за окно`() {
        val fresh = Callback(a, null, now - 3_600_000, 1).hideKey
        val old = Callback(a, null, now - 8 * day, 1).hideKey
        // Скрытая строка в список не попадает, но её ключ ещё нужен — иначе она вернётся.
        assertEquals(setOf(fresh), pruneHidden(setOf(fresh, old, "мусор"), now))
    }
}
