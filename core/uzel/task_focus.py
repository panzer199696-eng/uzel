"""Проверка результата разговора после извлечения цитат локальной моделью.

Второй слой консервативный: не решает за человека по теме звонка.
Явные отказы относятся к ближайшей реплике или к тому же результату.
"""

from __future__ import annotations

import re

SECONDARY = ("personal", "review", "filtered")
_TIMESTAMP = re.compile(
    r"\[\d{1,2}:\d\d(?::\d\d)?\]\s*(?:\[(?:Я|Собеседник|ME|OTHER)\])?", re.IGNORECASE
)
_TOKEN = re.compile(r"[^\W_]+")
_SEND = re.compile(
    r"^(?:отправ|перешл|пересл|пришл|присл|скин|вышл|высл|send$|forward$|sent$)"
)
# Только законченные формулировки, где нет результата, кроме самого согласия.
_EMPTY = re.compile(
    r"^(?:согласиться на дальнейшие действия|(?:дать|предоставить|сообщить|прислать) информацию|уточнить детали|посмотреть документы|сделать работу|пойти в указанное место|приехать в указанное время|перезвонить|дать ответ|check documents|provide information)$"
)
_HOME = re.compile(
    r"\b(?:наггетс\w*|гуляш\w*|комбо хит|nuggets|goulash)\b|"
    r"\b(?:приготов\w*|разогре\w*|зака[жз]\w*|купи\w*|найти|найд\w*) (?:нам |мне )?(?:еду|продукт(?:ы|ов) (?:к|на) (?:ужин|обед|завтрак)\w*|ужин\w*|обед\w*|завтрак\w*|пицц\w*|бургер\w*)\b|"
    r"\b(?:cook|order|make) (?:some |a )?(?:lunch|dinner|pizza|breakfast)\b"
)
_MOMENT = re.compile(
    r"\b(?:подним\w*|подня\w*|спуст\w*|пойд\w*|иди|идти|пройти|зайд\w*|зайти|подойти) (?:на |к |в |через )?(?:(?:\w+) )?(?:этаж\w*|двер\w*|подъезд\w*|навстречу)\b|"
    r"\b(?:нажм\w*|нажа\w*) (?:на )?(?:стоп|кнопк\w*)\b|"
    r"\b(?:go upstairs|press stop|come downstairs)\b"
)
_IMPORTANT = re.compile(
    r"\b(?:врач\w*|лекарств\w*|оплат\w*|договор\w*|вакцин\w*|заказчик\w*|поставк\w*|отчет\w*|смет\w*|счет\w*|презентаци\w*|invoice|medicine|doctor|contract|payment)\b"
)
_CONDITIONAL = re.compile(
    r"\b(?:я бы|мы бы|мог бы|могла бы|можно было бы|если хочешь|если хотите|может попросить|может быть|возможно|если бы|как вариант|подумаю|при желании|maybe|might|could possibly|what if)\b"
)
_PROPOSAL = re.compile(
    r"\b(?:один из вариантов|такие (?:вот )?(?:короче )?варианты|просто прикидываем|just an option|only an estimate)\b"
)
_ACK = re.compile(
    r"^(?:ну |да |нет |ладно |тогда |давай |спасибо |я |уже |это |все |нет спасибо )*"
)
_RETRACT = re.compile(
    r"^(?:(?:больше |уже )?не (?:надо|нужно|требуется|стоит)|отбой|отменяется|отменили|не надо больше|no need|never mind|forget it|cancel that)\b"
)
_OTHER = re.compile(
    r"\b(?:но|однако|передумал\w*|все таки|все же|наоборот|actually|on second thought)\b"
)
_SEND_DONE = re.compile(
    r"^(?:отправил\w*|переслал\w*|выслал\w*|скинул\w*|послал\w*|sent|forwarded)\b"
)
_STOP_SEND = re.compile(
    r"^не (?:отправля\w*|пересыла\w*|присыла\w*|скидыва\w*|высыла\w*)\b"
)
_DONE = re.compile(
    r"^(?:нашел|нашли|нашла|нашлось|наклеил\w*|приклеил\w*|нажал\w*|включил\w*|выключил\w*|сделал\w*|проверил\w*|перезвонил\w*|оплатил\w*|подписал\w*|позвонил\w*|отключил\w*|pressed|paid|signed|checked)\b"
)
_RISK = re.compile(
    r"\b(?:больниц\w*|больничн\w*|отпуске|командировке|in hospital|on vacation)\b"
)


def norm(text: str) -> str:
    return " ".join(_TOKEN.findall(_TIMESTAMP.sub(" ", text).lower().replace("ё", "е")))


def service_only(transcript: str) -> bool:
    """Только стандартная короткая фраза. Связный текст после неё требует разбора."""
    return (
        re.fullmatch(
            r"(?:номер занят(?: оставьте(?: со| сообщение| свое сообщение)?)?|"
            r"оставьте (?:свои комментарии|сообщение|голосовое сообщение)|"
            r"(?:the )?number is busy(?: (?:please )?leave a message)?)",
            norm(transcript),
        )
        is not None
    )


def key(text: str) -> str:
    """Различаем документы, номера, условия и предметы. Синонимы только у отправки."""
    words = norm(text).split()
    if words and _SEND.match(words[0]):
        words[0] = "send"
    return " ".join(words)


def _overlap(text: str, phrase: str) -> bool:
    a = {w[:4] for w in text.split() if len(w) >= 4}
    return bool(a.intersection(w[:4] for w in phrase.split() if len(w) >= 4))


def _after(source: str, quote: str) -> str:
    if not quote:
        return ""
    _, marker, right = (" " + norm(source) + " ").rpartition(" " + quote + " ")
    return right.strip() if marker else ""


def _same_object(task: str, rest: str) -> bool:
    """Не переносить отмену или выполнение на соседний предмет разговора."""
    rest = re.split(r"\b(?:но|а|зато|but)\b", rest, maxsplit=1)[0].strip()
    if not rest or re.match(
        r"^(?:это|его|ее|их|все|it|давай|он|она|спасибо|уже|сейчас|пока|больше|отменили|отбой)\b",
        rest,
    ):
        return True
    words = {w[:4] for w in task.split()[1:] if len(w) >= 3}
    return bool(words.intersection(w[:4] for w in rest.split()[:5] if len(w) >= 3))


def _declined(text: str, quote: str, after: str) -> bool:
    # Не превращаем отказ от другого действия в отмену текущего.
    answer = _ACK.sub("", after[:200], count=1)
    if not answer:
        return False
    if _OTHER.search(answer[:90]) and _overlap(text, answer[:120]):
        return False
    # Сообщение об уже принятой брони закрывает только вопрос о подтверждении.
    if re.search(r"\b(?:подтверд\w*|провер\w*|уточн\w*) (?:ли )?брон\w*", text):
        if re.search(
            r"\b(?:брон\w* (?:уже )?подтвержден\w*|подтвердили брон\w*)\b", answer[:90]
        ):
            return True
        if re.search(r"\b(?:дошл\w*|получили|хотел\w* узнать)\b", quote) and re.search(
            r"\b(?:ждем вас|будем (?:вас )?(?:ждать|ожидать)|дошл\w*)\b", answer[:150]
        ):
            return True
    if re.search(
        r"\b(?:назнач\w* (?:прием\w*|встреч\w*)|запис\w* на)\b", text
    ) and re.search(
        r"\b(?:записали вас|вас записали|встреча назначена|вы записаны|мы вас ждем)\b",
        answer[:95],
    ):
        return True
    if _PROPOSAL.search(answer[:90]) and re.search(
        r"\b(?:можем|можно|могу|снижаем|could|can|вариант)\b", quote
    ):
        return True
    neg = _RETRACT.match(answer)
    if neg:
        rest = answer[neg.end() :].strip()
        rest = re.sub(
            r"^(?:мне |нам |это |сейчас |пожалуйста |спасибо )*", "", rest + " "
        ).strip()
        if not rest or re.match(
            r"^(?:уже|сам|сама|давай|давайте|сейчас|все|я|мы|it|thanks|забей|забудь)\b",
            rest,
        ):
            return True
        verb, _, obj = rest.partition(" ")
        if verb.endswith(("ть", "ти", "ться")):
            return key(text).split()[0][:4] == key(verb)[:4] and _same_object(text, obj)
        return _same_object(text, rest)
    sending = key(text).startswith("send ")
    stop = _STOP_SEND.match(answer) if sending else None
    if stop:
        return _same_object(text, answer[stop.end() :])
    done = _SEND_DONE.match(answer) if sending else _DONE.match(answer)
    if not done:
        return False
    if (
        not sending
        and not (text.startswith("найти ") and done.group().startswith("наш"))
        and not _overlap(text, done.group())
        and not _overlap(quote, done.group())
    ):
        return False
    return _same_object(text, answer[done.end() :])


def unrelated_date(text: str, quote: str) -> bool:
    """Например, «я в отпуске до пятницы» не задаёт срок другого поручения."""
    return bool(_RISK.search(norm(quote)) and not _RISK.search(norm(text)))


def classify(text: str, quote: str, source: str, category=None) -> str:
    """Решаем по поручению и ответу. Сомнительное можно вернуть из «Уточнить»."""
    task = norm(text)
    q = norm(quote)
    hint = category.strip().lower() if isinstance(category, str) else ""
    if hint == "skip" or not task:
        return "skip"
    if _declined(task, q, _after(source, q)):
        return "skip"
    # Модель иногда включает ответ в саму цитату.
    parts = [norm(part) for part in re.split(r"[.!?\n]+", quote) if norm(part)]
    if parts and not task.startswith(("не ", "do not ")):
        if len(parts) > 1 and _declined(task, " ".join(parts[:-1]), parts[-1]):
            return "skip"
        if len(parts) == 1 and _declined(task, "", q):
            return "skip"
    if _PROPOSAL.search(q) and not re.search(
        r"\b(?:решили|согласовали|договорились|agreed)\b", q
    ):
        return "review"
    if (
        hint == "review"
        or (category is not None and hint not in ("main", "personal", "review"))
        or _EMPTY.fullmatch(task)
        or _CONDITIONAL.search(q)
    ):
        return "review"
    if re.match(r"^(?:если|допустим|предположим|in case|if)\b", q) or re.search(
        r"\b(?:мы всегда|как правило|обычно мы|мы обычно|we usually|we always)\b", q
    ):
        return "review"
    if _RISK.search(q) and not _RISK.search(task):
        return "review"
    if (
        _MOMENT.search(task)
        or _MOMENT.search(q)
        or _HOME.search(task)
        or _HOME.search(q)
    ) and not _IMPORTANT.search(task + " " + q):
        return "personal"
    if hint == "personal":
        return "personal"
    if re.search(
        r"\b(?:украли|угнали|сломался|сломалась|не работает|stolen|broken)\b", q
    ) and not re.search(
        r"\b(?:восстанов\w+|исправ\w+|провер\w+|почин\w+|закаж\w+|fix|restore|check)\b",
        q,
    ):
        return "review"
    if not _overlap(task, q) and re.search("[а-я]", task) and re.search("[а-я]", q):
        return "review"
    if re.search(r"\b(?:могу|можем|могли бы|could|can)\b", q) and not re.search(
        r"\b(?:давай|решили|договорились|сделаю|обещаю|agreed|will)\b", q
    ):
        return "review"
    return "main"
