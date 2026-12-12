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
READ_ONLY_NOTICE = "عندنا الخطوات الرسمية كان لفواتير STEG."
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


def build_key_sentence(fields: DocumentFields) -> str:
    """Type, issuer, amount, date: the sentence the user must always hear first."""
    label = TYPE_LABELS.get(fields.doc_type.strip().casefold().replace(" ", "_"), DEFAULT_TYPE_LABEL)
    if is_receipt(fields.doc_type):
        return (
            f"هاذا {label} من {fields.issuer}. "
            f"المبلغ {spoken_amount(fields.amount or '')}. "
            f"التاريخ {spoken_date(fields.date or '')}. "
            f"{RECEIPT_NOTICE}"
        )
    return (
        f"هاذي {label} من {fields.issuer}. "
        f"المبلغ {spoken_amount(fields.amount or '')}. "
        f"آخر أجل {spoken_date(fields.deadline or '')}."
    )
