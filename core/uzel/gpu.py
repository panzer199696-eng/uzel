"""1.2.0: хватит ли видеопамяти под разбор (ТЗ 23.11.2026, разделы 3 и 4).

По ночам видеокарту 6 ГБ держит другая локальная модель — whisper не влезает,
а прогон до сих пор молча ничего не делал. Теперь до старта смотрим свободную
видеопамять: мало — отказ с причиной ``gpu_busy`` («Видеокарта занята»).

Нет nvidia-smi или расшифровка идёт на процессоре — проверка не мешает: о
занятости тогда ничего не известно, и отказывать вслепую нельзя.
"""

from __future__ import annotations

import logging
import shutil
import subprocess

log = logging.getLogger(__name__)

GPU_BUSY = "gpu_busy"


def free_vram_mb(*, run=subprocess.run) -> int | None:
    """Свободная видеопамять первой карты, МиБ, или ``None`` — узнать нельзя."""
    exe = shutil.which("nvidia-smi")
    if exe is None:
        return None
    try:
        done = run(
            [exe, "--query-gpu=memory.free", "--format=csv,noheader,nounits"],
            capture_output=True,
            text=True,
            timeout=10,
            creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0),
        )
    except (OSError, subprocess.SubprocessError) as exc:
        log.debug("nvidia-smi не ответил: %s", exc)
        return None
    if done.returncode != 0:
        return None
    try:
        return int(done.stdout.strip().splitlines()[0].strip())
    except (ValueError, IndexError):
        return None


def uses_gpu(settings) -> bool:
    """Локальная расшифровка пойдёт на видеокарту (``auto`` — тоже: есть карта — на неё)."""
    return "local" in tuple(settings.stt_backends) and settings.local_device != "cpu"


def gpu_busy(settings, *, probe=None) -> bool:
    """``True`` — свободной видеопамяти меньше ``gpu_min_free_mb``, стартовать нельзя."""
    if not uses_gpu(settings):
        return False
    # Опрос ищется при вызове, а не при объявлении: тесты подменяют модульный.
    free = (probe or free_vram_mb)()
    if free is None:
        return False
    busy = free < settings.gpu_min_free_mb
    if busy:
        log.warning(
            "видеокарта занята: свободно %d МиБ, нужно %d", free, settings.gpu_min_free_mb
        )
    return busy
