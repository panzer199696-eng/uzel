"""Быстрый локальный путь русского языка, с возвратом к Whisper в том же вызове."""
from __future__ import annotations

import hashlib
import logging
import threading
import time
from pathlib import Path

import numpy as np

from .base import STTBackend, TranscriptionResult

log = logging.getLogger(__name__)
FILES = {
    "model.int8.onnx": "0f61ec8ca69517cb68e24531c5000053b80ab84cf7071cc294571edfae493462",
    "tokens.txt": "c6a37fab667d53c37e66835c90083808daa116c3993c5e93ce518b5a3896de6e",
}


def installed(root: Path | None) -> bool:
    return root is not None and all((root / "giga-v4" / f).is_file() for f in FILES)


def check_files(folder: Path) -> None:
    for name, digest in FILES.items():
        with (folder / name).open("rb") as stream:
            if hashlib.file_digest(stream, "sha256").hexdigest() != digest:
                raise ValueError(f"Ошибка проверки GigaAM v4 — {name}")


class HybridSTT(STTBackend):
    name = "local"
    is_cloud = False

    def __init__(self, root: Path, whisper: STTBackend):
        if whisper.is_cloud:
            raise ValueError("Резервная модель должна работать на этом ПК")
        self.root = Path(root)
        self.whisper = whisper
        self.engine = self.detector = None
        self.lock = threading.RLock()
        self.failed = self.detector_failed = False

    def available(self):
        return (not self.failed and installed(self.root)) or self.whisper.available()

    def unload(self):
        with self.lock:
            loaded = self.engine is not None or self.detector is not None
            self.engine = self.detector = None
            return self.whisper.unload() or loaded

    def _recognize(self, samples):
        import sherpa_onnx

        if self.engine is None:
            directory = self.root / "giga-v4"
            check_files(directory)
            self.engine = sherpa_onnx.OfflineRecognizer.from_nemo_ctc(
                model=str(directory / "model.int8.onnx"), tokens=str(directory / "tokens.txt"),
                num_threads=2, feature_dim=64, sample_rate=16000, provider="cpu",
            )
        stream = self.engine.create_stream()
        stream.accept_waveform(16000, np.ascontiguousarray(samples, dtype=np.float32))
        self.engine.decode_stream(stream)
        return stream.result.text

    def _detect(self, samples):
        # Если дополнительной малой модели нет, автоопределение остаётся за Whisper.
        folder = self.root / "small"
        if self.detector_failed or not (folder / "model.bin").is_file():
            return None, 0
        try:
            if self.detector is None:
                from faster_whisper import WhisperModel

                self.detector = WhisperModel(str(folder), device="cpu", compute_type="int8",
                                             cpu_threads=2, local_files_only=True)
            lang, prob, _ = self.detector.detect_language(audio=samples)
            return lang, prob
        except Exception as exc:
            self.detector_failed = True
            log.warning("Определение языка передано Whisper (%s)", type(exc).__name__)
            return None, 0

    def transcribe(self, samples, sample_rate, language):
        started = time.monotonic()
        if sample_rate == 16000 and 0 < len(samples) <= 30 * sample_rate and not self.failed:
            with self.lock:
                lang, prob = language, None
                if lang is None and len(samples) >= 4 * sample_rate:
                    lang, prob = self._detect(samples)
                if lang == "ru" and (prob is None or prob >= 0.9):
                    try:
                        text = self._recognize(samples).strip()
                        if text and any("а" <= c <= "я" or c == "ё" for c in text.lower()):
                            return TranscriptionResult(
                                text=text, language="ru", backend="giga-v4",
                                audio_seconds=len(samples) / sample_rate,
                                latency_s=time.monotonic() - started,
                                raw={"language_probability": prob, "model": "GigaAM-v4-CTC-E2E-int8"},
                            )
                    except Exception as exc:
                        self.failed = True
                        log.warning("GigaAM недоступна (%s), использую Whisper", type(exc).__name__)
        return self.whisper.transcribe(samples, sample_rate, language)
