"""Быстрая дорожка «Разобрать звонок сейчас» — ТЗ 23.11.2026, раздел 3; сценарии D1–D5.

STT и LLM подменные (как в test_calls_pipeline): проверяется провод — один
звонок от записи до итога, отказ при занятой видеокарте, повтор после сбоя,
ночь не трогает разобранное и решения человека.
"""

from __future__ import annotations

from fastapi.testclient import TestClient
from test_calls_pipeline import CALL_PAYLOAD, call_worker, upload
from test_worker import RepeatLlm
from uzel import gpu, runstate
from uzel.app import create_app
from uzel.services import BatchLauncher
from uzel.storage import Storage
from uzel.tails import apply_action

PETR = "a1b2c3d4e5f6"
OTHER = "ffffeeeedddd"


class BoomLlm(RepeatLlm):
    def __init__(self):
        super().__init__(CALL_PAYLOAD)

    def complete(self, *args, **kwargs):  # noqa: D401
        raise RuntimeError("модель разбора упала")


def two_calls(settings):
    upload(settings, call_id=PETR, name="Пётр Прораб", number="+79001112233", duration_s=3)
    upload(settings, call_id=OTHER, name="Иван", number="+79004445566", duration_s=3)


def card(settings, call_id):
    with TestClient(create_app(settings)) as client:
        response = client.get(f"/ui/api/calls/{call_id}")
    return response


# ---------- D1: один звонок, остальное не трогается ----------


def test_d1_only_this_call_is_processed(settings):
    two_calls(settings)
    with call_worker(settings) as worker:
        stats = worker.run_batch(only_call=PETR)
    assert stats.calls_analysed == 1
    with Storage(settings.db_path) as store:
        assert store.get_call(PETR)["status"] == "analysed"
        assert store.get_call(OTHER)["status"] == "queued"
        conversation_id = store.get_call(PETR)["conversation_id"]
        owners = sorted(row["owner"] for row in store.tasks_of(conversation_id))
    assert owners == ["me", "them"]  # обе стороны звонка, ровно два обещания
    body = card(settings, PETR).json()
    assert body["status"] == "analysed"
    assert body["label"] == "Готово. Открыть итог"
    assert body["summary"] == CALL_PAYLOAD["summary"]
    assert body["can_process"] is False


def test_d1_card_before_processing_offers_button_without_starting(settings):
    upload(settings, call_id=PETR, name="Пётр Прораб", duration_s=3)
    body = card(settings, PETR).json()
    assert body["status"] == "queued"
    assert body["can_process"] is True
    assert body["reason"] is None
    with Storage(settings.db_path) as store:
        assert store.get_call(PETR)["status"] == "queued"  # кнопка сама не запускает


def test_d1_day_shows_unprocessed_call(settings):
    from test_calls_ingest import CALL_START

    upload(settings, call_id=PETR, name="Пётр Прораб", duration_s=3)
    with TestClient(create_app(settings)) as client:
        day = client.get(f"/ui/api/day?date={CALL_START.date().isoformat()}").json()
    assert [c["call_id"] for c in day["calls_pending"]] == [PETR]
    assert day["calls_pending"][0]["person"] == "Пётр Прораб"


# ---------- D2: записи на ПК ещё нет ----------


def test_d2_missing_call_is_404_with_waiting_text(settings):
    response = card(settings, "nope")
    assert response.status_code == 404
    assert response.json()["detail"] == "Ждём запись звонка с телефона"
    with TestClient(create_app(settings)) as client:
        assert client.post("/ui/api/calls/nope/process").status_code == 404


# ---------- D3: видеокарта занята ----------


def test_d3_gpu_busy_refuses_and_records_reason(settings, monkeypatch):
    upload(settings, call_id=PETR, duration_s=3)
    monkeypatch.setattr(gpu, "free_vram_mb", lambda **_: 500)
    with TestClient(create_app(settings)) as client:
        response = client.post(f"/ui/api/calls/{PETR}/process")
    assert response.status_code == 409
    body = response.json()
    assert body == {
        "started": False,
        "reason": "gpu_busy",
        "message": "Видеокарта занята. Повторите запуск, когда она освободится.",
    }
    runs = runstate.read_runs(settings.data_dir)
    assert runs[-1]["stopped_by"] == "gpu_busy" and runs[-1]["call_id"] == PETR
    # Карта освободилась — сам не стартует, звонок ждёт кнопки.
    monkeypatch.setattr(gpu, "free_vram_mb", lambda **_: 6000)
    with Storage(settings.db_path) as store:
        assert store.get_call(PETR)["status"] == "queued"


def test_d3_worker_itself_does_not_start_on_busy_gpu(settings, monkeypatch):
    upload(settings, call_id=PETR, duration_s=3)
    monkeypatch.setattr(gpu, "free_vram_mb", lambda **_: 100)
    with call_worker(settings) as worker:
        stats = worker.run_batch(only_call=PETR)
    assert stats.stopped_by == "gpu_busy"
    assert stats.calls_transcribed == 0


def test_gpu_check_skipped_on_cpu_and_without_nvidia_smi(settings, monkeypatch):
    monkeypatch.setattr(gpu, "free_vram_mb", lambda **_: 1)
    settings.local_device = "cpu"
    assert gpu.gpu_busy(settings) is False
    settings.local_device = "auto"
    assert gpu.gpu_busy(settings) is True
    monkeypatch.setattr(gpu, "free_vram_mb", lambda **_: None)
    assert gpu.gpu_busy(settings) is False


# ---------- D4: сбой и повтор ----------


def test_d4_failed_card_keeps_record_and_retry_ignores_spent_attempts(settings):
    upload(settings, call_id=PETR, name="Пётр Прораб", duration_s=3)
    for _ in range(4):  # больше MAX_ATTEMPTS — ночь бы сдалась
        with call_worker(settings, llm=BoomLlm()) as worker:
            worker.run_batch(close_after_s=0)
    with Storage(settings.db_path) as store:
        call = store.get_call(PETR)
        assert call["status"] == "failed"
        assert store.tasks_of(call["conversation_id"]) == [] if call["conversation_id"] else True
    body = card(settings, PETR).json()
    assert body["status"] == "failed"
    assert body["label"] == "Не удалось разобрать звонок. Запись сохранена на ПК."
    assert "упала" in body["error"]
    assert body["can_process"] is True  # «Повторить разбор»

    with call_worker(settings) as worker:
        stats = worker.run_batch(only_call=PETR)
    assert stats.calls_analysed == 1
    with Storage(settings.db_path) as store:
        call = store.get_call(PETR)
        assert call["status"] == "analysed"
        assert len(store.tasks_of(call["conversation_id"])) == 2


# ---------- D5: ночь сохраняет дневной результат ----------


def test_d5_night_keeps_day_result_and_human_decisions(settings):
    upload(settings, call_id=PETR, name="Пётр Прораб", duration_s=3)
    with call_worker(settings) as worker:
        worker.run_batch(only_call=PETR)
    with Storage(settings.db_path) as store:
        conversation_id = store.get_call(PETR)["conversation_id"]
        tasks = {row["owner"]: row["id"] for row in store.tasks_of(conversation_id)}
        apply_action(store, tasks["me"], "done")
        apply_action(store, tasks["them"], "accept")
        apply_action(store, tasks["them"], "flip")

    with call_worker(settings) as worker:
        stats = worker.run_batch(close_after_s=0)
    assert stats.calls_analysed == 0 and stats.calls_transcribed == 0

    with Storage(settings.db_path) as store:
        call = store.get_call(PETR)
        assert call["conversation_id"] == conversation_id
        rows = {row["id"]: row for row in store.tasks_of(conversation_id)}
    assert set(rows) == set(tasks.values())
    assert rows[tasks["me"]]["status"] == "done"
    assert rows[tasks["them"]]["status"] == "open"
    assert rows[tasks["them"]]["owner"] == "me"  # исправленная сторона сохранилась


# ---------- запуск: отдельный процесс, общий замок ----------


class FakeProc:
    pid = 4242
    returncode = None

    def poll(self):
        return self.returncode


def test_launcher_spawns_only_call_command_and_refuses_second(settings):
    calls = []

    def popen(cmd, **kwargs):
        calls.append(cmd)
        return FakeProc()

    launcher = BatchLauncher(settings, popen=popen)
    assert launcher.start("manual", call_id=PETR) == (True, None)
    assert calls[0][-2:] == ["--only-call", PETR]
    assert launcher.start("manual") == (False, "already_running")


def test_call_run_does_not_replace_general_batch_result(settings):
    runstate.write_last(
        settings.data_dir, origin="manual", ok=True, started_at=1.0, finished_at=2.0
    )
    with runstate.BatchRun(settings.data_dir, origin="call", call_id=PETR) as run:
        run.finish(None)
    assert runstate.read_last(settings.data_dir)["origin"] == "manual"
    assert runstate.read_runs(settings.data_dir)[-1]["origin"] == "call"


def test_cli_only_call(settings, monkeypatch, capsys):
    """`uzel worker batch --only-call` доходит до run_batch(only_call=…)."""
    from uzel import cli

    seen = {}

    class FakeWorker:
        def __init__(self, _settings):
            pass

        def __enter__(self):
            return self

        def __exit__(self, *exc):
            return False

        def run_batch(self, **kwargs):
            seen.update(kwargs)
            from uzel.worker import BatchStats

            return BatchStats()

    monkeypatch.setattr("uzel.worker.Worker", FakeWorker)
    monkeypatch.setattr(cli, "get_settings", lambda: settings, raising=False)
    parser = cli.build_parser()
    args = parser.parse_args(["worker", "batch", "--only-call", PETR, "--no-export"])
    assert cli.cmd_worker(args, settings) == 0
    assert seen["only_call"] == PETR
    assert seen["drain"] is False
    assert runstate.read_runs(settings.data_dir)[-1]["call_id"] == PETR


def test_d3_card_shows_gpu_busy_so_button_goes_grey(settings, monkeypatch):
    upload(settings, call_id=PETR, duration_s=3)
    monkeypatch.setattr(gpu, "free_vram_mb", lambda **_: 500)
    body = card(settings, PETR).json()
    assert body["can_process"] is False
    assert body["reason"] == "gpu_busy"
    assert body["message"].startswith("Видеокарта занята")


def test_day_conversation_of_call_carries_call_id(settings):
    from test_calls_ingest import CALL_START

    upload(settings, call_id=PETR, name="Пётр Прораб", duration_s=3)
    with call_worker(settings) as worker:
        worker.run_batch(only_call=PETR)
    with TestClient(create_app(settings)) as client:
        day = client.get(f"/ui/api/day?date={CALL_START.date().isoformat()}").json()
    assert [c["call_id"] for c in day["conversations"]] == [PETR]
    assert day["conversations"][0]["source"] == "call"
    assert day["calls_pending"] == []


def test_day_pending_call_carries_can_process_and_reason(settings, monkeypatch):
    from test_calls_ingest import CALL_START

    upload(settings, call_id=PETR, duration_s=3)
    monkeypatch.setattr(gpu, "free_vram_mb", lambda **_: 500)
    with TestClient(create_app(settings)) as client:
        day = client.get(f"/ui/api/day?date={CALL_START.date().isoformat()}").json()
    item = day["calls_pending"][0]
    assert item["can_process"] is False and item["reason"] == "gpu_busy"
    assert item["time"] and item["label"]
