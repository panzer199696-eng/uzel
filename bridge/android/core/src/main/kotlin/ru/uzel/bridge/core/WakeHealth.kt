package ru.uzel.bridge.core

/**
 * Даёт ли телефон мосту подниматься самому.
 *
 * На части прошивок (ColorOS/realme/OnePlus, MIUI/HyperOS, EMUI/MagicOS, Funtouch…)
 * приложение без разрешения «Автозапуск» не может запуститься в фоне ничем:
 * система глотает и `MY_PACKAGE_REPLACED`, и `BOOT_COMPLETED`, и будильник
 * сторожа (поймано в журнале ColorOS 10.11.2026: «Do not want to launch app …
 * for broadcast», «prevent start … WatchdogReceiver by broadcast»). Мост после
 * обновления или перезагрузки лежит, пока человек не откроет приложение.
 *
 * Спросить у системы состояние этого разрешения нельзя — API нет. Зато видно
 * следствие: мост должен работать, сторож обходит каждые пять минут, а служба
 * молчит заметно дольше. Тогда приложение, когда его наконец открыли, честно
 * говорит об этом и ведёт в настройки.
 */
object WakeHealth {

    /** Сторож обходит раз в 5 минут; с запасом на неточный будильник. */
    const val SILENCE_LIMIT_MS = 12 * 60_000L

    /**
     * @param wanted мост включён пользователем
     * @param serviceAlive служба работает прямо сейчас
     * @param lastAliveAt когда служба в последний раз писала снимок (мс), 0 — никогда
     * @param now текущее время (мс)
     * @param uptimeMs сколько телефон работает с загрузки (мс): пока он был
     *   выключен, молчание моста — не вина системы
     */
    fun blocked(
        wanted: Boolean,
        serviceAlive: Boolean,
        lastAliveAt: Long,
        now: Long,
        uptimeMs: Long,
    ): Boolean {
        if (!wanted || serviceAlive || lastAliveAt <= 0) return false
        val silence = now - lastAliveAt
        if (silence < SILENCE_LIMIT_MS) return false
        // За время работы телефона сторож должен был успеть сработать.
        return uptimeMs >= SILENCE_LIMIT_MS
    }

    /** Сколько минут мост молчал — для текста предупреждения. */
    fun silenceMinutes(lastAliveAt: Long, now: Long): Long =
        if (lastAliveAt <= 0) 0 else ((now - lastAliveAt) / 60_000L).coerceAtLeast(0)

    /** Семейство прошивки по производителю (`Build.MANUFACTURER`) — для подсказки, где искать автозапуск. */
    fun vendor(manufacturer: String?): Vendor = when (manufacturer?.trim()?.lowercase()) {
        "oppo", "realme", "oneplus" -> Vendor.OPPO
        "xiaomi", "redmi", "poco" -> Vendor.XIAOMI
        "huawei", "honor" -> Vendor.HUAWEI
        "vivo", "iqoo" -> Vendor.VIVO
        "samsung" -> Vendor.SAMSUNG
        else -> Vendor.OTHER
    }

    enum class Vendor { OPPO, XIAOMI, HUAWEI, VIVO, SAMSUNG, OTHER }
}
