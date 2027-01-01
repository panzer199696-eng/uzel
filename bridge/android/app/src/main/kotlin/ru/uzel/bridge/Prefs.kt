package ru.uzel.bridge

import android.content.Context
import android.content.SharedPreferences
import ru.uzel.bridge.core.AlertSettings
import ru.uzel.bridge.core.CoreApi
import ru.uzel.bridge.core.CoreClient
import ru.uzel.bridge.core.CoreRoute
import ru.uzel.bridge.core.PendantAlarm
import ru.uzel.bridge.core.PulseInfo
import ru.uzel.bridge.core.Reminders

/** Настройки моста: адрес ядра, идентификатор телефона, автозапуск, вид. */
class Prefs(context: Context) {

    private val sp = context.getSharedPreferences("uzel_bridge", Context.MODE_PRIVATE)

    /** Адрес и ключ меняются вместе, чтобы служба не отправила старый ключ на новый ПК. */
    fun saveConnection(url: String, remoteUrl: String, uid: String, token: String) = synchronized(sp) {
        sp.edit()
            .putString(KEY_URL, url)
            .putString(KEY_URL_REMOTE, remoteUrl)
            .putString(KEY_UID, uid)
            .putString(KEY_TOKEN, token)
            .apply()
    }

    // Под блокировкой только чтение единого набора настроек, никаких сетевых запросов.
    fun api() = synchronized(sp) {
        CoreApi(coreUrl, apiToken, route = CoreRoute.shared(coreUrl, coreUrlRemote))
    }

    fun uploadClient(readTimeoutMs: Int = 10_000) = synchronized(sp) {
        CoreClient(coreUrl, uid, token = apiToken, readTimeoutMs = readTimeoutMs,
            route = CoreRoute.shared(coreUrl, coreUrlRemote))
    }

    /** До подключения нет получателя. Не обращаться к случайному компьютеру в сети. */
    var coreUrl: String
        get() = sp.getString(KEY_URL, DEFAULT_URL) ?: DEFAULT_URL
        set(value) = sp.edit().putString(KEY_URL, value).apply()

    /**
     * Запасной адрес ядра «вне дома» — адрес ПК в своей VPN-сети
     * (WireGuard, Tailscale…). Пусто — звук уходит только из домашней сети.
     */
    var coreUrlRemote: String
        get() = sp.getString(KEY_URL_REMOTE, "") ?: ""
        set(value) = sp.edit().putString(KEY_URL_REMOTE, value).apply()

    /** Идентификатор, под которым ядро видит этот телефон. */
    var uid: String
        get() = sp.getString(KEY_UID, DEFAULT_UID) ?: DEFAULT_UID
        set(value) = sp.edit().putString(KEY_UID, value).apply()

    /**
     * Токен ядра (P11): ядро, слушающее не только localhost, без него
     * отвечает 401. Пустая строка — локальное ядро без авторизации.
     */
    var apiToken: String
        get() = sp.getString(KEY_TOKEN, "") ?: ""
        set(value) = sp.edit().putString(KEY_TOKEN, value).apply()

    /**
     * Мост должен работать: включён кнопкой и не выключен ею же.
     * По нему служба поднимается после перезагрузки и после того, как
     * система её убила (сторож в [Watchdog]).
     */
    var autoStart: Boolean
        get() = sp.getBoolean(KEY_AUTO, false)
        // commit, а не apply: сразу за записью службу могут убить.
        set(value) {
            val edit = sp.edit().putBoolean(KEY_AUTO, value)
            // Здесь же включение через плитку. Перезапуски сторожа сохраняют границу.
            if (value && !autoStart) edit.putLong(KEY_ENABLED_AT, System.currentTimeMillis())
            edit.commit()
        }

    val enabledAtMs: Long
        get() = sp.getLong(KEY_ENABLED_AT, 0L)

    /**
     * Замечено: телефон не дал мосту подняться самому (см. WakeHealth).
     * Снимается, когда сторож сумел поднять службу из фона или человек
     * подтвердил, что включил автозапуск.
     */
    var wakeBlocked: Boolean
        get() = sp.getBoolean(KEY_WAKE_BLOCKED, false)
        set(value) = sp.edit().putBoolean(KEY_WAKE_BLOCKED, value).apply()

    /** Когда сторож в последний раз сам поднял службу из фона (мс), 0 — ни разу. */
    var selfRaisedAt: Long
        get() = sp.getLong(KEY_SELF_RAISED, 0L)
        set(value) = sp.edit().putLong(KEY_SELF_RAISED, value).apply()

    /** Тема: 0 — как в системе, 1 — светлая, 2 — тёмная. */
    var themeMode: Int
        get() = sp.getInt(KEY_THEME, 0)
        set(value) = sp.edit().putInt(KEY_THEME, value).apply()

    /** Цвета Material You из обоев (по умолчанию выключено — фирменный приборный стиль УЗЛА). */
    var dynamicColor: Boolean
        get() = sp.getBoolean(KEY_DYNAMIC, false)
        set(value) = sp.edit().putBoolean(KEY_DYNAMIC, value).apply()

    /** MAC последнего подключённого кулона — по нему идёт обновление прошивки. */
    var pendantAddress: String?
        get() = sp.getString(KEY_PENDANT, null)
        set(value) = sp.edit().putString(KEY_PENDANT, value).apply()

    // ---- звонки (1.2.0) ----

    /** Записи звонков уходят в ядро. По умолчанию выключено. */
    var callsEnabled: Boolean
        get() = sp.getBoolean(KEY_CALLS, false)
        set(value) = sp.edit().putBoolean(KEY_CALLS, value).apply()

    /** Когда функцию включили (мс): от этого дня считается «с какого дня брать». */
    var callsEnabledAt: Long
        get() = sp.getLong(KEY_CALLS_AT, 0L)
        set(value) = sp.edit().putLong(KEY_CALLS_AT, value).apply()

    /** С какого дня брать: 0 — со дня включения, 1 — ещё и 7 дней до него. */
    var callsRange: Int
        get() = sp.getInt(KEY_CALLS_RANGE, 0)
        set(value) = sp.edit().putInt(KEY_CALLS_RANGE, value).apply()

    /** Монитор службы хранит ссылку на слушателя до явного снятия подписки. */
    fun watchCalls(changed: () -> Unit): () -> Unit {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == null || key == KEY_CALLS || key == KEY_CALLS_RANGE ||
                key == KEY_CALLS_FOLDER || key == KEY_URL || key == KEY_TOKEN) changed()
        }
        sp.registerOnSharedPreferenceChangeListener(listener)
        return { sp.unregisterOnSharedPreferenceChangeListener(listener) }
    }

    /** Папка или непрерывный путь из полных названий папок. */
    var callsFolder: String
        get() = sp.getString(KEY_CALLS_FOLDER, DEFAULT_CALLS_FOLDER)?.takeIf { it.isNotBlank() } ?: DEFAULT_CALLS_FOLDER
        set(value) = sp.edit().putString(KEY_CALLS_FOLDER, value).apply()

    fun setCallCounts(sent: Int, waiting: Int, errors: Int, checked: Long) {
        sp.edit().putInt(KEY_CALLS_SENT, sent).putInt(KEY_CALLS_WAITING, waiting)
            .putInt(KEY_CALLS_ERRORS, errors).putLong(KEY_CALLS_CHECKED, checked).apply()
    }

    /** Итог последнего прохода: отправлено / ждёт / ошибок и когда. */
    var callsSent: Int
        get() = sp.getInt(KEY_CALLS_SENT, 0)
        set(value) = sp.edit().putInt(KEY_CALLS_SENT, value).apply()
    var callsWaiting: Int
        get() = sp.getInt(KEY_CALLS_WAITING, 0)
        set(value) = sp.edit().putInt(KEY_CALLS_WAITING, value).apply()
    var callsErrors: Int
        get() = sp.getInt(KEY_CALLS_ERRORS, 0)
        set(value) = sp.edit().putInt(KEY_CALLS_ERRORS, value).apply()
    var callsCheckedAt: Long
        get() = sp.getLong(KEY_CALLS_CHECKED, 0L)
        set(value) = sp.edit().putLong(KEY_CALLS_CHECKED, value).apply()

    /** Время последних данных карточек, учтённых для обновления виджета. */
    var cardsSeenAt: Double?
        get() = sp.getString(KEY_CARDS_SEEN, null)?.toDoubleOrNull()
        set(value) = sp.edit().putString(KEY_CARDS_SEEN, value?.toString()).apply()

    /** Последний сигнал «есть новое» от ядра: на нём счётчик вкладки и виджета. */
    var tailsNew: Int
        get() = sp.getInt(KEY_TAILS_NEW, 0)
        set(value) = sp.edit().putInt(KEY_TAILS_NEW, value).apply()
    var tailsOpen: Int
        get() = sp.getInt(KEY_TAILS_OPEN, -1)
        set(value) = sp.edit().putInt(KEY_TAILS_OPEN, value).apply()

    /** «Перезвонить»: строки, скрытые кнопкой «Скрыть» (ключи `Callback.hideKey`). */
    var hiddenCallbacks: Set<String>
        get() = sp.getStringSet(KEY_HIDDEN_CALLBACKS, emptySet())?.toSet() ?: emptySet()
        set(value) = sp.edit().putStringSet(KEY_HIDDEN_CALLBACKS, value).apply()

    /** До какой остановки процесса (мс) красная карточка уже прочитана. */
    var exitAckedAt: Long
        get() = sp.getLong(KEY_EXIT_ACKED, 0L)
        set(value) = sp.edit().putLong(KEY_EXIT_ACKED, value).apply()

    // ---- пульс записи (1.3.0) ----

    /**
     * Последние настройки тревоги с ПК (`alerts` из ответа `/device/status`):
     * применяются и без связи с ПК. null — ещё не получали, действует умолчание.
     */
    var alerts: AlertSettings?
        get() = AlertSettings.fromJson(sp.getString(KEY_ALERTS, null))
        set(value) = sp.edit().putString(KEY_ALERTS, value?.toJson()).apply()

    /** Последний пульс с ПК: что он подтверждает о записи. */
    var pulse: PulseInfo?
        get() = PulseInfo.fromJson(sp.getString(KEY_PULSE, null))
        set(value) = sp.edit().putString(KEY_PULSE, value?.toJson()).apply()

    /** Когда отчёт о состоянии в последний раз дошёл до ПК (мс), 0 — ни разу. */
    var lastReportOkAt: Long
        get() = sp.getLong(KEY_REPORT_OK, 0L)
        set(value) = sp.edit().putLong(KEY_REPORT_OK, value).apply()

    /** Состояние сигнала «Нет связи с кулоном»: переживает перезапуск процесса. */
    var pendantAlarm: PendantAlarm.State
        get() = PendantAlarm.State.fromJson(sp.getString(KEY_PENDANT_ALARM, null))
        set(value) = sp.edit().putString(KEY_PENDANT_ALARM, value.toJson()).apply()

    // ---- «Напомнить сегодня» (1.3.0) ----

    /** id хвоста → когда напомнить (мс). Только на телефоне, на ПК не уходит. */
    var reminders: Map<Long, Long>
        get() = Reminders.decode(sp.getStringSet(KEY_REMINDERS, emptySet())?.toSet() ?: emptySet())
        // commit: сразу за записью ставится будильник, а процесс могут убить.
        set(value) {
            sp.edit().putStringSet(KEY_REMINDERS, Reminders.encode(value)).commit()
        }

    companion object {
        private const val KEY_ALERTS = "alerts"
        private const val KEY_PULSE = "pulse"
        private const val KEY_REPORT_OK = "last_report_ok_at"
        private const val KEY_PENDANT_ALARM = "pendant_alarm"
        private const val KEY_REMINDERS = "reminders"
        const val DEFAULT_URL = ""
        const val DEFAULT_CALLS_FOLDER = "Call Recordings"
        private const val KEY_CALLS = "calls_enabled"
        private const val KEY_CALLS_AT = "calls_enabled_at"
        private const val KEY_CALLS_RANGE = "calls_range"
        private const val KEY_CALLS_FOLDER = "calls_folder"
        private const val KEY_CALLS_SENT = "calls_sent"
        private const val KEY_CALLS_WAITING = "calls_waiting"
        private const val KEY_CALLS_ERRORS = "calls_errors"
        private const val KEY_CALLS_CHECKED = "calls_checked_at"
        private const val KEY_CARDS_SEEN = "cards_seen_at"
        private const val KEY_TAILS_NEW = "tails_new"
        private const val KEY_TAILS_OPEN = "tails_open"
        private const val KEY_HIDDEN_CALLBACKS = "hidden_callbacks"
        private const val KEY_EXIT_ACKED = "exit_acked_at"
        private const val KEY_PENDANT = "pendant_address"
        const val DEFAULT_UID = "phone-1"
        private const val KEY_URL = "core_url"
        private const val KEY_URL_REMOTE = "core_url_remote"
        private const val KEY_WAKE_BLOCKED = "wake_blocked"
        private const val KEY_SELF_RAISED = "self_raised_at"
        private const val KEY_UID = "uid"
        private const val KEY_TOKEN = "api_token"
        private const val KEY_ENABLED_AT = "enabled_at"
        private const val KEY_AUTO = "auto_start"
        private const val KEY_THEME = "theme_mode"
        private const val KEY_DYNAMIC = "dynamic_color"
    }
}
