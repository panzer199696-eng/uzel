"""Стоп-лист субтитровых галлюцинаций (FR-023, A4)."""

from __future__ import annotations

from uzel.stt.postprocess import STOP_PHRASES, STOP_PREFIXES, normalise, strip_hallucination


def test_normalise_lowercases_strips_punct_and_collapses_spaces():
    assert normalise("  Привет,   мир!  ") == "привет мир"


def test_normalise_unifies_yo_with_e():
    assert normalise("Ёлка и Жёлтый флаг") == "елка и желтый флаг"


def test_full_phrase_with_punctuation_is_cut():
    assert strip_hallucination("Продолжение следует...") == ("", "продолжение следует")


def test_full_phrase_case_insensitive_without_dot_is_cut():
    assert strip_hallucination("ПРОДОЛЖЕНИЕ СЛЕДУЕТ") == ("", "продолжение следует")


def test_phrase_with_yo_is_matched_after_normalisation():
    assert strip_hallucination("Продолжение слёдует") == ("", "продолжение следует")


def test_prefix_with_author_name_is_cut():
    assert strip_hallucination("Субтитры сделал DimaTorzok") == ("", "субтитры сделал")


def test_meeting_thanks_are_kept():
    """«Спасибо за внимание» — нормальный конец совещания, не галлюцинация."""
    text = "Спасибо за внимание, до встречи"
    assert strip_hallucination(text) == (text, None)


def test_goodbye_is_kept():
    text = "Всем пока"
    assert strip_hallucination(text) == (text, None)


def test_long_utterance_with_embedded_phrase_is_untouched():
    """Фраза занимает меньше 80 % реплики — резать настоящую речь нельзя."""
    text = (
        "Мы закрыли заявку ООО «Ромашка» и обсудили поставку бетона на объект, "
        "спасибо за просмотр остального не нужно, встретимся завтра у прораба"
    )
    result, reason = strip_hallucination(text)

    assert reason is None
    assert result == text


def test_empty_and_blank_input_returns_empty_without_reason():
    assert strip_hallucination("") == ("", None)
    assert strip_hallucination("   \n\t ") == ("", None)


def test_stop_lists_contents():
    """Стоп-листы содержат именно отобранные фразы и не разрастаются."""
    assert set(STOP_PHRASES) == {
        "продолжение следует",
        "подписывайтесь на канал",
        "спасибо за просмотр",
        "ставьте лайки",
    }
    assert set(STOP_PREFIXES) == {
        "субтитры сделал",
        "субтитры делал",
        "редактор субтитров",
        "субтитры создавал",
        # 30.10.2026: «Субтитры подогнал «Симон»» прошла в боевую базу
        "субтитры подогнал",
        "субтитры подготовил",
        "субтитры от",
    }


# --- английские галлюцинации (локализация, 27.10.2026) ---


def test_english_subtitle_phrases_are_cut_whatever_the_interface_language():
    """Стоп-листы всех языков работают всегда: язык интерфейса тут ни при чём."""
    assert strip_hallucination("Thank you for watching!") == ("", "thank you for watching")
    assert strip_hallucination("Please subscribe.") == ("", "please subscribe")
    assert strip_hallucination("Like and subscribe!") == ("", "like and subscribe")


def test_english_subtitle_credits_are_cut_by_prefix():
    text = "Subtitles by the Amara.org community"
    assert strip_hallucination(text) == ("", "subtitles by")


def test_english_working_speech_with_phrase_inside_is_untouched():
    text = (
        "We closed the purchase order for the concrete and, thanks for watching "
        "the site yesterday, the delivery is booked for Friday morning"
    )
    assert strip_hallucination(text) == (text, None)


def test_stop_lists_by_language_cover_ru_and_en():
    from uzel.stt.postprocess import stop_lists

    lists = stop_lists()
    assert set(lists["ru"][0]) == set(STOP_PHRASES)
    assert "thank you for watching" in lists["en"][0]
    assert "subtitles by" in lists["en"][1]


# ---- слова-паразиты (strip_fillers) ----

def test_filler_only_clause_is_dropped():
    from uzel.stt.postprocess import strip_fillers

    assert strip_fillers("嗯，我们今天开始。") == "我们今天开始。"
    assert strip_fillers("呃…") == ""
    assert strip_fillers("嗯嗯") == ""


def test_leading_filler_run_is_cut_from_clause():
    from uzel.stt.postprocess import strip_fillers

    assert strip_fillers("嗯我们今天发货吗") == "我们今天发货吗"
    assert strip_fillers("啊，好的。") == "好的。"


def test_real_speech_is_not_mangled():
    from uzel.stt.postprocess import strip_fillers

    # «好啊» — это речь, а не паразит: резать нельзя
    assert strip_fillers("好啊") == "好啊"
    assert strip_fillers("那我们开始") == "那我们开始"
    text = "这个价格我不同意"
    assert strip_fillers(text) == text


def test_latin_fillers_removed_as_words():
    from uzel.stt.postprocess import strip_fillers

    assert strip_fillers("um, so we ship tomorrow") == "so we ship tomorrow"
    assert strip_fillers("I um think so") == "I think so"


def test_punctuation_not_duplicated_after_cut():
    from uzel.stt.postprocess import strip_fillers

    out = strip_fillers("首先，嗯，然后我们看第二步。")
    assert out == "首先，然后我们看第二步。"
