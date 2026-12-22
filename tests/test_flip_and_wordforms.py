"""«Поменять сторону» (С1–С3) и поиск со словоформами — ТЗ 23.11.2026, разделы 5 и 7."""

from __future__ import annotations

import pytest
from fastapi.testclient import TestClient
from uzel.app import create_app
from uzel.storage import Storage
from uzel.wordforms import stem, tokens

# ---------- смена стороны ----------


def tails_world(settings):
    with Storage(settings.db_path) as store:
        cid = store.open_conversation(uid="lab", started_at=1_795_000_000.0, source="call")
        photo = store.add_task(cid, "Прислать фото", owner="me", source="call",
                               status="open", due="2026-11-23")
        order = store.add_task(cid, "Отправить заявку на КР-3", owner="them", source="call",
                               status="open", due="2026-11-23")
        fresh = store.add_task(cid, "Новый хвост", owner="me", source="call", status="new")
    return cid, photo, order, fresh


def test_c1_c2_flip_moves_side_and_keeps_everything_else(settings):
    cid, photo, order, _fresh = tails_world(settings)
    with TestClient(create_app(settings)) as client:
        before = client.get("/ui/api/tails?status=all").json()
        item = client.post(f"/ui/api/tails/{photo}/action", json={"action": "flip"}).json()["item"]
        assert item["owner"] == "them"
        assert (item["text"], item["due"], item["status"], item["conversation_id"]) == (
            "Прислать фото", "2026-11-23", "open", cid,
        )
        after = client.get("/ui/api/tails?status=all").json()
    neighbour = {i["id"]: i for i in after["items"]}[order]
    assert neighbour["owner"] == "them"  # соседний хвост того же звонка не тронут
    assert before["counts"] == after["counts"]


def test_c3_new_tail_stays_new_and_counts_do_not_change(settings):
    _cid, _photo, _order, fresh = tails_world(settings)
    with TestClient(create_app(settings)) as client:
        counts = client.post("/device/status", json={"uid": "phone-1"}).json()["tails"]
        item = client.post(f"/ui/api/tails/{fresh}/action", json={"action": "flip"}).json()["item"]
        again = client.post("/device/status", json={"uid": "phone-1"}).json()["tails"]
    assert item["status"] == "new" and item["owner"] == "them"
    assert counts["new"] == again["new"]


def test_flip_twice_returns_and_unknown_is_404(settings):
    _cid, photo, _order, _fresh = tails_world(settings)
    with TestClient(create_app(settings)) as client:
        client.post(f"/ui/api/tails/{photo}/action", json={"action": "flip"})
        back = client.post(f"/ui/api/tails/{photo}/action", json={"action": "flip"}).json()
        assert back["item"]["owner"] == "me"
        assert client.post("/ui/api/tails/9999/action", json={"action": "flip"}).status_code == 404


def test_pendant_task_without_owner_flips_to_them(settings):
    with Storage(settings.db_path) as store:
        cid = store.open_conversation(uid="lab", started_at=1.0)
        tid = store.add_task(cid, "Позвать технадзор")
        assert store.flip_owner(tid)
        assert store.get_task(tid)["owner"] == "them"


# ---------- словоформы ----------


@pytest.mark.parametrize(
    "word, expected",
    [
        ("Ромашка", "ромашк"),
        ("Ромашкой", "ромашк"),
        ("флокулянта", "флокулянт"),
        ("флокулянт", "флокулянт"),
        ("КС-2", "кс-2"),
        ("акт", "акт"),
    ],
)
def test_stem(word, expected):
    assert stem(word) == expected


def test_tokens_drop_service_words():
    assert tokens("что мы решили с поставщиком флокулянта за месяц") == [
        "решили", "поставщиком", "флокулянта", "месяц",
    ]


def search_world(settings):
    with Storage(settings.db_path) as store:
        texts = [
            (100.0, "Сравни с Ромашкой, у них было дешевле."),
            (200.0, "ООО Ромашка готовы снизить цену."),
            (300.0, "По флокулянту поставщик прислал новое КП."),
            (400.0, "Цена флокулянта выросла на восемь процентов."),
            (500.0, "Замечания по КС-2 за октябрь."),
            (600.0, "Совсем другой разговор про обед."),
        ]
        for at, text in texts:
            uid = store.add_utterance(uid="lab", started_at=at, ended_at=at + 5, speech_seconds=5)
            store.set_transcript(uid, text=text, language="ru", backend="test")
        return store.search_text


def test_wordform_search_finds_both_forms_exact_first(settings):
    search_world(settings)
    with Storage(settings.db_path) as store:
        hits = [row.text for row in store.search_text("Ромашка")]
        assert hits == [
            "ООО Ромашка готовы снизить цену.",
            "Сравни с Ромашкой, у них было дешевле.",
        ]
        assert len(store.search_text("флокулянт")) == 2
        assert [row.text for row in store.search_text("КС-2")] == ["Замечания по КС-2 за октябрь."]
        # Регистр кириллицы больше не мешает.
        assert len(store.search_text("ромашка")) == 2


def test_natural_question_finds_the_relevant_utterance(settings):
    search_world(settings)
    with Storage(settings.db_path) as store:
        hits = store.search_text("что мы решили с поставщиком флокулянта за месяц")
    assert hits and hits[0].text == "По флокулянту поставщик прислал новое КП."


def test_private_utterances_stay_hidden(settings):
    with Storage(settings.db_path) as store:
        uid = store.add_utterance(uid="lab", started_at=1.0, ended_at=2.0, speech_seconds=1,
                                  is_private=True)
        store.set_transcript(uid, text="Ромашка приватно", language="ru", backend="test")
        assert store.search_text("Ромашка") == []
        assert len(store.search_text("Ромашка", include_private=True)) == 1


def test_cli_search_prints_conversation_number(settings, capsys):
    from uzel import cli

    with Storage(settings.db_path) as store:
        cid = store.open_conversation(uid="lab", started_at=100.0)
        uid = store.add_utterance(uid="lab", started_at=100.0, ended_at=105.0, speech_seconds=5)
        store.set_transcript(uid, text="Сравни с Ромашкой", language="ru", backend="test")
        store.attach_utterances(cid, [uid])
    settings.vector_enabled = False
    args = cli.build_parser().parse_args(["search", "Ромашка", "--plain"])
    cli.cmd_search(args, settings)
    out = capsys.readouterr().out
    assert f"разговор #{cid}" in out
