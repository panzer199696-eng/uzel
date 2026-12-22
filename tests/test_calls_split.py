"""Предел длины реплики звонка (``calls_max_utterance_s``).

Находка на настоящих записях: звонок 628 с без пауз после ``merge_utterances``
стал одной репликой 618 с — один кусок в whisper, сбой повторяет весь звонок,
в расшифровке одна строка без времени. Длинная реплика режется по самой
длинной паузе между сегментами VAD у границы; пауз нет — жёстко по границе.
Только дорожка звонков. Записи синтетические.
"""

from __future__ import annotations

import pytest
from test_calls_ingest import CALL_START
from test_calls_pipeline import CALL_PAYLOAD, CALL_TEXT, call_worker, upload, wav_bytes
from test_worker import FakeStt
from uzel.calls import split_long_utterances
from uzel.segments import Utterance, merge_utterances
from uzel.storage import Storage
from uzel.stt.base import TranscriptionError
from uzel.vad import SpeechSegment


def assert_tiles(pieces: list[Utterance], start: float, end: float, max_s: float) -> None:
    """Куски покрывают [start, end] целиком: без дыр, без перекрытий, не длиннее предела."""
    assert pieces[0].start == pytest.approx(start)
    assert pieces[-1].end == pytest.approx(end)
    for left, right in zip(pieces, pieces[1:]):
        assert left.end == pytest.approx(right.start)
    for piece in pieces:
        assert 0 < piece.end - piece.start <= max_s + 1e-9


def test_default_limit_is_60_seconds(settings):
    assert settings.calls_max_utterance_s == 60.0


def test_continuous_speech_is_cut_hard_at_the_limit():
    speech = merge_utterances([SpeechSegment(0.0, 200.0)], gap_ms=1500)
    pieces = split_long_utterances(speech, 60.0)
    assert len(pieces) >= 4
    assert_tiles(pieces, 0.0, 200.0, 60.0)
    assert [round(p.start, 6) for p in pieces] == [0.0, 60.0, 120.0, 180.0]
    # Чистая речь куска — по сегментам VAD внутри него.
    assert sum(p.speech_duration for p in pieces) == pytest.approx(200.0)


SEGMENTS = [
    SpeechSegment(0.0, 20.0),
    SpeechSegment(20.3, 40.0),  # пауза 0,3
    SpeechSegment(41.2, 55.0),  # пауза 1,2 — самая длинная во второй половине окна
    SpeechSegment(55.4, 75.0),  # пауза 0,4
    SpeechSegment(76.0, 95.0),  # пауза 1,0
    SpeechSegment(95.2, 130.0),  # пауза 0,2
]


def inside_speech(moment: float) -> bool:
    return any(seg.start < moment < seg.end for seg in SEGMENTS)


def test_natural_pauses_are_used_instead_of_cutting_speech():
    merged = merge_utterances(SEGMENTS, gap_ms=1500)
    assert len(merged) == 1  # паузы короче порога слияния — одна реплика
    pieces = split_long_utterances(merged, 60.0)
    assert_tiles(pieces, 0.0, 130.0, 60.0)
    cuts = [piece.end for piece in pieces[:-1]]
    assert cuts == pytest.approx([40.6, 75.5])  # середины пауз 1,2 и 1,0 с
    assert not any(inside_speech(cut) for cut in cuts)


def test_short_utterances_are_untouched():
    merged = merge_utterances([SpeechSegment(0.0, 10.0), SpeechSegment(30.0, 50.0)], 1500)
    assert split_long_utterances(merged, 60.0) == merged


def test_zero_limit_disables_cutting():
    merged = merge_utterances([SpeechSegment(0.0, 200.0)], gap_ms=1500)
    assert split_long_utterances(merged, 0) == merged


def test_cutting_is_deterministic():
    first = split_long_utterances(merge_utterances(SEGMENTS, 1500), 60.0)
    second = split_long_utterances(merge_utterances(SEGMENTS, 1500), 60.0)
    assert [(p.start, p.end) for p in first] == [(p.start, p.end) for p in second]


# ---------- в дорожке звонка ----------


def call_utterances(settings) -> list:
    with Storage(settings.db_path) as store:
        call = store.get_call("a1b2c3d4e5f6")
        return store.utterances_of(call["conversation_id"], include_rejected=True)


def test_long_call_becomes_several_utterances_covering_the_call(settings):
    upload(settings, body=wav_bytes(200.0), name="Имя Контакта")
    with call_worker(settings) as worker:
        worker.run_batch(close_after_s=0)
    rows = call_utterances(settings)
    assert len(rows) >= 4
    begin = CALL_START.timestamp()
    pieces = [Utterance(r.started_at - begin, r.ended_at - begin) for r in rows]
    assert_tiles(pieces, pieces[0].start, pieces[-1].end, 60.0)
    assert pieces[0].start == pytest.approx(0.0, abs=0.5)
    assert pieces[-1].end == pytest.approx(200.0, abs=0.5)
    with Storage(settings.db_path) as store:
        assert store.get_call("a1b2c3d4e5f6")["status"] == "analysed"


class FlakyStt(FakeStt):
    """Третий кусок падает — первый прогон звонка не доходит до конца."""

    def __init__(self):
        super().__init__(text=CALL_TEXT)
        self.count = 0

    def transcribe(self, samples, sample_rate, *, language, allow_cloud):
        self.count += 1
        if self.count == 3:
            raise TranscriptionError("сбой на третьем куске")
        return super().transcribe(
            samples, sample_rate, language=language, allow_cloud=allow_cloud
        )


def test_retry_after_failure_keeps_ids_and_adds_no_duplicates(settings):
    upload(settings, body=wav_bytes(200.0), name="Имя Контакта")
    with call_worker(settings, stt=FlakyStt()) as worker:
        worker.run_batch(close_after_s=0)
    first = call_utterances(settings)
    with Storage(settings.db_path) as store:
        assert store.get_call("a1b2c3d4e5f6")["status"] == "failed"

    stt = FakeStt(text=CALL_TEXT)
    with call_worker(settings, stt=stt) as worker:
        worker.run_batch(close_after_s=0)
    second = call_utterances(settings)

    assert [r.id for r in second] == [r.id for r in first]
    assert [r.external_id for r in second] == [
        f"call:a1b2c3d4e5f6:{n}" for n in range(len(second))
    ]
    assert len(stt.calls) == 1  # повторно расшифрован только упавший кусок
    assert all(r.status == "transcribed" for r in second)
    with Storage(settings.db_path) as store:
        call = store.get_call("a1b2c3d4e5f6")
        assert call["status"] == "analysed"
        assert len(store.tasks_of(call["conversation_id"])) == len(CALL_PAYLOAD["commitments"]) - 1
