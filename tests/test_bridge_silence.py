"""Сторож связи с телефоном — ТЗ 2026-11-16, пакет Я, пункт 10.

ColorOS остановила мост, четыре дня никто не заметил: ядро знало, но молчало,
а после перезапуска и вовсе забывало, что мост был. Ночь 23:00–08:00 в счёт
молчания не идёт.
"""

from __future__ import annotations

from datetime import datetime

import pytest
from fastapi.testclient import TestClient
from uzel import doctor
from uzel.app import create_app
from uzel.device import DeviceReport, DeviceStatus, awake_seconds, device_state_path


def ts(day: int, hour: int, minute: int = 0) -> float:
    return datetime(2026, 11, day, hour, minute).timestamp()


# ---------- счёт молчания без ночи ----------


@pytest.mark.parametrize(
    "start, end, hours",
    [
        (ts(16, 10), ts(16, 14), 4.0),
        (ts(16, 22), ts(17, 9), 2.0),  # 22–23 и 08–09
        (ts(16, 23, 30), ts(17, 7, 59), 0.0),
        (ts(16, 7), ts(16, 9), 1.0),
        (ts(16, 12), ts(18, 12), 30.0),  # двое суток по 15 ч бодрствования
        (ts(16, 14), ts(16, 10), 0.0),  # конец раньше начала
    ],
)
def test_awake_seconds_skip_night(start, end, hours):
    assert awake_seconds(start, end) == pytest.approx(hours * 3600)


# ---------- память о мосте переживает перезапуск ----------


def test_last_report_survives_restart(tmp_path):
    path = device_state_path(tmp_path)
    first = DeviceStatus(path)
    first.update(DeviceReport(uid="phone-1", battery_percent=55, reported_at=ts(16, 10)))

    restarted = DeviceStatus(path)
    state = restarted.as_dict(now=ts(16, 14))
    assert state["known"] is True
    assert state["uid"] == "phone-1"
    assert state["battery_percent"] == 55
    assert state["stale"] is True  # старый отчёт не выдаётся за свежий
    assert state["reason"] == "мост молчит"


def test_without_path_status_lives_in_memory_only(tmp_path):
    status = DeviceStatus()
    status.update(DeviceReport(uid="phone-1", reported_at=ts(16, 10)))
    assert not list(tmp_path.iterdir())
    assert DeviceStatus().as_dict()["known"] is False


def test_broken_state_file_is_ignored(tmp_path):
    path = device_state_path(tmp_path)
    path.parent.mkdir(parents=True)
    path.write_text("{не json", encoding="utf-8")
    assert DeviceStatus(path).as_dict()["known"] is False


# ---------- решение «пора бить тревогу» ----------


def phone_seen_at(tmp_path, moment: float, uid: str = "phone-1") -> DeviceStatus:
    status = DeviceStatus(device_state_path(tmp_path))
    status.update(DeviceReport(uid=uid, reported_at=moment))
    return status


def test_silence_over_threshold_is_alert(tmp_path):
    alert = phone_seen_at(tmp_path, ts(16, 10)).silence(now=ts(16, 14), alert_h=3.0)
    assert alert is not None
    assert alert["uid"] == "phone-1"
    assert alert["last_seen"] == pytest.approx(ts(16, 10))
    assert alert["silent_h"] == pytest.approx(4.0)


def test_night_does_not_count(tmp_path):
    status = phone_seen_at(tmp_path, ts(16, 22, 30))
    assert status.silence(now=ts(17, 9, 0), alert_h=3.0) is None  # 1,5 ч бодрствования
    assert status.silence(now=ts(17, 11, 0), alert_h=3.0) is not None


def test_never_seen_bridge_is_not_alert(tmp_path):
    assert DeviceStatus(device_state_path(tmp_path)).silence(now=ts(16, 14)) is None


def test_fresh_report_clears_alert(tmp_path):
    status = phone_seen_at(tmp_path, ts(16, 8))
    assert status.silence(now=ts(16, 14), alert_h=3.0) is not None
    status.update(DeviceReport(uid="phone-1", reported_at=ts(16, 13, 59)))
    assert status.silence(now=ts(16, 14), alert_h=3.0) is None


def test_pc_bridge_does_not_mask_silent_phone(tmp_path):
    status = phone_seen_at(tmp_path, ts(16, 8))
    status.update(DeviceReport(uid="pendant-pc", reported_at=ts(16, 13, 59)))
    alert = status.silence(now=ts(16, 14), alert_h=3.0)
    assert alert is not None and alert["uid"] == "phone-1"


def test_pc_bridge_alone_is_not_watched(tmp_path):
    status = phone_seen_at(tmp_path, ts(16, 8), uid="pendant-pc")
    assert status.silence(now=ts(16, 14), alert_h=3.0) is None


# ---------- doctor, /ui/api/status ----------


def test_doctor_warns_about_silent_phone(settings):
    phone_seen_at(settings.data_dir, ts(16, 9))
    check = doctor.check_bridge(settings, now=ts(16, 14))
    assert check.status == doctor.WARN
    assert check.code == "bridge"
    assert check.hint
    assert check.title != "doctor.bridge.title"


def test_doctor_is_calm_when_phone_reports(settings):
    phone_seen_at(settings.data_dir, ts(16, 13, 50))
    assert doctor.check_bridge(settings, now=ts(16, 14)).status == doctor.OK
    assert doctor.check_bridge.__name__ in [check.__name__ for check in doctor.CHECKS]


def test_doctor_is_calm_when_phone_never_connected(settings):
    assert doctor.check_bridge(settings, now=ts(16, 14)).status == doctor.OK


def test_ui_status_reports_silence_after_core_restart(settings):
    phone_seen_at(settings.data_dir, datetime.now().timestamp() - 30 * 3600)
    with TestClient(create_app(settings)) as client:
        body = client.get("/ui/api/status").json()
    assert body["device"]["known"] is True
    assert body["bridge_alert"]["uid"] == "phone-1"


def test_ui_status_has_no_alert_for_live_phone(settings):
    with TestClient(create_app(settings)) as client:
        client.post("/device/status", json={"uid": "phone-1"})
        body = client.get("/ui/api/status").json()
    assert body["bridge_alert"] is None
    assert device_state_path(settings.data_dir).exists()


def test_alert_threshold_is_a_setting(settings):
    assert settings.bridge_silence_alert_h == 3.0


# ---------- 1.2.0: трей больше не шлёт «телефон молчит» ----------


def test_tray_no_longer_notifies_about_silent_phone():
    from uzel import tray_extras

    assert not hasattr(tray_extras, "BridgeSilenceNotice")
