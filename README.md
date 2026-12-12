# FAHMNI

Derja voice app that lets blind and low-vision Tunisians scan an official paper and hear what it is, how much they owe, when it's due, and what to do next.

## Backend MVP

The FastAPI backend lives in `backend/`.

**Every endpoint except `GET /health` requires the header `X-App-Key: <APP_KEY>`** (401 otherwise). Errors are JSON: `{"detail": "...", "reason": "<short_code>"}`. All responses carry `Cache-Control: no-store`.

| Endpoint | Purpose |
|---|---|
| `GET /health` | `{"status": "ok"}`. No key needed. |
| `POST /analyze` | Raw JPEG/PNG/WebP body + `X-Consent-To-Process: true`. Reads, validates, explains in Derja. Saves only with `X-Consent-To-Save: true`. |
| `POST /tts` | `{"text": "...", "provider": "elevenlabs"\|"azure"\|"gemini" (optional)}` → WAV audio (`audio/wav`, 24 kHz 16-bit mono, 500 ms of leading silence; digits and symbols are spoken as Arabic words). Max 400 characters. |
| `POST /intent` | Raw audio body + `X-Consent-To-Process: true` → transcript and matched intent (Groq Whisper). |
| `GET /papers`, `DELETE /papers/{paper_id}` | Search or delete papers saved with consent during the current session. |

`/analyze` no longer returns audio. The app takes `message` (and each `checklist` item) and sends it to `/tts`. A speech failure therefore never affects `/analyze`.

### `/analyze` outcomes

| `outcome` | Meaning | `fields` |
|---|---|---|
| `answered` | Supported paper: a STEG bill (spoken facts, extra explanation, checklist, official source) or a payment receipt (`doc_type` `payment_receipt`: says it is already paid and to keep it; `fields.date` holds the printed date and `deadline` is `null`). | filled |
| `read_only` | Paper was read and validated but we only have official steps for STEG. The message still says type, issuer, amount and deadline. | filled |
| `retake` | Not trustworthy enough. `reason` is one of `too_dark`, `blurry`, `cut_off`, `numbers_not_clear`, `not_a_paper`. `cut_off` means printed text lines are truncated at the photo edge or the issuer, amount or date is missing; blank paper past the frame or other papers nearby are not a reason. | `null` |

The amount and deadline are only accepted if they literally appear in the OCR text (digits and separators normalized). The first sentence of `message` (type, issuer, amount, deadline) is built in code from the validated fields; the model only writes the extra explanation, and any model text containing a URL, an email address or a phone number is discarded.

### Run locally

```powershell
cd backend
python -m venv .venv
.\.venv\Scripts\Activate.ps1
pip install -r requirements-dev.txt
Copy-Item .env.example .env
# Fill in APP_KEY and the provider keys in .env (it is loaded automatically and git-ignored).
uvicorn app.main:app --host 127.0.0.1 --port 8000 --no-access-log
```

- `APP_KEY`: shared secret the app sends as `X-App-Key`. Without it every endpoint except `/health` answers 401.
- `GEMINI_API_KEY` and `GROQ_API_KEY`: document reading and voice commands.
- `TTS_PROVIDER` (`elevenlabs` default, `azure`, or `gemini`), `TTS_FALLBACK` (comma-separated, default `elevenlabs`: tried in order after one retry when the provider is busy, unavailable or returns no audio) and the keys: `ELEVENLABS_API_KEY`/`ELEVENLABS_VOICE_ID`/`ELEVENLABS_MODEL`, `AZURE_SPEECH_KEY`/`AZURE_SPEECH_REGION`, or `GEMINI_TTS_MODEL`/`GEMINI_TTS_VOICE`/`GEMINI_TTS_STYLE`.
- `DEBUG=true` enables `/docs`, `/redoc` and `/openapi.json` (off by default).

Never commit credentials: `.env` and `.env.*` are ignored, `.env.example` is the template. The bundled STEG utility-bill procedure is based on the official payment instructions linked in the JSON record and was reviewed on 2026-12-11. Recheck the page before using it with real users.

### Consent text

The app must show this before the first scan and only then send `X-Consent-To-Process: true`. Name every speech provider the server can use: `TTS_PROVIDER` and the ones in `TTS_FALLBACK` (default: ElevenLabs), because a fallback sends the text to the next provider.

> To read your paper, your photo is sent to **Google Gemini**. When you speak a command, your voice recording is sent to **Groq** to turn it into text. The sentence read aloud to you is sent to **ElevenLabs** (or **Microsoft Azure** / **Google Gemini**, depending on the server setting) to create the voice. Nothing is saved unless you choose to save the paper.

### Privacy and limits

- Photos are decoded and re-encoded as a fresh JPEG before any provider sees them, which removes EXIF/GPS metadata. Undecodable files are rejected with 400.
- Image and audio bodies are streamed into bounded memory buffers and never written to disk. Logs contain step names, status, latency, request IDs, provider names and character counts only, never text.
- `/tts` caches audio on disk (`backend/.tts_cache`, git-ignored, at most 500 files) under a hash of provider, voice, model and text. The audio contains whatever was spoken, so treat that folder as personal data.
- Saved papers are an in-memory, cookie-session-isolated demo store: at most 100 papers per session, 1 hour TTL, 500 sessions. It is cleared on restart and stores no images or raw OCR.
- Limits: 30 requests per minute per IP, 3 concurrent `/analyze` requests (429), 25 s deadline for `/analyze` and 10 s for `/tts` (504). Behind a reverse proxy, make sure the proxy's real client IP reaches the app (for example uvicorn `--proxy-headers`), otherwise all clients share one rate-limit bucket.
- Use sample documents with free-tier AI services, and do not expose this prototype without TLS.

### Test

```powershell
cd backend
python -m pytest
```
