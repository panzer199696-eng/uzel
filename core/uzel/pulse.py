"""1.2.0: пульс записи и сторож молчания (ТЗ 23.11.2026, раздел 1).

Пульс показывает только подтверждённое (UX-раунд 4, правка 1): когда телефон
последний раз отчитался, был ли в отчёте подключён кулон и когда ПК последний
раз принял звук. Слова «записано» здесь нет — его нельзя подтвердить.

Состояния (машинные коды, текст — в каталоге ``pulse.state.*``):

- ``ok`` — свежий отчёт, кулон подключён (тишина — тоже ``ok``: в тишине
  пакетов мало, и это не обрыв, сценарий A1);
- ``pendant_off`` — телефон жив и сообщает, что кулон отключён (A2);
- ``no_reports`` — отчёты перестали приходить: ColorOS убила мост, телефон
  вне сети — ПК не различает, поэтому «запись не подтверждена» (A3, A4);
- ``private`` — пауза, заглушка или стоп-зона (A5);
- ``never`` — телефон ещё не выходил на связь.

Смены состояния пишутся в ``<data>/run/pulse.jsonl`` — из них строятся интервалы
дня, и интервал «нет отчётов телефона» остаётся в ленте после восстановления.

Сторож считает молчание только внутри рабочих часов (``alerts.json``): обрыв в
23:00 начинает отсчёт в 08:30, сигнал — в 08:35. Снятие «Привата» обнуляет
отсчёт. Один сигнал на один обрыв.
"""

from __future__ import annotations

import json
import logging
import re
import threading
import time
from dataclasses import asdict, dataclass, field
from datetime import date, datetime, timedelta
from datetime import time as dtime
from pathlib import Path

from .device import PC_BRIDGE_UID, STALE_AFTER_S

log = logging.getLogger(__name__)

PULSE_KEEP_DAYS = 14
# В ленту дня идут только отклонения: «всё в порядке» и «телефона ещё не было» — не дыры.
_NOT_GAPS = ("ok", "never")
STATES = ("ok", "pendant_off", "no_reports", "private", "never")
_HHMM = re.compile(r"^([01]\d|2[0-3]):([0-5]\d)$")


# ---------- настройки тревоги ----------


@dataclass
class AlertSettings:
    """Настройки тревоги. По умолчанию — из раунда 3: Пн–Пт 08:30–19:00, 5 минут,
    телефон включён, Telegram выключен, рабочей субботы нет."""

    days: list[int] = field(default_factory=lambda: [1, 2, 3, 4, 5])
    from_: str = "08:30"
    to: str = "19:00"
    threshold_min: int = 5
    phone: bool = True
    telegram: bool = False
    saturday: str | None = None
    version: int = 1

    def as_dict(self) -> dict:
        data = asdict(self)
        data["from"] = data.pop("from_")
        return data

    @classmethod
    def from_dict(cls, data: dict) -> AlertSettings:
        """Строгий разбор: для сторожа «ошибиться молча» хуже, чем отказать."""
        if not isinstance(data, dict):
            raise ValueError("alerts: ожидается объект")
        base = cls()
        days = data.get("days", base.days)
        if (
            not isinstance(days, list)
            or not all(isinstance(d, int) and not isinstance(d, bool) and 1 <= d <= 7 for d in days)
        ):
            raise ValueError("alerts.days: список чисел 1–7")
        start = data.get("from", base.from_)
        end = data.get("to", base.to)
        for name, value in (("from", start), ("to", end)):
            if not isinstance(value, str) or not _HHMM.match(value):
                raise ValueError(f"alerts.{name}: время ЧЧ:ММ")
        if start >= end:
            raise ValueError("alerts: начало рабочих часов позже конца")
        threshold = data.get("threshold_min", base.threshold_min)
        if (
            not isinstance(threshold, int)
            or isinstance(threshold, bool)
            or not 1 <= threshold <= 240
        ):
            raise ValueError("alerts.threshold_min: от 1 до 240 минут")
        saturday = data.get("saturday", None)
        if saturday is not None:
            try:
                date.fromisoformat(saturday)
            except (TypeError, ValueError):
                raise ValueError("alerts.saturday: дата ГГГГ-ММ-ДД или null") from None
        flags = {}
        for name in ("phone", "telegram"):
            value = data.get(name, getattr(base, name))
            if not isinstance(value, bool):
                raise ValueError(f"alerts.{name}: true или false")
            flags[name] = value
        version = data.get("version", base.version)
        if not isinstance(version, int) or isinstance(version, bool) or version < 1:
            version = 1
        return cls(
            days=sorted(set(days)),
            from_=start,
            to=end,
            threshold_min=threshold,
            saturday=saturday,
            version=version,
            **flags,
        )

    def work_window(self, day: date) -> tuple[datetime, datetime] | None:
        """Рабочие часы этих суток или ``None`` — сутки тихие."""
        working = day.isoweekday() in self.days or (
            self.saturday is not None and day.isoformat() == self.saturday
        )
        if not working:
            return None
        start = dtime.fromisoformat(self.from_)
        end = dtime.fromisoformat(self.to)
        return datetime.combine(day, start), datetime.combine(day, end)

    def is_work_time(self, moment: float) -> bool:
        when = datetime.fromtimestamp(moment)
        window = self.work_window(when.date())
        return window is not None and window[0] <= when < window[1]

    def work_seconds(self, start: float, end: float) -> float:
        """Сколько секунд из ``[start, end)`` приходится на рабочие часы."""
        if end <= start:
            return 0.0
        total = 0.0
        day = datetime.fromtimestamp(start).date()
        last = datetime.fromtimestamp(end).date()
        while day <= last:
            window = self.work_window(day)
            if window is not None:
                a, b = window[0].timestamp(), window[1].timestamp()
                total += max(0.0, min(end, b) - max(start, a))
            day += timedelta(days=1)
        return total


def alerts_path(data_dir: Path | str) -> Path:
    return Path(data_dir) / "alerts.json"


def load_alerts(data_dir: Path | str) -> AlertSettings:
    """Настройки с диска; нет файла или он битый — умолчания (с записью в журнал)."""
    path = alerts_path(data_dir)
    try:
        return AlertSettings.from_dict(json.loads(path.read_text(encoding="utf-8")))
    except FileNotFoundError:
        return AlertSettings()
    except (OSError, ValueError) as exc:
        log.warning("настройки тревоги не прочитаны (%s) — беру умолчания", exc)
        return AlertSettings()


def save_alerts(data_dir: Path | str, changes: dict) -> AlertSettings:
    """Применяет правку поверх текущих настроек, поднимает ``version``."""
    current = load_alerts(data_dir).as_dict()
    merged = {**current, **{k: v for k, v in changes.items() if k != "version"}}
    merged["version"] = current["version"] + 1
    settings = AlertSettings.from_dict(merged)
    path = alerts_path(data_dir)
    path.parent.mkdir(parents=True, exist_ok=True)
    tmp = path.with_suffix(".tmp")
    tmp.write_text(json.dumps(settings.as_dict(), ensure_ascii=False, indent=1), encoding="utf-8")
    tmp.replace(path)
    return settings


# ---------- пульс ----------


def pulse_dir(data_dir: Path | str) -> Path:
    return Path(data_dir) / "run"


@dataclass
class PulseSnapshot:
    state: str
    last_report_at: float | None
    last_audio_at: float | None
    connected: bool | None
    spooled: int | None
    since: float | None  # с какого момента держится текущее состояние

    def as_dict(self) -> dict:
        return asdict(self)


class Pulse:
    """Держатель пульса: последний отчёт телефона, последний звук на ПК,
    смены состояния в журнале и решение сторожа.

    ``data_dir`` не задан — всё в памяти (тесты).
    """

    def __init__(self, data_dir: Path | str | None = None, *, clock=time.time) -> None:
        self._dir = pulse_dir(data_dir) if data_dir is not None else None
        self._data_dir = Path(data_dir) if data_dir is not None else None
        self._clock = clock
        self._lock = threading.Lock()
        self.last_report_at: float | None = None
        self.last_audio_at: float | None = None
        self.connected: bool | None = None
        self.spooled: int | None = None
        self.alerts_seen_version: int | None = None
        self.alerts_seen_at: float | None = None
        self._state: str | None = None
        self._since: float | None = None
        self._private_until: float | None = None  # конец последнего «Привата»
        self.notified_episode: str | None = None
        self._load()

    # ----- хранение -----

    @property
    def _state_path(self) -> Path | None:
        return self._dir / "pulse.json" if self._dir else None

    @property
    def _log_path(self) -> Path | None:
        return self._dir / "pulse.jsonl" if self._dir else None

    def _load(self) -> None:
        path = self._state_path
        if path is None:
            return
        try:
            data = json.loads(path.read_text(encoding="utf-8"))
        except (OSError, ValueError):
            return
        for name in (
            "last_report_at", "last_audio_at", "connected", "spooled",
            "alerts_seen_version", "alerts_seen_at", "notified_episode",
        ):
            if name in data:
                setattr(self, name, data[name])
        self._state = data.get("state")
        self._since = data.get("since")
        self._private_until = data.get("private_until")

    def _save(self) -> None:
        path = self._state_path
        if path is None:
            return
        data = {
            "last_report_at": self.last_report_at,
            "last_audio_at": self.last_audio_at,
            "connected": self.connected,
            "spooled": self.spooled,
            "alerts_seen_version": self.alerts_seen_version,
            "alerts_seen_at": self.alerts_seen_at,
            "notified_episode": self.notified_episode,
            "state": self._state,
            "since": self._since,
            "private_until": self._private_until,
        }
        try:
            path.parent.mkdir(parents=True, exist_ok=True)
            tmp = path.with_suffix(".tmp")
            tmp.write_text(json.dumps(data), encoding="utf-8")
            tmp.replace(path)
        except OSError:
            log.debug("пульс не сохранён", exc_info=True)

    def _append(self, at: float, state: str) -> None:
        path = self._log_path
        if path is None:
            self._memory_log.append({"at": at, "state": state})
            return
        try:
            path.parent.mkdir(parents=True, exist_ok=True)
            with path.open("a", encoding="utf-8") as fh:
                fh.write(json.dumps({"at": at, "state": state}) + "\n")
        except OSError:
            log.debug("смена пульса не записана", exc_info=True)

    @property
    def _memory_log(self) -> list[dict]:
        if not hasattr(self, "_mem"):
            self._mem: list[dict] = []
        return self._mem

    def events(self) -> list[dict]:
        path = self._log_path
        if path is None:
            return list(self._memory_log)
        out: list[dict] = []
        try:
            lines = path.read_text(encoding="utf-8").splitlines()
        except OSError:
            return out
        for line in lines:
            try:
                item = json.loads(line)
                out.append({"at": float(item["at"]), "state": str(item["state"])})
            except (ValueError, KeyError, TypeError):
                continue
        return out

    def prune(self, *, now: float | None = None) -> None:
        """Журнал смен — не старше 14 суток (последнее событие до границы
        оставляем: без него неизвестно, с чего начались сутки)."""
        path = self._log_path
        if path is None:
            return
        now = self._clock() if now is None else now
        border = now - PULSE_KEEP_DAYS * 86400
        events = self.events()
        older = [e for e in events if e["at"] < border]
        keep = older[-1:] + [e for e in events if e["at"] >= border]
        if len(keep) == len(events):
            return
        try:
            path.write_text("".join(json.dumps(e) + "\n" for e in keep), encoding="utf-8")
        except OSError:
            log.debug("журнал пульса не подрезан", exc_info=True)

    # ----- входящие события -----

    def on_report(
        self,
        uid: str,
        *,
        connected: bool,
        spooled: int,
        alerts_version: int | None = None,
        private: bool = False,
        now: float | None = None,
    ) -> None:
        if uid == PC_BRIDGE_UID:
            # Мост на этом ПК — у него свой сторож в трее; кулон в этот момент у телефона.
            return
        now = self._clock() if now is None else now
        with self._lock:
            # Приёмка, дефект 3: молчание дольше срока, которое сторож не успел
            # зафиксировать (тик раз в 30 с), — всё равно интервал в истории.
            if (
                self.last_report_at is not None
                and now - self.last_report_at > STALE_AFTER_S
                and self._state != "no_reports"
                and not private
            ):
                self._transition("no_reports", now)
            self.last_report_at = now
            self.connected = bool(connected)
            self.spooled = int(spooled)
            if alerts_version is not None and alerts_version != self.alerts_seen_version:
                self.alerts_seen_version = alerts_version
                self.alerts_seen_at = now
            self._transition(self._compute(private=private, now=now), now)
            self._save()

    def on_audio(self, *, now: float | None = None) -> None:
        """ПК принял фрагмент звука. Файл состояния не трогаем на каждом
        фрагменте — его перепишет ближайший отчёт телефона (раз в 30 с)."""
        # Приёмка, дефект 2: время ПРИЁМА, а не записи — по нему видно, когда
        # дошёл накопленный на телефоне звук. Назад не откатываем.
        moment = self._clock() if now is None else now
        if self.last_audio_at is None or moment > self.last_audio_at:
            self.last_audio_at = moment

    # ----- решение -----

    def _compute(self, *, private: bool, now: float) -> str:
        if private:
            return "private"
        if self.last_report_at is None:
            return "never"
        if now - self.last_report_at > STALE_AFTER_S:
            return "no_reports"
        return "ok" if self.connected else "pendant_off"

    def _transition(self, state: str, now: float) -> None:
        if state == self._state:
            return
        if self._state == "private":
            self._private_until = now
        at = now
        if state == "no_reports" and self.last_report_at is not None:
            # Молчание началось с последнего отчёта, а не с момента, когда его заметили.
            at = self.last_report_at
        self._state = state
        self._since = at
        self._append(at, state)

    def tick(self, *, private: bool, now: float | None = None) -> str:
        """Пересчёт без отчёта (сторож зовёт раз в 30 с): ловит ``no_reports``."""
        now = self._clock() if now is None else now
        with self._lock:
            before = self._state
            self._transition(self._compute(private=private, now=now), now)
            if self._state != before:
                self._save()
            return self._state or "never"

    def snapshot(self, *, private: bool, now: float | None = None) -> PulseSnapshot:
        now = self._clock() if now is None else now
        state = self._compute(private=private, now=now)
        since = self._since if state == self._state else None
        return PulseSnapshot(
            state=state,
            last_report_at=self.last_report_at,
            last_audio_at=self.last_audio_at,
            connected=self.connected,
            spooled=self.spooled,
            since=since,
        )

    def silence_alert(
        self, alerts: AlertSettings, *, private: bool, now: float | None = None
    ) -> dict | None:
        """Пора ли резервному сигналу ПК: нет отчётов телефона дольше порога
        рабочего времени. Отсчёт — с последнего отчёта или конца «Привата»,
        что позже. ``None`` — молчим."""
        now = self._clock() if now is None else now
        if private or self.last_report_at is None:
            return None
        if now - self.last_report_at <= STALE_AFTER_S:
            return None
        start = self.last_report_at
        if self._private_until is not None and self._private_until > start:
            start = self._private_until
        silent = alerts.work_seconds(start, now)
        if silent < alerts.threshold_min * 60:
            return None
        return {
            "episode": f"{self.last_report_at:.0f}",
            "last_report_at": self.last_report_at,
            "silent_min": round(silent / 60.0),
        }

    def take_alert(
        self, alerts: AlertSettings, *, private: bool, now: float | None = None
    ) -> dict | None:
        """``silence_alert``, но не больше одного раза на обрыв."""
        with self._lock:
            alert = self.silence_alert(alerts, private=private, now=now)
            if alert is None or alert["episode"] == self.notified_episode:
                return None
            self.notified_episode = alert["episode"]
            self._save()
            return alert

    # ----- интервалы дня -----

    def intervals(self, day: date, *, private: bool, now: float | None = None) -> list[dict]:
        """Смены состояния, попавшие в сутки ``day``, как интервалы ``[from, to)``.
        Состояние ``ok`` в ленту не попадает — показываем только отклонения."""
        now = self._clock() if now is None else now
        start = datetime.combine(day, dtime(0, 0)).timestamp()
        end = min(start + 86400, now)
        if end <= start:
            return []
        events = sorted(self.events(), key=lambda e: e["at"])
        state_at_start = None
        timeline: list[dict] = []
        for event in events:
            if event["at"] < start:
                state_at_start = event["state"]
            elif event["at"] < end:
                timeline.append(event)
        out: list[dict] = []
        current, current_from = state_at_start, start
        for event in timeline:
            if current is not None and current not in _NOT_GAPS and event["at"] > current_from:
                out.append({"state": current, "from": current_from, "to": event["at"]})
            current, current_from = event["state"], event["at"]
        if current is not None and current not in _NOT_GAPS and end > current_from:
            live = self._compute(private=private, now=now) if end == now else None
            out.append({
                "state": current,
                "from": current_from,
                "to": end,
                "open": live == current,
            })
        return out


def private_now(gate) -> bool:
    """«Приват» для пульса: запись сейчас выключена (пауза, заглушка, стоп-зона)."""
    try:
        return bool(gate.state().muted)
    except Exception:
        return False


# ---------- служба: сторож и резерв Telegram ----------


class PulseWatch:
    """Раз в 30 с пересчитывает пульс (ловит «нет отчётов») и, если в настройках
    включён Telegram и задан отдельный чат, шлёт один технический сигнал на обрыв."""

    CHECK_S = 30.0

    def __init__(self, pulse: Pulse, gate, settings, *, notifier=None, clock=time.time) -> None:
        self.pulse = pulse
        self.gate = gate
        self.settings = settings
        self._clock = clock
        self._notifier = notifier
        self._stop = threading.Event()
        self._thread: threading.Thread | None = None

    def notifier(self):
        if self._notifier is not None:
            return self._notifier
        from .export.telegram import TelegramNotifier

        return TelegramNotifier(self.settings.telegram_token, self.settings.alert_telegram_chat_id)

    def tick(self, *, now: float | None = None) -> bool:
        """``True`` — сигнал отправлен."""
        from .i18n import t

        now = self._clock() if now is None else now
        private = private_now(self.gate)
        self.pulse.tick(private=private, now=now)
        alerts = load_alerts(self.settings.data_dir)
        if not alerts.telegram or not self.settings.alert_telegram_chat_id:
            return False
        notifier = self.notifier()
        if not notifier.enabled:
            return False
        alert = self.pulse.take_alert(alerts, private=private, now=now)
        if alert is None:
            return False
        sent = notifier.send(t("pulse.telegram.no_reports"))
        log.warning("телефон молчит %s мин в рабочие часы — сигнал в Telegram: %s",
                    alert["silent_min"], "отправлен" if sent else "не ушёл")
        return sent

    def start(self) -> None:
        self._thread = threading.Thread(target=self._loop, name="uzel-pulse", daemon=True)
        self._thread.start()

    def _loop(self) -> None:
        ticks = 0
        while not self._stop.wait(self.CHECK_S):
            try:
                self.tick()
                ticks += 1
                if ticks % 120 == 0:  # раз в час
                    self.pulse.prune()
            except Exception:
                log.exception("сторож пульса споткнулся")

    def stop(self) -> None:
        self._stop.set()
        if self._thread is not None:
            self._thread.join(timeout=2.0)


def render_line(snapshot: PulseSnapshot, *, lang: str | None = None) -> str:
    """Строка пульса для шапки окна — тексты из раунда 3."""
    from .i18n import t, tn

    def hhmm(value: float | None) -> str:
        return datetime.fromtimestamp(value).strftime("%H:%M") if value else "—"

    state = snapshot.state
    if state == "private":
        return t("pulse.line.private", lang=lang)
    if state == "never":
        return t("pulse.line.never", lang=lang)
    audio = (
        t("pulse.part.audio", lang=lang, time=hhmm(snapshot.last_audio_at))
        if snapshot.last_audio_at
        else t("pulse.part.audio_none", lang=lang)
    )
    if state == "no_reports":
        return t(
            "pulse.line.no_reports", lang=lang,
            report=hhmm(snapshot.last_report_at), audio=audio,
        )
    parts = [
        t("pulse.line.ok" if state == "ok" else "pulse.line.pendant_off", lang=lang),
        t("pulse.part.report", lang=lang, time=hhmm(snapshot.last_report_at)),
    ]
    if snapshot.spooled:
        parts.append(tn("pulse.part.spooled", snapshot.spooled, lang=lang))
    parts.append(audio)
    return " · ".join(parts)
