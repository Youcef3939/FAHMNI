import json

import httpx
import pytest

from app.config import Settings
from app.models import DocumentFields, Explanation
from app.providers import GeminiProvider, GroqWhisperProvider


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
    assert len(WHISPER_PROMPT) < 200  # a short prompt
