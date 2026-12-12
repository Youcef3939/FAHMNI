package com.example.fahimni

import java.io.File
import java.util.TimeZone
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element

class PaperAnswersTest {

    // The real sentences of strings.xml, found by their R id.
    private val strings: Map<String, String> = run {
        val document = DocumentBuilderFactory.newInstance().newDocumentBuilder()
            .parse(File("src/main/res/values/strings.xml"))
        val nodes = document.getElementsByTagName("string")
        (0 until nodes.length).map { nodes.item(it) as Element }
            .associate { it.getAttribute("name") to it.textContent }
    }
    private val names = R.string::class.java.fields.associate { it.getInt(null) to it.name }

    private val utc = TimeZone.getTimeZone("UTC")
    private val today = 1797076800000L  // 2026-12-12 12:00 UTC

    private val speaker = PaperSpeaker(
        words = { id, args -> String.format(strings.getValue(names.getValue(id)), *args.toTypedArray()) },
        months = listOf(
            "جانفي", "فيفري", "مارس", "أفريل", "ماي", "جوان",
            "جويلية", "أوت", "سبتمبر", "أكتوبر", "نوفمبر", "ديسمبر",
        ),
        now = { today },
        zone = utc,
    )

    private fun paper(
        type: String? = "utility_bill",
        issuer: String? = "SONEDE",
        amount: String? = "45.500 TND",
        deadline: String? = "2026-12-20",
        date: String? = null,
        recap: String = "",
        steps: List<String> = emptyList(),
    ) = PaperFacts(type, issuer, amount, deadline, date, recap, steps)

    private fun answer(question: Question, paper: PaperFacts) = speaker.answer(question, paper)

    @Test
    fun the_amount_is_said_in_dinars_and_millimes() {
        assertEquals("المبلغ 45 دينار و 500 مليم.", answer(Question.AMOUNT, paper()))
        assertEquals("المبلغ 45 دينار و 500 مليم.", answer(Question.AMOUNT, paper(amount = "45,5")))  // on the phone
        assertEquals("المبلغ 1250 دينار.", answer(Question.AMOUNT, paper(amount = "1 250,000")))
        assertEquals("المبلغ 12 أورو.", answer(Question.AMOUNT, paper(amount = "12.00 EUR")))
    }

    @Test
    fun a_missing_field_is_said_to_be_missing() {
        val empty = paper(issuer = null, amount = null, deadline = null)
        assertEquals("ما لقيتش المبلغ في الورقة.", answer(Question.AMOUNT, empty))
        assertEquals("ما لقيتش آخر أجل في الورقة.", answer(Question.DEADLINE, empty))
        assertEquals("ما لقيتش في الورقة شكون باعثها.", answer(Question.ISSUER, empty))
        assertEquals("ما لقيتش في الورقة وين تخلّص.", answer(Question.WHERE_TO_GO, empty))
    }

    @Test
    fun the_deadline_is_a_readable_date_and_a_passed_one_is_said_so() {
        assertEquals("آخر أجل 20 ديسمبر 2026.", answer(Question.DEADLINE, paper()))
        assertEquals("آخر أجل 12 ديسمبر 2026.", answer(Question.DEADLINE, paper(deadline = "12/12/2026")))  // today
        assertEquals("آخر أجل كان 11 ديسمبر 2026، وفات.", answer(Question.DEADLINE, paper(deadline = "2026-12-11")))
        val overdue = answer(Question.WHERE_TO_GO, paper(deadline = "2026-12-11"))
        assertEquals(strings.getValue("answer_overdue_contact"), overdue)
    }

    @Test
    fun the_issuer_is_said_in_derja_or_as_printed() {
        assertEquals("الورقة هاذي من الصوناد.", answer(Question.ISSUER, paper()))
        assertEquals("الورقة هاذي من Acme.", answer(Question.ISSUER, paper(issuer = "Acme")))
        assertEquals(strings.getValue("where_sonede"), answer(Question.WHERE_TO_GO, paper()))
        assertEquals(strings.getValue("where_steg"), answer(Question.WHERE_TO_GO, paper(issuer = "STEG")))
        assertEquals(strings.getValue("answer_where_missing"), answer(Question.WHERE_TO_GO, paper(issuer = "Acme")))
    }

    @Test
    fun without_a_sourced_procedure_where_to_pay_is_what_the_paper_says() {
        val says = strings.getValue("paper_says_pay") + " في الشبّاك."
        val noProcedure = paper(type = "administrative_letter", issuer = "Acme", steps = listOf(says))
        assertEquals(says, answer(Question.WHERE_TO_GO, noProcedure))
        assertEquals(says, speaker.summary(noProcedure).split("\n").last())
        // A sourced sender keeps its sentence, a passed deadline its warning, and other steps are not read out.
        assertEquals(strings.getValue("where_steg"), answer(Question.WHERE_TO_GO, paper(issuer = "STEG", steps = listOf(says))))
        val overdue = paper(issuer = "Acme", steps = listOf(says), deadline = "2026-12-01")
        assertEquals(strings.getValue("answer_overdue_contact"), answer(Question.WHERE_TO_GO, overdue))
        val english = paper(issuer = "Acme", steps = listOf("Pay at a counter."))
        assertEquals(strings.getValue("answer_where_missing"), answer(Question.WHERE_TO_GO, english))
    }

    @Test
    fun a_receipt_is_already_paid() {
        val receipt = paper(type = "payment_receipt", deadline = null, date = "2026-12-01")
        assertEquals(strings.getValue("answer_already_paid"), answer(Question.WHERE_TO_GO, receipt))
        assertEquals(strings.getValue("answer_already_paid"), answer(Question.DEADLINE, receipt))
        val summary = speaker.summary(receipt)
        assertTrue(summary.contains("وصل خلاص"))
        assertTrue(summary.contains("التاريخ: 1 ديسمبر 2026."))
        assertFalse(summary.contains(strings.getValue("where_sonede")))
    }

    @Test
    fun the_summary_has_the_type_issuer_amount_date_and_where_to_pay() {
        assertEquals(
            listOf(
                "ملخّص ورقة.",
                "النوع: فاتورة ماء.",
                "الجهة: الصوناد.",
                "المبلغ: 45 دينار و 500 مليم.",
                "آخر أجل: 20 ديسمبر 2026.",
                strings.getValue("where_sonede"),
            ),
            speaker.summary(paper()).split("\n"),
        )
        assertTrue(speaker.summary(paper(deadline = "2026-12-01")).contains("آخر أجل: 1 ديسمبر 2026، وفات."))
    }

    @Test
    fun the_summary_never_holds_an_account_card_id_or_contract_number() {
        val summary = speaker.summary(
            paper(
                type = "07412365",
                issuer = "Acme contrat 123456789",
                amount = "08006000123456789012",
                deadline = "ref 4111 1111 1111 1111",
                recap = "RIB 08 006 0001234567890 12, CIN 07412365",
            )
        )
        assertFalse(summary, Regex("\\d{6,}").containsMatchIn(NumberFilter.digits(summary)))
    }

    @Test
    fun sensitive_numbers_are_removed_and_dates_and_amounts_stay() {
        assertEquals("RIB , card , CIN .", NumberFilter.clean("RIB 08006 000123456789012, card 4111-1111-1111-1111, CIN 07412365."))
        assertEquals("عقد", NumberFilter.clean("عقد ١٢٣٤٥٦٧٨٩"))
        val kept = "آخر أجل 2026-12-20 ولا 20/12/2026، المبلغ 1 250.500 دينار و 500 مليم."
        assertEquals(kept, NumberFilter.clean(kept))
        // A blacked out value is removed even if it is short.
        assertEquals("الكود", NumberFilter.clean("الكود 4821", listOf("4821")))
    }

    @Test
    fun the_ask_request_is_cleaned() {
        val request = speaker.askRequest(
            question = "الكود متاعي 4821 و الكارت 4111 1111 1111 1111، شنوة نعمل؟",
            paper = paper(
                issuer = "SONEDE",
                recap = "هاذي فاتورة ماء. عقد 123456789.",
                steps = listOf("اتصل على 71000000", "الكود 4821"),
            ),
            masked = listOf("4821"),
        )
        assertEquals("الكود متاعي و الكارت ، شنوة نعمل؟", request.question)
        assertEquals("utility_bill", request.type)
        assertEquals("SONEDE", request.issuer)
        assertEquals("45.500 TND", request.amount)
        assertEquals("2026-12-20", request.deadline)
        assertEquals("هاذي فاتورة ماء. عقد .", request.recap)
        assertEquals(listOf("اتصل على", "الكود"), request.steps)
        assertEquals("AskRequest", request.toString())
    }

    @Test
    fun a_field_that_was_blacked_out_or_is_not_what_it_says_is_not_sent() {
        val request = speaker.askRequest("شنوة هاذي", paper(amount = "4821", type = "ref 123456"), listOf("48 21"))
        assertNull(request.amount)
        assertNull(request.type)
        assertEquals("ما لقيتش المبلغ في الورقة.", speaker.answer(Question.AMOUNT, paper(amount = "123456789")))
    }

    @Test
    fun the_ask_request_stays_within_the_backend_limits() {
        val long = "كلمة ".repeat(200)
        val request = speaker.askRequest(long, paper(recap = long, steps = List(12) { long }))
        assertEquals(200, request.question.length)
        assertEquals(600, request.recap.length)
        assertEquals(8, request.steps.size)
        assertTrue(request.steps.all { it.length == 600 })
    }

    @Test
    fun the_summary_uses_the_backend_name_of_the_type() {
        val facts = PaperFacts(
            "utility_bill", "SONEDE", "45.500 TND", "2026-12-20", null, "", emptyList(),
            docType = "water_bill", typeLabel = "فاتورة الماء متاعك",
        )
        assertEquals("النوع: فاتورة الماء متاعك.", speaker.summary(facts).split("\n")[1])
        val noisy = PaperFacts("other", null, null, null, null, "", emptyList(), typeLabel = "ورقة 123456789")
        assertEquals("النوع: ورقة.", speaker.summary(noisy).split("\n")[1])
    }

    @Test
    fun a_refused_paper_is_named_to_the_backend() {
        val identity = PaperFacts(
            null, null, null, null, null, "هاذي ورقة هوية.", emptyList(), docType = "identity_document",
        )
        assertEquals("identity_document", speaker.askRequest("شنوة فيها", identity).type)
        assertEquals("utility_bill", speaker.askRequest("وين", paper()).type)
    }

    @Test
    fun only_something_about_the_paper_can_be_shared() {
        assertTrue(paper().canShare)
        assertFalse(paper(issuer = null, amount = null, deadline = null).canShare)
    }
}
