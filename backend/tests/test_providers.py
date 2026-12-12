import asyncio
import json
import time

import httpx
import pytest
from fastapi.testclient import TestClient

from app.config import Settings
from app.main import create_app
from app.models import DocumentFields, Explanation
from app.providers import GeminiProvider, GroqWhisperProvider, ProviderError

from .conftest import APP_KEY, AUTH, make_png


@pytest.mark.asyncio
async def test_gemini_classifies_to_structured_fields():
    fields_json = {
        "doc_type": "utility_bill",
        "issuer": "STEG",
        "amount": "42 TND",
        "deadline": "2026-12-20",
        "action": "Pay before the due date.",
        "confidence": 0.9,
        "readable": True,
    }

    async def handler(request: httpx.Request) -> httpx.Response:
        assert request.headers["x-goog-api-key"] == "test-key"
        body = json.loads(request.content)
        assert body["generationConfig"]["responseMimeType"] == "application/json"
        return httpx.Response(
            200,
            json={
                "candidates": [
                    {"content": {"parts": [{"text": json.dumps(fields_json)}]}}
                ]
            },
        )

    async with httpx.AsyncClient(transport=httpx.MockTransport(handler)) as client:
        provider = GeminiProvider(Settings(gemini_api_key="test-key"), client)
        result = await provider.classify("sample bill")

    assert result == DocumentFields.model_validate(fields_json)


@pytest.mark.asyncio
async def test_gemini_returns_derja_explanation_and_checklist():
    expected = {
        "message": "الفاتورة تتخلص قبل 20 ديسمبر.",
        "checklist": ["تثبت من المبلغ المكتوب في الفاتورة."],
    }

    async def handler(request: httpx.Request) -> httpx.Response:
        body = json.loads(request.content)
        assert body["generationConfig"]["responseMimeType"] == "application/json"
        return httpx.Response(
            200,
            json={
                "candidates": [
                    {"content": {"parts": [{"text": json.dumps(expected)}]}}
                ]
            },
        )

    fields = DocumentFields(
        doc_type="utility_bill",
        issuer="STEG",
        amount="42 TND",
        deadline="2026-12-20",
        action="Pay on time",
        confidence=0.9,
        readable=True,
    )
    async with httpx.AsyncClient(transport=httpx.MockTransport(handler)) as client:
        provider = GeminiProvider(Settings(gemini_api_key="test-key"), client)
        result = await provider.explain(fields, ["Follow the bill instructions."])

    assert result == Explanation.model_validate(expected)


@pytest.mark.asyncio
async def test_groq_transcribes_audio_using_configured_model():
    async def handler(request: httpx.Request) -> httpx.Response:
        assert request.headers["authorization"] == "Bearer test-key"
        assert b"whisper-large-v3-turbo" in request.content
        assert b"voice-sample" in request.content
        return httpx.Response(200, json={"text": "قداش؟"})

    async with httpx.AsyncClient(transport=httpx.MockTransport(handler)) as client:
        provider = GroqWhisperProvider(Settings(groq_api_key="test-key"), client)
        transcript = await provider.transcribe(b"voice-sample", "audio/mpeg")

    assert transcript == "قداش؟"


@pytest.mark.asyncio
async def test_groq_forces_arabic_and_biases_recognition_with_the_command_words():
    from app.intents import WHISPER_PROMPT

    captured = {}

    async def handler(request: httpx.Request) -> httpx.Response:
        captured["body"] = request.content
        return httpx.Response(200, json={"text": "نعم"})

    async with httpx.AsyncClient(transport=httpx.MockTransport(handler)) as client:
        provider = GroqWhisperProvider(Settings(groq_api_key="test-key"), client)
        await provider.transcribe(b"voice-sample", "audio/mpeg")

    body = captured["body"]
    assert b'name="language"\r\n\r\nar\r\n' in body
    assert b'name="prompt"\r\n\r\n' + WHISPER_PROMPT.encode("utf-8") + b"\r\n" in body
    assert len(WHISPER_PROMPT) < 150  # short: Groq limits the prompt's length


@pytest.mark.parametrize(
    ("content_type", "expected"),
    [
        ("audio/mp4", ("audio.m4a", "audio/mp4")),
        ("audio/m4a", ("audio.m4a", "audio/mp4")),
        ("audio/mpeg", ("audio.mp3", "audio/mpeg")),
        ("audio/mp3", ("audio.mp3", "audio/mpeg")),
        ("audio/wav", ("audio.wav", "audio/wav")),
        ("audio/x-wav", ("audio.wav", "audio/wav")),
        ("audio/webm", ("audio.webm", "audio/webm")),
        ("audio/ogg", ("audio.ogg", "audio/ogg")),
        ("Audio/MP4; codecs=mp4a.40.2", ("audio.m4a", "audio/mp4")),
        ("audio/aac", ("audio.m4a", "audio/mp4")),
        ("", ("audio.m4a", "audio/mp4")),
    ],
)
def test_audio_upload_name_follows_the_content_type(content_type, expected):
    from app.providers import audio_upload_name

    assert audio_upload_name(content_type) == expected


@pytest.mark.asyncio
async def test_groq_upload_has_a_file_name_extension_and_matching_part_type():
    captured = {}

    async def handler(request: httpx.Request) -> httpx.Response:
        captured["body"] = request.content
        return httpx.Response(200, json={"text": "نعم"})

    async with httpx.AsyncClient(transport=httpx.MockTransport(handler)) as client:
        provider = GroqWhisperProvider(Settings(groq_api_key="test-key"), client)
        await provider.transcribe(b"voice-sample", "audio/mp4")

    assert b'name="file"; filename="audio.m4a"' in captured["body"]
    assert b"Content-Type: audio/mp4" in captured["body"]


@pytest.mark.asyncio
async def test_groq_rejection_logs_status_and_error_but_not_audio_or_transcript(caplog):
    from app.providers import ProviderError

    async def handler(request: httpx.Request) -> httpx.Response:
        return httpx.Response(
            400,
            json={"error": {"message": "file must be one of the supported formats",
                            "type": "invalid_request_error"}},
        )

    async with httpx.AsyncClient(transport=httpx.MockTransport(handler)) as client:
        provider = GroqWhisperProvider(Settings(groq_api_key="test-key"), client)
        with caplog.at_level("WARNING", logger="fahimni.providers"):
            with pytest.raises(ProviderError) as info:
                await provider.transcribe(b"secret-audio-bytes", "audio/mp4")

    assert info.value.reason == "provider_rejected"
    assert "status=400" in caplog.text
    assert "invalid_request_error" in caplog.text
    assert "secret-audio-bytes" not in caplog.text
    assert "test-key" not in caplog.text


def _groq_replying(*statuses):
    """A GroqWhisperProvider whose calls get these statuses in turn."""
    bodies = []

    async def handler(request: httpx.Request) -> httpx.Response:
        bodies.append(request.content)
        status = statuses[min(len(bodies), len(statuses)) - 1]
        if status != 200:
            return httpx.Response(status, json={"error": {"message": "prompt is too long"}})
        return httpx.Response(200, json={"text": "نعم"})

    client = httpx.AsyncClient(transport=httpx.MockTransport(handler))
    return GroqWhisperProvider(Settings(groq_api_key="test-key"), client), bodies


@pytest.mark.asyncio
async def test_groq_retries_once_without_the_prompt_when_the_request_is_rejected():
    provider, bodies = _groq_replying(400, 200)
    assert await provider.transcribe(b"voice-sample", "audio/mp4") == "نعم"
    first, second = bodies
    assert b'name="prompt"' in first and b'name="prompt"' not in second
    for body in bodies:  # the retry is otherwise the same request
        assert b'name="language"' in body and b'name="model"' in body and b"voice-sample" in body


@pytest.mark.asyncio
@pytest.mark.parametrize(
    ("status", "calls", "reason"),
    [(400, 2, "provider_rejected"), (429, 1, "provider_busy"), (500, 1, "provider_unavailable")],
)
async def test_groq_retries_only_a_rejection_and_only_once(status, calls, reason):
    provider, bodies = _groq_replying(status)
    with pytest.raises(ProviderError) as caught:
        await provider.transcribe(b"voice-sample", "audio/mp4")
    assert caught.value.reason == reason and len(bodies) == calls


@pytest.mark.asyncio
async def test_prompts_state_the_issuer_rule():
    prompts = []

    async def handler(request: httpx.Request) -> httpx.Response:
        prompts.append(json.loads(request.content)["contents"][0]["parts"][0]["text"])
        text = json.dumps({"doc_type": "utility_bill", "confidence": 0.9, "readable": True})
        if len(prompts) == 1:
            text = "SONEDE"
        return httpx.Response(200, json={"candidates": [{"content": {"parts": [{"text": text}]}}]})

    async with httpx.AsyncClient(transport=httpx.MockTransport(handler)) as client:
        provider = GeminiProvider(Settings(gemini_api_key="test-key"), client)
        await provider.read(b"image", "image/png")
        await provider.classify("sample bill")

    read_prompt, classify_prompt = prompts
    assert "company that bills the customer" in read_prompt
    for needle in ("never a ministry", "Ministère de", "use null", "Never guess"):
        assert needle in classify_prompt
    for issuer in ("STEG", "SONEDE", "ONAS", "Topnet", "Tunisie Telecom", "Ooredoo",
                   "Orange", "CNAM", "CNSS", "La Poste"):
        assert issuer in classify_prompt


# ---- one retry on 429 / 503 -------------------------------------------------------


@pytest.fixture
def gemini_pauses(monkeypatch):
    recorded: list[float] = []

    async def fake_pause(seconds):
        recorded.append(seconds)

    monkeypatch.setattr("app.providers._pause", fake_pause)
    return recorded


def _gemini_replying(*statuses):
    """A GeminiProvider whose calls get these statuses in turn (200 carries a text answer)."""
    calls = []

    async def handler(request: httpx.Request) -> httpx.Response:
        calls.append(1)
        status = statuses[min(len(calls), len(statuses)) - 1]
        if status != 200:
            return httpx.Response(status, json={"error": "upstream detail"})
        return httpx.Response(200, json={"candidates": [{"content": {"parts": [{"text": "ok"}]}}]})

    client = httpx.AsyncClient(transport=httpx.MockTransport(handler))
    return GeminiProvider(Settings(gemini_api_key="g-key"), client), calls


@pytest.mark.asyncio
@pytest.mark.parametrize("status", [429, 503])
async def test_gemini_retries_once_on_busy_and_succeeds(gemini_pauses, status):
    provider, calls = _gemini_replying(status, 200)
    assert await provider.read(b"image", "image/jpeg") == "ok"
    assert len(calls) == 2 and gemini_pauses == [1.0]


@pytest.mark.asyncio
@pytest.mark.parametrize(("status", "reason"), [(429, "provider_busy"), (503, "provider_unavailable")])
async def test_gemini_gives_up_after_one_retry(gemini_pauses, status, reason):
    provider, calls = _gemini_replying(status)
    with pytest.raises(ProviderError) as caught:
        await provider.read(b"image", "image/jpeg")
    assert caught.value.reason == reason and len(calls) == 2


@pytest.mark.asyncio
@pytest.mark.parametrize("status", [400, 403, 500])
async def test_gemini_does_not_retry_other_statuses(gemini_pauses, status):
    provider, calls = _gemini_replying(status)
    with pytest.raises(ProviderError):
        await provider.read(b"image", "image/jpeg")
    assert len(calls) == 1 and gemini_pauses == []


def test_the_retry_stays_inside_the_analyze_deadline(monkeypatch):
    async def long_pause(seconds):
        await asyncio.sleep(30)

    monkeypatch.setattr("app.providers._pause", long_pause)
    provider, calls = _gemini_replying(503, 200)
    app = create_app(Settings(app_key=APP_KEY, analyze_timeout_s=0.3), vision=provider)
    started = time.monotonic()
    with TestClient(app) as client:
        response = client.post(
            "/analyze",
            content=make_png(),
            headers={**AUTH, "Content-Type": "image/png", "X-Consent-To-Process": "true"},
        )
    assert response.status_code == 504 and len(calls) == 1
    assert time.monotonic() - started < 5
