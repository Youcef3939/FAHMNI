"""Fixed Derja wording built in code, so key facts never depend on model text."""

from .models import DocumentFields
from .normalize import normalize_amount, parse_date


TYPE_LABELS = {
    "utility_bill": "فاتورة",
    "payment_receipt": "وصل خلاص",
    "tax_notice": "ورقة جباية",
    "court_document": "ورقة محكمة",
    "bank_letter": "ورقة من البنك",
    "medical": "ورقة طبية",
    "administrative_letter": "ورقة إدارية",
}
DEFAULT_TYPE_LABEL = "ورقة"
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
# PLACEHOLDER WORDING: every Derja sentence in this block (the two fixed messages, the
# issuer names and the generic bill steps) must be checked by a native Derja speaker before
# release. None of it contains anything read from the paper.
MEDICAL_MESSAGE = (
    "هاذي ورقة طبية. أنا ما نشرحش النتائج الطبية، اسأل الطبيب ولا الصيدلي متاعك."
)
UNSUPPORTED_MESSAGE = "هاذا النوع من الأوراق مازال ما نجمش نقراه."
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
# Spoken after the key facts of any bill that has no verified procedure of its own. Generic
# on purpose: no payment place, fee, penalty or phone number is ever named.
GENERIC_BILL_STEPS = (
    "ادفع قبل آخر أجل. خلّي الوصل عندك. "
    "كان ما تنجمش تخلّص، اتصل بالجهة اللي باعثة الفاتورة على النومرو المكتوب في الفاتورة."
)
# PLACEHOLDER WORDING: must be checked by a native Derja speaker. Spoken instead of any payment
# step when the printed deadline is before today. No phone number, fee or penalty is named.
OVERDUE_NOTICE = "الأجل هذا فات. اتّصل بالجهة اللي باعثة الورقة باش تعرف شنوة تعمل."
# PLACEHOLDER WORDING: must be checked by a native Derja speaker. The only answer /ask gives when
# the paper does not hold the information, or when a model answer cannot be trusted.
ASK_FALLBACK = "ما لقيتش الجواب في الورقة. اسأل الجهة اللي بعثتها."
# PLACEHOLDER WORDING: must be checked by a native Derja speaker. Spoken after a letter that does
# not state both an amount and a date: nothing about paying.
LETTER_NOTICE = "اتّصل بالجهة اللي باعثة الورقة باش تعرف شنوة تعمل."
RECEIPT_NOTICE = "الخلاص تمّ من قبل. خلّي الوصل عندك."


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


def build_key_sentence(fields: DocumentFields, bill_label: str | None = None) -> str:
    """Type, issuer (only if known), amount, date: the sentence the user must always hear first.

    [bill_label] (a procedure's bill_label_derja, e.g. "فاتورة ماء") replaces the generic word for a
    utility bill only.
    """
    doc_type = fields.doc_type.strip().casefold().replace(" ", "_")
    label = TYPE_LABELS.get(doc_type, DEFAULT_TYPE_LABEL)
    if bill_label and doc_type == "utility_bill":
        label = bill_label
    issuer = spoken_issuer(fields.issuer)
    source = f" من {issuer}" if issuer else ""
    if is_receipt(fields.doc_type):
        return (
            f"هاذا {label}{source}. "
            f"المبلغ {spoken_amount(fields.amount or '')}. "
            f"التاريخ {spoken_date(fields.date or '')}. "
            f"{RECEIPT_NOTICE}"
        )
    sentence = f"هاذي {label}{source}."
    # A letter may state no amount or no date: only what it states is said.
    if fields.amount:
        sentence += f" المبلغ {spoken_amount(fields.amount)}."
    if fields.deadline:
        sentence += f" آخر أجل {spoken_date(fields.deadline)}."
    return sentence
