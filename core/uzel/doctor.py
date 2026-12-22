"""Проверка установки: что готово, а что мешает (1.0.0).

Одни и те же проверки показывают ``uzel doctor`` и раздел «Проверка системы»
в окне. Каждая отвечает человеку на вопрос «будет ли это работать у меня»,
а не программисту: статус, что именно увидели и что сделать.

Правила: проверки дешёвые (секунды, без загрузки моделей), ни одна не роняет
остальные, сеть — только к своей же Ollama на этом ПК.
"""

from __future__ import annotations

import importlib.util
import logging
import shutil
import subprocess
import sys
import time
from dataclasses import dataclass

from . import runstate
from .i18n import t

log = logging.getLogger(__name__)

OK, WARN, FAIL = "ok", "warn", "fail"
MARKS = {OK: "[ok]", WARN: "[!!]", FAIL: "[XX]"}
_ORDER = {OK: 0, WARN: 1, FAIL: 2}

# Свободное место: звук копится ~1 ГБ в сутки до чистки по TTL.
DISK_FAIL_GB = 1.0
DISK_WARN_GB = 5.0
# Ночная расшифровка не отработала дольше — что-то не так.
STALE_BATCH_S = 48 * 3600.0


@dataclass
class Check:
    code: str
    status: str
    detail: str
    hint: str = ""

    @property
    def title(self) -> str:
        return t(f"doctor.{self.code}.title")

    def as_dict(self) -> dict:
        return {
            "code": self.code,
            "status": self.status,
            "title": self.title,
            "detail": self.detail,
            "hint": self.hint,
        }


def worst(checks: list[Check]) -> str:
    return max((check.status for check in checks), key=_ORDER.get, default=OK)


def _has(module: str) -> bool:
    try:
        return importlib.util.find_spec(module) is not None
    except (ImportError, ValueError):
        return False


# ------------------------------------------------------------------ проверки


def check_disk(settings) -> Check:
    try:
        settings.data_dir.mkdir(parents=True, exist_ok=True)
        probe = settings.data_dir / ".doctor-probe"
        probe.write_text("ok", encoding="utf-8")
        probe.unlink()
        free_gb = shutil.disk_usage(settings.data_dir).free / 1024**3
    except OSError as exc:
        return Check("disk", FAIL, t("doctor.disk.unwritable", path=settings.data_dir, error=exc))
    detail = t("doctor.disk.free", path=settings.data_dir, gb=f"{free_gb:.1f}")
    if free_gb < DISK_FAIL_GB:
        return Check("disk", FAIL, detail, t("doctor.disk.hint"))
    if free_gb < DISK_WARN_GB:
        return Check("disk", WARN, detail, t("doctor.disk.hint"))
    return Check("disk", OK, detail)


def check_database(settings) -> Check:
    from .storage import Storage

    try:
        with Storage(settings.db_path) as storage:
            stats = storage.stats()
    except Exception as exc:
        return Check("db", FAIL, t("doctor.db.broken", error=exc), t("doctor.db.hint"))
    return Check(
        "db",
        OK,
        t(
            "doctor.db.ok",
            conversations=stats.get("conversations", 0),
            utterances=stats.get("utterances", 0),
        ),
    )


def _gpu_name() -> str | None:
    exe = shutil.which("nvidia-smi")
    if not exe:
        return None
    try:
        out = subprocess.run(
            [exe, "--query-gpu=name,memory.total", "--format=csv,noheader"],
            capture_output=True,
            text=True,
            timeout=8,
            creationflags=0x08000000 if sys.platform == "win32" else 0,
        )
    except (OSError, subprocess.SubprocessError):
        return None
    line = (out.stdout or "").strip().splitlines()
    return line[0].strip() if out.returncode == 0 and line else None


def check_stt(settings, *, gpu=_gpu_name) -> Check:
    backends = tuple(settings.stt_backends)
    if "local" not in backends:
        return Check("stt", WARN, t("doctor.stt.cloud_only", backends=", ".join(backends)))
    if not _has("faster_whisper"):
        return Check("stt", FAIL, t("doctor.stt.no_module"), t("doctor.stt.no_module_hint"))
    notes = []
    status = OK
    model_dir = settings.local_model_dir
    if model_dir is not None and not (model_dir / settings.local_model).exists():
        status = WARN
        notes.append(t("doctor.stt.no_model", path=model_dir / settings.local_model))
    else:
        from .stt.giga import installed
        model = settings.local_model
        if getattr(settings, "local_giga_enabled", False) and installed(model_dir) and _has("sherpa_onnx"):
            model = f"GigaAM v4 (RU) + Whisper {model}"
        notes.append(t("doctor.stt.model", model=model))
    name = gpu()
    if name:
        notes.append(t("doctor.stt.gpu", name=name))
    elif settings.local_device != "cpu":
        status = WARN
        notes.append(t("doctor.stt.no_gpu"))
    if len(backends) > 1:
        status = WARN
        notes.append(t("doctor.stt.cloud_fallback", backends=", ".join(b for b in backends if b != "local")))
    return Check("stt", status, " ".join(notes))


def _ollama_models(url: str) -> list[str]:
    import httpx

    response = httpx.get(f"{url.rstrip('/')}/api/tags", timeout=3.0)
    response.raise_for_status()
    return [item.get("name", "") for item in response.json().get("models", [])]


def check_llm(settings, *, models=_ollama_models) -> Check:
    backends = tuple(settings.llm_backends)
    cloud = [name for name in backends if name != "ollama"]
    if "ollama" not in backends:
        return Check("llm", WARN, t("doctor.llm.cloud_only", backends=", ".join(backends)))
    try:
        names = models(settings.ollama_url)
    except Exception:
        return Check(
            "llm", FAIL, t("doctor.llm.no_ollama", url=settings.ollama_url), t("doctor.llm.no_ollama_hint")
        )
    wanted = settings.ollama_model
    if not any(name == wanted or name.split(":")[0] == wanted for name in names):
        return Check(
            "llm", FAIL, t("doctor.llm.no_model", model=wanted), t("doctor.llm.no_model_hint", model=wanted)
        )
    if cloud:
        return Check("llm", WARN, t("doctor.llm.cloud_fallback", model=wanted, backends=", ".join(cloud)))
    return Check("llm", OK, t("doctor.llm.ok", model=wanted))


def check_vault(settings) -> Check:
    if settings.vault_dir.exists():
        return Check("vault", OK, t("doctor.vault.ok", path=settings.vault_dir))
    return Check(
        "vault", WARN, t("doctor.vault.missing", path=settings.vault_dir), t("doctor.vault.hint")
    )


def check_phone_audio(settings) -> Check:
    if _has("av") and _has("uzel_bridge"):
        return Check("opus", OK, t("doctor.opus.ok"))
    return Check("opus", FAIL, t("doctor.opus.missing"), t("doctor.opus.hint"))


def check_access(settings) -> Check:
    from .security import is_loopback_host

    if is_loopback_host(settings.host):
        return Check("access", OK, t("doctor.access.local"))
    if settings.api_token:
        return Check("access", OK, t("doctor.access.token", host=settings.host, port=settings.port))
    return Check("access", FAIL, t("doctor.access.open"), t("doctor.access.hint"))


def check_ingest(settings) -> Check:
    if settings.worker_stop_file.exists():
        return Check(
            "ingest", WARN, t("doctor.ingest.stopped", path=settings.worker_stop_file), t("doctor.ingest.stopped_hint")
        )
    from .queue import DiskQueue

    try:
        pending = DiskQueue(settings.queue_dir).pending_count()
    except Exception:
        pending = 0
    if runstate.RunLock.held(runstate.ingest_lock_path(settings.data_dir)):
        return Check("ingest", OK, t("doctor.ingest.ok", n=pending))
    if pending:
        return Check("ingest", FAIL, t("doctor.ingest.idle_queue", n=pending), t("doctor.ingest.hint"))
    return Check("ingest", WARN, t("doctor.ingest.idle"), t("doctor.ingest.hint"))


def check_batch(settings, *, now: float | None = None) -> Check:
    now = time.time() if now is None else now
    state = runstate.read_batch(settings.data_dir, now=now)
    if state["running"]:
        return Check("batch", OK, t("doctor.batch.running"))
    last = state["last"]
    if last is None:
        return Check("batch", WARN, t("doctor.batch.never"), t("doctor.batch.never_hint"))
    if not last["ok"] and last.get("stopped_by") != "cancelled":
        return Check("batch", FAIL, last["summary"], t("doctor.batch.failed_hint"))
    age = now - (last.get("finished_at") or 0)
    when = time.strftime(t("format.day_month_time"), time.localtime(last.get("finished_at") or 0))
    detail = t("doctor.batch.last", when=when, summary=last["summary"])
    if age > STALE_BATCH_S:
        return Check("batch", WARN, detail, t("doctor.batch.stale_hint"))
    return Check("batch", OK, detail)


def check_bridge(settings, *, now: float | None = None) -> Check:
    """1.1.0: телефон раньше отчитывался, а теперь молчит (ночь не в счёт).

    Читает память ядра о мосте с диска — ``uzel doctor`` идёт отдельным
    процессом и чужой памяти не видит.
    """
    from .device import read_silence

    now = time.time() if now is None else now
    last_seen, alert = read_silence(
        settings.data_dir, now=now, alert_h=settings.bridge_silence_alert_h
    )
    if last_seen is None:
        return Check("bridge", OK, t("doctor.bridge.never"))
    when = time.strftime(t("format.day_month_time"), time.localtime(last_seen))
    if alert is not None:
        return Check(
            "bridge",
            WARN,
            t("doctor.bridge.silent", hours=alert["silent_h"], when=when),
            t("doctor.bridge.hint"),
        )
    return Check("bridge", OK, t("doctor.bridge.ok", when=when))


def check_autostart(settings) -> Check:
    if sys.platform != "win32":
        return Check("autostart", OK, t("doctor.autostart.not_windows"))
    try:
        from . import autostart

        # Только наличие ярлыка: чтение его свойств идёт через COM, а COM в
        # потоке пула (так проверку зовёт окно) не инициализирован.
        installed = autostart.shortcut_path().exists()
    except Exception:
        installed = False
    if installed:
        return Check("autostart", OK, t("doctor.autostart.ok"))
    return Check("autostart", WARN, t("doctor.autostart.missing"), t("doctor.autostart.hint"))


CHECKS = (
    check_disk,
    check_database,
    check_ingest,
    check_bridge,
    check_stt,
    check_llm,
    check_batch,
    check_vault,
    check_phone_audio,
    check_access,
    check_autostart,
)


def run_checks(settings) -> list[Check]:
    results = []
    for check in CHECKS:
        try:
            results.append(check(settings))
        except Exception as exc:  # одна сломанная проверка не прячет остальные
            log.exception("проверка %s упала", check.__name__)
            code = check.__name__.removeprefix("check_")
            results.append(Check("internal", WARN, f"{code}: {exc}"))
    return results
