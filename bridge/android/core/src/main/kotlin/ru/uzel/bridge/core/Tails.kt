package ru.uzel.bridge.core

import org.json.JSONObject

/*
 * «Хвосты» — кто что кому обещал в разговоре (ТЗ 16.11.2026, контракт ядро ⇄
 * телефон v1, пункты 2–6). Здесь — модель, разбор ответов и то, как список
 * раскладывается на экран; сеть — в [CoreApi].
 */

/**
 * Хвост. [owner]: `me` — должен владелец, `them` — должен собеседник;
 * [status]: `new` → `open` | `dismissed` | `delegated` | `done`; [source]: `call` | `pendant`.
 */
data class Tail(
    val id: Long,
    val text: String,
    val owner: String,
    val person: String?,
    /** «2026-11-20» или null. */
    val due: String?,
    val status: String,
    val source: String,
    val conversationId: Long?,
    val callId: String?,
    /** Когда прозвучало, секунды эпохи. */
    val saidAt: Double?,
    val summary: String?,
) {
    val mine: Boolean get() = owner == "me"
}

data class TailCounts(val new: Int, val open: Int, val delegated: Int)

data class TailsList(val items: List<Tail>, val counts: TailCounts)

/** Карточка разобранного звонка (`/ui/api/cards`). */
data class CallCardItem(
    val conversationId: Long?,
    val callId: String?,
    val person: String?,
    val direction: String?,
    val startedAt: Double?,
    val durationS: Int?,
    val summary: String?,
    val analysedAt: Double?,
    val tails: List<Tail>,
)

data class CardsPage(val cards: List<CallCardItem>, val latest: Double?)

/** Дешёвый сигнал «есть новое» в ответе `/device/status` и `/ui/api/status`. */
data class TailsSignal(val new: Int, val open: Int, val cardsAt: Double?) {
    /** Синхронизация без звуков и системных уведомлений. */
    fun refreshWidget(previous: TailsSignal, installed: Boolean): Boolean =
        installed && this != previous
}

/** Действие над хвостом: `POST /ui/api/tails/{id}/action`. */
enum class TailAction(val wire: String) {
    ACCEPT("accept"),
    DISMISS("dismiss"),
    DELEGATE("delegate"),
    DONE("done"),
    REOPEN("reopen"),

    /** Поменять сторону `me ↔ them` (контракт v2, п. 4): остальное ядро не трогает. */
    FLIP("flip"),
}

// ---- разбор ----

fun parseTail(o: JSONObject) = Tail(
    id = o.getLong("id"),
    text = o.str("text") ?: "",
    owner = o.str("owner") ?: "me",
    person = o.str("person")?.takeIf { it.isNotBlank() },
    due = o.str("due")?.takeIf { it.isNotBlank() },
    status = o.str("status") ?: "new",
    source = o.str("source") ?: "call",
    conversationId = o.long("conversation_id"),
    callId = o.str("call_id")?.takeIf { it.isNotBlank() },
    saidAt = o.dbl("said_at"),
    summary = o.str("summary")?.takeIf { it.isNotBlank() },
)

fun parseTails(body: String): TailsList {
    val o = JSONObject(body)
    val c = o.optJSONObject("counts")
    return TailsList(
        items = o.optJSONArray("items").objects().map(::parseTail),
        counts = TailCounts(
            new = c?.int("new") ?: 0,
            open = c?.int("open") ?: 0,
            delegated = c?.int("delegated") ?: 0,
        ),
    )
}

/** Ответ действия: `{"item": Хвост}`. */
fun parseTailItem(body: String): Tail = parseTail(JSONObject(body).getJSONObject("item"))

fun parseCards(body: String): CardsPage {
    val o = JSONObject(body)
    return CardsPage(
        cards = o.optJSONArray("cards").objects().map {
            CallCardItem(
                conversationId = it.long("conversation_id"),
                callId = it.str("call_id"),
                person = it.str("person")?.takeIf { p -> p.isNotBlank() },
                direction = it.str("direction"),
                startedAt = it.dbl("started_at"),
                durationS = it.int("duration_s"),
                summary = it.str("summary")?.takeIf { s -> s.isNotBlank() },
                analysedAt = it.dbl("analysed_at"),
                tails = it.optJSONArray("tails").objects().map(::parseTail),
            )
        },
        latest = o.dbl("latest"),
    )
}

fun parseTailsSignal(o: JSONObject) = TailsSignal(
    new = o.int("new") ?: 0,
    open = o.int("open") ?: 0,
    cardsAt = o.dbl("cards_at"),
)

// ---- раскладка на экран ----

/** Хвосты одного звонка — для раздела «Новые». */
data class TailGroup(
    val callId: String?,
    val person: String?,
    val saidAt: Double?,
    val summary: String?,
    val items: List<Tail>,
)

/** Разделы экрана «Хвосты»; порядок внутри — как прислало ядро. */
object TailView {
    fun active(items: List<Tail>): List<Tail> = items.filter { it.status == "new" || it.status == "open" || it.status == "delegated" }
    /** Ждут разбора человеком. */
    fun fresh(items: List<Tail>): List<Tail> = items.filter { it.status == "new" }

    /** Мои обещания: взятые и порученные. */
    fun mine(items: List<Tail>): List<Tail> = items.filter { it.mine && (it.status == "open" || it.status == "delegated") }

    /** Обещания мне. */
    fun theirs(items: List<Tail>): List<Tail> = items.filter { !it.mine && (it.status == "open" || it.status == "delegated") }
}

/**
 * Группировка по звонку в порядке первого появления. Хвосты без `call_id`
 * (кулон или ядро не знает звонка) — по разговору, а без него — одной группой.
 */
fun groupByCall(items: List<Tail>): List<TailGroup> {
    val groups = LinkedHashMap<String, MutableList<Tail>>()
    for (t in items) {
        val key = t.callId?.let { "c:$it" } ?: t.conversationId?.let { "v:$it" } ?: "-"
        groups.getOrPut(key) { ArrayList() }.add(t)
    }
    return groups.values.map { list ->
        val first = list.first()
        TailGroup(
            callId = first.callId,
            person = list.firstNotNullOfOrNull { it.person },
            saidAt = list.mapNotNull { it.saidAt }.minOrNull(),
            summary = list.firstNotNullOfOrNull { it.summary },
            items = list,
        )
    }
}

/**
 * Когда показывать карточки-уведомления: по росту `tails.cards_at` из ответа
 * `/device/status`. Первый увиденный сигнал — только точка отсчёта: при
 * включении не вываливать уведомления обо всём старом.
 */
object CardWatch {
    sealed class Step {
        data object Nothing : Step()
        data class Baseline(val at: Double) : Step()
        data class Fetch(val since: Double) : Step()
    }

    fun step(seen: Double?, signal: Double?): Step = when {
        // Разобранных звонков ещё нет: отсчёт с нуля — первая карточка придёт как новая.
        signal == null -> if (seen == null) Step.Baseline(0.0) else Step.Nothing
        seen == null -> Step.Baseline(signal)
        signal > seen -> Step.Fetch(seen)
        else -> Step.Nothing
    }

    /** Уведомлять только о звонках, из которых вышел хотя бы один хвост. */
    fun notifiable(cards: List<CallCardItem>): List<CallCardItem> = cards.mapNotNull { card ->
        // Старое ядро может возвращать вместе активные и отложенные дела.
        val active = TailView.active(card.tails)
        if (active.isEmpty()) null else card.copy(tails = active)
    }
}
