import asyncio

from fastapi.testclient import TestClient

from app.config import Settings
from app.knowledge import ProcedureKnowledgeBase
from app.main import create_app
from app.providers import ProviderError
from .conftest import APP_KEY, AUTH, FakeKnowledge, make_png


def analyze_headers(**extra: str) -> dict[str, str]:
    return {
        **AUTH,
        "Content-Type": "image/png",
        "X-Consent-To-Process": "true",
        **extra,
    }


def make_app(fake_vision, fake_speech, **overrides):
    return create_app(
        Settings(app_key=APP_KEY),
        vision=fake_vision,
        speech=fake_speech,
        knowledge=FakeKnowledge(verified=True),
        **overrides,
    )


def test_analyze_endpoint_requires_consent():
    app = create_app(
        Settings(app_key=APP_KEY),
        vision=object(),
        speech=object(),
        knowledge=ProcedureKnowledgeBase(),
    )
    with TestClient(app) as client:
        response = client.post(
            "/analyze",
            content=b"sample",
            headers={
                **AUTH,
                "Content-Type": "image/jpeg",
                "X-Consent-To-Process": "false",
            },
        )
    assert response.status_code == 400
    assert "Consent is required" in response.json()["detail"]


def test_health_and_empty_archive_endpoints(orchestrator):
    app = create_app(
        Settings(app_key=APP_KEY),
        vision=orchestrator.vision,
        speech=orchestrator.speech,
        knowledge=orchestrator.knowledge,
    )
    with TestClient(app) as client:
        assert client.get("/health").json() == {"status": "ok"}
        assert client.get("/papers", headers=AUTH).json() == {"papers": []}


def test_saved_papers_are_isolated_between_clients(fake_vision, fake_speech):
    app = make_app(fake_vision, fake_speech)
    with TestClient(app) as owner, TestClient(app) as other:
        response = owner.post(
            "/analyze",
            content=make_png(),
            headers=analyze_headers(**{"X-Consent-To-Save": "true"}),
        )
        assert response.status_code == 200
        assert response.json()["paper_id"]
        assert len(owner.get("/papers", headers=AUTH).json()["papers"]) == 1
        assert other.get("/papers", headers=AUTH).json() == {"papers": []}


def test_analyze_response_has_no_audio_fields(fake_vision, fake_speech):
    app = make_app(fake_vision, fake_speech)
    with TestClient(app) as client:
        response = client.post("/analyze", content=make_png(), headers=analyze_headers())
    body = response.json()
    assert response.status_code == 200
    assert body["outcome"] == "answered"
    assert "audio_base64" not in body
    assert "audio_content_type" not in body
    assert set(body["fields"]) == {
        "doc_type", "issuer", "amount", "deadline", "date", "action", "confidence",
        "readable",
    }


def test_speech_failure_never_affects_analyze(fake_vision):
    class ExplodingSpeech:
        async def transcribe(self, audio, content_type):
            raise ProviderError("down")

        async def synthesize(self, text):
            raise RuntimeError("speech is on fire")

    app = make_app(fake_vision, ExplodingSpeech())
    with TestClient(app) as client:
        response = client.post("/analyze", content=make_png(), headers=analyze_headers())
    assert response.status_code == 200
    assert response.json()["outcome"] == "answered"


def test_analyze_rejects_mismatched_image_content(fake_vision, fake_speech):
    app = make_app(fake_vision, fake_speech)
    with TestClient(app) as client:
        response = client.post(
            "/analyze", content=b"not a PNG", headers=analyze_headers()
        )
    assert response.status_code == 415


def test_provider_failure_has_safe_error_message(fake_speech):
    class BrokenVision:
        async def read(self, image: bytes, content_type: str) -> str:
            raise ProviderError("provider response includes sensitive data")

    app = create_app(
        Settings(app_key=APP_KEY),
        vision=BrokenVision(),
        speech=fake_speech,
        knowledge=FakeKnowledge(verified=True),
    )
    with TestClient(app) as client:
        response = client.post("/analyze", content=make_png(), headers=analyze_headers())
    assert response.status_code == 503
    assert "sensitive data" not in response.text


def test_intent_endpoint_uses_transcription_and_matches_intent(fake_vision, fake_speech):
    app = make_app(fake_vision, fake_speech)
    with TestClient(app) as client:
        response = client.post(
            "/intent",
            content=b"sample-audio",
            headers={
                **AUTH,
                "Content-Type": "audio/mpeg",
                "X-Consent-To-Process": "true",
            },
        )
    assert response.status_code == 200
    assert response.json()["intent"] == "ask_amount"


def test_intent_has_an_overall_deadline(fake_vision):
    class SlowSpeech:
        async def transcribe(self, audio: bytes, content_type: str) -> str:
            await asyncio.sleep(5)
            return ""

    settings = Settings(app_key=APP_KEY, ask_timeout_s=0.05)
    with TestClient(create_app(settings, vision=fake_vision, speech=SlowSpeech())) as client:
        response = client.post(
            "/intent", content=b"RIFF0000WAVE",
            headers={**AUTH, "Content-Type": "audio/wav", "X-Consent-To-Process": "true"},
        )
    assert response.status_code == 504 and response.json()["reason"] == "timeout"
