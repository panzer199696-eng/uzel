package ru.uzel.bridge.core

import java.net.HttpURLConnection
import java.net.URL

/**
 * Дорога до ядра: основной адрес (дома, по Wi‑Fi) и необязательный запасной
 * (вне дома — адрес ПК в своей VPN-сети: WireGuard, Tailscale и т. п.).
 *
 * До 1.1.0 адрес был один, домашний: стоило уйти из сети Wi‑Fi — звук копился
 * в телефоне до возвращения. Теперь при отказе текущего адреса пробуется
 * другой, и рабочий запоминается. С запасного телефон сам возвращается на
 * основной, как только тот снова отвечает (проверка раз в минуту лёгким
 * `/health`), — дома трафик не должен ходить кругом через VPN.
 *
 * Чтобы совсем без связи не платить двумя таймаутами за каждый фрагмент,
 * переключение пробуется не чаще раза в [switchEveryMs].
 */
class CoreRoute(
    primary: String,
    fallback: String? = null,
    private val clock: () -> Long = System::currentTimeMillis,
    private val probe: (String) -> Boolean = ::healthProbe,
    private val retryPrimaryMs: Long = 60_000,
    private val switchEveryMs: Long = 15_000,
) {
    /** Адреса по порядку предпочтения, без хвостового слэша и без повторов. */
    val urls: List<String> = listOfNotNull(primary, fallback)
        .map { it.trim().trimEnd('/') }
        .filter { it.isNotEmpty() }
        .distinct()
        .ifEmpty { listOf(primary.trim().trimEnd('/')) }

    @Volatile
    private var current = 0

    @Volatile
    private var lastPrimaryProbe = 0L

    @Volatile
    private var lastSwitchTry = 0L

    /** Адрес, по которому ядро отвечало в последний раз. */
    val activeUrl: String get() = urls[current]

    /** Сейчас работаем через запасной адрес (вне дома). */
    val onFallback: Boolean get() = current != 0

    /**
     * Выполняет запрос по рабочему адресу; `null` от [call] — транспорт не
     * дошёл (сети нет, таймаут), и тогда пробуется другой адрес. Любой ответ
     * ядра, даже отказ, — не `null`: адрес живой, переключаться незачем.
     */
    fun <T : Any> attempt(call: (base: String) -> T?): T? {
        if (urls.size == 1) return call(urls[0])
        val now = clock()
        if (current != 0 && now - lastPrimaryProbe >= retryPrimaryMs) {
            lastPrimaryProbe = now
            if (probe(urls[0])) current = 0
        }
        val used = current
        call(urls[used])?.let { return it }
        if (now - lastSwitchTry < switchEveryMs) return null
        lastSwitchTry = now
        val other = if (used == 0) 1 else 0
        val result = call(urls[other]) ?: return null
        current = other
        if (other != 0) lastPrimaryProbe = now  // только что убедились: основной молчит
        return result
    }

    companion object {
        private val cache = HashMap<Pair<String, String>, CoreRoute>()

        /**
         * Одна дорога на процесс для пары адресов: служба моста и экран делят
         * знание о том, какой адрес сейчас рабочий.
         */
        @Synchronized
        fun shared(primary: String, fallback: String?): CoreRoute =
            cache.getOrPut(primary.trim() to (fallback ?: "").trim()) { CoreRoute(primary, fallback) }
    }
}

/** Быстрая проверка адреса: `GET /health` с коротким таймаутом. */
fun healthProbe(base: String, timeoutMs: Int = 2_500): Boolean =
    try {
        val conn = Pairing.open(base.trimEnd('/') + "/health")
        try {
            conn.connectTimeout = timeoutMs
            conn.readTimeout = timeoutMs
            conn.requestMethod = "GET"
            conn.responseCode in 200..299
        } finally {
            conn.disconnect()
        }
    } catch (e: Exception) {
        false
    }
