package ru.uzel.bridge.core

import java.time.LocalDate

/** Вызывать в главном потоке. Дата текущего дня и поколение загрузок ленты. */
class DayRequests(private var lastToday: LocalDate) {
    private var generation = 0L

    fun begin(): Long = ++generation

    fun isCurrent(ticket: Long): Boolean = ticket == generation

    /** При чтении сохраним исходную дату до закрытия текста, даже после долгого сна. */
    fun advance(selected: LocalDate, today: LocalDate, reading: Boolean): Boolean {
        if (reading) return false
        val follow = selected == lastToday || selected.isAfter(today)
        lastToday = today
        return follow && selected != today
    }
}
