"""Фоновые службы приложения: расшифровка по кнопке, приём, ночной запуск (1.0.0).

До 1.0.0 продукт состоял из трёх раздельных запусков: окно с треем, ярлык
«UZEL worker» (приём) и задача планировщика (ночная расшифровка). Забыл один —
звук копится в очереди и молча не превращается в заметки. Теперь всё это
поднимает само приложение (и ``uzel serve``):

* :class:`BatchLauncher` — «Расшифровать сейчас»: дочерний процесс
  ``uzel worker batch``. Один на всех: окно, трей, телефон.
* :class:`IngestSupervisor` — держит живым дешёвый проход (очередь → реплики).
* :class:`NightlyScheduler` — ночной запуск расшифровки в заданное время.

Тяжёлая работа — всегда в дочернем процессе: whisper и модель разбора не
живут в процессе ядра, их падение не роняет приём, а память уходит вместе
с процессом. Старые запуски (ярлык, планировщик) остаются совместимы:
от двойного прогона защищают замки (``runstate.RunLock``).
"""

from __future__ import annotations

import logging
import os
import subprocess
import sys
import threading
import time
from datetime import datetime, timedelta
from pathlib import Path

from . import runstate

log = logging.getLogger(__name__)

ROOT = Path(__file__).resolve().parents[2]

# CREATE_NO_WINDOW: под pythonw у дочернего процесса не мигает консоль.
NO_WINDOW = 0x08000000 if sys.platform == "win32" else 0

# Ночной запуск срабатывает, только если приложение живо в это окно после
# назначенного времени. Проспали (ПК был выключен) — не догоняем днём:
# расшифровка занимает видеокарту, днём она нужна владельцу.
NIGHTLY_WINDOW_S = 3600.0


# ------------------------------------------------------------------ процессы


def child_env() -> dict:
    env = dict(os.environ)
    paths = [str(ROOT / "core"), str(ROOT / "bridge")]
    if env.get("PYTHONPATH"):
        paths.append(env["PYTHONPATH"])
    env["PYTHONPATH"] = os.pathsep.join(paths)
    env["PYTHONUTF8"] = "1"
    return env


def python_exe() -> str:
    """Консольный python рядом с pythonw: дочернему процессу нужен вывод."""
    exe = Path(sys.executable)
    if exe.name.lower() == "pythonw.exe":
        console = exe.with_name("python.exe")
        if console.exists():
            return str(console)
    return str(exe)


def kill_tree(proc) -> None:
    """Гасит процесс вместе с детьми: python из .venv на Windows — лаунчер,
    настоящий интерпретатор — его дочерний процесс, и terminate() оставил бы
    его висеть сиротой."""
    if proc is None or proc.poll() is not None:
        return
    if sys.platform == "win32":
        subprocess.run(
            ["taskkill", "/PID", str(proc.pid), "/T", "/F"],
            capture_output=True,
            creationflags=NO_WINDOW,
        )
    else:
        proc.terminate()
    try:
        proc.wait(timeout=5)
    except Exception:
        proc.kill()


def _spawn(popen, cmd: list[str], log_path: Path, settings, header: str | None = None):
    log_path.parent.mkdir(parents=True, exist_ok=True)
    stream = open(log_path, "a", encoding="utf-8")  # noqa: SIM115
    try:
        if header:
            stream.write(header + "\n")
            stream.flush()
        env = child_env()
        # Дочерний процесс обязан работать с теми же данными, что и ядро,
        # даже если каталог задан не переменной окружения, а кодом.
        env["UZEL_DATA_DIR"] = str(settings.data_dir)
        return popen(
            cmd,
            stdout=stream,
            stderr=subprocess.STDOUT,
            env=env,
            cwd=str(ROOT),
            creationflags=NO_WINDOW,
        )
    finally:
        stream.close()  # дескриптор уже унаследован дочерним процессом


# --------------------------------------------------------------- расшифровка


class BatchLauncher:
    """«Расшифровать сейчас» и ночной запуск: один прогон на всё приложение."""

    def __init__(self, settings, *, popen=subprocess.Popen, clock=time.time) -> None:
        self.settings = settings
        self._popen = popen
        self._clock = clock
        self._proc = None
        self._origin: str | None = None
        self.call_id: str | None = None  # 1.2.0: звонок быстрой дорожки
        self._started: float | None = None
        self._cancelled = False
        self._lock = threading.Lock()
        # Время ночного запуска, если его ведёт это приложение (ставит Services).
        self.nightly_at: str | None = None

    @property
    def log_path(self) -> Path:
        return self.settings.data_dir / "logs" / "batch.log"

    def command(self, origin: str, call_id: str | None = None) -> list[str]:
        if call_id is not None:
            # 1.2.0: быстрая дорожка — один звонок, общий замок прогона.
            return [python_exe(), "-m", "uzel.cli", "worker", "batch", "--only-call", call_id]
        cmd = [python_exe(), "-m", "uzel.cli", "worker", "batch", "--origin", origin]
        if origin == "manual":
            # Человек нажал кнопку — хочет увидеть то, что сказано только что:
            # добрать очередь и не ждать пяти минут тишины до закрытия разговора.
            cmd.append("--now")
        return cmd

    def _alive(self) -> bool:
        return self._proc is not None and self._proc.poll() is None

    def start(
        self, origin: str = "manual", *, call_id: str | None = None
    ) -> tuple[bool, str | None]:
        """``(запущено, причина отказа)``. Причины — машинные коды.

        1.2.0: ``call_id`` — быстрая дорожка одного звонка; занятая видеокарта —
        отказ ``gpu_busy`` сразу, без запуска (и строка в истории прогонов —
        утренняя сводка узнает, почему ночь не прошла).
        """
        from .gpu import GPU_BUSY, gpu_busy

        with self._lock:
            self._reap()
            if self.settings.worker_stop_file.exists():
                return False, "stop_file"
            if self._alive() or runstate.RunLock.held(
                runstate.batch_lock_path(self.settings.data_dir)
            ):
                return False, "already_running"
            if gpu_busy(self.settings):
                runstate.append_run(
                    self.settings.data_dir,
                    origin="call" if call_id else origin,
                    started_at=self._clock(),
                    ok=False,
                    stopped_by=GPU_BUSY,
                    call_id=call_id,
                )
                return False, GPU_BUSY
            stamp = datetime.fromtimestamp(self._clock()).strftime("%d.%m.%Y %H:%M:%S")
            try:
                self._proc = _spawn(
                    self._popen,
                    self.command(origin, call_id),
                    self.log_path,
                    self.settings,
                    header=f"===== {origin} {stamp}",
                )
            except Exception:
                log.exception("расшифровка не запустилась")
                self._proc = None
                return False, "spawn_failed"
            self._origin = "call" if call_id else origin
            self.call_id = call_id
            self._started = self._clock()
            self._cancelled = False
            log.info("расшифровка запущена (%s), pid %s", origin, self._proc.pid)
            return True, None

    def stop(self) -> bool:
        """Останавливает прогон, запущенный отсюда. Чужой (планировщик) не трогает."""
        with self._lock:
            if not self._alive():
                return False
            self._cancelled = True
            kill_tree(self._proc)
            self._reap()
            log.info("расшифровка остановлена по кнопке")
            return True

    def _reap(self) -> None:
        """Прогон кончился, а итога не оставил (убит, упал) — пишем итог сами."""
        if self._proc is None or self._proc.poll() is None:
            return
        proc, self._proc = self._proc, None
        started = self._started or self._clock()
        if self._origin == "call":
            # Быстрая дорожка итог общей кнопки не трогает; упал молча — строка
            # в истории, звонок сам остаётся в своём статусе (queued/failed).
            if proc.returncode not in (0, 3):
                runstate.append_run(
                    self.settings.data_dir, origin="call", started_at=started,
                    finished_at=self._clock(), ok=False, call_id=self.call_id,
                    error=f"код выхода {proc.returncode}",
                )
            return
        last = runstate.read_last(self.settings.data_dir)
        if last and (last.get("finished_at") or 0) >= started:
            return  # процесс отчитался сам
        code = proc.returncode
        if code == 3 and not self._cancelled:
            return  # «уже идёт» — итог оставит тот, кто идёт
        runstate.write_last(
            self.settings.data_dir,
            origin=self._origin or "manual",
            ok=False,
            started_at=started,
            finished_at=self._clock(),
            stopped_by="cancelled" if self._cancelled else None,
            error=None if self._cancelled else f"код выхода {code}",
        )

    def state(self) -> dict:
        """Состояние для API (ключ ``batch`` в ответе /ui/api/status; контракт — CHANGELOG 1.0.0)."""
        with self._lock:
            self._reap()
            alive = self._alive()
            origin, started = self._origin, self._started
        now = self._clock()
        state = runstate.read_batch(self.settings.data_dir, now=now)
        if alive and not state["running"]:
            # Процесс уже запущен, но замок ещё не взял (python стартует
            # секунду-две) — для человека расшифровка уже идёт.
            state.update(
                running=True,
                origin=origin,
                stage="starting",
                started_at=started,
                elapsed_s=max(0.0, now - (started or now)),
            )
        blocked = "stop_file" if self.settings.worker_stop_file.exists() else None
        state["blocked"] = blocked
        state["can_start"] = not state["running"] and blocked is None
        state["can_stop"] = alive
        state["nightly_at"] = self.nightly_at
        return state


# --------------------------------------------------------------------- приём


class IngestSupervisor:
    """Держит живым ``uzel worker ingest --loop``.

    Если приём уже ведёт другой процесс (старый ярлык «UZEL worker»), дочерний
    процесс просто ждёт замок — двух проходов над одной очередью не будет.
    """

    CHECK_S = 5.0
    MAX_BACKOFF_S = 300.0

    def __init__(self, settings, *, popen=subprocess.Popen, clock=time.time) -> None:
        self.settings = settings
        self._popen = popen
        self._clock = clock
        self._proc = None
        self._stop = threading.Event()
        self._thread: threading.Thread | None = None
        self._started_at = 0.0
        self._backoff = 0.0
        self._next_try = 0.0
        self.restarts = 0

    @property
    def log_path(self) -> Path:
        return self.settings.data_dir / "logs" / "ingest.log"

    @property
    def alive(self) -> bool:
        return self._proc is not None and self._proc.poll() is None

    def tick(self) -> None:
        """Один шаг сторожа: поднять приём, если он не идёт и не запрещён."""
        if self.alive:
            return
        now = self._clock()
        if self._proc is not None:
            # Процесс умер. Быстрая смерть — признак поломки окружения:
            # не молотим перезапуск каждые пять секунд.
            lived = now - self._started_at
            self._backoff = (
                0.0 if lived > 60 else min(self.MAX_BACKOFF_S, max(10.0, self._backoff * 2))
            )
            self._next_try = now + self._backoff
            log.warning(
                "приём остановился (код %s, прожил %.0f с) — перезапуск через %.0f с",
                self._proc.returncode, lived, self._backoff,
            )
            self._proc = None
            self.restarts += 1
        if self.settings.worker_stop_file.exists() or now < self._next_try:
            return
        try:
            self._proc = _spawn(
                self._popen,
                [python_exe(), "-m", "uzel.cli", "worker", "ingest", "--loop"],
                self.log_path,
                self.settings,
            )
            self._started_at = now
            log.info("приём запущен, pid %s", self._proc.pid)
        except Exception:
            log.exception("приём не запустился")
            self._next_try = now + 30.0

    def start(self) -> None:
        self.tick()
        self._thread = threading.Thread(target=self._loop, name="uzel-ingest-watch", daemon=True)
        self._thread.start()

    def _loop(self) -> None:
        while not self._stop.wait(self.CHECK_S):
            try:
                self.tick()
            except Exception:
                log.exception("сторож приёма споткнулся")

    def stop(self) -> None:
        self._stop.set()
        if self._thread is not None:
            self._thread.join(timeout=self.CHECK_S + 2.0)
        kill_tree(self._proc)
        self._proc = None


# ------------------------------------------------------------- ночной запуск


def normalize_time(value: str | None) -> str | None:
    """``"2:00"`` → ``"02:00"``; пусто, ``off`` и мусор → ``None``."""
    if not value:
        return None
    text = str(value).strip().lower()
    if text in ("", "off", "no", "none", "нет", "0"):
        return None
    try:
        hours, minutes = text.split(":")
        hours, minutes = int(hours), int(minutes)
    except ValueError:
        log.warning("время ночной расшифровки не разобрано: %r — выключено", value)
        return None
    if not (0 <= hours <= 23 and 0 <= minutes <= 59):
        log.warning("время ночной расшифровки вне суток: %r — выключено", value)
        return None
    return f"{hours:02d}:{minutes:02d}"


def nightly_due(at: str, now: datetime, last_fired: datetime | None) -> bool:
    """Пора ли запускать: назначенное время прошло не больше окна назад
    и за это назначенное время ещё не запускали."""
    hours, minutes = (int(part) for part in at.split(":"))
    scheduled = now.replace(hour=hours, minute=minutes, second=0, microsecond=0)
    if now < scheduled:
        scheduled -= timedelta(days=1)
    if (now - scheduled).total_seconds() > NIGHTLY_WINDOW_S:
        return False
    return last_fired is None or last_fired < scheduled


class NightlyScheduler:
    """Раз в сутки в назначенное время запускает расшифровку."""

    CHECK_S = 30.0

    def __init__(self, launcher: BatchLauncher, at: str, *, now=datetime.now) -> None:
        self.launcher = launcher
        self.at = at
        self._now = now
        self._last_fired: datetime | None = None
        self._stop = threading.Event()
        self._thread: threading.Thread | None = None

    def tick(self) -> bool:
        now = self._now()
        if not nightly_due(self.at, now, self._last_fired):
            return False
        self._last_fired = now
        started, reason = self.launcher.start("nightly")
        if started:
            log.info("ночная расшифровка запущена по расписанию %s", self.at)
        else:
            # already_running — обычное дело: ту же ночь ведёт планировщик.
            log.info("ночная расшифровка не запущена: %s", reason)
        return started

    def start(self) -> None:
        # Приложение запустили внутри окна после назначенного времени —
        # это не «пора»: иначе каждый перезапуск ночью давал бы прогон.
        self._last_fired = self._now()
        self._thread = threading.Thread(target=self._loop, name="uzel-nightly", daemon=True)
        self._thread.start()

    def _loop(self) -> None:
        while not self._stop.wait(self.CHECK_S):
            try:
                self.tick()
            except Exception:
                log.exception("ночной запуск споткнулся")

    def stop(self) -> None:
        self._stop.set()
        if self._thread is not None:
            self._thread.join(timeout=2.0)


# ------------------------------------------------------------------ комплект


class Services:
    """Всё фоновое хозяйство ядра. ``enabled=False`` — только кнопка расшифровки
    (так поднимаются тесты и встраивание: ничего само не запускается)."""

    def __init__(self, settings, *, enabled: bool = False, popen=subprocess.Popen) -> None:
        self.settings = settings
        self.enabled = enabled
        self.batch = BatchLauncher(settings, popen=popen)
        self.ingest: IngestSupervisor | None = None
        self.nightly: NightlyScheduler | None = None
        if enabled and settings.app_ingest:
            self.ingest = IngestSupervisor(settings, popen=popen)
        at = normalize_time(settings.nightly_at)
        if enabled and at:
            self.nightly = NightlyScheduler(self.batch, at)
            self.batch.nightly_at = at

    def start(self) -> None:
        if self.ingest is not None:
            self.ingest.start()
        if self.nightly is not None:
            self.nightly.start()

    def stop(self) -> None:
        if self.nightly is not None:
            self.nightly.stop()
        if self.ingest is not None:
            self.ingest.stop()
        # Идущую расшифровку не гасим: выход из приложения посреди ночного
        # прогона не должен стоить расшифрованного — процесс доработает сам.

    def describe(self) -> dict:
        ingest_held = runstate.RunLock.held(
            runstate.ingest_lock_path(self.settings.data_dir)
        )
        return {
            "enabled": self.enabled,
            "ingest": {
                "managed": self.ingest is not None,
                "running": ingest_held,
                "restarts": self.ingest.restarts if self.ingest is not None else 0,
            },
            "nightly_at": normalize_time(self.settings.nightly_at) if self.enabled else None,
        }
