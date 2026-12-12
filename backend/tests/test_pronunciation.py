import asyncio
import json
import re
import unicodedata

import pytest
from fastapi.testclient import TestClient

from app.config import Settings
from app.knowledge import ProcedureKnowledgeBase
from app.main import create_app
from app.pronunciation import DEFAULT_PATH, PronunciationOverrides
from app.tts import TTSCache, TTSService

from .conftest import APP_KEY, AUTH, FakeSpeech, make_png
from .test_analysis import SONEDE_SPOKEN, with_issuer
from .test_tts import FakeTTS, make_client, post_tts

# PLACEHOLDER vowel marks: a native Derja speaker must check them (see pronunciation.json).
SONEDE_AUDIO = (
    "تَنْجَمْ تْخَلِّصْ فِي وِكَالَةِ الصُّونَادْ، وَلَّا فِي البُوسْطَة، وَلَّا عَلَى الإِنْتَرْنِتْ. "
    "وِإذَا مَا تَنْجَّمْشْ تْخَلِّصْ الكُلّ، امْشِي لِوِكَالَةِ الصُّونَادْ وَاسْأَلْ عَلَى التَّقْسِيطْ. "
    "حَافِظْ عَلَى وَصْلِ الدَّفْعْ. هاذا موش من مصدر رسمي، ثبّت مع الشركة."
)
KEY_SENTENCE = "هاذي فاتورة ماء من الصوناد. المبلغ 42 دينار و 500 مليم. آخر أجل 20 ديسمبر 2026."
MARKS = re.compile("[ً-ٰٟ]")


def letters(text: str) -> str:
    """The text without vowel marks (a shadda is a mark too)."""
    return MARKS.sub("", unicodedata.normalize("NFC", text))


# ---- the shipped file -----------------------------------------------------------------


def test_the_file_is_marked_as_placeholder_and_has_the_sonede_entry_first():
    data = json.loads(DEFAULT_PATH.read_text(encoding="utf-8"))
    assert "PLACEHOLDER" in data["_placeholder"] and "native" in data["_placeholder"]
    first = data["sentences"][0]
    assert first["text"] == SONEDE_SPOKEN
    assert first["audio"] == SONEDE_AUDIO
    assert set(data["words"]) >= {"تنجم", "تنجّمش"}
    assert data["words"]["تنجم"] == "تَنْجَمْ" and data["words"]["تنجّمش"] == "تَنْجَّمْشْ"


def test_the_sonede_text_is_exactly_the_fixed_sentence_of_the_knowledge_file():
    entries = json.loads(ProcedureKnowledgeBase().path.read_text(encoding="utf-8"))
    sonede = next(e for e in entries if "sonede" in e["issuer_aliases"])
    assert PronunciationOverrides()._sentences[0][0] == sonede["spoken_derja"]


def test_the_audio_only_adds_vowel_marks_to_the_written_letters():
    # Catches a typo in the audio text: the same letters, only marks differ.
    for written, audio in PronunciationOverrides()._sentences:
        assert letters(audio) == letters(written)


def test_a_broken_file_is_refused(tmp_path):
    for bad in (
        {"sentences": [{"text": "", "audio": "x"}]},
        {"sentences": [{"text": "abc", "audio": "abc d"}]},  # not stable when applied twice
        {"words": {"تنجم": "تنجم"}},
    ):
        path = tmp_path / "bad.json"
        path.write_text(json.dumps(bad), encoding="utf-8")
        with pytest.raises(ValueError):
            PronunciationOverrides(path)


# ---- the overrides --------------------------------------------------------------------


def test_the_sentence_matches_as_a_substring_and_the_rest_is_kept():
    overrides = PronunciationOverrides()
    assert overrides.apply(f"{KEY_SENTENCE} {SONEDE_SPOKEN}") == f"{KEY_SENTENCE} {SONEDE_AUDIO}"


def test_words_are_replaced_whole_word_only():
    overrides = PronunciationOverrides()
    assert overrides.apply("تنجم تجي") == "تَنْجَمْ تجي"
    assert overrides.apply("ما تنجّمش") == "ما تَنْجَّمْشْ"
    assert overrides.apply("تنجم، وتنجم.") == "تَنْجَمْ، وتنجم."  # "وتنجم" is another word
    assert overrides.apply("تنجمو") == "تنجمو"
    assert overrides.apply("تنجّمشي") == "تنجّمشي"


def test_a_sentence_override_is_applied_before_the_words():
    # The words inside the sentence get the sentence's own marks, not the generic ones.
    result = PronunciationOverrides().apply(SONEDE_SPOKEN)
    assert result == SONEDE_AUDIO
    assert "تَنْجَّمْشْ" in result and "تنجّمش" not in result


def test_text_without_a_match_is_untouched():
    overrides = PronunciationOverrides()
    for text in ("مرحبا بيك", "المبلغ 42.570 TND", "هاذي فاتورة من الستاغ.", "", "تنجم".replace("ج", "ح")):
        assert overrides.apply(text) == text


def test_applying_twice_changes_nothing_more():
    overrides = PronunciationOverrides()
    once = overrides.apply(f"{KEY_SENTENCE} {SONEDE_SPOKEN} تنجم")
    assert overrides.apply(once) == once


# ---- /tts only ------------------------------------------------------------------------


def test_tts_speaks_the_audio_text_and_the_cache_key_uses_it(tmp_path):
    provider = FakeTTS()
    message = f"{KEY_SENTENCE} {SONEDE_SPOKEN}"
    with make_client(tmp_path, {"elevenlabs": provider}) as client:
        first = post_tts(client, {"text": message})
        second = post_tts(client, {"text": message})
    # The digits and the date become words AFTER the override, so the override still matched.
    assert provider.texts[0].endswith(SONEDE_AUDIO) and len(provider.texts) == 1  # the repeat was a cache hit
    assert first.content == second.content == b"mp3:" + provider.texts[0].encode("utf-8")
    cache = TTSService(Settings(tts_cache_dir=str(tmp_path))).cache
    final_key = TTSCache.key("elevenlabs", provider.voice, provider.model, provider.texts[0])
    plain_key = TTSCache.key("elevenlabs", provider.voice, provider.model, message)
    assert cache.get(final_key, "mp3") is not None
    assert cache.get(plain_key, "mp3") is None


def test_the_same_input_gives_the_same_cache_key(tmp_path):
    keys = []
    for run in range(2):  # a fresh cache each time, so the provider is always called
        provider = FakeTTS()
        service = TTSService(
            Settings(tts_cache_dir=str(tmp_path / str(run))), providers={"elevenlabs": provider}
        )
        asyncio.run(service.synthesize(SONEDE_SPOKEN, provider))
        keys.append(TTSCache.key("elevenlabs", provider.voice, provider.model, provider.texts[0]))
    assert keys[0] == keys[1]


def test_tts_text_without_a_match_reaches_the_provider_unchanged(tmp_path):
    provider = FakeTTS()
    with make_client(tmp_path, {"elevenlabs": provider}) as client:
        assert post_tts(client, {"text": "مرحبا بيك"}).status_code == 200
    assert provider.texts == ["مرحبا بيك"]


def test_the_400_character_limit_is_checked_on_the_final_text(tmp_path):
    # Vowel marks make the text longer: a text that fits when written can be too long when spoken.
    word = "تنجم"
    fits_written = " ".join([word] * 80)  # 399 characters
    assert len(fits_written) <= 400 < len(PronunciationOverrides().apply(fits_written))
    provider = FakeTTS()
    with make_client(tmp_path, {"elevenlabs": provider}) as client:
        too_long = post_tts(client, {"text": fits_written})
        ok = post_tts(client, {"text": " ".join([word] * 40)})
    assert too_long.status_code == 400 and too_long.json()["reason"] == "text_too_long"
    assert ok.status_code == 200 and len(provider.texts) == 1
    assert len(provider.texts[0]) <= 400


# ---- /analyze is never touched ------------------------------------------------------------


def test_analyze_returns_the_plain_message_and_only_tts_adds_the_marks(tmp_path, fake_vision):
    with_issuer(fake_vision, "SONEDE")
    config = Settings(app_key=APP_KEY, tts_cache_dir=str(tmp_path))
    provider = FakeTTS()
    app = create_app(
        config,
        vision=fake_vision,
        speech=FakeSpeech(),
        knowledge=ProcedureKnowledgeBase(),
        tts=TTSService(config, providers={"elevenlabs": provider}),
    )
    with TestClient(app) as client:
        analyzed = client.post(
            "/analyze",
            content=make_png(),
            headers={**AUTH, "Content-Type": "image/png", "X-Consent-To-Process": "true"},
        )
        message = analyzed.json()["message"]
        assert message == f"{KEY_SENTENCE} {SONEDE_SPOKEN}"  # on screen: unchanged, no vowel marks
        assert set(MARKS.findall(message)) <= {"\u0651"}  # only the shadda the fixed text already has
        assert post_tts(client, {"text": message}).status_code == 200
    assert provider.texts[0].endswith(SONEDE_AUDIO)
    assert message == f"{KEY_SENTENCE} {SONEDE_SPOKEN}"
