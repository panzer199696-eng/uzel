package ru.uzel.bridge.core

/** Эпизоды в местном времени ПК. Старая версия ядра отдаёт только итоги. */
fun DayFeed.dayLog(): List<ConversationCard> {
    val points = facts.filter { it.text.startsWith("◷ ") && !it.said.isNullOrBlank() }
        .groupBy { it.conversationId }
    val entries = conversations.filter { it.status == "closed" }.flatMap { card ->
        val moments = points[card.id].orEmpty()
        if (moments.isNotEmpty()) moments.map { f ->
            card.copy(started = f.said!!, ended = "", summary = f.text.drop(2).trim())
        } else listOfNotNull(card.takeIf { !it.summary.isNullOrBlank() })
    }
    fun minute(c: ConversationCard) =
        (if (c.started < (conversations.find { it.id == c.id }?.started ?: "")) "1" else "0") + c.started
    return entries.sortedWith(compareBy({ minute(it) }, { it.source != "call" }))
        .distinctBy { minute(it) to it.summary?.trim()?.lowercase() }
}

/** Пауза между попытками передачи. Во время паузы звук копится на диске. */
class UploadRetry {
    private var missedReport = false
    private var next = 0L
    private var delay = 10_000L
    fun ready(now: Long) = now >= next
    fun failed(now: Long) {
        next = now + delay
        delay = (delay * 2).coerceAtMost(60_000L)
    }
    /** Отчёт не подтверждает приём звука. Поторопиться стоит только при возвращении ПК. */
    fun report(delivered: Boolean): Boolean {
        val resume = delivered && missedReport && next != 0L
        missedReport = !delivered
        if (resume) next = 0L
        return resume
    }

    fun connected() {
        missedReport = false
        next = 0L
        delay = 10_000L
    }
}
