from dataclasses import dataclass, field
import os
from pathlib import Path

from dotenv import load_dotenv


BACKEND_DIR = Path(__file__).resolve().parent.parent
TTS_PROVIDERS = ("elevenlabs", "azure", "gemini")
DEFAULT_ELEVENLABS_VOICE_ID = "GLRyn2pNxpZ4FAjmlY3z"


@dataclass(frozen=True)
class Settings:
    # Secrets are excluded from repr so they can never leak through a log line or traceback.
    gemini_api_key: str | None = field(default=None, repr=False)
    gemini_model: str = "gemini-2.0-flash"
    groq_api_key: str | None = field(default=None, repr=False)
    groq_model: str = "whisper-large-v3-turbo"
    azure_speech_key: str | None = field(default=None, repr=False)
    azure_speech_region: str | None = None
    azure_speech_voice: str = "ar-TN-ReemNeural"
    elevenlabs_api_key: str | None = field(default=None, repr=False)
    elevenlabs_voice_id: str = DEFAULT_ELEVENLABS_VOICE_ID
    elevenlabs_model: str = "eleven_multilingual_v2"
    gemini_tts_model: str = "gemini-2.5-flash-preview-tts"
    gemini_tts_voice: str = "Kore"
    gemini_tts_style: str = ""  # optional spoken-style instruction (GEMINI_TTS_STYLE)
    tts_provider: str = "elevenlabs"
    # Providers tried, in order, when the chosen one keeps failing (TTS_FALLBACK).
    tts_fallback: tuple[str, ...] = ("elevenlabs",)
    tts_max_chars: int = 400
    tts_cache_dir: str = str(BACKEND_DIR / ".tts_cache")
    tts_cache_max_files: int = 500
    app_key: str | None = field(default=None, repr=False)
    debug: bool = False
    max_image_bytes: int = 10 * 1024 * 1024
    max_audio_bytes: int = 25 * 1024 * 1024
    min_field_confidence: float = 0.75
    analyze_timeout_s: float = 25.0
    ask_timeout_s: float = 10.0
    tts_timeout_s: float = 10.0
    # A provider with a fallback after it gets this long, so the fallback still has time to answer.
    tts_provider_timeout_s: float = 5.0
    rate_limit_per_minute: int = 30
    max_concurrent_analyze: int = 3
    archive_max_papers_per_session: int = 100
    archive_ttl_s: int = 60 * 60
    archive_max_sessions: int = 500

    def __post_init__(self) -> None:
        if not 0 <= self.min_field_confidence <= 1:
            raise ValueError("MIN_FIELD_CONFIDENCE must be between 0 and 1")
        if self.max_image_bytes <= 0 or self.max_audio_bytes <= 0:
            raise ValueError("Upload size limits must be positive")
        if self.tts_provider not in TTS_PROVIDERS:
            raise ValueError(f"TTS_PROVIDER must be one of {', '.join(TTS_PROVIDERS)}")
        unknown = [name for name in self.tts_fallback if name not in TTS_PROVIDERS]
        if unknown:
            raise ValueError(f"TTS_FALLBACK must list only {', '.join(TTS_PROVIDERS)}")
        if self.tts_max_chars <= 0 or self.max_concurrent_analyze <= 0:
            raise ValueError("TTS_MAX_CHARS and MAX_CONCURRENT_ANALYZE must be positive")
        if self.tts_provider_timeout_s <= 0:
            raise ValueError("The TTS provider timeout must be positive")

    @classmethod
    def from_env(cls) -> "Settings":
        # Real environment variables win over the .env file.
        load_dotenv(BACKEND_DIR / ".env", override=False)
        return cls(
            gemini_api_key=_env("GEMINI_API_KEY"),
            gemini_model=_env("GEMINI_MODEL", "gemini-2.0-flash"),
            groq_api_key=_env("GROQ_API_KEY"),
            groq_model=_env("GROQ_WHISPER_MODEL", "whisper-large-v3-turbo"),
            azure_speech_key=_env("AZURE_SPEECH_KEY"),
            azure_speech_region=_env("AZURE_SPEECH_REGION"),
            azure_speech_voice=_env("AZURE_SPEECH_VOICE", "ar-TN-ReemNeural"),
            elevenlabs_api_key=_env("ELEVENLABS_API_KEY"),
            elevenlabs_voice_id=_env("ELEVENLABS_VOICE_ID", DEFAULT_ELEVENLABS_VOICE_ID),
            elevenlabs_model=_env("ELEVENLABS_MODEL", "eleven_multilingual_v2"),
            gemini_tts_model=_env("GEMINI_TTS_MODEL", "gemini-2.5-flash-preview-tts"),
            gemini_tts_voice=_env("GEMINI_TTS_VOICE", "Kore"),
            gemini_tts_style=_env("GEMINI_TTS_STYLE", ""),
            tts_provider=_env("TTS_PROVIDER", "elevenlabs").lower(),
            tts_fallback=_parse_providers(_env("TTS_FALLBACK", "elevenlabs")),
            tts_cache_dir=_env("TTS_CACHE_DIR", str(BACKEND_DIR / ".tts_cache")),
            app_key=_env("APP_KEY"),
            debug=_env("DEBUG", "false").lower() in {"1", "true", "yes", "on"},
            max_image_bytes=int(_env("MAX_IMAGE_BYTES", str(10 * 1024 * 1024))),
            max_audio_bytes=int(_env("MAX_AUDIO_BYTES", str(25 * 1024 * 1024))),
            min_field_confidence=float(_env("MIN_FIELD_CONFIDENCE", "0.75")),
        )


def _env(name: str, default: str | None = None) -> str | None:
    """Return a stripped env var, treating an empty value (``KEY=``) as unset."""
    value = os.getenv(name)
    if value is None or not value.strip():
        return default
    return value.strip()


def _parse_providers(value: str | None) -> tuple[str, ...]:
    """'azure, gemini' -> ('azure', 'gemini'); empty or 'none' -> ()."""
    names = [name.strip().lower() for name in (value or "").split(",")]
    return tuple(name for name in names if name and name != "none")
