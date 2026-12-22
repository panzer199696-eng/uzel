"""«Хвосты» и карточки звонков — контракт ядро ⇄ телефон v1, пункты 2–6.

Данные кладутся прямо в базу: проверяется API, а не конвейер (он — в
test_calls_pipeline). Имена — выдуманные.
"""

from __future__ import annotations

from datetime import datetime

import pytest
from fastapi.testclient import TestClient
from uzel.app import create_app
from uzel.storage import Storage

DAY = datetime(2026, 11, 16, 9, 0).timestamp()
TAIL_KEYS = {
    "id", "text", "owner", "person", "due", "status", "source", "conversation_id",
    "call_id", "said_at", "summary",
}


def add_call(
    store: Storage,
    call_id: str,
    *,
    started_at: float,
    person: str | None,
    tails: list[dict],
    analysed_at: float | None,
    direction: str = "in",
) -> int:
    person_id = store.resolve_person(person, None)
    store.add_call(
        call_id=call_id,
        uid="phone-1",
        started_at=started_at,
        ext="mp3",
        audio_path=f"{call_id}.mp3",
        n_bytes=10,
        duration_s=187,
        direction=direction,
        name=person,
        person_id=person_id,
    )
    cid = store.open_conversation(
        uid="phone-1",
        started_at=started_at,
        external_id=f"call:{call_id}",
        source="call",
        person_id=person_id,
    )
    for tail in tails:
        store.add_task(
            cid,
            tail["text"],
            due=tail.get("due"),
            owner=tail.get("owner", "me"),
            source="call",
            status=tail.get("status", "new"),
        )
    store.close_conversation(cid, summary=f"итог звонка {call_id}")
    fields = {"conversation_id": cid}
    if analysed_at is not None:
        fields.update(status="analysed", analysed_at=analysed_at)
    store.update_call(call_id, **fields)
    return cid


@pytest.fixture
def seeded(settings):
    with Storage(settings.db_path) as store:
        add_call(
            store,
            "call-old-0001",
            started_at=DAY,
            person="Имя Первое",
            analysed_at=DAY + 1000,
            tails=[
                {"text": "старый новый хвост", "status": "new"},
                {"text": "взятый без срока", "status": "open"},
                {"text": "взятый со сроком поздно", "status": "open", "due": "2026-11-30"},
                {"text": "сделанный", "status": "done"},
                {"text": "не задача", "status": "dismissed"},
            ],
        )
        add_call(
            store,
            "call-new-0002",
            started_at=DAY + 3600,
            person="Имя Второе",
            analysed_at=DAY + 5000,
            tails=[
                {"text": "свежий новый хвост", "status": "new", "owner": "them"},
                {"text": "поручен со сроком рано", "status": "delegated", "due": "2026-11-18"},
            ],
        )
        # Разбор ещё не завершён — карточки нет, хвостов тоже.
        add_call(store, "call-wait-0003", started_at=DAY + 7200, person=None,
                 analysed_at=None, tails=[])
        # Задача кулона — в списке звонков её нет.
        pendant = store.open_conversation(uid="dev-1", started_at=DAY + 60)
        store.add_task(pendant, "задача кулона")
        store.close_conversation(pendant, summary="разговор кулона")
    return settings


@pytest.fixture
def client(seeded):
    with TestClient(create_app(seeded)) as client:
        yield client


def texts(items: list[dict]) -> list[str]:
    return [item["text"] for item in items]


def test_default_list_is_active_call_tails_in_contract_order(client):
    body = client.get("/ui/api/tails").json()
    assert texts(body["items"]) == [
        "свежий новый хвост",  # new — свежие выше
        "старый новый хвост",
        "поручен со сроком рано",  # дальше — по сроку
        "взятый со сроком поздно",
        "взятый без срока",  # пустой срок в конце
    ]
    assert body["counts"] == {"new": 2, "open": 2, "delegated": 1}
    assert set(body["items"][0]) == TAIL_KEYS


def test_tail_format_matches_contract(client):
    item = client.get("/ui/api/tails").json()["items"][0]
    assert item["owner"] == "them"
    assert item["person"] == "Имя Второе"
    assert item["status"] == "new"
    assert item["source"] == "call"
    assert item["call_id"] == "call-new-0002"
    assert item["summary"] == "итог звонка call-new-0002"
    assert item["said_at"] == pytest.approx(DAY + 3600)
    assert item["due"] is None
    assert isinstance(item["id"], int) and isinstance(item["conversation_id"], int)


@pytest.mark.parametrize(
    "status, expected",
    [
        ("new", ["свежий новый хвост", "старый новый хвост"]),
        ("open", ["взятый со сроком поздно", "взятый без срока"]),
        ("delegated", ["поручен со сроком рано"]),
        ("done", ["сделанный"]),
        ("dismissed", ["не задача"]),
    ],
)
def test_status_filter(client, status, expected):
    body = client.get("/ui/api/tails", params={"status": status}).json()
    assert texts(body["items"]) == expected


def test_all_statuses_and_limit(client):
    body = client.get("/ui/api/tails", params={"status": "all", "limit": 3}).json()
    assert len(body["items"]) == 3
    every = client.get("/ui/api/tails", params={"status": "all"}).json()
    assert len(every["items"]) == 7


def test_source_filter(client):
    pendant = client.get("/ui/api/tails", params={"source": "pendant"}).json()
    assert texts(pendant["items"]) == ["задача кулона"]
    assert pendant["items"][0]["source"] == "pendant"
    assert pendant["items"][0]["call_id"] is None
    assert pendant["counts"] == {"new": 0, "open": 1, "delegated": 0}
    both = client.get("/ui/api/tails", params={"source": "all"}).json()
    assert "задача кулона" in texts(both["items"])
    assert both["counts"]["open"] == 3


@pytest.mark.parametrize(
    "query", [{"status": "wip"}, {"source": "telegram"}, {"limit": 0}, {"limit": "много"}]
)
def test_bad_list_query_is_400(client, query):
    assert client.get("/ui/api/tails", params=query).status_code == 400


def tail_id(client, text: str) -> int:
    items = client.get("/ui/api/tails", params={"status": "all", "source": "all"}).json()
    return next(item["id"] for item in items["items"] if item["text"] == text)


@pytest.mark.parametrize(
    "action, status",
    [
        ("accept", "open"),
        ("dismiss", "dismissed"),
        ("delegate", "delegated"),
        ("done", "done"),
        ("reopen", "open"),
    ],
)
def test_actions_move_status(client, seeded, action, status):
    target = tail_id(client, "свежий новый хвост")
    response = client.post(f"/ui/api/tails/{target}/action", json={"action": action})
    assert response.status_code == 200
    item = response.json()["item"]
    assert item["id"] == target and item["status"] == status
    with Storage(seeded.db_path) as store:
        assert store.get_task(target)["triaged_at"] is not None


def test_reopen_returns_done_tail_to_work(client):
    target = tail_id(client, "сделанный")
    response = client.post(f"/ui/api/tails/{target}/action", json={"action": "reopen"})
    assert response.json()["item"]["status"] == "open"


def test_unknown_tail_is_404(client):
    response = client.post("/ui/api/tails/999999/action", json={"action": "accept"})
    assert response.status_code == 404


@pytest.mark.parametrize("body", [{"action": "eat"}, {"action": ""}, {}, {"action": 5}])
def test_unknown_action_is_400(client, body):
    target = tail_id(client, "свежий новый хвост")
    response = client.post(f"/ui/api/tails/{target}/action", json=body)
    assert response.status_code == 400


def test_cards_since_returns_finished_calls_oldest_first(client):
    body = client.get("/ui/api/cards", params={"since": 0}).json()
    assert [card["call_id"] for card in body["cards"]] == ["call-old-0001", "call-new-0002"]
    assert body["latest"] == pytest.approx(DAY + 5000)
    card = body["cards"][1]
    assert card["person"] == "Имя Второе"
    assert card["direction"] == "in"
    assert card["duration_s"] == 187
    assert card["started_at"] == pytest.approx(DAY + 3600)
    assert card["analysed_at"] == pytest.approx(DAY + 5000)
    assert card["summary"] == "итог звонка call-new-0002"
    assert texts(card["tails"]) == ["свежий новый хвост", "поручен со сроком рано"]
    assert set(card["tails"][0]) == TAIL_KEYS


def test_cards_are_strictly_after_since(client):
    body = client.get("/ui/api/cards", params={"since": DAY + 1000}).json()
    assert [card["call_id"] for card in body["cards"]] == ["call-new-0002"]
    empty = client.get("/ui/api/cards", params={"since": DAY + 5000}).json()
    assert empty["cards"] == []
    assert empty["latest"] == pytest.approx(DAY + 5000)


def test_cards_limit(client):
    body = client.get("/ui/api/cards", params={"since": 0, "limit": 1}).json()
    assert [card["call_id"] for card in body["cards"]] == ["call-old-0001"]
    assert body["latest"] == pytest.approx(DAY + 1000)


def test_device_status_answer_carries_new_tails_signal(client):
    body = client.post("/device/status", json={"uid": "phone-1"}).json()
    assert body["tails"] == {"new": 2, "open": 2, "cards_at": pytest.approx(DAY + 5000)}
    assert body["uid"] == "phone-1"  # прежние ключи на месте


def test_ui_status_carries_tails_signal(client):
    body = client.get("/ui/api/status").json()
    assert body["tails"] == {"new": 2, "open": 2, "cards_at": pytest.approx(DAY + 5000)}


def test_tails_signal_on_empty_base(settings):
    with TestClient(create_app(settings)) as client:
        body = client.post("/device/status", json={"uid": "phone-1"}).json()
    assert body["tails"] == {"new": 0, "open": 0, "cards_at": None}
