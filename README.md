# FAHMNI

Derja voice app that lets blind and low-vision Tunisians scan an official paper and hear what it is, how much they owe, when it's due, and what to do next.

## Backend MVP

The FastAPI backend lives in `backend/`. It provides:

- `POST /analyze` — accepts a raw JPEG/PNG/WebP request body and `X-Consent-To-Process: true`; reads, classifies, verifies against a procedure source, applies a confidence gate, explains in Derja, and saves only when `X-Consent-To-Save: true`.
- `POST /intent` — accepts raw audio bytes and `X-Consent-To-Process: true`, transcribes with Groq Whisper, and matches one of the supported intents.
- `GET /papers` and `DELETE /papers/{paper_id}` — search or delete papers explicitly saved during the current process.
- `GET /health` — health check.

### Run locally

```powershell
cd backend
python -m venv .venv
.\.venv\Scripts\Activate.ps1
pip install -r requirements.txt
Copy-Item .env.example .env
# Set provider keys in your shell or load them from .env using your preferred local tool.
uvicorn app.main:app --host 127.0.0.1 --port 8000 --no-access-log
```

Set `GEMINI_API_KEY` and `GROQ_API_KEY` to enable document processing and speech recognition. Set `AZURE_SPEECH_KEY` and `AZURE_SPEECH_REGION` to return synthesized audio; without Azure, the API still returns the Derja text. Never commit credentials. The bundled STEG utility-bill procedure is based on the official payment instructions linked in the JSON record and was reviewed on 2026-12-11. Recheck the page before using it with real users; only verified entries can pass the confidence gate.

The image and audio endpoints stream raw request bodies into bounded memory buffers rather than multipart temporary files. Uploaded images and recordings are sent only after explicit request consent and are never written to disk. Extracted fields and a recap are retained only after save consent. Save/find is an in-memory, cookie-session-isolated demo implementation; it is cleared when the server restarts and does not store images or raw OCR. Logs contain step names, status, latency, request IDs, and error types only. Use sample documents with free-tier AI services, and do not expose this prototype to untrusted networks.

### Test

```powershell
cd backend
python -m pytest
```
