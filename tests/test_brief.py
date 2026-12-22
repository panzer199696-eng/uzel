"""Утренняя сводка — ТЗ 23.11.2026, раздел 4; сценарии B1–B4 и оговорка 1 подписи.

Сегодня в тестах — понедельник 23.11.2026, вчера — 22.11. Данные выдуманы.
"""

from __future__ import annotations

from datetime import date, datetime

from fastapi.testclient import TestClient
from uzel import brief, runstate
from uzel.app import create_app
from uzel.export.obsidian import write_day_note
from uzel.pulse import Pulse
from uzel.storage import Storage

TODAY = date(2026, 11, 23)


def ts(day: int, hour: int, minute: int = 0) -> float:
    return datetime(2026, 11, day, hour, minute).timestamp()


def conversation(store, at, *, status="closed", summary="итог"):
    cid = store.open_conversation(uid="lab", started_at=at)
    store.set_conversation_span(cid, started_at=at, ended_at=at + 600, speech_seconds=300)
    store.close_conversation(cid, summary=summary, status=status)
    return cid


def call(store, call_id, at, *, status="analysed", name="Ромашка"):
    store.add_call(call_id=call_id, uid="lab", started_at=at, ext="mp3", audio_path=None,
                   n_bytes=1, duration_s=120, name=name, status=status)
    if status == "analysed":
        cid = store.open_conversation(uid="lab", started_at=at, source="call")
        store.close_conversation(cid, summary="звонок")
        store.update_call(call_id, conversation_id=cid, analysed_at=at + 300)
        return cid
    return None


def b1_world(settings):
    """Пять записей за 22-е, все разобраны; сроки из разных дней."""
    with Storage(settings.db_path) as store:
        c19 = conversation(store, ts(19, 10))
        store.add_task(c19, "Заказать свежую выписку ЕГРЮЛ", assignee="я", due="2026-11-20")
        store.add_task(c19, "Подписать АОСР", assignee="я", due="2026-11-23")
        closed = store.add_task(c19, "Закрытое дело", assignee="я", due="2026-11-23")
        store.set_task_status(closed, "done")
        for hour in (9, 11, 15):
            conversation(store, ts(22, hour))
        call(store, "c1", ts(22, 12))
        romashka = call(store, "c2", ts(22, 13))
        kp = store.add_task(romashka, "Прислать обновлённое КП", owner="them", source="call",
                            status="new", due="2026-11-23")
        store.set_task_status(kp, "open")  # взято к отслеживанию
        store.add_task(romashka, "новый хвост 1", owner="me", source="call", status="new")
        store.add_task(romashka, "новый хвост 2", owner="them", source="call", status="new")
    runstate.append_run(settings.data_dir, origin="nightly", started_at=ts(23, 2),
                        finished_at=ts(23, 3), ok=True)


def compose(settings, pulse=None):
    with Storage(settings.db_path) as store:
        return brief.compose(store, settings, today=TODAY, pulse=pulse or Pulse())


def test_b1_full_night_with_old_deadlines(settings):
    b1_world(settings)
    result = compose(settings)
    assert result["first_line"] == (
        "За 22 ноября разобраны все записи, полученные на ПК. Готово 5 из 5."
    )
    assert result["complete"] is True
    text = "\n".join(result["lines"])
    assert "выписку ЕГРЮЛ" in text and "просрочено" in text
    assert "Подписать АОСР" in text
    assert "Закрытое дело" not in text
    promised = [i["text"] for i in result["promised"]]
    assert promised == ["Прислать обновлённое КП"]
    assert result["promised"][0]["conversation_date"] == "2026-11-22"  # открывается вчерашний звонок
    assert "2 новых хвоста ждут разбора" in result["lines"]
    assert "новый хвост 1" not in text  # новое не считается взятым
    assert 2 <= len(result["lines"]) <= 7


def test_b2_partial_night_names_reason_and_lists_records(settings):
    b1_world(settings)
    with Storage(settings.db_path) as store:
        call(store, "c3", ts(22, 16), status="queued", name="Пётр")
        call(store, "c4", ts(22, 17), status="queued", name="Иван")
    runstate.append_run(settings.data_dir, origin="nightly", started_at=ts(23, 4),
                        ok=False, stopped_by="gpu_busy")
    result = compose(settings)
    assert result["first_line"] == (
        "За 22 ноября готово 5 из 7 записей. 2 ждут повтора. Видеокарта была занята."
    )
    assert "Вчерашние обещания ещё могут появиться." in result["lines"]
    assert result["retry"] is True
    pending = [r for r in result["records"] if r["status"] == "pending"]
    assert [r["person"] for r in pending] == ["Пётр", "Иван"]
    assert all(r["label"] for r in result["records"])
    # Старые сроки на месте.
    assert any("Подписать АОСР" in line for line in result["lines"])


def test_b3_nothing_processed(settings):
    with Storage(settings.db_path) as store:
        for i in range(5):
            call(store, f"x{i}", ts(22, 9 + i), status="queued")
        c = conversation(store, ts(20, 10))
        store.add_task(c, "Старый срок", assignee="я", due="2026-11-23")
    runstate.append_run(settings.data_dir, origin="nightly", started_at=ts(23, 2),
                        ok=False, stopped_by="gpu_busy")
    result = compose(settings)
    assert result["first_line"] == (
        "За 22 ноября готово 0 из 5 записей. 5 ждут повтора. Видеокарта была занята."
    )
    assert "Вчерашние обещания ещё могут появиться." in result["lines"]
    assert any("Старый срок" in line for line in result["lines"])


def test_b4_not_started_and_completeness_unknown(settings):
    with Storage(settings.db_path) as store:
        call(store, "y1", ts(22, 10), status="queued")
    pulse = Pulse()
    pulse.on_report("phone-1", connected=True, spooled=0, now=ts(22, 9, 0))
    pulse.tick(private=False, now=ts(22, 10, 0))  # нет отчётов с 09:00 рабочего дня
    pulse.on_report("phone-1", connected=True, spooled=0, now=ts(22, 12, 0))
    # 22.11 — воскресенье: по умолчанию тихо. Для B4 включаем рабочую «субботу» на эту дату.
    from uzel.pulse import save_alerts

    save_alerts(settings.data_dir, {"saturday": "2026-11-22"})
    result = compose(settings, pulse=pulse)
    assert result["first_line"] == (
        "За 22 ноября ночной разбор не запускался. Полнота записи неизвестна."
    )
    assert result["completeness_unknown"] is True


def test_pending_pendant_utterances_count_as_records(settings):
    with Storage(settings.db_path) as store:
        for minute in (0, 1, 2, 30):  # два куска: пауза 28 мин больше conversation_gap_s
            store.add_utterance(uid="lab", started_at=ts(22, 14, minute),
                                ended_at=ts(22, 14, minute) + 5, speech_seconds=5)
    result = compose(settings)
    assert result["counts"] == {"total": 2, "ready": 0, "pending": 2}
    assert result["first_line"] == "За 22 ноября ночной разбор не запускался."


def test_empty_day(settings):
    assert compose(settings)["first_line"] == "За 22 ноября записей на ПК нет."


# ---------- Obsidian ----------


def test_note_block_replaced_in_place_and_user_text_kept(settings):
    b1_world(settings)
    path = brief.note_path(settings, TODAY)
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text("---\n@date: x\n---\n\nМоя строка к планёрке.\n", encoding="utf-8")
    result = compose(settings)
    brief.write_note(settings, result)
    brief.write_note(settings, result)
    text = path.read_text(encoding="utf-8")
    assert text.count(brief.BRIEF_START) == 1 and text.count(brief.BRIEF_END) == 1
    assert "Моя строка к планёрке." in text
    assert "Готово 5 из 5" in text
    assert "[[2026-11-22 — день]]" in text  # ссылка на день источника


def test_day_note_reexport_keeps_brief_block(settings):
    b1_world(settings)
    brief.write_note(settings, compose(settings))
    write_day_note(settings.vault_days_dir, TODAY, [])
    text = brief.note_path(settings, TODAY).read_text(encoding="utf-8")
    assert text.count(brief.BRIEF_START) == 1
    assert text.startswith("---")


def test_scheduler_writes_after_time_once_and_on_late_start(settings):
    b1_world(settings)
    scheduler = brief.BriefScheduler(
        settings, "09:30", pulse=Pulse(), now=lambda: datetime(2026, 11, 23, 9, 29)
    )
    assert scheduler.tick() is False
    assert not brief.note_path(settings, TODAY).exists()
    scheduler._now = lambda: datetime(2026, 11, 23, 11, 0)  # ПК включили в 11:00
    assert scheduler.tick() is True
    assert brief.note_path(settings, TODAY).exists()
    assert scheduler.tick() is False  # за сегодня уже есть


def test_brief_api_and_mcp(settings):
    b1_world(settings)
    with TestClient(create_app(settings)) as client:
        body = client.get("/ui/api/brief?date=2026-11-23").json()
    assert body["first_line"].startswith("За 22 ноября")

    import sys
    from pathlib import Path

    sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "integrations" / "mcp"))
    from uzel_mcp.tools import UzelTools

    text = UzelTools(settings).brief(date="2026-11-23")
    assert "Готово 5 из 5" in text


def test_acceptance_defect_1_reexport_keeps_owner_text_and_brief(settings):
    b1_world(settings)
    path = brief.note_path(settings, TODAY)
    write_day_note(settings.vault_days_dir, TODAY, [])
    brief.write_note(settings, compose(settings))
    text = path.read_text(encoding="utf-8")
    path.write_text(text + "\nМоя пометка к планёрке.\n", encoding="utf-8")
    write_day_note(settings.vault_days_dir, TODAY, [])
    write_day_note(settings.vault_days_dir, TODAY, [])
    text = path.read_text(encoding="utf-8")
    assert "Моя пометка к планёрке." in text
    assert text.count(brief.BRIEF_START) == 1
    from uzel.export.obsidian import DAY_START

    assert text.count(DAY_START) == 1
    assert text.startswith("---\n")


def test_legacy_generated_note_is_replaced_but_brief_kept(settings):
    path = brief.note_path(settings, TODAY)
    path.parent.mkdir(parents=True, exist_ok=True)
    # Настоящая заметка 1.1.0: ключ frontmatter локализован («источник: УЗЕЛ»).
    old = "---\nдата: 2026-11-23\nисточник: УЗЕЛ\n---\n\nСтарое тело заметки.\n"
    path.write_text(old, encoding="utf-8")
    brief.write_note(settings, compose(settings))
    write_day_note(settings.vault_days_dir, TODAY, [])
    text = path.read_text(encoding="utf-8")
    assert "Старое тело заметки." not in text
    assert text.count(brief.BRIEF_START) == 1


def test_legacy_english_note_detected_too(settings):
    path = brief.note_path(settings, TODAY)
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text("---\nsource: UZEL\n---\n\nOld body.\n", encoding="utf-8")
    write_day_note(settings.vault_days_dir, TODAY, [])
    assert "Old body." not in path.read_text(encoding="utf-8")


def test_real_reexport_of_legacy_note_does_not_duplicate(settings):
    """Заметка, записанная прежней функцией (render_day целиком), — без дубля тела."""
    from uzel.export.obsidian import DAY_START, render_day

    path = brief.note_path(settings, TODAY)
    path.parent.mkdir(parents=True, exist_ok=True)
    legacy = render_day(TODAY, [])
    path.write_text(legacy, encoding="utf-8")
    write_day_note(settings.vault_days_dir, TODAY, [])
    text = path.read_text(encoding="utf-8")
    title = legacy.split("---\n")[-1].strip().splitlines()[0]
    assert text.count(title) == 1
    assert text.count(DAY_START) == 1


def test_obsidian_block_names_conversation_number(settings):
    b1_world(settings)
    block = brief.render_block(compose(settings))
    assert "[[2026-11-22 — день]], разговор" in block
