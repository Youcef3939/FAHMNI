import asyncio
import base64
import json
import logging
import xml.etree.ElementTree as ET

import httpx
import pytest
from fastapi.testclient import TestClient

from app.config import Settings
from app.main import create_app
from app.providers import ProviderError
from app.tts import (
    AzureTTS,
    ElevenLabsTTS,
    GeminiTTS,
    TTSCache,
    TTSService,
    clean_tts_text,
)

from .conftest import APP_KEY, AUTH, FakeKnowledge, FakeSpeech, FakeVision


@pytest.fixture(autouse=True)
def pauses(monkeypatch):
    """Record the retry pauses instead of really waiting for them."""
    recorded: list[float] = []

    async def fake_pause(seconds):
        recorded.append(seconds)

    monkeypatch.setattr("app.tts._pause", fake_pause)
    return recorded


class FakeTTS:
    content_type = "audio/mpeg"
    extension = "mp3"
    voice = "voice"
    model = "model"

    def __init__(self, name="elevenlabs", *, error=None, delay=0.0):
        self.name = name
        self.error = error
        self.delay = delay
        self.texts: list[str] = []

    def configured(self) -> bool:
        return True

    async def synthesize(self, text: str) -> bytes:
        self.texts.append(text)
        if self.delay:
            await asyncio.sleep(self.delay)
        if self.error:
            raise self.error
        return b"mp3:" + text.encode("utf-8")


def make_client(tmp_path, providers, **settings):
    config = Settings(app_key=APP_KEY, tts_cache_dir=str(tmp_path), **settings)
    app = create_app(
        config,
        vision=FakeVision(),
        speech=FakeSpeech(),
        knowledge=FakeKnowledge(),
        tts=TTSService(config, providers=providers),
    )
    return TestClient(app)


def post_tts(client, body, headers=AUTH):
    return client.post("/tts", content=json.dumps(body), headers=headers)


# ---- endpoint ---------------------------------------------------------------------


def test_tts_returns_audio_with_content_type_and_default_provider(tmp_path):
    default, other = FakeTTS("elevenlabs"), FakeTTS("azure")
    with make_client(tmp_path, {"elevenlabs": default, "azure": other}) as client:
        response = post_tts(client, {"text": "مرحبا"})
    assert response.status_code == 200
    assert response.headers["content-type"] == "audio/mpeg"
    assert response.headers["cache-control"] == "no-store"
    assert response.content == "mp3:مرحبا".encode()
    assert default.texts == ["مرحبا"] and other.texts == []


def test_tts_provider_can_be_chosen_per_request(tmp_path):
    default, other = FakeTTS("elevenlabs"), FakeTTS("azure")
    with make_client(tmp_path, {"elevenlabs": default, "azure": other}) as client:
        assert post_tts(client, {"text": "x", "provider": "azure"}).status_code == 200
        bad = post_tts(client, {"text": "x", "provider": "nope"})
    assert other.texts == ["x"] and default.texts == []
    assert bad.status_code == 400
    assert bad.json()["reason"] == "unknown_provider"


def test_tts_default_provider_comes_from_settings(tmp_path):
    assert Settings().tts_provider == "elevenlabs"
    default, other = FakeTTS("elevenlabs"), FakeTTS("gemini")
    providers = {"elevenlabs": default, "gemini": other}
    with make_client(tmp_path, providers, tts_provider="gemini") as client:
        post_tts(client, {"text": "x"})
    assert other.texts == ["x"] and default.texts == []


def test_tts_results_are_cached_on_disk_by_hash(tmp_path):
    provider = FakeTTS()
    with make_client(tmp_path, {"elevenlabs": provider}) as client:
        first = post_tts(client, {"text": "فاتورة STEG"})
        second = post_tts(client, {"text": "فاتورة STEG"})
        third = post_tts(client, {"text": "نص آخر"})
    assert first.content == second.content
    assert provider.texts == ["فاتورة STEG", "نص آخر"]  # the repeat was a cache hit
    assert third.status_code == 200
    names = sorted(p.name for p in tmp_path.iterdir())
    assert len(names) == 2 and all(n.endswith(".mp3") for n in names)
    assert not any("STEG" in n for n in names)  # the text itself is never a file name


def test_tts_with_cache_off_writes_nothing_to_disk(tmp_path):
    provider = FakeTTS()
    with make_client(tmp_path, {"elevenlabs": provider}) as client:
        first = post_tts(client, {"text": "1 2 3 4", "cache": False})
        second = post_tts(client, {"text": "1 2 3 4", "cache": False})
    assert first.status_code == second.status_code == 200
    assert len(provider.texts) == 2  # never answered from the cache
    assert list(tmp_path.iterdir()) == []


def test_cache_key_depends_on_provider_voice_model_and_text():
    key = TTSCache.key("elevenlabs", "v", "m", "t")
    assert key == TTSCache.key("elevenlabs", "v", "m", "t")
    variants = {
        key,
        TTSCache.key("azure", "v", "m", "t"),
        TTSCache.key("elevenlabs", "v2", "m", "t"),
        TTSCache.key("elevenlabs", "v", "m2", "t"),
        TTSCache.key("elevenlabs", "v", "m", "t2"),
    }
    assert len(variants) == 5


def test_tts_text_is_capped_at_400_characters(tmp_path):
    provider = FakeTTS()
    with make_client(tmp_path, {"elevenlabs": provider}) as client:
        assert post_tts(client, {"text": "ا" * 400}).status_code == 200
        too_long = post_tts(client, {"text": "ا" * 401})
        empty = post_tts(client, {"text": "  \n "})
        no_text = post_tts(client, {"provider": "azure"})
        not_json = client.post("/tts", content=b"{nope", headers=AUTH)
    assert too_long.status_code == 400 and too_long.json()["reason"] == "text_too_long"
    assert empty.status_code == 400
    assert no_text.status_code == 400
    assert not_json.status_code == 400
    assert len(provider.texts) == 1


def test_tts_strips_control_characters_before_the_provider(tmp_path):
    provider = FakeTTS()
    with make_client(tmp_path, {"elevenlabs": provider}) as client:
        post_tts(client, {"text": "سلام\u0000 \u0008عليكم\u001f\n\nمرحبا"})
    assert provider.texts == ["سلام عليكم مرحبا"]


def test_tts_provider_error_is_a_generic_503_without_provider_text(tmp_path):
    secret = "upstream said: key sk-123 is invalid for text الفاتورة"
    provider = FakeTTS(error=ProviderError(secret, "provider_busy"))
    with make_client(tmp_path, {"elevenlabs": provider}) as client:
        response = post_tts(client, {"text": "الفاتورة"})
    assert response.status_code == 503
    assert response.json() == {
        "detail": "The speech service is unavailable. Please try again.",
        "reason": "provider_busy",
    }
    assert "sk-123" not in response.text and "upstream" not in response.text


def test_tts_has_a_deadline(tmp_path):
    provider = FakeTTS(delay=2)
    with make_client(tmp_path, {"elevenlabs": provider}, tts_timeout_s=0.05) as client:
        response = post_tts(client, {"text": "x"})
    assert response.status_code == 504
    assert response.json()["reason"] == "timeout"


def test_tts_logs_provider_length_and_latency_but_never_the_text(tmp_path, caplog):
    caplog.set_level(logging.INFO, logger="fahimni.metrics")
    text = "فاتورة سرية zzsecretzz"
    with make_client(tmp_path, {"elevenlabs": FakeTTS()}) as client:
        post_tts(client, {"text": text})
    logged = [json.loads(r.getMessage()) for r in caplog.records if r.name == "fahimni.metrics"]
    entry = next(e for e in logged if e["step"] == "tts")
    assert entry["provider"] == "elevenlabs"
    assert entry["chars"] == len(text)
    assert "latency_ms" in entry
    assert "سرية" not in caplog.text and "zzsecretzz" not in caplog.text


def test_tts_requires_the_app_key(tmp_path):
    with make_client(tmp_path, {"elevenlabs": FakeTTS()}) as client:
        assert post_tts(client, {"text": "x"}, headers={}).status_code == 401


# ---- providers --------------------------------------------------------------------


def test_clean_tts_text_removes_xml_invalid_characters():
    assert clean_tts_text("a\x00b\x0bc\x7fd\ud800e￿f") == "a b c d e f"
    assert clean_tts_text("  a \t b\r\n c ") == "a b c"


@pytest.mark.asyncio
async def test_azure_ssml_is_well_formed_with_a_quoted_voice_name():
    captured = {}
    pcm = b"\x01\x00" * 50

    async def handler(request: httpx.Request) -> httpx.Response:
        captured["headers"] = request.headers
        captured["url"] = str(request.url)
        captured["ssml"] = request.content.decode("utf-8")
        return httpx.Response(200, content=pcm)

    settings = Settings(azure_speech_key="azure-key", azure_speech_region="westeurope")
    async with httpx.AsyncClient(transport=httpx.MockTransport(handler)) as client:
        audio = await AzureTTS(settings, client).synthesize("نص <&> \x00 \x08ثاني")

    assert captured["headers"]["x-microsoft-outputformat"] == "raw-24khz-16bit-mono-pcm"
    assert audio[:4] == b"RIFF" and audio.endswith(pcm)
    assert captured["url"] == "https://westeurope.tts.speech.microsoft.com/cognitiveservices/v1"
    assert captured["headers"]["ocp-apim-subscription-key"] == "azure-key"
    assert captured["headers"]["content-type"] == "application/ssml+xml"
    assert 'name="ar-TN-ReemNeural"' in captured["ssml"]
    assert "&lt;&amp;&gt;" in captured["ssml"]
    assert "\x00" not in captured["ssml"] and "\x08" not in captured["ssml"]
    root = ET.fromstring(captured["ssml"])  # raises if the SSML is not well-formed XML
    voice = root.find("{http://www.w3.org/2001/10/synthesis}voice")
    assert voice.attrib["name"] == "ar-TN-ReemNeural"
    assert voice.text == "نص <&> ثاني"


@pytest.mark.asyncio
@pytest.mark.parametrize("voice_id", [None, "CustomVoice123"])
async def test_elevenlabs_uses_the_configured_voice_id_and_returns_wav(voice_id):
    captured = {}
    pcm = b"\x01\x00" * 50

    async def handler(request: httpx.Request) -> httpx.Response:
        captured["path"] = request.url.path
        captured["query"] = dict(request.url.params)
        captured["key"] = request.headers["xi-api-key"]
        captured["body"] = json.loads(request.content)
        return httpx.Response(200, content=pcm, headers={"content-type": "audio/pcm"})

    extra = {"elevenlabs_voice_id": voice_id} if voice_id else {}
    settings = Settings(elevenlabs_api_key="el-key", **extra)
    async with httpx.AsyncClient(transport=httpx.MockTransport(handler)) as client:
        provider = ElevenLabsTTS(settings, client)
        audio = await provider.synthesize("مرحبا")

    assert audio[:4] == b"RIFF" and audio.endswith(pcm)
    assert provider.content_type == "audio/wav"
    assert captured["path"] == f"/v1/text-to-speech/{voice_id or 'GLRyn2pNxpZ4FAjmlY3z'}"
    assert captured["query"] == {"output_format": "pcm_24000"}
    assert captured["key"] == "el-key"
    assert captured["body"] == {"text": "مرحبا", "model_id": "eleven_multilingual_v2"}


def test_elevenlabs_voice_id_is_read_from_the_environment(monkeypatch):
    monkeypatch.setenv("ELEVENLABS_VOICE_ID", "FromEnv42")
    monkeypatch.setenv("TTS_FALLBACK", "azure, gemini")
    config = Settings.from_env()
    assert ElevenLabsTTS(config).voice == "FromEnv42"
    assert config.tts_fallback == ("azure", "gemini")


@pytest.mark.asyncio
@pytest.mark.parametrize("make", [
    lambda c: ElevenLabsTTS(Settings(elevenlabs_api_key="k"), c),
    lambda c: AzureTTS(Settings(azure_speech_key="k", azure_speech_region="westeurope"), c),
])
async def test_every_provider_leads_with_500ms_of_silence(make):
    import io
    import wave

    pcm = b"\x07\x00" * 100

    async def handler(request: httpx.Request) -> httpx.Response:
        return httpx.Response(200, content=pcm)

    async with httpx.AsyncClient(transport=httpx.MockTransport(handler)) as client:
        audio = await make(client).synthesize("x")
    with wave.open(io.BytesIO(audio)) as wav:
        assert (wav.getnchannels(), wav.getsampwidth(), wav.getframerate()) == (1, 2, 24000)
        frames = wav.readframes(wav.getnframes())
    silence = int(24000 * 0.5) * 2
    assert frames[:silence] == b"\x00" * silence and frames[silence:] == pcm


@pytest.mark.asyncio
@pytest.mark.parametrize(
    ("status", "reason"), [(429, "provider_busy"), (400, "provider_rejected"), (500, "provider_unavailable")]
)
async def test_elevenlabs_errors_become_provider_errors_without_upstream_text(status, reason):
    async def handler(request: httpx.Request) -> httpx.Response:
        return httpx.Response(status, json={"detail": "secret upstream message"})

    async with httpx.AsyncClient(transport=httpx.MockTransport(handler)) as client:
        provider = ElevenLabsTTS(Settings(elevenlabs_api_key="el-key"), client)
        with pytest.raises(ProviderError) as caught:
            await provider.synthesize("x")
    assert caught.value.reason == reason
    assert "secret upstream" not in str(caught.value)


@pytest.mark.asyncio
async def test_unconfigured_provider_raises_not_configured():
    with pytest.raises(ProviderError) as caught:
        await ElevenLabsTTS(Settings()).synthesize("x")
    assert caught.value.reason == "not_configured"


@pytest.mark.asyncio
async def test_gemini_tts_returns_wav_built_from_pcm():
    pcm = b"\x01\x00" * 100
    captured = {}

    async def handler(request: httpx.Request) -> httpx.Response:
        captured["body"] = json.loads(request.content)
        captured["key"] = request.headers["x-goog-api-key"]
        return httpx.Response(
            200,
            json={
                "candidates": [
                    {
                        "content": {
                            "parts": [
                                {
                                    "inlineData": {
                                        "mimeType": "audio/L16;codec=pcm;rate=24000",
                                        "data": base64.b64encode(pcm).decode(),
                                    }
                                }
                            ]
                        }
                    }
                ]
            },
        )

    settings = Settings(
        gemini_api_key="g-key",
        gemini_tts_style="Speak slowly and clearly in a warm Tunisian Derja accent",
    )
    async with httpx.AsyncClient(transport=httpx.MockTransport(handler)) as client:
        provider = GeminiTTS(settings, client)
        audio = await provider.synthesize("مرحبا")

    assert provider.content_type == "audio/wav"
    assert audio[:4] == b"RIFF" and audio[8:12] == b"WAVE" and audio.endswith(pcm)
    prompt = captured["body"]["contents"][0]["parts"][0]["text"]
    assert prompt == "Speak slowly and clearly in a warm Tunisian Derja accent: مرحبا"
    assert captured["body"]["generationConfig"]["responseModalities"] == ["AUDIO"]
    assert captured["key"] == "g-key"


@pytest.mark.asyncio
async def test_gemini_tts_without_audio_is_a_provider_error():
    async def handler(request: httpx.Request) -> httpx.Response:
        return httpx.Response(200, json={"candidates": []})

    async with httpx.AsyncClient(transport=httpx.MockTransport(handler)) as client:
        provider = GeminiTTS(Settings(gemini_api_key="g-key"), client)
        with pytest.raises(ProviderError) as caught:
            await provider.synthesize("x")
    assert caught.value.reason == "no_content"


def _gemini_audio_response(pcm: bytes, rate: int = 24000) -> httpx.Response:
    return httpx.Response(
        200,
        json={"candidates": [{"content": {"parts": [{"inlineData": {
            "mimeType": f"audio/L16;codec=pcm;rate={rate}",
            "data": base64.b64encode(pcm).decode(),
        }}]}}]},
    )


@pytest.mark.asyncio
@pytest.mark.parametrize("rate", [24000, 16000])
async def test_gemini_tts_prepends_500ms_of_zero_pcm_in_the_same_format(rate):
    import io
    import wave

    pcm = b"\x01\x00" * 100

    async def handler(request: httpx.Request) -> httpx.Response:
        return _gemini_audio_response(pcm, rate)

    async with httpx.AsyncClient(transport=httpx.MockTransport(handler)) as client:
        audio = await GeminiTTS(Settings(gemini_api_key="g-key"), client).synthesize("x")

    with wave.open(io.BytesIO(audio)) as wav:
        assert (wav.getnchannels(), wav.getsampwidth(), wav.getframerate()) == (1, 2, rate)
        frames = wav.readframes(wav.getnframes())
    silence = int(rate * 0.5) * 2
    assert frames[:silence] == b"\x00" * silence
    assert frames[silence:] == pcm


@pytest.mark.asyncio
async def test_gemini_tts_does_not_retry_other_errors():
    calls = []

    async def handler(request: httpx.Request) -> httpx.Response:
        calls.append(1)
        return httpx.Response(429, json={"error": "busy"})

    async with httpx.AsyncClient(transport=httpx.MockTransport(handler)) as client:
        with pytest.raises(ProviderError) as caught:
            await GeminiTTS(Settings(gemini_api_key="g-key"), client).synthesize("x")
    assert caught.value.reason == "provider_busy"
    assert len(calls) == 1


def test_cache_key_is_versioned_and_includes_the_provider(monkeypatch):
    import app.tts as tts_module

    current = TTSCache.key("gemini", "v", "m", "t")
    monkeypatch.setattr(tts_module, "CACHE_KEY_VERSION", "v-old")
    assert TTSCache.key("gemini", "v", "m", "t") != current  # old entries are never reused
    assert TTSCache.key("azure", "v", "m", "t") != TTSCache.key("gemini", "v", "m", "t")


# ---- retry and fallback -----------------------------------------------------------


def busy():
    return ProviderError("busy", "provider_busy")


class FlakyTTS(FakeTTS):
    """Fails with ``error`` for the first ``failures`` calls, then speaks."""

    def __init__(self, name, error, failures):
        super().__init__(name)
        self.error, self.failures = error, failures

    async def synthesize(self, text):
        self.texts.append(text)
        if len(self.texts) <= self.failures:
            raise self.error
        return b"ok:" + self.name.encode()


def make_service(tmp_path, providers, fallback=("elevenlabs",), **settings):
    config = Settings(tts_cache_dir=str(tmp_path), tts_fallback=fallback, **settings)
    return TTSService(config, providers=providers)


@pytest.mark.asyncio
@pytest.mark.parametrize("reason", ["provider_busy", "no_content", "provider_unavailable"])
async def test_transient_error_is_retried_once_after_one_second(tmp_path, pauses, reason):
    azure = FlakyTTS("azure", ProviderError("x", reason), failures=1)
    service = make_service(tmp_path, {"azure": azure, "elevenlabs": FakeTTS("elevenlabs")})
    audio, _ = await service.synthesize("hello", azure)
    assert audio == b"ok:azure"
    assert len(azure.texts) == 2 and pauses == [1.0]


@pytest.mark.asyncio
async def test_falls_back_to_the_next_provider_after_the_retry_fails(tmp_path, pauses):
    azure = FlakyTTS("azure", busy(), failures=99)
    eleven = FakeTTS("elevenlabs")
    service = make_service(tmp_path, {"azure": azure, "elevenlabs": eleven})
    audio, content_type = await service.synthesize("hello", azure)
    assert audio == b"mp3:hello" and content_type == "audio/mpeg"
    assert len(azure.texts) == 2 and eleven.texts == ["hello"] and pauses == [1.0]
    # The fallback audio is cached under the fallback provider, not the requested one.
    key = TTSCache.key("elevenlabs", eleven.voice, eleven.model, "hello")
    assert service.cache.get(key, "mp3") == b"mp3:hello"
    assert service.cache.get(TTSCache.key("azure", azure.voice, azure.model, "hello"), "mp3") is None


@pytest.mark.asyncio
async def test_all_providers_failing_raises_the_last_provider_error(tmp_path):
    azure = FlakyTTS("azure", busy(), failures=99)
    eleven = FlakyTTS("elevenlabs", ProviderError("down", "provider_unavailable"), failures=99)
    service = make_service(tmp_path, {"azure": azure, "elevenlabs": eleven})
    with pytest.raises(ProviderError) as caught:
        await service.synthesize("hello", azure)
    assert caught.value.reason == "provider_unavailable"
    assert len(azure.texts) == 2 and len(eleven.texts) == 2


@pytest.mark.asyncio
@pytest.mark.parametrize("reason", ["provider_rejected", "bad_output", "not_configured"])
async def test_other_errors_fall_back_at_once_without_a_retry(tmp_path, pauses, reason):
    azure = FlakyTTS("azure", ProviderError("no", reason), failures=99)
    eleven = FakeTTS("elevenlabs")
    service = make_service(tmp_path, {"azure": azure, "elevenlabs": eleven})
    report: dict = {}
    await service.synthesize("hello", azure, report=report)
    assert len(azure.texts) == 1 and len(eleven.texts) == 1 and pauses == []
    assert report == {"provider": "elevenlabs", "cached": False}
    await service.synthesize("hello", azure, report=report)
    assert report == {"provider": "elevenlabs", "cached": True}


@pytest.mark.asyncio
async def test_fallback_order_skips_the_chosen_and_unconfigured_providers(tmp_path):
    class Unconfigured(FakeTTS):
        def configured(self):
            return False

    gemini = FlakyTTS("gemini", busy(), failures=99)
    azure, eleven = Unconfigured("azure"), FakeTTS("elevenlabs")
    service = make_service(
        tmp_path,
        {"gemini": gemini, "azure": azure, "elevenlabs": eleven},
        fallback=("gemini", "azure", "elevenlabs"),
    )
    await service.synthesize("hello", gemini)
    assert len(gemini.texts) == 2 and azure.texts == [] and eleven.texts == ["hello"]


@pytest.mark.asyncio
async def test_no_fallback_configured_means_only_the_retry(tmp_path):
    azure = FlakyTTS("azure", busy(), failures=99)
    service = make_service(tmp_path, {"azure": azure, "elevenlabs": FakeTTS()}, fallback=())
    with pytest.raises(ProviderError):
        await service.synthesize("hello", azure)
    assert len(azure.texts) == 2


@pytest.mark.asyncio
async def test_cached_audio_skips_the_provider_entirely(tmp_path):
    azure = FlakyTTS("azure", busy(), failures=0)
    service = make_service(tmp_path, {"azure": azure, "elevenlabs": FakeTTS()})
    await service.synthesize("hello", azure)
    await service.synthesize("hello", azure)
    assert len(azure.texts) == 1


@pytest.mark.asyncio
async def test_retry_and_fallback_logs_never_contain_the_text(tmp_path, caplog):
    azure = FlakyTTS("azure", busy(), failures=99)
    service = make_service(tmp_path, {"azure": azure, "elevenlabs": FakeTTS("elevenlabs")})
    with caplog.at_level(logging.DEBUG):
        await service.synthesize("zzsecretzz", azure)
    logged = [r for r in caplog.records if r.name == "fahimni.tts"]
    assert logged and all("zzsecretzz" not in r.getMessage() for r in logged)


# ---- fallback on timeout ----------------------------------------------------------


@pytest.mark.asyncio
async def test_slow_primary_is_abandoned_for_the_fallback_without_a_retry(tmp_path, pauses):
    gemini, eleven = FakeTTS("gemini", delay=5), FakeTTS("elevenlabs")
    service = make_service(
        tmp_path, {"gemini": gemini, "elevenlabs": eleven}, tts_provider_timeout_s=0.05
    )
    audio, _ = await service.synthesize("hello", gemini)
    assert audio == b"mp3:hello"
    assert len(gemini.texts) == 1 and eleven.texts == ["hello"] and pauses == []


@pytest.mark.asyncio
async def test_primary_that_hangs_on_its_retry_still_falls_back(tmp_path):
    class BusyThenHung(FakeTTS):
        async def synthesize(self, text):
            self.texts.append(text)
            if len(self.texts) == 1:
                raise busy()
            await asyncio.sleep(5)

    gemini, eleven = BusyThenHung("gemini"), FakeTTS("elevenlabs")
    service = make_service(
        tmp_path, {"gemini": gemini, "elevenlabs": eleven}, tts_provider_timeout_s=0.05
    )
    audio, _ = await service.synthesize("hello", gemini)
    assert audio == b"mp3:hello" and len(gemini.texts) == 2


@pytest.mark.asyncio
async def test_the_last_provider_is_not_cut_by_the_provider_limit(tmp_path):
    gemini, eleven = FakeTTS("gemini", delay=5), FakeTTS("elevenlabs", delay=0.2)
    service = make_service(
        tmp_path, {"gemini": gemini, "elevenlabs": eleven}, tts_provider_timeout_s=0.05
    )
    audio, _ = await service.synthesize("hello", gemini)
    assert audio == b"mp3:hello"


def test_endpoint_answers_from_the_fallback_when_the_primary_is_slow(tmp_path, caplog):
    providers = {"gemini": FakeTTS("gemini", delay=5), "elevenlabs": FakeTTS("elevenlabs")}
    with make_client(
        tmp_path, providers, tts_provider="gemini", tts_timeout_s=2, tts_provider_timeout_s=0.05
    ) as client:
        response = post_tts(client, {"text": "zzsecretzz"})
    assert response.status_code == 200 and response.content == b"mp3:zzsecretzz"
    assert "reason=timeout" in caplog.text and "zzsecretzz" not in caplog.text


def test_default_provider_limit_leaves_the_fallback_time():
    assert Settings().tts_provider_timeout_s <= Settings().tts_timeout_s / 2
    with pytest.raises(ValueError, match="timeout"):
        Settings(tts_provider_timeout_s=0)


def test_unknown_fallback_name_is_rejected():
    with pytest.raises(ValueError, match="TTS_FALLBACK"):
        Settings(tts_fallback=("nope",))


def test_endpoint_says_which_provider_answered(tmp_path):
    with make_client(tmp_path, {"elevenlabs": FakeTTS("elevenlabs")}) as client:
        for cache in ("miss", "hit"):
            response = post_tts(client, {"text": "hello", "provider": "elevenlabs"})
            assert response.headers["x-tts-provider"] == "elevenlabs"
            assert response.headers["x-tts-cache"] == cache


def test_endpoint_uses_the_fallback_when_the_provider_is_busy(tmp_path):
    azure = FlakyTTS("azure", busy(), failures=99)
    eleven = FakeTTS("elevenlabs")
    with make_client(tmp_path, {"azure": azure, "elevenlabs": eleven}) as client:
        response = post_tts(client, {"text": "مرحبا", "provider": "azure"})
    assert response.status_code == 200 and response.content == "mp3:مرحبا".encode()


@pytest.mark.asyncio
@pytest.mark.parametrize(
    ("style", "expected"),
    [
        ("", "مرحبا"),  # the default: no style, the request text is just the text
        ("   ", "مرحبا"),
        ("Speak in a Tunisian accent", "Speak in a Tunisian accent: مرحبا"),
        ("  calm and slow  ", "calm and slow: مرحبا"),
    ],
)
async def test_gemini_style_is_an_optional_prefix_only_when_set(style, expected):
    prompts = []

    async def handler(request: httpx.Request) -> httpx.Response:
        body = json.loads(request.content)
        prompts.append(body["contents"][0]["parts"][0]["text"])
        # The style must be an instruction, not part of what is voiced: it is never sent
        # as a second text part and the only text Gemini is asked to speak follows "<style>: ".
        assert len(body["contents"][0]["parts"]) == 1
        return _gemini_audio_response(b"\x01\x00" * 10)

    settings = Settings(gemini_api_key="g-key", gemini_tts_style=style)
    async with httpx.AsyncClient(transport=httpx.MockTransport(handler)) as client:
        await GeminiTTS(settings, client).synthesize("مرحبا")
    assert prompts == [expected]


def test_gemini_style_defaults_to_empty_and_is_read_from_the_environment(monkeypatch):
    monkeypatch.delenv("GEMINI_TTS_STYLE", raising=False)
    assert Settings().gemini_tts_style == ""
    monkeypatch.setenv("GEMINI_TTS_STYLE", "calm")
    assert Settings.from_env().gemini_tts_style == "calm"


@pytest.mark.asyncio
async def test_gemini_logs_never_contain_the_text_or_the_style(caplog):
    async def handler(request: httpx.Request) -> httpx.Response:
        return httpx.Response(500, json={"error": "zzsecretzz"})

    settings = Settings(gemini_api_key="g-key", gemini_tts_style="stylemarker")
    async with httpx.AsyncClient(transport=httpx.MockTransport(handler)) as client:
        with caplog.at_level(logging.DEBUG):
            with pytest.raises(ProviderError):
                await GeminiTTS(settings, client).synthesize("zzsecretzz")
    assert all("zzsecretzz" not in r.getMessage() for r in caplog.records)
