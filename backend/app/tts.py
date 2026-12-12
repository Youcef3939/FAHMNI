"""Text-to-speech: three interchangeable providers, a disk cache and a small service."""

import asyncio
import base64
import hashlib
import io
import json
import logging
import os
import re
import wave
from html import escape
from pathlib import Path
from typing import Protocol
from urllib.parse import quote

import httpx

from .config import Settings
from .pronunciation import PronunciationOverrides
from .providers import ProviderError, reason_for_status
from .speech_text import to_speech_text


# Characters that are invalid in XML 1.0 (plus C1 controls and lone surrogates).
_XML_INVALID = re.compile(r"[\x00-\x08\x0b\x0c\x0e-\x1f\x7f-\x9f\ud800-\udfff￾￿]")
_REGION = re.compile(r"^[a-z0-9-]{1,40}$")
# Silence prepended to every provider's audio so the first word is not clipped on a phone.
LEAD_SILENCE_S = 0.5
PCM_SAMPLE_RATE = 24000  # ElevenLabs and Azure are asked for raw 24 kHz 16-bit mono PCM
# Part of every cache key: bump it whenever the generated audio changes, so entries made
# before the change (other format, no lead silence) are never reused.
CACHE_KEY_VERSION = "v4-wav-lead-silence-500ms-spoken-numbers"
# Provider errors worth one retry on the same provider, then a fallback provider. A provider that
# is merely too slow is not retried: the fallback takes over at once.
RETRYABLE_REASONS = frozenset({"provider_busy", "no_content", "provider_unavailable"})
RETRY_DELAY_S = 1.0
# Only provider names, reasons and counts are logged here, never the text.
logger = logging.getLogger("fahimni.tts")


async def _pause(seconds: float) -> None:
    await asyncio.sleep(seconds)


def _answered(report: dict | None, provider: "TTSProvider", *, cached: bool) -> None:
    logger.info("tts answered provider=%s cached=%s", provider.name, str(cached).lower())
    if report is not None:
        report.update(provider=provider.name, cached=cached)


def clean_tts_text(text: str) -> str:
    """Remove XML-invalid control characters and collapse whitespace."""
    return " ".join(_XML_INVALID.sub(" ", text).split())


class TTSProvider(Protocol):
    name: str
    content_type: str
    extension: str
    voice: str  # part of the cache key
    model: str  # part of the cache key
    client: httpx.AsyncClient

    def configured(self) -> bool: ...

    async def synthesize(self, text: str) -> bytes: ...


def _http_error(label: str, exc: httpx.HTTPError) -> ProviderError:
    if isinstance(exc, httpx.HTTPStatusError):
        return ProviderError(f"{label} failed", reason_for_status(exc.response.status_code))
    return ProviderError(f"{label} failed")


class ElevenLabsTTS:
    name = "elevenlabs"
    content_type = "audio/wav"
    extension = "wav"

    def __init__(self, settings: Settings, client: httpx.AsyncClient | None = None) -> None:
        self.settings = settings
        self.voice = settings.elevenlabs_voice_id  # ELEVENLABS_VOICE_ID, used in the URL
        self.model = settings.elevenlabs_model
        self.client = client or httpx.AsyncClient(timeout=30)

    def configured(self) -> bool:
        return bool(self.settings.elevenlabs_api_key)

    async def synthesize(self, text: str) -> bytes:
        if not self.configured():
            raise ProviderError("ElevenLabs is not configured", "not_configured")
        try:
            response = await self.client.post(
                f"https://api.elevenlabs.io/v1/text-to-speech/{quote(self.voice, safe='')}",
                params={"output_format": f"pcm_{PCM_SAMPLE_RATE}"},
                headers={"xi-api-key": self.settings.elevenlabs_api_key},
                json={"text": text, "model_id": self.model},
            )
            response.raise_for_status()
        except httpx.HTTPError as exc:
            raise _http_error("ElevenLabs speech synthesis", exc) from exc
        content_type = response.headers.get("content-type", "")
        if len(response.content) < 2 or content_type.startswith(("application/json", "text/")):
            raise ProviderError("ElevenLabs returned no audio", "bad_output")
        return wav_with_lead_silence(response.content, PCM_SAMPLE_RATE)


class AzureTTS:
    name = "azure"
    content_type = "audio/wav"
    extension = "wav"

    def __init__(self, settings: Settings, client: httpx.AsyncClient | None = None) -> None:
        self.settings = settings
        self.voice = settings.azure_speech_voice
        self.model = f"raw-{PCM_SAMPLE_RATE // 1000}khz-16bit-mono-pcm"  # output format
        self.client = client or httpx.AsyncClient(timeout=30)

    def configured(self) -> bool:
        return bool(self.settings.azure_speech_key and self.settings.azure_speech_region)

    def build_ssml(self, text: str) -> str:
        # The voice name attribute must be quoted or Azure rejects the SSML.
        return (
            "<speak version='1.0' xmlns='http://www.w3.org/2001/10/synthesis' xml:lang='ar-TN'>"
            f'<voice name="{escape(self.voice, quote=True)}">'
            f"{escape(clean_tts_text(text))}</voice></speak>"
        )

    async def synthesize(self, text: str) -> bytes:
        if not self.configured():
            raise ProviderError("Azure speech is not configured", "not_configured")
        region = self.settings.azure_speech_region
        if not _REGION.match(region):
            raise ProviderError("Azure region is invalid", "not_configured")
        try:
            response = await self.client.post(
                f"https://{region}.tts.speech.microsoft.com/cognitiveservices/v1",
                headers={
                    "Ocp-Apim-Subscription-Key": self.settings.azure_speech_key,
                    "Content-Type": "application/ssml+xml",
                    "X-Microsoft-OutputFormat": self.model,
                    "User-Agent": "fahimni-backend",
                },
                content=self.build_ssml(text).encode("utf-8"),
            )
            response.raise_for_status()
        except httpx.HTTPError as exc:
            raise _http_error("Azure speech synthesis", exc) from exc
        if len(response.content) < 2:
            raise ProviderError("Azure returned no audio", "bad_output")
        return wav_with_lead_silence(response.content, PCM_SAMPLE_RATE)


class GeminiTTS:
    name = "gemini"
    content_type = "audio/wav"
    extension = "wav"

    def __init__(self, settings: Settings, client: httpx.AsyncClient | None = None) -> None:
        self.settings = settings
        # The style changes the audio, so it is part of the cache identity.
        self.voice = f"{settings.gemini_tts_voice}|{settings.gemini_tts_style}"
        self.model = settings.gemini_tts_model
        self.client = client or httpx.AsyncClient(timeout=30)

    def configured(self) -> bool:
        return bool(self.settings.gemini_api_key)

    async def synthesize(self, text: str) -> bytes:
        if not self.configured():
            raise ProviderError("Gemini is not configured", "not_configured")
        # Retries and fallback are handled by TTSService.
        pcm, rate = await self._request_pcm(text)
        return wav_with_lead_silence(pcm, rate)

    async def _request_pcm(self, text: str) -> tuple[bytes, int]:
        style = self.settings.gemini_tts_style.strip()
        prompt = f"{style}: {text}" if style else text
        try:
            response = await self.client.post(
                f"https://generativelanguage.googleapis.com/v1beta/models/{self.model}:generateContent",
                headers={"x-goog-api-key": self.settings.gemini_api_key},
                json={
                    "contents": [{"parts": [{"text": prompt}]}],
                    "generationConfig": {
                        "responseModalities": ["AUDIO"],
                        "speechConfig": {
                            "voiceConfig": {
                                "prebuiltVoiceConfig": {"voiceName": self.settings.gemini_tts_voice}
                            }
                        },
                    },
                },
            )
            response.raise_for_status()
            payload = response.json()
        except httpx.HTTPError as exc:
            raise _http_error("Gemini speech synthesis", exc) from exc
        except ValueError as exc:
            raise ProviderError("Gemini speech synthesis failed") from exc
        inline = _first_inline_audio(payload)
        if inline is None:
            raise ProviderError("Gemini returned no audio", "no_content")
        data, mime_type = inline
        try:
            pcm = base64.b64decode(data, validate=True)
        except ValueError as exc:
            raise ProviderError("Gemini returned invalid audio", "bad_output") from exc
        if not pcm:
            raise ProviderError("Gemini returned no audio", "no_content")
        rate_match = re.search(r"rate=(\d+)", mime_type)
        return pcm, int(rate_match.group(1)) if rate_match else 24000


def _silence(sample_rate: int) -> bytes:
    """Zero PCM (16-bit mono, like the audio itself) lasting LEAD_SILENCE_S."""
    return b"\x00\x00" * round(sample_rate * LEAD_SILENCE_S)


def wav_with_lead_silence(pcm: bytes, sample_rate: int) -> bytes:
    """WAV of 16-bit mono PCM, led by LEAD_SILENCE_S of silence (same for every provider)."""
    return pcm_to_wav(_silence(sample_rate) + pcm[: len(pcm) // 2 * 2], sample_rate)




def _first_inline_audio(payload: object) -> tuple[str, str] | None:
    if not isinstance(payload, dict):
        return None
    for candidate in payload.get("candidates") or []:
        content = candidate.get("content") if isinstance(candidate, dict) else None
        for part in (content.get("parts") if isinstance(content, dict) else None) or []:
            inline = part.get("inlineData") if isinstance(part, dict) else None
            if isinstance(inline, dict) and isinstance(inline.get("data"), str):
                return inline["data"], str(inline.get("mimeType", ""))
    return None


def pcm_to_wav(pcm: bytes, sample_rate: int = 24000) -> bytes:
    """Wrap raw 16-bit mono PCM (what Gemini TTS returns) in a WAV container."""
    buffer = io.BytesIO()
    with wave.open(buffer, "wb") as wav:
        wav.setnchannels(1)
        wav.setsampwidth(2)
        wav.setframerate(sample_rate)
        wav.writeframes(pcm)
    return buffer.getvalue()


class TTSCache:
    """Best-effort disk cache keyed by a hash of (version, provider, voice, model, text).

    The text itself is never written; only the hash is used as the file name.
    """

    def __init__(self, directory: Path, max_files: int = 500) -> None:
        self.directory = Path(directory)
        self.max_files = max_files

    @staticmethod
    def key(provider: str, voice: str, model: str, text: str) -> str:
        payload = json.dumps([CACHE_KEY_VERSION, provider, voice, model, text])
        return hashlib.sha256(payload.encode("utf-8")).hexdigest()

    def get(self, key: str, extension: str) -> bytes | None:
        try:
            return (self.directory / f"{key}.{extension}").read_bytes() or None
        except OSError:
            return None

    def put(self, key: str, extension: str, audio: bytes) -> None:
        try:
            self.directory.mkdir(parents=True, exist_ok=True)
            target = self.directory / f"{key}.{extension}"
            temporary = self.directory / f".{key}.{os.getpid()}.tmp"
            temporary.write_bytes(audio)
            os.replace(temporary, target)
            self._evict()
        except OSError:
            pass  # A cache failure must never break speech.

    def _evict(self) -> None:
        files = [p for p in self.directory.iterdir() if p.is_file() and not p.name.startswith(".")]
        excess = len(files) - self.max_files
        if excess > 0:
            for path in sorted(files, key=lambda p: p.stat().st_mtime)[:excess]:
                path.unlink(missing_ok=True)


class UnknownProvider(ValueError):
    """The requested TTS provider name is not one of the supported providers."""


class TTSService:
    def __init__(
        self,
        settings: Settings,
        providers: dict[str, TTSProvider] | None = None,
        cache: TTSCache | None = None,
        pronunciation: PronunciationOverrides | None = None,
    ) -> None:
        self.settings = settings
        self.pronunciation = pronunciation or PronunciationOverrides()
        self.providers: dict[str, TTSProvider] = providers or {
            "elevenlabs": ElevenLabsTTS(settings),
            "azure": AzureTTS(settings),
            "gemini": GeminiTTS(settings),
        }
        self.cache = cache or TTSCache(Path(settings.tts_cache_dir), settings.tts_cache_max_files)

    def resolve(self, name: str | None) -> TTSProvider:
        chosen = (name or self.settings.tts_provider).strip().lower()
        try:
            return self.providers[chosen]
        except KeyError:
            raise UnknownProvider(chosen) from None

    def _chain(self, primary: TTSProvider) -> list[TTSProvider]:
        """The chosen provider, then the configured fallbacks (TTS_FALLBACK) in order."""
        chain = [primary]
        for name in self.settings.tts_fallback:
            candidate = self.providers.get(name)
            if candidate is not None and candidate not in chain and candidate.configured():
                chain.append(candidate)
        return chain

    async def synthesize(
        self, text: str, provider: TTSProvider, *, cache: bool = True, report: dict | None = None
    ) -> tuple[bytes, str]:
        """Speak ``text`` (normalized for speech).

        A transient provider error is retried once; after that, and after any other provider error,
        the fallbacks are used. A provider that
        has a fallback after it is also abandoned after ``tts_provider_timeout_s``, retry included.
        The last provider is only bounded by the caller's overall deadline. With ``cache`` off, the
        audio is neither read from nor written to the disk cache. ``report``, if given, receives
        ``provider`` (the one that answered) and ``cached``.
        """
        # Pronunciation overrides first (audio only), then digits and symbols become Arabic words.
        # The cache key and the providers see only this final audio text.
        text = to_speech_text(self.pronunciation.apply(text))
        chain = self._chain(provider)
        last_error: ProviderError | None = None
        for position, candidate in enumerate(chain):
            key = self.cache.key(candidate.name, candidate.voice, candidate.model, text)
            cached = (
                await asyncio.to_thread(self.cache.get, key, candidate.extension) if cache else None
            )
            if cached is not None:
                _answered(report, candidate, cached=True)
                return cached, candidate.content_type
            limit = self.settings.tts_provider_timeout_s if position < len(chain) - 1 else None
            try:
                audio = await asyncio.wait_for(self._attempt_twice(candidate, text), limit)
            except asyncio.TimeoutError:
                last_error = ProviderError("Speech synthesis timed out", "timeout")
                logger.warning("tts provider=%s failed reason=timeout", candidate.name)
                continue
            except ProviderError as exc:
                if exc.reason not in RETRYABLE_REASONS:  # not retried, so not logged yet
                    logger.warning("tts provider=%s failed reason=%s", candidate.name, exc.reason)
                last_error = exc
                continue
            if cache:
                await asyncio.to_thread(self.cache.put, key, candidate.extension, audio)
            if candidate is not provider:
                logger.warning("tts fallback used provider=%s instead of %s", candidate.name, provider.name)
            _answered(report, candidate, cached=False)
            return audio, candidate.content_type
        assert last_error is not None
        raise last_error

    async def _attempt_twice(self, candidate: TTSProvider, text: str) -> bytes:
        """One call, and one retry after a pause if the error is transient."""
        for attempt in (1, 2):
            try:
                return await candidate.synthesize(text)
            except ProviderError as exc:
                if exc.reason not in RETRYABLE_REASONS:
                    raise
                logger.warning(
                    "tts provider=%s failed reason=%s attempt=%d", candidate.name, exc.reason, attempt
                )
                if attempt == 2:
                    raise
                await _pause(RETRY_DELAY_S)
        raise AssertionError("unreachable")

    async def aclose(self) -> None:
        for provider in self.providers.values():
            client = getattr(provider, "client", None)
            if client is not None and not client.is_closed:
                await client.aclose()
