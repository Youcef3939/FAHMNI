import logging
import secrets
from contextlib import asynccontextmanager
from typing import AsyncIterator
from uuid import uuid4

from fastapi import FastAPI, Header, HTTPException, Request

from .config import Settings
from .knowledge import ProcedureKnowledgeBase
from .models import (
    AnalyzeResponse,
    IntentName,
    IntentResponse,
    PapersResponse,
)
from .observability import measure_step
from .orchestrator import AnalysisOrchestrator, InMemoryArchive
from .providers import (
    AzureSpeechProvider,
    GeminiProvider,
    GroqWhisperProvider,
    ProviderError,
    SpeechProvider,
    SynthesisProvider,
    TranscriptionProvider,
    VisionProvider,
)


ALLOWED_IMAGE_TYPES = {"image/jpeg", "image/png", "image/webp"}
ALLOWED_AUDIO_TYPES = {
    "audio/mpeg",
    "audio/mp3",
    "audio/mp4",
    "audio/wav",
    "audio/x-wav",
    "audio/webm",
    "audio/ogg",
    "audio/aac",
}
IMAGE_SIGNATURES = {
    "image/jpeg": lambda image: image.startswith(b"\xff\xd8\xff"),
    "image/png": lambda image: image.startswith(b"\x89PNG\r\n\x1a\n"),
    "image/webp": lambda image: (
        len(image) >= 12 and image.startswith(b"RIFF") and image[8:12] == b"WEBP"
    ),
}
INTENT_PHRASES: dict[IntentName, tuple[str, ...]] = {
    IntentName.STOP: ("حبس", "حّبس", "وقف", "stop", "arrête", "arrête ça"),
    IntentName.REPEAT: ("عاود", "عاودلي", "répète", "répéter", "repeat", "encore"),
    IntentName.ASK_AMOUNT: (
        "قداش",
        "قداش لازم نخلص",
        "المبلغ",
        "combien",
        "montant",
    ),
    IntentName.ASK_DEADLINE: (
        "وقتاش",
        "آخر أجل",
        "وقت الخلاص",
        "date limite",
        "c'est pour quand",
    ),
    IntentName.ASK_WHERE_TO_GO: (
        "وين نمشي",
        "وين نخلص",
        "وين نعمل",
        "où payer",
        "où aller",
    ),
    IntentName.TAKE_PHOTO: (
        "صوّر",
        "صورلي",
        "خذ تصويرة",
        "scanner",
        "prends une photo",
    ),
    IntentName.FIND_SAVED_PAPER: (
        "وراقي",
        "جيبلي الفاتورة",
        "الفاتورة القديمة",
        "فاتورة steg الشهر الفايت",
        "papier sauvegardé",
        "mes anciennes factures",
    ),
}


def match_intent(transcript: str) -> tuple[IntentName | None, float]:
    normalized = " ".join(transcript.casefold().split())
    for intent, phrases in INTENT_PHRASES.items():
        if any(phrase.casefold() in normalized for phrase in phrases):
            return intent, 0.9
    return None, 0.0


def create_app(
    settings: Settings | None = None,
    *,
    vision: VisionProvider | None = None,
    speech: SpeechProvider | None = None,
    knowledge: ProcedureKnowledgeBase | None = None,
) -> FastAPI:
    config = settings or Settings.from_env()
    vision_provider = vision or GeminiProvider(config)
    if speech is None:
        speech_provider: SpeechProvider = _CombinedSpeechProvider(
            GroqWhisperProvider(config), AzureSpeechProvider(config)
        )
    else:
        speech_provider = speech
    archive = InMemoryArchive()
    orchestrator = AnalysisOrchestrator(
        config,
        vision_provider,
        speech_provider,
        knowledge or ProcedureKnowledgeBase(),
        archive,
    )
    logging.getLogger("uvicorn.access").disabled = True

    @asynccontextmanager
    async def lifespan(_: FastAPI) -> AsyncIterator[None]:
        try:
            yield
        finally:
            for provider in (vision_provider, speech_provider):
                client = getattr(provider, "client", None)
                if client is not None and not client.is_closed:
                    await client.aclose()
                for nested in ("transcription", "synthesis"):
                    child = getattr(provider, nested, None)
                    child_client = getattr(child, "client", None)
                    if child_client is not None and not child_client.is_closed:
                        await child_client.aclose()

    app = FastAPI(title="Fahimni API", version="0.1.0", lifespan=lifespan)
    app.state.orchestrator = orchestrator
    app.state.archive = archive
    app.state.settings = config

    @app.middleware("http")
    async def isolate_demo_archive(request: Request, call_next):
        session_id = request.cookies.get("fahimni_session")
        issue_cookie = not session_id or len(session_id) > 128
        if issue_cookie:
            session_id = secrets.token_urlsafe(32)
        request.state.session_id = session_id
        response = await call_next(request)
        if issue_cookie:
            response.set_cookie(
                "fahimni_session",
                session_id,
                httponly=True,
                samesite="strict",
                secure=request.url.scheme == "https",
                max_age=60 * 60 * 24 * 7,
            )
        return response

    @app.get("/health")
    async def health() -> dict[str, str]:
        return {"status": "ok"}

    @app.post(
        "/analyze",
        response_model=AnalyzeResponse,
        openapi_extra={
            "requestBody": {
                "required": True,
                "content": {
                    media_type: {"schema": {"type": "string", "format": "binary"}}
                    for media_type in ALLOWED_IMAGE_TYPES
                },
            }
        },
    )
    async def analyze(
        request: Request,
        consent_to_process: bool = Header(..., alias="X-Consent-To-Process"),
        consent_to_save: bool = Header(False, alias="X-Consent-To-Save"),
    ) -> AnalyzeResponse:
        if not consent_to_process:
            raise HTTPException(
                status_code=400,
                detail="Consent is required before sending this image to Google Gemini.",
            )
        content_type = request.headers.get("content-type", "").split(";", 1)[0].strip()
        if content_type not in ALLOWED_IMAGE_TYPES:
            raise HTTPException(status_code=415, detail="Use a JPEG, PNG, or WebP image.")
        image = await read_bounded_body(request, config.max_image_bytes)
        if not IMAGE_SIGNATURES[content_type](image):
            raise HTTPException(status_code=415, detail="The image content does not match its type.")
        try:
            return await orchestrator.analyze(
                image,
                content_type,
                consent_to_process=consent_to_process,
                consent_to_save=consent_to_save,
                owner_id=request.state.session_id,
            )
        except ValueError as exc:
            raise HTTPException(status_code=400, detail=str(exc)) from exc
        except ProviderError as exc:
            raise HTTPException(
                status_code=503,
                detail="A document service is unavailable. Please try again.",
            ) from exc

    @app.post(
        "/intent",
        response_model=IntentResponse,
        openapi_extra={
            "requestBody": {
                "required": True,
                "content": {
                    media_type: {"schema": {"type": "string", "format": "binary"}}
                    for media_type in ALLOWED_AUDIO_TYPES
                },
            }
        },
    )
    async def intent(
        request: Request,
        consent_to_process: bool = Header(..., alias="X-Consent-To-Process"),
    ) -> IntentResponse:
        if not consent_to_process:
            raise HTTPException(
                status_code=400,
                detail="Consent is required before sending this recording to Groq Whisper.",
            )
        content_type = request.headers.get("content-type", "").split(";", 1)[0].strip()
        if content_type not in ALLOWED_AUDIO_TYPES:
            raise HTTPException(status_code=415, detail="Use a supported audio file.")
        recording = await read_bounded_body(request, config.max_audio_bytes)
        request_id = str(uuid4())
        try:
            async with measure_step(request_id, "transcribe"):
                transcript = await orchestrator.transcribe(recording, content_type)
        except ProviderError as exc:
            raise HTTPException(
                status_code=503,
                detail="Speech recognition is unavailable. Please use the buttons.",
            ) from exc
        matched_intent, confidence = match_intent(transcript)
        return IntentResponse(
            transcript=transcript,
            intent=matched_intent,
            confidence=confidence,
            needs_confirmation=(
                matched_intent is not None
                and matched_intent is not IntentName.STOP
                and confidence < 0.8
            ),
        )

    @app.get("/papers", response_model=PapersResponse)
    async def papers(request: Request, query: str = "") -> PapersResponse:
        return PapersResponse(
            papers=await orchestrator.find_papers(request.state.session_id, query)
        )

    @app.delete("/papers/{paper_id}", status_code=204)
    async def delete_paper(request: Request, paper_id: str) -> None:
        if not await orchestrator.delete_paper(request.state.session_id, paper_id):
            raise HTTPException(status_code=404, detail="Paper not found.")

    return app


async def read_bounded_body(request: Request, max_bytes: int) -> bytes:
    body = bytearray()
    async for chunk in request.stream():
        if len(body) + len(chunk) > max_bytes:
            raise HTTPException(status_code=413, detail="The uploaded file is too large.")
        body.extend(chunk)
    if not body:
        raise HTTPException(status_code=400, detail="The uploaded file is empty.")
    return bytes(body)


class _CombinedSpeechProvider:
    def __init__(
        self,
        transcription: TranscriptionProvider,
        synthesis: SynthesisProvider,
    ) -> None:
        self.transcription = transcription
        self.synthesis = synthesis

    async def transcribe(self, audio: bytes, content_type: str) -> str:
        return await self.transcription.transcribe(audio, content_type)

    async def synthesize(self, text: str) -> bytes | None:
        return await self.synthesis.synthesize(text)


app = create_app()
