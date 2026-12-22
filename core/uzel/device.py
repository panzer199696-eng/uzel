"""Последний отчёт моста о кулоне (FR-063) и сторож связи с телефоном (1.1.0).

Сиюминутное состояние канала живёт в памяти, но с 1.1.0 последний отчёт
каждого моста ещё и пишется в ``<data>/run/device.json``: в ноябре 2026 ColorOS
остановила мост на телефоне, четыре дня никто не заметил, а перезапуск ядра
стирал и саму память о том, что мост был («мост не выходил на связь»).
После перезапуска старый отчёт показывается честно — как устаревший
(``stale``), заряд двухдневной давности за текущий не выдаётся.
"""

from __future__ import annotations

import logging
import time
from dataclasses import asdict, dataclass, field
from datetime import datetime, timedelta
from datetime import time as dtime
from pathlib import Path

from .i18n import t

log = logging.getLogger(__name__)

# Мост отчитывается раз в 30 с. Втрое больше — значит связь оборвалась,
# а не «отчёт чуть задержался».
STALE_AFTER_S = 90.0
# Мост на этом ПК (tray_extras.BRIDGE_UID): у него свой сторож в трее, и
# выключают его галочкой — его молчание не тревога.
PC_BRIDGE_UID = "pendant-pc"
# Ночь в счёт молчания не идёт: телефон на ночь выключают, и это не авария.
NIGHT_START = dtime(23, 0)
NIGHT_END = dtime(8, 0)
# Чаще этого файл состояния не переписываем: отчёт приходит раз в 30 с, а
# порог тревоги — часы.
SAVE_EVERY_S = 300.0


def device_state_path(data_dir: Path | str) -> Path:
    return Path(data_dir) / "run" / "device.json"


def awake_seconds(start: float, end: float) -> float:
    """Сколько секунд из ``[start, end)`` приходится на дневные часы 08:00–23:00."""
    if end <= start:
        return 0.0
    total = 0.0
    day = datetime.fromtimestamp(start).date() - timedelta(days=1)
    last = datetime.fromtimestamp(end).date()
    while day <= last:
        awake_from = datetime.combine(day, NIGHT_END).timestamp()
        awake_to = datetime.combine(day, NIGHT_START).timestamp()
        total += max(0.0, min(end, awake_to) - max(start, awake_from))
        day += timedelta(days=1)
    return total


@dataclass
class DeviceReport:
    """Что мост рассказал о кулоне в последний раз."""

    uid: str
    battery_percent: int | None = None
    codec: str | None = None
    connected: bool = True
    packets: int = 0
    lost: int = 0
    spooled: int = 0
    reported_at: float = field(default_factory=time.time)

    def as_dict(self, *, now: float | None = None) -> dict:
        now = time.time() if now is None else now
        ago = now - self.reported_at
        return {
            "uid": self.uid,
            "battery_percent": self.battery_percent,
            "codec": self.codec,
            "connected": self.connected,
            "packets": self.packets,
            "lost": self.lost,
            "spooled": self.spooled,
            "ago_s": round(ago, 1),
            # Мост молчит дольше срока — считаем, что связи нет, даже если
            # в последнем отчёте стояло connected=true.
            "stale": ago > STALE_AFTER_S,
        }


class DeviceStatus:
    """Держатель последнего отчёта. Пуст, пока мост ни разу не выходил на связь.

    ``path`` задан — последний отчёт и время последнего отчёта каждого моста
    переживают перезапуск ядра; не задан — всё только в памяти (тесты).
    """

    def __init__(self, path: Path | str | None = None) -> None:
        self._path = Path(path) if path is not None else None
        self._last: DeviceReport | None = None
        self._seen: dict[str, float] = {}
        self._saved_at = 0.0
        self._load()

    # ---------- память на диске ----------

    def _load(self) -> None:
        if self._path is None:
            return
        from .runstate import _read_json

        data = _read_json(self._path)
        if not data:
            return
        try:
            last = data.get("last")
            if isinstance(last, dict):
                self._last = DeviceReport(**last)
            seen = data.get("seen") or {}
            self._seen = {str(uid): float(at) for uid, at in seen.items()}
        except (TypeError, ValueError, AttributeError) as exc:
            log.warning("состояние моста %s не читается: %s", self._path, exc)
            self._last, self._seen = None, {}

    def _save(self, *, force: bool) -> None:
        if self._path is None:
            return
        now = time.time()
        if not force and now - self._saved_at < SAVE_EVERY_S:
            return
        from .runstate import _write_json

        try:
            _write_json(
                self._path,
                {"last": asdict(self._last) if self._last else None, "seen": self._seen},
            )
            self._saved_at = now
        except OSError as exc:
            log.warning("состояние моста не записано в %s: %s", self._path, exc)

    # ---------- отчёты ----------

    def update(self, report: DeviceReport) -> DeviceReport:
        # Смену «подключён/отключён» пишем в журнал: иначе провал вроде 28.10
        # (мост на связи, кулон молчит сутки) задним числом не восстановить.
        previous = self._last
        changed = (
            previous is None
            or previous.connected != report.connected
            or previous.uid != report.uid
        )
        if previous is None or previous.connected != report.connected:
            log.info(
                "кулон %s: %s, заряд %s %%",
                report.uid,
                "подключён" if report.connected else "отключён",
                report.battery_percent,
            )
        # Мост был в тревоге «молчит» — возвращение пишем сразу, а не через 5 минут.
        returned = report.uid not in self._seen or (
            report.reported_at - self._seen[report.uid] > STALE_AFTER_S
        )
        self._last = report
        self._seen[report.uid] = report.reported_at
        self._save(force=changed or returned)
        return report

    @property
    def last(self) -> DeviceReport | None:
        return self._last

    def as_dict(self, *, now: float | None = None) -> dict:
        if self._last is None:
            return {"known": False, "reason": t("device.reason.never")}
        data = self._last.as_dict(now=now)
        data["known"] = True
        if data["stale"]:
            data["reason"] = t("device.reason.silent")
        elif not data["connected"]:
            data["reason"] = t("device.reason.pendant_off")
        else:
            data["reason"] = t("device.reason.online")
        return data

    # ---------- сторож ----------

    def silence(self, *, now: float | None = None, alert_h: float = 3.0) -> dict | None:
        """Тревога «телефон молчит» или ``None``.

        Смотрим на мост, отчитывавшийся последним среди всех, кроме моста на
        этом ПК: если телефон переустановили под новым uid, о старом не
        вспоминаем. Никогда не отчитывался — не тревога.
        """
        return silence_of(self._seen, now=now, alert_h=alert_h)


def silence_of(
    seen: dict[str, float], *, now: float | None = None, alert_h: float = 3.0
) -> dict | None:
    """Решение сторожа по времени последних отчётов мостов (``uid → время``)."""
    now = time.time() if now is None else now
    phones = {uid: at for uid, at in seen.items() if uid != PC_BRIDGE_UID}
    if not phones or alert_h <= 0:
        return None
    uid, last_seen = max(phones.items(), key=lambda item: item[1])
    silent = awake_seconds(last_seen, now)
    if silent <= alert_h * 3600.0:
        return None
    return {"uid": uid, "last_seen": last_seen, "silent_h": round(silent / 3600.0, 1)}


def read_silence(
    data_dir: Path | str, *, now: float | None = None, alert_h: float = 3.0
) -> tuple[float | None, dict | None]:
    """Для ``uzel doctor`` в отдельном процессе: (последний отчёт телефона или
    ``None``, если его не было никогда; тревога или ``None``)."""
    from .runstate import _read_json

    data = _read_json(device_state_path(data_dir)) or {}
    try:
        seen = {str(uid): float(at) for uid, at in (data.get("seen") or {}).items()}
    except (TypeError, ValueError, AttributeError):
        seen = {}
    phones = [at for uid, at in seen.items() if uid != PC_BRIDGE_UID]
    return (max(phones) if phones else None), silence_of(seen, now=now, alert_h=alert_h)
