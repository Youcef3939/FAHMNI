"""Every curated procedure has a source; those not taken from the company say so aloud."""

import json
from pathlib import Path

DATA = Path(__file__).resolve().parents[1] / "app" / "data" / "procedures.json"
# PLACEHOLDER Derja: a native speaker must review it.
CAVEAT = "هاذا موش من مصدر رسمي، ثبّت مع الشركة."
ENTRIES = json.loads(DATA.read_text(encoding="utf-8"))


def test_every_procedure_has_a_source():
    assert len(ENTRIES) == 5
    for entry in ENTRIES:
        assert entry["source"]["url"].startswith("https://")
        assert entry["source"]["title"] and entry["source"]["reviewed_at"]


def test_only_steg_comes_from_the_company_itself():
    assert [e["issuer_aliases"][0] for e in ENTRIES if e["official"]] == ["steg"]


def test_unofficial_procedures_say_so_when_spoken():
    for entry in ENTRIES:
        assert entry["spoken_derja"].endswith(CAVEAT) is not entry["official"]
