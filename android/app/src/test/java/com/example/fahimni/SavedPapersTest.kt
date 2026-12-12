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

class SavedPapersTest {

    // The real sentences of strings.xml, found by their R id.
    private val strings: Map<String, String> = run {
        val document = DocumentBuilderFactory.newInstance().newDocumentBuilder()
            .parse(File("src/main/res/values/strings.xml"))
        val nodes = document.getElementsByTagName("string")
        (0 until nodes.length).map { nodes.item(it) as Element }
            .associate { it.getAttribute("name") to it.textContent }
    }
    private val names = R.string::class.java.fields.associate { it.getInt(null) to it.name }

    private val speaker = PaperSpeaker(
        words = { id, args -> String.format(strings.getValue(names.getValue(id)), *args.toTypedArray()) },
        months = listOf(
            "جانفي", "فيفري", "مارس", "أفريل", "ماي", "جوان",
            "جويلية", "أوت", "سبتمبر", "أكتوبر", "نوفمبر", "ديسمبر",
        ),
        now = { 1797076800000L },  // 2026-12-12 12:00 UTC
        zone = TimeZone.getTimeZone("UTC"),
    )

    private fun saved(
        id: String = "paper_1",
        type: String? = "utility_bill",
        issuer: String? = "SONEDE",
        amount: String? = "45.500 TND",
        deadline: String? = "2026-12-20",
        recap: String = "",
        savedAt: Long = 1,
    ) = SavedPaper(id, type, issuer, amount, deadline, recap, emptyList(), savedAt)

    private val water = saved()
    private val power = saved("paper_2", issuer = "STEG", amount = "30.000 TND", deadline = "2026-12-01", savedAt = 2)

    @Test
    fun the_newest_paper_comes_first() {
        assertEquals(listOf("paper_2", "paper_1"), newestFirst(listOf(water, power)).map { it.id })
    }

    @Test
    fun a_record_keeps_cleaned_fields_and_a_short_recap() {
        val recap = "فاتورة الماء، عقد رقم 123456789. " + "كلام زايد ".repeat(60)
        val record = speaker.record(
            "paper_9",
            PaperFacts("utility_bill", "SONEDE", "45.500 TND", "20/12/2026", null, recap, listOf("خلّص 7788")),
            masked = listOf("7788"),
            savedAt = 42,
        )
        assertEquals("2026-12-20", record.deadline)
        assertEquals("45.500 TND", record.amount)
        assertFalse(record.recap.contains("123456789"))
        assertTrue(record.recap.length <= 300)
        assertEquals(listOf("خلّص"), record.steps)
        assertEquals(42, record.savedAt)
        assertFalse(record.reminder)
    }

    @Test
    fun the_steps_go_to_ask_with_the_fields_also_from_a_saved_paper() {
        val steps = listOf("امشي للبريد.", "هز معاك الفاتورة.")
        val fresh = PaperFacts("utility_bill", "STEG", "30.000 TND", "2026-12-20", null, "فاتورة ضو.", steps)
        val request = speaker.askRequest("وين نخلص", speaker.record("paper_7", fresh, emptyList(), 1).facts())
        assertEquals(steps, request.steps)
        assertEquals("STEG", request.issuer)
        assertEquals("30.000 TND", request.amount)
    }

    @Test
    fun the_recap_is_cut_at_the_end_of_a_sentence() {
        val first = "أ".repeat(200) + "."
        assertEquals(first, shortRecap(first + " " + "ب".repeat(200) + "."))
        assertEquals("قصير.", shortRecap("قصير."))
    }

    @Test
    fun only_a_paper_with_fields_is_offered_and_never_a_medical_one() {
        assertTrue(canKeep(water.facts()))
        assertFalse(canKeep(null))
        assertFalse(canKeep(saved(issuer = null, amount = null, deadline = null).facts()))
        assertFalse(canKeep(saved(type = "medical").facts()))
    }

    @Test
    fun a_line_says_the_type_issuer_amount_and_deadline() {
        assertEquals("فاتورة ماء، الصوناد، 45 دينار و 500 مليم، آخر أجل 20 ديسمبر 2026", speaker.line(water))
        assertEquals("فاتورة ضو، الستاغ، 30 دينار، آخر أجل 1 ديسمبر 2026، فات", speaker.line(power))
    }

    @Test
    fun the_list_reads_the_count_and_each_paper_with_its_number() {
        assertEquals(strings.getValue("papers_none"), speaker.papersList(emptyList()))
        val text = speaker.papersList(listOf(power, water))
        assertTrue(text.startsWith("عندك زوز أوراق. الورقة 1: فاتورة ضو"))
        assertTrue(text.contains("الورقة 2: فاتورة ماء"))
        assertTrue(text.endsWith(strings.getValue("papers_hint")))
        assertTrue(speaker.papersList(listOf(water, water, water)).startsWith("عندك 3 أوراق."))
    }

    @Test
    fun the_next_deadline_is_the_nearest_one_ahead_and_passed_ones_are_said_to_be_passed() {
        val later = saved("paper_3", issuer = "Ooredoo", deadline = "2027-01-05")
        val text = speaker.nextDeadline(listOf(later, power, water))
        assertEquals(
            "أقرب أجل: ${speaker.line(water)}. وهاذوما فات أجلهم: ${speaker.line(power)}.",
            text,
        )
        assertEquals("ما فمّاش أجل قادم في أوراقك. وهاذوما فات أجلهم: ${speaker.line(power)}.",
            speaker.nextDeadline(listOf(power)))
        assertEquals(strings.getValue("next_no_date"), speaker.nextDeadline(listOf(saved(deadline = null))))
        assertEquals(strings.getValue("next_no_date"), speaker.nextDeadline(listOf(saved(type = "payment_receipt"))))
    }

    @Test
    fun a_deadline_of_today_is_not_passed() {
        val today = saved(deadline = "2026-12-12")
        assertEquals("أقرب أجل: ${speaker.line(today)}.", speaker.nextDeadline(listOf(today)))
    }

    @Test
    fun the_total_adds_the_bills_and_says_what_has_passed() {
        assertEquals(
            "لازمك في الكل 75 دينار و 500 مليم. منهم 30 دينار فات أجلهم.",
            speaker.totalDue(listOf(water, power)),
        )
        val receipt = saved("paper_4", type = "payment_receipt", amount = "99.000 TND")
        val unpriced = saved("paper_5", amount = null)
        assertEquals(
            "لازمك في الكل 45 دينار و 500 مليم. أوراق من غير مبلغ: 1.",
            speaker.totalDue(listOf(water, receipt, unpriced)),
        )
        assertEquals(strings.getValue("total_none"), speaker.totalDue(listOf(receipt)))
    }

    @Test
    fun millimes_add_up_exactly_and_currencies_stay_apart() {
        val a = saved(amount = "0,700", deadline = null)     // as read on the phone
        val b = saved(amount = "0.400 TND", deadline = null)
        val c = saved(amount = "10.00 EUR", deadline = null)
        assertEquals("لازمك في الكل 1 دينار و 100 مليم و 10 أورو.", speaker.totalDue(listOf(a, b, c)))
    }

    @Test
    fun a_chosen_paper_reads_its_saved_answer_unless_the_date_has_passed_since() {
        assertEquals("الجواب المسجّل.", speaker.replay(saved(recap = "الجواب المسجّل.")))
        val passed = speaker.replay(saved(deadline = "2026-12-01", recap = "الجواب المسجّل."))
        assertFalse(passed.contains("الجواب المسجّل"))
        assertTrue(passed.contains("فات"))
    }

    @Test
    fun a_paper_is_chosen_by_its_number() {
        for (said in listOf("2", "٢", "زوز", "الثانية", "الورقة الثانية", "اِثنين.")) {
            assertEquals(said, ListRequest.Open(2), listRequest(said, 3))
        }
        assertEquals(ListRequest.Open(1), listRequest("الأولى", 3))
        assertEquals(ListRequest.Open(3), listRequest("الأخيرة", 3))
        assertNull(listRequest("5", 3))          // not in the list
        assertNull(listRequest("2", 0))          // no list on screen
        assertNull(listRequest("واحد ولا زوز", 3))  // two numbers
        assertNull(listRequest("قداش لازمني", 3))
    }

    @Test
    fun deleting_one_or_all_is_recognised() {
        assertEquals(ListRequest.Delete(2), listRequest("امسح 2", 3))
        assertEquals(ListRequest.Delete(1), listRequest("فسخ الأولى", 3))
        assertEquals(ListRequest.Delete(null), listRequest("امسحها", 3))
        assertEquals(ListRequest.DeleteAll, listRequest("امسح الكل", 3))
        assertNull(listRequest("امسح 7", 3))     // a wrong number deletes nothing
    }

    @Test
    fun the_photo_is_described_with_its_type_issuer_and_date() {
        assertEquals("صورة فاتورة ماء، من الصوناد، آخر أجل 20 ديسمبر 2026", speaker.photoDescription(water))
        val receipt = saved(type = "payment_receipt", issuer = null, savedAt = 1797076800000L)
        assertEquals("صورة وصل خلاص، سجّلتها نهار 12 ديسمبر 2026", speaker.photoDescription(receipt))
    }

    private fun typed(label: String? = "فاتورة تيليفون وانترنت", docType: String? = null, type: String = "utility_bill") =
        PaperFacts(type, "STEG", "30.000 TND", "2026-12-20", null, "نص.", emptyList(), docType, label)

    @Test
    fun the_list_and_the_photo_use_the_backend_name_of_the_type() {
        val record = speaker.record("paper_5", typed(), emptyList(), 1)
        assertEquals("فاتورة تيليفون وانترنت", record.typeLabel)
        assertTrue(speaker.line(record).startsWith("فاتورة تيليفون وانترنت، الستاغ"))
        assertTrue(speaker.photoDescription(record).startsWith("صورة فاتورة تيليفون وانترنت، من الستاغ"))
        assertEquals("فاتورة تيليفون وانترنت", record.withReminder(true).typeLabel)
        // Without one the app's own wording stays.
        assertTrue(speaker.line(speaker.record("paper_6", typed(label = null), emptyList(), 1)).startsWith("فاتورة ضو"))
        assertNull(speaker.cleanLabel("  "))
    }

    @Test
    fun a_record_is_stored_with_its_type_name_and_read_back() {
        val record = speaker.record("paper_5", typed(), emptyList(), 42).withReminder(true)
        val read = savedPaper("paper_5", record.toFields())
        assertEquals(record.toFields(), read.toFields())
        assertEquals("فاتورة تيليفون وانترنت", read.typeLabel)
    }

    @Test
    fun records_of_earlier_versions_still_open() {
        // As stored before the type name: no "typeLabel". JSON gives small numbers back as Int.
        val before = water.toFields() - "typeLabel" + ("savedAt" to 7)
        val read = savedPaper("paper_1", before)
        assertNull(read.typeLabel)
        assertEquals(7, read.savedAt)
        assertEquals("فاتورة ماء، الصوناد، 45 دينار و 500 مليم، آخر أجل 20 ديسمبر 2026", speaker.line(read))
        // The first records: the date in three numbers, no save time, reminders always on.
        val first = savedPaper("paper_99", mapOf("issuer" to "STEG", "year" to 2026, "month" to 12, "day" to 1))
        assertEquals("2026-12-01", first.deadline)
        assertEquals(99, first.savedAt)
        assertTrue(first.reminder)
        assertEquals("", first.recap)
    }

    @Test
    fun medical_and_identity_papers_are_never_kept_whatever_the_fields_say() {
        for (refused in listOf("medical", "identity_document")) {
            assertTrue(isRefused(refused, null))
            assertFalse(canKeep(typed(docType = refused)))
            assertFalse(canKeep(typed(docType = refused, type = "other")))
            assertFalse(canKeep(typed(type = refused)))  // no doc_type from the backend
        }
        // doc_type decides, not fields.doc_type.
        assertTrue(canKeep(typed(docType = "other_bill", type = "medical")))
        assertFalse(isRefused("unknown", "other"))
        assertFalse(isRefused(null, null))
    }

    @Test
    fun a_saved_paper_never_prints_its_values() {
        assertEquals("SavedPaper", water.toString())
    }
}
