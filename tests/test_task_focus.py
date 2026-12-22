"""Проверка итогового действия без персональных данных и вызовов модели."""

import json
from datetime import date

import pytest
from uzel.nlu import (
    CallResult,
    NluResult,
    store_call_result,
    store_result,
    strict_commitments,
    strict_items,
)
from uzel.storage import Storage
from uzel.tails import apply_action, list_tails, signal

DAY = date(2026, 12, 18)


def row(text, quote, **kw):
    return dict(text=text, quote=quote, owner="me", **kw)


def parse(data, src):
    return strict_commitments({"commitments": data}, src, DAY)


@pytest.mark.parametrize(
    "text,q,reply",
    [
        ("нажать стоп", "нажми сейчас стоп", "Я уже нажала"),
        ("переслать на почту", "Давай перешлю на почту", "Да не надо мне сейчас."),
        ("отправить акт", "Я отправлю акт", "Не отправляй, отменили."),
        ("снизить цену", "мы снижаем цену", "Это один из вариантов."),
        (
            "сделать работу за неделю",
            "могу за неделю примерно сделать",
            "Пока просто прикидываем.",
        ),
        ("send the file", "I'll send the file", "No need, it's already done."),
    ],
)
def test_answer_matters(text, q, reply):
    src = q + ".\n[13:07] " + reply
    assert not parse([row(text, q)], src)
    assert not strict_items({"kind": "work", "tasks": [row(text, q)]}, src, DAY)[1]


@pytest.mark.parametrize(
    "text,q,reply",
    [
        ("отправить акт", "Я отправлю акт", "Я уже нажала кнопку лифта."),
        ("отправить акт", "Завтра отправлю акт", "Не надо звонить, только напиши."),
        ("заказать лекарства", "Я закажу лекарства завтра", "Хорошо."),
        ("отменить встречу", "Завтра отменю встречу", "Хорошо."),
        ("передать план", "Я завтра передам план", "Про цену ещё думаем."),
        (
            "переслать проект",
            "Завтра перешлю проект",
            "Не надо. Стой, всё же перешли проект.",
        ),
    ],
)
def test_preserve_other_action(text, q, reply):
    out = parse([row(text, q, category="main")], q + ". " + reply)
    assert len(out) == 1 and out[0].bucket == "main"


@pytest.mark.parametrize(
    "text,q,expected",
    [
        ("заказать наггетсы", "Закажи наггетсы ещё пожалуйста", "personal"),
        ("подняться на второй этаж", "Сейчас поднимайся на второй этаж", "personal"),
        ("приготовить гуляш", "Я завтра приготовлю гуляш", "personal"),
        ("подготовить проект", "Я завтра подготовлю проект", "main"),
        ("предоставить информацию", "Давай сейчас я напишу", "review"),
        ("восстановить аккаунт", "У меня аккаунт украли", "review"),
        ("устранить неполадку до пятницы", "Я в больнице до пятницы", "review"),
    ],
)
def test_type(text, q, expected):
    out = parse([row(text, q)], q)
    assert out[0].bucket == expected
    if expected == "review":
        assert not out[0].due


def test_personal_and_unconfirmed_never_export(tmp_path):
    with Storage(tmp_path / "t.db") as st:
        c = st.open_conversation(uid="u", started_at=1, source="call")
        q = "Я приготовлю ужин завтра"
        raw = [
            row("приготовить ужин", q, category="personal"),
            row("уточнить меню", q, category="review"),
        ]
        assert store_call_result(st, c, CallResult("ok", parse(raw, q))) == 2
        assert store_call_result(st, c, CallResult("ok", parse(raw, q))) == 0
        assert signal(st)["new"] == 0
        assert not list_tails(st)["items"]
        assert {it["status"] for it in list_tails(st, status="all")["items"]} == {
            "review",
            "personal",
        }
        c2 = st.open_conversation(uid="u", started_at=3)
        tasks = strict_items({"kind": "work", "tasks": [raw[0]]}, q, DAY)[1]
        store_result(st, c2, NluResult(summary="ok", tasks=tasks))
        assert not st.unexported_tasks()
        assert not st.tasks_between()
        task = list_tails(st, status="personal", source="pendant")["items"][0]
        apply_action(st, task["id"], "accept")
        assert len(st.unexported_tasks()) == 1
        assert st.get_task(task["id"])["status"] == "open"


def test_duplicate_but_not_different_objects():
    q = "Я завтра отправлю договор и акт"
    out = parse(
        [
            row("отправить договор", q),
            row("Переслать договор.", q),
            row("отправить акт", q),
            dict(row("отправить договор", q), owner="them"),
        ],
        q,
    )
    assert len(out) == 3
    assert len({i.owner for i in out}) == 2


def test_keep_separate_dates():
    a = "Я отправлю отчёт завтра"
    b = "Я отправлю отчёт в понедельник"
    assert (
        len(parse([row("отправить отчёт", a), row("отправить отчёт", b)], a + ". " + b))
        == 2
    )


def test_untrusted_or_missing_markers():
    q = "Возможно обсудим проект"
    assert not parse([row("обсудить проект", q, category="skip")], q)
    assert parse([row("обсудить проект", q, category=["bad"])], q)[0].bucket == "review"


@pytest.mark.parametrize(
    "text,quote",
    [
        ("отправить акт", "Я отправлю акт. Нет, не надо."),
        ("отправить акт", "Я уже отправил акт."),
        ("нажать стоп", "Нажми стоп. Уже нажал."),
        ("отправить договор", "Да, отправлю договор. Отбой."),
    ],
)
def test_quote_may_include_resolution(text, quote):
    assert not parse([row(text, quote)], quote)


@pytest.mark.parametrize(
    "reply",
    [
        "Не надо отправлять договор.",
        "Не отправляй договор.",
        "Я отправил договор.",
        "Уже отправил договор, а акт ещё жду.",
    ],
)
def test_different_document(reply):
    q = "Я отправлю акт"
    out = parse([row("отправить акт", q)], q + ". " + reply)
    assert len(out) == 1 and out[0].bucket == "main"


def test_retraction_across_chunks():
    from types import SimpleNamespace

    from uzel.nlu import NluProcessor

    q = "Я завтра отправлю договор"
    replies = iter(
        [
            {"summary": "обещание", "commitments": [row("отправить договор", q)]},
            {"summary": "отказ", "commitments": []},
            {"summary": "отменили"},
        ]
    )

    class Router:
        def complete(self, messages, **kwargs):
            assert not kwargs["allow_cloud"]
            return SimpleNamespace(
                text=json.dumps(next(replies)), backend="local", model="test"
            )

    nlu = NluProcessor(Router(), max_chars=len(q) + 1)
    result = nlu.analyse_call(q + ".\nНет, не надо.", person=None, day=DAY)
    assert not result.commitments
    assert list(replies) == []


@pytest.mark.parametrize(
    "text,quote,reply,expected",
    [
        ("наклеить плёнку", "Я бы сам наклеил эту плёнку", "Понятно.", "review"),
        (
            "наклеить плёнку",
            "Может, попросить кого-нибудь наклеить плёнку",
            "Давай подумаем.",
            "review",
        ),
        ("найти чехол", "Я уже нашёл чехол", "Хорошо.", "skip"),
        (
            "подтвердить бронь",
            "Нужно подтвердить бронь",
            "Да, бронь подтверждена. Спасибо.",
            "skip",
        ),
        (
            "подтвердить бронь",
            "Хотел узнать, дошла ли бронь",
            "Всё в порядке, ждём вас.",
            "skip",
        ),
        (
            "подтвердить бронь",
            "Я завтра подтвержу бронь для группы",
            "Хорошо, будем ждать.",
            "main",
        ),
        ("отвезти лекарства", "Я сегодня отвезу лекарства", "Спасибо.", "main"),
        ("проверить смету", "Я бы проверил смету", "Ясно.", "review"),
        ("проверить смету", "Я проверю смету", "Уже оплатили доставку.", "main"),
        (
            "подписать договор",
            "Подписать договор надо завтра",
            "Акт уже подписан.",
            "main",
        ),
        (
            "проверить заявку",
            "Я проверю заявку",
            "Уже проверили, всё в порядке.",
            "skip",
        ),
        (
            "отправить акт",
            "Я отправлю акт",
            "Нет, не надо. Давайте лучше созвонимся завтра.",
            "skip",
        ),
        (
            "подготовить проект",
            "Я подготовлю проект",
            "Не нужно заниматься доставкой.",
            "main",
        ),
    ],
)
def test_discussion_vs_result(text, quote, reply, expected):
    from uzel.task_focus import classify

    assert classify(text, quote, quote + ". " + reply, category="main") == expected


@pytest.mark.parametrize(
    "text,quote,reply,expected",
    [
        ("найти пиццу", "Надо найти пиццу, ты найдёшь?", "Я поищу.", "personal"),
        (
            "проверить доставку",
            "Проверить доставку можем",
            "Это пока один из вариантов.",
            "skip",
        ),
        (
            "подключить оборудование",
            "Если закупите оборудование, тогда подключим",
            "Хорошо.",
            "review",
        ),
        (
            "приобрести оборудование",
            "Я до пятницы приобрету это оборудование",
            "Если будет нужен счёт, скажите.",
            "main",
        ),
        (
            "назначить встречу",
            "Давайте назначим встречу",
            "Хорошо, записали вас на вторник.",
            "skip",
        ),
        ("записаться на осмотр", "Завтра я запишусь на осмотр", "Спасибо.", "main"),
        (
            "передать исходники",
            "Мы всегда передаём исходники",
            "Так принято.",
            "review",
        ),
        ("передать исходники", "Исходники передам завтра", "Спасибо.", "main"),
        ("заказать продукты", "Я закажу продукты к ужину", "Спасибо.", "personal"),
        ("прислать номер счёта", "Я завтра пришлю номер счёта", "Хорошо.", "main"),
        ("заказать пиццу", "Если хочешь, можешь заказать пиццу", "Не знаю.", "review"),
        ("приготовить еду", "Можешь приготовить еду", "Ладно, сделаю.", "personal"),
    ],
)
def test_future_vs_general_practice(text, quote, reply, expected):
    from uzel.task_focus import classify

    assert classify(text, quote, quote + ". " + reply, category="main") == expected


@pytest.mark.parametrize(
    "phrase",
    [
        "[12:31] Номер занят. Оставьте со",
        "[09:12] Оставьте свои комментарии.",
        "[00:14] The number is busy. Please leave a message.",
    ],
)
def test_service_only_call_does_not_create_tasks(phrase):
    from uzel.nlu import NluProcessor

    result = NluProcessor(None, lang="ru").analyse_call(phrase, person=None)
    assert not result.commitments and "в расшифровке" in result.summary.lower()


def test_message_with_specific_request_is_processed():
    from types import SimpleNamespace

    from uzel.nlu import NluProcessor

    q = "Я завтра отправлю договор"

    class Router:
        def complete(self, messages, **kwargs):
            payload = {
                "summary": "обещание",
                "commitments": [row("отправить договор", q)],
            }
            return SimpleNamespace(
                text=json.dumps(payload), backend="local", model="test"
            )

    result = NluProcessor(Router()).analyse_call(
        "Номер занят. Оставьте сообщение.\n" + q, person=None
    )
    assert [i.text for i in result.commitments] == ["отправить договор"]
