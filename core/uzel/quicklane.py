"""1.2.0: быстрая дорожка — «Разобрать звонок сейчас» (ТЗ 23.11.2026, раздел 3).

Состояние карточки звонка для окна и телефона (контракт v2, пункты 2–3).
Сам прогон — ``uzel worker batch --only-call <id>`` через ``BatchLauncher``:
отдельный процесс, общий замок с «Расшифровать сейчас» (одна видеокарта),
приём звука при этом не останавливается.
"""

from __future__ import annotations

from . import runstate
from .i18n import t

# Статус звонка в базе → можно ли запускать разбор вручную.
_PROCESSABLE = ("queued", "transcribed", "failed")
REFUSALS = ("gpu_busy", "already_running", "stop_file", "not_ready", "spawn_failed")


_GPU_CACHE: dict = {"at": 0.0, "busy": False}
GPU_CACHE_S = 15.0


def _gpu_busy_cached(settings, *, now: float | None = None) -> bool:
    import time

    from .gpu import gpu_busy

    now = time.monotonic() if now is None else now
    if now - _GPU_CACHE["at"] >= GPU_CACHE_S:
        _GPU_CACHE["busy"] = gpu_busy(settings)
        _GPU_CACHE["at"] = now
    return _GPU_CACHE["busy"]


def processing_call(settings, launcher=None) -> str | None:
    """Какой звонок разбирается прямо сейчас (или ``None``)."""
    state = runstate.read_batch(settings.data_dir)
    if state.get("running"):
        # Идёт прогон: свой звонок — его id, общий прогон — «занято» (пустая строка).
        return state.get("call_id") or ""
    if launcher is not None and launcher.call_id and launcher._alive():  # noqa: SLF001
        return launcher.call_id  # процесс стартует, замок ещё не взят
    return None


def call_card(storage, settings, call_id: str, *, launcher=None) -> dict | None:
    """Карточка звонка по контракту v2, пункт 2. ``None`` — такого звонка на ПК нет."""
    row = storage.get_call(call_id)
    if row is None:
        return None
    status = row["status"]
    busy_with = processing_call(settings, launcher)
    if busy_with == call_id and status in _PROCESSABLE:
        status = "processing"
    summary = None
    if row["conversation_id"] is not None:
        conversation = storage.get_conversation(row["conversation_id"])
        summary = conversation["summary"] if conversation is not None else None
    reason, message = None, None
    can = status in _PROCESSABLE
    if can and busy_with is not None:
        can, reason = False, "already_running"
    elif can and settings.worker_stop_file.exists():
        can, reason = False, "stop_file"
    elif can and _gpu_busy_cached(settings):
        # Телефон опрашивает карточку раз в 10 с: кнопка гаснет, пока карта занята,
        # и оживает сама, когда освободится (опрос nvidia-smi — не чаще раза в 15 с).
        can, reason = False, "gpu_busy"
    if reason is not None:
        message = t(f"quick.refused.{reason}")
    keys = row.keys()
    return {
        "call_id": call_id,
        "status": status,
        "label": t(f"quick.status.{status}"),
        "error": row["error"] if "error" in keys else None,
        "conversation_id": row["conversation_id"],
        "summary": summary,
        "person": row["name"],
        "number": row["number"],
        "started_at": row["started_at"],
        "duration_s": row["duration_s"],
        "direction": row["direction"],
        "can_process": can,
        "reason": reason,
        "message": message,
    }


def start(storage, settings, launcher, call_id: str) -> tuple[bool, str | None]:
    """``(запущено, причина)`` — контракт v2, пункт 3."""
    card = call_card(storage, settings, call_id, launcher=launcher)
    if card is None:
        return False, "missing"
    if card["status"] not in _PROCESSABLE:
        return False, "not_ready"
    started, reason = launcher.start("manual", call_id=call_id)
    return started, reason
