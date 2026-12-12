"""The paper-type table and the code rules that overrule the model. All Derja is placeholder."""

import logging

import pytest

from app.ask import answer_question
from app.derja import build_unknown_sentence, ASK_FALLBACK, OVERDUE_NOTICE
from app.knowledge import ProcedureKnowledgeBase
from app.main import create_app
from app.models import AskRequest, DocumentFields
from app.orchestrator import AnalysisOrchestrator
from app.paper_types import (
    GENERIC_BILL_STEPS,
    IDENTITY_MESSAGE,
    LETTER_NOTICE,
    MEDICAL_MESSAGE,
    PAPER_TYPES,
    UNKNOWN_EMPTY,
    UNKNOWN_INTRO,
    has_paid_stamp,
    has_payment_proof,
    paper_type,
    resolve_type,
)
from app.providers import CLASSIFY_SCHEMA


EXPECTED = {
    "electricity_gas_bill": "full",
    "water_bill": "full",
    "telecom_internet_bill": "full",
    "sanitation_bill": "full",
    "other_bill": "full",
    "payment_receipt": "full",
    "tax_notice": "read_only",
    "social_security_letter": "read_only",
    "bank_notice": "read_only",
    "insurance_notice": "read_only",
    "court_notice": "read_only",
    "municipal_notice": "read_only",
    "traffic_fine": "read_only",
    "school_university_letter": "read_only",
    "contract_or_lease": "read_only",
    "administrative_letter": "read_only",
    "medical": "refuse",
    "identity_document": "refuse",
    "unknown": "read_only",
}

SONEDE_BILL_WITH_SLIP = "\n".join(
    [
        "SONEDE",
        "Facture d'eau",
        "Montant à payer: 32,150 DT",
        "Date limite de paiement: 18/12/2026",
        "-------- Bulletin de versement --------",
        "Reçu de paiement",
        "وصل خلاص",
        "Montant: 32,150 DT",
    ]
)
STEG_BILL_WITH_CCP = "\n".join(
    [
        "STEG",
        "Facture electricite et gaz",
        "Net à payer 84,320 DT avant le 20/12/2026",
        "Avis CCP - وصل",
        "Reçu à conserver. 84,320",
    ]
)
RECEIPT = "\n".join(
    ["SONEDE", "Reçu d'encaissement N 4058974", "Payé le 07/12/2026", "Montant: 32,150 DT"]
)


def model_says(fake_vision, ocr: str, **values):
    async def classify(text: str) -> DocumentFields:
        return DocumentFields(**{"confidence": 0.95, "readable": True, **values})

    fake_vision.ocr_text = ocr
    fake_vision.classify = classify


@pytest.fixture
def real(settings, fake_vision, fake_speech) -> AnalysisOrchestrator:
    return AnalysisOrchestrator(settings, fake_vision, fake_speech, ProcedureKnowledgeBase())


async def run(orchestrator, *, save: bool = False):
    return await orchestrator.analyze(
        b"sample-image", "image/jpeg", consent_to_process=True, consent_to_save=save
    )


# ---- the table ----------------------------------------------------------------------


def test_the_table_has_exactly_the_listed_types_and_modes():
    assert {row.id: row.mode for row in PAPER_TYPES.values()} == EXPECTED
    assert CLASSIFY_SCHEMA["properties"]["doc_type"]["enum"] == list(EXPECTED)


def test_every_row_has_a_label_and_guidance_without_numbers():
    for row in PAPER_TYPES.values():
        assert row.label_derja and row.guidance
        assert not any(ch.isdigit() for ch in row.label_derja + row.guidance)
        assert set(row.required) <= {"amount", "deadline", "date"}


def test_an_unlisted_type_is_unknown():
    assert paper_type("love_letter").id == "unknown"
    assert paper_type(" Water Bill ").id == "water_bill"
    assert paper_type("identity-document").id == "identity_document"


# ---- issuer override and proof of payment --------------------------------------------


@pytest.mark.parametrize(
    ("issuer", "expected"),
    [
        ("STEG", "electricity_gas_bill"),
        ("SONEDE", "water_bill"),
        ("ONAS", "sanitation_bill"),
        ("Topnet", "telecom_internet_bill"),
        ("Tunisie Telecom", "telecom_internet_bill"),
        ("Ooredoo", "telecom_internet_bill"),
        ("Orange", "telecom_internet_bill"),
    ],
)
def test_the_issuer_overrides_the_model(issuer, expected):
    for picked in ("other_bill", "water_bill", "administrative_letter", "unknown", "payment_receipt"):
        assert resolve_type(paper_type(picked), issuer, "Facture. A payer.").id == expected


def test_the_issuer_never_overrides_a_refused_type_or_a_proven_receipt():
    assert resolve_type(paper_type("identity_document"), "STEG", "").id == "identity_document"
    assert resolve_type(paper_type("medical"), "SONEDE", "").id == "medical"
    assert resolve_type(paper_type("payment_receipt"), "SONEDE", RECEIPT).id == "payment_receipt"


@pytest.mark.parametrize(
    "text",
    [
        RECEIPT,
        "PAYÉ",
        "Montant à payer 10 DT\n*** PAYÉ ***",
        "Montant a payer 84.320 DT Date limite 20/12/2026 PAYE / PAID",  # stamp read mid-line
        "المبلغ المطلوب 10 د\nمدفوع",
        "وصل خلاص\nالمبلغ 10 د\nتاريخ الخلاص 01/12/2026",
        "Quittance. Montant 10 DT.",
        "Date de paiement: 01/12/2026. Montant 10 DT. Reste à payer: 0,000",
    ],
)
def test_proof_of_payment(text):
    assert has_payment_proof(text)


@pytest.mark.parametrize(
    "text",
    [
        SONEDE_BILL_WITH_SLIP,
        STEG_BILL_WITH_CCP,
        "Facture 10 DT. Bulletin CCP. وصل خلاص",  # a slip, even with no due wording
        "Montant à payer 10 DT. Si vous avez déjà payé, ignorez cet avis.",
        "Si vous avez deja paye, ignorez cet avis.",
        "Facture non payée. Montant 10 DT.",
        "المبلغ غير مدفوع",
        "Montant à payer 10 DT\nPayé le: ........",
        "آخر أجل 20/12/2026\nوصل خلاص",
        "Facture 10 DT",
        "",
    ],
)
def test_no_proof_of_payment(text):
    assert not has_payment_proof(text)


# ---- the bugs -----------------------------------------------------------------------


@pytest.mark.asyncio
async def test_sonede_bill_with_a_payment_slip_is_not_a_receipt(real, fake_vision):
    model_says(
        fake_vision, SONEDE_BILL_WITH_SLIP, doc_type="payment_receipt", issuer="SONEDE",
        amount="32,150 DT", deadline="18/12/2026",
    )
    result = await run(real)

    assert (result.outcome, result.doc_type, result.type_label) == (
        "answered", "water_bill", "فاتورة ماء"
    )
    assert result.fields.doc_type == "utility_bill"
    assert (result.fields.deadline, result.fields.date) == ("2026-12-18", None)
    assert result.message.startswith("هاذي فاتورة ماء من الصوناد.")
    assert "الخلاص تمّ" not in result.message and result.steps


@pytest.mark.asyncio
async def test_a_wrong_receipt_without_a_deadline_is_read_not_retaken(real, fake_vision):
    # The model looked for a receipt's fields: a date, no deadline.
    model_says(
        fake_vision, SONEDE_BILL_WITH_SLIP, doc_type="payment_receipt", issuer="SONEDE",
        amount="32,150 DT", date="18/12/2026",
    )
    result = await run(real)

    assert (result.outcome, result.retake, result.doc_type) == ("read_only", False, "water_bill")
    assert result.message == f"هاذي فاتورة ماء من الصوناد. المبلغ 32 دينار و 150 مليم. {LETTER_NOTICE}"
    assert result.fields.deadline is None and result.steps == []


@pytest.mark.asyncio
async def test_steg_bill_with_a_ccp_slip_is_an_electricity_bill(real, fake_vision):
    model_says(
        fake_vision, STEG_BILL_WITH_CCP, doc_type="payment_receipt", issuer="STEG",
        amount="84,320 DT", deadline="20/12/2026",
    )
    result = await run(real)

    assert (result.outcome, result.doc_type) == ("answered", "electricity_gas_bill")
    assert result.message.startswith("هاذي فاتورة ضو من الستاغ.")
    assert result.fields.deadline == "2026-12-20"


@pytest.mark.asyncio
async def test_a_real_receipt_stays_a_receipt(real, fake_vision):
    model_says(
        fake_vision, RECEIPT, doc_type="payment_receipt", issuer="SONEDE",
        amount="32,150 DT", date="07/12/2026",
    )
    result = await run(real)

    assert (result.outcome, result.doc_type, result.type_label) == (
        "answered", "payment_receipt", "وصل خلاص"
    )
    assert result.message.startswith("هاذا وصل خلاص من الصوناد.")
    assert result.fields.date == "2026-12-07" and result.steps == []


# ---- one case per mode --------------------------------------------------------------


@pytest.mark.asyncio
async def test_full_mode_bill_without_a_procedure_gets_the_fixed_guidance(real, fake_vision):
    model_says(
        fake_vision, "ONAS. 10 DT. 20/12/2026", doc_type="other_bill", issuer="ONAS",
        amount="10 DT", deadline="20/12/2026",
    )
    result = await run(real)

    assert (result.outcome, result.doc_type) == ("read_only", "sanitation_bill")
    assert result.message.endswith(GENERIC_BILL_STEPS)


@pytest.mark.asyncio
@pytest.mark.parametrize(
    "doc_type", [name for name, mode in EXPECTED.items() if mode == "read_only" and name != "unknown"]
)
async def test_read_only_mode_says_the_label_the_facts_and_the_table_sentence(
    real, fake_vision, doc_type
):
    model_says(
        fake_vision, "Montant 100 DT avant le 20/12/2026", doc_type=doc_type,
        amount="100 DT", deadline="20/12/2026",
    )
    result = await run(real)
    row = PAPER_TYPES[doc_type]

    assert (result.outcome, result.doc_type, result.type_label) == ("read_only", doc_type, row.label_derja)
    assert result.message == (
        f"هاذي {row.label_derja}. المبلغ 100 دينار. آخر أجل 20 ديسمبر 2026. {row.guidance}"
    )
    assert result.steps == [] and result.sources == []


@pytest.mark.asyncio
@pytest.mark.parametrize(
    ("doc_type", "message"),
    [("medical", MEDICAL_MESSAGE), ("identity_document", IDENTITY_MESSAGE)],
)
async def test_refuse_mode_explains_and_stores_nothing(
    real, fake_vision, caplog, doc_type, message
):
    caplog.set_level(logging.DEBUG)
    model_says(
        fake_vision, "CARTE D'IDENTITE NATIONALE 09876543 Ali Ben Salah 01/01/2030",
        doc_type=doc_type, issuer="Ali Ben Salah", amount="09876543", deadline="01/01/2030",
        confidence=0.2, readable=False, quality_issue="blurry",
    )
    result = await run(real, save=True)

    assert (result.outcome, result.retake, result.message) == ("read_only", False, message)
    assert result.doc_type == doc_type
    assert result.fields is None and result.paper_id is None
    assert real.archive.search("local-test") == []
    exposed = result.model_dump_json() + caplog.text + repr(real.archive._papers)
    for secret in ("09876543", "Ali Ben Salah", "2030"):
        assert secret not in exposed


@pytest.mark.asyncio
@pytest.mark.parametrize("doc_type", ["medical", "identity_document"])
async def test_ask_never_sends_a_refused_paper_to_the_model(doc_type):
    request = AskRequest(question="شنوة فيها؟", fields={"type": doc_type}, steps=[])
    response = await answer_question(object(), request, 1)  # any provider call would fail
    assert response.answer == ASK_FALLBACK


# ---- unknown and low-confidence types -----------------------------------------------

UNKNOWN_TEXT = "Association Amal. Cotisation 45 DT avant le 30/12/2026."


@pytest.mark.asyncio
async def test_an_unknown_paper_gives_what_was_read_and_to_contact_the_sender(real, fake_vision):
    model_says(
        fake_vision, UNKNOWN_TEXT, doc_type="unknown", issuer="Association Amal",
        amount="45 DT", deadline="30/12/2026", action="Pay at the office.",
    )
    result = await run(real, save=True)

    assert (result.outcome, result.retake, result.doc_type) == ("read_only", False, "unknown")
    assert result.message == (
        f"{UNKNOWN_INTRO} من Association Amal. المبلغ 45 دينار. آخر أجل 30 ديسمبر 2026. "
        f"{LETTER_NOTICE}"
    )
    assert result.fields.doc_type == "other" and result.fields.action is None
    assert result.steps == [] and result.checklist == [] and result.sources == []
    assert result.paper_id is not None


@pytest.mark.asyncio
async def test_an_unknown_paper_with_nothing_to_read_is_not_a_retake_loop(real, fake_vision):
    model_says(fake_vision, "Bonjour", doc_type="unknown", confidence=0.1)
    for _ in range(3):
        result = await run(real)
        assert result.message == f"{UNKNOWN_EMPTY} {LETTER_NOTICE}"
        assert result.retake is False


@pytest.mark.asyncio
async def test_an_unknown_paper_past_its_date_says_so(real, fake_vision):
    model_says(fake_vision, "Avant le 01/12/2026", doc_type="unknown", deadline="01/12/2026")
    result = await run(real)
    assert result.message.endswith(OVERDUE_NOTICE)


@pytest.mark.asyncio
async def test_a_low_confidence_type_is_unknown_and_drops_values_not_on_the_paper(real, fake_vision):
    model_says(
        fake_vision, UNKNOWN_TEXT, doc_type="court_notice", confidence=0.4,
        amount="999 DT", deadline="30/12/2026",
    )
    result = await run(real)

    assert (result.outcome, result.retake, result.doc_type) == ("read_only", False, "unknown")
    assert result.fields.amount is None and result.fields.deadline == "2026-12-30"
    assert "999" not in result.message and "محكمة" not in result.message


@pytest.mark.asyncio
@pytest.mark.parametrize(
    ("values", "reason"),
    [
        ({"readable": False}, "blurry"),
        ({"confidence": 0.4, "quality_issue": "too_dark"}, "too_dark"),
        ({"quality_issue": "not_a_paper"}, "not_a_paper"),
    ],
)
async def test_a_poor_photo_is_still_a_retake(real, fake_vision, values, reason):
    model_says(fake_vision, "x", doc_type="unknown", **values)
    result = await run(real)
    assert (result.outcome, result.reason, result.doc_type) == ("retake", reason, None)


# ---- the API ------------------------------------------------------------------------


def test_analyze_adds_doc_type_and_type_label_and_never_logs_them(
    settings, fake_vision, fake_speech, caplog
):
    from fastapi.testclient import TestClient

    from .conftest import AUTH, FakeKnowledge, make_png

    app = create_app(settings, vision=fake_vision, speech=fake_speech, knowledge=FakeKnowledge())
    headers = {**AUTH, "Content-Type": "image/png", "X-Consent-To-Process": "true"}
    with caplog.at_level(logging.DEBUG), TestClient(app) as client:
        body = client.post("/analyze", content=make_png(), headers=headers).json()

    assert body["doc_type"] == "electricity_gas_bill"
    assert body["type_label"] == "فاتورة ضو"
    assert body["fields"]["doc_type"] == "utility_bill"  # the app's existing value
    for private in ("electricity_gas_bill", "فاتورة ضو", "42.500", "STEG"):
        assert private not in caplog.text


@pytest.mark.parametrize(
    "text",
    [
        "Montant a payer 84.320 DT Date limite 20/12/2026 PAYE / PAID",
        "Facture STEG\nMontant à payer : 84,320 DT\n*** PAYÉ ***",
        "Facture\nPayé le 01/12/2026",
    ],
)
def test_a_stamped_bill_is_a_receipt_whatever_the_model_picked(text):
    for picked in ("electricity_gas_bill", "other_bill", "water_bill"):
        assert resolve_type(paper_type(picked), "STEG", text).id == "payment_receipt"


@pytest.mark.parametrize(
    "text",
    [
        "Montant à payer 10 DT. Si vous avez déjà payé, ignorez cet avis.",
        "Montant à payer 10 DT\nPayé : 0,000",
        "Montant à payer 10 DT\nPAYE : 0,000",
        "Payé\nReste à payer : 10,000 DT",
        "Montant à payer 10 DT\nPayé le: ........",
        "Facture STEG. Reçu. Bulletin de versement. Montant à payer 10 DT",
    ],
)
def test_an_unpaid_bill_stays_a_bill(text):
    assert not has_paid_stamp(text)
    assert resolve_type(paper_type("electricity_gas_bill"), "STEG", text).id == "electricity_gas_bill"


def test_an_unknown_paper_with_nothing_read_does_not_announce_information():
    empty = DocumentFields(doc_type="other", confidence=1, readable=True)
    assert build_unknown_sentence(empty) == UNKNOWN_EMPTY
    assert build_unknown_sentence(empty.model_copy(update={"amount": "10 DT"})).startswith(UNKNOWN_INTRO)
