package ru.uzel.bridge.core

/** Быстро ищем только при включении или сразу после потери связи. */
class PendantDiscovery {
    private var delayMs = 1_000L

    val fast: Boolean get() = delayMs == 1_000L

    fun reset() {
        delayMs = 1_000L
    }

    /** Когда радио выключено, системное событие заменяет периодические пробуждения. */
    fun nextDelay(radioOff: Boolean, watching: Boolean): Long? {
        if (radioOff && watching) return null
        val current = delayMs
        delayMs = (current * 2).coerceAtMost(30_000L)
        return current
    }
}
