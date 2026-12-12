"""Fixed Derja wording built in code, so key facts never depend on model text."""

from .models import DocumentFields
from .normalize import normalize_amount, parse_date
# The guidance sentences are re-exported here, next to the other fixed wording.
from .paper_types import (  # noqa: F401
    GENERIC_BILL_STEPS,
    LETTER_NOTICE,
    MEDICAL_MESSAGE,
    RECEIPT_NOTICE,
    UNKNOWN_EMPTY, UNKNOWN_INTRO,
)


MONTHS = (
    "جانفي", "فيفري", "مارس", "أفريل", "ماي", "جوان",
    "جويلية", "أوت", "سبتمبر", "أكتوبر", "نوفمبر", "ديسمبر",
)
CURRENCY_WORDS = {"EUR": "أورو", "USD": "دولار"}
RETAKE_MESSAGES = {
    "too_dark": "الصورة ظلمة برشا، زيد ضو وعاود صوّر الورقة.",
    "blurry": "الصورة مش واضحة، ثبّت التليفون مليح وعاود صوّر الورقة.",
    "cut_off": "الورقة ما كملتش في الصورة، بعّد شوية وعاود صوّر الورقة.",
    "numbers_not_clear": "ما نجمتش نقرا الأرقام مليح، قرّب شوية وعاود صوّر الورقة.",
    "not_a_paper": "ما لقيتش ورقة في الصورة، عاود صوّر الورقة.",
}
# PLACEHOLDER WORDING: the issuer names must be checked by a native Derja speaker before release.
# The type labels and the guidance sentences are in paper_types.py.
# Issuers whose Arabic-script name is spoken; any other issuer is spoken as printed.
ISSUER_NAMES = {
    "STEG": "الستاغ",
    "SONEDE": "الصوناد",
    "ONAS": "الأونّاس",
    "Topnet": "توبنات",
    "Tunisie Telecom": "تونس تيليكوم",
    "Ooredoo": "أوريدو",
}
# PLACEHOLDER WORDING FOR A NATIVE SPEAKER: bill_label_derja and spoken_derja in
# data/procedures.json (the STEG, SONEDE, Topnet, Tunisie Telecom and Ooredoo entries) are fixed Derja that a native Derja speaker must review before
# release. They are spoken exactly as written: the model never writes or rephrases them.
# PLACEHOLDER WORDING: must be checked by a native Derja speaker. Spoken instead of any payment
# step when the printed deadline is before today. No phone number, fee or penalty is named.
OVERDUE_NOTICE = "الأجل هذا فات. اتّصل بالجهة اللي باعثة الورقة باش تعرف شنوة تعمل."
# PLACEHOLDER WORDING: must be checked by a native Derja speaker. The only answer /ask gives when
# the paper does not hold the information, or when a model answer cannot be trusted.
ASK_FALLBACK = "ما لقيتش الجواب في الورقة. اسأل الجهة اللي بعثتها."


def spoken_amount(amount_text: str) -> str:
    amount = normalize_amount(amount_text)
    if amount is None:
        return amount_text
    if amount.currency != "TND":
        return f"{amount.value:f} {CURRENCY_WORDS[amount.currency]}"
    dinars = int(amount.value)
    millimes = int((amount.value - dinars) * 1000)
    spoken = f"{dinars} دينار"
    return f"{spoken} و {millimes} مليم" if millimes else spoken


def spoken_date(deadline: str) -> str:
    iso = parse_date(deadline)
    if iso is None:
        return deadline
    year, month, day = (int(part) for part in iso.split("-"))
    return f"{day} {MONTHS[month - 1]} {year}"


def is_receipt(doc_type: str) -> bool:
    return doc_type.strip().casefold().replace(" ", "_") == "payment_receipt"


def spoken_issuer(issuer: str | None) -> str | None:
    return ISSUER_NAMES.get(issuer, issuer) if issuer else None


def _amount_and_deadline(fields: DocumentFields) -> str:
    # A letter may state no amount or no date: only what it states is said.
    text = ""
    if fields.amount:
        text += f" المبلغ {spoken_amount(fields.amount)}."
    if fields.deadline:
        text += f" آخر أجل {spoken_date(fields.deadline)}."
    return text


def build_unknown_sentence(fields: DocumentFields) -> str:
    """For a paper of unknown type: says so, then only what was read."""
    issuer = spoken_issuer(fields.issuer)
    source = f" من {issuer}." if issuer else ""
    facts = f"{source}{_amount_and_deadline(fields)}"
    return f"{UNKNOWN_INTRO}{facts}" if facts else UNKNOWN_EMPTY


def build_key_sentence(fields: DocumentFields, label: str) -> str:
    """Type, issuer (only if known), amount, date: the sentence the user must always hear first.

    [label] is the type's label_derja, or a procedure's bill_label_derja.
    """
    issuer = spoken_issuer(fields.issuer)
    source = f" من {issuer}" if issuer else ""
    if is_receipt(fields.doc_type):
        # The date is said only if the receipt shows one.
        amount = f" المبلغ {spoken_amount(fields.amount)}." if fields.amount else ""
        date = f" التاريخ {spoken_date(fields.date)}." if fields.date else ""
        return f"هاذا {label}{source}.{amount}{date} {RECEIPT_NOTICE}"
    return f"هاذي {label}{source}.{_amount_and_deadline(fields)}"
