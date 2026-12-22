"""1.2.0: поиск со словоформами (ТЗ 23.11.2026, раздел 7).

UX-раунд 1: «Ромашка» не находила «Ромашкой», а «что решили по флокулянту» —
вообще ничего. Причины две: подстрочный ``LIKE`` не знает окончаний, а в
SQLite он ещё и регистрозависим для кириллицы.

Здесь — грубая, но предсказуемая основа слова: отсечь одно окончание, если
остаётся не меньше 4 букв. Слова короче 4 букв и с цифрами («КС-2», «М-29»)
ищутся как есть. Ранжирование: точная фраза выше, затем точные слова, затем
совпадения по основе.
"""

from __future__ import annotations

import re

_ENDINGS = sorted(
    {
        "ями", "ами", "ого", "его", "ому", "ему", "ыми", "ими", "ией", "ием", "иях", "иям",
        "ой", "ей", "ою", "ею", "ом", "ем", "ам", "ям", "ах", "ях", "ую", "юю", "ая", "яя",
        "ое", "ее", "ые", "ие", "ый", "ий", "ов", "ев", "ия", "ию", "ии",
        "а", "я", "о", "е", "ы", "и", "у", "ю", "ь",
    },
    key=len,
    reverse=True,
)
_WORD = re.compile(r"[\w-]+", re.U)
MIN_STEM = 4


def fold(text: str) -> str:
    return text.casefold().replace("ё", "е")


def stem(word: str) -> str:
    """Основа слова (в нижнем регистре). С цифрами и короткие — как есть."""
    word = fold(word)
    if any(ch.isdigit() for ch in word) or len(word) <= MIN_STEM or "-" in word:
        return word
    for ending in _ENDINGS:
        if word.endswith(ending) and len(word) - len(ending) >= MIN_STEM:
            return word[: -len(ending)]
    return word


_STOP = {
    "что", "как", "где", "кто", "это", "был", "была", "были", "было", "для", "при", "про",
    "или", "еще", "ещё", "уже", "так", "там", "тут", "все", "всё", "над", "под", "без",
    "весь", "когда", "чтобы", "если", "они", "мне", "нам", "вам", "наш", "the", "and",
    "for", "what", "with",
}


def tokens(query: str) -> list[str]:
    """Значимые слова запроса: короче 3 букв без цифр и служебные выбрасываются."""
    out = []
    for word in _WORD.findall(query):
        if len(word) < 3 and not any(ch.isdigit() for ch in word):
            continue
        if fold(word) in _STOP:
            continue
        if word not in out:
            out.append(word)
    return out


def score(text: str, query: str, words: list[str]) -> int:
    """0 — не подходит. Точная фраза +100; каждое совпавшее слово +3 и ещё +1,
    если совпала сама форма. Больше разных слов важнее точной формы одного:
    «поставщик прислал… по флокулянту» выше «цена флокулянта»."""
    folded = fold(text)
    value = 100 if fold(query.strip()) in folded else 0
    for word in words:
        if fold(word) in folded:
            value += 4
        elif stem(word) in folded:
            value += 3
    return value
