import logging
from datetime import date, datetime, timezone

import pytest

from app.config import Settings
from app.derja import (
    GENERIC_BILL_STEPS,
    ISSUER_NAMES,
    LETTER_NOTICE,
    MEDICAL_MESSAGE,
    OVERDUE_NOTICE,
    UNSUPPORTED_MESSAGE,
)
from app.issuers import resolve_issuer
from app.knowledge import ProcedureKnowledgeBase
from app.models import AskRequest, DocumentFields, Explanation
from app.orchestrator import AnalysisOrchestrator, is_overdue, today_in_tunis
from app.pronunciation import PronunciationOverrides
from app.providers import ProviderError

from .conftest import FakeKnowledge


KEY_SENTENCE = "هاذي فاتورة من الستاغ. المبلغ 42 دينار و 500 مليم. آخر أجل 20 ديسمبر 2026."


async def run(orchestrator, *, save: bool = False):
    return await orchestrator.analyze(
        b"sample-image",
        "image/jpeg",
        consent_to_process=True,
        consent_to_save=save,
    )


def test_bundled_steg_procedure_has_reviewed_official_source():
    match = ProcedureKnowledgeBase().find("utility_bill", "STEG")
    assert match is not None
    assert match.verified is True
    assert match.source.url.startswith("https://www.steg.com.tn/")
    assert match.source.reviewed_at is not None


def test_issuer_alias_must_match_a_whole_word():
    knowledge = ProcedureKnowledgeBase()
    assert knowledge.find("utility_bill", "Société STEG Tunisie") is not None
    assert knowledge.find("utility_bill", "MOSTEGA Pay") is None


@pytest.mark.asyncio
async def test_analyze_returns_grounded_answer_and_saves_only_with_consent(
    orchestrator, fake_vision
):
    result = await run(orchestrator, save=True)

    assert result.retake is False
    assert result.outcome == "answered"
    assert result.fields.amount == "42.500 TND"
    assert result.fields.deadline == "2026-12-20"
    assert result.sources[0].title == "Test procedure"
    assert result.paper_id is not None
    assert fake_vision.explain_calls == 1
    assert len(orchestrator.archive.search("local-test", "STEG")) == 1


# ---- item 4: the spoken sentence is built in code ---------------------------------


@pytest.mark.asyncio
async def test_key_sentence_is_built_in_code_and_model_only_adds_extra(orchestrator):
    result = await run(orchestrator)
    assert result.message == f"{KEY_SENTENCE} ادفع الفاتورة في شبّاك STEG."
    assert result.checklist == ["تثبت من المبلغ وتاريخ الخلاص."]


@pytest.mark.asyncio
async def test_message_fits_the_tts_limit_even_with_a_long_explanation(
    orchestrator, fake_vision
):
    fake_vision.explanation = Explanation(
        message="جملة قصيرة. " + "كلام طويل برشا " * 60,
        checklist=["x" * 500, "خطوة صحيحة."],
    )
    result = await run(orchestrator)
    assert len(result.message) <= orchestrator.settings.tts_max_chars
    assert result.message.startswith(KEY_SENTENCE)
    assert result.checklist == ["خطوة صحيحة."]


@pytest.mark.parametrize(
    "bad_message",
    [
        "زور موقع https://steg-pay.example.com باش تخلص.",
        "ادفع على www.steg-pay.tn",
        "ابعث الورقة لـ help@steg-pay.com",
        "اتصل بـ 71 123 456 توا.",
        "اتصل على +216 71 123 456.",
        "اتصل على ٧١١٢٣٤٥٦.",
    ],
)
@pytest.mark.asyncio
async def test_explanation_with_url_email_or_phone_is_rejected(
    orchestrator, fake_vision, bad_message
):
    fake_vision.explanation = Explanation(message=bad_message, checklist=["خطوة."])
    result = await run(orchestrator)
    # The unsafe model text is dropped; the facts built in code are still spoken.
    assert result.outcome == "answered"
    assert result.message == KEY_SENTENCE
    assert result.checklist == []


@pytest.mark.asyncio
async def test_unsafe_checklist_item_rejects_the_whole_explanation(orchestrator, fake_vision):
    fake_vision.explanation = Explanation(
        message="ادفع الفاتورة.", checklist=["كلّم 98 765 432"]
    )
    result = await run(orchestrator)
    assert result.message == KEY_SENTENCE
    assert result.checklist == []


@pytest.mark.asyncio
async def test_dates_and_amounts_in_the_explanation_are_not_mistaken_for_phones(
    orchestrator, fake_vision
):
    fake_vision.explanation = Explanation(
        message="ادفع قبل 20/12/2026 أو 2026-12-20.", checklist=["خلّص 42.500 دينار."]
    )
    result = await run(orchestrator)
    assert result.message.endswith("ادفع قبل 20/12/2026 أو 2026-12-20.")


@pytest.mark.asyncio
async def test_explanation_failure_still_speaks_the_key_facts(orchestrator, fake_vision):
    async def broken(fields, steps):
        raise ProviderError("down", "provider_busy")

    fake_vision.explain = broken
    result = await run(orchestrator)
    assert result.outcome == "answered"
    assert result.message == KEY_SENTENCE


# ---- item 4: numbers must literally appear in the OCR text -------------------------


@pytest.mark.asyncio
async def test_amount_missing_from_ocr_text_requests_retake(orchestrator, fake_vision):
    fake_vision.ocr_text = "STEG facture electricite. Montant a payer: 99,000 DT. Date limite: 20/12/2026."
    result = await run(orchestrator, save=True)
    assert result.outcome == "retake"
    assert result.reason == "numbers_not_clear"
    assert result.fields is None
    assert result.confidence == 0
    assert result.paper_id is None
    assert fake_vision.explain_calls == 0
    assert orchestrator.archive.search("local-test") == []


@pytest.mark.asyncio
async def test_deadline_missing_from_ocr_text_requests_retake(orchestrator, fake_vision):
    fake_vision.ocr_text = "STEG facture electricite. Montant a payer: 42,500 DT. Date limite: 21/12/2026."
    result = await run(orchestrator)
    assert result.outcome == "retake"
    assert result.reason == "numbers_not_clear"
    assert result.fields is None


@pytest.mark.asyncio
async def test_a_year_or_date_in_the_ocr_is_not_accepted_as_the_amount(
    orchestrator, fake_vision
):
    fake_vision.ocr_text = "STEG facture. Total: 20/12/2026 et 42 jours. Date limite: 20/12/2026."
    result = await run(orchestrator)
    assert result.reason == "numbers_not_clear"


@pytest.mark.parametrize(
    "ocr_text",
    [
        "STEG Montant: 42,500 DT  Date limite: 20/12/2026",
        "STEG Montant: ٤٢٫٥٠٠ د.ت  آخر أجل: ٢٠/١٢/٢٠٢٦",
        "STEG Montant : 42.500 TND\nDate limite : 20 décembre 2026",
        "STEG المبلغ 42.5 دينار  آخر أجل 20 ديسمبر 2026",
        "STEG Total 42,5 DT .. Echéance 20-12-2026",
    ],
)
@pytest.mark.asyncio
async def test_cross_check_normalizes_digits_separators_and_date_formats(
    orchestrator, fake_vision, ocr_text
):
    fake_vision.ocr_text = ocr_text
    result = await run(orchestrator)
    assert result.outcome == "answered", result.reason


@pytest.mark.asyncio
async def test_model_numbers_and_loose_dates_are_normalized(orchestrator, fake_vision):
    async def loose(text: str) -> DocumentFields:
        return DocumentFields.model_validate(
            {
                "doc_type": "utility_bill",
                "issuer": " STEG ",
                "amount": 42.5,  # a bare number instead of a string
                "deadline": "20/12/2026",
                "action": None,
                "confidence": "0.9",
                "readable": True,
            }
        )

    fake_vision.classify = loose
    result = await run(orchestrator)
    assert result.outcome == "answered"
    assert result.fields.amount == "42.500 TND"
    assert result.fields.deadline == "2026-12-20"
    assert result.fields.issuer == "STEG"


# ---- retake reasons and read_only (items 5 and 7) ---------------------------------


@pytest.mark.asyncio
async def test_unverified_procedure_is_read_only_with_the_facts(
    settings, fake_vision, fake_speech
):
    orchestrator = AnalysisOrchestrator(
        settings, fake_vision, fake_speech, FakeKnowledge(verified=False)
    )
    result = await run(orchestrator)

    assert result.outcome == "read_only"
    assert result.retake is False
    assert result.reason is None
    assert result.message == f"{KEY_SENTENCE} {GENERIC_BILL_STEPS}"
    assert result.fields.amount == "42.500 TND"
    assert result.sources == []
    assert result.checklist == []
    assert fake_vision.explain_calls == 0


@pytest.mark.asyncio
async def test_other_issuer_is_read_only_not_silently_unsupported(
    orchestrator, fake_vision
):
    async def sonede(text: str) -> DocumentFields:
        fields = await type(fake_vision).classify(fake_vision, text)
        return fields.model_copy(update={"issuer": "SONEDE"})

    fake_vision.classify = sonede
    result = await run(orchestrator)
    assert result.outcome == "read_only"
    assert result.message.startswith("هاذي فاتورة من الصوناد.")
    assert result.message.endswith(GENERIC_BILL_STEPS)
    assert result.fields.issuer == "SONEDE"


@pytest.mark.asyncio
async def test_low_field_confidence_requests_retake_without_fields(orchestrator, fake_vision):
    async def low_confidence(text: str) -> DocumentFields:
        fields = await type(fake_vision).classify(fake_vision, text)
        return fields.model_copy(update={"confidence": 0.4})

    fake_vision.classify = low_confidence
    result = await run(orchestrator)

    assert result.retake is True
    assert result.reason == "blurry"
    assert result.fields is None
    assert fake_vision.explain_calls == 0
    assert result.paper_id is None


@pytest.mark.asyncio
async def test_unreadable_document_uses_the_models_quality_hint(orchestrator, fake_vision):
    async def unreadable(text: str) -> DocumentFields:
        fields = await type(fake_vision).classify(fake_vision, text)
        return fields.model_copy(update={"readable": False, "quality_issue": "too_dark"})

    fake_vision.classify = unreadable
    result = await run(orchestrator)
    assert result.outcome == "retake"
    assert result.reason == "too_dark"
    assert result.fields is None
    assert fake_vision.explain_calls == 0


@pytest.mark.asyncio
async def test_missing_required_field_requests_retake(orchestrator, fake_vision):
    async def no_deadline(text: str) -> DocumentFields:
        fields = await type(fake_vision).classify(fake_vision, text)
        return fields.model_copy(update={"deadline": None})

    fake_vision.classify = no_deadline
    result = await run(orchestrator)
    assert result.outcome == "retake"
    assert result.reason == "cut_off"
    assert result.fields is None


@pytest.mark.asyncio
async def test_empty_or_blocked_reading_is_a_retake_not_an_error(orchestrator, fake_vision):
    fake_vision.ocr_text = "   "
    result = await run(orchestrator)
    assert result.outcome == "retake"
    assert result.reason == "not_a_paper"

    async def blocked(image, content_type):
        raise ProviderError("blocked", "no_content")

    fake_vision.read = blocked
    result = await run(orchestrator)
    assert result.outcome == "retake"
    assert result.reason == "not_a_paper"


@pytest.mark.asyncio
async def test_processing_requires_explicit_consent(orchestrator):
    with pytest.raises(ValueError, match="consent"):
        await orchestrator.analyze(
            b"sample-image",
            "image/jpeg",
            consent_to_process=False,
            consent_to_save=False,
        )


@pytest.mark.asyncio
async def test_analysis_is_not_saved_without_save_consent(orchestrator):
    result = await run(orchestrator)
    assert result.retake is False
    assert result.paper_id is None
    assert orchestrator.archive.search("local-test") == []


@pytest.mark.asyncio
async def test_invalid_image_is_rejected(orchestrator):
    with pytest.raises(ValueError, match="JPEG"):
        await orchestrator.analyze(
            b"sample-image",
            "text/plain",
            consent_to_process=True,
            consent_to_save=False,
        )


@pytest.mark.asyncio
async def test_provider_failure_logs_no_document_content(
    settings, fake_speech, caplog
):
    class BrokenVision:
        async def read(self, image: bytes, content_type: str) -> str:
            raise ProviderError("private OCR text must never appear in logs")

    orchestrator = AnalysisOrchestrator(
        settings,
        BrokenVision(),
        fake_speech,
        FakeKnowledge(),
    )

    with pytest.raises(ProviderError):
        await run(orchestrator)

    assert "private OCR text" not in caplog.text
    assert '"step": "read"' in caplog.text
    assert '"status": "error"' in caplog.text


RECEIPT_OCR = (
    "Tunisie Telecom. RECU D'ENCAISSEMENT N 4058974. Recu en date du 07/08/2024 "
    "un montant egal a 42.570. Paiement integral facture."
)
RECEIPT_MESSAGE = (
    "هاذا وصل خلاص من تونس تيليكوم. المبلغ 42 دينار و 570 مليم. "
    "التاريخ 7 أوت 2024. الخلاص تمّ من قبل. خلّي الوصل عندك."
)


def as_receipt(fake_vision, **changes):
    async def classify(text: str) -> DocumentFields:
        values = dict(
            doc_type="payment_receipt", issuer="Tunisie Telecom", amount="42.570",
            deadline=None, date="07/08/2024", action=None, confidence=1.0, readable=True,
        )
        values.update(changes)
        return DocumentFields(**values)

    fake_vision.ocr_text = RECEIPT_OCR
    fake_vision.classify = classify


@pytest.mark.asyncio
async def test_payment_receipt_says_what_it_is_paid_and_to_keep_it(orchestrator, fake_vision):
    as_receipt(fake_vision)
    result = await run(orchestrator)
    assert result.outcome == "answered"
    assert result.retake is False and result.reason is None
    assert result.message == RECEIPT_MESSAGE
    assert result.fields.doc_type == "payment_receipt"
    assert result.fields.amount == "42.570 TND"
    assert result.fields.date == "2024-08-07"
    assert result.fields.deadline is None
    assert result.checklist == [] and result.sources == []
    assert fake_vision.explain_calls == 0  # nothing to do, so no model-written extra


@pytest.mark.asyncio
async def test_receipt_without_a_date_or_with_an_unprinted_date_is_a_retake(
    orchestrator, fake_vision
):
    as_receipt(fake_vision, date=None)
    result = await run(orchestrator)
    assert (result.outcome, result.reason, result.fields) == ("retake", "cut_off", None)

    as_receipt(fake_vision, date="09/08/2024")
    result = await run(orchestrator)
    assert (result.outcome, result.reason, result.fields) == ("retake", "numbers_not_clear", None)


@pytest.mark.asyncio
async def test_cut_off_hint_is_ignored_when_the_key_fields_are_complete(
    orchestrator, fake_vision
):
    # Blank paper running past the frame or a neighbouring paper must not cause a retake.
    async def complete_but_hinted(text: str) -> DocumentFields:
        fields = await type(fake_vision).classify(fake_vision, text)
        return fields.model_copy(update={"quality_issue": "cut_off"})

    fake_vision.classify = complete_but_hinted
    result = await run(orchestrator)
    assert result.outcome == "answered"
    assert result.retake is False
    assert result.fields is not None


# ---- medical and unsupported papers ------------------------------------------------
# The Derja wording is a placeholder that a native speaker still has to check.

MEDICAL_OCR = "Laboratoire. Glycemie a jeun: 1,42 g/L. Creatinine: 9 mg/L. Patient: Ali Ben Salah."


def as_paper(fake_vision, ocr: str, **changes):
    async def classify(text: str) -> DocumentFields:
        values = dict(doc_type="other", confidence=0.9, readable=True)
        values.update(changes)
        return DocumentFields(**values)

    fake_vision.ocr_text = ocr
    fake_vision.classify = classify


def assert_fixed_read_only(result, message):
    assert result.outcome == "read_only"
    assert result.retake is False and result.reason is None
    assert result.message == message
    assert result.fields is None
    assert result.checklist == [] and result.sources == []
    assert result.paper_id is None


@pytest.mark.asyncio
@pytest.mark.parametrize(
    "changes",
    [
        {},
        # Even a confident-looking extraction is dropped, and a poor read never loops.
        {"issuer": "Labo", "amount": "1.42", "deadline": "2026-12-20", "action": "x"},
        {"confidence": 0.1, "readable": False, "quality_issue": "blurry"},
    ],
)
async def test_medical_paper_is_read_only_with_a_fixed_message(
    orchestrator, fake_vision, changes
):
    as_paper(fake_vision, MEDICAL_OCR, doc_type="medical", **changes)
    result = await run(orchestrator, save=True)
    assert_fixed_read_only(result, MEDICAL_MESSAGE)
    assert fake_vision.explain_calls == 0
    assert orchestrator.archive.search("local-test") == []  # nothing saved, even with consent


@pytest.mark.asyncio
async def test_medical_values_never_reach_the_response_logs_or_archive(
    orchestrator, fake_vision, caplog
):
    caplog.set_level("DEBUG")
    as_paper(fake_vision, MEDICAL_OCR, doc_type="medical", issuer="Labo", amount="1.42")
    result = await run(orchestrator, save=True)
    exposed = result.model_dump_json() + caplog.text + repr(orchestrator.archive._papers)
    for secret in ("1,42", "1.42", "Creatinine", "Glycemie", "Ali Ben Salah", "Labo"):
        assert secret not in exposed


@pytest.mark.asyncio
async def test_paper_that_is_not_a_bill_or_letter_says_it_is_not_supported(
    orchestrator, fake_vision
):
    as_paper(fake_vision, "Menu du restaurant. Pizza 12 DT.", doc_type="other",
             issuer="Chez Ali", amount="12 DT")
    result = await run(orchestrator, save=True)
    assert_fixed_read_only(result, UNSUPPORTED_MESSAGE)
    assert orchestrator.archive.search("local-test") == []


@pytest.mark.asyncio
async def test_unsupported_paper_is_never_a_retake_loop(orchestrator, fake_vision):
    # Low field confidence is normal for a paper with no bill fields: still no retake.
    as_paper(fake_vision, "Photo de vacances", doc_type="other", confidence=0.2)
    for _ in range(3):
        assert_fixed_read_only(await run(orchestrator), UNSUPPORTED_MESSAGE)


@pytest.mark.asyncio
async def test_poor_photo_of_an_unknown_paper_still_gets_retake_advice(
    orchestrator, fake_vision
):
    as_paper(fake_vision, "texte flou", doc_type="other", readable=False,
             quality_issue="too_dark")
    result = await run(orchestrator)
    assert (result.outcome, result.reason, result.fields) == ("retake", "too_dark", None)


@pytest.mark.asyncio
async def test_supported_papers_are_unchanged(orchestrator, fake_vision):
    assert (await run(orchestrator)).outcome == "answered"
    as_receipt(fake_vision)
    assert (await run(orchestrator)).outcome == "answered"


def test_fixed_messages_contain_no_paper_content_and_fit_the_tts_limit():
    for message in (MEDICAL_MESSAGE, UNSUPPORTED_MESSAGE):
        assert 0 < len(message) <= Settings().tts_max_chars
        assert not any(ch.isdigit() for ch in message)


# ---- issuer detection and generic bill wording -------------------------------------
# The Derja wording is a placeholder that a native speaker still has to check.

SONEDE_OCR = (
    "REPUBLIQUE TUNISIENNE. Ministere de l'Agriculture. SONEDE facture d'eau. "
    "Montant a payer: 42,500 DT. Date limite: 20/12/2026."
)


def with_issuer(fake_vision, issuer, ocr=SONEDE_OCR):
    async def classify(text: str) -> DocumentFields:
        fields = await type(fake_vision).classify(fake_vision, text)
        return fields.model_copy(update={"issuer": issuer})

    fake_vision.ocr_text = ocr
    fake_vision.classify = classify


@pytest.mark.asyncio
@pytest.mark.parametrize(
    "model_issuer",
    ["Ministère de l'Agriculture", "République Tunisienne", "وزارة الفلاحة", "Sonede S.A."],
)
async def test_sonede_bill_with_a_ministry_header_has_issuer_sonede(
    orchestrator, fake_vision, model_issuer
):
    with_issuer(fake_vision, model_issuer)
    result = await run(orchestrator)
    assert result.fields.issuer == "SONEDE"
    assert result.message.startswith("هاذي فاتورة من الصوناد.")


@pytest.mark.asyncio
async def test_unknown_issuer_is_null_and_not_spoken_or_a_retake(orchestrator, fake_vision):
    unnamed = "Ministere de l'Agriculture. Facture. Montant a payer: 42,500 DT. Date limite: 20/12/2026."
    with_issuer(fake_vision, "Ministère de l'Agriculture", ocr=unnamed)
    result = await run(orchestrator, save=True)
    assert result.outcome == "read_only" and result.retake is False
    assert result.fields.issuer is None
    assert result.message.startswith("هاذي فاتورة. المبلغ")
    assert "Ministère" not in result.message
    assert len(orchestrator.archive.search("local-test")) == 1


def test_resolve_issuer_never_guesses():
    assert resolve_issuer(None, SONEDE_OCR) is None  # the model said null: stay null
    assert resolve_issuer("Ministère de l'Eau", "Ministère de l'Eau. Facture.") is None
    # Two known companies on the paper: ambiguous, so null.
    assert resolve_issuer("Ministère", "STEG et SONEDE ensemble") is None
    assert resolve_issuer("Tunisie Télécom S.A.", "") == "Tunisie Telecom"
    assert resolve_issuer("Lycamobile", "") == "Lycamobile"  # unknown company: kept as printed


def test_sonede_and_onas_have_derja_display_names():
    assert ISSUER_NAMES["SONEDE"] == "الصوناد"
    assert ISSUER_NAMES["ONAS"] == "الأونّاس"


@pytest.mark.asyncio
async def test_bill_from_another_issuer_gets_the_generic_steps_only(orchestrator, fake_vision):
    with_issuer(fake_vision, "ONAS")
    result = await run(orchestrator)
    assert result.outcome == "read_only"
    assert result.message == (
        "هاذي فاتورة من الأونّاس. المبلغ 42 دينار و 500 مليم. آخر أجل 20 ديسمبر 2026. "
        + GENERIC_BILL_STEPS
    )
    assert result.checklist == [] and result.sources == []
    assert len(result.message) <= Settings().tts_max_chars
    assert not any(ch.isdigit() for ch in GENERIC_BILL_STEPS)  # no invented number or fee


@pytest.mark.asyncio
async def test_no_message_says_only_steg_is_covered(orchestrator, fake_vision):
    from app.derja import RETAKE_MESSAGES

    messages = [*RETAKE_MESSAGES.values(), MEDICAL_MESSAGE, UNSUPPORTED_MESSAGE, GENERIC_BILL_STEPS]
    for issuer in ("SONEDE", "ONAS", "Topnet", None):
        with_issuer(fake_vision, issuer)
        messages.append((await run(orchestrator)).message)
    for message in messages:
        assert "STEG" not in message and "الستاغ" not in message.replace("هاذي فاتورة من الستاغ", "")
        assert "كان لفواتير" not in message and "الخطوات الرسمية" not in message


# ---- SONEDE knowledge entry ---------------------------------------------------------

SONEDE_SOURCES = {
    "https://idaraty.tn/fr/procedures/paiement-online-facture-eaux-sonede",
    "https://idaraty.tn/fr/procedures/paiement-par-facilite-des-factures-deau",
    "https://idaraty.tn/fr/procedures/degrevement-exceptionnel-des-frais-de-consommation",
    "https://www.tuniscope.com/article/445873/actualites/societe/factures-d-eau-impayees-la-sonede-propose-un-echelonnement-sur-5-mois-241711",
    "https://www.webdo.tn/fr/actualite/national/apres-la-steg-et-les-grandes-surfaces-la-sonede-n-accepte-plus-les-anciens-cheques/219405/",
    "https://managers.tn/2025/07/17/la-sonede-lance-le-paiement-electronique-tpe/",
    "https://managers.tn/?p=90333",
}


def sonede_entry():
    import json

    entries = json.loads(ProcedureKnowledgeBase().path.read_text(encoding="utf-8"))
    return next(e for e in entries if "sonede" in e["issuer_aliases"])


def test_sonede_entry_is_verified_and_matched_by_issuer():
    match = ProcedureKnowledgeBase().find("utility_bill", "SONEDE")
    assert match is not None and match.verified is True
    assert match.source.url in SONEDE_SOURCES
    assert match.source.reviewed_at is not None
    assert ProcedureKnowledgeBase().find("utility_bill", "sonedex") is None
    assert ProcedureKnowledgeBase().find("payment_receipt", "SONEDE") is None
    assert ProcedureKnowledgeBase().find("utility_bill", "STEG").source.url.startswith(
        "https://www.steg.com.tn/"
    )  # the STEG entry is untouched


def test_every_sonede_step_has_its_own_listed_source_url():
    entry = sonede_entry()
    assert len(entry["step_sources"]) == len(entry["steps"])
    assert set(entry["step_sources"]) == SONEDE_SOURCES  # the seven sources, exactly as given
    by_step = dict(zip(entry["steps"], entry["step_sources"]))
    card_terminals = next(u for s, u in by_step.items() if s.startswith("You can pay at a SONEDE"))
    d17_paysmart = next(u for s, u in by_step.items() if s.startswith("D17 and Paysmart"))
    assert d17_paysmart == "https://managers.tn/?p=90333"
    assert card_terminals == "https://managers.tn/2025/07/17/la-sonede-lance-le-paiement-electronique-tpe/"
    assert list(entry["step_sources"]).count(card_terminals) == 1  # district-office step only
    assert entry["source"]["url"] in SONEDE_SOURCES


def test_sonede_steps_cover_the_channels_and_help_options():
    text = " ".join(sonede_entry()["steps"])
    for needle in (
        "district office", "card payment terminals", "Tunisian Post", "portail.sonede.com.tn",
        "contract number", "bank card", "D17", "Paysmart", "instalments", "30% advance",
        "3 to 5 months", "30 November 2026", "subscriber office", "15 days",
    ):
        assert needle in text


def test_sonede_steps_state_no_fees_cut_offs_or_cheque_rules():
    text = " ".join(sonede_entry()["steps"]).casefold()
    for banned in ("fee", "penalt", "late", "cut-off", "cut off", "disconnect", "suspend",
                   "cheque", "check", "interest", "surcharge", "tel", "phone"):
        assert banned not in text


@pytest.mark.asyncio
async def test_sonede_bill_is_answered_with_the_verified_steps_and_source(
    settings, fake_vision, fake_speech
):
    orchestrator = AnalysisOrchestrator(
        settings, fake_vision, fake_speech, ProcedureKnowledgeBase()
    )
    with_issuer(fake_vision, "SONEDE")
    result = await run(orchestrator)

    assert result.outcome == "answered"
    assert result.fields.issuer == "SONEDE"
    assert result.message.startswith("هاذي فاتورة ماء من الصوناد.")
    assert fake_vision.explain_calls == 0  # fixed text only: the model writes nothing
    assert [s.url for s in result.sources] == [sonede_entry()["source"]["url"]]


# PLACEHOLDER WORDING: the SONEDE Derja below must be checked by a native Derja speaker.
SONEDE_SPOKEN = (
    "تنجم تخلّص في وكالة الصوناد، ولا في البوسطة، ولا على الإنترنت. وإذا ما تنجّمش تخلّص الكل، "
    "امشي لوكالة الصوناد واسأل على التقسيط. حافظ على وصل الدفع."
)


def test_sonede_entry_has_the_fixed_derja_fields():
    entry = sonede_entry()
    assert entry["bill_label_derja"] == "فاتورة ماء"
    assert entry["spoken_derja"] == SONEDE_SPOKEN


@pytest.mark.asyncio
async def test_sonede_answer_is_fixed_text_only(settings, fake_vision, fake_speech):
    def make():
        return AnalysisOrchestrator(settings, fake_vision, fake_speech, ProcedureKnowledgeBase())

    with_issuer(fake_vision, "SONEDE")
    first = await run(make())
    second = await run(make())

    key_sentence = "هاذي فاتورة ماء من الصوناد. المبلغ 42 دينار و 500 مليم. آخر أجل 20 ديسمبر 2026."
    assert "فاتورة ماء من الصوناد" in first.message
    assert first.message == f"{key_sentence} {SONEDE_SPOKEN}"  # spoken_derja exactly as written
    assert "حانوت" not in first.message and "شوقي" not in first.message
    assert first.checklist == []
    assert fake_vision.explain_calls == 0  # the model never rephrases it
    assert first.message == second.message  # identical output for the same input
    # The app speaks a message of at most 400 characters as one piece (longer ones are split).
    assert len(first.message) <= Settings().tts_max_chars <= 400


# PLACEHOLDER WORDING: the STEG Derja below must be checked by a native Derja speaker.
STEG_SPOKEN = (
    "تنجم تخلّص في شبابيك الستاغ، بالشيك ولا بالفلوس الحاضرة. وإذا كنت مشترك في الاقتطاع المباشر، "
    "الستاغ تقول إلي الفاتورة تتقصّ بعد عشرة أيام من وقت ما توصلك، كان ما فمّاش اعتراض."
)


@pytest.mark.asyncio
async def test_steg_answer_is_fixed_text_only(settings, fake_vision, fake_speech):
    orchestrator = AnalysisOrchestrator(settings, fake_vision, fake_speech, ProcedureKnowledgeBase())
    result = await run(orchestrator)

    key_sentence = "هاذي فاتورة ضو من الستاغ. المبلغ 42 دينار و 500 مليم. آخر أجل 20 ديسمبر 2026."
    assert result.outcome == "answered" and result.checklist == []
    assert result.message == f"{key_sentence} {STEG_SPOKEN}"
    assert [s.url for s in result.sources] == [
        "https://www.steg.com.tn/fr/page/comment-payer-votre-facture"
    ]
    assert fake_vision.explain_calls == 0  # no model-written Derja
    # Short enough for /tts even after the vowel marks are added.
    assert len(PronunciationOverrides().apply(result.message)) <= Settings().tts_max_chars


def test_steg_fixed_text_names_no_fee_penalty_or_number():
    assert not any(ch.isdigit() for ch in STEG_SPOKEN)
    for banned in ("خصم", "تخفيض", "غرامة", "خطية", "معلوم", "عمولة", "مصاريف", "قطع", "نمرو", "نومرو"):
        assert banned not in STEG_SPOKEN


# ---- overdue deadlines --------------------------------------------------------------


@pytest.mark.parametrize(
    ("deadline", "overdue"),
    [("2026-12-11", True), ("2025-01-31", True), ("2026-12-12", False), ("2026-12-13", False),
     ("fin du mois", False), (None, False)],
)
def test_overdue_means_before_today(deadline, overdue):
    assert is_overdue(deadline) is overdue  # today is pinned to 2026-12-12 in conftest


def test_today_is_the_date_in_tunis_not_in_utc():
    late_utc = datetime(2026, 12, 12, 23, 30, tzinfo=timezone.utc)
    assert today_in_tunis(lambda: late_utc) == date(2026, 12, 13)
    assert today_in_tunis(lambda: late_utc.replace(hour=22)) == date(2026, 12, 12)


def with_deadline(fake_vision, **update):
    """The fake paper carries another deadline, both in the fields and in the OCR text."""
    original = fake_vision.classify

    async def classify(text):
        return (await original(text)).model_copy(update={"deadline": "2026-12-01", **update})

    fake_vision.classify = classify
    fake_vision.ocr_text = "STEG facture. Montant 42,500 DT. Date limite: 01/12/2026."


@pytest.mark.asyncio
@pytest.mark.parametrize(
    ("issuer", "doc_type", "start"),
    [
        ("STEG", "utility_bill", "هاذي فاتورة ضو من الستاغ."),
        ("SONEDE", "utility_bill", "هاذي فاتورة ماء من الصوناد."),
        ("Orange", "utility_bill", "هاذي فاتورة من Orange."),
        (None, "court_document", "هاذي ورقة محكمة."),
    ],
)
async def test_overdue_paper_says_it_passed_and_to_contact_the_issuer(
    settings, fake_vision, fake_speech, issuer, doc_type, start
):
    orchestrator = AnalysisOrchestrator(settings, fake_vision, fake_speech, ProcedureKnowledgeBase())
    with_deadline(fake_vision, issuer=issuer, doc_type=doc_type)
    result = await run(orchestrator)

    assert result.message == (
        f"{start} المبلغ 42 دينار و 500 مليم. آخر أجل 1 ديسمبر 2026. {OVERDUE_NOTICE}"
    )
    assert result.outcome == "read_only" and result.retake is False
    assert result.checklist == [] and result.sources == []
    assert GENERIC_BILL_STEPS not in result.message  # never "pay before the deadline"
    assert fake_vision.explain_calls == 0
    assert len(PronunciationOverrides().apply(result.message)) <= Settings().tts_max_chars


@pytest.mark.asyncio
async def test_an_old_receipt_is_not_overdue(orchestrator, fake_vision):
    with_deadline(fake_vision, doc_type="payment_receipt", deadline=None, date="2026-12-01")
    result = await run(orchestrator)
    assert result.outcome == "answered" and OVERDUE_NOTICE not in result.message




# ---- Topnet, Tunisie Telecom and Ooredoo: channel-only entries ----------------------
# PLACEHOLDER WORDING: all the Derja below must be checked by a native Derja speaker.

TELECOM = {
    # issuer as the classifier names it -> (alias, label, spoken name, spoken_derja, sources)
    "Topnet": (
        "topnet", "فاتورة انترنت", "توبنات",
        "تنجم تخلّص في أي مكتب بوسطة، ولا بتطبيق دي 17، ولا في منصة باي سمارت. "
        "وإذا ما تنجّمش تخلّص، اتّصل بتوبنات على النمرو اللي في الفاتورة. حافظ على وصل الدفع.",
        [
            "https://www.tuniscope.com/article/369220/actualites/tunisie/topnet-s-associe-a-la-poste-tunisienne-pour-enrichir-ses-canaux-de-paiements-digitaux-via-l-application-d17-et-dans-les-bureaux-de-poste-315617",
            "https://www.tuniscope.com/article/390025/business/services/topnet-et-monetique-tunisie-signent-un-partenariat-pour-l-integration-du-paiement-des-factures-topnet-sur-la-plateforme-paysmart-544412",
        ],
    ),
    "Tunisie Telecom": (
        "tunisie telecom", "فاتورة تيليفون", "تونس تيليكوم",
        "تنجم تخلّص بتطبيق ماي تي تي، ولا على موقع تونس تيليكوم. "
        "وإذا ما تنجّمش تخلّص، اتّصل بتونس تيليكوم على النمرو اللي في الفاتورة. حافظ على وصل الدفع.",
        [
            "https://www.tuniscope.com/article/313576/tech/telephone/tunisie-telecom-simplifie-l-acces-a-ses-services-pour-satisfaire-les-besoins-de-ses-clients-122719",
            "https://businessnews.com.tn/?p=1101498",
        ],
    ),
    "Ooredoo": (
        "ooredoo", "فاتورة تيليفون", "أوريدو",
        "تنجم تخلّص بتطبيق ماي أوريدو. "
        "وإذا ما تنجّمش تخلّص، اتّصل بأوريدو على النمرو اللي في الفاتورة. حافظ على وصل الدفع.",
        ["https://apps.apple.com/tn/app/my-ooredoo-tunisie/id660201301?l=fr-FR"],
    ),
}


def telecom_entry(alias):
    import json

    entries = json.loads(ProcedureKnowledgeBase().path.read_text(encoding="utf-8"))
    return next(e for e in entries if alias in e["issuer_aliases"])


@pytest.mark.parametrize("issuer", TELECOM)
def test_telecom_entry_matches_its_issuer_and_has_the_fixed_derja(issuer):
    alias, label, _, spoken, urls = TELECOM[issuer]
    entry = telecom_entry(alias)
    match = ProcedureKnowledgeBase().find("utility_bill", issuer)
    assert match is not None and match.verified is True
    assert match.bill_label_derja == label == entry["bill_label_derja"]
    assert match.spoken_derja == spoken  # exactly as written
    assert entry["source_urls"] == urls  # the given URLs, exactly
    assert match.source.url == urls[0] and match.source.reviewed_at is not None


def test_telecom_aliases():
    knowledge = ProcedureKnowledgeBase()
    for issuer in ("Topnet", "Tunisie Telecom", "TT", "TunisieTelecom", "Ooredoo"):
        assert knowledge.find("utility_bill", issuer) is not None
    assert knowledge.find("utility_bill", "Orange") is None
    assert knowledge.find("utility_bill", "attt") is None  # whole words only
    assert knowledge.find("payment_receipt", "Topnet") is None
    assert knowledge.find("utility_bill", "SONEDE").spoken_derja == SONEDE_SPOKEN  # unchanged


def test_telecom_display_names():
    for issuer, (_, _, name, _, _) in TELECOM.items():
        assert ISSUER_NAMES[issuer] == name


def test_telecom_english_steps():
    assert telecom_entry("topnet")["steps"] == [
        "You can pay in a Tunisian Post office.",
        "You can pay with the D17 app.",
        "You can pay on the Paysmart platform.",
        "If you cannot pay, contact Topnet on the number printed on the bill.",
    ]
    assert telecom_entry("tt")["steps"] == [
        "You can pay online with the My TT app or on the Tunisie Telecom website.",
        "If you cannot pay, contact Tunisie Telecom on the number printed on the bill.",
    ]
    assert telecom_entry("ooredoo")["steps"] == [
        "You can pay with the My Ooredoo app (mobile, fixed and internet bills).",
        "If you cannot pay, contact Ooredoo on the number printed on the bill.",
    ]


@pytest.mark.parametrize("issuer", TELECOM)
def test_telecom_texts_state_no_discounts_codes_fees_penalties_cut_offs_or_hours(issuer):
    entry = telecom_entry(TELECOM[issuer][0])
    english = " ".join(entry["steps"]).casefold()
    for banned in ("discount", "ussd", "fee", "penalt", "late", "cut", "disconnect", "suspend",
                   "hour", "open", "interest", "*", "#"):
        assert banned not in english
    derja = entry["spoken_derja"]
    for banned in ("خصم", "تخفيض", "غرامة", "خطية", "معلوم", "عمولة", "مصاريف", "قطع",
                   "ساعات", "توقيت", "*", "#"):
        assert banned not in derja


@pytest.mark.asyncio
@pytest.mark.parametrize("issuer", TELECOM)
async def test_telecom_answer_is_fixed_text_only(settings, fake_vision, fake_speech, issuer):
    _, label, name, spoken, urls = TELECOM[issuer]

    def make():
        return AnalysisOrchestrator(settings, fake_vision, fake_speech, ProcedureKnowledgeBase())

    with_issuer(fake_vision, issuer)
    first = await run(make())
    second = await run(make())

    key_sentence = f"هاذي {label} من {name}. المبلغ 42 دينار و 500 مليم. آخر أجل 20 ديسمبر 2026."
    assert first.outcome == "answered" and first.retake is False
    assert first.message == f"{key_sentence} {spoken}"
    assert first.checklist == []
    assert [s.url for s in first.sources] == [urls[0]]
    assert fake_vision.explain_calls == 0  # no model-written Derja
    assert first.message == second.message
    assert len(first.message) <= Settings().tts_max_chars <= 400


# ---- steps in the response ----------------------------------------------------------


@pytest.mark.asyncio
@pytest.mark.parametrize("issuer", ["STEG", "SONEDE", "Topnet", "Tunisie Telecom", "Ooredoo"])
async def test_the_matched_procedure_steps_are_returned_and_fit_ask(
    settings, fake_vision, fake_speech, caplog, issuer
):
    knowledge = ProcedureKnowledgeBase()
    orchestrator = AnalysisOrchestrator(settings, fake_vision, fake_speech, knowledge)
    with_issuer(fake_vision, issuer)
    with caplog.at_level(logging.DEBUG):
        result = await run(orchestrator, save=True)

    assert result.steps == knowledge.find("utility_bill", issuer).steps and result.steps
    AskRequest(question="x", fields={}, steps=result.steps)  # accepted by POST /ask as they are
    assert not any(step in caplog.text for step in result.steps)


@pytest.mark.asyncio
async def test_steps_of_a_model_explained_procedure_are_returned(orchestrator):
    assert (await run(orchestrator)).steps == ["Use a payment method listed on the bill."]


@pytest.mark.asyncio
async def test_there_are_no_steps_without_a_matched_procedure(orchestrator, fake_vision):
    with_issuer(fake_vision, "Orange")
    assert (await run(orchestrator)).steps == []
    with_deadline(fake_vision, issuer="STEG")  # overdue: no payment steps
    assert (await run(orchestrator)).steps == []


# ---- letters without an amount ------------------------------------------------------

CNAM_TEXT = (
    "CNAM Objet: Renouvellement carte de soins. Reference: CNAM/2026/4521. "
    "Merci de vous presenter a votre centre CNAM avant le: 30/01/2027."
)


def a_letter(fake_vision, ocr_text=CNAM_TEXT, **fields):
    values = {
        "doc_type": "administrative_letter", "issuer": "CNAM", "deadline": "30/01/2027",
        "confidence": 0.95, "readable": True, **fields,
    }

    async def classify(text):
        return DocumentFields(**values)

    fake_vision.classify = classify
    fake_vision.ocr_text = ocr_text


@pytest.mark.asyncio
async def test_a_letter_without_an_amount_is_read_not_retaken(orchestrator, fake_vision):
    a_letter(fake_vision, quality_issue="cut_off")  # the model's hint does not force a retake
    result = await run(orchestrator, save=True)

    assert result.outcome == "read_only" and result.retake is False
    assert result.message == f"هاذي ورقة إدارية من CNAM. آخر أجل 30 جانفي 2027. {LETTER_NOTICE}"
    assert (result.fields.issuer, result.fields.deadline, result.fields.amount) == (
        "CNAM", "2027-01-30", None
    )
    assert result.steps == [] and result.sources == []
    recap = orchestrator.archive.search("local-test")[0].recap
    assert recap == "administrative_letter from CNAM; deadline 2027-01-30."


@pytest.mark.asyncio
@pytest.mark.parametrize("doc_type", ["administrative_letter", "bank_letter", "court_document", "tax_notice"])
async def test_no_letter_type_needs_an_amount_or_a_date(orchestrator, fake_vision, doc_type):
    a_letter(fake_vision, doc_type=doc_type, issuer=None, deadline=None, amount="néant")
    result = await run(orchestrator)
    assert result.outcome == "read_only" and result.fields.amount is None
    assert result.message.endswith(LETTER_NOTICE) and "المبلغ" not in result.message
    assert "آخر أجل" not in result.message


@pytest.mark.asyncio
async def test_a_letter_with_an_amount_but_no_date_is_not_told_to_pay(orchestrator, fake_vision):
    a_letter(fake_vision, "Montant 100 DT.", amount="100 DT", deadline=None, issuer=None)
    result = await run(orchestrator)
    assert result.message == f"هاذي ورقة إدارية. المبلغ 100 دينار. {LETTER_NOTICE}"


@pytest.mark.asyncio
async def test_an_old_letter_says_the_date_passed(orchestrator, fake_vision):
    a_letter(fake_vision, "Avant le 01/12/2026.", deadline="01/12/2026")
    result = await run(orchestrator)
    assert result.message.endswith(f"آخر أجل 1 ديسمبر 2026. {OVERDUE_NOTICE}")


@pytest.mark.asyncio
async def test_a_value_that_is_not_printed_is_still_refused(orchestrator, fake_vision):
    a_letter(fake_vision, amount="999 DT")
    assert (await run(orchestrator)).reason == "numbers_not_clear"
    a_letter(fake_vision, deadline="05/05/2027")
    assert (await run(orchestrator)).reason == "numbers_not_clear"


@pytest.mark.asyncio
@pytest.mark.parametrize("update", [{"readable": False}, {"confidence": 0.3}])
async def test_an_unreadable_letter_is_still_a_retake(orchestrator, fake_vision, update):
    a_letter(fake_vision, **update)
    assert (await run(orchestrator)).outcome == "retake"


@pytest.mark.asyncio
async def test_a_bill_without_an_amount_is_still_a_retake(orchestrator, fake_vision):
    a_letter(fake_vision, doc_type="utility_bill", issuer="STEG")
    result = await run(orchestrator)
    assert result.outcome == "retake" and result.reason == "cut_off"
