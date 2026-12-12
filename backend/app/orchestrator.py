from collections import OrderedDict
from datetime import date, datetime, timedelta, timezone
from typing import Callable
from uuid import uuid4

from .config import Settings
from .derja import (
    MEDICAL_MESSAGE,
    GENERIC_BILL_STEPS,
    LETTER_NOTICE,
    OVERDUE_NOTICE,
    RETAKE_MESSAGES,
    UNSUPPORTED_MESSAGE,
    build_key_sentence,
    is_receipt,
)
from .issuers import resolve_issuer
from .knowledge import ProcedureKnowledgeBase
from .models import (
    AnalyzeResponse,
    DocumentFields,
    Explanation,
    ProcedureMatch,
    ProcedureSource,
    RetakeReason,
    SavedPaper,
)
from .normalize import (
    amount_in_text,
    contains_contact_info,
    deadline_in_text,
    normalize_amount,
    parse_date,
)
from .observability import measure_step
from .providers import ProviderError, TranscriptionProvider, VisionProvider


TOOL_NAMES = ("capture", "read", "classify", "verify", "explain", "save_find")
MAX_LABEL_CHARS = 80
MAX_CHECKLIST_ITEMS = 6
# Papers that are not bills: read with whatever they state, even without an amount or a date.
LETTER_TYPES = frozenset({"administrative_letter", "bank_letter", "court_document", "tax_notice"})
# Africa/Tunis is UTC+1 all year (no daylight saving since 2009). A fixed offset needs no time zone
# database, which Windows does not ship.
TUNIS = timezone(timedelta(hours=1), "Africa/Tunis")


def _utcnow() -> datetime:
    return datetime.now(timezone.utc)


def today_in_tunis(clock: Callable[[], datetime] = _utcnow) -> date:
    return clock().astimezone(TUNIS).date()


def is_overdue(deadline: str | None) -> bool:
    """True if the deadline is a readable date before today; the deadline day itself is not."""
    iso = parse_date(deadline or "")
    return iso is not None and date.fromisoformat(iso) < today_in_tunis()


class InMemoryArchive:
    """Per-session demo archive with a per-session cap, a TTL and a global session cap."""

    def __init__(
        self,
        max_papers_per_session: int = 100,
        ttl_seconds: int = 60 * 60,
        max_sessions: int = 500,
        clock: Callable[[], datetime] = _utcnow,
    ) -> None:
        self.max_papers_per_session = max_papers_per_session
        self.ttl = timedelta(seconds=ttl_seconds)
        self.max_sessions = max_sessions
        self._clock = clock
        # Both levels are ordered: oldest first, so expiry and eviction pop from the front.
        self._papers: OrderedDict[str, OrderedDict[str, SavedPaper]] = OrderedDict()

    def _bucket(self, owner_id: str) -> OrderedDict[str, SavedPaper] | None:
        """The owner's papers with expired ones removed; None if they have none."""
        bucket = self._papers.get(owner_id)
        if bucket is None:
            return None
        cutoff = self._clock() - self.ttl
        while bucket and next(iter(bucket.values())).created_at <= cutoff:
            bucket.popitem(last=False)
        if not bucket:
            del self._papers[owner_id]
            return None
        return bucket

    def save(
        self,
        owner_id: str,
        fields: DocumentFields,
        recap: str,
        sources: list[ProcedureSource],
    ) -> SavedPaper:
        paper = SavedPaper(
            id=str(uuid4()),
            created_at=self._clock(),
            fields=fields,
            recap=recap,
            sources=sources,
        )
        bucket = self._bucket(owner_id)
        if bucket is None:
            if len(self._papers) >= self.max_sessions:
                for stale in list(self._papers):
                    self._bucket(stale)  # drops expired papers and empty sessions
                while len(self._papers) >= self.max_sessions:
                    self._papers.popitem(last=False)  # least recently saved session
            bucket = self._papers.setdefault(owner_id, OrderedDict())
        self._papers.move_to_end(owner_id)
        bucket[paper.id] = paper
        while len(bucket) > self.max_papers_per_session:
            bucket.popitem(last=False)
        return paper

    def search(self, owner_id: str, query: str = "") -> list[SavedPaper]:
        terms = query.casefold().split()
        matches = []
        for paper in (self._bucket(owner_id) or {}).values():
            searchable = " ".join(
                [
                    paper.fields.doc_type,
                    paper.fields.issuer or "",
                    paper.recap,
                    paper.fields.deadline or "",
                ]
            ).casefold()
            if all(term in searchable for term in terms):
                matches.append(paper)
        return sorted(matches, key=lambda paper: paper.created_at, reverse=True)

    def delete(self, owner_id: str, paper_id: str) -> bool:
        bucket = self._bucket(owner_id)
        return bucket is not None and bucket.pop(paper_id, None) is not None


class AnalysisOrchestrator:
    def __init__(
        self,
        settings: Settings,
        vision: VisionProvider,
        speech: TranscriptionProvider,
        knowledge: ProcedureKnowledgeBase,
        archive: InMemoryArchive | None = None,
    ) -> None:
        self.settings = settings
        self.vision = vision
        self.speech = speech
        self.knowledge = knowledge
        self.archive = archive or InMemoryArchive(
            settings.archive_max_papers_per_session,
            settings.archive_ttl_s,
            settings.archive_max_sessions,
        )

    async def analyze(
        self,
        image: bytes,
        content_type: str,
        *,
        consent_to_process: bool,
        consent_to_save: bool,
        owner_id: str = "local-test",
    ) -> AnalyzeResponse:
        if not consent_to_process:
            raise ValueError("Explicit processing consent is required")

        request_id = str(uuid4())
        steps_used = 0

        async def run_tool(name: str, operation):
            nonlocal steps_used
            if name not in TOOL_NAMES or steps_used >= len(TOOL_NAMES):
                raise RuntimeError("The fixed tool-step limit was exceeded")
            steps_used += 1
            async with measure_step(request_id, name):
                return await operation()

        async def capture():
            if not image:
                raise ValueError("The uploaded image is empty")
            if content_type not in {"image/jpeg", "image/png", "image/webp"}:
                raise ValueError("Use a JPEG, PNG, or WebP image")
            return image, content_type

        captured_image, captured_type = await run_tool("capture", capture)
        try:
            text = await run_tool(
                "read", lambda: self.vision.read(captured_image, captured_type)
            )
            if not text.strip():
                return self._retake("not_a_paper")
            fields = await run_tool("classify", lambda: self.vision.classify(text))
        except ProviderError as exc:
            if exc.reason == "no_content":  # empty or safety-blocked answer
                return self._retake("not_a_paper")
            raise

        unsupported = self._unsupported(fields)
        if unsupported is not None:
            # Decided on the document type alone: nothing read from the paper is returned,
            # saved or logged, and a clear paper of this kind is never sent back for a retake.
            return unsupported

        validated, reason = self._validate(fields, text)
        if validated is None:
            return self._retake(reason or "blurry")

        key_sentence = build_key_sentence(validated)
        steps: list[str] = []
        if is_receipt(validated.doc_type):
            # Already paid: nothing to do, so no procedure lookup and no model-written extra.
            message, checklist, sources, outcome = key_sentence, [], [], "answered"
        else:
            procedure = await run_tool("verify", lambda: self._verify(validated))
            if is_overdue(validated.deadline):
                # Fixed text only: never tell someone to pay before a date that has passed.
                label = procedure.bill_label_derja if procedure and procedure.verified else None
                message = f"{build_key_sentence(validated, label)} {OVERDUE_NOTICE}"
                checklist, sources, outcome = [], [], "read_only"
            elif procedure is not None and procedure.verified and procedure.spoken_derja:
                # Fixed text only: the key sentence (with the entry's bill label), then spoken_derja
                # exactly as written. No model call, so nothing is added or rephrased.
                key_sentence = build_key_sentence(validated, procedure.bill_label_derja)
                message = f"{key_sentence} {procedure.spoken_derja}"
                checklist, sources, outcome = [], [procedure.source], "answered"
                steps = procedure.steps
            elif procedure is not None and procedure.verified and procedure.steps:
                message, checklist = key_sentence, []
                try:
                    explanation = await run_tool(
                        "explain", lambda: self.vision.explain(validated, procedure.steps)
                    )
                except ProviderError:
                    explanation = None  # still speak the key facts
                extra = self._safe_explanation(explanation, len(key_sentence))
                if extra is not None:
                    if extra[0]:
                        message = f"{key_sentence} {extra[0]}"
                    checklist = extra[1]
                outcome = "answered"
                sources = [procedure.source]
                steps = procedure.steps
            else:
                # No official steps for this paper, but the user still hears the facts. A letter
                # without both an amount and a date is never told to pay.
                complete = validated.amount and validated.deadline
                message = f"{key_sentence} {GENERIC_BILL_STEPS if complete else LETTER_NOTICE}"
                checklist, sources, outcome = [], [], "read_only"

        paper: SavedPaper | None = None
        if consent_to_save:
            parts = [
                validated.doc_type + (f" from {validated.issuer}" if validated.issuer else "")
            ]
            if validated.amount:
                parts.append(f"amount {validated.amount}")
            if validated.date:
                parts.append(f"date {validated.date}")
            elif validated.deadline:
                parts.append(f"deadline {validated.deadline}")
            recap = f"{'; '.join(parts)}. {validated.action or ''}".strip()
            paper = await run_tool(
                "save_find", lambda: self._save(owner_id, validated, recap, sources)
            )
        return AnalyzeResponse(
            paper_id=paper.id if paper else None,
            outcome=outcome,
            retake=False,
            message=message,
            fields=validated,
            checklist=checklist,
            steps=steps,
            sources=sources,
            confidence=validated.confidence,
        )

    async def transcribe(self, audio: bytes, content_type: str) -> str:
        return await self.speech.transcribe(audio, content_type)

    async def find_papers(self, owner_id: str, query: str = "") -> list[SavedPaper]:
        async with measure_step(str(uuid4()), "save_find"):
            return self.archive.search(owner_id, query)

    async def delete_paper(self, owner_id: str, paper_id: str) -> bool:
        async with measure_step(str(uuid4()), "save_find"):
            return self.archive.delete(owner_id, paper_id)

    @staticmethod
    def _retake(reason: RetakeReason) -> AnalyzeResponse:
        # No extracted fields: the app must never speak low-confidence data.
        return AnalyzeResponse(
            outcome="retake",
            retake=True,
            reason=reason,
            message=RETAKE_MESSAGES[reason],
            fields=None,
            confidence=0,
        )

    @staticmethod
    def _unsupported(fields: DocumentFields) -> AnalyzeResponse | None:
        """A fixed read_only answer for medical or unsupported papers, else None.

        Medical papers are recognised from the document type alone, whatever the photo
        quality, so they never loop through retakes. Other unsupported papers are only
        recognised when the photo itself is not reported as poor; a poor photo of an
        unknown paper still gets the normal retake advice.
        """
        doc_type = fields.doc_type.strip().casefold().replace(" ", "_")
        if doc_type == "medical":
            message = MEDICAL_MESSAGE
        elif doc_type == "other" and fields.readable and fields.quality_issue is None:
            message = UNSUPPORTED_MESSAGE
        else:
            return None
        return AnalyzeResponse(
            outcome="read_only",
            retake=False,
            message=message,
            fields=None,
            confidence=0,
        )

    def _validate(
        self, fields: DocumentFields, text: str
    ) -> tuple[DocumentFields | None, RetakeReason | None]:
        """Trust the model's fields only if they are confident, complete and in the OCR text."""
        hint = fields.quality_issue
        if not fields.readable or fields.confidence < self.settings.min_field_confidence:
            return None, hint or "blurry"
        # A receipt is already settled: its key date is the date printed on it, and it has
        # no deadline. A bill needs an amount and a deadline; a letter needs neither, so it
        # never loops on retakes. Complete key fields are never a retake, whatever the model
        # said about blank paper or other papers in the frame.
        receipt = is_receipt(fields.doc_type)
        when = fields.date if receipt else fields.deadline
        # The issuer is optional: an unknown one is spoken as nothing, never guessed.
        issuer = resolve_issuer(_clean_label(fields.issuer), text)
        letter = fields.doc_type.strip().casefold().replace(" ", "_") in LETTER_TYPES
        if not letter and (not fields.amount or not when):
            return None, hint or "cut_off"

        # A value that is given must still be printed on the paper. A letter's "amount"
        # without any number in it is simply no amount.
        amount = normalize_amount(fields.amount)
        if amount is None:
            if not letter:
                return None, "numbers_not_clear"
        elif not amount_in_text(amount, text):
            return None, "numbers_not_clear"
        if when:
            if not deadline_in_text(when, text):
                return None, "numbers_not_clear"
            when = parse_date(when) or " ".join(when.split())[:60]
        deadline, date = (None, when) if receipt else (when, None)

        action = _clean_label(fields.action, limit=200)
        return (
            fields.model_copy(
                update={
                    "issuer": issuer,
                    "amount": amount.text if amount else None,
                    "deadline": deadline,
                    "date": date,
                    "action": action,
                }
            ),
            None,
        )

    def _safe_explanation(
        self, explanation: Explanation | None, key_sentence_chars: int
    ) -> tuple[str, list[str]] | None:
        """Model text that is safe to speak, or None if it must be discarded."""
        if explanation is None:
            return None
        texts = [explanation.message, *explanation.checklist]
        if any(contains_contact_info(text) for text in texts):
            return None
        budget = self.settings.tts_max_chars - key_sentence_chars - 1
        message = _fit_sentences(explanation.message, budget)
        limit = self.settings.tts_max_chars
        checklist = [
            item for item in (" ".join(i.split()) for i in explanation.checklist)
            if item and len(item) <= limit
        ][:MAX_CHECKLIST_ITEMS]
        return message, checklist

    async def _verify(self, fields: DocumentFields) -> ProcedureMatch | None:
        return self.knowledge.find(fields.doc_type, fields.issuer)

    async def _save(
        self,
        owner_id: str,
        fields: DocumentFields,
        recap: str,
        sources: list[ProcedureSource],
    ) -> SavedPaper:
        return self.archive.save(owner_id, fields, recap, sources)


def _clean_label(value: str | None, limit: int = MAX_LABEL_CHARS) -> str | None:
    """Single-line text without contact details, or None."""
    if not value:
        return None
    cleaned = " ".join(value.split())
    if not cleaned or contains_contact_info(cleaned):
        return None
    return cleaned[:limit]


def _fit_sentences(text: str, budget: int) -> str:
    """Keep whole sentences within ``budget`` characters ('' if none fit)."""
    text = " ".join(text.split())
    if len(text) <= budget:
        return text
    head = text[: max(budget, 0)]
    end = max(head.rfind(mark) for mark in ".!؟?")
    return head[: end + 1] if end > 0 else ""
