"""Расшифровка как служба ядра (1.0.0): замок, ход, итог, кнопка, ночной запуск.

Главное, что здесь защищается:
* двух расшифровок одновременно не бывает (две модели в 6 ГБ не влезают);
* кнопка «Расшифровать сейчас» у окна, трея и телефона — одно и то же состояние;
* упавший или убитый прогон оставляет понятный итог, а не вечное «идёт».

Настоящие процессы не запускаются: ``popen`` подменён.
"""

from __future__ import annotations

from datetime import datetime

import pytest
from fastapi.testclient import TestClient
from uzel import runstate, services
from uzel.app import create_app
from uzel.storage import Storage

from test_worker import BASE_S, add_pending, make_worker, relaxed


class FakeProc:
    def __init__(self, cmd, **kwargs):
        self.cmd = cmd
        self.kwargs = kwargs
        self.pid = 4242
        self.returncode = None

    def poll(self):
        return self.returncode

    def wait(self, timeout=None):
        return self.returncode

    def terminate(self):
        self.returncode = 1

    def kill(self):
        self.returncode = 1


@pytest.fixture
def spawned(monkeypatch):
    """Список «запущенных» процессов; kill_tree гасит заглушку, а не taskkill."""
    monkeypatch.setattr(services, "kill_tree", lambda proc: proc and proc.terminate())
    return []


@pytest.fixture
def launcher(settings, spawned):
    def popen(cmd, **kwargs):
        spawned.append(FakeProc(cmd, **kwargs))
        return spawned[-1]

    return services.BatchLauncher(settings, popen=popen)


# ------------------------------------------------------------------- замок


def test_lock_is_exclusive_and_released(tmp_path):
    path = tmp_path / "run" / "x.lock"
    first, second = runstate.RunLock(path), runstate.RunLock(path)
    assert first.acquire() and first.acquire()  # повторно своим — можно
    assert not second.acquire()
    assert runstate.RunLock.held(path)
    first.release()
    assert not runstate.RunLock.held(path)
    assert second.acquire()
    second.release()


def test_batch_run_writes_progress_and_result(settings):
    data = settings.data_dir
    with runstate.BatchRun(data, origin="manual", clock=lambda: 1000.0) as run:
        run.progress("transcribe", 3, 40)
        state = runstate.read_batch(data, now=1060.0)
        assert state["running"] and state["origin"] == "manual"
        assert (state["stage"], state["done"], state["total"]) == ("transcribe", 3, 40)
        assert state["elapsed_s"] == 60.0
        # Второй прогон рядом не стартует.
        with pytest.raises(runstate.AlreadyRunning):
            with runstate.BatchRun(data):
                pass
        run.finish({"transcribed": 41, "conversations": 2, "exported_tasks": 1, "failed": 0})

    state = runstate.read_batch(data)
    assert not state["running"] and state["stage"] is None
    assert state["last"]["ok"] and state["last"]["origin"] == "manual"
    assert state["last"]["summary"] == (
        "Расшифровка готова: расшифровано реплик 41, собрано разговоров 2, задач выгружено 1."
    )


def test_batch_run_crash_leaves_failed_result(settings):
    with pytest.raises(ZeroDivisionError):
        with runstate.BatchRun(settings.data_dir):
            1 / 0
    last = runstate.read_batch(settings.data_dir)["last"]
    assert last["ok"] is False and "batch.log" in last["summary"]
    assert not runstate.RunLock.held(runstate.batch_lock_path(settings.data_dir))


def test_summary_variants():
    assert runstate.summary_text(None) == ""
    assert "нечего" in runstate.summary_text({"ok": True, "stats": {}})
    text = runstate.summary_text(
        {"ok": True, "stats": {"transcribed": 5, "failed": 2}, "stopped_by": "time-limit"}
    )
    assert "ошибок расшифровки 2" in text and "Остановлена раньше" in text
    assert runstate.summary_text({"ok": False, "stopped_by": "cancelled"}) == "Расшифровка остановлена."


def test_summary_follows_interface_language():
    from uzel import i18n

    i18n.set_language("en")
    assert runstate.summary_text({"ok": True, "stats": {"transcribed": 5}}) == (
        "Transcription done: utterances transcribed 5."
    )


# ---------------------------------------------------------------- запуск


def test_launcher_starts_once_and_reports_starting(launcher, spawned, settings):
    assert launcher.state()["can_start"] is True
    assert launcher.start("manual") == (True, None)
    cmd = spawned[0].cmd
    assert cmd[1:5] == ["-m", "uzel.cli", "worker", "batch"]
    assert cmd[cmd.index("--origin") + 1] == "manual" and "--now" in cmd
    assert spawned[0].kwargs["env"]["UZEL_DATA_DIR"] == str(settings.data_dir)
    assert "manual" in (settings.data_dir / "logs" / "batch.log").read_text(encoding="utf-8")

    state = launcher.state()  # процесс ещё не взял замок — но для человека уже идёт
    assert state["running"] and state["stage"] == "starting" and state["origin"] == "manual"
    assert state["can_start"] is False and state["can_stop"] is True
    assert launcher.start("manual") == (False, "already_running")
    assert len(spawned) == 1


def test_nightly_run_does_not_cut_the_last_conversation(launcher, spawned):
    launcher.start("nightly")
    assert "--now" not in spawned[0].cmd


def test_launcher_refuses_when_foreign_run_holds_lock(launcher, spawned, settings):
    """Расшифровку ведёт планировщик Windows — кнопка второй прогон не плодит."""
    with runstate.BatchRun(settings.data_dir, origin="nightly"):
        assert launcher.start("manual") == (False, "already_running")
        state = launcher.state()
        assert state["running"] and state["origin"] == "nightly"
        assert state["can_stop"] is False  # чужой прогон кнопкой не убить
        assert launcher.stop() is False
    assert spawned == []


def test_launcher_respects_stop_file(launcher, spawned, settings):
    settings.data_dir.mkdir(parents=True, exist_ok=True)
    settings.worker_stop_file.write_text("", encoding="utf-8")
    assert launcher.start("manual") == (False, "stop_file")
    state = launcher.state()
    assert state["blocked"] == "stop_file" and state["can_start"] is False
    assert spawned == []


def test_launcher_stop_writes_cancelled_result(launcher, spawned, settings):
    launcher.start("manual")
    assert launcher.stop() is True
    state = launcher.state()
    assert not state["running"] and state["can_start"]
    assert state["last"]["stopped_by"] == "cancelled" and state["last"]["ok"] is False
    assert state["last"]["summary"] == "Расшифровка остановлена."


def test_launcher_reports_crashed_child(launcher, spawned):
    launcher.start("manual")
    spawned[0].returncode = 1  # упал, итога не оставил
    last = launcher.state()["last"]
    assert last["ok"] is False and "batch.log" in last["summary"]


def test_launcher_keeps_result_written_by_child(launcher, spawned, settings):
    launcher.start("manual")
    with runstate.BatchRun(settings.data_dir, origin="manual") as run:
        run.finish({"transcribed": 7})
    spawned[0].returncode = 0
    last = launcher.state()["last"]
    assert last["ok"] is True and last["stats"]["transcribed"] == 7


def test_launcher_spawn_failure_is_a_reason_not_a_crash(settings):
    def popen(cmd, **kwargs):
        raise OSError("нет python")

    assert services.BatchLauncher(settings, popen=popen).start() == (False, "spawn_failed")


# ----------------------------------------------------------- ночной запуск


@pytest.mark.parametrize(
    ("raw", "expected"),
    [("2:00", "02:00"), ("23:59", "23:59"), ("", None), ("off", None), (None, None),
     ("25:00", None), ("ночью", None)],
)
def test_normalize_time(raw, expected):
    assert services.normalize_time(raw) == expected


def test_nightly_due_window():
    at = "02:00"
    night = datetime(2026, 11, 11, 2, 0, 30)
    assert services.nightly_due(at, night, None)
    # Уже запускали за это назначенное время — второй раз нет.
    assert not services.nightly_due(at, night, datetime(2026, 11, 11, 2, 0, 5))
    # Вчерашний запуск сегодняшнему не мешает.
    assert services.nightly_due(at, night, datetime(2026, 11, 10, 2, 0, 5))
    # Проспали (ПК включили утром) — днём не догоняем: видеокарта нужна владельцу.
    assert not services.nightly_due(at, datetime(2026, 11, 11, 9, 0), None)
    assert not services.nightly_due(at, datetime(2026, 11, 11, 1, 59), None)


def test_nightly_scheduler_fires_once_per_night(launcher, spawned):
    moment = [datetime(2026, 11, 10, 23, 0)]
    scheduler = services.NightlyScheduler(launcher, "02:00", now=lambda: moment[0])
    scheduler._last_fired = moment[0]  # как после start()
    assert scheduler.tick() is False
    moment[0] = datetime(2026, 11, 11, 2, 0, 10)
    assert scheduler.tick() is True
    assert spawned[0].cmd[spawned[0].cmd.index("--origin") + 1] == "nightly"
    moment[0] = datetime(2026, 11, 11, 2, 1, 0)
    assert scheduler.tick() is False
    assert len(spawned) == 1


def test_app_restart_inside_window_does_not_start_a_run(launcher, spawned):
    scheduler = services.NightlyScheduler(
        launcher, "02:00", now=lambda: datetime(2026, 11, 11, 2, 20)
    )
    scheduler._last_fired = scheduler._now()
    assert scheduler.tick() is False and spawned == []


# -------------------------------------------------------------- приём


def test_ingest_supervisor_restarts_with_backoff(settings, spawned):
    clock = [1000.0]

    def popen(cmd, **kwargs):
        spawned.append(FakeProc(cmd, **kwargs))
        return spawned[-1]

    watch = services.IngestSupervisor(settings, popen=popen, clock=lambda: clock[0])
    watch.tick()
    assert spawned[0].cmd[-3:] == ["worker", "ingest", "--loop"] and watch.alive
    watch.tick()
    assert len(spawned) == 1  # живой не трогаем

    spawned[0].returncode = 1  # умер через 5 с — окружение сломано
    clock[0] = 1005.0
    watch.tick()
    assert len(spawned) == 1 and watch.restarts == 1  # сразу не поднимаем
    clock[0] = 1016.0
    watch.tick()
    assert len(spawned) == 2

    spawned[1].returncode = 0  # прожил долго — перезапуск без паузы
    clock[0] = 2000.0
    watch.tick()
    assert len(spawned) == 3


def test_ingest_supervisor_respects_stop_file(settings, spawned):
    settings.data_dir.mkdir(parents=True, exist_ok=True)
    settings.worker_stop_file.write_text("", encoding="utf-8")
    watch = services.IngestSupervisor(
        settings, popen=lambda cmd, **kw: spawned.append(FakeProc(cmd)) or spawned[-1]
    )
    watch.tick()
    assert spawned == []


def test_services_disabled_start_nothing(settings, spawned):
    box = services.Services(settings, enabled=False, popen=lambda *a, **k: 1 / 0)
    box.start()
    assert box.ingest is None and box.nightly is None
    assert box.batch.state()["nightly_at"] is None
    box.stop()


def test_services_enabled_follow_settings(settings):
    box = services.Services(settings, enabled=True)
    assert box.ingest is not None and box.nightly is not None
    assert box.batch.state()["nightly_at"] == "02:00"
    off = settings.model_copy(update={"app_ingest": False, "nightly_at": "off"})
    box = services.Services(off, enabled=True)
    assert box.ingest is None and box.nightly is None


# ------------------------------------------------------------------ API


@pytest.fixture
def client(settings, spawned):
    with TestClient(create_app(settings)) as client:
        client.app.state.services.batch._popen = (
            lambda cmd, **kwargs: spawned.append(FakeProc(cmd, **kwargs)) or spawned[-1]
        )
        yield client


def test_status_carries_batch_state(client):
    body = client.get("/ui/api/status").json()
    batch = body["batch"]
    assert batch["running"] is False and batch["can_start"] is True
    assert batch["last"] is None and batch["stage"] is None
    assert body["services"]["enabled"] is False


def test_start_and_stop_through_api(client, spawned):
    answer = client.post("/ui/api/batch/start").json()
    assert answer["started"] is True and answer["reason"] is None
    assert answer["batch"]["running"] is True and len(spawned) == 1
    assert client.get("/ui/api/status").json()["batch"]["running"] is True

    again = client.post("/ui/api/batch/start").json()
    assert again["started"] is False and again["reason"] == "already_running"

    stopped = client.post("/ui/api/batch/stop").json()
    assert stopped["stopped"] is True and stopped["batch"]["running"] is False
    assert stopped["batch"]["last"]["stopped_by"] == "cancelled"
    assert client.post("/ui/api/batch/stop").json()["stopped"] is False


def test_batch_api_needs_token_when_token_is_set(tmp_path):
    from uzel.config import Settings

    settings = Settings(
        data_dir=tmp_path / "data", vault_dir=tmp_path / "vault",
        host="0.0.0.0", api_token="секрет-1",
    )
    with TestClient(create_app(settings), client=("192.168.1.50", 5000)) as client:
        assert client.post("/ui/api/batch/start").status_code == 401
        assert client.get("/ui/api/doctor").status_code == 401


def test_open_only_known_targets(client, settings, monkeypatch):
    from uzel.ui import api

    opened = []
    monkeypatch.setattr(api, "_open_path", lambda path: opened.append(path) or True)
    assert client.post("/ui/api/open", params={"what": "logs"}).json()["opened"] is True
    assert opened == [settings.data_dir / "logs"]
    assert client.post("/ui/api/open", params={"what": "C:/Windows"}).status_code == 400


def test_open_refused_for_remote_client(tmp_path):
    from uzel.config import Settings

    settings = Settings(
        data_dir=tmp_path / "data", vault_dir=tmp_path / "vault",
        host="0.0.0.0", api_token="t",
    )
    with TestClient(create_app(settings), client=("192.168.1.50", 5000)) as client:
        response = client.post(
            "/ui/api/open", params={"what": "logs"}, headers={"Authorization": "Bearer t"}
        )
        assert response.status_code == 403


# ---------------------------------------------------------- воркер и CLI


def test_run_batch_reports_progress(settings):
    settings = relaxed(settings)
    seen = []
    with Storage(settings.db_path) as storage:
        for index in range(3):
            add_pending(settings, storage, started_at=BASE_S + index * 10)
        worker = make_worker(settings, storage=storage)
        worker.run_batch(
            close_after_s=0, progress=lambda stage, done, total: seen.append((stage, done, total))
        )
    stages = [stage for stage, _, _ in seen]
    assert stages[0] == "recover" and stages[-1] == "purge"
    for stage in ("stitch", "transcribe", "group", "analyse", "export"):
        assert stage in stages
    assert ("transcribe", 0, 3) in seen and ("transcribe", 2, 3) in seen
    assert ("analyse", 0, 1) in seen


def test_progress_callback_failure_does_not_break_batch(settings):
    def broken(*_args):
        raise RuntimeError("диск отвалился")

    with Storage(settings.db_path) as storage:
        add_pending(settings, storage, started_at=BASE_S)
        stats = make_worker(settings, storage=storage).run_batch(close_after_s=0, progress=broken)
    assert stats.transcribed == 1


def test_drain_takes_queue_before_transcription(settings):
    from test_worker import put_chunk, speech

    settings = relaxed(settings)
    put_chunk(settings, speech(2.0))
    with Storage(settings.db_path) as storage:
        stats = make_worker(settings, storage=storage).run_batch(close_after_s=0, drain=True)
    assert stats.transcribed == 1  # фрагмент из очереди дошёл до текста одним нажатием


def test_cli_batch_refuses_second_run(settings, capsys, monkeypatch):
    from uzel import cli

    with runstate.BatchRun(settings.data_dir, origin="nightly"):
        args = cli.build_parser().parse_args(["worker", "batch", "--origin", "manual", "--now"])
        assert args.func(args, settings) == 3
    assert "уже идёт" in capsys.readouterr().out
    # Итог чужого прогона вторым запуском не затёрт.
    assert runstate.read_batch(settings.data_dir)["last"]["origin"] == "nightly"


def test_cli_version(capsys):
    from uzel import __version__, cli

    with pytest.raises(SystemExit):
        cli.build_parser().parse_args(["--version"])
    assert __version__ in capsys.readouterr().out
