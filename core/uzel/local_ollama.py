"""Временный сервер на петлевом адресе, если Ollama не видит модели за junction."""
from __future__ import annotations

import logging
import os
import socket
import subprocess
import time
from contextlib import contextmanager, suppress
from pathlib import Path

log = logging.getLogger(__name__)


def _tags(url):
    import httpx
    with httpx.Client(timeout=2,trust_env=False) as client:
        reply = client.get(url+'/api/tags')
        reply.raise_for_status()
        return [item["name"] for item in reply.json()["models"]]


def _start(host):
    root = (Path.home()/'.ollama'/'models').resolve(strict=True)
    exe = Path(os.environ["LOCALAPPDATA"])/'Programs'/'Ollama'/'ollama.exe'
    env = dict(os.environ, OLLAMA_HOST=host, OLLAMA_MODELS=str(root),
               OLLAMA_NOPRUNE='1', OLLAMA_NO_CLOUD='1')
    return subprocess.Popen([str(exe), "serve"],env=env,stdout=subprocess.DEVNULL,
                            stderr=subprocess.DEVNULL,creationflags=subprocess.CREATE_NO_WINDOW)


@contextmanager
def for_batch(settings):
    """Только явное включение на этом ПК. Запущенную пользователем Ollama не трогаем."""
    default = settings.ollama_url
    proc = None
    try:
        try:
            if (default == "http://127.0.0.1:11434"
                    and (settings.data_dir/"run"/"ollama-direct.flag").is_file()
                    and _tags(default)==[]):
                with socket.socket() as sock:
                    sock.bind(('127.0.0.1',0))
                    host = f"127.0.0.1:{sock.getsockname()[1]}"
                proc = _start(host)
                url = "http://"+host
                until = time.monotonic()+35
                while time.monotonic()<until and proc.poll() is None:
                    try:
                        if settings.ollama_model in _tags(url) and proc.poll() is None:
                            settings.ollama_url = url
                            log.info("На время разбора включён прямой путь к моделям Ollama")
                        break
                    except Exception:
                        time.sleep(.4)
                if settings.ollama_url == default:
                    log.warning("Прямой путь к локальной модели недоступен")
        except Exception as exc:
            log.warning("Прямой путь к Ollama не проверен (%s)",type(exc).__name__)
        yield
    finally:
        if proc is not None:
            settings.ollama_url = default
            if proc.poll() is None:
                with suppress(OSError,subprocess.TimeoutExpired):
                    proc.terminate()
                    proc.wait(timeout=10)
