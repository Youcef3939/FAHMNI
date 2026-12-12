"""Rewrite digits and symbols as Arabic words before text goes to a TTS provider.

Only the text sent to the provider changes; the card text returned by /analyze is untouched.
A small converter is used instead of num2words because it must say "اثنين وأربعين دينار"
(oblique case, no spaces after "و", no tanwin), which num2words (ar) does not produce.
"""

import re

from .derja import MONTHS
from .normalize import normalize_amount, parse_date


_ARABIC_DIGITS = {ord(c): str(i % 10) for i, c in enumerate("٠١٢٣٤٥٦٧٨٩۰۱۲۳۴۵۶۷۸۹")}
DIGIT_WORDS = ("صفر", "واحد", "اثنين", "ثلاثة", "أربعة", "خمسة", "ستة", "سبعة", "ثمانية", "تسعة")
_TEENS = (
    "عشرة", "أحد عشر", "اثني عشر", "ثلاثة عشر", "أربعة عشر",
    "خمسة عشر", "ستة عشر", "سبعة عشر", "ثمانية عشر", "تسعة عشر",
)
_TENS = ("", "", "عشرين", "ثلاثين", "أربعين", "خمسين", "ستين", "سبعين", "ثمانين", "تسعين")
_HUNDREDS = (
    "", "مائة", "مائتين", "ثلاثمائة", "أربعمائة",
    "خمسمائة", "ستمائة", "سبعمائة", "ثمانمائة", "تسعمائة",
)
MAX_SPOKEN_NUMBER = 99999
PAUSE = "،"  # a short pause for the TTS engines
_DINAR = "دينار"
_MILLIME = "مليم"


def number_to_words(number: int) -> str | None:
    """Arabic words for 0..99999 (None above), e.g. 42 -> 'اثنين وأربعين'."""
    if not 0 <= number <= MAX_SPOKEN_NUMBER:
        return None
    if number < 10:
        return DIGIT_WORDS[number]
    if number < 20:
        return _TEENS[number - 10]
    if number < 100:
        tens, units = divmod(number, 10)
        return _TENS[tens] if units == 0 else f"{DIGIT_WORDS[units]} و{_TENS[tens]}"
    parts: list[str] = []
    thousands, rest = divmod(number, 1000)
    if thousands:
        if thousands == 1:
            parts.append("ألف")
        elif thousands == 2:
            parts.append("ألفين")
        elif thousands <= 10:
            parts.append(f"{number_to_words(thousands)} آلاف")
        else:
            parts.append(f"{number_to_words(thousands)} ألف")
    hundreds, rest = divmod(rest, 100)
    if hundreds:
        parts.append(_HUNDREDS[hundreds])
    if rest:
        parts.append(number_to_words(rest))
    return " و".join(parts)


def digits_to_words(digits: str) -> str:
    """Digit by digit, with a short pause after every two digits (how numbers are dictated)."""
    words = [DIGIT_WORDS[int(d)] for d in digits if d.isdigit()]
    pairs = [" ".join(words[i : i + 2]) for i in range(0, len(words), 2)]
    return f"{PAUSE} ".join(pairs)


def _integer_words(digits: str) -> str:
    # Leading zeros ("07") and very long numbers are read digit by digit.
    if (len(digits) > 1 and digits.startswith("0")) or len(digits) > len(str(MAX_SPOKEN_NUMBER)):
        return digits_to_words(digits)
    return number_to_words(int(digits)) or digits_to_words(digits)


# ---- patterns ---------------------------------------------------------------------

_NOT_NUM_BEFORE = r"(?<![\d.,/\-:])"
_DATE = re.compile(
    rf"(?<![\d/.\-])(\d{{4}}-\d{{1,2}}-\d{{1,2}}|\d{{4}}/\d{{1,2}}/\d{{1,2}}"
    rf"|\d{{1,2}}[/.\-]\d{{1,2}}[/.\-]\d{{4}})(?![\d/\-]|\.\d)"
)
_CURRENCY = r"(?:TND|DT|dinars?|دينار|دنانير|د\.ت)"
_AMOUNT = re.compile(
    rf"{_NOT_NUM_BEFORE}(\d{{1,3}}(?:[ .,]\d{{3}})+(?:[.,]\d{{1,3}})?|\d+(?:[.,]\d{{1,3}})?)"
    rf"\s*{_CURRENCY}(?![\w])",
    re.IGNORECASE,
)
_GROUPED_PHONE = re.compile(r"(?<![\d.,/\-])(\+?)(\d{2,3}(?:[ .\-]\d{2,3}){2,})(?![\d])")
_LONG_RUN = re.compile(r"\d{6,}")
_DECIMAL = re.compile(r"(?<![\d.,])(\d+)[.,](\d+)(?!\d)")
_INTEGER = re.compile(r"\d+")
_NUMBER_SIGN = re.compile(r"\bN\s*[°º]\s*", re.IGNORECASE)
_CURRENCY_LEFTOVER = re.compile(rf"(?<![\w]){_CURRENCY}(?![\w])", re.IGNORECASE)


def _date_words(match: re.Match) -> str:
    iso = parse_date(match.group(1))
    if iso is None:
        return match.group(0)
    year, month, day = (int(part) for part in iso.split("-"))
    return f"{number_to_words(day)} {MONTHS[month - 1]} {_integer_words(str(year))}"


def _amount_words(match: re.Match) -> str:
    amount = normalize_amount(f"{match.group(1)} TND")
    if amount is None:
        return match.group(0)
    dinars = int(amount.value)
    millimes = int((amount.value - dinars) * 1000)
    if dinars > MAX_SPOKEN_NUMBER:
        return match.group(0)
    parts = []
    if dinars or not millimes:
        parts.append(f"{number_to_words(dinars)} {_DINAR}")
    if millimes:
        parts.append(f"{number_to_words(millimes)} {_MILLIME}")
    return " و".join(parts)


def _grouped_phone_words(match: re.Match) -> str:
    digits = re.sub(r"\D", "", match.group(2))
    if len(digits) < 8:
        return match.group(0)
    prefix = "زائد " if match.group(1) else ""
    return prefix + digits_to_words(digits)


def _decimal_words(match: re.Match) -> str:
    whole = _integer_words(match.group(1))
    fraction = " ".join(DIGIT_WORDS[int(d)] for d in match.group(2))
    return f"{whole} فاصل {fraction}"


def to_speech_text(text: str) -> str:
    """The text as it should be spoken: numbers, dates, amounts and symbols in Arabic words."""
    spoken = text.translate(_ARABIC_DIGITS)
    spoken = _DATE.sub(_date_words, spoken)
    spoken = _AMOUNT.sub(_amount_words, spoken)
    spoken = _GROUPED_PHONE.sub(_grouped_phone_words, spoken)
    spoken = _LONG_RUN.sub(lambda m: digits_to_words(m.group(0)), spoken)
    spoken = _DECIMAL.sub(_decimal_words, spoken)
    spoken = _INTEGER.sub(lambda m: _integer_words(m.group(0)), spoken)
    spoken = _NUMBER_SIGN.sub("رقم ", spoken)
    spoken = _CURRENCY_LEFTOVER.sub(_DINAR, spoken)
    spoken = spoken.replace("%", " بالمائة").replace("&", " و ").replace("€", " أورو")
    return " ".join(spoken.split())
