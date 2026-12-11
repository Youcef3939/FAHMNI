from dataclasses import dataclass
import os


@dataclass(frozen=True)
class Settings:
    gemini_api_key: str | None = None
    gemini_model: str = "gemini-2.0-flash"
    groq_api_key: str | None = None
    groq_model: str = "whisper-large-v3-turbo"
    azure_speech_key: str | None = None
    azure_speech_region: str | None = None
    azure_speech_voice: str = "ar-TN-ReemNeural"
    max_image_bytes: int = 10 * 1024 * 1024
    max_audio_bytes: int = 25 * 1024 * 1024
    min_field_confidence: float = 0.75

    def __post_init__(self) -> None:
        if not 0 <= self.min_field_confidence <= 1:
            raise ValueError("MIN_FIELD_CONFIDENCE must be between 0 and 1")
        if self.max_image_bytes <= 0 or self.max_audio_bytes <= 0:
            raise ValueError("Upload size limits must be positive")

    @classmethod
    def from_env(cls) -> "Settings":
        return cls(
            gemini_api_key=os.getenv("GEMINI_API_KEY"),
            gemini_model=os.getenv("GEMINI_MODEL", "gemini-2.0-flash"),
            groq_api_key=os.getenv("GROQ_API_KEY"),
            groq_model=os.getenv("GROQ_WHISPER_MODEL", "whisper-large-v3-turbo"),
            azure_speech_key=os.getenv("AZURE_SPEECH_KEY"),
            azure_speech_region=os.getenv("AZURE_SPEECH_REGION"),
            azure_speech_voice=os.getenv("AZURE_SPEECH_VOICE", "ar-TN-ReemNeural"),
            max_image_bytes=int(os.getenv("MAX_IMAGE_BYTES", str(10 * 1024 * 1024))),
            max_audio_bytes=int(os.getenv("MAX_AUDIO_BYTES", str(25 * 1024 * 1024))),
            min_field_confidence=float(os.getenv("MIN_FIELD_CONFIDENCE", "0.75")),
        )
