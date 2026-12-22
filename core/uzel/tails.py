"""«Хвосты» — кто что кому обещал (1.1.0): формат, порядок, действия, карточки.

Контракт ядро ⇄ телефон v1, пункты 2–6 (``specs/tz-2026-11-16-…``). Хвост — та
же строка ``tasks``, что и задача кулона; у хвоста звонка есть чьё
обязательство (``owner``), человек (через разговор) и разбор человеком
(``status`` new → open | dismissed | delegated | done).
"""

from __future__ import annotations

import logging
import time

log = logging.getLogger(__name__)

# Фильтры списка: код → статусы задач (None — все).
STATUS_FILTERS: dict[str, tuple[str, ...] | None] = {
    "new": ("new",),
    "personal": ("personal",),
    "review": ("review",),
    "filtered": ("filtered",),
    "open": ("open",),
    "delegated": ("delegated",),
    "done": ("done",),
    "dismissed": ("dismissed",),
    "active": ("new", "open", "delegated"),
    "all": None,
}
SOURCE_FILTERS: dict[str, str | None] = {"call": "call", "pendant": "pendant", "all": None}
# Действие человека → новый статус.
ACTIONS = {
    "accept": "open",
    "dismiss": "dismissed",
    "delegate": "delegated",
    "done": "done",
    "reopen": "open",
}
# 1.2.0: смена стороны — не статус, а владелец обязательства.
FLIP = "flip"
ACTIONS_ALL = (*ACTIONS, FLIP)


def tail_dict(row) -> dict:
    """Строка ``Storage.tail_rows`` → хвост по контракту (пункт 2).

    У задачи кулона нет ``owner`` — это «моё» (кулон слышит владельца); человек —
    из разговора, а если его нет — исполнитель, названный в задаче.
    """
    source = row["source"] or "pendant"
    said_at = row["conversation_started_at"]
    if said_at is None:
        said_at = row["created_at"]
    return {
        "id": int(row["id"]),
        "text": row["text"],
        "owner": row["owner"] or "me",
        "person": row["person"] or (row["assignee"] if source != "call" else None),
        "due": row["due"],
        "status": row["status"],
        "source": source,
        "conversation_id": row["conversation_id"],
        "call_id": row["call_id"],
        "said_at": float(said_at) if said_at is not None else None,
        "summary": row["summary"],
    }


def sort_key(item: dict) -> tuple:
    """Сначала ``new`` (свежие выше), затем по сроку (пустой в конце), затем свежие."""
    said = -(item["said_at"] or 0.0)
    if item["status"] == "new":
        return (0, said, "", -item["id"])
    due = item["due"]
    return (1, due is None, due or "", said, -item["id"])


def list_tails(storage, *, status: str = "active", source: str = "call", limit: int = 200) -> dict:
    """``GET /ui/api/tails``: хвосты в порядке контракта и счётчики по источнику."""
    items = [
        tail_dict(row)
        for row in storage.tail_rows(
            statuses=STATUS_FILTERS[status], source=SOURCE_FILTERS[source]
        )
    ]
    items.sort(key=sort_key)
    return {
        "items": items[:limit],
        "counts": storage.tail_counts(SOURCE_FILTERS[source]),
    }


def apply_action(storage, task_id: int, action: str, *, now: float | None = None) -> dict | None:
    """Решение человека. Хвост после действия; такого id нет — ``None``.

    1.2.0: ``flip`` — «Поменять сторону»: ``me ↔ them``, статус, срок, человек
    и ссылка остаются (сценарии С1–С3, ТЗ 23.11, раздел 5).
    """
    if action == FLIP:
        if not storage.flip_owner(task_id):
            return None
        return tail_dict(storage.get_tail(task_id))
    if not storage.set_task_status(task_id, ACTIONS[action], when=now or time.time()):
        return None
    return tail_dict(storage.get_tail(task_id))


def cards(storage, *, since: float = 0.0, limit: int = 20) -> dict:
    """``GET /ui/api/cards``: разобранные позже ``since`` звонки с их хвостами."""
    result = []
    for row in storage.cards_since(since, limit=limit):
        duration = row["duration_s"]
        if duration is None and row["conversation_ended_at"] is not None:
            duration = row["conversation_ended_at"] - row["conversation_started_at"]
        tails = []
        if row["conversation_id"] is not None:
            tails = [
                tail_dict(tail)
                for tail in storage.tail_rows(conversation_id=row["conversation_id"])
                if tail["status"] not in ("personal", "review", "filtered")
            ]
        result.append(
            {
                "conversation_id": row["conversation_id"],
                "call_id": row["call_id"],
                "person": row["person"],
                "direction": row["direction"],
                "started_at": row["started_at"],
                "duration_s": round(duration) if duration is not None else None,
                "summary": row["summary"],
                "analysed_at": row["analysed_at"],
                "tails": tails,
            }
        )
    latest = result[-1]["analysed_at"] if result else (since or None)
    return {"cards": result, "latest": latest}


def signal(storage) -> dict:
    """Дешёвый сигнал «есть новое» для ``/device/status`` и ``/ui/api/status``.

    Счётчики — по хвостам звонков: телефон показывает по умолчанию их, а
    накопленные открытые задачи кулона утопили бы счётчик «Мои».
    """
    counts = storage.tail_counts("call")
    return {"new": counts["new"], "open": counts["open"], "cards_at": storage.latest_card_at()}


EMPTY_SIGNAL = {"new": 0, "open": 0, "cards_at": None}


def safe_signal(db_path) -> dict:
    """Сигнал из базы по пути. Сбой базы не роняет ни отчёт моста, ни шапку окна."""
    from .storage import Storage

    try:
        with Storage(db_path) as storage:
            return signal(storage)
    except Exception as exc:
        log.warning("сигнал хвостов не собрался: %s", exc)
        return dict(EMPTY_SIGNAL)
