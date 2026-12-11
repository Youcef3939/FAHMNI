import json

import httpx
import pytest

from app.config import Settings
from app.models import DocumentFields, Explanation
from app.providers import AzureSpeechProvider, GeminiProvider, GroqWhisperProvider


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
async def test_azure_speech_uses_token_and_returns_audio():
    async def handler(request: httpx.Request) -> httpx.Response:
        if request.url.path.endswith("/issueToken"):
            assert request.headers["Ocp-Apim-Subscription-Key"] == "azure-key"
            return httpx.Response(200, text="speech-token")
        assert request.headers["authorization"] == "Bearer speech-token"
        assert "xml:lang='ar-TN'" in request.content.decode("utf-8")
        assert "&lt;&amp;" in request.content.decode("utf-8")
        return httpx.Response(200, content=b"mp3-audio")

    async with httpx.AsyncClient(transport=httpx.MockTransport(handler)) as client:
        provider = AzureSpeechProvider(
            Settings(
                azure_speech_key="azure-key",
                azure_speech_region="westeurope",
            ),
            client,
        )
        audio = await provider.synthesize("نص <&")

    assert audio == b"mp3-audio"
