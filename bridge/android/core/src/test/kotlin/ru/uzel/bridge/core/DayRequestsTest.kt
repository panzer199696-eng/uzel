package ru.uzel.bridge.core

import java.time.LocalDate
import org.junit.Assert.*
import org.junit.Test

class DayRequestsTest {
    private val start = LocalDate.of(2026, 12, 31)
    private val next = LocalDate.of(2027, 1, 1)

    @Test fun годМеняетсяОдинРазБезЛишнихЗапросов() {
        val days = DayRequests(start)
        assertFalse(days.advance(start, start, false))
        assertTrue(days.advance(start, next, false))
        assertFalse(days.advance(next, next, false))
        assertTrue(days.advance(next, next.plusDays(4), false))
    }

    @Test fun полночьНеЗакрываетТекстПокаЧитают() {
        val days = DayRequests(start)
        assertFalse(days.advance(start, next, true))
        assertFalse(days.advance(start, next.plusDays(1), true))
        assertTrue(days.advance(start, next.plusDays(1), false))
    }

    @Test fun просмотрАрхиваНеПрерывается() {
        val days = DayRequests(start)
        val old = start.minusDays(1)
        assertFalse(days.advance(old, next, false))
        assertFalse(days.advance(old, next.plusDays(1), false))
        assertFalse(days.advance(start, next.plusDays(1), false))
        assertTrue(days.advance(next.plusDays(1), next.plusDays(2), false))
    }

    @Test fun сменаЧасовогоПоясаНазадНеОставитЗавтрашнююДату() {
        assertTrue(DayRequests(next).advance(next, start, false))
    }

    @Test fun устаревшийОтветНеЗаменитПовторнуюЗагрузкуТойЖеДаты() {
        val days = DayRequests(start)
        val slow = days.begin()
        assertTrue(days.isCurrent(slow))
        val old = days.begin()
        val latest = days.begin()
        assertFalse(days.isCurrent(slow))
        assertFalse(days.isCurrent(old))
        assertTrue(days.isCurrent(latest))
    }
}
