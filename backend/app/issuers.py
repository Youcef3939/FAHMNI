"""Issuer detection helpers: the company that bills the customer, never a government header."""

import re
import unicodedata


# Canonical name -> aliases as they may be printed (matched on whole words, accents ignored).
KNOWN_ISSUERS: dict[str, tuple[str, ...]] = {
    "STEG": (
        "steg",
        "societe tunisienne de l'electricite et du gaz",
        "الشركة التونسية للكهرباء والغاز",
        "الستاغ",
    ),
    "SONEDE": (
        "sonede",
        "societe nationale d'exploitation et de distribution des eaux",
        "الشركة الوطنية لاستغلال وتوزيع المياه",
        "الصوناد",
    ),
    "ONAS": (
        "onas",
        "office national de l'assainissement",
        "الديوان الوطني للتطهير",
        "الأوناس",
    ),
    "Topnet": ("topnet",),
    "Tunisie Telecom": ("tunisie telecom",),
    "Ooredoo": ("ooredoo",),
    "Orange": ("orange", "orange tunisie"),
    "CNAM": ("cnam", "caisse nationale d'assurance maladie", "الصندوق الوطني للتأمين على المرض", "الكنام"),
    "CNSS": ("cnss", "caisse nationale de securite sociale", "الصندوق الوطني للضمان الاجتماعي"),
    "La Poste": ("la poste", "poste tunisienne", "la poste tunisienne"),
}

# State funds with ordinary-sounding names: the model also gives these to a fund that merely sounds like
# one, so they count only when the paper names them.
_ONLY_IF_PRINTED = ("CNAM", "CNSS")

# A ministry line, a government header or a regulator: these never bill the customer.
_GOVERNMENT = re.compile(
    r"minist|gouvernement|republique|autorite|instance nationale|regulat"
    r"|وزارة|الجمهورية|حكومة|هيئة|سلطة",
)


def _fold(text: str) -> str:
    """Lower-case text without accents or Arabic diacritics, with single spaces."""
    decomposed = unicodedata.normalize("NFKD", text.replace("’", "'")).casefold()
    stripped = "".join(ch for ch in decomposed if not unicodedata.combining(ch))
    return " ".join(stripped.split())


_ALIAS_PATTERNS = {
    name: re.compile(
        "|".join(rf"(?<!\w){re.escape(_fold(alias))}(?!\w)" for alias in aliases)
    )
    for name, aliases in KNOWN_ISSUERS.items()
}


def is_government(label: str) -> bool:
    return _GOVERNMENT.search(_fold(label)) is not None


def known_issuer(text: str) -> str | None:
    """The canonical name of the one known issuer mentioned in ``text``, else None."""
    folded = _fold(text)
    found = [name for name, pattern in _ALIAS_PATTERNS.items() if pattern.search(folded)]
    return found[0] if len(found) == 1 else None


def resolve_issuer(model_issuer: str | None, ocr_text: str) -> str | None:
    """Normalise the model's issuer; a government line is replaced by the one known
    company found on the paper, or by None. When unsure the answer is None."""
    if not model_issuer:
        return None
    if is_government(model_issuer):
        return known_issuer(ocr_text)
    name = known_issuer(model_issuer)
    if name in _ONLY_IF_PRINTED and not _ALIAS_PATTERNS[name].search(_fold(ocr_text)):
        return None
    return name or model_issuer
