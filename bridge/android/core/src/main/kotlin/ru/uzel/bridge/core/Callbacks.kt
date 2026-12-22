package ru.uzel.bridge.core

/**
 * Кому не перезвонил (ТЗ 16.11.2026, пакет Т, пункт 5). Считается на телефоне
 * по журналу вызовов, ядро об этом не знает.
 */
data class Callback(
    val number: String,
    val name: String?,
    /** Последний пропущенный или отклонённый, мс эпохи. */
    val lastMissedAtMs: Long,
    /** Сколько раз не дозвонились с тех пор, как говорили в последний раз. */
    val missed: Int,
) {
    /** Ключ «Скрыть»: новый пропущенный от того же номера даёт новый ключ — строка вернётся. */
    val hideKey: String get() = "${numberKey(number)}|$lastMissedAtMs"
}

const val CALLBACK_WINDOW_MS = 7L * 24 * 3_600_000

/**
 * Пропущенный или отклонённый входящий за [windowMs], после которого с этим
 * номером не было ни исходящего, ни принятого. Заблокированные и звонки без
 * номера не считаются. Свежие сверху.
 */
fun callbacks(
    log: List<CallLogEntry>,
    now: Long,
    hidden: Set<String> = emptySet(),
    windowMs: Long = CALLBACK_WINDOW_MS,
): List<Callback> {
    val byNumber = log.filter { numberKey(it.number) != null }.groupBy { numberKey(it.number)!! }
    val out = ArrayList<Callback>()
    for ((_, calls) in byNumber) {
        val sorted = calls.sortedBy { it.dateMs }
        val lastTalk = sorted.lastOrNull { it.type == CallType.INCOMING || it.type == CallType.OUTGOING }?.dateMs
        val unanswered = sorted.filter {
            (it.type == CallType.MISSED || it.type == CallType.REJECTED) &&
                now - it.dateMs <= windowMs &&
                (lastTalk == null || it.dateMs > lastTalk)
        }
        val last = unanswered.lastOrNull() ?: continue
        val cb = Callback(
            number = last.number!!,
            name = unanswered.lastOrNull { !it.name.isNullOrBlank() }?.name
                ?: sorted.lastOrNull { !it.name.isNullOrBlank() }?.name,
            lastMissedAtMs = last.dateMs,
            missed = unanswered.size,
        )
        if (cb.hideKey !in hidden) out.add(cb)
    }
    return out.sortedByDescending { it.lastMissedAtMs }
}

/** Скрытые ключи, которые ещё могут понадобиться: пропущенный не старше окна. */
fun pruneHidden(hidden: Set<String>, now: Long, windowMs: Long = CALLBACK_WINDOW_MS): Set<String> =
    hidden.filter { key ->
        val at = key.substringAfterLast('|', "").toLongOrNull() ?: return@filter false
        now - at <= windowMs
    }.toSet()
