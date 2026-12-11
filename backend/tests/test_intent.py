import pytest

from app.main import INTENT_PHRASES, match_intent
from app.models import IntentName


@pytest.mark.parametrize(
    ("phrase", "expected"),
    [
        ("قداش؟", IntentName.ASK_AMOUNT),
        ("وين نمشي؟", IntentName.ASK_WHERE_TO_GO),
        ("stop", IntentName.STOP),
    ],
)
def test_matches_supported_derja_and_french_intents(phrase, expected):
    intent, confidence = match_intent(phrase)
    assert intent is expected
    assert confidence >= 0.8


def test_unknown_phrase_falls_back_to_buttons():
    intent, confidence = match_intent("bonjour")
    assert intent is None
    assert confidence == 0


def test_each_intent_has_multiple_derja_and_french_phrases():
    assert all(len(phrases) >= 5 for phrases in INTENT_PHRASES.values())
