from datetime import datetime
from enum import Enum
from typing import Any, Literal

# pyrefly: ignore[missing-import]
from pydantic import BaseModel, Field, field_validator


RetakeReason = Literal["too_dark", "blurry", "cut_off", "numbers_not_clear", "not_a_paper"]
QUALITY_ISSUES = ("too_dark", "blurry", "cut_off", "not_a_paper")
_NULL_WORDS = {"", "null", "none", "n/a", "na", "-"}


class DocumentFields(BaseModel):
    doc_type: str
    issuer: str | None = None
    amount: str | None = None
    deadline: str | None = None
    # The date printed on a paper that is already settled (a payment receipt); null otherwise.
    date: str | None = None
    action: str | None = None
    confidence: float = Field(ge=0, le=1)
    readable: bool
    # Internal hint from the model about why a photo is poor; never serialized.
    quality_issue: str | None = Field(default=None, exclude=True)

    @field_validator("issuer", "amount", "deadline", "date", "action", mode="before")
    @classmethod
    def _scalar_to_text(cls, value: Any) -> Any:
        # Models sometimes return a bare number (42.5) or "null" where a string is expected.
        if isinstance(value, bool):
            return None
        if isinstance(value, (int, float)):
            return str(value)
        if isinstance(value, str) and value.strip().casefold() in _NULL_WORDS:
            return None
        return value

    @field_validator("confidence", mode="before")
    @classmethod
    def _percent_to_fraction(cls, value: Any) -> Any:
        if isinstance(value, str):
            try:
                value = float(value.strip().rstrip("%"))
            except ValueError:
                return value
        if isinstance(value, (int, float)) and not isinstance(value, bool) and 1 < value <= 100:
            return value / 100
        return value

    @field_validator("quality_issue", mode="before")
    @classmethod
    def _known_quality_issue(cls, value: Any) -> Any:
        return value if value in QUALITY_ISSUES else None


class ProcedureSource(BaseModel):
    title: str
    url: str
    published_at: str | None = None
    reviewed_at: str | None = None


class ProcedureMatch(BaseModel):
    steps: list[str]
    source: ProcedureSource
    verified: bool
    # Optional fixed Derja (see derja.py). With spoken_derja the answer is fixed text only.
    bill_label_derja: str | None = None
    spoken_derja: str | None = None


class Explanation(BaseModel):
    message: str
    checklist: list[str]


class AnalyzeResponse(BaseModel):
    paper_id: str | None = None
    outcome: Literal["answered", "read_only", "retake", "unsupported"]
    retake: bool
    reason: RetakeReason | None = None
    message: str
    fields: DocumentFields | None = None
    checklist: list[str] = Field(default_factory=list)
    sources: list[ProcedureSource] = Field(default_factory=list)
    confidence: float


class TTSRequest(BaseModel):
    text: str
    provider: str | None = None


class IntentName(str, Enum):
    TAKE_PHOTO = "take_photo"
    ASK_AMOUNT = "ask_amount"
    ASK_DEADLINE = "ask_deadline"
    ASK_WHERE_TO_GO = "ask_where_to_go"
    REPEAT = "repeat"
    STOP = "stop"
    FIND_SAVED_PAPER = "find_saved_paper"
    YES = "yes"
    NO = "no"
    SCAN_ANOTHER = "scan_another"
    READ_NUMBERS = "read_numbers"
    UNKNOWN = "unknown"  # nothing or several intents matched: the app must confirm


class IntentResponse(BaseModel):
    transcript: str
    intent: IntentName | None = None
    confidence: float
    needs_confirmation: bool


class SavedPaper(BaseModel):
    id: str
    created_at: datetime
    fields: DocumentFields
    recap: str
    sources: list[ProcedureSource]


class PapersResponse(BaseModel):
    papers: list[SavedPaper]
