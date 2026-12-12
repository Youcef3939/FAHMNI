"""What the paper itself says to do, for a sender that has no sourced procedure.

The model only quotes the paper. A quote is kept only if it is found word for word in the text read
from the paper, and what is then said is fixed Derja chosen by the words of that quote: nothing
from the paper is ever spoken, so no phone number, address, website or amount can come with it.
This is not an official procedure, and the sentence says so.

PLACEHOLDER WORDING: every Derja sentence in this file must be checked by a native Derja speaker
before release. The app recognises PAYS by its first words (paper_says_pay in strings.xml).
"""

import re

from .normalize import _fold, normalize_text


INTRO = "الورقة تقول:"
PAY = "تنجّم تخلّص"
# In the order they are said.
PLACES = {
    "counter": "في الشبّاك",
    "online": "على الإنترنت",
    "post": "في البوسطة",
    "bank": "في البنك",
}
OR = " ولا "
LATE_PENALTY = "إذا تأخّرت، يزيدو في المبلغ."
LATE_CUT = "إذا ما خلّصتش، ينجّمو يقصّو الخدمة."
AND = "و"
NOT_OFFICIAL = "هاذا من الورقة، موش من مصدر رسمي."

# Matched on lower-case words without accents, with one form of alef and no punctuation.
_PAY_WORDS = re.compile(
    r"\b(?:paiements?|payer|payez|payable|reglements?|regler|reglez|versements?|verser|virement)\b"
    r"|خلاص|خلص|دفع|تسديد"
)
# Where a payment can be made. Each needs a word about paying on the same or the line before.
_PLACE_WORDS = {
    "counter": re.compile(r"\bguichets?\b|\bagences?\b|شباك|شبابيك|وكالة|وكاله"),
    "online": re.compile(
        r"\b(?:en ligne|par internet|sur internet)\b|على الخط|(?:عبر|على) الانترنت|بالانترنت"
    ),
    "post": re.compile(r"\b(?:bureaux? de poste|a la poste|la poste)\b|البريد|البوسطة|البوسطه"),
    "bank": re.compile(r"\bbanques?\b|\bvirement\b|البنك|بنكي"),
}
_PENALTY = re.compile(r"\b(?:majorations?|penalites?|amende)\b|غرامة|غرامه|خطية|خطيه|زيادة|زياده")
_CUT = re.compile(r"\b(?:coupure|suspension|resiliation|interruption)\b|قطع|انقطاع")
_LATE = re.compile(
    r"\b(?:retard|au dela|passe ce delai|apres (?:le|la|cette|ce)|depassement|a defaut"
    r"|non paiement|non reglement)\b|تاخير|تاخر|عدم الخلاص|عدم الدفع|بعد (?:الاجل|اجل|التاريخ)"
)
# A line that denies something, or is about claims and not about paying: nothing is taken from it.
_NOT_AN_ACTION = re.compile(
    r"\b(?:ne|n|pas|aucune?|sans|sauf|jamais|non(?! (?:paiement|reglement|paye))"
    r"|reclamations?|renseignements?|contester|contestation)\b"
    r"|(?<!\w)(?:لا|ليس|بدون|دون|غير|اعتراض|استفسار)(?!\w)"
)


def _words(text: str) -> str:
    return " ".join(re.sub(r"[\W_]+", " ", _fold(normalize_text(text))).split())


def _covering_lines(quote: str, lines: list[str]) -> list[tuple[str, str]]:
    """(the lines that hold the quote, the line before them) for every place it is printed."""
    joined = f" {' '.join(lines)} "
    ends, total = [], 0
    for line in lines:
        total += len(line) + 1
        ends.append(total)

    def line_of(position: int) -> int:
        return next(i for i, end in enumerate(ends) if position < end)

    found = []
    for match in re.finditer(rf"(?<= ){re.escape(quote)}(?= )", joined):
        first, last = line_of(match.start() - 1), line_of(match.end() - 2)
        found.append((" ".join(lines[first : last + 1]), lines[first - 1] if first else ""))
    return found


def grounded_actions(quotes: list[str], ocr_text: str) -> set[str]:
    """The actions the paper states. A quote that is not printed on the paper is dropped."""
    lines = [words for words in map(_words, ocr_text.splitlines()) if words]
    actions: set[str] = set()
    for quote in filter(None, map(_words, quotes)):
        for around, before in _covering_lines(quote, lines):
            if _NOT_AN_ACTION.search(around):
                continue
            if _PAY_WORDS.search(around) or _PAY_WORDS.search(before):
                actions.update(k for k, words in _PLACE_WORDS.items() if words.search(quote))
            if _LATE.search(around) or _LATE.search(before):  # a sentence may wrap
                if _PENALTY.search(quote):
                    actions.add("penalty")
                if _CUT.search(quote):
                    actions.add("cut")
    return actions


def paper_sentence(quotes: list[str], ocr_text: str) -> str | None:
    """"The paper says: ..." from the grounded quotes, or None when there is nothing to say."""
    actions = grounded_actions(quotes, ocr_text)
    places = [text for key, text in PLACES.items() if key in actions]
    said = [f"{PAY} {OR.join(places)}."] if places else []
    for key, text in (("penalty", LATE_PENALTY), ("cut", LATE_CUT)):
        if key in actions:
            said.append(f"{AND}{text}" if said else text)
    return f"{INTRO} {' '.join(said)} {NOT_OFFICIAL}" if said else None
