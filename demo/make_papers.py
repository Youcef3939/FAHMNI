"""Draws the four FAKE demo papers into demo/papers/ (not committed). Plain sheets: no logo, no colours,
no real layout. Every name and number is made up. Print them, or show them full screen.

    python demo/make_papers.py
"""
from datetime import date, timedelta
from pathlib import Path

from PIL import Image, ImageDraw, ImageFont

OUT = Path(__file__).parent / "papers"
SIZE = (1240, 1754)  # A4 at 150 dpi
# Deadlines ahead of the demo day, so that the reminder is offered.
DUE = date(2026, 12, 13) + timedelta(days=15)

PAPERS = {
    # The CIN, card and RIB are fake: they show the masking on the phone.
    "1_steg.png": [
        "STEG", "Facture d'electricite", "", "Client : Personne Exemple",
        "CIN : 01234567", "RIB : 12 345 6789012345678 90", "Telephone : 71 234 567", "",
        "Reference : SPEC-000111", "Montant a payer : 45,200 DT", f"Date limite de paiement : {DUE:%d/%m/%Y}",
    ],
    "2_sonede.png": [
        "SONEDE", "Facture d'eau", "", "Client : Personne Exemple", "", "Reference : SPEC-000222",
        "Montant a payer : 28,750 DT", f"Date limite de paiement : {DUE + timedelta(days=2):%d/%m/%Y}",
    ],
    "3_topnet.png": [
        "TOPNET", "Facture internet", "", "Client : Personne Exemple", "", "Reference : SPEC-000333",
        "Montant a payer : 39,900 DT", f"Date limite de paiement : {DUE + timedelta(days=4):%d/%m/%Y}",
    ],
    # A sender with no sourced procedure: the app says what the paper itself states.
    "4_caisse_maladie.png": [
        "Caisse d'assurance maladie", "(exemple fictif)", "", "Avis de cotisation", "Assure : Personne Exemple",
        "Reference : TEST-0001", "Montant a payer : 120,000 TND", "Date limite de paiement : 15/01/2027", "",
        "Paiement au guichet ou en ligne.",
        "En cas de retard, une majoration sera appliquee.",
    ],
}
BANNERS = {"4_caisse_maladie.png": "SPECIMEN - DOCUMENT FICTIF - DEMONSTRATION"}


def font(size: int, bold: bool = False) -> ImageFont.FreeTypeFont:
    return ImageFont.truetype("arialbd.ttf" if bold else "arial.ttf", size)


def draw(lines: list[str], banner: str = "SPECIMEN - FAUX DOCUMENT - DEMONSTRATION") -> Image.Image:
    page = Image.new("RGB", SIZE, "white")
    pen = ImageDraw.Draw(page)
    pen.text((90, 70), banner, font=font(40, bold=True), fill="black")
    pen.line((90, 140, SIZE[0] - 90, 140), fill="black", width=3)
    top = 220
    for i, line in enumerate(lines):
        pen.text((90, top), line, font=font(72 if i == 0 else 46, bold=i == 0), fill="black")
        top += 120 if i == 0 else 92
    pen.text((90, SIZE[1] - 140), "Donnees fictives. Aucune valeur.", font=font(40), fill="black")
    return page


if __name__ == "__main__":
    OUT.mkdir(exist_ok=True)
    for name, lines in PAPERS.items():
        draw(lines, **({"banner": BANNERS[name]} if name in BANNERS else {})).save(OUT / name)
        print(OUT / name)
