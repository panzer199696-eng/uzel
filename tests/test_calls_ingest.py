"""Приём звонка ``POST /ingest/call`` — контракт ядро ⇄ телефон v1, пункт 1.

Все коды ответа, повтор, приватность по времени начала звонка, предел размера,
авторизация. Имена и номера — выдуманные.
"""

from __future__ import annotations

import io
import wave
from datetime import datetime

import numpy as np
import pytest
from fastapi.testclient import TestClient
from uzel.app import create_app
from uzel.config import Settings
from uzel.storage import Storage

# Понедельник 16.11.2026, 13:07 по часам телефона.
CALL_START = datetime(2026, 11, 16, 13, 7)
CALL_START_MS = int(CALL_START.timestamp() * 1000)


def wav_bytes(seconds: float = 1.0, sample_rate: int = 16000) -> bytes:
    t = np.arange(int(seconds * sample_rate)) / sample_rate
    pcm = (0.3 * np.sin(2 * np.pi * 220.0 * t) * 32767).astype("<i2")
    buffer = io.BytesIO()
    with wave.open(buffer, "wb") as out:
        out.setnchannels(1)
        out.setsampwidth(2)
        out.setframerate(sample_rate)
        out.writeframes(pcm.tobytes())
    return buffer.getvalue()


def params(**extra) -> dict:
    base = {
        "uid": "phone-1",
        "call_id": "a1b2c3d4e5f6",
        "started_at_ms": CALL_START_MS,
        "ext": "wav",
    }
    base.update(extra)
    return {key: value for key, value in base.items() if value is not None}


@pytest.fixture
def client(settings):
    with TestClient(create_app(settings)) as client:
        yield client


def call_files(settings: Settings) -> list[str]:
    directory = settings.data_dir / "calls"
    return sorted(path.name for path in directory.glob("*")) if directory.exists() else []


def test_first_upload_is_queued_and_stored(settings, client):
    response = client.post(
        "/ingest/call",
        params=params(
            direction="in", number="+79990001122", name="Имя Контакта", duration_s=187
        ),
        content=wav_bytes(),
        headers={"Content-Type": "application/octet-stream"},
    )
    assert response.status_code == 202
    assert response.json() == {"call_id": "a1b2c3d4e5f6", "status": "queued"}
    assert call_files(settings) == ["a1b2c3d4e5f6.wav"]
    # Заголовки — только latin-1 (CLAUDE.md, грабли): кириллицы нет ни в одном.
    for key, value in response.headers.items():
        key.encode("latin-1")
        value.encode("latin-1")

    with Storage(settings.db_path) as store:
        row = store.get_call("a1b2c3d4e5f6")
        assert row["started_at"] == pytest.approx(CALL_START.timestamp())
        assert row["direction"] == "in"
        assert row["name"] == "Имя Контакта"
        assert row["number"] == "+79990001122"
        assert row["duration_s"] == 187
        assert row["status"] == "queued"
        assert store.person_name(row["person_id"]) == "Имя Контакта"


def test_repeat_is_safe_and_body_is_dropped(settings, client):
    first = client.post("/ingest/call", params=params(), content=wav_bytes())
    again = client.post("/ingest/call", params=params(), content=b"other bytes")
    assert first.status_code == 202
    assert again.status_code == 200
    assert again.json() == {"call_id": "a1b2c3d4e5f6", "status": "queued"}
    assert call_files(settings) == ["a1b2c3d4e5f6.wav"]
    assert (settings.data_dir / "calls" / "a1b2c3d4e5f6.wav").read_bytes() == wav_bytes()


def test_repeat_reports_current_status(settings, client):
    client.post("/ingest/call", params=params(), content=wav_bytes())
    with Storage(settings.db_path) as store:
        store.update_call("a1b2c3d4e5f6", status="analysed")
    again = client.post("/ingest/call", params=params(), content=wav_bytes())
    assert again.status_code == 200
    assert again.json()["status"] == "analysed"


def test_call_in_quiet_window_is_not_written(tmp_path):
    settings = Settings(
        data_dir=tmp_path / "data",
        vault_dir=tmp_path / "vault",
        quiet_windows=("13:00-14:00",),
    )
    with TestClient(create_app(settings)) as client:
        response = client.post("/ingest/call", params=params(), content=wav_bytes())
        # Звонок вне стоп-зоны принимается: решает время начала, а не приёма.
        outside = client.post(
            "/ingest/call",
            params=params(
                call_id="outside-zone-1",
                started_at_ms=int(datetime(2026, 11, 16, 15, 0).timestamp() * 1000),
            ),
            content=wav_bytes(),
        )
    assert response.status_code == 204
    assert response.headers["X-Uzel-Muted"] == "schedule"
    assert outside.status_code == 202
    assert call_files(settings) == ["outside-zone-1.wav"]
    with Storage(settings.db_path) as store:
        muted = store.get_call("a1b2c3d4e5f6")
        assert muted["status"] == "muted"
        assert muted["audio_path"] is None
        # Метаданные заглушённого звонка не храним: ни имени, ни номера.
        assert muted["name"] is None and muted["number"] is None


def test_paused_recording_mutes_calls(settings, client):
    client.post("/privacy/pause")
    response = client.post(
        "/ingest/call", params=params(name="Имя Контакта"), content=wav_bytes()
    )
    assert response.status_code == 204
    assert response.headers["X-Uzel-Muted"] == "paused"
    assert call_files(settings) == []
    with Storage(settings.db_path) as store:
        assert store.stats()["people"] == 0


@pytest.mark.parametrize(
    "bad",
    [
        {"uid": None},
        {"uid": ""},
        {"call_id": None},
        {"call_id": "short"},
        {"call_id": "has space 1234"},
        {"call_id": "x" * 65},
        {"started_at_ms": None},
        {"started_at_ms": "вчера"},
        {"ext": None},
        {"ext": "exe"},
        {"direction": "sideways"},
        {"duration_s": "долго"},
    ],
)
def test_bad_parameter_is_400(settings, client, bad):
    response = client.post("/ingest/call", params=params(**bad), content=wav_bytes())
    assert response.status_code == 400
    assert call_files(settings) == []


def test_empty_body_is_400(settings, client):
    response = client.post("/ingest/call", params=params(), content=b"")
    assert response.status_code == 400
    assert call_files(settings) == []


def test_too_big_is_413_and_leaves_nothing(tmp_path):
    settings = Settings(
        data_dir=tmp_path / "data", vault_dir=tmp_path / "vault", calls_max_bytes=1000
    )
    with TestClient(create_app(settings)) as client:
        response = client.post("/ingest/call", params=params(), content=b"\x01" * 2000)
    assert response.status_code == 413
    assert call_files(settings) == []
    with Storage(settings.db_path) as store:
        assert store.get_call("a1b2c3d4e5f6") is None


def test_default_size_limit_is_100_mb(settings):
    assert settings.calls_max_bytes == 100 * 1024 * 1024


def test_upper_case_extension_is_accepted(settings, client):
    response = client.post("/ingest/call", params=params(ext="MP3"), content=b"\x01" * 10)
    assert response.status_code == 202
    assert call_files(settings) == ["a1b2c3d4e5f6.mp3"]


def test_call_requires_token_like_everything_else(tmp_path):
    settings = Settings(
        data_dir=tmp_path / "data", vault_dir=tmp_path / "vault", api_token="s3cret-token"
    )
    with TestClient(create_app(settings)) as client:
        denied = client.post("/ingest/call", params=params(), content=wav_bytes())
        allowed = client.post(
            "/ingest/call", params=params(token="s3cret-token"), content=wav_bytes()
        )
        bearer = client.post(
            "/ingest/call",
            params=params(call_id="second-call-1"),
            content=wav_bytes(),
            headers={"Authorization": "Bearer s3cret-token"},
        )
    assert denied.status_code == 401
    assert allowed.status_code == 202
    assert bearer.status_code == 202
