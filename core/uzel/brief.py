"""1.2.0: утренняя сводка (ТЗ 23.11.2026, раздел 4; сценарии B1–B4, раунды 3–5).

Сводка за сегодня — это, первой строкой, честный итог вчерашних записей
(сколько разобрано, сколько ждёт повтора и почему), затем дела, по которым
идти на планёрку: просроченное и мои сроки сегодня, что мне обещали на
сегодня, сколько новых хвостов ждёт разбора.

Главный риск, названный пользователем: пустой список после сбоя легко принять
за день без обещаний. Поэтому неполный итог всегда помечен («вчерашние
обещания ещё могут появиться»), а записи за вчера — готовые и ждущие —
перечислены (оговорка 1 подписи).

Запись за день — звонок (готов: ``analysed``/``empty``), разговор кулона
(готов: разобран или отсеян фильтром; ждёт: открыт или упал разбор) и кусок
кулона, ещё не собранный в разговор (реплики с паузами меньше
``conversation_gap_s``, ждёт расшифровки).

Где живёт: ``GET /ui/api/brief``, блок сверху «Дня» в окне, MCP ``brief``,
блок в заметке сегодняшнего дня в Obsidian между маркерами (служба пишет его
в ``UZEL_BRIEF_AT`` и после каждого прогона, окно для этого не нужно).
"""

from __future__ import annotations

import json
import logging
import re
import threading
from datetime import date, datetime, timedelta
from datetime import time as dtime
from pathlib import Path

from . import runstate
from .i18n import data as i18n_data
from .i18n import get_language, t, tn

log = logging.getLogger(__name__)

BRIEF_START = "<!-- uzel:brief:start -->"
BRIEF_END = "<!-- uzel:brief:end -->"
_BLOCK = re.compile(re.escape(BRIEF_START) + r".*?" + re.escape(BRIEF_END) + r"\n?", re.S)
ITEMS_PER_SECTION = 3
# Исполнитель задачи кулона, который значит «я» (пусто — тоже я: кулон слышит владельца).
_ME = {"", "я", "мне", "me", "i", "myself"}
_READY_CALL = ("analysed", "empty")
_PENDING_CONVERSATION = ("open", "nlu_failed")
# Код остановки прогона → ключ причины.
_REASONS = {
    "gpu_busy": "brief.reason.gpu_busy",
    "time-limit": "brief.reason.time_limit",
    "stop-file": "brief.reason.stopped",
    "cancelled": "brief.reason.stopped",
    "stt-fused": "brief.reason.failed",
    "llm-fused": "brief.reason.failed",
    "decoder-unavailable": "brief.reason.failed",
}


def day_bounds(day: date) -> tuple[float, float]:
    start = datetime.combine(day, dtime(0, 0)).timestamp()
    return start, datetime.combine(day + timedelta(days=1), dtime(0, 0)).timestamp()


def human_date(day: date, *, lang: str | None = None) -> str:
    months = i18n_data("format.months_genitive", lang=lang) or []
    month = months[day.month - 1] if len(months) == 12 else str(day.month)
    return t("format.day_month", lang=lang, day=day.day, month=month)


def is_mine(assignee: str | None) -> bool:
    return (assignee or "").strip().lower() in _ME


# ---------- записи за день ----------


def day_records(storage, settings, day: date) -> list[dict]:
    """Записи за сутки с признаком готовности, по времени."""
    start, end = day_bounds(day)
    records: list[dict] = []
    conn = storage._conn  # noqa: SLF001 — чтение, собственная выборка сводки
    for row in conn.execute(
        """SELECT k.*, p.name AS person FROM calls k
           LEFT JOIN people p ON p.id = k.person_id
           WHERE k.started_at >= ? AND k.started_at < ? ORDER BY k.started_at""",
        (start, end),
    ):
        records.append({
            "kind": "call",
            "started_at": row["started_at"],
            "ended_at": row["started_at"] + (row["duration_s"] or 0),
            "person": row["person"] or row["name"] or row["number"],
            "status": "ready" if row["status"] in _READY_CALL else "pending",
            "state": row["status"],
            "call_id": row["call_id"],
            "conversation_id": row["conversation_id"],
        })
    for row in conn.execute(
        """SELECT * FROM conversations
           WHERE started_at >= ? AND started_at < ? AND COALESCE(source, 'pendant') != 'call'
           ORDER BY started_at""",
        (start, end),
    ):
        records.append({
            "kind": "pendant",
            "started_at": row["started_at"],
            "ended_at": row["ended_at"],
            "person": None,
            "status": "pending" if row["status"] in _PENDING_CONVERSATION else "ready",
            "state": row["status"],
            "call_id": None,
            "conversation_id": row["id"],
        })
    # Реплики кулона, ещё не собранные в разговор: куски по паузам.
    gap = float(settings.conversation_gap_s)
    cluster: dict | None = None
    for row in conn.execute(
        """SELECT started_at, ended_at FROM utterances
           WHERE conversation_id IS NULL AND started_at >= ? AND started_at < ?
             AND status IN ('pending', 'failed', 'transcribed')
           ORDER BY started_at""",
        (start, end),
    ):
        if cluster is not None and row["started_at"] - cluster["ended_at"] <= gap:
            cluster["ended_at"] = max(cluster["ended_at"], row["ended_at"])
            continue
        cluster = {
            "kind": "pendant",
            "started_at": row["started_at"],
            "ended_at": row["ended_at"],
            "person": None,
            "status": "pending",
            "state": "untranscribed",
            "call_id": None,
            "conversation_id": None,
        }
        records.append(cluster)
    records.sort(key=lambda item: item["started_at"])
    for item in records:
        item["label"] = record_label(item)
    return records


def record_label(item: dict, *, lang: str | None = None) -> str:
    when = datetime.fromtimestamp(item["started_at"]).strftime("%H:%M")
    kind = t("brief.record.call" if item["kind"] == "call" else "brief.record.pendant", lang=lang)
    who = f" · {item['person']}" if item.get("person") else ""
    state = t(f"brief.record.{item['status']}", lang=lang)
    return f"{when} · {kind}{who} — {state}"


# ---------- причина ----------


def failure_reason(records: list[dict], runs: list[dict], day: date) -> str:
    """Ключ причины для неполного итога. Прогонов после записей не было — «не запускался»."""
    pending = [r for r in records if r["status"] == "pending"]
    if not pending:
        return ""
    newest = max(r["started_at"] for r in pending)
    after = [run for run in runs if float(run.get("started_at") or 0) >= newest]
    if not after:
        return "brief.reason.not_started"
    last = max(after, key=lambda run: float(run.get("started_at") or 0))
    stopped = last.get("stopped_by")
    if stopped in _REASONS:
        return _REASONS[stopped]
    if not last.get("ok", True) or any(r["state"] in ("failed", "nlu_failed") for r in pending):
        return "brief.reason.failed"
    return "brief.reason.unknown"


def completeness_unknown(pulse, day: date, alerts) -> bool:
    """В рабочие часы вчера были интервалы «нет отчётов телефона» (B4)."""
    if pulse is None:
        return False
    try:
        intervals = pulse.intervals(day, private=False)
    except Exception:
        return False
    return any(
        item["state"] == "no_reports" and alerts.work_seconds(item["from"], item["to"]) > 0
        for item in intervals
    )


# ---------- дела ----------


def _due_items(storage, today: date) -> list[dict]:
    from .storage import Storage

    rows = storage._conn.execute(  # noqa: SLF001
        f"""{Storage._TAIL_SELECT}
            WHERE t.status = 'open' AND t.due IS NOT NULL AND t.due != '' AND t.due <= ?
            ORDER BY t.due, t.id""",
        (today.isoformat(),),
    ).fetchall()
    items = []
    for row in rows:
        source = row["source"] or "pendant"
        if source == "call":
            mine = (row["owner"] or "me") == "me"
            person = row["person"]
        else:
            mine = is_mine(row["assignee"])
            person = None if mine else row["assignee"]
        said_at = row["conversation_started_at"]
        items.append({
            "id": int(row["id"]),
            "text": row["text"],
            "due": row["due"],
            "mine": mine,
            "person": person,
            "source": source,
            "conversation_id": row["conversation_id"],
            "conversation_date": (
                datetime.fromtimestamp(said_at).date().isoformat() if said_at else None
            ),
            "overdue": row["due"] < today.isoformat(),
        })
    return items


def _section_line(key: str, items: list[dict], *, lang: str | None) -> str | None:
    if not items:
        return None
    shown = []
    for item in items[:ITEMS_PER_SECTION]:
        text = item["text"]
        if item.get("person"):
            text += f" ({item['person']})"
        if item.get("overdue"):
            text += t("brief.item.overdue", lang=lang, due=item["due"])
        shown.append(text)
    line = t(key, lang=lang, items="; ".join(shown))
    more = len(items) - ITEMS_PER_SECTION
    if more > 0:
        line += " " + tn("brief.more", more, lang=lang)
    return line


# ---------- сводка ----------


def compose(storage, settings, *, today: date | None = None, pulse=None, lang=None) -> dict:
    from .pulse import load_alerts

    lang = lang or get_language()
    today = today or date.today()
    yesterday = today - timedelta(days=1)
    records = day_records(storage, settings, yesterday)
    total = len(records)
    pending = sum(1 for r in records if r["status"] == "pending")
    ready = total - pending
    runs = runstate.read_runs(settings.data_dir, since=day_bounds(yesterday)[0])
    reason_key = failure_reason(records, runs, yesterday)
    alerts = load_alerts(settings.data_dir)
    unknown = completeness_unknown(pulse, yesterday, alerts)

    when = human_date(yesterday, lang=lang)
    if total == 0:
        first = t("brief.first.empty", lang=lang, date=when)
    elif pending == 0:
        first = t("brief.first.all", lang=lang, date=when, ready=ready, total=total)
    elif reason_key == "brief.reason.not_started":
        first = t("brief.first.not_started", lang=lang, date=when)
    else:
        first = t(
            "brief.first.partial", lang=lang, date=when, ready=ready,
            of_total=tn("brief.of_total", total, lang=lang),
            pending=tn("brief.pending", pending, lang=lang), reason=t(reason_key, lang=lang),
        )
    if unknown:
        first += " " + t("brief.completeness_unknown", lang=lang)

    items = _due_items(storage, today)
    mine = [i for i in items if i["mine"]]
    promised = [i for i in items if not i["mine"]]
    new_tails = int(
        storage._conn.execute(  # noqa: SLF001
            "SELECT COUNT(*) FROM tasks WHERE status='new'"
        ).fetchone()[0]
    )

    lines = [first]
    if pending:
        lines.append(t("brief.may_appear", lang=lang))
    for key, group in (("brief.section.mine", mine), ("brief.section.promised", promised)):
        line = _section_line(key, group, lang=lang)
        if line:
            lines.append(line)
    if new_tails:
        lines.append(tn("brief.new_tails", new_tails, lang=lang))
    if len(lines) == 1:
        lines.append(t("brief.nothing_due", lang=lang))

    return {
        "date": today.isoformat(),
        "for_date": yesterday.isoformat(),
        "first_line": first,
        "lines": lines,
        "counts": {"total": total, "ready": ready, "pending": pending},
        "complete": pending == 0,
        "completeness_unknown": unknown,
        "may_appear": pending > 0,
        "reason": reason_key.rsplit(".", 1)[-1] if reason_key else None,
        "retry": pending > 0,
        "records": records,
        "mine": mine,
        "promised": promised,
        "new_tails": new_tails,
    }


# ---------- Obsidian ----------


def render_block(brief: dict, *, lang: str | None = None) -> str:
    """Блок для заметки дня: строки сводки и ссылки на дни источников."""
    note = t("export.day.file", lang=lang, date="{d}").removesuffix(".md")

    def link(item: dict) -> str:
        if not item.get("conversation_date"):
            return ""
        # Заметка дня + номер разговора: в ней заголовок «… · разговор N».
        target = f"[[{note.replace('{d}', item['conversation_date'])}]]"
        return " — " + t("brief.source_link", lang=lang, link=target, id=item["conversation_id"])

    out = [BRIEF_START, f"> [!summary] {t('brief.title', lang=lang)}"]
    for line in brief["lines"]:
        out.append(f"> {line}")
    sources = [*brief["mine"][:ITEMS_PER_SECTION], *brief["promised"][:ITEMS_PER_SECTION]]
    linked = [f"> - {item['text']}{link(item)}" for item in sources if link(item)]
    if linked:
        out.append(f"> {t('brief.sources', lang=lang)}")
        out.extend(linked)
    out.append(BRIEF_END)
    return "\n".join(out) + "\n"


def _insert_block(text: str, block: str) -> str:
    """Один блок: старый заменяется на месте; нового — после frontmatter."""
    if BRIEF_START in text:
        return _BLOCK.sub(lambda _m: block, text, count=1)
    if text.startswith("---\n"):
        end = text.find("\n---\n", 4)
        if end != -1:
            cut = end + len("\n---\n")
            return text[:cut] + "\n" + block + "\n" + text[cut:].lstrip("\n")
    return block + ("\n" + text if text else "")


def existing_block_text(text: str) -> str | None:
    """Блок сводки из текста заметки (или ``None``)."""
    match = _BLOCK.search(text)
    return match.group(0).rstrip("\n") if match else None


def note_path(settings, day: date, *, lang: str | None = None) -> Path:
    return Path(settings.vault_days_dir) / t("export.day.file", lang=lang, date=day.isoformat())


def write_note(settings, brief: dict, *, lang: str | None = None) -> Path:
    """Пишет блок в заметку сегодняшнего дня; текст вне блока не трогает."""
    day = date.fromisoformat(brief["date"])
    path = note_path(settings, day, lang=lang)
    path.parent.mkdir(parents=True, exist_ok=True)
    try:
        current = path.read_text(encoding="utf-8")
    except FileNotFoundError:
        current = ""
    path.write_text(_insert_block(current, render_block(brief, lang=lang)), encoding="utf-8")
    return path


def refresh(settings, *, today: date | None = None, pulse=None) -> dict | None:
    """Пересобрать сводку и блок в Obsidian. Сбой не роняет вызывающего."""
    from .pulse import Pulse
    from .storage import Storage

    try:
        with Storage(settings.db_path) as storage:
            brief = compose(
                storage, settings, today=today,
                pulse=pulse if pulse is not None else Pulse(settings.data_dir),
            )
        write_note(settings, brief)
        _mark_written(settings, brief["date"])
        return brief
    except Exception:
        log.exception("утренняя сводка не собрана")
        return None


# ---------- служба: к 09:30 и при запуске ----------


def _state_path(settings) -> Path:
    return runstate.run_dir(settings.data_dir) / "brief.json"


def _mark_written(settings, day: str) -> None:
    try:
        path = _state_path(settings)
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(json.dumps({"written_for": day}), encoding="utf-8")
    except OSError:
        log.debug("отметка сводки не записана", exc_info=True)


def written_for(settings) -> str | None:
    try:
        return json.loads(_state_path(settings).read_text(encoding="utf-8")).get("written_for")
    except (OSError, ValueError, AttributeError):
        return None


def brief_due(at: str, now: datetime, written: str | None) -> bool:
    """Пора: время сводки сегодня прошло, а за сегодня её ещё не писали
    (ПК включили после 09:30 — пишем при первой проверке, B4)."""
    hh, mm = (int(part) for part in at.split(":"))
    return now.time() >= dtime(hh, mm) and written != now.date().isoformat()


class BriefScheduler:
    CHECK_S = 30.0

    def __init__(self, settings, at: str, *, pulse=None, now=datetime.now) -> None:
        self.settings = settings
        self.at = at
        self.pulse = pulse
        self._now = now
        self._stop = threading.Event()
        self._thread: threading.Thread | None = None

    def tick(self) -> bool:
        now = self._now()
        if not brief_due(self.at, now, written_for(self.settings)):
            return False
        return refresh(self.settings, today=now.date(), pulse=self.pulse) is not None

    def start(self) -> None:
        self._thread = threading.Thread(target=self._loop, name="uzel-brief", daemon=True)
        self._thread.start()

    def _loop(self) -> None:
        try:
            self.tick()  # сразу при запуске: ПК включили после 09:30
        except Exception:
            log.exception("утренняя сводка споткнулась")
        while not self._stop.wait(self.CHECK_S):
            try:
                self.tick()
            except Exception:
                log.exception("утренняя сводка споткнулась")

    def stop(self) -> None:
        self._stop.set()
        if self._thread is not None:
            self._thread.join(timeout=2.0)
