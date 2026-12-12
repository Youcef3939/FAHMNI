import pytest

from app.speech_text import number_to_words, to_speech_text
from app.tts import TTSCache, TTSService
from app.config import Settings

from .test_tts import FakeTTS, make_client, post_tts


def test_amount_in_tnd_is_spoken_as_dinars_and_millimes():
    assert to_speech_text("42.570 TND") == "اثنين وأربعين دينار وخمسمائة وسبعين مليم"
    assert to_speech_text("42,500 DT") == "اثنين وأربعين دينار وخمسمائة مليم"
    assert to_speech_text("42 TND") == "اثنين وأربعين دينار"
    assert to_speech_text("0.500 TND") == "خمسمائة مليم"
    assert to_speech_text("١٢٫٠٠٠ TND") != ""  # Arabic-Indic digits never reach the provider


@pytest.mark.parametrize("raw", ["07/08/2024", "2024-08-07", "7-8-2024"])
def test_dates_are_day_month_name_and_year_in_words(raw):
    assert to_speech_text(raw) == "سبعة أوت ألفين وأربعة وعشرين"


def test_all_twelve_tunisian_month_names_are_used():
    months = "جانفي فيفري مارس أفريل ماي جوان جويلية أوت سبتمبر أكتوبر نوفمبر ديسمبر".split()
    for number, name in enumerate(months, start=1):
        assert to_speech_text(f"01/{number:02d}/2025").split()[1] == name


def test_phone_and_reference_numbers_are_read_digit_by_digit_with_pauses():
    assert to_speech_text("71924650") == "سبعة واحد، تسعة اثنين، أربعة ستة، خمسة صفر"
    assert to_speech_text("71 924 650") == to_speech_text("71924650")
    assert to_speech_text("N° 4058974") == "رقم أربعة صفر، خمسة ثمانية، تسعة سبعة، أربعة"


@pytest.mark.parametrize(
    ("number", "words"),
    [
        (0, "صفر"), (7, "سبعة"), (12, "اثني عشر"), (42, "اثنين وأربعين"),
        (100, "مائة"), (570, "خمسمائة وسبعين"), (1000, "ألف"),
        (2024, "ألفين وأربعة وعشرين"), (3500, "ثلاثة آلاف وخمسمائة"),
        (11000, "أحد عشر ألف"), (99999, "تسعة وتسعين ألف وتسعمائة وتسعة وتسعين"),
    ],
)
def test_number_converter(number, words):
    assert number_to_words(number) == words
    assert number_to_words(100000) is None


def test_no_digit_is_left_in_normalized_text():
    text = "Reçu 12 dossier 3.5 à 18% le 31/12/2025 tel +216 71 924 650 réf 123456789 ٤٢"
    assert not any(c.isdigit() for c in to_speech_text(text))


def test_text_without_numbers_is_unchanged():
    assert to_speech_text("مرحبا بيك") == "مرحبا بيك"


def test_receipt_example():
    spoken = to_speech_text("Reçu en date du 07/08/2024, montant 42.570 TND")
    assert spoken == (
        "Reçu en date du سبعة أوت ألفين وأربعة وعشرين, montant "
        "اثنين وأربعين دينار وخمسمائة وسبعين مليم"
    )


def test_providers_and_cache_see_only_the_normalized_text(tmp_path):
    provider = FakeTTS("elevenlabs")
    with make_client(tmp_path, {"elevenlabs": provider}) as client:
        response = post_tts(client, {"text": "المبلغ 42.570 TND"})
    spoken = "المبلغ اثنين وأربعين دينار وخمسمائة وسبعين مليم"
    assert response.status_code == 200
    assert provider.texts == [spoken]
    cache = TTSService(Settings(tts_cache_dir=str(tmp_path))).cache
    key = TTSCache.key("elevenlabs", provider.voice, provider.model, spoken)
    assert cache.get(key, "mp3") is not None
    raw_key = TTSCache.key("elevenlabs", provider.voice, provider.model, "المبلغ 42.570 TND")
    assert cache.get(raw_key, "mp3") is None
