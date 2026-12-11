import pytest

from app.config import Settings
from app.models import DocumentFields, Explanation, ProcedureMatch, ProcedureSource
from app.orchestrator import AnalysisOrchestrator


class FakeVision:
    def __init__(self) -> None:
        self.explain_calls = 0

    async def read(self, image: bytes, content_type: str) -> str:
        return "sample utility bill text"

    async def classify(self, text: str) -> DocumentFields:
        return DocumentFields(
            doc_type="utility_bill",
            issuer="STEG",
            amount="42.500 TND",
            deadline="2026-12-20",
            action="Pay before the due date.",
            confidence=0.95,
            readable=True,
        )

    async def explain(self, fields: DocumentFields, steps: list[str]) -> Explanation:
        self.explain_calls += 1
        return Explanation(
            message="فاتورة STEG، الخلاص قبل 20 ديسمبر.",
            checklist=["تثبت من المبلغ وتاريخ الخلاص."],
        )


class FakeSpeech:
    async def transcribe(self, audio: bytes, content_type: str) -> str:
        return "قداش؟"

    async def synthesize(self, text: str) -> bytes | None:
        return b"fake-mp3"


class FakeKnowledge:
    def __init__(self, *, verified: bool = True) -> None:
        self.verified = verified

    def find(self, doc_type: str, issuer: str | None) -> ProcedureMatch | None:
        if doc_type != "utility_bill" or issuer != "STEG":
            return None
        return ProcedureMatch(
            steps=["Use a payment method listed on the bill."],
            source=ProcedureSource(
                title="Test procedure",
                url="https://example.test/procedure",
                published_at="2026-01-01",
                reviewed_at="2026-01-01",
            ),
            verified=self.verified,
        )


@pytest.fixture
def settings() -> Settings:
    return Settings(min_field_confidence=0.75)


@pytest.fixture
def fake_vision() -> FakeVision:
    return FakeVision()


@pytest.fixture
def fake_speech() -> FakeSpeech:
    return FakeSpeech()


@pytest.fixture
def orchestrator(settings, fake_vision, fake_speech) -> AnalysisOrchestrator:
    return AnalysisOrchestrator(
        settings,
        fake_vision,
        fake_speech,
        FakeKnowledge(verified=True),
    )
