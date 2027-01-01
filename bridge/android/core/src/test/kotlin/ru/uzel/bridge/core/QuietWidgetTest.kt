package ru.uzel.bridge.core

import org.junit.Assert.*
import org.junit.Test

class QuietWidgetTest {
    @Test fun noWidgetMeansNoBackgroundCardRequests() {
        val old = TailsSignal(1, 2, null)
        val current = TailsSignal(3, 5, 400.0)
        assertFalse(current.refreshWidget(old, installed = false))
        assertFalse(current.refreshWidget(current, installed = true))
        assertTrue(current.refreshWidget(old, installed = true))
        assertTrue(current.copy(cardsAt = 500.0).refreshWidget(current, installed = true))
    }
}
