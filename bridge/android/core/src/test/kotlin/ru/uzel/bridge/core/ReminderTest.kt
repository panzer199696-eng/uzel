package ru.uzel.bridge.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime

/** ТЗ 23.11.2026, раздел 6 (Н1): «Напомнить сегодня» из карточки хвоста. */
class ReminderTest {

    private val zone: ZoneId = ZoneId.of("Europe/Moscow")

    private fun at(time: String): Long =
        ZonedDateTime.of(LocalDate.of(2026, 11, 23), LocalTime.parse(time), zone).toInstant().toEpochMilli()

    @Test
    fun `время — сегодня и только впереди`() {
        assertEquals("КП в 15:00", at("15:00"), Reminders.todayAt(at("10:41"), 15, 0, zone))
        assertNull("уже прошло", Reminders.todayAt(at("15:30"), 15, 0, zone))
        assertNull("ровно сейчас — тоже поздно", Reminders.todayAt(at("15:00"), 15, 0, zone))
        assertEquals(at("23:59"), Reminders.todayAt(at("23:58:30"), 23, 59, zone))
        assertNull("не время", Reminders.todayAt(at("10:00"), 25, 0, zone))
    }

    @Test
    fun `время по умолчанию в выборе — ближайший целый час`() {
        assertEquals(11 to 0, Reminders.suggest(at("10:41"), zone))
        assertEquals(11 to 0, Reminders.suggest(at("10:00"), zone))
        assertEquals("к концу дня — последняя минута", 23 to 59, Reminders.suggest(at("23:10"), zone))
    }

    @Test
    fun `список напоминаний — запись, чтение, прошедшие отбрасываются`() {
        val book = mapOf(501L to at("15:00"), 502L to at("09:00"))
        val decoded = Reminders.decode(Reminders.encode(book))
        assertEquals(book, decoded)
        assertEquals(mapOf(501L to at("15:00")), Reminders.active(decoded, at("10:41")))
        assertTrue(Reminders.decode(setOf("мусор", "1:", ":2", "3:x")).isEmpty())
    }
}
