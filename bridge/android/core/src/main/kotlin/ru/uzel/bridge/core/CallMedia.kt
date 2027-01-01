package ru.uzel.bridge.core

/** Планируем только самый ранний проход. Сигналы от двух провайдеров могут идти пачкой. */
class CallScanSchedule {
    var nextAt: Long? = null
        private set

    fun reserve(now: Long, delay: Long): Boolean {
        val deadline = now + delay
        if (nextAt?.let { it <= deadline } == true) return false
        nextAt = deadline
        return true
    }

    fun clear() { nextAt = null }

    companion object {
        const val SIGNAL_MS = 2_000L
        const val STABLE_MS = 10_000L
        const val SAFETY_MS = 60_000L
    }
}

/** Путь к каталогу, включая вложенные. Разделитель, маска и родитель не задают папку звонков. */
fun normalCallFolder(value: String): String? {
    val name = value.trim().replace('\\', '/').trim('/')
    if (name.isBlank() || name.any { it.isISOControl() || it in "*?%:" }) return null
    if (name.split('/').any { it.isBlank() || it == "." || it == ".." }) return null
    return name
}

fun callFolderMatches(folder: String, selected: String): Boolean {
    val expected = normalCallFolder(selected) ?: return false
    val actual = folder.replace('\\', '/').trim('/')
    return "/$actual/".contains("/$expected/", ignoreCase = true)
}

data class CallMedia(
    val key: String, val folder: String, val fileName: String, val size: Long,
    val addedAtMs: Long, val modifiedAtMs: Long, val pending: Boolean,
)

/** Подтверждённое аудио с неизменными метаданными повторно не открываем.
 * Журнал остаётся источником статуса даже при сбросе индекса. */
class CallMediaIndex {
    private data class Done(val media: CallMedia, val callId: String)
    private val cache = LinkedHashMap<String, Done>(128, .75f, true)

    fun clear() = cache.clear()

    fun inspect(
        item: CallMedia, folder: String, fromMs: Long, journal: CallJournal,
        realSize: () -> Long?,
    ): Recording? {
        if (item.pending || item.addedAtMs < fromMs || !callFolderMatches(item.folder, folder) ||
            item.fileName.substringAfterLast('.', "").lowercase() !in CALL_EXTS) return null
        val old = cache[item.key]
        if (old?.media == item && journal.isDone(old.callId)) return null
        cache.remove(item.key)
        val size = realSize()?.takeIf { it > 0 } ?: return null
        if (item.size == size && item.modifiedAtMs > 0) {
            val id = callId(item.fileName, size)
            if (journal.isDone(id)) {
                if (cache.size >= 4096) cache.remove(cache.keys.first())
                cache[item.key] = Done(item, id)
            }
        }
        return Recording(item.key, item.fileName, size, item.addedAtMs, item.modifiedAtMs)
    }
}
