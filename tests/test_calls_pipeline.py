"""Дорожка звонков в ночном батче: запись → 16 кГц → VAD → STT → один разговор → разбор.

ТЗ 2026-11-16, пакет Я, пункты 4 и 5. Запись звонка синтетическая (тон в wav и
настоящий mp3 16 кГц моно 24 кбит/с, как у системного диктофона), STT и LLM —
подменные: проверяется провод, а не модели. Имена и номера — выдуманные.
"""

from __future__ import annotations

import io
import json
from datetime import date, datetime

import av
import numpy as np
import pytest
from fastapi.testclient import TestClient
from test_calls_ingest import CALL_START, CALL_START_MS, wav_bytes
from test_worker import FakeStt, FakeVad, RepeatLlm, add_pending, make_worker, relaxed
from uzel.app import create_app
from uzel.calls import MAX_ATTEMPTS, decode_call_audio
from uzel.llm import LlmResult
from uzel.nlu import NluProcessor
from uzel.storage import Storage

CALL_TEXT = (
    "Добрый день, по объекту всё в силе. Я скину смету до пятницы. "
    "Хорошо, тогда я пришлю договор завтра утром."
)
CALL_PAYLOAD = {
    "summary": "Договорились о смете и договоре по объекту.",
    "commitments": [
        {
            "owner": "me",
            "text": "скинуть смету до пятницы",
            "quote": "Я скину смету до пятницы",
            "due": None,
        },
        {
            "owner": "them",
            "text": "прислать договор",
            "quote": "я пришлю договор завтра утром",
            "due": None,
        },
        {
            # Цитаты нет в расшифровке — обязательство выдумано и отбрасывается.
            "owner": "me",
            "text": "позвонить в банк насчёт кредита",
            "quote": "позвоню в банк насчёт кредита",
            "due": None,
        },
    ],
}
# Батч идёт после звонка: часы воркера — следующим утром.
AFTER = datetime(2026, 11, 17, 2, 0).timestamp()


def mp3_bytes(seconds: float = 3.0) -> bytes:
    """Настоящий mp3 как у диктофона: 16 кГц, моно, 24 кбит/с."""
    sample_rate = 16000
    t = np.arange(int(seconds * sample_rate)) / sample_rate
    pcm = (0.3 * np.sin(2 * np.pi * 220.0 * t) * 32767).astype(np.int16)
    buffer = io.BytesIO()
    with av.open(buffer, "w", format="mp3") as container:
        stream = container.add_stream("libmp3lame", rate=sample_rate)
        stream.layout = "mono"
        stream.bit_rate = 24_000
        frame = av.AudioFrame.from_ndarray(pcm.reshape(1, -1), format="s16", layout="mono")
        frame.sample_rate = sample_rate
        for packet in stream.encode(frame):
            container.mux(packet)
        for packet in stream.encode(None):
            container.mux(packet)
    return buffer.getvalue()


def upload(settings, *, call_id="a1b2c3d4e5f6", body=None, ext="wav", **extra) -> None:
    query = {
        "uid": "phone-1",
        "call_id": call_id,
        "started_at_ms": CALL_START_MS,
        "ext": ext,
        **extra,
    }
    with TestClient(create_app(settings)) as client:
        response = client.post(
            "/ingest/call", params=query, content=body if body is not None else wav_bytes(3.0)
        )
    assert response.status_code == 202, response.text


def call_worker(settings, *, stt=None, llm=None, vad=None):
    return make_worker(
        relaxed(settings),
        stt=stt or FakeStt(text=CALL_TEXT),
        llm=llm or RepeatLlm(CALL_PAYLOAD),
        vad=vad,
        clock=lambda: AFTER,
    )


# ---------- декодер ----------


def test_decode_wav_and_mp3_to_16k_mono(tmp_path):
    wav = tmp_path / "a.wav"
    wav.write_bytes(wav_bytes(2.0, sample_rate=44100))
    mp3 = tmp_path / "b.mp3"
    mp3.write_bytes(mp3_bytes(3.0))

    samples = decode_call_audio(wav, 16000)
    assert samples.dtype == np.float32
    assert len(samples) / 16000 == pytest.approx(2.0, abs=0.05)
    assert 0.1 < float(np.abs(samples).max()) <= 1.0

    samples = decode_call_audio(mp3, 16000)
    # mp3 добавляет задержку кодера — допуск в десятую секунды.
    assert len(samples) / 16000 == pytest.approx(3.0, abs=0.1)


def test_decode_garbage_raises_value_error(tmp_path):
    junk = tmp_path / "junk.mp3"
    junk.write_bytes(b"not an audio file at all" * 10)
    with pytest.raises(ValueError):
        decode_call_audio(junk, 16000)


# ---------- один звонок → один разговор с человеком → хвосты new ----------


def test_call_becomes_one_conversation_with_person_and_new_tails(settings):
    upload(
        settings,
        name="Имя Контакта",
        number="+79990001122",
        direction="in",
        duration_s=3,
    )
    with call_worker(settings) as worker:
        stats = worker.run_batch(close_after_s=0)

    assert stats.calls_transcribed == 1
    assert stats.calls_analysed == 1
    with Storage(settings.db_path) as store:
        call = store.get_call("a1b2c3d4e5f6")
        assert call["status"] == "analysed"
        assert call["analysed_at"] == AFTER
        assert call["transcribed_at"] is not None

        conversation = store.get_conversation(call["conversation_id"])
        assert conversation["source"] == "call"
        assert conversation["external_id"] == "call:a1b2c3d4e5f6"
        assert conversation["started_at"] == pytest.approx(CALL_START.timestamp())
        # Конец — по длине записи (3 с), а не по последней реплике.
        assert conversation["ended_at"] == pytest.approx(CALL_START.timestamp() + 3.0, abs=0.05)
        assert conversation["speech_seconds"] > 0
        assert conversation["status"] == "closed"
        assert conversation["summary"] == CALL_PAYLOAD["summary"]
        assert store.person_name(conversation["person_id"]) == "Имя Контакта"

        tasks = store.tasks_of(conversation["id"])
        assert [(t["owner"], t["text"]) for t in tasks] == [
            ("me", "скинуть смету до пятницы"),
            ("them", "прислать договор"),
        ]
        assert {t["status"] for t in tasks} == {"new"}
        assert {t["source"] for t in tasks} == {"call"}
        # Срок считает код по словам цитаты: «до пятницы» от понедельника 16.11.
        assert tasks[0]["due"] == "2026-11-20"
        # «завтра» от дня звонка, а не от дня батча.
        assert tasks[1]["due"] == "2026-11-17"


def test_real_mp3_goes_through_the_track(settings):
    upload(settings, body=mp3_bytes(3.0), ext="mp3", name="Имя Контакта")
    with call_worker(settings) as worker:
        worker.run_batch(close_after_s=0)
    with Storage(settings.db_path) as store:
        assert store.get_call("a1b2c3d4e5f6")["status"] == "analysed"


def test_call_is_not_glued_to_pendant_conversation(settings):
    """Кулон слышит владельца во время звонка: разговоры всё равно раздельные."""
    upload(settings, name="Имя Контакта")
    with Storage(settings.db_path) as store:
        pendant = add_pending(settings, store, started_at=CALL_START.timestamp() + 1.0)
    with call_worker(settings) as worker:
        stats = worker.run_batch(close_after_s=0)

    assert stats.conversations == 1  # из кулона собран один разговор
    with Storage(settings.db_path) as store:
        call_cid = store.get_call("a1b2c3d4e5f6")["conversation_id"]
        pendant_cid = store.get_utterance(pendant).conversation_id
        assert pendant_cid is not None and pendant_cid != call_cid
        assert store.get_conversation(pendant_cid)["source"] == "pendant"
        call_utterances = store.utterances_of(call_cid)
        assert call_utterances and all(u.uid == "phone-1" for u in call_utterances)
        assert pendant not in [u.id for u in call_utterances]


def test_second_call_of_same_person_does_not_duplicate_person(settings):
    upload(settings, name="Имя Контакта", number="+79990001122")
    upload(settings, call_id="second-call-01", number="8 999 000 11 22")
    with call_worker(settings) as worker:
        worker.run_batch(close_after_s=0)
    with Storage(settings.db_path) as store:
        assert store.stats()["people"] == 1
        first = store.get_conversation(store.get_call("a1b2c3d4e5f6")["conversation_id"])
        second = store.get_conversation(store.get_call("second-call-01")["conversation_id"])
        assert first["person_id"] == second["person_id"]


def test_call_without_speech_is_empty(settings):
    upload(settings)
    with call_worker(settings, vad=FakeVad(prob=0.0)) as worker:
        stats = worker.run_batch(close_after_s=0)
    assert stats.calls_empty == 1
    with Storage(settings.db_path) as store:
        call = store.get_call("a1b2c3d4e5f6")
        assert call["status"] == "empty"
        assert call["conversation_id"] is None


def test_too_short_call_is_empty_without_llm(settings):
    upload(settings)
    llm = RepeatLlm(CALL_PAYLOAD)
    with call_worker(settings, stt=FakeStt(text="Алло"), llm=llm) as worker:
        worker.run_batch(close_after_s=0)
    assert llm.calls == 0
    with Storage(settings.db_path) as store:
        call = store.get_call("a1b2c3d4e5f6")
        assert call["status"] == "empty"
        assert store.tasks_of(call["conversation_id"]) == []


def test_broken_record_fails_at_most_three_times(settings):
    upload(settings, body=b"definitely not audio" * 50)
    for _ in range(MAX_ATTEMPTS + 1):
        with call_worker(settings) as worker:
            worker.run_batch(close_after_s=0)
    with Storage(settings.db_path) as store:
        call = store.get_call("a1b2c3d4e5f6")
        assert call["status"] == "failed"
        assert call["attempts"] == MAX_ATTEMPTS
        assert call["error"]


def test_analysis_failure_is_retried_without_new_transcription(settings):
    upload(settings, name="Имя Контакта")
    broken = RepeatLlm({"nothing": "useful"})
    with call_worker(settings, llm=broken) as worker:
        worker.run_batch(close_after_s=0)
    with Storage(settings.db_path) as store:
        call = store.get_call("a1b2c3d4e5f6")
        assert call["status"] == "failed" and call["attempts"] == 1
        assert call["transcribed_at"] is not None
        # Разбор кулона чужой разговор-звонок не подбирает: он ждёт своего промпта.
        assert store.get_conversation(call["conversation_id"])["status"] == "open"

    stt = FakeStt(text=CALL_TEXT)
    with call_worker(settings, stt=stt) as worker:
        worker.run_batch(close_after_s=0)
    assert stt.calls == []  # расшифровка не повторялась
    with Storage(settings.db_path) as store:
        call = store.get_call("a1b2c3d4e5f6")
        assert call["status"] == "analysed"
        assert len(store.tasks_of(call["conversation_id"])) == 2


class EventStt(FakeStt):
    def __init__(self, events: list[str]):
        super().__init__(text=CALL_TEXT)
        self.events = events

    def transcribe(self, samples, sample_rate, *, language, allow_cloud):
        self.events.append("stt")
        return super().transcribe(
            samples, sample_rate, language=language, allow_cloud=allow_cloud
        )

    def unload(self):
        self.events.append("stt-unload")
        return ["whisper"]


class EventLlm:
    """Роутер разбора без модели: пишет порядок вызовов."""

    def __init__(self, events: list[str]):
        self.events = events

    def complete(self, messages, **kwargs) -> LlmResult:
        self.events.append("llm")
        return LlmResult(
            text=json.dumps(CALL_PAYLOAD), backend="fake", model="fake", latency_s=0.0
        )

    def unload(self):
        self.events.append("llm-unload")
        return ["qwen"]


def test_two_vram_phases_all_transcription_before_any_analysis(settings):
    upload(settings, name="Имя Контакта")
    upload(settings, call_id="second-call-01", name="Другое Имя")
    events: list[str] = []
    with make_worker(
        relaxed(settings),
        stt=EventStt(events),
        llm=EventLlm(events),
        clock=lambda: AFTER,
    ) as worker:
        worker.run_batch(close_after_s=0)
    assert "llm" in events
    first_llm = events.index("llm")
    assert "stt" not in events[first_llm:]
    assert events.index("stt-unload") < first_llm
    assert events[-1] == "llm-unload"


def test_call_prompt_names_the_person_and_day():
    seen: list[list[dict]] = []

    class Router:
        def complete(self, messages, **kwargs):
            seen.append(list(messages))
            return LlmResult(
                text=json.dumps(CALL_PAYLOAD), backend="fake", model="fake", latency_s=0.0
            )

    result = NluProcessor(Router()).analyse_call(
        f"[13:07] {CALL_TEXT}", person="Имя Контакта", day=date(2026, 11, 16)
    )
    system = seen[0][0]["content"]
    assert "Имя Контакта" in system
    assert "2026-11-16" in system
    assert result.summary == CALL_PAYLOAD["summary"]
    assert [c.owner for c in result.commitments] == ["me", "them"]
