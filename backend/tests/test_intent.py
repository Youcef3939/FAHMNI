import logging

import pytest
from fastapi.testclient import TestClient

from app.config import Settings
from app.intents import INTENT_PHRASES, match_intent, normalize_transcript
from app.main import create_app
from app.models import IntentName
from app.providers import ProviderError

from .conftest import APP_KEY, AUTH, FakeKnowledge, FakeVision

I = IntentName


@pytest.mark.parametrize(
    ("phrase", "expected"),
    [
        # yes
        ("آه", I.YES), ("ايه", I.YES), ("إي", I.YES), ("نعم", I.YES), ("باهي", I.YES),
        ("ياسر", I.YES), ("موافق", I.YES), ("كمل", I.YES), ("أكيد", I.YES),
        ("oui", I.YES), ("ok", I.YES), ("Yes", I.YES), ("باهي، كمل", I.YES),
        # no
        ("لا", I.NO), ("لا لا", I.NO), ("لا لا لا", I.NO), ("موش", I.NO),
        ("موش باهي", I.NO), ("ما نحبش", I.NO), ("بلاش", I.NO), ("non", I.NO), ("No.", I.NO),
        # repeat
        ("عاود", I.REPEAT), ("عاودلي", I.REPEAT), ("عاود شنوة قلت", I.REPEAT),
        ("عاود من الأول", I.REPEAT), ("repeat", I.REPEAT),
        # scan another
        ("ورقة أخرى", I.SCAN_ANOTHER), ("ورقة اخرى", I.SCAN_ANOTHER),
        ("ورقة جديدة", I.SCAN_ANOTHER), ("صوّر ورقة", I.SCAN_ANOTHER),
        ("ورقة ثانية", I.SCAN_ANOTHER),
        # read numbers
        ("اقرا الأرقام", I.READ_NUMBERS), ("اقرالي الأرقام", I.READ_NUMBERS),
        ("اقرالي النمرو", I.READ_NUMBERS), ("الأرقام", I.READ_NUMBERS),
        # stop
        ("وقف", I.STOP), ("برا", I.STOP), ("يعطيك الصحة وقف", I.STOP), ("خلاص", I.STOP),
        ("stop", I.STOP),
        # intents that already existed keep working
        ("قداش؟", I.ASK_AMOUNT), ("وين نمشي؟", I.ASK_WHERE_TO_GO), ("وقتاش", I.ASK_DEADLINE),
        ("صوّر", I.TAKE_PHOTO),
    ],
)
def test_each_command_is_matched(phrase, expected):
    intent, confidence = match_intent(phrase)
    assert intent is expected
    assert confidence >= 0.8


@pytest.mark.parametrize(
    "phrase",
    [
        "آَهْ",  # diacritics
        "نــعــم",  # tatweel
        "!!! نعم ؟؟",  # punctuation
        "  نعم  ",
        "أكّيد",  # shadda
        "ورقه اخرى",  # ta marbuta and alef forms
        "ورقة أُخْرَى",  # fully vowelled, ya form
    ],
)
def test_transcripts_are_normalized_before_matching(phrase):
    assert match_intent(phrase)[0] in {I.YES, I.SCAN_ANOTHER}


def test_normalization_forms():
    assert normalize_transcript("أَكِّيد!") == ("اكيد",)
    assert normalize_transcript("آه، إي") == ("اه", "اي")
    assert normalize_transcript("ورقة أُخْرَى") == ("ورقه", "اخري")
    assert normalize_transcript("Arrête ça.") == ("arrete", "ca")


def test_a_longer_phrase_wins_over_the_word_inside_it():
    assert match_intent("موش باهي")[0] is I.NO  # not "no" plus "yes"
    assert match_intent("صوّر ورقة")[0] is I.SCAN_ANOTHER
    assert match_intent("يعطيك الصحة وقف")[0] is I.STOP


def test_commands_are_found_inside_a_longer_sentence():
    assert match_intent("يعطيك الصحة، عاود شنوة قلت لو سمحت")[0] is I.REPEAT
    assert match_intent("ايه باهي نحب")[0] is I.YES  # two words, same intent


@pytest.mark.parametrize(
    "phrase",
    [
        "آه لا",  # yes and no
        "باهي وقف",  # yes and stop
        "عاود ورقة أخرى",  # repeat and scan another
        "نعم لا نعم",
        "اقرا الأرقام وقف",
    ],
)
def test_two_intents_are_ambiguous_and_never_guessed(phrase):
    assert match_intent(phrase) == (I.UNKNOWN, 0.0)


@pytest.mark.parametrize("phrase", ["", "   ", "؟!", "ـــ", "bonjour", "شنوة الأخبار", "yesterday", "لاش"])
def test_nothing_matching_or_empty_is_unknown(phrase):
    assert match_intent(phrase) == (I.UNKNOWN, 0.0)


def test_words_are_matched_whole_not_as_substrings():
    assert match_intent("لاش")[0] is I.UNKNOWN  # contains لا
    assert match_intent("nothing")[0] is I.UNKNOWN  # contains no
    assert match_intent("okay")[0] is I.UNKNOWN


def test_every_intent_has_several_phrases():
    assert I.UNKNOWN not in INTENT_PHRASES
    assert all(len(phrases) >= 4 for phrases in INTENT_PHRASES.values())


# ---- endpoint ---------------------------------------------------------------------


class SpeechSaying:
    def __init__(self, transcript=None, error=None):
        self.transcript, self.error = transcript, error

    async def transcribe(self, audio, content_type):
        if self.error:
            raise self.error
        return self.transcript


def call_intent(speech):
    app = create_app(
        Settings(app_key=APP_KEY), vision=FakeVision(), speech=speech, knowledge=FakeKnowledge()
    )
    with TestClient(app) as client:
        return client.post(
            "/intent",
            content=b"sample-audio",
            headers={**AUTH, "Content-Type": "audio/mpeg", "X-Consent-To-Process": "true"},
        )


def test_endpoint_keeps_its_contract_for_a_match():
    response = call_intent(SpeechSaying("موش باهي"))
    assert response.status_code == 200
    assert response.json() == {
        "transcript": "موش باهي", "intent": "no", "confidence": 0.9, "needs_confirmation": False,
    }


@pytest.mark.parametrize("transcript", ["آه لا", "bonjour"])
def test_endpoint_asks_for_confirmation_when_ambiguous_or_unmatched(transcript):
    body = call_intent(SpeechSaying(transcript)).json()
    assert body["intent"] == "unknown"
    assert body["needs_confirmation"] is True
    assert body["confidence"] == 0
    assert body["transcript"] == transcript


def test_endpoint_treats_silence_as_unknown_not_an_error():
    response = call_intent(SpeechSaying(error=ProviderError("empty", "no_content")))
    assert response.status_code == 200
    assert response.json() == {
        "transcript": "", "intent": "unknown", "confidence": 0.0, "needs_confirmation": True,
    }


def test_endpoint_still_reports_a_real_provider_failure():
    response = call_intent(SpeechSaying(error=ProviderError("down", "provider_unavailable")))
    assert response.status_code == 503


def test_the_transcript_is_never_logged(caplog):
    with caplog.at_level(logging.DEBUG):
        call_intent(SpeechSaying("zzsecretzz نعم"))
    assert all("zzsecretzz" not in r.getMessage() for r in caplog.records)
