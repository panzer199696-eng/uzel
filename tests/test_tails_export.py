"""Хвосты звонков в Obsidian и в MCP — ТЗ 2026-11-16, пакет Я, пункты 7 и 8.

В заметку задач идут только взятые (``open``) и порученные (``delegated``, отдельным
блоком «Поручено»); ``new`` и ``dismissed`` — нет. Звонок виден в заметке дня с
пометкой и именем, без дословных реплик. Имена — выдуманные.
"""

from __future__ import annotations

from datetime import date, datetime

import pytest
from test_tails_api import add_call
from test_worker import make_worker
from uzel.storage import Storage
from uzel_mcp.tools import UzelTools

DAY = datetime(2026, 11, 16, 9, 0).timestamp()


@pytest.fixture
def seeded(settings):
    with Storage(settings.db_path) as store:
        cid = add_call(
            store,
            "call-0000001",
            started_at=DAY,
            person="Имя Контакта",
            analysed_at=DAY + 100,
            tails=[
                {"text": "новый хвост не выгружается", "status": "new"},
                {"text": "взятый хвост выгружается", "status": "open", "due": "2026-11-20"},
                {"text": "мне должны прислать акт", "status": "open", "owner": "them"},
                {"text": "порученный хвост в блок", "status": "delegated"},
                {"text": "отклонённый хвост не выгружается", "status": "dismissed"},
            ],
        )
        store.add_utterance(
            uid="phone-1",
            started_at=DAY + 1,
            ended_at=DAY + 5,
            speech_seconds=4.0,
            conversation_id=cid,
            external_id="call:call-0000001:0",
        )
        utterance = store.utterances_of(cid)[0].id
        store.set_transcript(
            utterance, text="дословная реплика звонка", language="ru", backend="fake"
        )
        pendant = store.open_conversation(uid="dev-1", started_at=DAY + 600)
        store.add_task(pendant, "задача кулона как раньше", assignee="Иван")
        store.close_conversation(pendant, summary="разговор кулона")
    return settings


def tasks_note(settings) -> str:
    return settings.tasks_note_path.read_text(encoding="utf-8")


def test_only_open_and_delegated_call_tails_reach_tasks_note(seeded):
    with make_worker(seeded) as worker:
        written = worker._export_tasks()
    note = tasks_note(seeded)
    assert written == 4
    assert "взятый хвост выгружается" in note
    assert "мне должны прислать акт" in note
    assert "порученный хвост в блок" in note
    assert "новый хвост не выгружается" not in note
    assert "отклонённый хвост не выгружается" not in note
    # Задача кулона — прежней строкой, байт в байт как до 1.1.0.
    assert "- [ ] задача кулона как раньше (Иван) · [09:10] разговор 2 ^uzel-6" in note


def test_call_tail_line_names_person_and_who_owes(seeded):
    with make_worker(seeded) as worker:
        worker._export_tasks()
    lines = tasks_note(seeded).splitlines()
    mine = next(line for line in lines if "взятый хвост выгружается" in line)
    theirs = next(line for line in lines if "мне должны прислать акт" in line)
    assert mine.startswith("- [ ] взятый хвост выгружается")
    assert "я → Имя Контакта" in mine
    assert "— до 2026-11-20" in mine
    assert "звонок" in mine
    assert mine.endswith("^uzel-2")
    assert "Имя Контакта → я" in theirs


def test_delegated_tails_go_to_separate_block(seeded):
    with make_worker(seeded) as worker:
        worker._export_tasks()
    note = tasks_note(seeded)
    head, _, delegated = note.partition("## Поручено")
    assert delegated, note
    assert "порученный хвост в блок" in delegated
    assert "порученный хвост в блок" not in head
    assert "взятый хвост выгружается" not in delegated


def test_tail_accepted_later_is_exported_by_next_run_once(seeded):
    with make_worker(seeded) as worker:
        worker._export_tasks()
    with Storage(seeded.db_path) as store:
        store.set_task_status(1, "open", when=DAY + 200)
    with make_worker(seeded) as worker:
        assert worker._export_tasks() == 1
        assert worker._export_tasks() == 0
    note = tasks_note(seeded)
    assert note.count("новый хвост не выгружается") == 1
    assert note.count("взятый хвост выгружается") == 1


def test_call_tails_do_not_expire_like_pendant_tasks(seeded):
    with make_worker(seeded) as worker:
        worker._expire_tasks(today=date(2027, 1, 1))
    with Storage(seeded.db_path) as store:
        statuses = {row["text"]: row["status"] for row in store.tasks_between(limit=50)}
    assert statuses["взятый хвост выгружается"] == "open"
    assert statuses["задача кулона как раньше"] == "expired"


def test_day_note_marks_call_with_person_and_no_verbatim(seeded):
    with make_worker(seeded) as worker:
        result = worker.export_day(date(2026, 11, 16))
    note = result["note"].read_text(encoding="utf-8")
    assert "**Звонок:** Имя Контакта" in note
    assert "итог звонка call-0000001" in note
    assert "дословная реплика звонка" not in note
    # Неразобранный и отклонённый хвосты не светятся и в заметке дня.
    assert "новый хвост не выгружается" not in note
    assert "отклонённый хвост не выгружается" not in note
    assert "разговор кулона" in note


# ---------- MCP ----------


def test_mcp_tasks_understand_new_and_delegated(seeded):
    tools = UzelTools(seeded)
    fresh = tools.tasks(status="new")
    assert "новый хвост не выгружается" in fresh
    assert "Имя Контакта" in fresh
    assert "взятый хвост" not in fresh
    delegated = tools.tasks(status="delegated")
    assert "порученный хвост в блок" in delegated
    assert "я → Имя Контакта" in delegated


def test_mcp_tasks_show_who_owes(seeded):
    result = UzelTools(seeded).tasks(status="open")
    line = next(line for line in result.splitlines() if "мне должны прислать акт" in line)
    assert "Имя Контакта → я" in line
    pendant = next(line for line in result.splitlines() if "задача кулона" in line)
    assert pendant.startswith("[ ] задача кулона как раньше (Иван)")


def test_mcp_tasks_still_reject_unknown_status(seeded):
    with pytest.raises(Exception):
        UzelTools(seeded).tasks(status="wip")


def test_mcp_schema_lists_new_statuses():
    from uzel_mcp.server import tool_specs

    tasks = next(tool for tool in tool_specs() if tool["name"] == "tasks")
    assert {"new", "delegated", "dismissed"} <= set(
        tasks["inputSchema"]["properties"]["status"]["enum"]
    )
