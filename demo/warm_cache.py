"""Pre-generates the speech for the demo, so it comes from the backend's disk cache on demo day.

Run it on the morning of the demo, with the backend running (the text says how many days are left, and the
cache is keyed on the exact text):

    .venv\\Scripts\\python demo\\warm_cache.py            (spends ElevenLabs characters, once)
    .venv\\Scripts\\python demo\\warm_cache.py --dry-run  (only counts them)

A line that was not spoken by ElevenLabs is reported as NOT WARM. Run it again: cached lines are free.
"""
import argparse
import re
import sys
from pathlib import Path
from xml.etree import ElementTree

import httpx

ROOT = Path(__file__).resolve().parent.parent
STRINGS = ROOT / "android/app/src/main/res/values/strings.xml"
MAX_CHUNK_CHARS = 400  # as in MainActivity
PAPER_ACTIONS = "4_caisse_maladie.png"
# Sentences the app says through /tts that do not depend on a paper.
FIXED = [
    "intro_capture", "intro_papers", "intro_detail", "keep_question", "keep_done", "reminder_set",
    "where_steg", "where_sonede", "where_topnet",
]


def env(name: str) -> str:
    for line in (ROOT / "backend/.env").read_text(encoding="utf-8").splitlines():
        if line.strip().startswith(name + "="):
            return line.split("=", 1)[1].strip().strip("\"'")
    sys.exit(f"{name} is not set in backend/.env")


def chunks(message: str) -> list[str]:
    """The same pieces the app sends to /tts."""
    text = message.strip()
    if len(text) <= MAX_CHUNK_CHARS:
        return [text] if text else []
    result, current = [], ""
    for sentence in filter(None, (s.strip() for s in re.split(r"(?<=[.!?؟…])\s+|\n+", text))):
        rest = sentence
        while len(rest) > MAX_CHUNK_CHARS:
            if current:
                result.append(current)
                current = ""
            cut = rest.rfind(" ", 0, MAX_CHUNK_CHARS + 1)
            cut = cut if cut > 0 else MAX_CHUNK_CHARS
            result.append(rest[:cut].strip())
            rest = rest[cut:].strip()
        if current and len(current) + 1 + len(rest) > MAX_CHUNK_CHARS:
            result.append(current)
            current = ""
        current = f"{current} {rest}".strip()
    return result + ([current] if current else [])


def android_strings() -> dict[str, str]:
    root = ElementTree.parse(STRINGS).getroot()
    return {e.get("name"): (e.text or "").replace("\\'", "'").replace('\\"', '"') for e in root.findall("string")}


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--url", default="http://127.0.0.1:8000")
    parser.add_argument("--dry-run", action="store_true")
    args = parser.parse_args()
    sys.stdout.reconfigure(encoding="utf-8")
    client = httpx.Client(base_url=args.url, headers={"X-App-Key": env("APP_KEY")}, timeout=60)

    lines: list[tuple[str, str]] = []
    papers = sorted((ROOT / "demo/papers").glob("*.png"))
    if len(papers) != 4:
        sys.exit("Run first: python demo/make_papers.py")
    for paper in papers:
        response = client.post(
            "/analyze", content=paper.read_bytes(),
            headers={"Content-Type": "image/png", "X-Consent-To-Process": "true", "X-Consent-To-Save": "false"},
        )
        response.raise_for_status()
        answer = response.json()
        fields = answer.get("fields") or {}
        print(f"{paper.name}: {answer['outcome']} amount={fields.get('amount')} deadline={fields.get('deadline')}")
        # Paper 4 has no sourced procedure: it is read_only, with what the paper itself says.
        if paper.name == PAPER_ACTIONS:
            if not answer.get("steps_from_paper"):
                sys.exit(f"{paper.name} did not get the paper's actions: check the paper or try again.")
            # What the app says when asked where to pay.
            lines += [(f"{paper.name} where", piece) for step in answer["steps"] for piece in chunks(step)]
        elif answer["outcome"] != "answered":
            sys.exit(f"{paper.name} was not answered: check the paper or try again.")
        lines += [(paper.name, piece) for piece in chunks(answer["message"])]
    strings = android_strings()
    lines += [(name, piece) for name in FIXED for piece in chunks(strings[name])]

    print(f"{len(lines)} lines, {sum(len(t) for _, t in lines)} characters")
    if args.dry_run:
        return
    cold = 0
    for name, text in lines:
        response = client.post("/tts", json={"text": text})
        provider = response.headers.get("x-tts-provider") if response.status_code == 200 else None
        warm = provider == "elevenlabs"
        cold += not warm
        print(f"  {'warm    ' if warm else 'NOT WARM'} {name}: provider={provider} "
              f"cache={response.headers.get('x-tts-cache')} http={response.status_code}")
    sys.exit(f"{cold} line(s) not warm." if cold else 0)


if __name__ == "__main__":
    main()
