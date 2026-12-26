"""JSON-API страницы окна (ТЗ P7).

Хранилище открывается на каждый запрос — как в MCP: долгоживущее соединение
SQLite в процессе UI не нужно. Ошибка выборки не должна ронять страницу:
возвращаем пустой результат и текстовую причину в поле ``error``, а не HTTP 500.

Принцип приватности: лента дня не содержит дословных реплик — только саммари,
факты и задачи. Дословный текст отдаёт только ``/conversation/{id}`` с явным
``with_utterances=true`` и ``/search`` — его для того и открывают.
"""

from __future__ import annotations

import datetime as dt
import logging

from fastapi import APIRouter, Body, HTTPException, Query, Request
from fastapi.responses import JSONResponse

from .. import __version__, i18n
from ..config import Settings
from ..i18n import t
from ..storage import Storage

log = logging.getLogger(__name__)

# Верхняя граница выборки дня: сутки реальной работы в неё не упираются,
# а зацикленная страница не имеет права тянуть из базы неограниченный список.
DAY_LIMIT = 500


def build_router(settings: Settings) -> APIRouter:
    router = APIRouter(prefix="/ui/api")

    # ---------- статус шапки ----------

    @router.get("/status")
    async def ui_status(request: Request) -> dict:
        """Всё для шапки окна. Дёргается каждые 3 с — обязан быть дешёвым:
        никаких Qdrant, whisper и Ollama, только локальные файлы и память."""
        queue = request.app.state.queue
        gate = request.app.state.privacy
        stop_file = settings.worker_stop_file.exists()

        return {
            "version": __version__,
            "privacy": gate.state().as_dict(),
            "queue": {
                "pending": queue.pending_count(),
                "processing": _count_chunks(settings.queue_dir / "processing"),
            },
            "device": request.app.state.device.as_dict(),
            "db": _safe_stats(settings),
            "worker": {
                "stop_file": stop_file,
                "batch_hint": (
                    t("api.worker.stopped") if stop_file else t("api.worker.allowed")
                ),
            },
            "quiet_windows": [window.describe() for window in gate.windows],
            # 1.0.0: расшифровка — одна на всё приложение (окно, трей, телефон).
            "batch": request.app.state.services.batch.state(),
            "services": request.app.state.services.describe(),
            # 1.1.0: «есть новые хвосты» и сторож молчания телефона.
            "tails": _tails_signal(settings),
            "bridge_alert": request.app.state.device.silence(
                alert_h=settings.bridge_silence_alert_h
            ),
            # 1.2.0: строка пульса для шапки.
            "pulse": _pulse_brief(request),
        }

    # ---------- пульс записи и настройки тревоги (1.2.0) ----------

    @router.get("/pulse")
    async def ui_pulse(request: Request, date: str | None = Query(None)) -> dict:
        """Строка пульса и интервалы дня (ТЗ 23.11, раздел 1). Дёшево: только память и файлы."""
        from datetime import date as date_cls

        from ..pulse import load_alerts, private_now, render_line

        try:
            day = date_cls.fromisoformat(date) if date else date_cls.today()
        except ValueError:
            raise HTTPException(status_code=400, detail=t("api.err.bad_param", name="date")) from None
        pulse = request.app.state.pulse
        private = private_now(request.app.state.privacy)
        snap = pulse.snapshot(private=private)
        alerts = load_alerts(settings.data_dir)
        return {
            **snap.as_dict(),
            "line": render_line(snap),
            "intervals": [
                {**item, "label": t(f"pulse.interval.{item['state']}")}
                for item in pulse.intervals(day, private=private)
            ],
            "alerts": alerts.as_dict(),
            "phone_alerts": {
                "version": pulse.alerts_seen_version,
                "at": pulse.alerts_seen_at,
                "current": pulse.alerts_seen_version == alerts.version,
            },
            "telegram_ready": bool(settings.telegram_token and settings.alert_telegram_chat_id),
        }

    @router.get("/alerts")
    async def ui_alerts_get() -> dict:
        from ..pulse import load_alerts

        return load_alerts(settings.data_dir).as_dict()

    @router.post("/alerts")
    async def ui_alerts_set(body: dict = Body(default_factory=dict)) -> dict:
        """Правка настроек тревоги. Telegram включается только при заданном
        отдельном чате ``UZEL_ALERT_TELEGRAM_CHAT_ID`` (раунд 4, правка 9)."""
        from ..pulse import save_alerts

        if not isinstance(body, dict):
            raise HTTPException(status_code=400, detail=t("api.err.bad_param", name="body"))
        if body.get("telegram") is True and not (
            settings.telegram_token and settings.alert_telegram_chat_id
        ):
            raise HTTPException(status_code=409, detail=t("pulse.alerts.telegram_not_ready"))
        try:
            return save_alerts(settings.data_dir, body).as_dict()
        except ValueError as exc:
            raise HTTPException(status_code=400, detail=str(exc)) from None

    # ---------- быстрая дорожка: один звонок (1.2.0) ----------

    @router.get("/calls/{call_id}")
    def ui_call(call_id: str, request: Request) -> dict:
        """Карточка звонка (контракт v2, п. 2). 404 — записи на ПК ещё нет."""
        from ..quicklane import call_card

        with Storage(settings.db_path) as storage:
            card = call_card(
                storage, settings, call_id, launcher=request.app.state.services.batch
            )
        if card is None:
            raise HTTPException(status_code=404, detail=t("quick.missing"))
        return card

    @router.post("/calls/{call_id}/process")
    def ui_call_process(call_id: str, request: Request):
        """«Разобрать звонок сейчас» (контракт v2, п. 3): 202 / 409 с причиной / 404."""
        from ..quicklane import start

        with Storage(settings.db_path) as storage:
            started, reason = start(
                storage, settings, request.app.state.services.batch, call_id
            )
        if reason == "missing":
            raise HTTPException(status_code=404, detail=t("quick.missing"))
        if not started:
            return JSONResponse(
                status_code=409,
                content={
                    "started": False,
                    "reason": reason,
                    "message": t(f"quick.refused.{reason or 'spawn_failed'}"),
                },
            )
        return JSONResponse(status_code=202, content={"started": True})

    # ---------- хвосты и карточки звонков (1.1.0) ----------

    @router.get("/tails")
    def ui_tails(
        status: str = Query("active"),
        source: str = Query("call"),
        limit: str = Query("200"),
    ) -> dict:
        """Список хвостов (контракт, п. 3). Обычная функция: база — в пуле потоков."""
        from ..tails import SOURCE_FILTERS, STATUS_FILTERS, list_tails

        if status not in STATUS_FILTERS:
            raise HTTPException(status_code=400, detail=t("api.err.bad_param", name="status"))
        if source not in SOURCE_FILTERS:
            raise HTTPException(status_code=400, detail=t("api.err.bad_param", name="source"))
        count = _bounded_int(limit, low=1, high=1000)
        if count is None:
            raise HTTPException(status_code=400, detail=t("api.err.bad_param", name="limit"))
        with Storage(settings.db_path) as storage:
            return list_tails(storage, status=status, source=source, limit=count)

    @router.post("/tails/{task_id}/action")
    def ui_tail_action(task_id: int, body: dict = Body(default_factory=dict)) -> dict:
        """«Беру», «не задача», «поручить», «сделано», «вернуть» (контракт, п. 4)."""
        from ..tails import ACTIONS_ALL, apply_action

        action = body.get("action") if isinstance(body, dict) else None
        if not isinstance(action, str) or action not in ACTIONS_ALL:
            raise HTTPException(status_code=400, detail=t("api.err.bad_param", name="action"))
        with Storage(settings.db_path) as storage:
            item = apply_action(storage, task_id, action)
        if item is None:
            raise HTTPException(status_code=404, detail=t("api.err.no_tail", id=task_id))
        return {"item": item}

    @router.get("/cards")
    def ui_cards(since: str = Query("0"), limit: str = Query("20")) -> dict:
        """Карточки звонков, разобранных позже ``since`` (контракт, п. 5)."""
        from ..tails import cards

        try:
            moment = float(since)
        except ValueError:
            moment = float("nan")
        if moment != moment or moment < 0:  # NaN или отрицательное
            raise HTTPException(status_code=400, detail=t("api.err.bad_param", name="since"))
        count = _bounded_int(limit, low=1, high=200)
        if count is None:
            raise HTTPException(status_code=400, detail=t("api.err.bad_param", name="limit"))
        with Storage(settings.db_path) as storage:
            return cards(storage, since=moment, limit=count)

    # ---------- расшифровать сейчас ----------

    @router.post("/batch/start")
    async def ui_batch_start(request: Request) -> dict:
        """Кнопка «Расшифровать сейчас». Отказ — не ошибка HTTP, а ответ с
        причиной кодом: уже идёт / приостановлено / не запустилось."""
        launcher = request.app.state.services.batch
        started, reason = launcher.start("manual")
        return {"started": started, "reason": reason, "batch": launcher.state()}

    @router.post("/batch/stop")
    async def ui_batch_stop(request: Request) -> dict:
        """Останавливает расшифровку, запущенную кнопкой. Расшифрованное до
        этой секунды остаётся, остальное подберёт следующий прогон."""
        launcher = request.app.state.services.batch
        stopped = launcher.stop()
        return {"stopped": stopped, "batch": launcher.state()}

    # ---------- проверка системы ----------

    @router.get("/doctor")
    def ui_doctor() -> dict:
        # Обычная функция, не async: проверки ходят в Ollama и на диск —
        # FastAPI уведёт их в пул потоков, цикл событий не встанет.
        from ..doctor import run_checks, worst

        checks = run_checks(settings)
        verdict = worst(checks)
        return {
            "verdict": verdict,
            "verdict_text": t(f"doctor.verdict.{verdict}"),
            "checks": [check.as_dict() for check in checks],
        }

    @router.post("/open")
    async def ui_open(request: Request, what: str = Query(...)) -> dict:
        """Открыть папку или файл на ЭТОМ компьютере. Только для окна на
        самом ПК: телефону открывать проводник на чужом экране незачем."""
        from ..security import is_loopback_host

        client = request.client.host if request.client else ""
        if not (is_loopback_host(client) or client == "testclient"):
            raise HTTPException(status_code=403, detail=t("api.err.open_remote"))
        target = _open_targets(settings).get(what)
        if target is None:
            raise HTTPException(status_code=400, detail=t("api.err.open_unknown", what=what))
        return {"opened": _open_path(target), "path": str(target)}

    # ---------- лента дня ----------

    @router.get("/day")
    async def ui_day(request: Request, date: str | None = Query(None)) -> dict:
        day = _parse_day(date)
        start, end = _day_bounds(day)
        empty = {
            "date": day.isoformat(),
            "conversations": [],
            "facts": [],
            "tasks": [],
            "calls_pending": [],
            "totals": {
                "conversations": 0,
                "facts": 0,
                "tasks": 0,
                "speech": _fmt_duration(0.0),
            },
        }
        try:
            with Storage(settings.db_path) as storage:
                rows = storage.conversations_between(start, end)
                fact_rows = storage.facts_between(start, end, limit=DAY_LIMIT)
                task_rows = storage.tasks_between(start, end, limit=DAY_LIMIT)

                facts_by_conv: dict[int, int] = {}
                facts = []
                for row in fact_rows:
                    facts.append(
                        {
                            "id": row["id"],
                            "text": row["text"],
                            "said": _fmt_hm(
                                row["said_at"]
                                if row["said_at"] is not None
                                else row["conversation_started_at"]
                            ),
                            "conversation_id": row["conversation_id"],
                        }
                    )
                    facts_by_conv[row["conversation_id"]] = (
                        facts_by_conv.get(row["conversation_id"], 0) + 1
                    )

                tasks_by_conv: dict[int, int] = {}
                tasks = []
                for row in task_rows:
                    tasks.append(_task_dict(row))
                    tasks_by_conv[row["conversation_id"]] = (
                        tasks_by_conv.get(row["conversation_id"], 0) + 1
                    )

                # 1.2.0, оговорка 2 подписи: звонок виден в «Дне» сразу после
                # загрузки — ещё без итога, с кнопкой «Разобрать звонок сейчас».
                calls_pending = _pending_calls(
                    storage, settings, start, end, launcher=request.app.state.services.batch
                )

                speech_seconds = 0.0
                conversations = []
                for row in rows:
                    speech_seconds += row["speech_seconds"] or 0.0
                    conversations.append(
                        _conversation_card(
                            storage,
                            row,
                            facts_by_conv.get(row["id"], 0),
                            tasks_by_conv.get(row["id"], 0),
                        )
                    )
        except Exception as exc:  # нет базы или схема чужая — страница жива
            log.warning("лента дня %s не собралась: %s", day, exc)
            return {**empty, "error": str(exc)}

        return {
            "date": day.isoformat(),
            "conversations": conversations,
            "facts": facts,
            "tasks": tasks,
            "calls_pending": calls_pending,
            "totals": {
                "conversations": len(rows),
                "facts": len(facts),
                "tasks": len(tasks),
                "speech": _fmt_duration(speech_seconds),
            },
        }

    # ---------- утренняя сводка (1.2.0) ----------

    @router.get("/brief")
    def ui_brief(request: Request, date: str | None = Query(None)) -> dict:
        """Сводка на ``date`` (по умолчанию сегодня): итог вчерашних записей и дела."""
        from ..brief import compose

        day = _parse_day(date)
        with Storage(settings.db_path) as storage:
            return compose(storage, settings, today=day, pulse=request.app.state.pulse)

    # ---------- даты с записями (календарь в приложении) ----------

    @router.get("/days")
    async def ui_days() -> dict:
        """Список ISO-дат, в которые есть хоть одна расшифрованная реплика.

        Приложение по нему серым помечает дни без записей.
        """
        try:
            with Storage(settings.db_path) as storage:
                return {"days": storage.days_with_data()}
        except Exception as exc:
            log.warning("список дней не собрался: %s", exc)
            return {"days": [], "error": str(exc)}

    # ---------- разговор целиком ----------

    @router.get("/conversation/{conversation_id}")
    async def ui_conversation(
        conversation_id: int, with_utterances: bool = Query(False)
    ) -> dict:
        try:
            with Storage(settings.db_path) as storage:
                row = storage.get_conversation(conversation_id)
                if row is None:
                    raise HTTPException(
                        status_code=404,
                        detail=t("api.err.no_conversation", id=conversation_id),
                    )

                fact_rows = storage.fact_rows_of(conversation_id)
                task_rows = storage.tasks_of(conversation_id)
                card = _conversation_card(storage, row, len(fact_rows), len(task_rows))
                card["facts"] = [
                    {
                        "id": fact["id"],
                        "text": fact["text"],
                        "said": _fmt_hm(fact["said_at"])
                        if fact["said_at"] is not None
                        else None,
                        "conversation_id": fact["conversation_id"],
                    }
                    for fact in fact_rows
                ]
                card["tasks"] = [_task_dict(task) for task in task_rows]

                if with_utterances:
                    speakers = _speakers_of(storage, conversation_id)
                    # Владелец видит всё, включая приватное — с пометкой (P11.2).
                    card["transcript"] = [
                        {
                            "id": utterance.id,
                            "started": dt.datetime.fromtimestamp(
                                utterance.started_at
                            ).strftime("%H:%M:%S"),
                            "speaker": speakers.get(utterance.id),
                            "text": utterance.text,
                            "status": utterance.status,
                            "reject_reason": utterance.reject_reason,
                            # P11: приватное видно владельцу, но помечено —
                            # эта часть не уходит ни в облако, ни в MCP.
                            "is_private": utterance.is_private,
                        }
                        for utterance in storage.utterances_of(
                            conversation_id, include_private=True
                        )
                    ]
                return card
        except HTTPException:
            raise
        except Exception as exc:
            log.warning("разговор %s не собрался: %s", conversation_id, exc)
            raise HTTPException(status_code=500, detail=str(exc)) from exc

    # ---------- поиск ----------

    @router.get("/search")
    async def ui_search(
        q: str = Query(...),
        limit: int = Query(20, ge=1, le=100),
        semantic: bool = Query(True),
    ) -> dict:
        if not q.strip():
            raise HTTPException(status_code=400, detail=t("api.err.empty_query"))

        try:
            with Storage(settings.db_path) as storage:
                hits: list[tuple[float | None, object]] = []

                if semantic:
                    try:
                        from ..vector import build_index

                        index = build_index(settings)
                        for hit in index.search(q, limit=limit):
                            row = storage.get_utterance(int(hit["id"]))
                            if row is not None:
                                hits.append((hit.get("score"), row))
                    except Exception:
                        hits = []  # смысловой поиск недоступен — откат ниже

                if hits:
                    origin = t("api.search.semantic")
                else:
                    # Поиск владельца: приватное тоже находится — с пометкой
                    # в выдаче (P11.2).
                    hits = [
                        (None, row)
                        for row in storage.search_text(
                            q, limit=limit, include_private=True
                        )
                    ]
                    origin = t("api.search.substring")

                results = []
                for score, row in hits:
                    results.append(
                        {
                            "utterance_id": row.id,
                            "conversation_id": row.conversation_id,
                            "started": dt.datetime.fromtimestamp(
                                row.started_at
                            ).strftime(t("format.day_month_time")),
                            "speaker": _speaker_of(storage, row.id),
                            "text": (row.text or "").replace("\n", " "),
                            "score": round(score, 3) if score is not None else None,
                            # P11: приватное показывается, но с видимой пометкой.
                            "is_private": row.is_private,
                        }
                    )
        except Exception as exc:
            log.warning("поиск «%s» не собрался: %s", q, exc)
            return {
                "origin": t("api.search.substring"),
                "query": q,
                "results": [],
                "error": str(exc),
            }

        return {"origin": origin, "query": q, "results": results}

    # ---------- качество за день ----------

    @router.get("/quality")
    async def ui_quality(date: str | None = Query(None)) -> dict:
        day = _parse_day(date)
        start, end = _day_bounds(day)
        try:
            with Storage(settings.db_path) as storage:
                counts = storage.quality_counts(start=start, end=end)
        except Exception as exc:
            log.warning("отчёт качества за %s не собрался: %s", day, exc)
            counts = {
                "total": 0,
                "accepted": 0,
                "rejected": 0,
                "flagged": 0,
                "by_reason": {},
            }
            return {
                **_quality_payload(settings, day, counts),
                "error": str(exc),
            }

        return _quality_payload(settings, day, counts)

    # ---------- язык интерфейса ----------

    @router.get("/language")
    async def ui_language() -> dict:
        return _language_payload(settings)

    @router.post("/language")
    async def ui_set_language(lang: str = Query(...)) -> dict:
        """Выбор из окна: пишется в каталог данных и сразу действует в процессе.

        ``auto`` забывает выбор — снова решает ``UZEL_LANG``.
        """
        code = i18n.normalize(lang)
        if code != i18n.AUTO and code not in i18n.available_languages():
            raise HTTPException(
                status_code=400, detail=t("api.err.bad_language", lang=lang)
            )
        try:
            i18n.save_lang_choice(settings.data_dir, code)
        except OSError as exc:
            log.warning("выбор языка не сохранён: %s", exc)
            raise HTTPException(status_code=500, detail=str(exc)) from exc
        i18n.configure(settings)
        return _language_payload(settings)

    return router


def _open_targets(settings: Settings) -> dict:
    from ..config import USER_ENV_FILE

    return {
        "data": settings.data_dir,
        "logs": settings.data_dir / "logs",
        "settings": USER_ENV_FILE,
        "notes": settings.vault_days_dir,
        "reports": settings.report_dir,
    }


def _open_path(path) -> bool:
    from ..tray_extras import open_path

    return open_path(path)


def _language_payload(settings: Settings) -> dict:
    return {
        "current": i18n.get_language(),
        "choice": i18n.read_lang_choice(settings.data_dir) or i18n.AUTO,
        "available": [
            {"code": code, "name": i18n.language_name(code)}
            for code in i18n.available_languages()
        ],
    }


# ---------- общие помощники ----------


def _quality_payload(settings: Settings, day: dt.date, counts: dict) -> dict:
    from ..quality import reason_title

    by_reason = [
        {"code": code, "title": reason_title(code), "count": count}
        for code, count in sorted(
            counts["by_reason"].items(), key=lambda item: (-item[1], item[0])
        )
    ]
    return {
        "date": day.isoformat(),
        "total": counts["total"],
        "accepted": counts["accepted"],
        "rejected": counts["rejected"],
        "flagged": counts["flagged"],
        "by_reason": by_reason,
        "enforce": settings.quality_enforce,
        "note": None if settings.quality_enforce else t("api.quality.observe"),
    }


def _parse_day(value: str | None) -> dt.date:
    """``None`` — сегодня, иначе ГГГГ-ММ-ДД. Остальное — HTTP 400."""
    if value is None:
        return dt.date.today()
    try:
        return dt.datetime.strptime(value, "%Y-%m-%d").date()
    except ValueError as exc:
        raise HTTPException(
            status_code=400,
            detail=t("api.err.bad_date", value=repr(value)),
        ) from exc


def _day_bounds(day: dt.date) -> tuple[float, float]:
    """Локальные сутки как полуинтервал ``[start, end)``."""
    start = dt.datetime.combine(day, dt.time.min).timestamp()
    end = dt.datetime.combine(day + dt.timedelta(days=1), dt.time.min).timestamp()
    return start, end


def _fmt_hm(timestamp: float | None) -> str | None:
    if timestamp is None:
        return None
    return dt.datetime.fromtimestamp(timestamp).strftime("%H:%M")


def _fmt_duration(seconds: float) -> str:
    seconds = max(0.0, float(seconds))
    if seconds < 60:
        return t("unit.seconds", value=f"{seconds:.0f}")
    minutes = int(seconds // 60)
    if minutes < 60:
        return t("unit.minutes", value=minutes)
    hours, rest = divmod(minutes, 60)
    return t("unit.hours_minutes", hours=hours, minutes=f"{rest:02d}")


def _bounded_int(value: str, *, low: int, high: int) -> int | None:
    """Целое в ``[low, high]`` из строки запроса или ``None``."""
    try:
        number = int(value)
    except (TypeError, ValueError):
        return None
    return number if low <= number <= high else None


def _tails_signal(settings: Settings) -> dict:
    from ..tails import safe_signal

    return safe_signal(settings.db_path)


def _count_chunks(directory) -> int:
    """Фрагменты в каталоге очереди — считаем файлы метаданных."""
    try:
        return sum(1 for _ in directory.glob("*.json"))
    except OSError:
        return 0


def _pending_calls(storage, settings, start: float, end: float, *, launcher=None) -> list[dict]:
    """Звонки суток без готового итога: в очереди, расшифрованные, упавшие.
    Каждый — та же карточка, что ``/ui/api/calls/{id}`` (с ``can_process`` и
    причиной): кнопка гаснет, пока видеокарта занята или идёт другой разбор."""
    from ..quicklane import call_card

    rows = storage._conn.execute(  # noqa: SLF001
        """SELECT k.call_id, p.name AS person FROM calls k
           LEFT JOIN people p ON p.id = k.person_id
           WHERE k.started_at >= ? AND k.started_at < ?
             AND k.status IN ('queued', 'transcribed', 'failed')
           ORDER BY k.started_at""",
        (start, end),
    ).fetchall()
    out = []
    for row in rows:
        card = call_card(storage, settings, row["call_id"], launcher=launcher)
        if card is None:
            continue
        card["person"] = row["person"] or card["person"] or card["number"]
        card["time"] = _fmt_hm(card["started_at"])
        out.append(card)
    return out


def _pulse_brief(request: Request) -> dict | None:
    """Пульс для шапки: машинный код и готовая строка. Сбой — ``None``, шапка живёт."""
    try:
        from ..pulse import private_now, render_line

        snap = request.app.state.pulse.snapshot(private=private_now(request.app.state.privacy))
        return {"state": snap.state, "line": render_line(snap)}
    except Exception:
        log.debug("пульс для шапки не собран", exc_info=True)
        return None


def _safe_stats(settings: Settings) -> dict:
    try:
        with Storage(settings.db_path) as storage:
            return storage.stats()
    except Exception as exc:
        log.warning("статистика базы не собралась: %s", exc)
        return {
            "conversations": 0,
            "utterances": 0,
            "facts": 0,
            "tasks": 0,
            "people": 0,
            "tags": 0,
            "error": str(exc),
        }


def _conversation_card(storage: Storage, row, facts: int, tasks: int) -> dict:
    """Карточка разговора для ленты: без дословных реплик."""
    started = dt.datetime.fromtimestamp(row["started_at"])
    ended = dt.datetime.fromtimestamp(row["ended_at"])
    duration = max(0.0, row["ended_at"] - row["started_at"])
    return {
        "id": row["id"],
        "started_at": row["started_at"],
        "ended_at": row["ended_at"],
        "started": started.strftime("%H:%M"),
        "ended": ended.strftime("%H:%M"),
        "duration": _fmt_duration(duration),
        "status": row["status"],
        "summary": row["summary"],
        "tags": storage.tags_of(row["id"]),
        "participants": _participants(storage, row["id"]),
        "utterances": len(storage.utterances_of(row["id"])),
        "facts": facts,
        "tasks": tasks,
        # 1.2.0: разговор звонка несёт call_id — телефон склеивает его со
        # своей карточкой звонка, а не показывает дважды.
        "source": row["source"] if "source" in row.keys() else "pendant",
        "call_id": _call_id_of(storage, row),
    }


def _call_id_of(storage: Storage, row) -> str | None:
    if "source" not in row.keys() or row["source"] != "call":
        return None
    found = storage._conn.execute(  # noqa: SLF001
        "SELECT call_id FROM calls WHERE conversation_id=?", (row["id"],)
    ).fetchone()
    return found["call_id"] if found else None


def _task_dict(task) -> dict:
    return {
        "id": task["id"],
        "text": task["text"],
        "assignee": task["assignee"],
        "due": task["due"],
        "status": task["status"],
        "exported": task["exported_at"] is not None,
        "conversation_id": task["conversation_id"],
    }


def _participants(storage: Storage, conversation_id: int) -> list[str]:
    """Участники — только из ``people`` через ``utterances.speaker_id``.

    Подход тот же, что в MCP (``_participants`` в tools.py).
    """
    with storage.transaction() as conn:
        rows = conn.execute(
            """SELECT DISTINCT p.name FROM people p
               JOIN utterances u ON u.speaker_id = p.id
               WHERE u.conversation_id=? ORDER BY p.name""",
            (conversation_id,),
        ).fetchall()
    return [row["name"] for row in rows]


def _speakers_of(storage: Storage, conversation_id: int) -> dict[int, str | None]:
    """id реплики → имя говорящего (или None, если не размечен)."""
    with storage.transaction() as conn:
        rows = conn.execute(
            """SELECT u.id AS utterance_id, p.name AS name
               FROM utterances u
               LEFT JOIN people p ON p.id = u.speaker_id
               WHERE u.conversation_id=?""",
            (conversation_id,),
        ).fetchall()
    return {row["utterance_id"]: row["name"] for row in rows}


def _speaker_of(storage: Storage, utterance_id: int) -> str | None:
    with storage.transaction() as conn:
        row = conn.execute(
            """SELECT p.name AS name FROM utterances u
               LEFT JOIN people p ON p.id = u.speaker_id WHERE u.id=?""",
            (utterance_id,),
        ).fetchone()
    return row["name"] if row and row["name"] else None
