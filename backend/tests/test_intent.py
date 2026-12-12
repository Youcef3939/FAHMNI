import logging

import pytest
from fastapi.testclient import TestClient

from app.config import Settings
from app.intents import (
    INTENT_PHRASES,
    WHISPER_PROMPT,
    match_command,
    match_intent,
    normalize_transcript,
)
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
        "لا وقف",  # no and stop
        "باهي عاود وقف",  # yes and two commands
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
    newer = {I.SHARE, I.MY_PAPERS, I.NEXT_DEADLINE, I.TOTAL_DUE, I.ASK_ISSUER, I.DELETE_ALL}
    assert set(INTENT_PHRASES) == set(I) - {I.UNKNOWN}
    assert all(len(p) >= (2 if intent in newer else 4) for intent, p in INTENT_PHRASES.items())


@pytest.mark.parametrize(
    ("phrase", "expected"),
    [
        ("ابعث", I.SHARE), ("شارك", I.SHARE), ("ابعثها", I.SHARE), ("ارسل", I.SHARE), ("أرسل", I.SHARE),
        ("أوراقي", I.MY_PAPERS), ("ورقاتي", I.MY_PAPERS), ("الأوراق اللي حفظت", I.MY_PAPERS),
        ("أقرب أجل", I.NEXT_DEADLINE), ("وقتاش أقرب أجل؟", I.NEXT_DEADLINE),
        ("شنوة لازمني نخلّص", I.TOTAL_DUE), ("قداش لازمني في الكل", I.TOTAL_DUE),
        ("شكون باعثها", I.ASK_ISSUER), ("من عند شكون", I.ASK_ISSUER),
        ("من عند شكون باعثها", I.ASK_ISSUER),
        ("امسح الكل", I.DELETE_ALL), ("امسح كل الأوراق", I.DELETE_ALL),
        # the longer new phrases do not change the shorter, older ones
        ("قداش", I.ASK_AMOUNT), ("وقتاش", I.ASK_DEADLINE), ("آخر أجل", I.ASK_DEADLINE),
        ("وراقي", I.FIND_SAVED_PAPER), ("ورقة أخرى", I.SCAN_ANOTHER),
    ],
)
def test_newer_commands(phrase, expected):
    assert match_intent(phrase) == (expected, 0.9)


@pytest.mark.parametrize(
    "phrase",
    ["لا ما نحبش نمسح، امسح الكل", "ابعثها وامسح الكل، وقف", "شارك وراقي", "امسح الكل ورقة جديدة"],
)
def test_newer_commands_stay_unknown_when_ambiguous(phrase):
    assert match_intent(phrase) == (I.UNKNOWN, 0.0)


@pytest.mark.parametrize("phrase", ["ابعثلي", "مشارك", "الأوراق", "امسح", "شكون", "أقرب"])
def test_newer_commands_need_whole_words_and_whole_phrases(phrase):
    assert match_intent(phrase) == (I.UNKNOWN, 0.0)


def test_whisper_prompt_is_short_and_starts_with_the_most_useful_commands():
    assert len(WHISPER_PROMPT) < 150
    items = WHISPER_PROMPT.split("، ")
    assert [match_intent(item)[0] for item in items[:6]] == [
        I.YES, I.YES, I.NO, I.REPEAT, I.STOP, I.SCAN_ANOTHER
    ]
    # every item is a command the backend understands
    assert all(match_intent(item)[0] is not I.UNKNOWN for item in items)
    used_by_the_app = {
        I.ASK_AMOUNT, I.ASK_DEADLINE, I.ASK_WHERE_TO_GO, I.ASK_ISSUER, I.SHARE, I.READ_NUMBERS, I.GO_BACK,
    }
    assert used_by_the_app <= {match_intent(item)[0] for item in items}


@pytest.mark.parametrize(
    "phrase",
    [
        "ارجع", "رجّعني", "رجعني", "رجوع", "للور", "الرئيسية", "الرئيسيه", "أرجع", "اِرْجَعْ!", "ارجع للور",
        "يعطيك الصحة رجعني للرئيسية",
    ],
)
def test_go_back(phrase):
    assert match_command(phrase) == (I.GO_BACK, 0.9, False)


@pytest.mark.parametrize("phrase", ["رجع", "نرجع", "ارجعلي", "للورقة", "رئيسية"])
def test_go_back_needs_whole_words(phrase):
    assert match_intent(phrase) == (I.UNKNOWN, 0.0)


@pytest.mark.parametrize(
    "phrase",
    ["آه ارجع", "ايه باهي رجعني", "ارجع، نعم", "لا ارجع", "ارجع وقف", "عاود للور", "أوراقي ولا الرئيسية"],
)
def test_go_back_with_yes_or_another_command_is_unknown(phrase):
    assert match_command(phrase) == (I.UNKNOWN, 0.0, False)


def test_the_endpoint_reports_go_back():
    body = call_intent(SpeechSaying("ارجع")).json()
    assert (body["intent"], body["affirmed"], body["needs_confirmation"]) == ("go_back", False, False)


# ---- "yes" together with one command -----------------------------------------------


@pytest.mark.parametrize(
    ("phrase", "expected"),
    [
        ("آه ابعثها", I.SHARE), ("ايه باهي شارك", I.SHARE), ("باهي وقف", I.STOP),
        ("نعم عاود", I.REPEAT), ("باهي ورقة أخرى", I.SCAN_ANOTHER), ("آه امسح الكل", I.DELETE_ALL),
    ],
)
def test_yes_with_one_command_is_that_command_affirmed(phrase, expected):
    assert match_command(phrase) == (expected, 0.9, True)


@pytest.mark.parametrize("phrase", ["آه", "ابعثها", "لا", "وقف"])
def test_a_single_command_is_not_affirmed(phrase):
    assert match_command(phrase)[2] is False


@pytest.mark.parametrize(
    "phrase", ["لا ابعثها", "موش باهي، عاود", "آه لا", "آه لا ابعثها", "آه ابعثها وقف"]
)
def test_no_or_two_commands_are_never_guessed(phrase):
    assert match_command(phrase) == (I.UNKNOWN, 0.0, False)


@pytest.mark.parametrize(
    ("transcript", "intent", "affirmed", "confirm"),
    [
        ("آه ابعثها", "share", True, False),
        ("ابعثها", "share", False, False),
        ("امسح الكل", "delete_all", False, True),
        ("آه امسح الكل", "delete_all", True, True),
    ],
)
def test_endpoint_reports_affirmed_and_confirms_delete_all(transcript, intent, affirmed, confirm):
    body = call_intent(SpeechSaying(transcript)).json()
    assert (body["intent"], body["affirmed"], body["needs_confirmation"]) == (intent, affirmed, confirm)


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
        "affirmed": False,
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
        "affirmed": False,
    }


def test_endpoint_still_reports_a_real_provider_failure():
    response = call_intent(SpeechSaying(error=ProviderError("down", "provider_unavailable")))
    assert response.status_code == 503


def test_the_transcript_is_never_logged(caplog):
    with caplog.at_level(logging.DEBUG):
        call_intent(SpeechSaying("zzsecretzz نعم"))
        unknown = call_intent(SpeechSaying("zzsecretzz")).json()
    assert unknown["intent"] == "unknown" and unknown["transcript"] == "zzsecretzz"
    assert all("zzsecretzz" not in r.getMessage() for r in caplog.records)
