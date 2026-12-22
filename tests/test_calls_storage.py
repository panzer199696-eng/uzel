"""Звонки в УЗЕЛ (ядро 1.1.0): схема 5, миграция 4 → 5, люди, изоляция дорожки звонков.

ТЗ 2026-11-16, пакет Я, пункты 1 и 3. Все имена и номера — выдуманные.
"""

from __future__ import annotations

import sqlite3
from pathlib import Path

import pytest
import uzel
from uzel.storage import SCHEMA_VERSION, Storage, normalize_phone


def test_tests_use_code_of_this_working_copy():
    """Код берётся из этой рабочей копии, а не из установленной в venv боевой."""
    core = Path(__file__).resolve().parents[1] / "core"
    assert Path(uzel.__file__).resolve().is_relative_to(core)


# ---------- схема 4 как она была до 1.1.0 ----------

V4_SCHEMA = """
CREATE TABLE meta (key TEXT PRIMARY KEY, value TEXT NOT NULL);
CREATE TABLE conversations (
    id INTEGER PRIMARY KEY, uid TEXT NOT NULL, started_at REAL NOT NULL,
    ended_at REAL NOT NULL, speech_seconds REAL NOT NULL DEFAULT 0, summary TEXT,
    status TEXT NOT NULL DEFAULT 'open', created_at REAL NOT NULL, external_id TEXT
);
CREATE TABLE people (
    id INTEGER PRIMARY KEY, name TEXT NOT NULL UNIQUE, voice_ref TEXT,
    created_at REAL NOT NULL
);
CREATE TABLE utterances (
    id INTEGER PRIMARY KEY,
    conversation_id INTEGER REFERENCES conversations(id) ON DELETE CASCADE,
    speaker_id INTEGER REFERENCES people(id) ON DELETE SET NULL,
    uid TEXT NOT NULL, started_at REAL NOT NULL, ended_at REAL NOT NULL,
    speech_seconds REAL NOT NULL DEFAULT 0, text TEXT, language TEXT, stt_backend TEXT,
    status TEXT NOT NULL DEFAULT 'pending', is_private INTEGER NOT NULL DEFAULT 0,
    audio_path TEXT, reject_reason TEXT, created_at REAL NOT NULL, external_id TEXT
);
CREATE TABLE facts (
    id INTEGER PRIMARY KEY,
    conversation_id INTEGER REFERENCES conversations(id) ON DELETE CASCADE,
    text TEXT NOT NULL, said_at REAL, created_at REAL NOT NULL
);
CREATE TABLE tasks (
    id INTEGER PRIMARY KEY,
    conversation_id INTEGER REFERENCES conversations(id) ON DELETE CASCADE,
    text TEXT NOT NULL, assignee TEXT, due TEXT, status TEXT NOT NULL DEFAULT 'open',
    exported_at REAL, created_at REAL NOT NULL
);
CREATE TABLE tags (
    id INTEGER PRIMARY KEY, kind TEXT NOT NULL,
    utterance_id INTEGER REFERENCES utterances(id) ON DELETE CASCADE,
    conversation_id INTEGER REFERENCES conversations(id) ON DELETE CASCADE,
    created_at REAL NOT NULL
);
CREATE UNIQUE INDEX idx_conversations_external
    ON conversations(external_id) WHERE external_id IS NOT NULL;
CREATE UNIQUE INDEX idx_utterances_external
    ON utterances(external_id) WHERE external_id IS NOT NULL;
"""


def _create_v4_database(path: Path) -> None:
    conn = sqlite3.connect(path)
    conn.executescript(V4_SCHEMA)
    conn.execute("INSERT INTO meta VALUES ('schema_version', '4')")
    conn.execute(
        """INSERT INTO conversations(uid, started_at, ended_at, summary, status, created_at)
           VALUES ('dev-1', 1000.0, 1100.0, 'старый разговор', 'closed', 1.0)"""
    )
    conn.execute(
        """INSERT INTO utterances(conversation_id, uid, started_at, ended_at, speech_seconds,
                                  text, status, created_at)
           VALUES (1, 'dev-1', 1000.0, 1010.0, 9.0, 'старая реплика', 'transcribed', 1.0)"""
    )
    conn.execute(
        """INSERT INTO utterances(uid, started_at, ended_at, speech_seconds, status,
                                  audio_path, created_at)
           VALUES ('dev-1', 2000.0, 2002.0, 2.0, 'pending', 'x.wav', 1.0)"""
    )
    conn.execute(
        """INSERT INTO tasks(conversation_id, text, assignee, due, status, exported_at, created_at)
           VALUES (1, 'выгруженная задача', 'Иван', '2026-11-20', 'open', 5.0, 1.0)"""
    )
    conn.execute(
        """INSERT INTO tasks(conversation_id, text, status, created_at)
           VALUES (1, 'невыгруженная задача', 'open', 1.0)"""
    )
    conn.execute(
        """INSERT INTO tasks(conversation_id, text, status, created_at)
           VALUES (1, 'снятая задача', 'expired', 1.0)"""
    )
    conn.commit()
    conn.close()


def test_schema_version_is_5():
    assert SCHEMA_VERSION == 5


def test_migration_4_to_5_keeps_data_and_pendant_tasks(tmp_path):
    path = tmp_path / "uzel.sqlite"
    _create_v4_database(path)

    with Storage(path) as store:
        assert store.schema_version == 5
        tasks = store.tasks_of(1)
        assert [task["text"] for task in tasks] == [
            "выгруженная задача",
            "невыгруженная задача",
            "снятая задача",
        ]
        # Задачи кулона остаются как были: статус не тронут, источник — кулон.
        assert [task["status"] for task in tasks] == ["open", "open", "expired"]
        assert {task["source"] for task in tasks} == {"pendant"}
        assert all(task["owner"] is None and task["triaged_at"] is None for task in tasks)
        assert tasks[0]["exported_at"] == 5.0
        assert [t["text"] for t in store.unexported_tasks()] == [
            "невыгруженная задача",
            "снятая задача",
        ]
        conversation = store.get_conversation(1)
        assert conversation["source"] == "pendant"
        assert conversation["person_id"] is None
        assert conversation["summary"] == "старый разговор"
        # Дорожка кулона видит свою очередь как раньше.
        assert [row.id for row in store.pending_utterances()] == [2]
        assert store.list_calls() == []


def test_migration_4_to_5_is_idempotent(tmp_path):
    path = tmp_path / "uzel.sqlite"
    _create_v4_database(path)
    with Storage(path) as first:
        first.add_call(
            call_id="abcdef123456",
            uid="phone-1",
            started_at=3000.0,
            ext="mp3",
            audio_path="a.mp3",
            n_bytes=10,
        )
    with Storage(path) as second:
        assert second.schema_version == 5
        assert [row["call_id"] for row in second.list_calls()] == ["abcdef123456"]
        assert len(second.tasks_of(1)) == 3


def test_new_database_has_version_5_columns(tmp_path):
    with Storage(tmp_path / "uzel.sqlite") as store:
        conn = sqlite3.connect(store.db_path)
        try:
            def columns(table: str) -> set[str]:
                return {row[1] for row in conn.execute(f"PRAGMA table_info({table})")}

            assert {"source", "person_id"} <= columns("conversations")
            assert {"owner", "source", "triaged_at"} <= columns("tasks")
            assert "phone" in columns("people")
            assert {
                "call_id", "uid", "started_at", "duration_s", "direction", "number",
                "name", "ext", "audio_path", "status", "error", "attempts",
                "conversation_id", "person_id", "received_at", "transcribed_at",
                "analysed_at",
            } <= columns("calls")
        finally:
            conn.close()


# ---------- звонки в базе ----------


@pytest.fixture
def store(tmp_path):
    with Storage(tmp_path / "uzel.sqlite") as store:
        yield store


def test_add_call_is_idempotent_by_call_id(store):
    kwargs = dict(uid="phone-1", started_at=10.0, ext="mp3", audio_path="a.mp3", n_bytes=5)
    assert store.add_call(call_id="call-0001", **kwargs) is True
    assert store.add_call(call_id="call-0001", **kwargs) is False
    row = store.get_call("call-0001")
    assert row["status"] == "queued"
    assert row["direction"] == "unknown"
    assert row["attempts"] == 0


def test_fail_call_counts_attempts_and_keeps_error(store):
    store.add_call(
        call_id="call-0002", uid="p", started_at=1.0, ext="wav", audio_path="x", n_bytes=1
    )
    store.fail_call("call-0002", "не декодируется")
    store.fail_call("call-0002", "снова")
    row = store.get_call("call-0002")
    assert row["status"] == "failed"
    assert row["attempts"] == 2
    assert row["error"] == "снова"


# ---------- люди ----------


@pytest.mark.parametrize(
    "raw, expected",
    [
        ("+7 999 000-11-22", "79990001122"),
        ("+7999000-11-22", "79990001122"),
        ("8 (999) 000-11-22", "79990001122"),
        ("79990001122", "79990001122"),
        ("112", "112"),
        ("", None),
        (None, None),
        ("Имя", None),
    ],
)
def test_normalize_phone(raw, expected):
    assert normalize_phone(raw) == expected


def test_person_by_name_is_not_duplicated(store):
    first = store.resolve_person("Имя Контакта", "+79990001122")
    second = store.resolve_person("Имя Контакта", None)
    assert first == second
    assert store.stats()["people"] == 1


def test_person_without_name_is_found_by_number(store):
    named = store.resolve_person("Имя Контакта", "+7 999 000-11-22")
    assert store.resolve_person(None, "8 999 000 11 22") == named
    assert store.stats()["people"] == 1


def test_number_only_person_gets_the_name_later(store):
    anonymous = store.resolve_person(None, "+79990001122")
    named = store.resolve_person("Имя Контакта", "+79990001122")
    assert anonymous == named
    assert store.person_name(named) == "Имя Контакта"
    assert store.stats()["people"] == 1


def test_no_name_no_number_no_person(store):
    assert store.resolve_person(None, None) is None
    assert store.resolve_person("  ", "") is None
    assert store.stats()["people"] == 0


# ---------- дорожка звонков не смешивается с кулоном ----------


def test_call_utterances_stay_out_of_pendant_track(store):
    pendant = store.add_utterance(
        uid="dev-1", started_at=100.0, ended_at=101.0, speech_seconds=1.0, audio_path="p.wav"
    )
    cid = store.open_conversation(
        uid="phone-1", started_at=100.0, external_id="call:call-0003", source="call"
    )
    call_utt = store.add_utterance(
        uid="phone-1",
        started_at=100.5,
        ended_at=101.5,
        speech_seconds=1.0,
        conversation_id=cid,
        audio_path="c.wav",
        external_id="call:call-0003:0",
    )
    assert [row.id for row in store.pending_utterances()] == [pendant]
    assert store.count_pending_utterances() == 1
    store.set_transcript(call_utt, text="текст звонка", language="ru", backend="fake")
    assert [row["id"] for row in store.conversations_with_status("open", source="pendant")] == []
    assert [row["id"] for row in store.conversations_with_status("open")] == [cid]
