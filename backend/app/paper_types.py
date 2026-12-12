"""The paper types: one table, and the code rules that can overrule the model's pick.

The model only picks an id from this table and extracts fields. Everything said about a type is
fixed text from here.

PLACEHOLDER WORDING: every label and Derja sentence in this file must be checked by a native
Derja speaker before release. None of it contains anything read from a paper, and no sentence
names a place, a fee or a number.
"""

import re
import unicodedata
from dataclasses import dataclass
from typing import Literal

from .normalize import normalize_text


GENERIC_BILL_STEPS = (
    "ادفع قبل آخر أجل وخلّي الوصل عندك، وكان ما تنجمش تخلّص اتصل بالجهة اللي باعثة الفاتورة "
    "على النومرو المكتوب في الفاتورة."
)
# Also used when a bill lacks an amount or a date: nothing about paying.
LETTER_NOTICE = "اتّصل بالجهة اللي باعثة الورقة باش تعرف شنوة تعمل."
RECEIPT_NOTICE = "الخلاص تمّ من قبل، خلّي الوصل عندك."
CONTRACT_NOTICE = "ما تصحّح على شي قبل ما يقراهولك حد تثق فيه."
MEDICAL_MESSAGE = (
    "هاذي ورقة طبية، أنا ما نشرحش النتائج الطبية، اسأل الطبيب ولا الصيدلي متاعك."
)
IDENTITY_MESSAGE = "هاذي ورقة هوية، أنا ما نشرحهاش وما نخبّيهاش."
# Said before the facts of a paper whose type is not known.
UNKNOWN_INTRO = "ما عرفتش نوع الورقة بالضبط، وهاذي المعلومات اللي قريتها."
# When there is nothing to say after it (no sender, amount or date). PLACEHOLDER: to be reviewed.
UNKNOWN_EMPTY = "ما عرفتش نوع الورقة بالضبط، وما لقيتش فيها مبلغ ولا أجل."

Mode = Literal["full", "read_only", "refuse"]


@dataclass(frozen=True)
class PaperType:
    id: str
    label_derja: str
    mode: Mode
    # Without these a paper of this type is not completely read.
    required: tuple[str, ...]
    guidance: str
    # The value of fields.doc_type: the older, coarser names that the app and procedures.json use.
    legacy_doc_type: str


_BILL = ("amount", "deadline")

PAPER_TYPES: dict[str, PaperType] = {
    row.id: row
    for row in (
        PaperType("electricity_gas_bill", "فاتورة ضو", "full", _BILL, GENERIC_BILL_STEPS, "utility_bill"),
        PaperType("water_bill", "فاتورة ماء", "full", _BILL, GENERIC_BILL_STEPS, "utility_bill"),
        PaperType("telecom_internet_bill", "فاتورة تيليفون وانترنت", "full", _BILL, GENERIC_BILL_STEPS, "utility_bill"),
        PaperType("sanitation_bill", "فاتورة تطهير", "full", _BILL, GENERIC_BILL_STEPS, "utility_bill"),
        PaperType("other_bill", "فاتورة", "full", _BILL, GENERIC_BILL_STEPS, "utility_bill"),
        PaperType("payment_receipt", "وصل خلاص", "full", ("amount",), RECEIPT_NOTICE, "payment_receipt"),
        PaperType("tax_notice", "ورقة جباية", "read_only", (), LETTER_NOTICE, "tax_notice"),
        PaperType("social_security_letter", "ورقة من الضمان الاجتماعي", "read_only", (), LETTER_NOTICE, "administrative_letter"),
        PaperType("bank_notice", "ورقة من البنك", "read_only", (), LETTER_NOTICE, "bank_letter"),
        PaperType("insurance_notice", "ورقة من التأمين", "read_only", (), LETTER_NOTICE, "administrative_letter"),
        PaperType("court_notice", "ورقة محكمة", "read_only", (), LETTER_NOTICE, "court_document"),
        PaperType("municipal_notice", "ورقة من البلدية", "read_only", (), LETTER_NOTICE, "administrative_letter"),
        PaperType("traffic_fine", "خطية مرور", "read_only", (), LETTER_NOTICE, "administrative_letter"),
        PaperType("school_university_letter", "ورقة من المدرسة ولا الجامعة", "read_only", (), LETTER_NOTICE, "administrative_letter"),
        PaperType("contract_or_lease", "ورقة عقد ولا كراء", "read_only", (), CONTRACT_NOTICE, "administrative_letter"),
        PaperType("administrative_letter", "ورقة إدارية", "read_only", (), LETTER_NOTICE, "administrative_letter"),
        PaperType("medical", "ورقة طبية", "refuse", (), MEDICAL_MESSAGE, "medical"),
        PaperType("identity_document", "ورقة هوية", "refuse", (), IDENTITY_MESSAGE, "identity_document"),
        PaperType("unknown", "ورقة", "read_only", (), LETTER_NOTICE, "other"),
    )
}
UNKNOWN = PAPER_TYPES["unknown"]
REFUSED_TYPES = frozenset(row.id for row in PAPER_TYPES.values() if row.mode == "refuse")

# A bill or receipt from one of these companies can only be of one kind, whatever the model said.
ISSUER_TYPES = {
    "STEG": "electricity_gas_bill",
    "SONEDE": "water_bill",
    "ONAS": "sanitation_bill",
    "Topnet": "telecom_internet_bill",
    "Tunisie Telecom": "telecom_internet_bill",
    "Ooredoo": "telecom_internet_bill",
    "Orange": "telecom_internet_bill",
}


def paper_type(model_type: str) -> PaperType:
    """The row for the model's doc_type; anything not in the table is unknown."""
    key = model_type.strip().casefold().replace(" ", "_").replace("-", "_")
    return PAPER_TYPES.get(key, UNKNOWN)


def resolve_type(picked: PaperType, issuer: str | None, ocr_text: str) -> PaperType:
    """The model's pick, corrected by the issuer, by the proof a receipt needs and by a paid stamp.

    ``issuer`` is the canonical name from issuers.resolve_issuer. A refused type is never
    overridden.
    """
    if picked.mode == "refuse":
        return picked
    receipt = picked.id == "payment_receipt"
    if receipt and has_payment_proof(ocr_text):
        return picked
    if issuer in ISSUER_TYPES:
        kind = PAPER_TYPES[ISSUER_TYPES[issuer]]
    else:
        kind = PAPER_TYPES["other_bill"] if receipt else picked
    # A bill stamped as paid is never announced as one to pay, whatever the model called it.
    if kind.required == _BILL and has_paid_stamp(ocr_text):
        return PAPER_TYPES["payment_receipt"]
    return kind


# ------------------------------------------------------------------- proof of payment
# The patterns below run on text without accents or Arabic diacritics (so أ and آ are ا).

_STAMP = r"(?:payee?|acquittee?|paid|مدفوعة?|خالصة?|تم الخلاص|تم الدفع)"
# A line that holds only stamp words, possibly with a date.
_STAMP_LINE = re.compile(
    rf"[\W_]*{_STAMP}(?:[\W_]+{_STAMP})*(?:\s*(?:le|on|بتاريخ)?\s*:?\s*\d[\d/.\- ]*)?[\W_]*"
)
# A stamp transcribed in the middle of other text: only in capitals, and not part of a phrase.
_CAPITAL_STAMP = re.compile(
    r"(?<!\w)(?<!MONTANT )(?<!DEJA )(?<!NON )(?<!ENCORE )(?<!ETRE )(?<!SERA )"
    r"(?:PAYEE?|PAID|ACQUITTEE?)(?!\w)(?! PAR)"
)
_NOTHING_LEFT_TO_PAY = re.compile(r"reste a payer\s*:?\s*0+(?:[.,]0+)?(?![\d.,])")
_AMOUNT_DUE = re.compile(
    r"\ba (?:payer|regler)\b|date limite|echeance|dernier delai|\bavant le\b"
    r"|اخر اجل|المبلغ المطلوب|المبلغ الواجب|الواجب دفعه|قبل تاريخ"
)
_PAYMENT_SLIP = re.compile(r"bulletin|\bccp\b|\btalon\b|\bcoupon\b|\bmandat\b|avis de (?:paiement|versement)|قسيمة")
_NOT_PROOF = re.compile(
    r"(?<!\w)(?:non|pas|deja|sera|etre|غير)\s+(?:encore\s+)?(?:payee?|مدفوعة?)(?!\w)|\bpayee? par\b"
)
_PROOF_WORDS = re.compile(
    rf"(?<!\w)(?:{_STAMP}|paiement (?:effectue|integral)|date (?:de|du) paiement|regle le"
    r"|تاريخ الخلاص|تاريخ الدفع|recu|quittance|encaissement|وصل (?:ال)?(?:خلاص|استلام|دفع))(?!\w)"
)


def _without_accents(text: str) -> str:
    decomposed = unicodedata.normalize("NFKD", text)
    return "".join(ch for ch in decomposed if not unicodedata.combining(ch))


_DIGIT = re.compile(r"\d")
_FULL_DATE = re.compile(r"\d{1,2}[/.\-]\d{1,2}[/.\-]\d{2,4}")
_STILL_TO_PAY = re.compile(r"reste a payer\s*:?\s*(?=[\d.,]*[1-9])\d")


def has_paid_stamp(ocr_text: str) -> bool:
    """True only for a paid stamp: stricter than has_payment_proof, so that a bill's own lines
    ("Payé : 0,000", "Reste à payer : 10") never turn it into a receipt."""
    plain = [_without_accents(normalize_text(line)) for line in ocr_text.splitlines()]
    if _STILL_TO_PAY.search(" ".join(plain).casefold()):
        return False
    for line in plain:
        folded = line.casefold()
        if _STAMP_LINE.fullmatch(folded) and (not _DIGIT.search(folded) or _FULL_DATE.search(folded)):
            return True
        stamp = _CAPITAL_STAMP.search(line)
        if stamp and not re.match(r"\s*:\s*\d", line[stamp.end():]):
            return True
    return False


def has_payment_proof(ocr_text: str) -> bool:
    """True only if the paper shows that the payment was already made.

    A paid stamp is proof on any paper. Without one, a paper that asks for an amount or carries
    a payment slip is a bill: the words printed on a slip (reçu, وصل) never make it a receipt.
    When in doubt the answer is False, so nobody is wrongly told that a bill is paid.
    """
    plain = [_without_accents(normalize_text(line)) for line in ocr_text.splitlines()]
    lines = [line.casefold() for line in plain]
    if any(_STAMP_LINE.fullmatch(line) for line in lines):
        return True
    if any(_CAPITAL_STAMP.search(line) for line in plain):
        return True
    text = _NOTHING_LEFT_TO_PAY.sub(" ", " ".join(lines))
    if _AMOUNT_DUE.search(text) or _PAYMENT_SLIP.search(text):
        return False
    return _PROOF_WORDS.search(_NOT_PROOF.sub(" ", text)) is not None
