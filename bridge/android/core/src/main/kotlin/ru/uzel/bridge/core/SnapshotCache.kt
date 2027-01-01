package ru.uzel.bridge.core

/**
 * Служба публикует снимки из главного потока. Экран и сторож читают их из памяти.
 * На диск пишем при смене состояния и раз в минуту для диагностики после перезапуска.
 */
class SnapshotCache {
    @Volatile var latest: BridgeSnapshot? = null
        private set
    private var lastSave = 0L

    /** Вернуть true, если нужно сохранить и файл. Интервал считаем по монотонным часам. */
    fun publish(state: BridgeSnapshot, elapsedMs: Long): Boolean {
        val prev = latest
        latest = state
        val save = prev == null || !state.running || prev.running != state.running ||
            prev.startedAt != state.startedAt || prev.connected != state.connected ||
            prev.interruptedAt != state.interruptedAt ||
            prev.waitingForBluetooth != state.waitingForBluetooth ||
            (prev.spooled == 0) != (state.spooled == 0) || elapsedMs - lastSave >= 60_000
        if (save) lastSave = elapsedMs
        return save
    }
}
