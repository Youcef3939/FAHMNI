from datetime import date
from io import BytesIO

import pytest
from PIL import Image

from app.config import Settings
from app.models import DocumentFields, Explanation, ProcedureMatch, ProcedureSource
from app.orchestrator import AnalysisOrchestrator


APP_KEY = "test-app-key"
AUTH = {"X-App-Key": APP_KEY}
# What the OCR step "reads": the numbers use French separators and a different date format
# than the model's normalized fields, so the cross-check has real normalizing to do.
OCR_TEXT = "STEG facture electricite. Montant a payer: 42,500 DT. Date limite: 20/12/2026."


def make_png() -> bytes:
    buffer = BytesIO()
    Image.new("RGB", (64, 48), (240, 240, 240)).save(buffer, format="PNG")
    return buffer.getvalue()


class FakeVision:
    def __init__(self) -> None:
        self.explain_calls = 0
        self.ocr_text = OCR_TEXT
        self.explanation = Explanation(
            message="ادفع الفاتورة في شبّاك STEG.",
            checklist=["تثبت من المبلغ وتاريخ الخلاص."],
        )

    async def read(self, image: bytes, content_type: str) -> str:
        return self.ocr_text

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
        return self.explanation


class FakeSpeech:
    async def transcribe(self, audio: bytes, content_type: str) -> str:
        return "قداش؟"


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


# Every test runs as if today were this date, so fixed deadlines never become overdue by themselves.
TODAY = date(2026, 12, 12)


@pytest.fixture(autouse=True)
def fixed_today(monkeypatch):
    monkeypatch.setattr("app.orchestrator.today_in_tunis", lambda: TODAY)


@pytest.fixture
def settings() -> Settings:
    return Settings(min_field_confidence=0.75, app_key=APP_KEY)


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
