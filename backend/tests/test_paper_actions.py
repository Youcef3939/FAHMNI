"""What the paper itself says to do, for a sender without a sourced procedure."""

import logging
from pathlib import Path
from xml.etree import ElementTree

import pytest

from app.derja import OVERDUE_NOTICE
from app.knowledge import ProcedureKnowledgeBase
from app.models import DocumentFields
from app.orchestrator import AnalysisOrchestrator
from app.paper_actions import NOT_OFFICIAL, grounded_actions, paper_sentence
from app.paper_types import CONTRACT_NOTICE, LETTER_NOTICE, MEDICAL_MESSAGE


# The fake fourth demo paper (demo/make_papers.py).
CAISSE = """SPECIMEN - DOCUMENT FICTIF - DEMONSTRATION
Caisse d'assurance maladie
(exemple fictif)
Avis de cotisation
Reference : TEST-0001
Montant a payer : 120,000 TND
Date limite de paiement : 15/01/2027
Paiement au guichet ou en ligne.
En cas de retard, une majoration sera appliquée."""
QUOTES = [
    "Paiement au guichet ou en ligne.",
    "En cas de retard, une majoration sera appliquée.",
]
SENTENCE = (
    "الورقة تقول: تنجّم تخلّص في الشبّاك ولا على الإنترنت. وإذا تأخّرت، يزيدو في المبلغ. "
    "هاذا من الورقة، موش من مصدر رسمي."
)
KEY = "هاذي ورقة من التأمين من Caisse d'assurance maladie. المبلغ 120 دينار. آخر أجل 15 جانفي 2027."


class Vision:
    def __init__(self, text: str, **fields) -> None:
        self.text = text
        self.fields = {
            "doc_type": "insurance_notice",
            "issuer": "Caisse d'assurance maladie",
            "amount": "120,000 TND",
            "deadline": "15/01/2027",
            "confidence": 0.95,
            "readable": True,
            **fields,
        }

    async def read(self, image, content_type):
        return self.text

    async def classify(self, text):
        return DocumentFields(**self.fields)


async def analyze(settings, speech, vision, *, save=False):
    orchestrator = AnalysisOrchestrator(settings, vision, speech, ProcedureKnowledgeBase())
    result = await orchestrator.analyze(
        b"x", "image/jpeg", consent_to_process=True, consent_to_save=save
    )
    return orchestrator, result


@pytest.mark.asyncio
async def test_a_paper_that_states_what_to_do_is_read_out(settings, fake_speech, caplog):
    caplog.set_level(logging.DEBUG)
    vision = Vision(CAISSE, stated_actions=QUOTES)
    orchestrator, result = await analyze(settings, fake_speech, vision, save=True)

    assert result.message == f"{KEY} {SENTENCE}"
    assert result.outcome == "read_only"
    assert result.steps == [SENTENCE] and result.steps_from_paper is True
    assert result.sources == []
    # Nothing of the paper's wording is kept, returned or logged.
    exposed = result.model_dump_json() + caplog.text + repr(orchestrator.archive._papers)
    for quote in ("guichet", "majoration", "TEST-0001"):
        assert quote not in exposed


@pytest.mark.asyncio
async def test_a_paper_that_states_nothing_says_to_contact_the_sender(settings, fake_speech):
    _, result = await analyze(settings, fake_speech, Vision(CAISSE, stated_actions=[]))

    assert result.message == f"{KEY} {LETTER_NOTICE}"
    assert result.steps == [] and result.steps_from_paper is False


@pytest.mark.asyncio
async def test_an_action_that_is_not_on_the_paper_is_dropped(settings, fake_speech):
    invented = [
        "Paiement à la banque ou au bureau de poste.",
        "En cas de retard de paiement, coupure du service.",
    ]
    _, result = await analyze(settings, fake_speech, Vision(CAISSE, stated_actions=invented))
    assert result.message == f"{KEY} {LETTER_NOTICE}" and result.steps == []

    mixed = Vision(CAISSE, stated_actions=[QUOTES[0], *invented])
    _, result = await analyze(settings, fake_speech, mixed)
    assert "الشبّاك" in result.message
    assert "البنك" not in result.message and "البوسطة" not in result.message
    assert "يقصّو" not in result.message and "يزيدو" not in result.message


@pytest.mark.asyncio
@pytest.mark.parametrize("issuer", ["STEG", "SONEDE", "Topnet", "Tunisie Telecom", "Ooredoo"])
async def test_a_sender_with_a_sourced_procedure_is_unchanged(settings, fake_speech, issuer):
    for doc_type in ("other_bill", "administrative_letter"):
        fields = {"doc_type": doc_type, "issuer": issuer}
        _, without = await analyze(settings, fake_speech, Vision(CAISSE, **fields))
        _, with_quotes = await analyze(
            settings, fake_speech, Vision(CAISSE, stated_actions=QUOTES, **fields)
        )
        assert with_quotes.message == without.message
        assert with_quotes.steps == without.steps
        assert with_quotes.steps_from_paper is False


@pytest.mark.asyncio
async def test_other_bill_and_unknown_type_use_the_paper_too(settings, fake_speech):
    for doc_type in ("other_bill", "unknown"):
        vision = Vision(CAISSE, doc_type=doc_type, stated_actions=QUOTES)
        _, result = await analyze(settings, fake_speech, vision)
        assert result.message.endswith(SENTENCE) and result.steps == [SENTENCE]


@pytest.mark.asyncio
async def test_no_paper_actions_when_overdue_doubtful_incomplete_or_a_contract(
    settings, fake_speech
):
    overdue = CAISSE.replace("15/01/2027", "15/01/2026")
    vision = Vision(overdue, deadline="15/01/2026", stated_actions=QUOTES)
    _, result = await analyze(settings, fake_speech, vision)
    assert result.message.endswith(OVERDUE_NOTICE) and result.steps == []

    for fields, closing in (
        ({"doc_type": "unknown", "confidence": 0.4}, LETTER_NOTICE),
        ({"doc_type": "contract_or_lease"}, CONTRACT_NOTICE),
    ):
        vision = Vision(CAISSE, stated_actions=QUOTES, **fields)
        _, result = await analyze(settings, fake_speech, vision)
        assert result.message.endswith(closing) and result.steps == []


@pytest.mark.asyncio
async def test_a_medical_paper_stays_refused(settings, fake_speech):
    vision = Vision(CAISSE, doc_type="medical", stated_actions=QUOTES)
    _, result = await analyze(settings, fake_speech, vision)
    assert result.message == MEDICAL_MESSAGE
    assert result.fields is None and result.steps == []


@pytest.mark.parametrize(
    "line",
    [
        "Aucun paiement au guichet.",
        "Le paiement en ligne n'est pas possible.",
        "Pour toute réclamation sur votre paiement, adressez-vous au guichet.",
        "Consultez votre dossier en ligne.",  # nothing about paying
        "Facture internet",
        "Amende : 60 DT",  # a fine to pay is not a penalty for being late
        "Majoration : 0,000 DT",
    ],
)
def test_a_line_that_does_not_state_an_action_gives_nothing(line):
    assert paper_sentence([line], line) is None


def test_the_words_decide_what_is_said():
    text = "Modes de paiement :\nBureau de poste ou virement bancaire\n" \
        "A défaut de paiement, coupure du service."
    quotes = text.splitlines()[1:]
    assert grounded_actions(quotes, text) == {"post", "bank", "cut"}

    arabic = "طريقة الدفع: في الشباك أو على الخط\nفي صورة التأخير تضاف خطية"
    assert grounded_actions(arabic.splitlines(), arabic) == {"counter", "online", "penalty"}


def test_a_late_clause_that_wraps_onto_two_lines_is_read():
    text = "En cas de retard de paiement,\nune majoration sera appliquée."
    for quotes in ([text], [text.splitlines()[1]]):
        assert grounded_actions(quotes, text) == {"penalty"}


def test_the_app_recognises_the_pay_sentence_by_its_first_words():
    xml = Path(__file__).parents[2] / "android/app/src/main/res/values/strings.xml"
    prefix = ElementTree.parse(xml).find("string[@name='paper_says_pay']").text
    assert SENTENCE.startswith(prefix)


def test_nothing_read_from_the_paper_is_spoken():
    line = "Paiement en ligne sur www.example.test ou au 71 123 456, 999 DT au guichet."
    sentence = paper_sentence([line], line)
    assert sentence is not None and sentence.endswith(NOT_OFFICIAL)
    assert not any(ch.isascii() and ch.isalnum() for ch in sentence)


def test_the_model_may_send_anything_for_the_quotes():
    fields = dict(doc_type="unknown", confidence=1, readable=True)
    assert DocumentFields(**fields, stated_actions=None).stated_actions == []
    assert DocumentFields(**fields, stated_actions="pay").stated_actions == []
    assert DocumentFields(**fields, stated_actions=["a", 3, None]).stated_actions == ["a"]
