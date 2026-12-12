import pytest

from app.knowledge import ProcedureKnowledgeBase
from app.models import DocumentFields, Explanation
from app.orchestrator import AnalysisOrchestrator
from app.providers import ProviderError

from .conftest import FakeKnowledge


KEY_SENTENCE = "هاذي فاتورة من STEG. المبلغ 42 دينار و 500 مليم. آخر أجل 20 ديسمبر 2026."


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
    assert result.message.startswith(KEY_SENTENCE)
    assert "STEG" in result.message.removeprefix(KEY_SENTENCE)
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
    assert "SONEDE" in result.message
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
    "هاذا وصل خلاص من Tunisie Telecom. المبلغ 42 دينار و 570 مليم. "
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
