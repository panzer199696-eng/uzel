"""Стоп-лист субтитровых галлюцинаций (FR-023).

Whisper на тишине охотно «диктует» подписи из обучающего корпуса субтитров:
«Продолжение следует», «Субтитры сделал …», «Thank you for watching». Это не
речь человека — такие реплики вырезаются целиком. Но осторожно: настоящую речь
порезать нельзя, поэтому фраза вырезается только когда реплика почти целиком
состоит из неё.

Стоп-фразы живут в каталогах языков (``locales/<код>.json``, ключи
``stt.hallucination.*``) и проверяются ВСЕ сразу, независимо от языка
интерфейса и распознавания: whisper галлюцинирует и на чужом языке, а
русская фраза в английской речи не совпадёт случайно.

Фильтр вызывается роутером после любого бэкенда и бэкенд-независим.
"""

from __future__ import annotations

import re
from functools import lru_cache

from .. import i18n


@lru_cache(maxsize=1)
def stop_lists() -> dict[str, tuple[tuple[str, ...], tuple[str, ...]]]:
    """Язык → (фразы целиком, начала фраз с именем автора субтитров)."""
    lists = {}
    for lang in i18n.available_languages():
        phrases = i18n.catalog(lang).get("stt.hallucination.phrases") or []
        prefixes = i18n.catalog(lang).get("stt.hallucination.prefixes") or []
        lists[lang] = (tuple(phrases), tuple(prefixes))
    return lists


# Русские списки — под старыми именами: на них ссылаются тесты и замеры.
# Фразы целиком: нормализованная реплика почти целиком состоит из такой фразы.
STOP_PHRASES: tuple[str, ...] = stop_lists().get("ru", ((), ()))[0]
# Начала фраз, после которых идёт имя автора субтитров, а не речь.
STOP_PREFIXES: tuple[str, ...] = stop_lists().get("ru", ((), ()))[1]

# «спасибо за внимание», «всем пока», «thank you» сюда включать НЕЛЬЗЯ: это
# нормальный конец совещания — ровно то место, где звучат договорённости и сроки.

_PHRASE_SHARE = 0.8  # фраза должна занимать не меньше 80 % реплики
_TAIL_LIMIT = 40  # хвост после префикса — имя автора субтитров, не речь

_NO_WORD = re.compile(r"[^\w\s]+", re.UNICODE)
_SPACES = re.compile(r"\s+")

# Слова-паразиты: китайские односложные («嗯», «呃», «额», «哦», «噢», «哎»,
# «唉», «唔») и латинские (um/uh/erm/hmm) отдельными словами.
_FILLER_CHARS = frozenset("嗯呃额哦噢哎唉唔啊")
_LATIN_FILLER_RE = re.compile(r"\b(?:um+|uh+|erm+|hmm+|mm+)\b", re.IGNORECASE)
_LEAD_PUNCT_RE = re.compile(r"^[，。！？、；：,.!?;:…\s]+")


def strip_fillers(text: str) -> str:
    """Убирает слова-паразиты («嗯», «呃», «um») из расшифровки.

    Режем только там, где это не съедает смысл: целая пауза из одних
    паразитов («嗯，», «呃…») выбрасывается вместе со своим разделителем,
    а ведущая серия паразитов в начале фразы — отрезается, если после неё
    остаётся текст. «О'кей» и «好啊» остаются как есть.
    """
    if not text:
        return text
    parts = re.split(r"([，。！？、；：,.!?;:…\s]+)", text)
    kept: list[str] = []
    for i in range(0, len(parts), 2):
        clause = parts[i]
        delim = parts[i + 1] if i + 1 < len(parts) else ""
        core = clause.strip()
        if not core:
            continue
        if all(ch in _FILLER_CHARS for ch in core):
            continue
        j = 0
        while j < len(core) - 1 and core[j] in _FILLER_CHARS:
            j += 1
        if j:
            core = core[j:].strip()
            if not core:
                continue
        core = _LATIN_FILLER_RE.sub(" ", core)
        core = _SPACES.sub(" ", core).strip()
        if not core:
            continue
        kept.append(core + delim)
    out = "".join(kept).strip()
    out = re.sub(r"([，。！？、；：,.!?;:])\1+", r"\1", out)
    out = _LEAD_PUNCT_RE.sub("", out)
    return out.strip()


def normalise(text: str) -> str:
    """Приводит текст к виду, по которому ищутся стоп-фразы.

    Нижний регистр, ``ё → е``, без пунктуации и спецсимволов, пробелы
    схлопнуты в один, без полей по краям.
    """
    lowered = text.lower().replace("ё", "е")
    without_punct = _NO_WORD.sub(" ", lowered)
    return _SPACES.sub(" ", without_punct).strip()


def strip_hallucination(text: str) -> tuple[str, str | None]:
    """Вырезает субтитровую галлюцинацию целиком.

    Возвращает ``(текст, причина)``: при срабатывании — ``("", совпавшая
    фраза)``, иначе — исходный текст без изменений и ``None``. Пустой или
    пробельный вход даёт ``("", None)``.
    """
    if not text or not text.strip():
        return "", None

    normalised = normalise(text)

    for phrases, _ in stop_lists().values():
        for phrase in phrases:
            if phrase in normalised and len(phrase) >= _PHRASE_SHARE * len(normalised):
                return "", phrase

    for _, prefixes in stop_lists().values():
        for prefix in prefixes:
            if not normalised.startswith(prefix):
                continue
            tail = normalised[len(prefix) :].strip()
            if len(tail) <= _TAIL_LIMIT:
                return "", prefix

    return text, None
