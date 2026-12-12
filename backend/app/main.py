import asyncio
import logging
import secrets
from contextlib import asynccontextmanager
from typing import AsyncIterator
from uuid import uuid4

from fastapi import FastAPI, Header, HTTPException, Query, Request, Response
from fastapi.responses import JSONResponse
from pydantic import ValidationError

from .ask import answer_question
from .config import Settings
from .images import ImageDecodeError, sanitize_image
from .intents import INTENT_PHRASES, match_command  # noqa: F401  (re-exported)
from .knowledge import ProcedureKnowledgeBase
from .models import (
    AnalyzeResponse,
    AskRequest,
    AskResponse,
    IntentName,
    IntentResponse,
    PapersResponse,
    TTSRequest,
)
from .observability import measure_step
from .orchestrator import AnalysisOrchestrator, InMemoryArchive
from .providers import (
    GeminiProvider,
    GroqWhisperProvider,
    ProviderError,
    TranscriptionProvider,
    VisionProvider,
)
from .security import ConcurrencyGate, RateLimiter
from .tts import TTSService, UnknownProvider, clean_tts_text


logger = logging.getLogger("fahimni.app")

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
DOC_PATHS = {"/docs", "/redoc", "/openapi.json"}
MAX_TTS_BODY_BYTES = 8 * 1024
MAX_ASK_BODY_BYTES = 32 * 1024

class ApiError(HTTPException):
    """HTTP error carrying a short machine-readable ``reason`` code."""

    def __init__(
        self,
        status_code: int,
        reason: str,
        detail: str,
        headers: dict[str, str] | None = None,
    ) -> None:
        super().__init__(status_code=status_code, detail=detail, headers=headers)
        self.reason = reason


def error_response(
    status_code: int, reason: str, detail: str, headers: dict[str, str] | None = None
) -> JSONResponse:
    return JSONResponse(
        {"detail": detail, "reason": reason},
        status_code=status_code,
        headers={"Cache-Control": "no-store", **(headers or {})},
    )


def provider_unavailable(exc: ProviderError, detail: str) -> ApiError:
    """503 with a generic message; the provider's own error text is never exposed."""
    headers = {"Retry-After": "10"} if exc.reason == "provider_busy" else None
    return ApiError(503, exc.reason, detail, headers)


def create_app(
    settings: Settings | None = None,
    *,
    vision: VisionProvider | None = None,
    speech: TranscriptionProvider | None = None,
    knowledge: ProcedureKnowledgeBase | None = None,
    tts: TTSService | None = None,
) -> FastAPI:
    config = settings or Settings.from_env()
    vision_provider = vision or GeminiProvider(config)
    speech_provider = speech or GroqWhisperProvider(config)
    tts_service = tts or TTSService(config)
    archive = InMemoryArchive(
        config.archive_max_papers_per_session,
        config.archive_ttl_s,
        config.archive_max_sessions,
    )
    orchestrator = AnalysisOrchestrator(
        config,
        vision_provider,
        speech_provider,
        knowledge or ProcedureKnowledgeBase(),
        archive,
    )
    rate_limiter = RateLimiter(config.rate_limit_per_minute)
    analyze_gate = ConcurrencyGate(config.max_concurrent_analyze)
    logging.getLogger("uvicorn.access").disabled = True
    _show_app_logs()
    if not config.app_key:
        logger.warning("APP_KEY is not set: every endpoint except /health will answer 401.")

    @asynccontextmanager
    async def lifespan(_: FastAPI) -> AsyncIterator[None]:
        try:
            yield
        finally:
            for provider in (vision_provider, speech_provider):
                client = getattr(provider, "client", None)
                if client is not None and not client.is_closed:
                    await client.aclose()
            await tts_service.aclose()

    app = FastAPI(
        title="Fahimni API",
        version="0.2.0",
        lifespan=lifespan,
        docs_url="/docs" if config.debug else None,
        redoc_url="/redoc" if config.debug else None,
        openapi_url="/openapi.json" if config.debug else None,
    )
    app.state.orchestrator = orchestrator
    app.state.archive = archive
    app.state.settings = config

    @app.exception_handler(ApiError)
    async def api_error_handler(_: Request, exc: ApiError) -> JSONResponse:
        return error_response(exc.status_code, exc.reason, str(exc.detail), exc.headers)

    @app.middleware("http")
    async def guard(request: Request, call_next):
        path = request.url.path
        if path != "/health":
            client_ip = request.client.host if request.client else "unknown"
            wait = rate_limiter.check(client_ip)
            if wait is not None:
                return error_response(
                    429,
                    "rate_limited",
                    "Too many requests. Please slow down.",
                    {"Retry-After": str(int(wait) + 1)},
                )
            docs_open = config.debug and path in DOC_PATHS
            if not docs_open and not _app_key_matches(
                config.app_key, request.headers.get("x-app-key")
            ):
                return error_response(401, "unauthorized", "Missing or invalid X-App-Key.")

        # Cookie session isolates each client's saved papers.
        session_id = request.cookies.get("fahimni_session")
        issue_cookie = not session_id or len(session_id) > 128
        if issue_cookie:
            session_id = secrets.token_urlsafe(32)
        request.state.session_id = session_id
        response = await call_next(request)
        response.headers["Cache-Control"] = "no-store"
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
            raise ApiError(
                400,
                "consent_required",
                "Consent is required before sending this image to Google Gemini.",
            )
        content_type = request.headers.get("content-type", "").split(";", 1)[0].strip()
        if content_type not in ALLOWED_IMAGE_TYPES:
            raise ApiError(415, "unsupported_type", "Use a JPEG, PNG, or WebP image.")
        if not analyze_gate.try_acquire():
            raise ApiError(
                429,
                "busy",
                "The server is busy. Please try again in a few seconds.",
                {"Retry-After": "5"},
            )

        async def run() -> AnalyzeResponse:
            image = await read_bounded_body(request, config.max_image_bytes)
            if not IMAGE_SIGNATURES[content_type](image):
                raise ApiError(415, "unsupported_type", "The image content does not match its type.")
            try:
                # Re-encoding drops EXIF/GPS; every provider only ever sees the clean JPEG.
                clean = await asyncio.to_thread(sanitize_image, image)
            except ImageDecodeError as exc:
                raise ApiError(400, "bad_image", "The image could not be decoded.") from exc
            try:
                return await orchestrator.analyze(
                    clean,
                    "image/jpeg",
                    consent_to_process=consent_to_process,
                    consent_to_save=consent_to_save,
                    owner_id=request.state.session_id,
                )
            except ValueError as exc:
                raise ApiError(400, "bad_request", "The request could not be processed.") from exc
            except ProviderError as exc:
                raise provider_unavailable(
                    exc, "A document service is unavailable. Please try again."
                ) from exc

        try:
            return await asyncio.wait_for(run(), config.analyze_timeout_s)
        except asyncio.TimeoutError:
            raise ApiError(
                504, "timeout", "Reading the document took too long. Please try again."
            ) from None
        finally:
            analyze_gate.release()

    @app.post(
        "/tts",
        response_class=Response,
        responses={200: {"content": {"audio/mpeg": {}, "audio/wav": {}}}},
    )
    async def text_to_speech(request: Request) -> Response:
        body = await read_bounded_body(request, MAX_TTS_BODY_BYTES)
        try:
            payload = TTSRequest.model_validate_json(body)
        except ValidationError:
            raise ApiError(
                400, "invalid_request", 'Send JSON like {"text": "..."} with an optional "provider".'
            ) from None
        text = clean_tts_text(payload.text)
        if not text:
            raise ApiError(400, "empty_text", "The text is empty.")
        # The limit applies to the text that will really be spoken: vowel marks make it longer. Applying
        # the overrides again inside synthesize() changes nothing more.
        text = tts_service.pronunciation.apply(text)
        if len(text) > config.tts_max_chars:
            raise ApiError(
                400,
                "text_too_long",
                f"The text is longer than {config.tts_max_chars} characters.",
            )
        try:
            provider = tts_service.resolve(payload.provider)
        except UnknownProvider:
            raise ApiError(400, "unknown_provider", "Unknown speech provider.") from None
        try:
            # Only the provider name and the character count are logged, never the text.
            async with measure_step(
                str(uuid4()), "tts", provider=provider.name, chars=len(text)
            ):
                report: dict = {}
                audio, content_type = await asyncio.wait_for(
                    tts_service.synthesize(text, provider, cache=payload.cache, report=report),
                    config.tts_timeout_s,
                )
        except asyncio.TimeoutError:
            raise ApiError(
                504, "timeout", "The speech service took too long. Please try again."
            ) from None
        except ProviderError as exc:
            raise provider_unavailable(
                exc, "The speech service is unavailable. Please try again."
            ) from exc
        headers = {
            "X-TTS-Provider": str(report.get("provider", "")),
            "X-TTS-Cache": "hit" if report.get("cached") else "miss",
        }
        return Response(content=audio, media_type=content_type, headers=headers)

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
            raise ApiError(
                400,
                "consent_required",
                "Consent is required before sending this recording to Groq Whisper.",
            )
        content_type = request.headers.get("content-type", "").split(";", 1)[0].strip()
        if content_type not in ALLOWED_AUDIO_TYPES:
            raise ApiError(415, "unsupported_type", "Use a supported audio file.")
        recording = await read_bounded_body(request, config.max_audio_bytes)
        request_id = str(uuid4())
        try:
            async with measure_step(request_id, "transcribe"):
                transcript = await asyncio.wait_for(
                    orchestrator.transcribe(recording, content_type), config.ask_timeout_s
                )
        except asyncio.TimeoutError:
            raise ApiError(
                504, "timeout", "Speech recognition took too long. Please use the buttons."
            ) from None
        except ProviderError as exc:
            if exc.reason != "no_content":
                raise provider_unavailable(
                    exc, "Speech recognition is unavailable. Please use the buttons."
                ) from exc
            transcript = ""  # silence: answer "unknown" so the app asks again
        matched_intent, confidence, affirmed = match_command(transcript)
        return IntentResponse(
            transcript=transcript,
            intent=matched_intent,
            confidence=confidence,
            affirmed=affirmed,
            # Never guess: nothing or several matches means the app must confirm. So does
            # deleting everything, however clearly it was heard.
            needs_confirmation=matched_intent in (IntentName.UNKNOWN, IntentName.DELETE_ALL)
            or confidence < 0.8,
        )

    @app.post("/ask", response_model=AskResponse)
    async def ask(
        request: Request,
        consent_to_process: bool = Header(..., alias="X-Consent-To-Process"),
    ) -> AskResponse:
        if not consent_to_process:
            raise ApiError(
                400,
                "consent_required",
                "Consent is required before sending this question to Google Gemini.",
            )
        body = await read_bounded_body(request, MAX_ASK_BODY_BYTES)
        try:
            payload = AskRequest.model_validate_json(body)
        except ValidationError:
            # "from None": the validation error repeats the input, which must never be logged.
            raise ApiError(
                400, "invalid_request", 'Send JSON like {"question": "...", "fields": {}, "steps": []}.'
            ) from None
        return await answer_question(vision_provider, payload, config.ask_timeout_s)

    @app.get("/papers", response_model=PapersResponse)
    async def papers(request: Request, query: str = Query("", max_length=100)) -> PapersResponse:
        return PapersResponse(
            papers=await orchestrator.find_papers(request.state.session_id, query)
        )

    @app.delete("/papers/{paper_id}", status_code=204)
    async def delete_paper(request: Request, paper_id: str) -> None:
        if not await orchestrator.delete_paper(request.state.session_id, paper_id):
            raise ApiError(404, "not_found", "Paper not found.")

    return app


def _show_app_logs() -> None:
    """Print the app's own INFO lines (provider names, statuses, timings) next to uvicorn's."""
    app_logger = logging.getLogger("fahimni")
    app_logger.setLevel(logging.INFO)
    if not app_logger.handlers:
        handler = logging.StreamHandler()
        handler.setFormatter(logging.Formatter("%(levelname)s %(name)s %(message)s"))
        app_logger.addHandler(handler)


def _app_key_matches(expected: str | None, provided: str | None) -> bool:
    """Constant-time check. With no APP_KEY configured nothing matches (fail closed)."""
    if not expected or not provided:
        return False
    return secrets.compare_digest(expected.encode("utf-8"), provided.encode("utf-8"))


async def read_bounded_body(request: Request, max_bytes: int) -> bytes:
    body = bytearray()
    async for chunk in request.stream():
        if len(body) + len(chunk) > max_bytes:
            raise ApiError(413, "too_large", "The uploaded file is too large.")
        body.extend(chunk)
    if not body:
        raise ApiError(400, "empty_body", "The uploaded file is empty.")
    return bytes(body)


app = create_app()
