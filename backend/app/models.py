from datetime import datetime
from enum import Enum
from typing import Literal

from pydantic import BaseModel, Field


class DocumentFields(BaseModel):
    doc_type: str
    issuer: str | None = None
    amount: str | None = None
    deadline: str | None = None
    action: str | None = None
    confidence: float = Field(ge=0, le=1)
    readable: bool


class ProcedureSource(BaseModel):
    title: str
    url: str
    published_at: str | None = None
    reviewed_at: str | None = None


class ProcedureMatch(BaseModel):
    steps: list[str]
    source: ProcedureSource
    verified: bool


class Explanation(BaseModel):
    message: str
    checklist: list[str]


class AnalyzeResponse(BaseModel):
    paper_id: str | None = None
    outcome: Literal["answered", "retake", "unsupported"]
    retake: bool
    message: str
    fields: DocumentFields | None = None
    checklist: list[str] = Field(default_factory=list)
    sources: list[ProcedureSource] = Field(default_factory=list)
    confidence: float
    audio_base64: str | None = None
    audio_content_type: str | None = None


class IntentName(str, Enum):
    TAKE_PHOTO = "take_photo"
    ASK_AMOUNT = "ask_amount"
    ASK_DEADLINE = "ask_deadline"
    ASK_WHERE_TO_GO = "ask_where_to_go"
    REPEAT = "repeat"
    STOP = "stop"
    FIND_SAVED_PAPER = "find_saved_paper"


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
