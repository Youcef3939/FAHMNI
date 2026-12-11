from fastapi.testclient import TestClient

from app.config import Settings
from app.knowledge import ProcedureKnowledgeBase
from app.main import create_app
from app.providers import ProviderError
from .conftest import FakeKnowledge


def test_analyze_endpoint_requires_consent():
    app = create_app(
        Settings(),
        vision=object(),
        speech=object(),
        knowledge=ProcedureKnowledgeBase(),
    )
    with TestClient(app) as client:
        response = client.post(
            "/analyze",
            content=b"sample",
            headers={
                "Content-Type": "image/jpeg",
                "X-Consent-To-Process": "false",
            },
        )
    assert response.status_code == 400
    assert "Consent is required" in response.json()["detail"]


def test_health_and_empty_archive_endpoints(orchestrator):
    app = create_app(
        Settings(),
        vision=orchestrator.vision,
        speech=orchestrator.speech,
        knowledge=orchestrator.knowledge,
    )
    with TestClient(app) as client:
        assert client.get("/health").json() == {"status": "ok"}
        assert client.get("/papers").json() == {"papers": []}


def test_saved_papers_are_isolated_between_clients(fake_vision, fake_speech):
    app = create_app(
        Settings(),
        vision=fake_vision,
        speech=fake_speech,
        knowledge=FakeKnowledge(verified=True),
    )
    with TestClient(app) as owner, TestClient(app) as other:
        image = b"\x89PNG\r\n\x1a\nsample-image"
        response = owner.post(
            "/analyze",
            content=image,
            headers={
                "Content-Type": "image/png",
                "X-Consent-To-Process": "true",
                "X-Consent-To-Save": "true",
            },
        )
        assert response.status_code == 200
        assert response.json()["paper_id"]
        assert len(owner.get("/papers").json()["papers"]) == 1
        assert other.get("/papers").json() == {"papers": []}


def test_analyze_rejects_mismatched_image_content(fake_vision, fake_speech):
    app = create_app(
        Settings(),
        vision=fake_vision,
        speech=fake_speech,
        knowledge=FakeKnowledge(verified=True),
    )
    with TestClient(app) as client:
        response = client.post(
            "/analyze",
            content=b"not a PNG",
            headers={
                "Content-Type": "image/png",
                "X-Consent-To-Process": "true",
            },
        )
    assert response.status_code == 415


def test_provider_failure_has_safe_error_message(fake_speech):
    class BrokenVision:
        async def read(self, image: bytes, content_type: str) -> str:
            raise ProviderError("provider response includes sensitive data")

    app = create_app(
        Settings(),
        vision=BrokenVision(),
        speech=fake_speech,
        knowledge=FakeKnowledge(verified=True),
    )
    with TestClient(app) as client:
        response = client.post(
            "/analyze",
            content=b"\x89PNG\r\n\x1a\nsample-image",
            headers={
                "Content-Type": "image/png",
                "X-Consent-To-Process": "true",
            },
        )
    assert response.status_code == 503
    assert "sensitive data" not in response.text


def test_intent_endpoint_uses_transcription_and_matches_intent(fake_vision, fake_speech):
    app = create_app(
        Settings(),
        vision=fake_vision,
        speech=fake_speech,
        knowledge=FakeKnowledge(verified=True),
    )
    with TestClient(app) as client:
        response = client.post(
            "/intent",
            content=b"sample-audio",
            headers={
                "Content-Type": "audio/mpeg",
                "X-Consent-To-Process": "true",
            },
        )
    assert response.status_code == 200
    assert response.json()["intent"] == "ask_amount"
