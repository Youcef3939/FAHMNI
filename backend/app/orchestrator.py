from collections import OrderedDict
from datetime import date, datetime, timedelta, timezone
from typing import Callable
from uuid import uuid4

from .config import Settings
from .derja import (
    OVERDUE_NOTICE,
    RETAKE_MESSAGES,
    build_key_sentence,
    build_unknown_sentence,
    is_receipt,
)
from .issuers import resolve_issuer
from .knowledge import ProcedureKnowledgeBase
from .models import (
    AnalyzeResponse,
    DocumentFields,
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
from .paper_actions import paper_sentence
from .paper_types import (
    CONTRACT_NOTICE,
    LETTER_NOTICE,
    UNKNOWN,
    PaperType,
    paper_type,
    resolve_type,
)
from .providers import ProviderError, TranscriptionProvider, VisionProvider


TOOL_NAMES = ("capture", "read", "classify", "verify", "save_find")
MAX_LABEL_CHARS = 80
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

        picked = paper_type(fields.doc_type)
        if picked.mode == "refuse":
            # Decided on the document type alone, whatever the photo quality: nothing read from
            # the paper is returned, saved or logged, and it is never sent back for a retake.
            return AnalyzeResponse(
                outcome="read_only",
                retake=False,
                message=picked.guidance,
                doc_type=picked.id,
                type_label=picked.label_derja,
                fields=None,
                confidence=0,
            )

        validated, kind, reason = self._validate(fields, text, picked)
        if validated is None:
            return self._retake(reason or "blurry")

        steps: list[str] = []
        sources: list[ProcedureSource] = []
        outcome = "read_only"
        stated: str | None = None
        if kind is UNKNOWN:
            # Only what was read, then what the paper itself says or the advice to contact the
            # sender: no steps are invented.
            overdue = is_overdue(validated.deadline)
            if not overdue and fields.confidence >= self.settings.min_field_confidence:
                stated = await run_tool(
                    "verify", lambda: self._stated(validated.issuer, fields, text)
                )
            closing = OVERDUE_NOTICE if overdue else stated or kind.guidance
            message = f"{build_unknown_sentence(validated)} {closing}"
        elif is_receipt(validated.doc_type):
            # Already paid: nothing to do, so no procedure lookup and no model-written extra.
            message = build_key_sentence(validated, kind.label_derja)
            # A receipt without a date is read as far as it goes, never retaken for it.
            outcome = "answered" if validated.date else "read_only"
        else:
            complete = all(getattr(validated, name) for name in kind.required)
            procedure = None
            overdue = is_overdue(validated.deadline)

            async def verify():
                found = await self._verify(validated) if kind.mode == "full" else None
                # What the paper says, only where no sourced procedure exists for the sender.
                # A contract keeps its own advice: sign nothing before someone has read it.
                says = None
                if found is None and complete and not overdue and kind.guidance != CONTRACT_NOTICE:
                    says = await self._stated(validated.issuer, fields, text)
                return found, says

            procedure, stated = await run_tool("verify", verify)
            verified = procedure is not None and procedure.verified
            label = (procedure.bill_label_derja if verified else None) or kind.label_derja
            key_sentence = build_key_sentence(validated, label)
            if overdue:
                # Fixed text only: never tell someone to pay before a date that has passed.
                message = f"{key_sentence} {OVERDUE_NOTICE}"
            elif verified and complete and procedure.spoken_derja:
                # Fixed text only: the key sentence, then spoken_derja exactly as written. No
                # model call, so nothing is added or rephrased.
                message = f"{key_sentence} {procedure.spoken_derja}"
                sources, outcome = [procedure.source], "answered"
                steps = procedure.steps
            elif stated:
                message = f"{key_sentence} {stated}"
            else:
                # No fixed text for this paper: the facts and the table's sentence. A bill
                # without both an amount and a date is never told to pay.
                message = f"{key_sentence} {kind.guidance if complete else LETTER_NOTICE}"

        if stated:
            steps = [stated]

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
            doc_type=kind.id,
            type_label=kind.label_derja,
            fields=validated,
            steps=steps,
            sources=sources,
            steps_from_paper=stated is not None,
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

    def _validate(
        self, fields: DocumentFields, text: str, picked: PaperType
    ) -> tuple[DocumentFields | None, PaperType, RetakeReason | None]:
        """The type and the fields that can be trusted, or (None, type, retake reason)."""
        hint = fields.quality_issue
        if not fields.readable:
            return None, picked, hint or "blurry"
        # The issuer is optional: an unknown one is spoken as nothing, never guessed.
        issuer = resolve_issuer(_clean_label(fields.issuer), text)
        uncertain = fields.confidence < self.settings.min_field_confidence
        kind = UNKNOWN if uncertain else resolve_type(picked, issuer, text)
        # An unknown or doubtful type is tolerated: a readable photo is never retaken for it,
        # and a value that cannot be checked is left out.
        tolerant = kind is UNKNOWN
        if tolerant and (hint == "not_a_paper" or (uncertain and hint)):
            return None, kind, hint

        # A receipt is already settled: its key date is the date printed on it, and it has
        # no deadline. Complete key fields are never a retake, whatever the model said about
        # blank paper or other papers in the frame.
        receipt = kind.id == "payment_receipt"
        when = fields.date if receipt else fields.deadline
        # Where code changed the type, the model did not look for that type's fields: a
        # missing one is not a reason to retake.
        strict = bool(kind.required) and kind.required == picked.required
        values = {"amount": fields.amount, "deadline": fields.deadline, "date": fields.date}
        if strict and not all(values[name] for name in kind.required):
            return None, kind, hint or "cut_off"

        # A value that is given must still be printed on the paper. A letter's "amount"
        # without any number in it is simply no amount.
        amount = normalize_amount(fields.amount)
        if amount is None:
            if strict:
                return None, kind, "numbers_not_clear"
        elif not amount_in_text(amount, text):
            if not tolerant:
                return None, kind, "numbers_not_clear"
            amount = None
        if when:
            if deadline_in_text(when, text):
                when = parse_date(when) or " ".join(when.split())[:60]
            elif tolerant:
                when = None
            else:
                return None, kind, "numbers_not_clear"
        deadline, date = (None, when) if receipt else (when, None)

        return (
            fields.model_copy(
                update={
                    "doc_type": kind.legacy_doc_type,
                    "issuer": issuer,
                    "amount": amount.text if amount else None,
                    "deadline": deadline,
                    "date": date,
                    "action": None if tolerant else _clean_label(fields.action, limit=200),
                    "stated_actions": [],  # the quotes are not kept with the paper
                }
            ),
            kind,
            None,
        )

    async def _verify(self, fields: DocumentFields) -> ProcedureMatch | None:
        return self.knowledge.find(fields.doc_type, fields.issuer)

    async def _stated(
        self, issuer: str | None, fields: DocumentFields, text: str
    ) -> str | None:
        """ "The paper says ...", or None: also for a sender that has a sourced procedure."""
        if self.knowledge.find("utility_bill", issuer) is not None:
            return None
        return paper_sentence(fields.stated_actions, text)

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
