# FAHMNI

**FAHMNI** is a Tunisian Derja voice assistant app designed for blind and low-vision users. Point your phone at an official paper (such as a STEG utility bill or payment receipt) and hear what it is, how much you owe, when it is due, and what to do next.

---

## How It Works

1. **On-device capture & masking (`android/`)** — The Android app captures a photo of the document, masks sensitive regions on-device, and sends the masked JPEG to the backend.
2. **Document analysis (`POST /analyze`)** — The FastAPI backend strips EXIF/GPS metadata, reads and validates the document using Google Gemini, and generates a clear explanation in Tunisian Derja.
3. **Voice synthesis (`POST /tts`)** — The Android app sends the returned message (and checklist items) to `/tts` to synthesize natural speech (`audio/wav`, 24 kHz 16-bit mono).

> Speech synthesis is decoupled from document analysis, so a TTS failure never affects `/analyze`.

---

## Project Structure

```text
FAHMNI/
├── android/    # Android Studio client (Kotlin, on-device masking, TTS playback)
├── backend/    # FastAPI backend (document analysis, TTS, intent, session store)
└── LICENSE
```

---

## Quick Start

### Prerequisites

- **Backend:** Python 3.10+
- **Android:** Android Studio with JDK 17+ and Android SDK 37
- **API Keys:** Google Gemini (`GEMINI_API_KEY`), Groq (`GROQ_API_KEY`), and at least one TTS provider (ElevenLabs, Azure Speech, or Gemini TTS)

### 1. Run the Backend

```powershell
cd backend
python -m venv .venv
.\.venv\Scripts\Activate.ps1
pip install -r requirements-dev.txt
Copy-Item .env.example .env
```

Edit `backend/.env` (git-ignored) and fill in `APP_KEY` and your provider keys, then start the server:

```powershell
uvicorn app.main:app --host 127.0.0.1 --port 8000 --no-access-log
```

#### Environment Variables

| Variable | Description |
|---|---|
| `APP_KEY` | Shared secret sent by the app as `X-App-Key`. Required on all endpoints except `/health`. |
| `GEMINI_API_KEY` | Google Gemini API key for document reading and explanation. |
| `GROQ_API_KEY` | Groq API key for voice command transcription (`/intent` via Whisper). |
| `TTS_PROVIDER` | Primary TTS provider: `elevenlabs` (default), `azure`, or `gemini`. |
| `TTS_FALLBACK` | Comma-separated fallback TTS providers (default: `elevenlabs`), tried in order after one retry. |
| `ELEVENLABS_API_KEY`, `ELEVENLABS_VOICE_ID`, `ELEVENLABS_MODEL` | ElevenLabs TTS configuration. |
| `AZURE_SPEECH_KEY`, `AZURE_SPEECH_REGION` | Microsoft Azure Speech configuration. |
| `GEMINI_TTS_MODEL`, `GEMINI_TTS_VOICE`, `GEMINI_TTS_STYLE` | Google Gemini TTS configuration. |
| `DEBUG` | Set to `true` to enable `/docs`, `/redoc`, and `/openapi.json` (off by default). |

> Never commit credentials. `.env` and `.env.*` are git-ignored; use `.env.example` as a template.

### 2. Run the Android App

In `android/local.properties` (git-ignored), configure your backend URL and key:

```properties
BACKEND_URL=https://your-backend-host
APP_KEY=the-same-value-as-backend-APP_KEY
```

> **Security note:** Never commit `local.properties` or a real key. `APP_KEY` is packaged into the APK and can be extracted, so it is only a development gate—not a production authentication secret. Always use HTTPS for `BACKEND_URL`.

The Android client omits the optional TTS `provider` field, so the backend's `TTS_PROVIDER` and `TTS_FALLBACK` settings control the voice service.

---

## Backend API

All endpoints except `GET /health` require the `X-App-Key: <APP_KEY>` header (`401` otherwise).  
Errors return JSON: `{"detail": "...", "reason": "<short_code>"}`.  
All responses include `Cache-Control: no-store`.

| Endpoint | Method | Purpose |
|---|---|---|
| `/health` | `GET` | Health check returning `{"status": "ok"}`. No key required. |
| `/analyze` | `POST` | Accepts raw JPEG/PNG/WebP body + `X-Consent-To-Process: true`. Reads, validates, and explains in Derja. Saves only if `X-Consent-To-Save: true` is present. |
| `/tts` | `POST` | Accepts `{"text": "...", "provider": "elevenlabs"\|"azure"\|"gemini" (optional)}` (max 400 chars). Returns WAV audio (`audio/wav`, 24 kHz 16-bit mono, 500 ms leading silence; digits and symbols spoken as Arabic words). |
| `/intent` | `POST` | Accepts raw audio body + `X-Consent-To-Process: true`. Returns transcript and matched intent via Groq Whisper. |
| `/papers` | `GET` | Search papers saved with consent during the current session. |
| `/papers/{paper_id}` | `DELETE` | Delete a saved paper from the current session. |

### `/analyze` Outcomes

| `outcome` | Meaning | `fields` |
|---|---|---|
| `answered` | Supported paper: a STEG bill (spoken facts, extra explanation, checklist, official source) or a payment receipt (`doc_type`: `payment_receipt`, says it is already paid and to keep it; `fields.date` holds the printed date and `deadline` is `null`). | Filled |
| `read_only` | Paper was read and validated, but official steps are only available for STEG. The message still states type, issuer, amount, and deadline. | Filled |
| `retake` | Photo is not trustworthy enough. `reason` is one of: `too_dark`, `blurry`, `cut_off`, `numbers_not_clear`, `not_a_paper`. (`cut_off` means printed text lines are truncated at the edge or issuer/amount/date is missing; blank paper past the frame or nearby papers are not a reason.) | `null` |

**Validation guarantees:**
- Amounts and deadlines are only accepted if they literally appear in the OCR text (with digits and separators normalized).
- The first sentence of `message` (type, issuer, amount, deadline) is constructed in code from validated fields.
- The model only writes the extra explanation, and any model output containing a URL, email address, or phone number is discarded.

> The bundled STEG utility-bill procedure is based on the official payment instructions linked in the JSON record and was reviewed on 2026-12-11. Recheck the page before using it with real users.

---

## Consent, Privacy & Limits

### User Consent

The Android app must display its consent prompt before the first scan and only then send `X-Consent-To-Process: true`:

> To read your paper, your masked photo is sent to **Google Gemini**. The sentence read aloud to you is sent to the speech provider configured on the server (**ElevenLabs**, **Microsoft Azure**, or **Google Gemini**; a configured fallback may also receive the sentence). The Android app does not upload voice recordings. The backend does not save the photo; offline papers can be saved encrypted on your device if you choose.

If a client later uses `/intent`, it must disclose that voice recordings are sent to Groq Whisper.

### Privacy & Operational Limits

- **Metadata stripping:** Photos are decoded and re-encoded as a fresh JPEG before any provider sees them, removing EXIF/GPS metadata. Undecodable files are rejected with `400`.
- **In-memory processing:** Image and audio bodies are streamed into bounded memory buffers and never written to disk. Logs record step names, status, latency, request IDs, provider names, and character counts only—never document or speech text.
- **TTS cache:** `/tts` caches audio on disk (`backend/.tts_cache`, git-ignored, max 500 files) under a hash of provider, voice, model, and text. Treat this folder as personal data.
- **Session store:** Saved papers use an in-memory, cookie-session-isolated demo store (max 100 papers/session, 1-hour TTL, 500 sessions). Cleared on restart; stores no images or raw OCR.
- **Rate limits & timeouts:** 30 requests/minute per IP, 3 concurrent `/analyze` requests (`429`), 25 s deadline for `/analyze`, and 10 s for `/tts` (`504`). Behind a reverse proxy, forward the real client IP (e.g. `uvicorn --proxy-headers`) so clients do not share a single rate-limit bucket.
- **Prototype notice:** Use sample documents with free-tier AI services, and do not expose this prototype without TLS.

---

## Testing

### Backend

```powershell
cd backend
python -m pytest
```

### Android

```powershell
cd android
.\gradlew.bat testDebugUnitTest
```

---

## License

See [LICENSE](LICENSE) for details.
