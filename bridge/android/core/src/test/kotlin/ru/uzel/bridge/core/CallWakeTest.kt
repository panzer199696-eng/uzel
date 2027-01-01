package ru.uzel.bridge.core

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.time.ZoneOffset

class CallWakeTest {
    @get:Rule val tmp = TemporaryFolder()

    private val folder = "Call Recordings"
    private val row = CallMedia("42", "Music/Recordings/Call Recordings/", "тест.wav", 9, 100, 110, false)
    private fun book() = CallJournal(File(tmp.root, "history.json"))

    @Test fun directoryMatchNeverAcceptsPartOfAnotherFolder() {
        assertTrue(callFolderMatches(row.folder, "Call Recordings"))
        assertTrue(callFolderMatches("Music/Recordings/Call Recordings/2026/", "recordings\\call recordings"))
        assertTrue(callFolderMatches("/storage/emulated/0/Calls", "/Calls/"))
        assertFalse(callFolderMatches(row.folder, "Call"))
        assertFalse(callFolderMatches("Music/Private Call Recordings/", folder))
        assertFalse(callFolderMatches("Music/Call Recordings-old/", folder))
        for (invalid in listOf("", " ", "///", "../", "a/../b", ".", "**", "%", "Music/./Calls")) {
            assertNull(normalCallFolder(invalid))
            assertFalse(callFolderMatches(row.folder, invalid))
        }
    }

    @Test fun neverOpensPendingUnrelatedOrOldFiles() {
        val lookup = CallMediaIndex()
        val journal = book()
        listOf(row.copy(pending = true), row.copy(folder = "Music/"),
            row.copy(fileName = "notes.txt"), row.copy(addedAtMs = 8)).forEach {
            assertNull(lookup.inspect(it, folder, 50, journal) { error("лишнее чтение") })
        }
        assertNull(lookup.inspect(row, folder, 50, journal) { null })
        assertNull(lookup.inspect(row, folder, 50, journal) { 0 })
        assertEquals(22L, lookup.inspect(row, folder, 50, journal) { 22 }?.size)
    }

    @Test fun noRepeatedOpeningOfDeliveredFilesOrFailuresSkipped() {
        val lookup = CallMediaIndex()
        val journal = book()
        var reads = 0
        fun fetch(file: CallMedia = row) = lookup.inspect(file, folder, 0, journal) {
            reads++
            file.size
        }
        assertNotNull(fetch())
        val id = callId(row.fileName, 9)
        journal.markFailed(id, row.fileName, "retry", false)
        assertNotNull(fetch())
        journal.markSent(id, row.fileName, CallJournal.SENT)
        assertNotNull(fetch())
        repeat(500) { assertNull(fetch()) }
        assertEquals(3, reads)
        assertNotNull(fetch(row.copy(modifiedAtMs = 111)))
        assertNotNull(fetch(row.copy(size = 11)))
        assertNotNull(fetch(row.copy(fileName = "новый.wav")))
        assertNotNull(fetch(row.copy(key = "43")))
    }

    @Test fun brokenSizeMetadataAndMissingJournalAreNotTreatedAsAcknowledged() {
        val lookup = CallMediaIndex()
        val journal = book()
        journal.markSent(callId(row.fileName, 9), row.fileName, CallJournal.SENT)
        val stale = row.copy(size = 8)
        repeat(2) { assertNotNull(lookup.inspect(stale, folder, 0, journal) { 9 }) }
        assertNotNull(lookup.inspect(row, folder, 0, journal) { 9 })
        assertNull(lookup.inspect(row, folder, 0, journal) { error("лишнее чтение") })
        val empty = CallJournal(File(tmp.root, "fresh.json"))
        assertNotNull(lookup.inspect(row, folder, 0, empty) { 9 })
    }

    @Test fun multipleSignalsMoveOnlyTheFallbackAndDoNotStarveAnEarlierCheck() {
        val schedule = CallScanSchedule()
        assertTrue(schedule.reserve(0, CallScanSchedule.SAFETY_MS))
        assertTrue(schedule.reserve(5_000, CallScanSchedule.SIGNAL_MS))
        repeat(90) { assertFalse(schedule.reserve(5_000L + it, CallScanSchedule.SIGNAL_MS)) }
        assertEquals(7_000L, schedule.nextAt)
        schedule.clear()
        assertNull(schedule.nextAt)
        assertTrue(schedule.reserve(8_000, CallScanSchedule.STABLE_MS))
        assertFalse(schedule.reserve(17_500, CallScanSchedule.SIGNAL_MS))
        assertEquals(18_000L, schedule.nextAt)
    }

    @Test fun aGrowingCallNeedsAnotherLookAndAnAcknowledgedOneDoesNot() {
        val tracker = StabilityTracker()
        val journal = book()
        fun at(ms: Long, size: Long, updated: Long = 2L) = planCalls(
            listOf(Recording("1", "звонок.wav", size, 1, updated)), 0, journal,
            tracker, emptyList(), ms, ZoneOffset.UTC)
        assertTrue(at(0, 94).recheck)
        assertTrue(at(7_000, 99).recheck)
        assertTrue(at(16_999, 99).ready.isEmpty())
        assertTrue(at(17_000, 99, 3).recheck)
        assertTrue(at(26_999, 99, 3).ready.isEmpty())
        val done = at(27_000, 99, 3)
        assertFalse(done.recheck)
        val id = done.ready.single().meta.callId
        journal.markSent(id, "звонок.wav", CallJournal.SENT)
        assertFalse(at(27_001, 99).recheck)
        assertEquals(0, at(27_002, 99).waiting)
    }

    @Test fun doNotScheduleRapidRetriesForServiceRefusals() {
        val journal = book()
        journal.markFailed(callId(row.fileName, 9), row.fileName, "offline", false)
        fun check() = planCalls(listOf(Recording("1", row.fileName, 9, 1)), 0, journal,
            StabilityTracker(), emptyList(), 10, ZoneOffset.UTC)
        assertFalse(check().recheck)
        journal.markFailed(callId(row.fileName, 9), row.fileName, "bad file", true)
        assertFalse(check().recheck)
    }

    @Test fun privacyAnswerClearsAnAlreadyVisibleCard() {
        val journal = book()
        val disk = File(tmp.root, "ledger.json")
        val ledger = CallLedger(disk) { 1_000 }
        val call = CallMeta("id", 100, "wav", 6, "unknown", null, "Тест")
        val draft = listOf(call to row.fileName)
        ledger.record(draft)
        assertEquals(1, ledger.all().size)
        journal.markSent("id", row.fileName, CallJournal.MUTED)
        ledger.record(draft, journal.mutedIds())
        assertTrue(CallLedger(disk) { 1_001 }.all().isEmpty())
        assertFalse(disk.readText().contains("Тест"))
    }
}
