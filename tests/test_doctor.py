"""Проверка системы (1.0.0): человеку — статус, что увидели и что сделать.

Сеть и видеокарта подменены: проверки обязаны работать на любой машине.
"""

from __future__ import annotations

import pytest
from fastapi.testclient import TestClient
from uzel import doctor, runstate
from uzel.app import create_app


def by_code(checks) -> dict:
    return {check.code: check for check in checks}


def test_fresh_install_checks_do_not_crash(settings, monkeypatch):
    monkeypatch.setattr(doctor, "_ollama_models", lambda url: (_ for _ in ()).throw(OSError()))
    monkeypatch.setattr(doctor, "_gpu_name", lambda: None)
    checks = doctor.run_checks(settings)
    codes = by_code(checks)
    assert "internal" not in codes, [c.detail for c in checks if c.code == "internal"]
    assert codes["disk"].status == doctor.OK and codes["db"].status == doctor.OK
    assert codes["access"].status == doctor.OK
    assert all(check.title and not check.title.startswith("doctor.") for check in checks)
    assert all(check.detail and not check.detail.startswith("doctor.") for check in checks)


def test_llm_states(settings):
    def dead(url):
        raise OSError("connection refused")

    check = doctor.check_llm(settings, models=dead)
    assert check.status == doctor.FAIL and "Ollama" in check.detail and check.hint

    check = doctor.check_llm(settings, models=lambda url: ["llama3:8b"])
    assert check.status == doctor.FAIL and f"ollama pull {settings.ollama_model}" in check.hint

    assert doctor.check_llm(settings, models=lambda url: [settings.ollama_model]).status == doctor.OK

    cloudy = settings.model_copy(update={"llm_backends": ("ollama", "groq")})
    check = doctor.check_llm(cloudy, models=lambda url: [settings.ollama_model])
    assert check.status == doctor.WARN and "groq" in check.detail


def test_stt_warns_without_gpu_and_model(settings, tmp_path):
    here = settings.model_copy(update={"local_model_dir": tmp_path / "нет-моделей"})
    check = doctor.check_stt(here, gpu=lambda: None)
    assert check.status == doctor.WARN
    assert "будет скачана" in check.detail and "на процессоре" in check.detail

    (tmp_path / "models" / settings.local_model).mkdir(parents=True)
    ready = settings.model_copy(update={"local_model_dir": tmp_path / "models"})
    check = doctor.check_stt(ready, gpu=lambda: "GTX 1660 Ti, 6144 MiB")
    assert check.status == doctor.OK and "GTX 1660 Ti" in check.detail

    cloud = settings.model_copy(update={"stt_backends": ("groq",)})
    assert doctor.check_stt(cloud, gpu=lambda: None).status == doctor.WARN


def test_ingest_idle_with_queue_is_a_failure(settings):
    from uzel.queue import DiskQueue

    assert doctor.check_ingest(settings).status == doctor.WARN  # не запущен, очередь пуста
    DiskQueue(settings.queue_dir).put(b"\0\0" * 1600, uid="d", source="t", sample_rate=16000)
    check = doctor.check_ingest(settings)
    assert check.status == doctor.FAIL and "копится" in check.detail

    lock = runstate.RunLock(runstate.ingest_lock_path(settings.data_dir))
    assert lock.acquire()
    try:
        assert doctor.check_ingest(settings).status == doctor.OK
    finally:
        lock.release()

    settings.worker_stop_file.write_text("", encoding="utf-8")
    assert doctor.check_ingest(settings).status == doctor.WARN


def test_batch_check_follows_last_result(settings):
    assert doctor.check_batch(settings).status == doctor.WARN  # ещё не было
    with runstate.BatchRun(settings.data_dir, clock=lambda: 1000.0) as run:
        assert doctor.check_batch(settings).status == doctor.OK  # идёт
        run.finish({"transcribed": 3})
    assert doctor.check_batch(settings, now=2000.0).status == doctor.OK
    assert doctor.check_batch(settings, now=1000.0 + 3 * 86400).status == doctor.WARN  # давно

    with pytest.raises(RuntimeError):
        with runstate.BatchRun(settings.data_dir):
            raise RuntimeError("whisper упал")
    assert doctor.check_batch(settings).status == doctor.FAIL


def test_access_without_token_on_network_is_a_failure(settings):
    open_ = settings.model_copy(update={"host": "0.0.0.0", "api_token": None})
    assert doctor.check_access(open_).status == doctor.FAIL
    closed = settings.model_copy(update={"host": "0.0.0.0", "api_token": "секрет"})
    assert doctor.check_access(closed).status == doctor.OK


def test_broken_check_does_not_hide_others(settings, monkeypatch):
    def boom(_settings):
        raise RuntimeError("сломалась")

    monkeypatch.setattr(doctor, "CHECKS", (boom, doctor.check_disk))
    checks = doctor.run_checks(settings)
    assert [check.code for check in checks] == ["internal", "disk"]
    assert doctor.worst(checks) == doctor.WARN


def test_doctor_api_and_cli(settings, monkeypatch, capsys):
    from uzel import cli

    monkeypatch.setattr(doctor, "_ollama_models", lambda url: [settings.ollama_model])
    monkeypatch.setattr(doctor, "_gpu_name", lambda: "GTX")
    with TestClient(create_app(settings)) as client:
        body = client.get("/ui/api/doctor").json()
    assert body["verdict"] in ("ok", "warn", "fail") and body["verdict_text"]
    assert {"code", "status", "title", "detail", "hint"} <= set(body["checks"][0])

    args = cli.build_parser().parse_args(["doctor"])
    code = args.func(args, settings)
    out = capsys.readouterr().out
    assert "Место для данных" in out and code in (0, 1)


def test_doctor_in_english(settings, monkeypatch):
    from uzel import i18n

    i18n.set_language("en")
    check = doctor.check_llm(settings, models=lambda url: [])
    assert check.title == "Conversation analysis" and "ollama pull" in check.hint
