import json
import re
from pathlib import Path

from .models import ProcedureMatch


class ProcedureKnowledgeBase:
    def __init__(self, path: Path | None = None) -> None:
        self.path = path or Path(__file__).parent / "data" / "procedures.json"
        self._entries = json.loads(self.path.read_text(encoding="utf-8"))

    def find(self, doc_type: str, issuer: str | None) -> ProcedureMatch | None:
        normalized_type = doc_type.strip().casefold().replace(" ", "_")
        normalized_issuer = (issuer or "").casefold()
        if not normalized_issuer:
            return None
        for entry in self._entries:
            if entry["doc_type"] != normalized_type:
                continue
            # Whole-word match so "steg" does not match inside an unrelated name.
            if not any(
                re.search(rf"(?<!\w){re.escape(alias.casefold())}(?!\w)", normalized_issuer)
                for alias in entry["issuer_aliases"]
            ):
                continue
            return ProcedureMatch.model_validate(
                {
                    "steps": entry["steps"],
                    "source": entry["source"],
                    "verified": entry["verified"],
                    "bill_label_derja": entry.get("bill_label_derja"),
                    "spoken_derja": entry.get("spoken_derja"),
                }
            )
        return None
