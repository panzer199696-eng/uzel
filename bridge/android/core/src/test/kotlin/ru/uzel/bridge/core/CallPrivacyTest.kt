package ru.uzel.bridge.core

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class CallPrivacyTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun differentNumberDoesNotAcquireSomeoneElsesName() {
        val wrong = CallLogEntry("0000000044", "Другой", CallType.OUTGOING, 8_100, 20)
        assertNull(matchCallLog(8_000, "0000000055", listOf(wrong)))
        assertNull(matchCallLog(8_000, "0000000055", listOf(wrong.copy(number = null))))
        val right = wrong.copy(number = "0000000055", dateMs = 9_000)
        assertEquals(right, matchCallLog(8_000, "0000000055", listOf(wrong, right)))
    }

    @Test fun mutedCallKeepsOnlyTheDeliveryKey() {
        val file = File(tmp.root, "history.json")
        val journal = CallJournal(file)
        journal.markSent("id", "Закрытая запись.wav", CallJournal.MUTED)
        val again = CallJournal(file)
        assertTrue(again.isDone("id"))
        assertEquals(CallJournal.MUTED, again.entry("id")?.status)
        assertFalse(file.readText().contains("Закрытая запись"))
    }
}
