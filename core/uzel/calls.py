"""Звонки с телефона (1.1.0): приём записи, имена файлов, декодер, импорт папки.

Контракт ядро ⇄ телефон v1 — ``specs/tz-2026-11-16-звонки-и-хвосты.md``. Здесь
то, что общее у ``POST /ingest/call`` и ``uzel calls import``: проверка
параметров, решение приватности по времени **начала** звонка, укладка файла в
``<data>/calls/`` и строка в таблице ``calls``. Расшифровка и разбор — в
воркере (``Worker._transcribe_calls`` / ``_analyse_calls``).

Импорт модуля не тянет PyAV: декодер грузится при первом звонке.
"""

from __future__ import annotations

import hashlib
import logging
import math
import os
import re
import shutil
import uuid
from collections.abc import Mapping
from dataclasses import dataclass
from datetime import date, datetime
from pathlib import Path

import numpy as np

log = logging.getLogger(__name__)

CALL_ID_RE = re.compile(r"[A-Za-z0-9_-]{8,64}")
CALL_EXTS = ("mp3", "m4a", "aac", "amr", "wav", "ogg", "opus")
DIRECTIONS = ("in", "out", "unknown")
# Упавший звонок повторяется следующими батчами, но не больше стольких раз.
MAX_ATTEMPTS = 3
# Имя файла системного диктофона: <метка>-<ггММддЧЧмм>.<ext>, время — начало звонка.
_RECORDING = re.compile(r"^(?P<label>.+)-(?P<stamp>\d{10})\.(?P<ext>[A-Za-z0-9]+)$")
# Метка-номер: «+79990001122», «+7999000-11-22», «8 (999) 000-11-22».
_PHONE_LABEL = re.compile(r"^\+?[\d\s()\-]+$")
# Имя и номер длиннее этого — не из журнала вызовов, а мусор.
_TEXT_LIMIT = 200


class CallParamError(ValueError):
    """Параметр приёма не по контракту. ``name`` — какой именно (для ответа 400)."""

    def __init__(self, name: str) -> None:
        super().__init__(name)
        self.name = name


class UndecodableCall(ValueError):
    """Запись не декодируется: битый файл или чужой формат. Повтор — до MAX_ATTEMPTS."""


class CallDecoderUnavailable(RuntimeError):
    """PyAV нет в окружении — сломаны пути, а не запись: попытку не засчитываем."""


@dataclass(frozen=True)
class CallMeta:
    """Метаданные звонка из контракта."""

    call_id: str
    uid: str
    started_at: float
    ext: str
    duration_s: float | None = None
    direction: str = "unknown"
    number: str | None = None
    name: str | None = None


@dataclass(frozen=True)
class RecordingName:
    """Разобранное имя файла записи."""

    label: str
    name: str | None
    number: str | None
    started_at: float
    ext: str


@dataclass
class ImportStats:
    queued: int = 0
    duplicates: int = 0
    muted: int = 0
    older: int = 0  # раньше --since
    skipped: int = 0  # имя не разобрать, пустой или слишком большой файл


# ---------------------------------------------------------------- параметры


def _text(value: str | None) -> str | None:
    text = (value or "").strip()
    return text[:_TEXT_LIMIT] if text else None


def parse_call_params(query: Mapping[str, str]) -> CallMeta:
    """Параметры ``POST /ingest/call`` → ``CallMeta``. Не по контракту — ``CallParamError``."""
    uid = (query.get("uid") or "").strip()
    if not uid:
        raise CallParamError("uid")

    call_id = query.get("call_id") or ""
    if not CALL_ID_RE.fullmatch(call_id):
        raise CallParamError("call_id")

    try:
        started_ms = int(query.get("started_at_ms") or "")
    except ValueError as exc:
        raise CallParamError("started_at_ms") from exc
    if started_ms <= 0:
        raise CallParamError("started_at_ms")

    ext = (query.get("ext") or "").strip().lower()
    if ext not in CALL_EXTS:
        raise CallParamError("ext")

    duration_s = None
    raw_duration = query.get("duration_s")
    if raw_duration not in (None, ""):
        try:
            duration_s = float(raw_duration)
        except ValueError as exc:
            raise CallParamError("duration_s") from exc
        if not math.isfinite(duration_s) or duration_s < 0:
            raise CallParamError("duration_s")

    direction = (query.get("direction") or "unknown").strip().lower()
    if direction not in DIRECTIONS:
        raise CallParamError("direction")

    return CallMeta(
        call_id=call_id,
        uid=uid[:_TEXT_LIMIT],
        started_at=started_ms / 1000.0,
        ext=ext,
        duration_s=duration_s,
        direction=direction,
        number=_text(query.get("number")),
        name=_text(query.get("name")),
    )


# ---------------------------------------------------------- имена файлов


def call_id_for(file_name: str, size: int) -> str:
    """Тот же ``call_id``, что считает телефон: SHA-1 от «имя файла|размер», 20 hex.

    Совпадение формулы делает безопасным импорт папки и синхронизацию с
    телефона одних и тех же записей: дубля не будет.
    """
    return hashlib.sha1(f"{file_name}|{size}".encode()).hexdigest()[:20]


def split_label(label: str) -> tuple[str | None, str | None]:
    """Метка из имени файла → (имя, номер): диктофон пишет либо то, либо другое."""
    label = label.strip()
    if _PHONE_LABEL.match(label) and sum(ch.isdigit() for ch in label) >= 3:
        return None, label
    return label, None


def parse_recording_name(file_name: str) -> RecordingName | None:
    """``Имя Фамилия-2611161307.mp3`` → метка, имя/номер, начало, расширение.

    Время в имени — по часам телефона, местное. Не разобралось — ``None``.
    """
    match = _RECORDING.match(file_name)
    if match is None:
        return None
    ext = match["ext"].lower()
    label = match["label"].strip()
    if ext not in CALL_EXTS or not label:
        return None
    try:
        moment = datetime.strptime(match["stamp"], "%y%m%d%H%M")
    except ValueError:
        return None
    name, number = split_label(label)
    return RecordingName(
        label=label, name=name, number=number, started_at=moment.timestamp(), ext=ext
    )


# ---------------------------------------------------- нарезка длинных реплик


def split_long_utterances(utterances: list, max_s: float) -> list:
    """Реплики звонка длиннее ``max_s`` — на куски не длиннее предела.

    Звонок без пауз (628 с на настоящей записи) после слияния становится одной
    репликой: один кусок в whisper, сбой повторяет весь звонок. Режем по самой
    длинной паузе между сегментами VAD во второй половине окна (при равенстве —
    ближе к границе), в её середине: куски стыкуются без дыр и перекрытий.
    Пауз в окне нет — жёстко по границе. Нарезка детерминирована: тот же звук
    даёт те же куски, и внешние id реплик ``call:<id>:<N>`` при повторе те же.
    ``max_s`` ≤ 0 — не резать.
    """
    if max_s <= 0:
        return list(utterances)
    result = []
    for utterance in utterances:
        result.extend(_split_one(utterance, max_s))
    return result


def _split_one(utterance, max_s: float) -> list:
    from .segments import Utterance

    parts = sorted(utterance.parts, key=lambda part: (part.start, part.end))
    gaps = [(a.end, b.start) for a, b in zip(parts, parts[1:]) if b.start > a.end]
    pieces = []
    start = utterance.start
    while utterance.end - start > max_s:
        limit = start + max_s
        cut = _best_pause(gaps, start, limit, max_s)
        if cut is None:
            cut = limit
        pieces.append(Utterance(start, cut, _clip(parts, start, cut)))
        start = cut
    pieces.append(Utterance(start, utterance.end, _clip(parts, start, utterance.end)))
    return pieces


def _best_pause(gaps, start: float, limit: float, max_s: float) -> float | None:
    """Середина лучшей паузы строго внутри окна ``(start, limit)`` или ``None``."""
    inside = [(a, b) for a, b in gaps if start < (a + b) / 2 < limit]
    if not inside:
        return None
    # Вторая половина окна — чтобы не отрезать огрызок в пару секунд.
    late = [gap for gap in inside if (gap[0] + gap[1]) / 2 >= start + max_s / 2]
    a, b = max(late or inside, key=lambda gap: (gap[1] - gap[0], gap[0] + gap[1]))
    return (a + b) / 2


def _clip(parts, lo: float, hi: float) -> list:
    """Сегменты речи, обрезанные по куску ``[lo, hi]`` — для чистой длины речи."""
    from .vad import SpeechSegment

    return [
        SpeechSegment(max(part.start, lo), min(part.end, hi))
        for part in parts
        if part.end > lo and part.start < hi
    ]


# ------------------------------------------------------------------ декодер


def decode_call_audio(path: Path | str, sample_rate: int = 16000) -> np.ndarray:
    """Запись любого контейнера (mp3, m4a, amr, ogg, wav…) → float32 моно ``sample_rate``.

    Пересчёт частоты обязателен при любом входе: libopus, например, всегда
    отдаёт 48 кГц (CLAUDE.md, грабли) — без ресемплера длительность поплыла бы.
    """
    try:
        import av
    except ImportError as exc:  # сломано окружение, а не запись
        raise CallDecoderUnavailable(f"PyAV недоступен: {exc}") from exc

    parts: list[np.ndarray] = []
    try:
        with av.open(str(path)) as container:
            stream = next((s for s in container.streams if s.type == "audio"), None)
            if stream is None:
                raise UndecodableCall("в файле нет звуковой дорожки")
            resampler = av.AudioResampler(format="s16", layout="mono", rate=sample_rate)
            for frame in container.decode(stream):
                for out in resampler.resample(frame):
                    parts.append(out.to_ndarray().reshape(-1))
            for out in resampler.resample(None):
                parts.append(out.to_ndarray().reshape(-1))
    except UndecodableCall:
        raise
    except (av.error.FFmpegError, OSError, ValueError) as exc:
        raise UndecodableCall(f"запись не декодируется: {exc}") from exc

    nonempty = [part for part in parts if part.size]
    if not nonempty:
        raise UndecodableCall("в записи нет ни одного сэмпла")
    return np.concatenate(nonempty).astype(np.float32) / 32768.0


# ------------------------------------------------------------------ приём


def call_path(settings, call_id: str, ext: str) -> Path:
    return settings.calls_dir / f"{call_id}.{ext}"


def part_path(settings, call_id: str) -> Path:
    """Временный файл приёма: уникален на запрос, на месте не виден, пока не дописан."""
    return settings.calls_dir / f"{call_id}.{uuid.uuid4().hex}.part"


def muted_code(gate, started_at: float) -> str | None:
    """Код стоп-зоны или паузы на момент НАЧАЛА звонка; пишем — ``None``."""
    state = gate.state(now=started_at)
    return state.code if state.muted else None


def record_muted(storage, meta: CallMeta) -> None:
    """Заглушённый звонок: только отметка «был и не записан», без файла, имени и
    номера — повтор с телефона получит ``200 muted``, а не запишется заново."""
    storage.add_call(
        call_id=meta.call_id,
        uid=meta.uid,
        started_at=meta.started_at,
        ext=meta.ext,
        audio_path=None,
        n_bytes=0,
        duration_s=meta.duration_s,
        direction=meta.direction,
        status="muted",
    )


def commit_call(storage, settings, meta: CallMeta, tmp_path: Path, n_bytes: int) -> bool:
    """Строка в ``calls`` и файл на место. ``False`` — звонок уже был (файл убран).

    Порядок: сначала строка (она решает гонку двух одинаковых загрузок), потом
    перенос файла; перенос не удался — строку откатываем, без файла её не держим.
    """
    person_id = storage.resolve_person(meta.name, meta.number)
    final = call_path(settings, meta.call_id, meta.ext)
    created = storage.add_call(
        call_id=meta.call_id,
        uid=meta.uid,
        started_at=meta.started_at,
        ext=meta.ext,
        audio_path=str(final),
        n_bytes=n_bytes,
        duration_s=meta.duration_s,
        direction=meta.direction,
        number=meta.number,
        name=meta.name,
        person_id=person_id,
    )
    if not created:
        tmp_path.unlink(missing_ok=True)
        return False
    try:
        os.replace(tmp_path, final)
    except OSError:
        storage.delete_call(meta.call_id)
        tmp_path.unlink(missing_ok=True)
        raise
    log.info("звонок %s принят: %d байт", meta.call_id, n_bytes)
    return True


# ------------------------------------------------------------------ импорт


def import_folder(
    settings,
    folder: Path | str,
    *,
    storage,
    gate,
    uid: str = "phone-import",
    since: date | None = None,
) -> ImportStats:
    """Ставит в очередь записи из папки диктофона (``uzel calls import``).

    Файлы копируются, оригиналы остаются. Направление звонка из имени файла не
    узнать — ``unknown``. Приватность — та же, что на приёме: по началу звонка.
    """
    stats = ImportStats()
    settings.calls_dir.mkdir(parents=True, exist_ok=True)
    for path in sorted(Path(folder).iterdir()):
        if not path.is_file():
            continue
        parsed = parse_recording_name(path.name)
        if parsed is None:
            stats.skipped += 1
            continue
        if since is not None and datetime.fromtimestamp(parsed.started_at).date() < since:
            stats.older += 1
            continue
        size = path.stat().st_size
        if size == 0 or size > settings.calls_max_bytes:
            stats.skipped += 1
            continue
        meta = CallMeta(
            call_id=call_id_for(path.name, size),
            uid=uid,
            started_at=parsed.started_at,
            ext=parsed.ext,
            number=parsed.number,
            name=parsed.name,
        )
        if storage.get_call(meta.call_id) is not None:
            stats.duplicates += 1
            continue
        if muted_code(gate, meta.started_at) is not None:
            record_muted(storage, meta)
            stats.muted += 1
            continue
        tmp = part_path(settings, meta.call_id)
        shutil.copyfile(path, tmp)
        if commit_call(storage, settings, meta, tmp, size):
            stats.queued += 1
        else:
            stats.duplicates += 1
    return stats
