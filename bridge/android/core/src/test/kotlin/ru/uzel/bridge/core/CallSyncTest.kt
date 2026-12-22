package ru.uzel.bridge.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.time.LocalDateTime
import java.time.ZoneId

/** Пакет Т, пункт 1: синхронизация записей звонков. Имена и номера — выдуманные. */
class CallSyncTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val zone = ZoneId.of("Asia/Krasnoyarsk")
    private fun ms(y: Int, mo: Int, d: Int, h: Int, mi: Int, s: Int = 0): Long =
        LocalDateTime.of(y, mo, d, h, mi, s).atZone(zone).toInstant().toEpochMilli()

    private val t1307 = ms(2026, 11, 16, 13, 7)

    // ---- разбор имени файла: шесть замеренных видов ----

    @Test
    fun `шесть видов имён записи`() {
        val cases = mapOf(
            "Тестовый Абонент-2611161307.mp3" to "Тестовый Абонент",
            "Абонент-2611161307.mp3" to "Абонент",
            "+79990001122-2611161307.mp3" to "+79990001122",
            "Абонент 2-2611161307.mp3" to "Абонент 2",
            "Абонент (Фирма Отдел)-2611161307.mp3" to "Абонент (Фирма Отдел)",
            "+7999000-11-22-2611161307.mp3" to "+7999000-11-22",
        )
        for ((file, label) in cases) {
            val r = parseRecordingName(file, zone)
            requireNotNull(r) { "не разобрано: $file" }
            assertEquals(file, label, r.label)
            assertEquals(file, t1307, r.startedAtMs)
            assertEquals(file, "mp3", r.ext)
        }
    }

    @Test
    fun `расширение — без учёта регистра, только из контракта`() {
        assertEquals("m4a", parseRecordingName("Абонент-2611161307.M4A", zone)!!.ext)
        assertEquals("opus", parseRecordingName("Абонент-2611161307.opus", zone)!!.ext)
        assertNull("не звук", parseRecordingName("Абонент-2611161307.txt", zone))
        assertNull("нет расширения", parseRecordingName("Абонент-2611161307", zone))
    }

    @Test
    fun `чужие и битые имена не разбираются`() {
        assertNull("нет метки", parseRecordingName("-2611161307.mp3", zone))
        assertNull("мало цифр", parseRecordingName("Абонент-26111613.mp3", zone))
        assertNull("нет дефиса", parseRecordingName("Абонент 2611161307.mp3", zone))
        assertNull("месяц 13", parseRecordingName("Абонент-2613161307.mp3", zone))
        assertNull("25 часов", parseRecordingName("Абонент-2611162507.mp3", zone))
        assertNull("30 февраля", parseRecordingName("Абонент-2602301307.mp3", zone))
    }

    // ---- call_id ----

    @Test
    fun `call_id — первые 20 hex SHA-1 от «имя|размер»`() {
        // Эталон посчитан независимо: hashlib.sha1("…|48213".encode()).hexdigest()[:20].
        assertEquals("4875b90b823b721179d5", callId("Абонент-2611161307.mp3", 48213))
        assertEquals("fec9546e03fe151be0dd", callId("Абонент-2611161307.mp3", 48214))
        assertTrue(Regex("^[A-Za-z0-9_-]{8,64}$").matches(callId("x", 0)))
    }

    // ---- сопоставление с журналом вызовов ----

    private fun entry(type: CallType, at: Long, number: String? = "+79990001122", name: String? = null, dur: Long = 60) =
        CallLogEntry(number = number, name = name, type = type, dateMs = at, durationS = dur)

    @Test
    fun `ближайший звонок в пределах трёх минут`() {
        val far = entry(CallType.OUTGOING, t1307 - 170_000, number = "+79990003344")
        val near = entry(CallType.INCOMING, t1307 + 25_000)
        assertEquals(near, matchCallLog(t1307, null, listOf(far, near)))
        // Ровно на границе ещё берём, за ней — нет.
        val edge = entry(CallType.OUTGOING, t1307 + 180_000)
        assertEquals(edge, matchCallLog(t1307, null, listOf(edge)))
        assertNull(matchCallLog(t1307, null, listOf(entry(CallType.OUTGOING, t1307 + 181_000))))
        assertNull(matchCallLog(t1307, null, emptyList()))
    }

    @Test
    fun `пропущенный и отклонённый не сопоставляются — записи у них нет`() {
        val missed = entry(CallType.MISSED, t1307 + 1_000, dur = 0)
        val out = entry(CallType.OUTGOING, t1307 + 100_000)
        assertEquals(out, matchCallLog(t1307, null, listOf(missed, out)))
        assertNull(matchCallLog(t1307, null, listOf(entry(CallType.REJECTED, t1307, dur = 0))))
    }

    @Test
    fun `при двух кандидатах выигрывает совпавший с меткой`() {
        val other = entry(CallType.INCOMING, t1307 + 5_000, number = "+79990005566", name = "Другой")
        val same = entry(CallType.OUTGOING, t1307 + 90_000, number = "+7 999 000-11-22", name = null)
        assertEquals(same, matchCallLog(t1307, "+7999000-11-22", listOf(other, same)))
        val byName = entry(CallType.INCOMING, t1307 + 100_000, number = "+79990007788", name = "Абонент")
        assertEquals(byName, matchCallLog(t1307, "Абонент", listOf(other, byName)))
        // Метка ни с кем не совпала — просто ближайший.
        assertEquals(other, matchCallLog(t1307, "Никто", listOf(other, same)))
    }

    @Test
    fun `направление по типу журнала`() {
        assertEquals("in", CallType.INCOMING.direction)
        assertEquals("out", CallType.OUTGOING.direction)
        assertEquals("unknown", CallType.OTHER.direction)
        assertEquals(CallType.INCOMING, CallType.fromAndroid(1))
        assertEquals(CallType.OUTGOING, CallType.fromAndroid(2))
        assertEquals(CallType.MISSED, CallType.fromAndroid(3))
        assertEquals(CallType.REJECTED, CallType.fromAndroid(5))
        assertEquals(CallType.BLOCKED, CallType.fromAndroid(6))
        assertEquals("принят на другом устройстве", CallType.INCOMING, CallType.fromAndroid(7))
        assertEquals(CallType.OTHER, CallType.fromAndroid(99))
    }

    @Test
    fun `номера сравниваются по последним десяти цифрам`() {
        assertTrue(sameNumber("+7 (999) 000-11-22", "89990001122"))
        assertTrue(sameNumber("+79990001122", "+7999000-11-22"))
        assertFalse(sameNumber("+79990001122", "+79990001123"))
        assertFalse(sameNumber(null, "+79990001122"))
        assertFalse("короткие — только целиком", sameNumber("112", "0112"))
        assertTrue(sameNumber("112", "112"))
    }

    // ---- «файл дописан» ----

    @Test
    fun `файл считается дописанным, если размер не менялся 10 секунд`() {
        val s = StabilityTracker(quietMs = 10_000)
        assertFalse("видим впервые", s.observe("a", 100, now = 0))
        assertFalse("9 с — рано", s.observe("a", 100, now = 9_000))
        assertTrue(s.observe("a", 100, now = 10_000))
        assertFalse("вырос — отсчёт заново", s.observe("a", 150, now = 11_000))
        assertFalse(s.observe("a", 150, now = 20_000))
        assertTrue(s.observe("a", 150, now = 21_000))
        assertFalse("другой файл — свой отсчёт", s.observe("b", 150, now = 21_000))
    }

    // ---- журнал отправленного ----

    private fun journalFile() = File(tmp.root, "calls-journal.json")

    @Test
    fun `журнал переживает перезапуск`() {
        var now = 1_000L
        val j = CallJournal(journalFile()) { now }
        j.markSent("aaaaaaaaaa", "Абонент-2611161307.mp3", CallJournal.SENT)
        j.markSent("bbbbbbbbbb", "Абонент-2611161308.mp3", CallJournal.MUTED)
        j.markFailed("cccccccccc", "Абонент-2611161309.mp3", "HTTP 500", permanent = false)

        val again = CallJournal(journalFile()) { now }
        assertTrue(again.isDone("aaaaaaaaaa"))
        assertTrue("заглушённый тоже обработан", again.isDone("bbbbbbbbbb"))
        assertFalse(again.isDone("cccccccccc"))
        assertEquals(1, again.entry("cccccccccc")!!.attempts)
        assertEquals("HTTP 500", again.entry("cccccccccc")!!.error)
        assertEquals(JournalCounts(sent = 2, errors = 1), again.counts())
    }

    @Test
    fun `повтор после неудачи — с растущей паузой, отказ формата не повторяется`() {
        var now = 0L
        val j = CallJournal(journalFile()) { now }
        assertTrue("нового нет в журнале — пора", j.isDue("cccccccccc", now))
        j.markFailed("cccccccccc", "x.mp3", "offline", permanent = false)
        assertFalse(j.isDue("cccccccccc", now + 59_000))
        assertTrue(j.isDue("cccccccccc", now + 60_000))
        now = 60_000
        j.markFailed("cccccccccc", "x.mp3", "offline", permanent = false)
        assertFalse("вторая пауза длиннее", j.isDue("cccccccccc", now + 60_000))
        assertTrue(j.isDue("cccccccccc", now + 5 * 60_000))

        j.markFailed("dddddddddd", "y.mp3", "HTTP 413", permanent = true)
        assertFalse(j.isDue("dddddddddd", Long.MAX_VALUE / 2))
        assertFalse(j.isDone("dddddddddd"))
        assertEquals(JournalCounts(sent = 0, errors = 2), j.counts())

        // Удачная отправка снимает ошибку.
        j.markSent("cccccccccc", "x.mp3", CallJournal.SENT)
        assertTrue(j.isDone("cccccccccc"))
        assertEquals(JournalCounts(sent = 1, errors = 1), j.counts())
    }

    @Test
    fun `битый журнал откладывается, а не теряется`() {
        journalFile().writeText("{не json", Charsets.UTF_8)
        val j = CallJournal(journalFile()) { 5L }
        assertEquals(JournalCounts(0, 0), j.counts())
        assertTrue(tmp.root.listFiles()!!.any { it.name.startsWith("calls-journal.json.broken-") })
    }

    // ---- план одного прохода ----

    @Test
    fun `план прохода — что отправить, что ждёт`() {
        val since = ms(2026, 11, 16, 0, 0)
        val now = ms(2026, 11, 16, 14, 0)
        val j = CallJournal(journalFile()) { now }
        val tracker = StabilityTracker()
        val old = Recording("1", "Абонент-2611151200.mp3", 1000, addedAtMs = ms(2026, 11, 15, 12, 0))
        val done = Recording("2", "Абонент-2611160900.mp3", 2000, addedAtMs = ms(2026, 11, 16, 9, 0))
        val ready = Recording("3", "Тестовый Абонент-2611161307.mp3", 3000, addedAtMs = t1307)
        val growing = Recording("4", "+79990001122-2611161355.m4a", 4000, addedAtMs = ms(2026, 11, 16, 13, 55))
        val foreign = Recording("5", "запись без даты.mp3", 5000, addedAtMs = ms(2026, 11, 16, 10, 0))
        j.markSent(callId(done.fileName, done.size), done.fileName, CallJournal.SENT)
        val log = listOf(
            CallLogEntry("+79990003344", "Тестовый Абонент", CallType.INCOMING, t1307 + 20_000, 187),
        )

        // Первый проход: всех видим впервые — ничего не готово.
        val first = planCalls(listOf(old, done, ready, growing, foreign), since, j, tracker, log, now - 15_000, zone)
        assertTrue(first.ready.isEmpty())
        assertEquals("ready, growing, foreign", 3, first.waiting)

        val grown = growing.copy(size = 4500)
        val second = planCalls(listOf(old, done, ready, grown, foreign), since, j, tracker, log, now, zone)
        assertEquals(listOf("3", "5"), second.ready.map { it.recording.key })
        assertEquals(3, second.waiting)

        val m = second.ready.first { it.recording.key == "3" }.meta
        assertEquals(callId(ready.fileName, ready.size), m.callId)
        assertEquals("начало — по журналу вызовов, он точнее имени файла", t1307 + 20_000, m.startedAtMs)
        assertEquals("mp3", m.ext)
        assertEquals(187L, m.durationS)
        assertEquals("in", m.direction)
        assertEquals("+79990003344", m.number)
        assertEquals("Тестовый Абонент", m.name)

        // Имя не по образцу: начало — время появления файла, метки нет.
        val f = second.ready.first { it.recording.key == "5" }.meta
        assertEquals(foreign.addedAtMs, f.startedAtMs)
        assertEquals("unknown", f.direction)
        assertNull(f.name)
        assertNull(f.number)
    }

    @Test
    fun `без журнала вызовов — метка становится именем или номером`() {
        val now = t1307 + 3_600_000
        val j = CallJournal(journalFile()) { now }
        val tracker = StabilityTracker()
        val byName = Recording("1", "Абонент (Фирма Отдел)-2611161307.mp3", 10, t1307)
        val byNumber = Recording("2", "+7999000-11-22-2611161307.amr", 20, t1307)
        planCalls(listOf(byName, byNumber), 0, j, tracker, emptyList(), now - 20_000, zone)
        val plan = planCalls(listOf(byName, byNumber), 0, j, tracker, emptyList(), now, zone)
        val a = plan.ready[0].meta
        assertEquals("Абонент (Фирма Отдел)", a.name)
        assertNull(a.number)
        assertEquals(t1307, a.startedAtMs)
        assertNull(a.durationS)
        assertEquals("unknown", a.direction)
        val b = plan.ready[1].meta
        assertNull(b.name)
        assertEquals("+7999000-11-22", b.number)
        assertEquals("amr", b.ext)
    }

    @Test
    fun `ошибка ждёт своей очереди и считается ошибкой, а не ожиданием`() {
        val now = t1307 + 3_600_000
        val j = CallJournal(journalFile()) { now }
        val tracker = StabilityTracker()
        val r = Recording("1", "Абонент-2611161307.mp3", 10, t1307)
        planCalls(listOf(r), 0, j, tracker, emptyList(), now - 20_000, zone)
        j.markFailed(callId(r.fileName, r.size), r.fileName, "offline", permanent = false)
        val plan = planCalls(listOf(r), 0, j, tracker, emptyList(), now, zone)
        assertTrue("пауза ещё не вышла", plan.ready.isEmpty())
        assertEquals(0, plan.waiting)
        assertNotEquals(0, j.counts().errors)
    }
}
