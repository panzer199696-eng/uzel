"""Состояние прогонов на диске: замок, прогресс и итог расшифровки (1.0.0).

Расшифровку запускают из разных мест — кнопка «Расшифровать сейчас» в окне,
трее и на телефоне, ночной запуск приложения, планировщик Windows, руками
``uzel worker batch``. Чтобы все видели одно состояние и два прогона не
делили одну видеокарту (две модели в 6 ГБ не влезают, процесс молча стоит),
состояние живёт в файлах каталога данных, а не в памяти одного процесса:

``run/batch.lock``           замок ОС — держится, пока жив процесс прогона;
``run/batch-progress.json``  кто запустил, когда, на каком этапе;
``run/batch-last.json``      итог последнего прогона.
``run/runs.jsonl``           1.2.0: история прогонов (и отказов) — откуда утренняя
                             сводка знает, запускался ли разбор и почему не прошёл.

Замок — блокировка файла средствами ОС, а не «файл существует»: упавший
процесс отпускает его сам, протухших замков не бывает.
"""

from __future__ import annotations

import json
import logging
import os
import sys
import time
from dataclasses import asdict, is_dataclass
from pathlib import Path

from .i18n import t

log = logging.getLogger(__name__)

# Этапы прогона — машинные коды; подписи для человека в каталогах (ui.batch.stage.*).
STAGES = (
    "starting", "ingest", "recover", "stitch", "calls", "transcribe",
    "group", "analyse", "export", "purge",
)
ORIGINS = ("manual", "nightly", "cli", "call")

# Поля итога, которые идут в короткую сводку (подписи — cli.batch.<поле>).
_SUMMARY_STATS = ("transcribed", "conversations", "exported_tasks", "failed")
# Коды остановки → ключ каталога.
_STOP_KEYS = {
    "stop-file": "cli.stop.stop_file",
    "time-limit": "cli.stop.time_limit",
    "stt-fused": "cli.stop.stt_fused",
    "llm-fused": "cli.stop.llm_fused",
    "gpu_busy": "cli.stop.gpu_busy",
}


def run_dir(data_dir: Path) -> Path:
    return Path(data_dir) / "run"


def batch_lock_path(data_dir: Path) -> Path:
    return run_dir(data_dir) / "batch.lock"


def ingest_lock_path(data_dir: Path) -> Path:
    return run_dir(data_dir) / "ingest.lock"


def _progress_path(data_dir: Path) -> Path:
    return run_dir(data_dir) / "batch-progress.json"


def _last_path(data_dir: Path) -> Path:
    return run_dir(data_dir) / "batch-last.json"


# ------------------------------------------------------------------- замок


class RunLock:
    """Исключительный замок на файле. Не ждёт: взял или не взял."""

    def __init__(self, path: Path) -> None:
        self.path = Path(path)
        self._fh = None

    def acquire(self) -> bool:
        if self._fh is not None:
            return True
        self.path.parent.mkdir(parents=True, exist_ok=True)
        fh = open(self.path, "a+b")  # noqa: SIM115 — живёт до release()
        try:
            fh.seek(0)
            if sys.platform == "win32":
                import msvcrt

                msvcrt.locking(fh.fileno(), msvcrt.LK_NBLCK, 1)
            else:
                import fcntl

                fcntl.flock(fh.fileno(), fcntl.LOCK_EX | fcntl.LOCK_NB)
        except OSError:
            fh.close()
            return False
        self._fh = fh
        return True

    def release(self) -> None:
        fh, self._fh = self._fh, None
        if fh is None:
            return
        try:
            fh.seek(0)
            if sys.platform == "win32":
                import msvcrt

                msvcrt.locking(fh.fileno(), msvcrt.LK_UNLCK, 1)
            else:
                import fcntl

                fcntl.flock(fh.fileno(), fcntl.LOCK_UN)
        except OSError:
            pass
        finally:
            fh.close()

    @property
    def held_here(self) -> bool:
        return self._fh is not None

    @staticmethod
    def held(path: Path) -> bool:
        """Держит ли замок кто-то (любой процесс). Сам замок не оставляет."""
        probe = RunLock(path)
        if probe.acquire():
            probe.release()
            return False
        return True

    def __enter__(self) -> RunLock:
        if not self.acquire():
            raise AlreadyRunning(str(self.path))
        return self

    def __exit__(self, *exc_info) -> None:
        self.release()


class AlreadyRunning(RuntimeError):
    """Прогон уже идёт в другом процессе."""


# --------------------------------------------------------------- файлы JSON


def _write_json(path: Path, data: dict) -> None:
    """Атомарно: читатель никогда не видит полфайла."""
    path.parent.mkdir(parents=True, exist_ok=True)
    tmp = path.with_suffix(path.suffix + f".{os.getpid()}.tmp")
    tmp.write_text(json.dumps(data, ensure_ascii=False), encoding="utf-8")
    for attempt in range(5):
        try:
            os.replace(tmp, path)
            return
        except PermissionError:
            # Windows: читатель держит файл открытым долю секунды.
            time.sleep(0.02 * (attempt + 1))
    try:
        tmp.unlink(missing_ok=True)
    except OSError:
        pass


def _read_json(path: Path) -> dict | None:
    try:
        data = json.loads(path.read_text(encoding="utf-8"))
    except (OSError, ValueError):
        return None
    return data if isinstance(data, dict) else None


def _stats_dict(stats) -> dict:
    if stats is None:
        return {}
    raw = asdict(stats) if is_dataclass(stats) else dict(stats)
    return {key: value for key, value in raw.items() if isinstance(value, int)}


# -------------------------------------------------------------- сам прогон


class BatchRun:
    """Прогон расшифровки глазами остальных процессов.

    ``with BatchRun(data_dir, origin="manual") as run:`` берёт замок (или
    бросает :class:`AlreadyRunning`), ``run.progress(...)`` пишет этап,
    ``run.finish(stats)`` — итог. Исключение внутри блока тоже даёт итог:
    «прервалась с ошибкой».
    """

    def __init__(
        self, data_dir: Path, *, origin: str = "cli", call_id: str | None = None,
        clock=time.time,
    ) -> None:
        self.data_dir = Path(data_dir)
        self.origin = origin if origin in ORIGINS else "cli"
        # 1.2.0: быстрая дорожка — прогон одного звонка.
        self.call_id = call_id
        self._clock = clock
        self._lock = RunLock(batch_lock_path(self.data_dir))
        self._started = 0.0
        self._finished = False

    def __enter__(self) -> BatchRun:
        if not self._lock.acquire():
            raise AlreadyRunning("расшифровка уже идёт")
        self._started = self._clock()
        self.progress("starting")
        return self

    def progress(self, stage: str, done: int | None = None, total: int | None = None) -> None:
        try:
            _write_json(
                _progress_path(self.data_dir),
                {
                    "pid": os.getpid(),
                    "origin": self.origin,
                    "call_id": self.call_id,
                    "started_at": self._started,
                    "stage": stage,
                    "done": done,
                    "total": total,
                    "updated_at": self._clock(),
                },
            )
        except OSError:
            log.debug("прогресс расшифровки не записан", exc_info=True)

    def finish(self, stats=None, *, ok: bool = True, error: str | None = None) -> None:
        self._finished = True
        now = self._clock()
        stopped_by = getattr(stats, "stopped_by", None)
        append_run(
            self.data_dir,
            origin=self.origin,
            started_at=self._started,
            finished_at=now,
            ok=ok,
            stopped_by=stopped_by,
            error=error,
            call_id=self.call_id,
        )
        if self.origin == "call":
            # Разбор одного звонка не подменяет итог общей кнопки «Расшифровать
            # сейчас» — это две разные рабочие кнопки (раунд 4, правка 5).
            return
        write_last(
            self.data_dir,
            origin=self.origin,
            ok=ok,
            started_at=self._started,
            finished_at=now,
            stats=_stats_dict(stats),
            stopped_by=stopped_by,
            error=error,
        )

    def __exit__(self, exc_type, exc, _tb) -> None:
        try:
            if not self._finished:
                self.finish(ok=False, error=repr(exc) if exc is not None else "нет итога")
            try:
                _progress_path(self.data_dir).unlink(missing_ok=True)
            except OSError:
                pass
        finally:
            self._lock.release()


def write_last(
    data_dir: Path,
    *,
    origin: str,
    ok: bool,
    started_at: float,
    finished_at: float,
    stats: dict | None = None,
    stopped_by: str | None = None,
    error: str | None = None,
) -> None:
    try:
        _write_json(
            _last_path(Path(data_dir)),
            {
                "origin": origin,
                "ok": ok,
                "started_at": started_at,
                "finished_at": finished_at,
                "duration_s": max(0.0, finished_at - started_at),
                "stats": stats or {},
                "stopped_by": stopped_by,
                "error": error,
            },
        )
    except OSError:
        log.warning("итог расшифровки не записан", exc_info=True)


def read_last(data_dir: Path) -> dict | None:
    return _read_json(_last_path(Path(data_dir)))


# 1.2.0: история прогонов — 60 суток хватает на любую сводку.
RUNS_KEEP_S = 60 * 86400


def runs_path(data_dir: Path) -> Path:
    return run_dir(data_dir) / "runs.jsonl"


def append_run(
    data_dir: Path,
    *,
    origin: str,
    started_at: float,
    finished_at: float | None = None,
    ok: bool = True,
    stopped_by: str | None = None,
    error: str | None = None,
    call_id: str | None = None,
) -> None:
    """Строка истории: прогон (или отказ стартовать — ``stopped_by="gpu_busy"``)."""
    record = {
        "origin": origin,
        "started_at": started_at,
        "finished_at": finished_at if finished_at is not None else started_at,
        "ok": ok,
        "stopped_by": stopped_by,
        "error": (error or "")[:300] or None,
        "call_id": call_id,
    }
    path = runs_path(Path(data_dir))
    try:
        path.parent.mkdir(parents=True, exist_ok=True)
        with path.open("a", encoding="utf-8") as fh:
            fh.write(json.dumps(record, ensure_ascii=False) + "\n")
    except OSError:
        log.warning("история прогонов не дописана", exc_info=True)


def read_runs(data_dir: Path, *, since: float | None = None) -> list[dict]:
    path = runs_path(Path(data_dir))
    try:
        lines = path.read_text(encoding="utf-8").splitlines()
    except OSError:
        return []
    out = []
    for line in lines:
        try:
            item = json.loads(line)
            if since is None or float(item.get("started_at") or 0) >= since:
                out.append(item)
        except (ValueError, TypeError):
            continue
    return out


def prune_runs(data_dir: Path, *, now: float | None = None) -> None:
    now = time.time() if now is None else now
    keep = read_runs(data_dir, since=now - RUNS_KEEP_S)
    path = runs_path(Path(data_dir))
    if not path.exists():
        return
    try:
        path.write_text(
            "".join(json.dumps(r, ensure_ascii=False) + "\n" for r in keep), encoding="utf-8"
        )
    except OSError:
        log.debug("история прогонов не подрезана", exc_info=True)


# ------------------------------------------------------------------ чтение


def summary_text(last: dict | None) -> str:
    """Итог прогона одной строкой на языке интерфейса."""
    if not last:
        return ""
    stopped = last.get("stopped_by")
    if stopped == "cancelled":
        return t("batch.summary.cancelled")
    if not last.get("ok"):
        return t("batch.summary.failed")
    stats = last.get("stats") or {}
    # Нули не показываем: «расшифровано реплик 0» — шум, а не итог.
    shown = {key: stats[key] for key in _SUMMARY_STATS if stats.get(key)}
    if not shown:
        text = t("batch.summary.nothing")
    else:
        parts = ", ".join(f"{t(f'cli.batch.{key}')} {value}" for key, value in shown.items())
        text = t("batch.summary.done", parts=parts)
    if stopped:
        key = _STOP_KEYS.get(stopped)
        text += " " + t("batch.summary.stopped", reason=t(key) if key else stopped)
    return text


def read_batch(data_dir: Path, *, now: float | None = None) -> dict:
    """Состояние расшифровки для API: идёт ли, этап, итог последнего прогона."""
    data_dir = Path(data_dir)
    now = time.time() if now is None else now
    running = RunLock.held(batch_lock_path(data_dir))
    progress = _read_json(_progress_path(data_dir)) if running else None
    state: dict = {
        "running": running,
        "origin": None,
        "stage": None,
        "done": None,
        "total": None,
        "started_at": None,
        "elapsed_s": None,
    }
    if running:
        progress = progress or {}
        started = progress.get("started_at")
        state.update(
            origin=progress.get("origin"),
            call_id=progress.get("call_id"),
            stage=progress.get("stage") or "starting",
            done=progress.get("done"),
            total=progress.get("total"),
            started_at=started,
            elapsed_s=max(0.0, now - started) if isinstance(started, (int, float)) else None,
        )
    last = read_last(data_dir)
    if last is not None:
        last = {
            "finished_at": last.get("finished_at"),
            "origin": last.get("origin"),
            "ok": bool(last.get("ok")),
            "stopped_by": last.get("stopped_by"),
            "duration_s": last.get("duration_s"),
            "stats": last.get("stats") or {},
            "summary": summary_text(last),
        }
    state["last"] = last
    return state
