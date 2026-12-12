"""Audio-only pronunciation overrides for /tts: Arabic vowel marks for sentences and words that the
speech providers read badly (for example the letter ج in Derja words).

Only the text sent to the speech provider changes. The text shown on screen and the message returned
by /analyze never go through this module. Everything in data/pronunciation.json is PLACEHOLDER
wording: a native Derja speaker must check the vowel marks before release.
"""

import json
import re
from pathlib import Path

DEFAULT_PATH = Path(__file__).parent / "data" / "pronunciation.json"
# Arabic vowel marks (fathatan ... sukun, and the dagger alif). Part of a word, never a boundary.
_MARKS = "ً-ٰٟ"


class PronunciationOverrides:
    def __init__(self, path: Path | None = None) -> None:
        data = json.loads((path or DEFAULT_PATH).read_text(encoding="utf-8"))
        sentences = data.get("sentences", [])
        words = data.get("words", {})
        for entry in sentences:
            text, audio = entry.get("text"), entry.get("audio")
            if not (isinstance(text, str) and isinstance(audio, str) and text and audio):
                raise ValueError("Every pronunciation sentence needs a text and an audio string.")
            if text in audio:  # the override would not be stable when applied twice
                raise ValueError("A pronunciation audio text must not contain its own written text.")
        for plain, marked in words.items():
            if not (isinstance(plain, str) and isinstance(marked, str) and plain and marked) or plain == marked:
                raise ValueError("Every pronunciation word needs a different, non-empty replacement.")
        # Longest sentence first, so a sentence that contains another one wins.
        self._sentences = sorted(
            ((e["text"], e["audio"]) for e in sentences), key=lambda pair: len(pair[0]), reverse=True
        )
        # Whole word: not touching another letter, digit or vowel mark. Longest word first.
        edge = rf"[\w{_MARKS}]"
        self._words = [
            (re.compile(rf"(?<!{edge}){re.escape(plain)}(?!{edge})"), marked)
            for plain, marked in sorted(words.items(), key=lambda pair: len(pair[0]), reverse=True)
        ]

    def apply(self, text: str) -> str:
        """The text as it should be pronounced: sentence overrides first, then word replacements.

        Run it BEFORE the digit-to-words step. Text without a match comes back unchanged, and applying
        it to its own output changes nothing more.
        """
        for written, audio in self._sentences:
            text = text.replace(written, audio)
        for pattern, marked in self._words:
            text = pattern.sub(lambda _match, marked=marked: marked, text)
        return text
