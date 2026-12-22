"""``uzel calls import`` / ``uzel calls list`` — ТЗ 2026-11-16, пакет Я, пункт 9.

Имена файлов — шести замеренных видов `<метка>-<ггММддЧЧмм>.<ext>`; метки
выдуманные. Содержимое файлов не разбирается при постановке в очередь.
"""

from __future__ import annotations

import os
from datetime import datetime

import pytest
from uzel import cli
from uzel.calls import call_id_for, parse_recording_name
from uzel.config import Settings
from uzel.storage import Storage

SIX_KINDS = [
    ("Имя Фамилия-2611161307.mp3", "Имя Фамилия", None),
    ("Имя-2611161308.mp3", "Имя", None),
    ("+79990001122-2611161309.mp3", None, "+79990001122"),
    ("Имя 2-2611161310.mp3", "Имя 2", None),
    ("Имя (Фирма Отдел)-2611161311.mp3", "Имя (Фирма Отдел)", None),
    ("+7999000-11-22-2611161312.mp3", None, "+7999000-11-22"),
]


@pytest.mark.parametrize("file_name, name, number", SIX_KINDS)
def test_parse_six_measured_kinds(file_name, name, number):
    parsed = parse_recording_name(file_name)
    assert parsed is not None
    assert parsed.name == name
    assert parsed.number == number
    assert parsed.ext == "mp3"
    minute = int(file_name.rsplit("-", 1)[1][8:10])
    assert parsed.started_at == datetime(2026, 11, 16, 13, minute).timestamp()


@pytest.mark.parametrize(
    "file_name",
    [
        "без метки.mp3",
        "Имя-26111613.mp3",  # короткая метка времени
        "Имя-2613161307.mp3",  # тринадцатый месяц
        "Имя-2611161307.txt",  # не запись
        "-2611161307.mp3",  # пустая метка
    ],
)
def test_unparsable_names_are_none(file_name):
    assert parse_recording_name(file_name) is None


def test_call_id_is_sha1_of_name_and_size_like_the_phone():
    import hashlib

    expected = hashlib.sha1("Имя-2611161308.mp3|1234".encode("utf-8")).hexdigest()[:20]
    assert call_id_for("Имя-2611161308.mp3", 1234) == expected


def run(args, settings) -> int:
    parsed = cli.build_parser().parse_args(args)
    return parsed.func(parsed, settings)


@pytest.fixture
def cli_settings(tmp_path):
    return Settings(data_dir=tmp_path / "data", vault_dir=tmp_path / "vault")


@pytest.fixture
def recordings(tmp_path):
    folder = tmp_path / "Call Recordings"
    folder.mkdir()
    for index, (file_name, _, _) in enumerate(SIX_KINDS):
        (folder / file_name).write_bytes(b"\x00" * (100 + index))
    (folder / "заметка.txt").write_text("не запись", encoding="utf-8")
    (folder / "странное имя.mp3").write_bytes(b"\x00")
    old = folder / "Имя-2611011200.mp3"
    old.write_bytes(b"\x00" * 50)
    return folder


def test_import_queues_all_six_kinds(cli_settings, recordings, capsys):
    code = run(["calls", "import", str(recordings), "--since", "2026-11-16"], cli_settings)
    assert code == 0
    out = capsys.readouterr().out
    assert "6" in out

    with Storage(cli_settings.db_path) as store:
        calls = store.list_calls()
        assert len(calls) == 6
        assert {row["direction"] for row in calls} == {"unknown"}
        assert {row["status"] for row in calls} == {"queued"}
        assert {row["uid"] for row in calls} == {"phone-import"}
        by_name = {row["name"] or row["number"]: row for row in calls}
        assert by_name["Имя (Фирма Отдел)"]["number"] is None
        assert by_name["+7999000-11-22"]["name"] is None
        # Номер с дефисами и без — один человек.
        assert by_name["+7999000-11-22"]["person_id"] == by_name["+79990001122"]["person_id"]
        size = (recordings / "Имя-2611161308.mp3").stat().st_size
        assert by_name["Имя"]["call_id"] == call_id_for("Имя-2611161308.mp3", size)
    copied = sorted(os.listdir(cli_settings.data_dir / "calls"))
    assert len(copied) == 6
    # Оригиналы на месте: импорт копирует, а не переносит.
    assert (recordings / "Имя-2611161308.mp3").exists()


def test_repeated_import_is_harmless(cli_settings, recordings, capsys):
    run(["calls", "import", str(recordings), "--since", "2026-11-16"], cli_settings)
    capsys.readouterr()
    run(["calls", "import", str(recordings), "--since", "2026-11-16"], cli_settings)
    with Storage(cli_settings.db_path) as store:
        assert len(store.list_calls()) == 6


def test_import_without_since_takes_old_files_and_custom_uid(cli_settings, recordings):
    run(["calls", "import", str(recordings), "--uid", "phone-7"], cli_settings)
    with Storage(cli_settings.db_path) as store:
        calls = store.list_calls()
    assert len(calls) == 7
    assert {row["uid"] for row in calls} == {"phone-7"}


def test_import_respects_quiet_windows(tmp_path, recordings):
    settings = Settings(
        data_dir=tmp_path / "data",
        vault_dir=tmp_path / "vault",
        quiet_windows=("13:09-13:11",),
    )
    run(["calls", "import", str(recordings), "--since", "2026-11-16"], settings)
    with Storage(settings.db_path) as store:
        statuses = sorted(row["status"] for row in store.list_calls())
    assert statuses == ["muted", "muted", "queued", "queued", "queued", "queued"]


def test_import_missing_folder_fails(cli_settings, tmp_path, capsys):
    assert run(["calls", "import", str(tmp_path / "нет такой")], cli_settings) == 2


def test_list_shows_queue(cli_settings, recordings, capsys):
    run(["calls", "import", str(recordings), "--since", "2026-11-16"], cli_settings)
    capsys.readouterr()
    assert run(["calls", "list"], cli_settings) == 0
    out = capsys.readouterr().out
    assert "Имя (Фирма Отдел)" in out
    assert "queued" in out
    assert run(["calls", "list", "--status", "analysed"], cli_settings) == 0
    assert "Имя" not in capsys.readouterr().out
