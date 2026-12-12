"""Deterministic normalization and cross-checks for model-extracted fields.

Everything here is plain code on purpose: the model proposes values, this module
decides whether they can be trusted.
"""

import re
import unicodedata
from dataclasses import dataclass
from datetime import date
from decimal import Decimal, InvalidOperation


# Arabic-Indic and Persian digits -> ASCII, Arabic separators -> ASCII, odd spaces/dashes.
_TRANSLATION = {ord(c): str(i % 10) for i, c in enumerate("٠١٢٣٤٥٦٧٨٩۰۱۲۳۴۵۶۷۸۹")}
_TRANSLATION.update(
    {
        ord("٫"): ".",
        ord("٬"): ",",
        ord("،"): ",",
        0x00A0: " ",
        0x202F: " ",
        0x2009: " ",
        0x2212: "-",
        0x2013: "-",
        0x2011: "-",
    }
)


def normalize_text(text: str) -> str:
    """ASCII digits and separators, single spaces, trimmed."""
    return " ".join(text.translate(_TRANSLATION).split())


def _fold(word: str) -> str:
    """Casefold, drop accents/diacritics and unify alef variants (for month names)."""
    decomposed = unicodedata.normalize("NFKD", word.casefold())
    stripped = "".join(c for c in decomposed if not unicodedata.combining(c))
    return stripped.replace("أ", "ا").replace("إ", "ا").replace("آ", "ا")


# --------------------------------------------------------------------------- dates

_MONTHS: dict[str, int] = {}
for _month, _names in enumerate(
    [
        ("janvier", "january", "جانفي", "يناير"),
        ("fevrier", "february", "فيفري", "فبراير"),
        ("mars", "march", "مارس"),
        ("avril", "april", "افريل", "ابريل"),
        ("mai", "may", "ماي", "مايو"),
        ("juin", "june", "جوان", "يونيو"),
        ("juillet", "july", "جويلية", "يوليو"),
        ("aout", "august", "اوت", "اغسطس"),
        ("septembre", "september", "سبتمبر"),
        ("octobre", "october", "اكتوبر"),
        ("novembre", "november", "نوفمبر"),
        ("decembre", "december", "ديسمبر"),
    ],
    start=1,
):
    for _name in _names:
        _MONTHS[_fold(_name)] = _month

_ISO = re.compile(r"(?<!\d)(\d{4})[-/.](\d{1,2})[-/.](\d{1,2})(?!\d)")
_DMY = re.compile(r"(?<!\d)(\d{1,2})[-/.](\d{1,2})[-/.](\d{4}|\d{2})(?!\d)")
_NAMED = re.compile(r"(?<!\d)(\d{1,2})(?:er)?\s+([^\W\d_]+)\s+(\d{4})(?!\d)")


def _date_matches(text: str) -> list[tuple[re.Match, str]]:
    """Every valid date in already-normalized text, as (match, ISO string)."""
    found: list[tuple[re.Match, tuple[int, int, int]]] = []
    for match in _ISO.finditer(text):
        year, month, day = (int(g) for g in match.groups())
        found.append((match, (year, month, day)))
    for match in _DMY.finditer(text):
        day, month, year = (int(g) for g in match.groups())
        year = year + 2000 if year < 100 else year
        found.append((match, (year, month, day)))
    for match in _NAMED.finditer(text):
        month = _MONTHS.get(_fold(match.group(2)))
        if month:
            found.append((match, (int(match.group(3)), month, int(match.group(1)))))
    valid = []
    for match, (year, month, day) in found:
        try:
            valid.append((match, date(year, month, day).isoformat()))
        except ValueError:
            continue
    return valid


def parse_date(raw: str) -> str | None:
    """ISO YYYY-MM-DD for the first parseable date in ``raw``, else None."""
    matches = _date_matches(normalize_text(raw))
    return matches[0][1] if matches else None


def find_dates(text: str) -> set[str]:
    return {iso for _, iso in _date_matches(normalize_text(text))}


def _strip_dates(normalized: str) -> str:
    out = normalized
    for match, _ in sorted(_date_matches(normalized), key=lambda m: m[0].start(), reverse=True):
        out = out[: match.start()] + " " + out[match.end() :]
    return out


def deadline_in_text(deadline: str, text: str) -> bool:
    """True if the deadline literally appears in the OCR text (after normalization)."""
    iso = parse_date(deadline)
    if iso:
        return iso in find_dates(text)
    needle = _fold(normalize_text(deadline)).replace(" ", "")
    return bool(needle) and needle in _fold(normalize_text(text)).replace(" ", "")


# -------------------------------------------------------------------------- amounts

_NUMBER = re.compile(
    r"(?<![\d.,])\d{1,3}(?:[ .,]\d{3})+(?:[.,]\d{1,3})?(?!\d)|(?<![\d.,])\d+(?:[.,]\d+)?"
)
_CURRENCY_PATTERNS = (
    ("TND", re.compile(r"\b(?:tnd|dt|d\.t\.?|dinars?)\b|دينار|دنانير|د\.\s?ت|دت", re.I)),
    ("EUR", re.compile(r"\beur(?:os?)?\b|€|يورو|أورو|اورو", re.I)),
    ("USD", re.compile(r"\busd\b|\$|\bdollars?\b|دولار", re.I)),
)
_MAX_AMOUNT = Decimal("1000000000")


@dataclass(frozen=True)
class Amount:
    value: Decimal
    currency: str

    @property
    def text(self) -> str:
        """Canonical display string, e.g. ``42.500 TND``."""
        places = Decimal("0.001") if self.currency == "TND" else Decimal("0.01")
        value = self.value.quantize(places) if self.value == self.value.quantize(places) else self.value
        return f"{value:f} {self.currency}"


def _interpretations(token: str) -> list[Decimal]:
    """Possible numeric readings of one number token; the first is the primary one.

    Tunisian amounts have three decimals (millimes), so a single separator is read
    as a decimal point first; a lone ``1.234`` may also mean 1234, offered second.
    """
    compact = token.replace(" ", "")
    try:
        has_dot, has_comma = "." in compact, "," in compact
        if has_dot and has_comma:
            decimal_sep = "." if compact.rfind(".") > compact.rfind(",") else ","
            thousands_sep = "," if decimal_sep == "." else "."
            return [Decimal(compact.replace(thousands_sep, "").replace(decimal_sep, "."))]
        if has_dot or has_comma:
            sep = "." if has_dot else ","
            if compact.count(sep) > 1:
                return [Decimal(compact.replace(sep, ""))]
            head, tail = compact.split(sep)
            readings = [Decimal(f"{head or '0'}.{tail or '0'}")]
            if head and len(tail) == 3:
                readings.append(Decimal(head + tail))
            return readings
        return [Decimal(compact)]
    except InvalidOperation:
        return []


def _currency_of(text: str) -> str:
    for code, pattern in _CURRENCY_PATTERNS:
        if pattern.search(text):
            return code
    return "TND"  # Tunisian documents; the app is Tunisia-only.


def normalize_amount(raw: str | None) -> Amount | None:
    """Parse a model-provided amount into a value + currency; None if there is no usable number."""
    if not raw:
        return None
    text = normalize_text(raw)
    match = _NUMBER.search(text)
    if not match:
        return None
    readings = _interpretations(match.group())
    if not readings or not 0 < readings[0] < _MAX_AMOUNT:
        return None
    return Amount(readings[0], _currency_of(text))


def amount_in_text(amount: Amount, text: str) -> bool:
    """True if a number equal to the amount appears in the OCR text (dates ignored)."""
    cleaned = _strip_dates(normalize_text(text))
    for match in _NUMBER.finditer(cleaned):
        token = match.group()
        pieces = [token] + (token.split(" ") if " " in token else [])
        for piece in pieces:
            if amount.value in _interpretations(piece):
                return True
    return False


# ------------------------------------------------------------------ contact details

_URL = re.compile(
    r"(?i)(?:https?://|ftp://|www\.)\S+"
    r"|\b[\w-]+(?:\.[\w-]+)*\.(?:com|net|org|tn|gov|fr|io|info|me|app|co|biz|edu)\b(?:/\S*)?"
)
_PHONE = re.compile(r"\+?\d[\d ().\-]{5,}\d")


def contains_contact_info(text: str) -> bool:
    """True if the text holds a URL, an email address or a phone number."""
    normalized = normalize_text(text)
    if "@" in normalized or _URL.search(normalized):
        return True
    undated = _strip_dates(normalized)
    if re.search(r"\+\s?216", undated):
        return True
    return any(
        sum(char.isdigit() for char in match.group()) >= 8
        for match in _PHONE.finditer(undated)
    )
