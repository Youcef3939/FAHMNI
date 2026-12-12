from datetime import datetime
from enum import Enum
from typing import Annotated, Any, Literal

# pyrefly: ignore[missing-import]
from pydantic import BaseModel, ConfigDict, Field, field_validator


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
    # Lines of the paper the model quotes about paying or being late. Never serialized: only
    # paper_actions.py reads them, and only what it finds on the paper is used.
    stated_actions: list[str] = Field(default_factory=list, exclude=True)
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

    @field_validator("stated_actions", mode="before")
    @classmethod
    def _short_quotes(cls, value: Any) -> Any:
        if not isinstance(value, list):
            return []
        return [item[:200] for item in value if isinstance(item, str)][:8]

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


class AnalyzeResponse(BaseModel):
    paper_id: str | None = None
    outcome: Literal["answered", "read_only", "retake", "unsupported"]
    retake: bool
    reason: RetakeReason | None = None
    message: str
    # The paper's type (an id of paper_types.py) and its Derja label; null on a retake.
    # fields.doc_type keeps the older, coarser names.
    doc_type: str | None = None
    type_label: str | None = None
    fields: DocumentFields | None = None
    # Always empty now; kept so that clients of the earlier response still parse it.
    checklist: list[str] = Field(default_factory=list)
    # The verified steps of the matched procedure (empty when none), for POST /ask.
    steps: list[str] = Field(default_factory=list)
    sources: list[ProcedureSource] = Field(default_factory=list)
    # True when steps holds what the paper itself says (paper_actions.py): not a procedure.
    steps_from_paper: bool = False
    confidence: float


class TTSRequest(BaseModel):
    text: str
    provider: str | None = None
    # False for text that must not stay on the server (card or ID numbers being read out).
    cache: bool = True


_AskText = Annotated[str, Field(max_length=600)]


class AskFields(BaseModel):
    """What the app kept about one paper; every value is optional."""

    model_config = ConfigDict(str_strip_whitespace=True)

    type: _AskText | None = None
    issuer: _AskText | None = None
    amount: _AskText | None = None
    deadline: _AskText | None = None
    recap: _AskText | None = None


class AskRequest(BaseModel):
    model_config = ConfigDict(str_strip_whitespace=True)

    question: str = Field(min_length=1, max_length=200)
    fields: AskFields
    steps: list[_AskText] = Field(default_factory=list, max_length=8)


class AskAnswer(BaseModel):
    """What the model returns, before the answer is checked."""

    answer: str
    grounded: bool


class AskResponse(BaseModel):
    answer: str = Field(max_length=400)
    grounded: bool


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
    SHARE = "share"
    MY_PAPERS = "my_papers"
    NEXT_DEADLINE = "next_deadline"
    TOTAL_DUE = "total_due"
    ASK_ISSUER = "ask_issuer"
    DELETE_ALL = "delete_all"
    GO_BACK = "go_back"
    UNKNOWN = "unknown"  # nothing or several intents matched: the app must confirm


class IntentResponse(BaseModel):
    transcript: str
    intent: IntentName | None = None
    confidence: float
    needs_confirmation: bool
    # True when "yes" was said together with the command in ``intent``.
    affirmed: bool = False


class SavedPaper(BaseModel):
    id: str
    created_at: datetime
    fields: DocumentFields
    recap: str
    sources: list[ProcedureSource]


class PapersResponse(BaseModel):
    papers: list[SavedPaper]
