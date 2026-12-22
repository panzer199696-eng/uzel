"""Ответ на уже названную дату сам по себе не создаёт второе поручение."""
from datetime import date

import pytest

from uzel.nlu import strict_commitments, strict_items

DAY = date(2026, 12, 16)

def parse(task, quote, source):
    return strict_commitments(
        {"commitments": [dict(owner="me", text=task, quote=quote)]}, source, DAY
    )

@pytest.mark.parametrize("task,quote,context", [
    ("подтвердить срок", "Хорошо, в пятницу", "Привезу накладные в пятницу."),
    ("согласовать дату поставки", "Ладно, тогда завтра", "Документы привезём завтра."),
    ("confirm the delivery date", "Okay, on Friday", "I'll bring the invoices on Friday."),
    ("подтвердить дату", "OK, on Friday", "I'll bring the invoices on Friday."),
])
def test_already_agreed(task, quote, context):
    assert not parse(task, quote, f"Виктор: {context}\nЯ: {quote}.")

@pytest.mark.parametrize("task,quote,context", [
    ("подтвердить срок", "Хорошо, в пятницу подтвержу срок", "В среду нужно позвонить."),
    ("подтвердить дату отгрузки", "Хорошо, в пятницу", "Сможешь подтвердить дату отгрузки?"),
    ("проверить накладные", "Хорошо, в пятницу", "Проверь накладные."),
    ("confirm the delivery date", "Okay, I'll confirm on Friday", "We need the date."),
    ("подтвердить дату", "Хорошо, в пятницу", "Подтверди дату отгрузки."),
    ("подтвердить срок", "Хорошо, в пятницу", "Я пришлю договор в пятницу. Подтверди срок."),
])
def test_keep_action(task, quote, context):
    assert parse(task, quote, f"Виктор: {context}\nЯ: {quote}.")

def test_promise_and_ack():
    src = "Виктор: Пятница подходит. Привезу накладные в пятницу.\nЯ: Хорошо, в пятницу."
    answer = {"commitments": [
        dict(text="привезти накладные", owner="them", quote="Привезу накладные в пятницу"),
        dict(text="подтвердить срок", owner="me", quote="Хорошо, в пятницу"),
    ]}
    kept = strict_commitments(answer, src, DAY)
    assert [(t.owner,t.due) for t in kept] == [("them","2026-12-18")]


@pytest.mark.parametrize("quote,expected", [
    ("Я привезу накладные завтра. Стоп, завтра склад закрыт. Привезу накладные в пятницу.", "2026-12-18"),
    ("Привезу накладные завтра. Точнее, привезу накладные в пятницу.", "2026-12-18"),
    ("I'll send the documents tomorrow. Actually, I'll send the documents on Friday.", "2026-12-18"),
    ("Привезу накладные завтра или в пятницу.", None),
    ("Привезу накладные завтра. Стоп, в пятницу заберу опалубку.", None),
    ("Привезу схему моста завтра. Стоп, проверю схему моста в пятницу.", None),
    ("Привезу накладные завтра. Стоп, в пятницу накладные не привезу.", None),
    ("Привезу накладные завтра. Стоп, привезу накладные в пятницу или в понедельник.", None),
])
def test_corrected_deadline(quote,expected):
    answer={"commitments":[dict(text="привезти накладные",owner="them",quote=quote,due="2026-12-19")]}
    assert strict_commitments(answer,quote,DAY)[0].due == expected


def test_decision_is_not_a_second_task():
    phrase="Ещё один кран заказывать не будем."
    item=dict(text="не заказывать дополнительный кран", quote=phrase)
    facts,tasks,_=strict_items(dict(kind="work",tasks=[item],decisions=[item]),phrase,DAY)
    assert len(facts)==1 and not tasks


@pytest.mark.parametrize("text,quote", [
    ("отменить заказ крана", "Позвони поставщику и отмени заказ крана."),
    ("не забыть отправить договор", "Не забудь отправить договор."),
    ("не заказывать дополнительный кран", "Не заказывай дополнительный кран до решения комиссии."),
])
def test_keep_explicit_order(text,quote):
    _,tasks,_=strict_items(dict(kind="work",tasks=[dict(text=text,quote=quote)]),quote,DAY)
    assert len(tasks)==1
