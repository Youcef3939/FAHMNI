"""POST /ask: a question about one paper, answered only from the facts the app sends.

The model is told to use nothing else, and the code then checks every link, phone number, amount
and date of its answer against those facts, and every payment place or app it names. An answer that
fails the check is replaced by the fixed sentence. Other claims cannot be verified and rely on the
prompt. The question, the facts and the answer are never logged.
"""

import asyncio
import re
from decimal import Decimal, InvalidOperation
from uuid import uuid4

from .derja import ASK_FALLBACK
from .models import AskRequest, AskResponse
from .normalize import _MONTHS, _URL, _date_matches, _fold, _interpretations, normalize_text
from .observability import measure_step
from .paper_types import REFUSED_TYPES
from .providers import ProviderError, VisionProvider


MAX_ANSWER_CHARS = 400
MAX_ANSWER_SENTENCES = 2

_EMAIL = re.compile(r"\S+@\S+")
_NUM = r"\d{1,3}(?:[ .,]\d{3})+(?:[.,]\d{1,3})?|\d+(?:[.,]\d+)?"
_CURRENCIES = {
    "TND": r"دينار|دنانير|tnd\b|dt\b|d\.t\.?|د\.\s?ت|dinars?\b",
    "EUR": r"اورو|يورو|€|eur(?:os?)?\b",
    "USD": r"دولار|usd\b|\$|dollars?\b",
}
_MILLIME = r"مليم|millimes?\b"
_AMOUNT = re.compile(
    rf"(?<![\d.,])(?P<number>{_NUM})\s*(?:ال)?(?:"
    + "|".join(f"(?P<{code}>{words})" for code, words in _CURRENCIES.items())
    + rf")(?:\s*و?\s*(?P<millimes>\d{{1,3}})\s*(?:{_MILLIME}))?"
)
_MILLIMES_ONLY = re.compile(rf"(?<![\d.,])(?P<millimes>\d+)\s*(?:{_MILLIME})")
# A money word that is left once the checked amounts are removed: an amount written in words.
_MONEY_WORD = re.compile("|".join([*_CURRENCIES.values(), _MILLIME, "فرنك", "مليون", "ملاين", "ملايين"]))
# A space joins digit groups only as in a phone number or thousands ("71 123 456").
_SEQUENCE = re.compile(r"\d+(?:[.,\-/]\d+| \d{2,3}(?!\d))*")
_DAY_MONTH = re.compile(r"(?<![\d/])(\d{1,2})(?:er)?\s+([^\W\d_]+)")
_DAY_SLASH_MONTH = re.compile(r"(?<![\d/.])(\d{1,2})/(\d{1,2})(?![\d/.])")
# Also ordinary Derja words ("ماي تي تي" is the My TT app), so only "شهر ماي" counts as May.
_AMBIGUOUS_MONTHS = {"ماي", "mai", "may"}
_LARGE_NUMBER_WORDS = frozenset(
    _fold(word)
    for word in (
        "عشرين ثلاثين تلاثين أربعين خمسين ستين سبعين ثمانين تمانين تسعين مية ميا مائة ماية "
        "ميتين مايتين مائتين تلتمية ربعمية خمسمية ستمية سبعمية تمنمية ثمنمية تسعمية ألف ألفين آلاف"
    ).split()
)
_SMALL_NUMBER_WORDS = frozenset(
    _fold(word)
    for word in (
        "صفر واحد زوز اثنين ثنين ثلاثة تلاثة أربعة خمسة ستة سبعة ثمانية تمنية تسعة عشرة "
        "حداش اثناش طناش ثلطاش أربعطاش خمسطاش سطاش سبعطاش ثمنطاش تسعطاش"
    ).split()
)


# A payment place or app the answer may name, and the words in the facts that allow it.
_PLACES = (
    (r"بوسط|البريد", r"post|بوسط|البريد"),
    (r"شباك|شبابيك|وكال[ةه]|فرع|مكتب", r"counter|agency|office|desk|branch|شباك|شبابيك|وكال|مكتب"),
    (r"(?<!\w)(?:ال|بال|في ال)?بنك", r"bank|بنك"),
    (r"دي ?17|d17", r"d17|دي ?17"),
    (r"باي ?سمارت|paysmart", r"paysmart|باي ?سمارت"),
    (r"ماي تي تي|my ?tt", r"my ?tt|ماي تي تي"),
    (r"ماي ?أ?اوريدو|my ?ooredoo", r"my ?ooredoo|ماي اوريدو"),
    (r"مغاز|حانوت|كشك|قباضة|بلدية|معتمدية|صيدلية", r"مغاز|حانوت|كشك|قباضة|بلدية|معتمدية|صيدلية"),
)


def _plain(text: str) -> str:
    """ASCII digits, lower case, no vowel marks, accents or tatweel, one form of alef."""
    return _fold(normalize_text(text)).replace("ـ", "")


def _without_prefix(word: str, known) -> str:
    """``word``, or what follows an attached و / ب / ل / ف if only that is in ``known``."""
    if word not in known and word[:1] in "وبلف" and word[1:] in known:
        return word[1:]
    return word


def _number_key(token: str) -> Decimal | str:
    compact = token.replace(" ", "").replace("-", "").replace(",", ".")
    try:
        return Decimal(compact)
    except InvalidOperation:  # several separators: compared as written
        return compact


def _blank(pattern: re.Pattern, text: str, accept) -> str | None:
    """``text`` without the matches of ``pattern``, or None if ``accept`` refuses one of them."""
    for match in reversed(list(pattern.finditer(text))):
        verdict = accept(match)
        if verdict is False:
            return None
        if verdict:
            text = text[: match.start()] + " " + text[match.end() :]
    return text


def _amount_of(match: re.Match) -> tuple[Decimal, str] | None:
    groups = match.groupdict()
    millimes = Decimal(groups.get("millimes") or 0) / 1000
    if groups.get("number") is None:
        return millimes, "TND"
    readings = _interpretations(groups["number"])
    if not readings:
        return None
    currency = next(code for code in _CURRENCIES if groups[code])
    return readings[0] + millimes, currency


class _Facts:
    """What the answer may mention, read from the input one item at a time."""

    def __init__(self, texts: list[str], amount: str | None) -> None:
        self.links: set[str] = set()
        self.dates: set[str] = set()
        self.day_months: set[tuple[int, int]] = set()
        self.amounts: set[tuple[Decimal, str]] = set()
        self.numbers: set[Decimal | str] = set()
        self.words: set[str] = set()
        for text in map(_plain, texts):
            self.links.update(_links(text))
            matches = _date_matches(text)
            for match, iso in sorted(matches, key=lambda m: m[0].start(), reverse=True):
                year, month, day = (int(part) for part in iso.split("-"))
                self.dates.add(iso)
                self.day_months.add((day, month))
                self.numbers.add(Decimal(year))
                text = text[: match.start()] + " " + text[match.end() :]
            for pattern in (_AMOUNT, _MILLIMES_ONLY):
                self.amounts.update(filter(None, map(_amount_of, pattern.finditer(text))))
            for token in _SEQUENCE.findall(text):
                self.numbers.add(_number_key(token))
                if sum(c.isdigit() for c in token) < 8:  # not a phone number: its parts count too
                    self.numbers.update(map(_number_key, token.split(" ")))
            self.words.update(re.findall(r"[^\W\d_]+", text))
        # The amount field may come without a currency word.
        plain_amount = _plain(amount or "")
        first = re.search(_NUM, plain_amount)
        if first and _interpretations(first.group()):
            currency = next(
                (c for c, words in _CURRENCIES.items() if re.search(words, plain_amount)), "TND"
            )
            self.amounts.add((_interpretations(first.group())[0], currency))


def _links(text: str) -> list[str]:
    return [m.group().rstrip(".,;:!?؟،)") for p in (_EMAIL, _URL) for m in p.finditer(text)]


def uses_only_input_facts(answer: str, texts: list[str], amount: str | None) -> bool:
    """False if the answer has a link, phone number, amount or date that is not in the input."""
    facts = _Facts(texts, amount)
    text = _plain(answer)
    known = " ".join(map(_plain, texts))
    for named, evidence in _PLACES:
        if re.search(_plain(named), text) and not re.search(_plain(evidence), known):
            return False
    for link in _links(text):
        if link not in facts.links:
            return False
        text = text.replace(link, " ")

    dates = _date_matches(text)
    if any(iso not in facts.dates for _, iso in dates):
        return False
    for match, _ in sorted(dates, key=lambda m: m[0].start(), reverse=True):
        text = text[: match.start()] + " " + text[match.end() :]

    def day_month(match: re.Match):
        name = _without_prefix(match.group(2), _MONTHS)
        if name not in _MONTHS:
            return None
        return (int(match.group(1)), _MONTHS[name]) in facts.day_months

    def day_slash_month(match: re.Match):
        return (int(match.group(1)), int(match.group(2))) in facts.day_months

    def amount_match(match: re.Match):
        return _amount_of(match) in facts.amounts

    for pattern, accept in (
        (_DAY_MONTH, day_month),
        (_DAY_SLASH_MONTH, day_slash_month),
        (_AMOUNT, amount_match),
        (_MILLIMES_ONLY, amount_match),
    ):
        text = _blank(pattern, text, accept)
        if text is None:
            return False

    if _MONEY_WORD.search(text):
        return False
    if any(_number_key(token) not in facts.numbers for token in _SEQUENCE.findall(text)):
        return False
    return _words_are_safe(re.findall(r"[^\W\d_]+", text), facts)


def _words_are_safe(words: list[str], facts: _Facts) -> bool:
    """Month names and numbers spelled out in words."""
    months = {int(iso.split("-")[1]) for iso in facts.dates}
    number_words = _LARGE_NUMBER_WORDS | _SMALL_NUMBER_WORDS
    run = 0
    for index, word in enumerate(words):
        previous = words[index - 1] if index else ""
        name = _without_prefix(word, _MONTHS)
        if name in _MONTHS:
            if _without_prefix(previous, number_words) in number_words:
                return False  # a date in words cannot be checked
            if (name not in _AMBIGUOUS_MONTHS or previous.endswith("شهر")) and _MONTHS[name] not in months:
                return False
        number = _without_prefix(word, number_words)
        if number in _LARGE_NUMBER_WORDS and word not in facts.words:
            return False
        run = run + 1 if number in number_words else 0
        if run >= 4:  # a phone number read out
            return False
    return True


def _shorten(answer: str) -> str:
    """At most two whole sentences within the length limit ('' if not even one fits)."""
    sentences = re.split(r"(?<=[.!?؟])\s+", " ".join(answer.split()))[:MAX_ANSWER_SENTENCES]
    while sentences and len(" ".join(sentences)) > MAX_ANSWER_CHARS:
        sentences.pop()
    return " ".join(sentences)


async def answer_question(
    provider: VisionProvider, request: AskRequest, timeout_s: float
) -> AskResponse:
    fallback = AskResponse(answer=ASK_FALLBACK, grounded=False)
    # Medical and identity papers are never stored; refuse here too so one is never sent on.
    if (request.fields.type or "").casefold() in REFUSED_TYPES:
        return fallback
    fields = request.fields.model_dump()
    try:
        async with measure_step(str(uuid4()), "ask"):
            result = await asyncio.wait_for(
                provider.ask(request.question, fields, request.steps), timeout_s
            )
    except (ProviderError, asyncio.TimeoutError):
        return fallback
    answer = _shorten(result.answer)
    texts = [value for value in (*fields.values(), *request.steps) if value]
    if not (result.grounded and answer and uses_only_input_facts(answer, texts, request.fields.amount)):
        return fallback
    return AskResponse(answer=answer, grounded=True)
