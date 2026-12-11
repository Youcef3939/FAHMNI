import base64
from datetime import datetime, timezone
from uuid import uuid4

from .config import Settings
from .knowledge import ProcedureKnowledgeBase
from .models import (
    AnalyzeResponse,
    DocumentFields,
    ProcedureMatch,
    ProcedureSource,
    SavedPaper,
)
from .observability import measure_step
from .providers import ProviderError, SpeechProvider, VisionProvider


TOOL_NAMES = ("capture", "read", "classify", "verify", "explain", "save_find")
RETAKE_MESSAGE = "ما فهمتش مليح، عاود صوّر الورقة."
UNSUPPORTED_MESSAGE = "ما نجمش نأكد الإجراء من مصدر رسمي، وما نحبش نخمن."


class InMemoryArchive:
    def __init__(self) -> None:
        self._papers: dict[str, dict[str, SavedPaper]] = {}

    def save(
        self,
        owner_id: str,
        fields: DocumentFields,
        recap: str,
        sources: list[ProcedureSource],
    ) -> SavedPaper:
        paper = SavedPaper(
            id=str(uuid4()),
            created_at=datetime.now(timezone.utc),
            fields=fields,
            recap=recap,
            sources=sources,
        )
        self._papers.setdefault(owner_id, {})[paper.id] = paper
        return paper

    def search(self, owner_id: str, query: str = "") -> list[SavedPaper]:
        terms = query.casefold().split()
        matches = []
        for paper in self._papers.get(owner_id, {}).values():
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
        return self._papers.get(owner_id, {}).pop(paper_id, None) is not None


class AnalysisOrchestrator:
    def __init__(
        self,
        settings: Settings,
        vision: VisionProvider,
        speech: SpeechProvider,
        knowledge: ProcedureKnowledgeBase,
        archive: InMemoryArchive | None = None,
    ) -> None:
        self.settings = settings
        self.vision = vision
        self.speech = speech
        self.knowledge = knowledge
        self.archive = archive or InMemoryArchive()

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
        text = await run_tool(
            "read", lambda: self.vision.read(captured_image, captured_type)
        )
        if not text.strip():
            return AnalyzeResponse(
                outcome="retake",
                retake=True,
                message=RETAKE_MESSAGE,
                confidence=0,
            )

        fields = await run_tool("classify", lambda: self.vision.classify(text))
        procedure = await run_tool("verify", lambda: self._verify(fields))
        has_required_fields = bool(
            fields.issuer and fields.amount and fields.deadline and fields.action
        )
        if (
            not fields.readable
            or not has_required_fields
            or fields.confidence < self.settings.min_field_confidence
        ):
            return AnalyzeResponse(
                outcome="retake",
                retake=True,
                message=RETAKE_MESSAGE,
                fields=fields,
                confidence=0,
            )

        supported_type = (
            fields.doc_type.casefold().replace(" ", "_") == "utility_bill"
        )
        if (
            not supported_type
            or procedure is None
            or not procedure.verified
            or not procedure.steps
        ):
            return AnalyzeResponse(
                outcome="unsupported",
                retake=False,
                message=UNSUPPORTED_MESSAGE,
                fields=fields,
                confidence=0,
            )

        assert procedure is not None

        async def explain():
            result = await self.vision.explain(fields, procedure.steps)
            audio_bytes = await self.speech.synthesize(result.message)
            return result, audio_bytes

        explanation, audio = await run_tool("explain", explain)
        paper: SavedPaper | None = None
        if consent_to_save:
            recap = (
                f"{fields.doc_type} from {fields.issuer}; amount {fields.amount}; "
                f"deadline {fields.deadline}. {fields.action}"
            )
            paper = await run_tool(
                "save_find",
                lambda: self._save(owner_id, fields, recap, [procedure.source]),
            )
        return AnalyzeResponse(
            paper_id=paper.id if paper else None,
            outcome="answered",
            retake=False,
            message=explanation.message,
            fields=fields,
            checklist=explanation.checklist,
            sources=[procedure.source],
            confidence=fields.confidence,
            audio_base64=base64.b64encode(audio).decode("ascii") if audio else None,
            audio_content_type="audio/mpeg" if audio else None,
        )

    async def transcribe(self, audio: bytes, content_type: str) -> str:
        return await self.speech.transcribe(audio, content_type)

    async def find_papers(self, owner_id: str, query: str = "") -> list[SavedPaper]:
        async with measure_step(str(uuid4()), "save_find"):
            return self.archive.search(owner_id, query)

    async def delete_paper(self, owner_id: str, paper_id: str) -> bool:
        async with measure_step(str(uuid4()), "save_find"):
            return self.archive.delete(owner_id, paper_id)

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
