"""Voice-command matching for /intent: Derja and Arabic keywords, French/English fallbacks.

The transcript is normalized (diacritics, tatweel, alef/ya/ta-marbuta forms, punctuation) and
matched as whole words against keyword lists. Longest phrases win, so "موش باهي" (no) is not
also read as "باهي" (yes). If the transcript matches two intents (other than "yes" plus one
command), or none, the answer is UNKNOWN: the app asks the user to confirm instead of guessing. The transcript is never logged.
"""

import unicodedata

from .models import IntentName


INTENT_PHRASES: dict[IntentName, tuple[str, ...]] = {
    IntentName.YES: (
        "آه", "ايه", "إي", "نعم", "باهي", "ياسر", "موافق", "كمل", "أكيد",
        "oui", "ok", "yes",
    ),
    IntentName.NO: ("لا", "لا لا", "موش", "موش باهي", "ما نحبش", "بلاش", "non", "no"),
    IntentName.REPEAT: (
        "عاود", "عاودلي", "عاود شنوة قلت", "عاود من الأول",
        "répète", "répéter", "repeat", "encore",
    ),
    IntentName.SCAN_ANOTHER: (
        "ورقة أخرى", "ورقة اخرى", "ورقة جديدة", "صوّر ورقة", "ورقة ثانية",
    ),
    IntentName.READ_NUMBERS: ("اقرا الأرقام", "اقرالي الأرقام", "اقرالي النمرو", "الأرقام"),
    IntentName.STOP: (
        "وقف", "برا", "يعطيك الصحة وقف", "خلاص",
        "حبس", "حّبس", "stop", "arrête", "arrête ça",
    ),
    IntentName.ASK_AMOUNT: ("قداش", "قداش لازم نخلص", "المبلغ", "combien", "montant"),
    IntentName.ASK_DEADLINE: (
        "وقتاش", "آخر أجل", "وقت الخلاص", "date limite", "c'est pour quand",
    ),
    IntentName.ASK_WHERE_TO_GO: (
        "وين نمشي", "وين نخلص", "وين نعمل", "où payer", "où aller",
    ),
    IntentName.TAKE_PHOTO: ("صوّر", "صورلي", "خذ تصويرة", "scanner", "prends une photo"),
    IntentName.FIND_SAVED_PAPER: (
        "وراقي", "جيبلي الفاتورة", "الفاتورة القديمة", "فاتورة steg الشهر الفايت",
        "papier sauvegardé", "mes anciennes factures",
    ),
    IntentName.SHARE: ("ابعث", "شارك", "ابعثها", "ارسل"),
    IntentName.MY_PAPERS: ("أوراقي", "ورقاتي", "الأوراق اللي حفظت"),
    IntentName.NEXT_DEADLINE: ("أقرب أجل", "وقتاش أقرب أجل"),
    IntentName.TOTAL_DUE: ("شنوة لازمني نخلّص", "قداش لازمني في الكل"),
    IntentName.ASK_ISSUER: ("شكون باعثها", "من عند شكون"),
    IntentName.DELETE_ALL: ("امسح الكل", "امسح كل الأوراق"),
    IntentName.GO_BACK: ("ارجع", "رجّعني", "رجوع", "للور", "الرئيسية"),
}
MATCH_CONFIDENCE = 0.9
# Words that bias Whisper towards the commands the app understands (public, no user data). Kept
# under 150 characters for Groq's prompt limit, with the commands the app acts on first.
WHISPER_PROMPT = (
    "آه، نعم، لا، عاود، وقف، ورقة أخرى، قداش، وقتاش، وين نمشي، شكون باعثها، ابعثها، "
    "اقرا الأرقام، باهي، بلاش، خلاص، امسح الكل، أقرب أجل، أوراقي، ارجع"
)
_ALEF_YA_TA = str.maketrans({"أ": "ا", "إ": "ا", "آ": "ا", "ٱ": "ا", "ى": "ي", "ة": "ه"})


def normalize_transcript(text: str) -> tuple[str, ...]:
    """Words of ``text`` without diacritics, tatweel, accents or punctuation, forms unified."""
    decomposed = unicodedata.normalize("NFKD", text.casefold())
    # Marks (Arabic harakat, Latin accents) are removed; tatweel is a letter-like filler.
    stripped = "".join(c for c in decomposed if not unicodedata.combining(c) and c != "ـ")
    stripped = stripped.translate(_ALEF_YA_TA)
    return tuple("".join(c if c.isalnum() else " " for c in stripped).split())


_PHRASES: list[tuple[tuple[str, ...], IntentName]] = [
    (normalize_transcript(phrase), intent)
    for intent, phrases in INTENT_PHRASES.items()
    for phrase in phrases
]


def match_intent(transcript: str) -> tuple[IntentName, float]:
    """The intent and confidence of :func:`match_command`."""
    intent, confidence, _ = match_command(transcript)
    return intent, confidence


def match_command(transcript: str) -> tuple[IntentName, float, bool]:
    """(intent, confidence, affirmed) for what the transcript clearly asks, else UNKNOWN.

    "Yes" said together with exactly one other command ("آه ابعثها") is that command with
    affirmed set. "No" together with anything else is never guessed, nor "yes" with "go back".
    """
    words = normalize_transcript(transcript)
    found = [
        (len(phrase), start, intent)
        for phrase, intent in _PHRASES
        for start in range(len(words) - len(phrase) + 1)
        if words[start : start + len(phrase)] == phrase
    ]
    used: set[int] = set()
    intents: set[IntentName] = set()
    for length, start, intent in sorted(found, key=lambda m: (-m[0], m[1])):
        span = range(start, start + length)
        if any(i in used for i in span):
            continue  # already part of a longer phrase
        used.update(span)
        intents.add(intent)
    affirmed = (
        len(intents) == 2
        and IntentName.YES in intents
        and not intents & {IntentName.NO, IntentName.GO_BACK}
    )
    if affirmed:
        intents.discard(IntentName.YES)
    if len(intents) == 1:
        return intents.pop(), MATCH_CONFIDENCE, affirmed
    return IntentName.UNKNOWN, 0.0, False
