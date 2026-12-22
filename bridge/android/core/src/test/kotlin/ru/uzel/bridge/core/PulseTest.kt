package ru.uzel.bridge.core

import com.sun.net.httpserver.HttpServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.net.InetSocketAddress
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime

/**
 * ТЗ 23.11.2026, раздел 2 и контракт v2, п. 1: настройки тревоги из ответа
 * `/device/status`, рабочие часы, однократный сигнал «Нет связи с кулоном»
 * (сценарии A2, A5) и строка «последний звук на ПК» (правка 2 раунда 4).
 */
class PulseTest {

    private val zone: ZoneId = ZoneId.of("Europe/Moscow")

    /** 23.11.2026 — понедельник; 28.11 — суббота; 29.11 — воскресенье. */
    private fun at(date: String, time: String): Long =
        ZonedDateTime.of(LocalDate.parse(date), LocalTime.parse(time), zone).toInstant().toEpochMilli()

    private val alertsJson = """
        {"days": [1,2,3,4,5], "from": "08:30", "to": "19:00", "threshold_min": 5,
         "phone": true, "telegram": false, "saturday": null, "version": 3}
    """.trimIndent()

    // ---- разбор ----

    @Test
    fun `настройки тревоги — как в контракте`() {
        val a = parseAlerts(org.json.JSONObject(alertsJson))
        assertEquals(setOf(1, 2, 3, 4, 5), a.days)
        assertEquals(LocalTime.of(8, 30), a.from)
        assertEquals(LocalTime.of(19, 0), a.to)
        assertEquals(5, a.thresholdMin)
        assertTrue(a.phone)
        assertFalse(a.telegram)
        assertNull(a.saturday)
        assertEquals(3, a.version)
    }

    @Test
    fun `настройки — рабочая суббота, кривые и пропущенные поля`() {
        val a = parseAlerts(org.json.JSONObject("""{"saturday": "2026-11-28", "from": "8:05", "version": 7}"""))
        assertEquals(LocalDate.of(2026, 11, 28), a.saturday)
        assertEquals("«8:05» — тоже время", LocalTime.of(8, 5), a.from)
        // Чего нет — по умолчанию из ТЗ: Пн–Пт до 19:00, порог 5 мин, телефон включён.
        assertEquals(AlertSettings.DEFAULT.days, a.days)
        assertEquals(LocalTime.of(19, 0), a.to)
        assertEquals(5, a.thresholdMin)
        assertTrue(a.phone)
        val bad = parseAlerts(org.json.JSONObject("""{"saturday": "в субботу", "from": "утром", "threshold_min": -3}"""))
        assertNull(bad.saturday)
        assertEquals(LocalTime.of(8, 30), bad.from)
        assertEquals("порог не меньше минуты", 1, bad.thresholdMin)
    }

    @Test
    fun `настройки переживают сохранение в prefs`() {
        val a = parseAlerts(org.json.JSONObject("""{"days": [1,3,6], "from": "07:15", "to": "18:45", "threshold_min": 12,
            "phone": false, "telegram": true, "saturday": "2026-11-28", "version": 11}"""))
        assertEquals(a, AlertSettings.fromJson(a.toJson()))
        assertNull("битая строка — нет кеша", AlertSettings.fromJson("не json"))
        assertNull(AlertSettings.fromJson(null))
    }

    @Test
    fun `пульс из ответа`() {
        val p = parsePulse(org.json.JSONObject("""{"state": "ok", "last_audio_at": 1795421400.0, "last_report_at": 1795421430.0}"""))
        assertEquals("ok", p.state)
        assertEquals(1795421400.0, p.lastAudioAt!!, 1e-6)
        assertEquals(1795421430.0, p.lastReportAt!!, 1e-6)
        assertTrue(parsePulse(org.json.JSONObject("""{"state": "private"}""")).isPrivate)
        val never = parsePulse(org.json.JSONObject("""{"state": "never", "last_audio_at": null, "last_report_at": null}"""))
        assertNull(never.lastAudioAt)
        assertFalse(never.isPrivate)
        val cached = PulseInfo("pendant_off", 10.5, null)
        assertEquals(cached, PulseInfo.fromJson(cached.toJson()))
        assertNull(PulseInfo.fromJson(""))
    }

    // ---- рабочие часы ----

    @Test
    fun `рабочие часы — границы, ночь, выходные`() {
        val s = AlertSettings.DEFAULT
        assertNull("08:29 — ещё не рабочее", WorkHours.windowStart(s, at("2026-11-23", "08:29:59"), zone))
        assertEquals(at("2026-11-23", "08:30"), WorkHours.windowStart(s, at("2026-11-23", "08:30"), zone))
        assertEquals(at("2026-11-23", "08:30"), WorkHours.windowStart(s, at("2026-11-23", "18:59:59"), zone))
        assertNull("19:00 — уже нет", WorkHours.windowStart(s, at("2026-11-23", "19:00"), zone))
        assertNull("ночь", WorkHours.windowStart(s, at("2026-11-23", "23:00"), zone))
        assertNull("суббота", WorkHours.windowStart(s, at("2026-11-28", "10:00"), zone))
        assertNull("воскресенье", WorkHours.windowStart(s, at("2026-11-29", "10:00"), zone))
        assertTrue(WorkHours.isWorking(s, at("2026-11-27", "12:00"), zone))
    }

    @Test
    fun `рабочая суббота — только своя дата`() {
        val s = AlertSettings.DEFAULT.copy(saturday = LocalDate.of(2026, 11, 28))
        assertEquals(at("2026-11-28", "08:30"), WorkHours.windowStart(s, at("2026-11-28", "10:00"), zone))
        assertNull("следующая суббота снова тихая", WorkHours.windowStart(s, at("2026-12-05", "10:00"), zone))
        assertNull("и в субботу — только в рабочие часы", WorkHours.windowStart(s, at("2026-11-28", "20:00"), zone))
    }

    @Test
    fun `конец раньше начала — рабочих часов нет`() {
        val s = AlertSettings.DEFAULT.copy(from = LocalTime.of(19, 0), to = LocalTime.of(8, 30))
        assertFalse(WorkHours.isWorking(s, at("2026-11-23", "12:00"), zone))
        assertFalse(WorkHours.isWorking(s, at("2026-11-23", "23:00"), zone))
    }

    // ---- сигнал «Нет связи с кулоном» ----

    private class Run(val zone: ZoneId, var settings: AlertSettings = AlertSettings.DEFAULT) {
        var state = PendantAlarm.State()
        val actions = mutableListOf<PendantAlarm.Action>()

        fun tick(now: Long, connected: Boolean, quiet: Boolean = false): PendantAlarm.Action {
            val r = PendantAlarm.step(state, connected, quiet, now, settings, zone)
            state = r.state
            if (r.action != PendantAlarm.Action.NONE) actions.add(r.action)
            return r.action
        }
    }

    @Test
    fun `A2 — молчит до порога, на пороге одно уведомление, повтора нет`() {
        val run = Run(zone)
        assertEquals(PendantAlarm.Action.NONE, run.tick(at("2026-11-23", "13:59:30"), connected = true))
        assertEquals(PendantAlarm.Action.NONE, run.tick(at("2026-11-23", "14:00"), connected = false))
        assertEquals(PendantAlarm.Action.NONE, run.tick(at("2026-11-23", "14:04:59"), connected = false))
        assertEquals(PendantAlarm.Action.NOTIFY, run.tick(at("2026-11-23", "14:05"), connected = false))
        assertEquals(PendantAlarm.Action.NONE, run.tick(at("2026-11-23", "14:10"), connected = false))
        assertEquals(PendantAlarm.Action.NONE, run.tick(at("2026-11-23", "16:00"), connected = false))
        assertEquals(listOf(PendantAlarm.Action.NOTIFY), run.actions)
    }

    @Test
    fun `восстановление снимает уведомление, новый обрыв — новый сигнал`() {
        val run = Run(zone)
        run.tick(at("2026-11-23", "14:00"), connected = false)
        run.tick(at("2026-11-23", "14:05"), connected = false)
        assertEquals(PendantAlarm.Action.CLEAR, run.tick(at("2026-11-23", "14:07"), connected = true))
        assertEquals("снимать нечего", PendantAlarm.Action.NONE, run.tick(at("2026-11-23", "14:08"), connected = true))
        run.tick(at("2026-11-23", "15:00"), connected = false)
        assertEquals(PendantAlarm.Action.NONE, run.tick(at("2026-11-23", "15:04"), connected = false))
        assertEquals(PendantAlarm.Action.NOTIFY, run.tick(at("2026-11-23", "15:05"), connected = false))
    }

    @Test
    fun `короткий обрыв до порога — ни сигнала, ни снятия`() {
        val run = Run(zone)
        run.tick(at("2026-11-23", "14:00"), connected = false)
        run.tick(at("2026-11-23", "14:03"), connected = false)
        assertEquals(PendantAlarm.Action.NONE, run.tick(at("2026-11-23", "14:04"), connected = true))
        assertTrue(run.actions.isEmpty())
    }

    @Test
    fun `A5 — обрыв в 23-00, ночью тихо, отсчёт с 08-30, сигнал в 08-35`() {
        val run = Run(zone)
        run.tick(at("2026-11-23", "23:00"), connected = false)
        for (t in listOf("23:30", "23:59:59")) run.tick(at("2026-11-23", t), connected = false)
        for (t in listOf("00:00", "03:00", "08:29:59", "08:30", "08:34:59")) {
            assertEquals(t, PendantAlarm.Action.NONE, run.tick(at("2026-11-24", t), connected = false))
        }
        assertEquals(PendantAlarm.Action.NOTIFY, run.tick(at("2026-11-24", "08:35"), connected = false))
        assertEquals(listOf(PendantAlarm.Action.NOTIFY), run.actions)
    }

    @Test
    fun `обрыв в конце дня — после 19-00 тихо, наутро отсчёт заново`() {
        val run = Run(zone)
        run.tick(at("2026-11-23", "18:58"), connected = false)
        assertEquals(PendantAlarm.Action.NONE, run.tick(at("2026-11-23", "19:03"), connected = false))
        assertEquals("не копит вчерашние минуты", PendantAlarm.Action.NONE, run.tick(at("2026-11-24", "08:33"), connected = false))
        assertEquals(PendantAlarm.Action.NOTIFY, run.tick(at("2026-11-24", "08:35"), connected = false))
    }

    @Test
    fun `выходной — тревог нет`() {
        val run = Run(zone)
        run.tick(at("2026-11-28", "10:00"), connected = false)
        run.tick(at("2026-11-28", "12:00"), connected = false)
        run.tick(at("2026-11-29", "12:00"), connected = false)
        assertTrue(run.actions.isEmpty())
    }

    @Test
    fun `A5 — на привате тревог нет, снятие привата обнуляет отсчёт`() {
        val run = Run(zone)
        run.tick(at("2026-11-23", "14:00"), connected = false, quiet = true)
        for (t in listOf("14:05", "14:10", "14:20")) {
            assertEquals(t, PendantAlarm.Action.NONE, run.tick(at("2026-11-23", t), connected = false, quiet = true))
        }
        // Приват снят в 14:20 — пять минут считаются от снятия, а не от 14:00.
        assertEquals(PendantAlarm.Action.NONE, run.tick(at("2026-11-23", "14:20:30"), connected = false))
        assertEquals(PendantAlarm.Action.NONE, run.tick(at("2026-11-23", "14:24:59"), connected = false))
        assertEquals(PendantAlarm.Action.NOTIFY, run.tick(at("2026-11-23", "14:25"), connected = false))
    }

    @Test
    fun `телефонный канал выключен — сигнала нет`() {
        val run = Run(zone, AlertSettings.DEFAULT.copy(phone = false))
        run.tick(at("2026-11-23", "14:00"), connected = false)
        run.tick(at("2026-11-23", "15:00"), connected = false)
        assertTrue(run.actions.isEmpty())
    }

    @Test
    fun `порог из настроек`() {
        val run = Run(zone, AlertSettings.DEFAULT.copy(thresholdMin = 15))
        run.tick(at("2026-11-23", "14:00"), connected = false)
        assertEquals(PendantAlarm.Action.NONE, run.tick(at("2026-11-23", "14:14:59"), connected = false))
        assertEquals(PendantAlarm.Action.NOTIFY, run.tick(at("2026-11-23", "14:15"), connected = false))
    }

    @Test
    fun `перезапуск службы — тот же обрыв не сигналит второй раз`() {
        val fired = PendantAlarm.State(offSince = at("2026-11-23", "14:00"), quietSeenAt = 0, fired = true)
        val restarted = PendantAlarm.onServiceStart(fired, at("2026-11-23", "14:30"))
        assertTrue(restarted.fired)
        assertEquals(at("2026-11-23", "14:30"), restarted.offSince)
        val r = PendantAlarm.step(restarted, false, false, at("2026-11-23", "15:00"), AlertSettings.DEFAULT, zone)
        assertEquals(PendantAlarm.Action.NONE, r.action)
        // Без сигнала до перезапуска отсчёт идёт от подъёма службы, а не от давнего обрыва.
        val calm = PendantAlarm.onServiceStart(PendantAlarm.State(offSince = at("2026-11-23", "09:00")), at("2026-11-23", "14:30"))
        assertFalse(calm.fired)
        assertEquals(PendantAlarm.Action.NONE, PendantAlarm.step(calm, false, false, at("2026-11-23", "14:31"), AlertSettings.DEFAULT, zone).action)
        assertEquals(PendantAlarm.Action.NOTIFY, PendantAlarm.step(calm, false, false, at("2026-11-23", "14:35"), AlertSettings.DEFAULT, zone).action)
    }

    @Test
    fun `состояние сторожа переживает сохранение`() {
        val s = PendantAlarm.State(offSince = 123L, quietSeenAt = 45L, fired = true)
        assertEquals(s, PendantAlarm.State.fromJson(s.toJson()))
        assertEquals(PendantAlarm.State(), PendantAlarm.State.fromJson(null))
        assertEquals(PendantAlarm.State(), PendantAlarm.State.fromJson("{"))
    }

    // ---- «последний звук на ПК» на экране «Кулон» ----

    @Test
    fun `звук на ПК — подтверждённое время, без связи — с пометкой, без данных — неизвестно`() {
        val now = at("2026-11-23", "14:40")
        val pulse = PulseInfo("ok", lastAudioAt = at("2026-11-23", "14:30") / 1000.0, lastReportAt = null)
        val fresh = PcAudio.line(pulse, lastReportOkAt = now - 20_000, now = now)
        assertEquals(at("2026-11-23", "14:30"), fresh.audioAtMs)
        assertFalse(fresh.linkLost)
        val lost = PcAudio.line(pulse, lastReportOkAt = now - 5 * 60_000, now = now)
        assertEquals("время — последнее подтверждённое", at("2026-11-23", "14:30"), lost.audioAtMs)
        assertTrue(lost.linkLost)
        val unknown = PcAudio.line(null, lastReportOkAt = 0, now = now)
        assertNull(unknown.audioAtMs)
        assertTrue(unknown.linkLost)
        assertNull("ПК звука не получал", PcAudio.line(PulseInfo("never", null, null), now - 1_000, now).audioAtMs)
    }

    // ---- обмен с ядром ----

    private lateinit var server: HttpServer
    private var lastBody: String? = null
    private var replyBody = "{}"

    @Before
    fun up() {
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { ex ->
            lastBody = ex.requestBody.readBytes().toString(Charsets.UTF_8)
            val bytes = replyBody.toByteArray(Charsets.UTF_8)
            ex.sendResponseHeaders(200, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        server.start()
    }

    @After
    fun down() = server.stop(0)

    private fun client() = CoreClient("http://127.0.0.1:${server.address.port}", uid = "phone-1")

    @Test
    fun `отчёт шлёт alerts_version и забирает alerts и pulse`() {
        replyBody = """{"ok": true, "alerts": $alertsJson,
            "pulse": {"state": "pendant_off", "last_audio_at": 1795421400.0, "last_report_at": 1795421430.0}}"""
        val r = client().reportStatusReply(55, "opus-16k", false, 10, 0, 3, alertsVersion = 2)
        assertTrue(r.delivered)
        assertTrue(lastBody!!.contains("\"alerts_version\":2"))
        org.json.JSONObject(lastBody)  // тело — честный JSON
        assertEquals(3, r.alerts!!.version)
        assertEquals("pendant_off", r.pulse!!.state)
        assertEquals(1795421400.0, r.pulse!!.lastAudioAt!!, 1e-6)
    }

    @Test
    fun `старое ядро — ни alerts, ни pulse, версии нет — поля в теле нет`() {
        replyBody = """{"ok": true}"""
        val r = client().reportStatusReply(null, null, true, 0, 0, 0)
        assertTrue(r.delivered)
        assertNull(r.alerts)
        assertNull(r.pulse)
        assertFalse("телефон ещё не получал настроек", lastBody!!.contains("alerts_version"))
        replyBody = """{"alerts": "сломано", "pulse": 5}"""
        val odd = client().reportStatusReply(null, null, true, 0, 0, 0)
        assertTrue(odd.delivered)
        assertNull(odd.alerts)
        assertNull(odd.pulse)
    }
}
