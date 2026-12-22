package ru.uzel.bridge.core

import java.time.Instant
import java.time.LocalTime
import java.time.ZoneId

/**
 * «Напомнить сегодня» из карточки хвоста (ТЗ 23.11.2026, раздел 6, Н1): одно
 * системное напоминание на выбранное время сегодня. Без повторов и без
 * синхронизации с ПК — список живёт только на телефоне: `id хвоста → время (мс)`.
 */
object Reminders {

    /** Сегодня в [hour]:[minute] по местному времени, если это ещё впереди; иначе `null`. */
    fun todayAt(now: Long, hour: Int, minute: Int, zone: ZoneId): Long? {
        if (hour !in 0..23 || minute !in 0..59) return null
        val today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
        val at = today.atTime(LocalTime.of(hour, minute)).atZone(zone).toInstant().toEpochMilli()
        return at.takeIf { it > now }
    }

    /** Что предложить в выборе времени: ближайший целый час, а к концу дня — 23:59. */
    fun suggest(now: Long, zone: ZoneId): Pair<Int, Int> {
        val t = Instant.ofEpochMilli(now).atZone(zone).toLocalTime()
        return if (t.hour >= 23) 23 to 59 else (t.hour + 1) to 0
    }

    /** Для `SharedPreferences.putStringSet`: «501:1795437000000». */
    fun encode(book: Map<Long, Long>): Set<String> = book.map { (id, at) -> "$id:$at" }.toSet()

    fun decode(raw: Set<String>): Map<Long, Long> = raw.mapNotNull { s ->
        val id = s.substringBefore(':', "").toLongOrNull() ?: return@mapNotNull null
        val at = s.substringAfter(':', "").toLongOrNull() ?: return@mapNotNull null
        id to at
    }.toMap()

    /** Только те, что ещё не сработали. */
    fun active(book: Map<Long, Long>, now: Long): Map<Long, Long> = book.filterValues { it > now }
}
