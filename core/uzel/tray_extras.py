"""Мост с ПК, ход расшифровки и заряд кулона — для трея (12.10.2026).

Кулон владелец выключает и включает руками, поэтому «кулона нет в эфире» —
обычное состояние, а не авария: трей красит иконку жёлтым и молчит. Сторож
перезапускает только **сам мост**, если тот завис (его отчёты перестали
доходить до ядра), а не потому, что кулон выключен.

Решения вынесены в чистые функции — их проверяют тесты без Bluetooth и GUI.
Мост запускается через подменяемую фабрику ``popen``. Расшифровку с 1.0.0
запускает ядро (services.BatchLauncher): трей только просит и показывает ход.
"""

from __future__ import annotations

import json
import logging
import os
import re
import subprocess
import sys
import threading
import time
from pathlib import Path

from .i18n import t
from .services import NO_WINDOW, child_env, python_exe
from .services import kill_tree as _kill_tree

log = logging.getLogger(__name__)

ROOT = Path(__file__).resolve().parents[2]

# uid, под которым ходит мост с ПК (телефон — phone-1).
BRIDGE_UID = "pendant-pc"
# Пока кулон выключен, мост ищет его не реже чем раз в столько секунд:
# включил кулон — подхватится быстро, а не через минуту.
BRIDGE_RECONNECT_MAX_S = 10.0
# Мост шлёт отчёт раз в 30 с даже без кулона. Тишина дольше — мост завис
# (12.10 поймали: после WinError -2147024890 цикл встал без единой строки).
BRIDGE_HANG_S = 90.0
# После запуска даём мосту время на первый отчёт, прежде чем судить.
BRIDGE_GRACE_S = 60.0
BATTERY_THRESHOLDS = (20, 10)

# ---------------------------------------------------------------- состояние


def device_info(status: dict) -> dict:
    return status.get("device") or {}


def pendant_online(status: dict) -> bool:
    """Кулон реально на связи: свежий отчёт моста и открытая сессия."""
    device = device_info(status)
    return bool(
        device.get("known") and device.get("connected") and not device.get("stale")
    )


def tray_state(status: dict) -> str:
    """``muted`` — запись выключена; ``ok`` — пишем и кулон на связи;
    ``waiting`` — писать можно, но звука нет (кулон выключен или далеко)."""
    if (status.get("privacy") or {}).get("код") != "allowed":
        return "muted"
    return "ok" if pendant_online(status) else "waiting"


def _ago(seconds: float | None) -> str:
    if seconds is None:
        return ""
    if seconds < 90:
        return t("tray.ago.just_now")
    minutes = int(seconds // 60)
    if minutes < 60:
        return t("tray.ago.minutes", m=minutes)
    return t("tray.ago.hours", h=minutes // 60, m=minutes % 60)


def device_line(status: dict) -> str:
    """Строка состояния кулона для меню и подсказки трея."""
    device = device_info(status)
    if not device.get("known"):
        return t("tray.device.no_data")
    battery = device.get("battery_percent")
    via = (
        t("tray.device.via_pc")
        if device.get("uid") == BRIDGE_UID
        else t("tray.device.via_phone")
    )
    if pendant_online(status):
        charge = t("tray.device.charge", n=battery) if battery is not None else ""
        return t("tray.device.online", charge=charge, via=via)
    # Заряд из последнего отчёта — помечаем, что он не текущий.
    charge = t("tray.device.charge_was", n=battery) if battery is not None else ""
    if device.get("stale"):
        return t("tray.device.silent", ago=_ago(device.get("ago_s")), charge=charge)
    return t("tray.device.offline", charge=charge)


# --------------------------------------------------------------------- заряд


class BatteryAlerts:
    """Предупреждает по разу на каждом пороге; рост заряда сбрасывает пороги."""

    def __init__(self, thresholds: tuple[int, ...] = BATTERY_THRESHOLDS):
        self.thresholds = tuple(sorted(thresholds, reverse=True))
        self._fired: set[int] = set()
        self._last: int | None = None

    def observe(self, percent: int | None) -> str | None:
        if percent is None:
            return None
        if self._last is not None and percent > self._last:
            # Кулон заряжали — пороги ниже текущего заряда снова в силе.
            self._fired = {t for t in self._fired if t >= percent}
        self._last = percent
        crossed = [t for t in self.thresholds if percent <= t and t not in self._fired]
        if not crossed:
            return None
        self._fired.update(crossed)
        return t("tray.battery.low", n=percent)


class ReconnectNotice:
    """«Кулон подключён» — только при появлении, на пропадание молчим:
    выключение руками от разрыва связи не отличить."""

    def __init__(self) -> None:
        self._online: bool | None = None

    def observe(self, status: dict) -> str | None:
        online = pendant_online(status)
        was, self._online = self._online, online
        if online and was is False:
            battery = device_info(status).get("battery_percent")
            charge = t("tray.device.charge", n=battery) if battery is not None else ""
            return t("tray.reconnected", charge=charge)
        return None


# 1.2.0: трей больше не сообщает «телефон молчит 3 ч» — молчание телефона
# ловит сторож пульса (pulse.PulseWatch): рабочие часы, порог из настроек,
# уведомление на телефоне и резерв в Telegram.


def bridge_hung(
    status: dict, *, alive: bool, started_at: float | None, now: float
) -> bool:
    """Пора перезапускать мост: процесс жив, а его отчёты до ядра не доходят."""
    if not alive or started_at is None or now - started_at < BRIDGE_GRACE_S:
        return False
    device = device_info(status)
    if device.get("uid") != BRIDGE_UID:
        # Последний отчёт не от нашего моста — от ПК не было ни одного.
        return True
    ago = device.get("ago_s")
    return ago is None or ago > BRIDGE_HANG_S


# --------------------------------------------------------------- расшифровка


def batch_info(status: dict) -> dict:
    return status.get("batch") or {}


def batch_running(status: dict) -> bool:
    return bool(batch_info(status).get("running"))


def batch_line(status: dict) -> str:
    """Пункт меню: «Расшифровать сейчас» или ход идущей расшифровки."""
    batch = batch_info(status)
    if not batch.get("running"):
        return t("tray.batch_start")
    stage = batch.get("stage") or "starting"
    text = t(f"ui.batch.stage.{stage}")
    if text.startswith("ui.batch.stage."):  # этап, которого нет в каталоге
        text = t("ui.batch.stage.starting")
    done, total = batch.get("done"), batch.get("total")
    if isinstance(done, int) and isinstance(total, int) and total > 0:
        text += f" {done}/{total}"
    return text


class BatchNotice:
    """Уведомление об итоге расшифровки — кто бы её ни запустил: кнопка в
    окне, телефон, трей. Ночную не объявляем: будить некого и незачем."""

    def __init__(self) -> None:
        self._running: bool | None = None
        self._origin: str | None = None

    def observe(self, status: dict) -> str | None:
        batch = batch_info(status)
        if "running" not in batch:
            return None
        running = bool(batch["running"])
        was, self._running = self._running, running
        if running:
            self._origin = batch.get("origin")
            return None
        if was and self._origin != "nightly":
            return (batch.get("last") or {}).get("summary") or None
        return None


# ------------------------------------------------------------------ процессы

# Общие с фоновыми службами ядра (services.py); имена оставлены для моста.
_NO_WINDOW = NO_WINDOW
_child_env = child_env
_python = python_exe


def kill_tree(proc) -> None:
    _kill_tree(proc)


class BridgeProcess:
    """Мост кулон → ядро как дочерний процесс приложения."""

    def __init__(
        self,
        core_url: str,
        log_path: Path,
        *,
        address: str | None = None,
        popen=subprocess.Popen,
        clock=time.time,
    ) -> None:
        self.core_url = core_url
        self.log_path = log_path
        self.address = address
        self._popen = popen
        self._clock = clock
        self._proc = None
        self.started_at: float | None = None
        self.restarts = 0

    def command(self) -> list[str]:
        cmd = [
            _python(),
            "-m",
            "uzel_bridge",
            "--uid",
            BRIDGE_UID,
            "--core-url",
            self.core_url,
            "--reconnect-max",
            str(BRIDGE_RECONNECT_MAX_S),
        ]
        if self.address:
            cmd += ["--address", self.address]
        return cmd

    @property
    def alive(self) -> bool:
        return self._proc is not None and self._proc.poll() is None

    def start(self) -> None:
        if self.alive:
            return
        self.log_path.parent.mkdir(parents=True, exist_ok=True)
        stream = open(self.log_path, "a", encoding="utf-8")  # noqa: SIM115
        try:
            self._proc = self._popen(
                self.command(),
                stdout=stream,
                stderr=subprocess.STDOUT,
                env=_child_env(),
                cwd=str(ROOT),
                creationflags=_NO_WINDOW,
            )
        finally:
            stream.close()  # дескриптор уже унаследован дочерним процессом
        self.started_at = self._clock()
        log.info("мост с ПК запущен, pid %s", self._proc.pid)

    def stop(self) -> None:
        kill_tree(self._proc)
        self._proc = None
        self.started_at = None

    def restart(self) -> None:
        self.stop()
        self.start()
        self.restarts += 1


# ------------------------------------------------------- память между запусками


def load_tray_state(path: Path) -> dict:
    try:
        return json.loads(path.read_text(encoding="utf-8"))
    except Exception:
        return {}


def save_tray_state(path: Path, state: dict) -> None:
    try:
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(json.dumps(state, ensure_ascii=False), encoding="utf-8")
    except OSError:
        log.warning("не записал состояние трея в %s", path)


def open_path(path: Path) -> bool:
    """Открыть файл программой по умолчанию. False — файла нет."""
    if not path.exists():
        return False
    try:
        os.startfile(str(path))  # type: ignore[attr-defined]
    except Exception:
        return False
    return True
