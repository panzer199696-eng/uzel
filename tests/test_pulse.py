"""Пульс записи и сторож молчания — ТЗ 23.11.2026, раздел 1; сценарии A1–A5 (раунд 3).

Пульс показывает только подтверждённое: последний отчёт телефона, кулон в отчёте,
последний звук на ПК. Сторож считает молчание только в рабочих часах.
23.11.2026 — понедельник, 28.11 — суббота.
"""

from __future__ import annotations

from datetime import date, datetime

import pytest
from fastapi.testclient import TestClient
from uzel.app import create_app
from uzel.pulse import (
    AlertSettings,
    Pulse,
    PulseWatch,
    load_alerts,
    render_line,
    save_alerts,
)


def ts(day: int, hour: int, minute: int = 0, second: int = 0) -> float:
    return datetime(2026, 11, day, hour, minute, second).timestamp()


DEFAULT = AlertSettings()


def reports(pulse: Pulse, start: float, end: float, *, connected=True, spooled=0, step=30):
    at = start
    while at <= end:
        pulse.on_report("phone-1", connected=connected, spooled=spooled, now=at)
        at += step


# ---------- настройки ----------


def test_defaults_match_round_3():
    data = AlertSettings().as_dict()
    assert data["days"] == [1, 2, 3, 4, 5]
    assert (data["from"], data["to"]) == ("08:30", "19:00")
    assert data["threshold_min"] == 5
    assert data["phone"] is True and data["telegram"] is False
    assert data["saturday"] is None


@pytest.mark.parametrize(
    "bad",
    [
        {"from": "8:30"},
        {"from": "19:00", "to": "08:30"},
        {"threshold_min": 0},
        {"threshold_min": True},
        {"days": [0]},
        {"days": "1-5"},
        {"saturday": "28.11.2026"},
        {"telegram": "да"},
    ],
)
def test_bad_settings_are_rejected(bad):
    with pytest.raises(ValueError):
        AlertSettings.from_dict(bad)


def test_save_bumps_version_and_survives_reload(tmp_path):
    assert load_alerts(tmp_path).version == 1
    saved = save_alerts(tmp_path, {"threshold_min": 10, "version": 99})
    assert saved.version == 2  # версию считает ПК, а не присланное
    assert load_alerts(tmp_path).threshold_min == 10


def test_broken_settings_file_falls_back_to_defaults(tmp_path):
    (tmp_path / "alerts.json").write_text("{не json", encoding="utf-8")
    assert load_alerts(tmp_path).as_dict() == AlertSettings().as_dict()


def test_work_saturday_only_on_chosen_date():
    alerts = AlertSettings(saturday="2026-11-28")
    assert alerts.is_work_time(ts(28, 10))
    assert not alerts.is_work_time(datetime(2026, 12, 5, 10).timestamp())
    assert not DEFAULT.is_work_time(ts(28, 10))


@pytest.mark.parametrize(
    "start, end, minutes",
    [
        (ts(23, 23), ts(24, 8, 30), 0),  # ночь
        (ts(23, 23), ts(24, 8, 35), 5),  # отсчёт с 08:30
        (ts(23, 18, 58), ts(24, 8, 31), 3),  # 2 мин вечером + 1 утром
        (ts(27, 18), ts(30, 8, 40), 70),  # пятница 18–19 + понедельник 08:30–08:40
    ],
)
def test_work_seconds(start, end, minutes):
    assert DEFAULT.work_seconds(start, end) == pytest.approx(minutes * 60)


# ---------- состояния (A1, A2, A3/A4, A5) ----------


def test_a1_silence_with_connected_pendant_is_ok():
    pulse = Pulse()
    pulse.on_audio(now=ts(23, 14, 0))
    reports(pulse, ts(23, 14, 0), ts(23, 14, 10))
    snap = pulse.snapshot(private=False, now=ts(23, 14, 10, 10))
    assert snap.state == "ok"
    assert snap.last_report_at == ts(23, 14, 10)
    assert snap.last_audio_at == ts(23, 14, 0)  # звука не было — время стоит
    assert pulse.intervals(date(2026, 11, 23), private=False, now=ts(23, 14, 11)) == []
    assert pulse.silence_alert(DEFAULT, private=False, now=ts(23, 14, 10, 10)) is None


def test_a2_pendant_off_is_its_own_state_and_not_a_pc_alert():
    pulse = Pulse()
    reports(pulse, ts(23, 13, 50), ts(23, 14, 0))
    reports(pulse, ts(23, 14, 0, 30), ts(23, 14, 10), connected=False)
    snap = pulse.snapshot(private=False, now=ts(23, 14, 10, 5))
    assert snap.state == "pendant_off"
    # Телефон жив — резерв ПК молчит, ловит телефон сам.
    assert pulse.silence_alert(DEFAULT, private=False, now=ts(23, 14, 10, 5)) is None
    intervals = pulse.intervals(date(2026, 11, 23), private=False, now=ts(23, 14, 10, 5))
    assert [i["state"] for i in intervals] == ["pendant_off"]
    assert intervals[0]["from"] == ts(23, 14, 0, 30)


def test_a3_no_reports_alert_once_and_interval_stays_after_recovery():
    pulse = Pulse()
    reports(pulse, ts(23, 14, 0), ts(23, 14, 32), spooled=3)
    pulse.on_audio(now=ts(23, 14, 30))
    assert pulse.tick(private=False, now=ts(23, 14, 34)) == "no_reports"
    snap = pulse.snapshot(private=False, now=ts(23, 14, 37))
    assert snap.state == "no_reports"
    assert render_line(snap).startswith("Запись не подтверждена")
    assert "14:32" in render_line(snap) and "14:30" in render_line(snap)

    assert pulse.take_alert(DEFAULT, private=False, now=ts(23, 14, 36)) is None  # < 5 мин
    first = pulse.take_alert(DEFAULT, private=False, now=ts(23, 14, 37, 1))
    assert first is not None
    assert pulse.take_alert(DEFAULT, private=False, now=ts(23, 14, 50)) is None  # один раз

    # Телефон вернулся, досланный из буфера звук двигает время.
    pulse.on_report("phone-1", connected=True, spooled=0, now=ts(23, 14, 52))
    pulse.on_audio(now=ts(23, 14, 31))
    snap = pulse.snapshot(private=False, now=ts(23, 14, 52, 5))
    assert snap.state == "ok"
    assert snap.last_audio_at == ts(23, 14, 31)
    intervals = pulse.intervals(date(2026, 11, 23), private=False, now=ts(23, 15))
    assert intervals == [
        {"state": "no_reports", "from": ts(23, 14, 32), "to": ts(23, 14, 52)}
    ]


def test_old_spooled_audio_does_not_rewind_last_audio():
    pulse = Pulse()
    pulse.on_audio(now=ts(23, 14, 30))
    pulse.on_audio(now=ts(23, 9, 0))
    assert pulse.last_audio_at == ts(23, 14, 30)


def test_a5_private_resets_countdown_and_silences():
    pulse = Pulse()
    reports(pulse, ts(23, 13, 50), ts(23, 14, 0))
    pulse.tick(private=True, now=ts(23, 14, 0, 10))
    snap = pulse.snapshot(private=True, now=ts(23, 14, 20))
    assert snap.state == "private"
    assert render_line(snap) == "Приват включён"
    assert pulse.take_alert(DEFAULT, private=True, now=ts(23, 14, 20)) is None
    # Сняли «Приват» в 14:20 — новые пять минут с этого момента.
    pulse.tick(private=False, now=ts(23, 14, 20))
    assert pulse.take_alert(DEFAULT, private=False, now=ts(23, 14, 24)) is None
    assert pulse.take_alert(DEFAULT, private=False, now=ts(23, 14, 25, 1)) is not None


def test_a5_night_break_alerts_at_08_35_not_before():
    pulse = Pulse()
    reports(pulse, ts(23, 22, 50), ts(23, 23, 0))
    pulse.tick(private=False, now=ts(24, 0, 0))
    assert pulse.take_alert(DEFAULT, private=False, now=ts(24, 3, 0)) is None
    assert pulse.take_alert(DEFAULT, private=False, now=ts(24, 8, 30)) is None
    assert pulse.take_alert(DEFAULT, private=False, now=ts(24, 8, 34)) is None
    assert pulse.take_alert(DEFAULT, private=False, now=ts(24, 8, 35)) is not None


def test_never_reported_is_not_an_alert():
    pulse = Pulse()
    assert pulse.snapshot(private=False, now=ts(23, 10)).state == "never"
    assert pulse.take_alert(DEFAULT, private=False, now=ts(23, 12)) is None


def test_pc_bridge_reports_are_ignored():
    pulse = Pulse()
    pulse.on_report("pendant-pc", connected=True, spooled=0, now=ts(23, 10))
    assert pulse.last_report_at is None


def test_pulse_survives_restart(tmp_path):
    pulse = Pulse(tmp_path)
    reports(pulse, ts(23, 14, 0), ts(23, 14, 32))
    pulse.on_audio(now=ts(23, 14, 30))
    pulse.on_report("phone-1", connected=True, spooled=0, now=ts(23, 14, 32, 30))
    pulse.tick(private=False, now=ts(23, 14, 40))
    pulse.take_alert(DEFAULT, private=False, now=ts(23, 14, 40))
    again = Pulse(tmp_path)
    assert again.last_report_at == ts(23, 14, 32, 30)
    assert again.last_audio_at == ts(23, 14, 30)
    # Уже отправленный сигнал после перезапуска не повторяется.
    assert again.take_alert(DEFAULT, private=False, now=ts(23, 14, 50)) is None
    states = [e["state"] for e in again.events()]
    assert states == ["ok", "no_reports"]


def test_prune_keeps_two_weeks_plus_boundary(tmp_path):
    pulse = Pulse(tmp_path)
    pulse.on_report("phone-1", connected=True, spooled=0, now=ts(1, 10))
    pulse.on_report("phone-1", connected=False, spooled=0, now=ts(2, 10))
    pulse.on_report("phone-1", connected=True, spooled=0, now=ts(20, 10))
    pulse.prune(now=ts(23, 10))
    assert [e["at"] for e in pulse.events()] == [ts(2, 10), ts(20, 10)]


def test_ok_line_text():
    pulse = Pulse()
    pulse.on_audio(now=ts(23, 14, 30))
    pulse.on_report("phone-1", connected=True, spooled=3, now=ts(23, 14, 32))
    line = render_line(pulse.snapshot(private=False, now=ts(23, 14, 32, 5)))
    assert line == (
        "Кулон подключён · отчёт телефона 14:32 · ждут отправки 3 фрагмента"
        " · последний звук на ПК в 14:30"
    )


# ---------- сторож с Telegram ----------


class FakeNotifier:
    enabled = True

    def __init__(self):
        self.sent: list[str] = []

    def send(self, text: str) -> bool:
        self.sent.append(text)
        return True


class FakeGate:
    def __init__(self, muted=False):
        self.muted = muted

    def state(self):
        return type("S", (), {"muted": self.muted})()


def test_watch_sends_neutral_text_only_with_own_chat(settings):
    settings.alert_telegram_chat_id = "1"
    settings.telegram_token = "x"
    save_alerts(settings.data_dir, {"telegram": True})
    pulse = Pulse(settings.data_dir)
    reports(pulse, ts(23, 14, 0), ts(23, 14, 32))
    notifier = FakeNotifier()
    watch = PulseWatch(pulse, FakeGate(), settings, notifier=notifier)
    assert watch.tick(now=ts(23, 14, 36)) is False
    assert watch.tick(now=ts(23, 14, 38)) is True
    assert watch.tick(now=ts(23, 14, 45)) is False
    assert notifier.sent == ["Проверьте запись УЗЛА. ПК не получает отчёты от телефона."]


def test_watch_is_silent_when_telegram_off_or_chat_missing(settings):
    pulse = Pulse(settings.data_dir)
    reports(pulse, ts(23, 14, 0), ts(23, 14, 32))
    notifier = FakeNotifier()
    PulseWatch(pulse, FakeGate(), settings, notifier=notifier).tick(now=ts(23, 15))
    settings.telegram_token = "x"
    save_alerts(settings.data_dir, {"telegram": True})
    PulseWatch(pulse, FakeGate(), settings, notifier=notifier).tick(now=ts(23, 15))
    assert notifier.sent == []  # нет отдельного личного чата — нет резерва


# ---------- API ----------


def test_device_status_returns_alerts_and_pulse_and_tracks_version(settings):
    with TestClient(create_app(settings)) as client:
        body = client.post("/device/status", json={"uid": "phone-1", "spooled": 2}).json()
        assert body["alerts"]["version"] == 1
        assert body["pulse"]["state"] == "ok"
        assert body["tails"] is not None  # прежний контракт на месте
        pulse = client.get("/ui/api/pulse").json()
        assert pulse["phone_alerts"]["current"] is False  # телефон версию не прислал

        changed = client.post("/ui/api/alerts", json={"threshold_min": 7}).json()
        assert changed["version"] == 2
        client.post("/device/status", json={"uid": "phone-1", "alerts_version": 2})
        pulse = client.get("/ui/api/pulse").json()
        assert pulse["phone_alerts"]["current"] is True
        assert pulse["phone_alerts"]["at"] is not None
        assert pulse["line"].startswith("Кулон подключён")


def test_alerts_api_rejects_bad_values_and_telegram_without_chat(settings):
    with TestClient(create_app(settings)) as client:
        assert client.post("/ui/api/alerts", json={"from": "25:00"}).status_code == 400
        response = client.post("/ui/api/alerts", json={"telegram": True})
        assert response.status_code == 409
        assert client.get("/ui/api/alerts").json()["telegram"] is False


def test_ingest_moves_last_audio_and_private_does_not(settings):
    pcm = b"\x00\x01" * 1600
    with TestClient(create_app(settings)) as client:
        assert client.post("/ingest?uid=phone-1", content=pcm).status_code == 202
        first = client.get("/ui/api/pulse").json()["last_audio_at"]
        assert first is not None
        client.post("/privacy/pause")
        muted = client.post("/ingest?uid=phone-1", content=pcm)
        assert muted.status_code == 204
        assert client.get("/ui/api/pulse").json()["last_audio_at"] == first
        assert client.get("/ui/api/pulse").json()["state"] == "private"
        client.post("/privacy/unmute")


def test_status_carries_pulse_line(settings):
    with TestClient(create_app(settings)) as client:
        body = client.get("/ui/api/status").json()
    assert body["pulse"]["state"] == "never"
    assert body["pulse"]["line"] == "Телефон ещё не выходил на связь"


def test_never_state_is_not_an_interval():
    pulse = Pulse()
    pulse.tick(private=False, now=ts(23, 11, 8))
    assert pulse.intervals(date(2026, 11, 23), private=False, now=ts(23, 12)) == []


def test_acceptance_defect_3_short_gap_stays_in_history_without_tick():
    pulse = Pulse()
    pulse.on_report("phone-1", connected=True, spooled=0, now=ts(23, 14, 0, 0))
    # Сторож не тикал; отчёт вернулся на 94-й секунде — видимый обрыв остаётся в ленте.
    pulse.on_report("phone-1", connected=True, spooled=0, now=ts(23, 14, 1, 34))
    intervals = pulse.intervals(date(2026, 11, 23), private=False, now=ts(23, 14, 5))
    assert intervals == [
        {"state": "no_reports", "from": ts(23, 14, 0, 0), "to": ts(23, 14, 1, 34)}
    ]


def test_acceptance_defect_2_last_audio_is_receipt_time(settings):
    import time as _time

    pcm = b"\x00\x01" * 1600
    old_capture_ms = int((_time.time() - 3600) * 1000)
    with TestClient(create_app(settings)) as client:
        before = _time.time()
        response = client.post(
            f"/ingest?uid=phone-1&spooled=true&device_time_ms={old_capture_ms}", content=pcm
        )
        assert response.status_code == 202
        got = client.get("/ui/api/pulse").json()["last_audio_at"]
    assert got >= before  # время приёма, а не записи часом раньше
