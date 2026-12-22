package ru.uzel.bridge.core

import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId

/*
 * Пульс записи на телефоне (ТЗ 23.11.2026, раздел 2; контракт v2, п. 1).
 *
 * Ядро присылает в ответе `/device/status` настройки тревоги (`alerts`) и
 * то, что оно подтверждает о записи (`pulse`). Телефон хранит последние
 * настройки и по ним сам, без связи с ПК, решает, пора ли сказать «Нет связи
 * с кулоном». Решение — здесь, чистыми функциями; уведомление — в `:app`.
 */

/**
 * Настройки тревоги. [days] — ISO-дни недели (1 = понедельник); рабочее
 * время — [from] включительно … [to] не включительно, местное; [saturday] —
 * одна дата, в которую рабочие часы тоже действуют.
 */
data class AlertSettings(
    val days: Set<Int>,
    val from: LocalTime,
    val to: LocalTime,
    val thresholdMin: Int,
    val phone: Boolean,
    val telegram: Boolean,
    val saturday: LocalDate?,
    /** Версия на ПК (растёт с каждой правкой); 0 — умолчание, с ПК ещё не приходило. */
    val version: Int,
) {
    /** В том же виде, что в ответе ядра: так кеш читается тем же разбором. */
    fun toJson(): String = JSONObject()
        .put("days", JSONArray(days.sorted()))
        .put("from", hm(from))
        .put("to", hm(to))
        .put("threshold_min", thresholdMin)
        .put("phone", phone)
        .put("telegram", telegram)
        .put("saturday", saturday?.toString() ?: JSONObject.NULL)
        .put("version", version)
        .toString()

    companion object {
        /** Умолчание из ТЗ: Пн–Пт 08:30–19:00, порог 5 мин, телефон — вкл., Telegram — выкл. */
        val DEFAULT = AlertSettings(
            days = setOf(1, 2, 3, 4, 5),
            from = LocalTime.of(8, 30),
            to = LocalTime.of(19, 0),
            thresholdMin = 5,
            phone = true,
            telegram = false,
            saturday = null,
            version = 0,
        )

        /** Кеш из prefs; нет или битый — `null` (тогда действует [DEFAULT]). */
        fun fromJson(json: String?): AlertSettings? {
            if (json.isNullOrBlank()) return null
            return try {
                parseAlerts(JSONObject(json))
            } catch (e: Exception) {
                null
            }
        }

        private fun hm(t: LocalTime): String = String.format(java.util.Locale.ROOT, "%02d:%02d", t.hour, t.minute)
    }
}

/** Что подтверждает ПК: [state] ∈ `ok | pendant_off | no_reports | private | never`; времена — секунды эпохи. */
data class PulseInfo(val state: String, val lastAudioAt: Double?, val lastReportAt: Double?) {
    /** Пауза, заглушка или стоп-зона — тревоги о кулоне не нужны. */
    val isPrivate: Boolean get() = state == "private"

    fun toJson(): String = JSONObject()
        .put("state", state)
        .put("last_audio_at", lastAudioAt ?: JSONObject.NULL)
        .put("last_report_at", lastReportAt ?: JSONObject.NULL)
        .toString()

    companion object {
        fun fromJson(json: String?): PulseInfo? {
            if (json.isNullOrBlank()) return null
            return try {
                parsePulse(JSONObject(json))
            } catch (e: Exception) {
                null
            }
        }
    }
}

/** «08:30» и «8:30» → время; не время — `null`. */
internal fun parseHm(s: String?): LocalTime? {
    val parts = s?.trim()?.split(':') ?: return null
    if (parts.size != 2) return null
    val h = parts[0].toIntOrNull() ?: return null
    val m = parts[1].toIntOrNull() ?: return null
    if (h !in 0..23 || m !in 0..59) return null
    return LocalTime.of(h, m)
}

// Терпим к неполному ответу: нет поля или оно кривое — умолчание из ТЗ.
fun parseAlerts(o: JSONObject): AlertSettings {
    val d = AlertSettings.DEFAULT
    val days = o.optJSONArray("days")?.let { arr ->
        (0 until arr.length()).mapNotNull { i -> if (arr.isNull(i)) null else arr.optInt(i, 0).takeIf { it in 1..7 } }.toSet()
    } ?: d.days
    return AlertSettings(
        days = days,
        from = parseHm(o.str("from")) ?: d.from,
        to = parseHm(o.str("to")) ?: d.to,
        thresholdMin = (o.int("threshold_min") ?: d.thresholdMin).coerceAtLeast(1),
        phone = if (o.has("phone") && !o.isNull("phone")) o.optBoolean("phone", d.phone) else d.phone,
        telegram = if (o.has("telegram") && !o.isNull("telegram")) o.optBoolean("telegram", d.telegram) else d.telegram,
        saturday = o.str("saturday")?.let { runCatching { LocalDate.parse(it.trim()) }.getOrNull() },
        version = o.int("version") ?: 0,
    )
}

fun parsePulse(o: JSONObject) = PulseInfo(
    state = o.str("state") ?: "never",
    lastAudioAt = o.dbl("last_audio_at"),
    lastReportAt = o.dbl("last_report_at"),
)

/** Рабочие часы из настроек тревоги. */
object WorkHours {

    /**
     * Начало текущего рабочего окна (мс), если [now] внутри него; иначе `null`.
     * Окно, у которого конец не позже начала, считается пустым: ночные смены
     * в ТЗ не заказаны, а ошибаться в сторону «будить ночью» не хочется.
     */
    fun windowStart(s: AlertSettings, now: Long, zone: ZoneId): Long? {
        val local = Instant.ofEpochMilli(now).atZone(zone)
        val date = local.toLocalDate()
        // dayOfWeek.value — ISO, как `days` в контракте: понедельник = 1.
        val workday = local.dayOfWeek.value in s.days || date == s.saturday
        if (!workday || !s.from.isBefore(s.to)) return null
        val t = local.toLocalTime()
        if (t.isBefore(s.from) || !t.isBefore(s.to)) return null
        return date.atTime(s.from).atZone(zone).toInstant().toEpochMilli()
    }

    fun isWorking(s: AlertSettings, now: Long, zone: ZoneId): Boolean = windowStart(s, now, zone) != null
}

/**
 * Однократный сигнал «Нет связи с кулоном» (сценарий A2, правка 3 раунда 4).
 *
 * Молчание кулона считается только внутри рабочих часов: обрыв в 23:00 →
 * отсчёт с 08:30 → сигнал в 08:35. Каждое рабочее окно начинает отсчёт
 * заново (минуты вчерашнего вечера не копятся). Пока ПК говорит «Приват»,
 * сигнала нет, а снятие привата обнуляет отсчёт. Один сигнал на один обрыв;
 * восстановление связи его снимает.
 */
object PendantAlarm {

    /**
     * [offSince] — с какого момента (мс) кулон не на связи, 0 — на связи;
     * [quietSeenAt] — когда в последний раз был виден «Приват»;
     * [fired] — по этому обрыву уже сигналили.
     */
    data class State(val offSince: Long = 0L, val quietSeenAt: Long = 0L, val fired: Boolean = false) {
        fun toJson(): String = JSONObject()
            .put("off_since", offSince)
            .put("quiet_seen_at", quietSeenAt)
            .put("fired", fired)
            .toString()

        companion object {
            fun fromJson(json: String?): State {
                if (json.isNullOrBlank()) return State()
                return try {
                    val o = JSONObject(json)
                    State(o.optLong("off_since"), o.optLong("quiet_seen_at"), o.optBoolean("fired"))
                } catch (e: Exception) {
                    State()
                }
            }
        }
    }

    enum class Action { NONE, NOTIFY, CLEAR }

    data class Step(val state: State, val action: Action)

    fun step(prev: State, connected: Boolean, quiet: Boolean, now: Long, settings: AlertSettings, zone: ZoneId): Step {
        if (connected) {
            return Step(State(quietSeenAt = if (quiet) now else prev.quietSeenAt), if (prev.fired) Action.CLEAR else Action.NONE)
        }
        val offSince = prev.offSince.takeIf { it > 0 } ?: now
        val quietSeenAt = if (quiet) now else prev.quietSeenAt
        val state = prev.copy(offSince = offSince, quietSeenAt = quietSeenAt)
        if (quiet || prev.fired || !settings.phone) return Step(state, Action.NONE)
        val window = WorkHours.windowStart(settings, now, zone) ?: return Step(state, Action.NONE)
        val countFrom = maxOf(offSince, window, quietSeenAt)
        if (now - countFrom < settings.thresholdMin * 60_000L) return Step(state, Action.NONE)
        return Step(state.copy(fired = true), Action.NOTIFY)
    }

    /**
     * Служба поднялась (после перезапуска процесса). Отсчёт — от подъёма, а не
     * от давнего обрыва: иначе мост, включённый утром, сигналил бы через
     * полминуты, ещё не найдя кулон. Если по этому обрыву уже сигналили —
     * второй раз не надо, это тот же обрыв.
     */
    fun onServiceStart(prev: State, now: Long): State =
        State(offSince = now, quietSeenAt = prev.quietSeenAt, fired = prev.fired && prev.offSince > 0)
}

/** Строка «последний звук на ПК» на экране «Кулон» (правка 2 раунда 4). */
object PcAudio {

    /** Отчёт уходит раз в 30 с; три подряд не дошли — связи с ПК нет. */
    const val LINK_STALE_MS = 90_000L

    /**
     * [audioAtMs] — последнее подтверждённое ПК время приёма звука, `null` —
     * подтверждения нет («Неизвестно»); [linkLost] — показать «Нет связи с ПК».
     */
    data class Line(val audioAtMs: Long?, val linkLost: Boolean)

    fun line(pulse: PulseInfo?, lastReportOkAt: Long, now: Long): Line = Line(
        audioAtMs = pulse?.lastAudioAt?.let { (it * 1000).toLong() },
        linkLost = lastReportOkAt <= 0 || now - lastReportOkAt > LINK_STALE_MS,
    )
}
