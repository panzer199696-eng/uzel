package ru.uzel.bridge.core

import org.junit.Assert.*
import org.junit.Test

class DayLogTest {
    @Test fun orderAndContext() {
        val feed = parseDay("""{"date":"2026-01-02","conversations":[
            {"id":5,"started":"09:00","ended":"11:20","status":"closed","summary":"Итог"},
            {"id":6,"started":"09:20","ended":"09:25","status":"closed","source":"call","summary":"Уточнили время"},
            {"id":9,"status":"thin"}],
            "facts":[{"id":2,"conversation_id":5,"said":"09:45","text":"◷ Подписали договор"},
            {"id":3,"conversation_id":5,"said":"09:10","text":"◷ Проверили адрес"},
            {"id":4,"conversation_id":5,"text":"Устаревший вывод"}]}""")
        val log = feed.dayLog()
        assertEquals(listOf("09:10", "09:20", "09:45"), log.map { it.started })
        assertEquals(listOf(5L, 6L, 5L), log.map { it.id })
        assertEquals("call", log[1].source)
        assertEquals("Подписали договор", log.last().summary)
        assertTrue(parseDay("{}").dayLog().isEmpty())
    }

    @Test fun retryThenRecover() {
        val delay = UploadRetry()
        assertTrue(delay.ready(100))
        delay.failed(100)
        assertFalse(delay.ready(5100))
        assertTrue(delay.ready(10100))
        repeat(8) { delay.failed(20000) }
        assertFalse(delay.ready(79999))
        assertTrue(delay.ready(80000))
        delay.connected()
        assertTrue(delay.ready(25000))
    }
}
