import base64

import pytest

from app.models import DocumentFields
from app.knowledge import ProcedureKnowledgeBase
from app.orchestrator import AnalysisOrchestrator
from app.providers import ProviderError

from .conftest import FakeKnowledge


def test_bundled_steg_procedure_has_reviewed_official_source():
    match = ProcedureKnowledgeBase().find("utility_bill", "STEG")
    assert match is not None
    assert match.verified is True
    assert match.source.url.startswith("https://www.steg.com.tn/")
    assert match.source.reviewed_at is not None


@pytest.mark.asyncio
async def test_analyze_returns_grounded_answer_and_saves_only_with_consent(
    orchestrator, fake_vision
):
    result = await orchestrator.analyze(
        b"sample-image",
        "image/jpeg",
        consent_to_process=True,
        consent_to_save=True,
    )

    assert result.retake is False
    assert result.fields.amount == "42.500 TND"
    assert result.sources[0].title == "Test procedure"
    assert result.paper_id is not None
    assert base64.b64decode(result.audio_base64) == b"fake-mp3"
    assert fake_vision.explain_calls == 1
    assert len(orchestrator.archive.search("local-test", "STEG")) == 1


@pytest.mark.asyncio
async def test_unverified_procedure_blocks_explanation_and_save(
    settings, fake_vision, fake_speech
):
    orchestrator = AnalysisOrchestrator(
        settings,
        fake_vision,
        fake_speech,
        FakeKnowledge(verified=False),
    )

    result = await orchestrator.analyze(
        b"sample-image",
        "image/jpeg",
        consent_to_process=True,
        consent_to_save=True,
    )

    assert result.retake is False
    assert result.outcome == "unsupported"
    assert result.confidence == 0
    assert result.sources == []
    assert result.paper_id is None
    assert fake_vision.explain_calls == 0
    assert orchestrator.archive.search("local-test") == []


@pytest.mark.asyncio
async def test_low_field_confidence_blocks_explanation(orchestrator, fake_vision):
    async def low_confidence(text: str) -> DocumentFields:
        fields = await type(fake_vision).classify(fake_vision, text)
        return fields.model_copy(update={"confidence": 0.4})

    fake_vision.classify = low_confidence
    result = await orchestrator.analyze(
        b"sample-image",
        "image/jpeg",
        consent_to_process=True,
        consent_to_save=False,
    )

    assert result.retake is True
    assert fake_vision.explain_calls == 0
    assert result.paper_id is None


@pytest.mark.asyncio
async def test_unreadable_document_requests_retake(orchestrator, fake_vision):
    async def unreadable(text: str) -> DocumentFields:
        fields = await type(fake_vision).classify(fake_vision, text)
        return fields.model_copy(update={"readable": False})

    fake_vision.classify = unreadable
    result = await orchestrator.analyze(
        b"sample-image",
        "image/jpeg",
        consent_to_process=True,
        consent_to_save=False,
    )
    assert result.outcome == "retake"
    assert result.retake is True
    assert fake_vision.explain_calls == 0


@pytest.mark.asyncio
async def test_processing_requires_explicit_consent(orchestrator):
    with pytest.raises(ValueError, match="consent"):
        await orchestrator.analyze(
            b"sample-image",
            "image/jpeg",
            consent_to_process=False,
            consent_to_save=False,
        )


@pytest.mark.asyncio
async def test_analysis_is_not_saved_without_save_consent(orchestrator):
    result = await orchestrator.analyze(
        b"sample-image",
        "image/jpeg",
        consent_to_process=True,
        consent_to_save=False,
    )
    assert result.retake is False
    assert result.paper_id is None
    assert orchestrator.archive.search("local-test") == []


@pytest.mark.asyncio
async def test_invalid_image_is_rejected(orchestrator):
    with pytest.raises(ValueError, match="JPEG"):
        await orchestrator.analyze(
            b"sample-image",
            "text/plain",
            consent_to_process=True,
            consent_to_save=False,
        )


@pytest.mark.asyncio
async def test_provider_failure_logs_no_document_content(
    settings, fake_speech, caplog
):
    class BrokenVision:
        async def read(self, image: bytes, content_type: str) -> str:
            raise ProviderError("private OCR text must never appear in logs")

    orchestrator = AnalysisOrchestrator(
        settings,
        BrokenVision(),
        fake_speech,
        FakeKnowledge(),
    )

    with pytest.raises(ProviderError):
        await orchestrator.analyze(
            b"sample-image",
            "image/jpeg",
            consent_to_process=True,
            consent_to_save=False,
        )

    assert "private OCR text" not in caplog.text
    assert '"step": "read"' in caplog.text
    assert '"status": "error"' in caplog.text
