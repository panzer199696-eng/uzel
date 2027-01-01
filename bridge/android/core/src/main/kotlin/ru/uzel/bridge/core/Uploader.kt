package ru.uzel.bridge.core

/** Есть ли ещё данные, которые можно дослать без ожидания нового кадра. */
data class Delivery(val delivered: Int = 0, val more: Boolean = false)

/**
 * Связка клиента и спула: пробует отправить сразу, при недоступности ядра
 * копит на диск и досылает по восстановлении, в исходном порядке.
 *
 * Ответ 204 («приватность») означает «данные не нужны»: фрагмент
 * выбрасывается, а не копится и не досылается. Это не ошибка.
 */
class Uploader(
    private var client: CoreClient,
    private val spool: DiskSpool,
) {
    /** Меняется последовательно с отправками, только в сетевом потоке. */
    fun useClient(updated: CoreClient) {
        client = updated
    }

    /** Сколько фрагментов ядро приняло. */
    @Volatile var sent: Int = 0
        private set

    /** Сколько фрагментов легло в спул. */
    var spooled: Int = 0
        private set

    /** Сколько фрагментов выброшено как испорченные (REJECTED). */
    var dropped: Int = 0
        private set

    /** Сколько фрагментов выброшено из-за приватности (204). */
    @Volatile var muted: Int = 0
        private set

    @Synchronized
    fun saveOffline(payload: ByteArray, deviceTimeMs: Long?) {
        spool.add(payload, SpoolMeta(deviceTimeMs))
        spooled++
    }

    /** Отправляет фрагмент; при FAILED кладёт в спул и возвращает результат. */
    fun submit(payload: ByteArray, deviceTimeMs: Long? = null): SendResult {
        val result = client.sendAudio(payload, deviceTimeMs)
        when (result) {
            SendResult.ACCEPTED -> sent++
            SendResult.FAILED -> {
                saveOffline(payload, deviceTimeMs)
            }
            SendResult.MUTED -> muted++ // приватность: данные не нужны
            SendResult.REJECTED -> dropped++ // битый формат: повтор не поможет
        }
        return result
    }

    /**
     * Досылает накопленное (не больше `limit` за раз). Успешные удаляются.
     * На первом FAILED досылка прекращается: порядок важнее скорости.
     * Возвращает число доставленных фрагментов.
     */
    fun flush(limit: Int = 20): Int = flushWhile(limit) { true }.delivered

    private data class Flush(val delivered: Int, val failed: Boolean = false)

    private fun flushWhile(limit: Int, canSend: () -> Boolean): Flush = synchronized(spool.deliveryLock) {
        flushExclusive(limit, canSend)
    }

    private fun flushExclusive(limit: Int, canSend: () -> Boolean): Flush {
        var delivered = 0
        for (chunk in spool.pending(limit)) {
            if (!canSend()) break
            when (client.sendAudio(chunk.read(), chunk.deviceTimeMs, spooled = true)) {
                SendResult.ACCEPTED -> {
                    spool.drop(chunk)
                    sent++
                    delivered++
                }
                SendResult.MUTED -> {
                    spool.drop(chunk)
                    muted++
                }
                SendResult.REJECTED -> {
                    spool.drop(chunk)
                    dropped++
                }
                SendResult.FAILED -> return Flush(delivered, failed = true) // ядро снова недоступно
            }
        }
        return Flush(delivered)
    }

    /**
     * Один проход сетевого потока. При хорошей связи чистую очередь не трогаем
     * на диске. При восстановлении не обгоняем старые записи новыми и даём
     * отчётам о состоянии пройти между короткими сериями досылки.
     */
    fun deliver(
        batch: AudioBatch?,
        retry: UploadRetry,
        monotonicMs: () -> Long,
        active: () -> Boolean = { true },
    ): Delivery {
        val started = monotonicMs()
        if (!active() || !retry.ready(started)) {
            if (batch != null) saveOffline(batch.payload, batch.deviceTimeMs)
            return Delivery()
        }
        if (spool.count() == 0) {
            if (batch == null) return Delivery()
            val result = submit(batch.payload, batch.deviceTimeMs)
            if (result == SendResult.FAILED) retry.failed(monotonicMs()) else retry.connected()
            return Delivery(if (result == SendResult.ACCEPTED) 1 else 0)
        }

        if (batch != null) saveOffline(batch.payload, batch.deviceTimeMs)
        val result = flushWhile(12) { active() && monotonicMs() - started < 2500 }
        if (result.failed) retry.failed(monotonicMs()) else retry.connected()
        return Delivery(result.delivered, !result.failed && spool.count() > 0 && active())
    }
}
