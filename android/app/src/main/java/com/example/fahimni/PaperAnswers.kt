package com.example.fahimni

import java.util.Calendar
import java.util.TimeZone

// ---------------------------------------------------------------------------------------------
// Fixed Derja answers about the paper, the summary to send, and what may be sent to /ask.
// Plain Kotlin, unit-tested. The wording lives in strings.xml and comes in through [Words].
// Nothing here is ever logged.
// ---------------------------------------------------------------------------------------------

/** A sentence of strings.xml with its arguments. */
typealias Words = (id: Int, args: List<String>) -> String

/** What the app knows about the answered paper. Memory only; toString() never shows values. */
class PaperFacts(
    val type: String?,      // the backend's fields.doc_type, the coarse name, for example "utility_bill"
    val issuer: String?,    // "STEG", "SONEDE", "Ooredoo", ... or the name as printed
    val amount: String?,    // "45.500 TND" (backend) or "45,500" (read on the phone)
    val deadline: String?,  // yyyy-MM-dd, or as printed
    val date: String?,      // receipts: the date of the payment
    val recap: String,      // the answer that was spoken
    val steps: List<String>,
    val docType: String? = null,    // the backend's doc_type; null when read on the phone
    val typeLabel: String? = null,  // the backend's Derja name of the type
) {
    override fun toString() = "PaperFacts"

    /** A medical or identity paper. */
    val refused get() = isRefused(docType, type)

    /** True if there is something to put in a summary. */
    val canShare get() = issuer != null || amount != null || deadline != null || date != null
}

private val REFUSED_TYPES = setOf("medical", "identity_document")

/**
 * Medical and identity papers are never saved and their photo is deleted. [docType] decides; the coarse
 * [type] only when the backend sent no doc_type.
 */
fun isRefused(docType: String?, type: String?): Boolean =
    (docType ?: type)?.trim()?.lowercase()?.replace(' ', '_') in REFUSED_TYPES

/** The questions with a fixed answer. */
enum class Question { AMOUNT, DEADLINE, WHERE_TO_GO, ISSUER }

/** The fields of an /ask request, already cleaned of account, card, ID and contract numbers. */
class AskRequest(
    val question: String,
    val type: String?,
    val issuer: String?,
    val amount: String?,
    val deadline: String?,
    val recap: String,
    val steps: List<String>,
) {
    override fun toString() = "AskRequest"
}

/** Removes every number that can be an account, card, ID or contract number. */
object NumberFilter {
    private const val SEPARATOR = """[   ./\-–]"""
    private val run = Regex("""\p{Nd}(?:$SEPARATOR?\p{Nd})*""")
    private val date = Regex("""\d{4}[-/.]\d{1,2}[-/.]\d{1,2}|\d{1,2}[-/.]\d{1,2}[-/.]\d{4}""")
    private val decimalAmount = Regex("""(?:\d{1,3}(?:[   ]\d{3})+|\d{1,6})\.\d{1,3}""")

    /** Digits only, as ASCII (Arabic digits too). */
    fun digits(text: String): String =
        text.mapNotNull { c -> c.digitToIntOrNull()?.digitToChar() }.joinToString("")

    /**
     * [text] without any number of 6 digits or more (dates and amounts with decimals stay), and without
     * any number that holds one of the [masked] values (what was blacked out on the photo).
     */
    fun clean(text: String, masked: List<String> = emptyList()): String {
        val hidden = masked.map(::digits).filter { it.length >= 4 }
        return run.replace(text) { match ->
            val value = match.value
            val found = digits(value)
            val drop = hidden.any { found.contains(it) } ||
                found.length >= 6 && !date.matches(value) && !decimalAmount.matches(value)
            if (drop) "" else value
        }.replace(Regex(" {2,}"), " ").trim()
    }
}

/** Builds the fixed sentences. [today] is read when a sentence is built (for a passed deadline). */
class PaperSpeaker(
    private val words: Words,
    private val months: List<String>,
    private val now: () -> Long = System::currentTimeMillis,
    private val zone: TimeZone = TimeZone.getDefault(),
) {
    internal class Money(val whole: String, val decimals: String, val currency: String) {
        /** "tnd", "eur" or "usd": what may be added together. */
        val kind get() = when (currency) {
            "eur", "euro", "euros", "€" -> "eur"
            "usd", "$" -> "usd"
            else -> "tnd"
        }
    }

    private class Company(val name: Int, val where: Int? = null, val bill: Int? = null)

    fun answer(question: Question, paper: PaperFacts, masked: List<String> = emptyList()): String = when (question) {
        Question.AMOUNT -> amount(paper, masked)?.let { say(R.string.answer_amount, it) }
            ?: say(R.string.answer_amount_missing)

        Question.DEADLINE -> {
            val deadline = deadline(paper, masked)
            when {
                isReceipt(paper) -> say(R.string.answer_already_paid)
                deadline == null -> say(R.string.answer_deadline_missing)
                isPassed(paper) -> say(R.string.answer_deadline_passed, deadline)
                else -> say(R.string.answer_deadline, deadline)
            }
        }

        Question.WHERE_TO_GO -> when {
            isReceipt(paper) -> say(R.string.answer_already_paid)
            else -> whereToPay(paper)
        }

        Question.ISSUER -> issuerName(paper, masked)?.let { say(R.string.answer_issuer, it) }
            ?: say(R.string.answer_issuer_missing)
    }

    /**
     * The summary that is read and then sent: type, issuer, amount, date and where to pay, one line each.
     * Built from the fields only (never the answer text), so no account, card, ID or contract number can be in it.
     */
    fun summary(paper: PaperFacts, masked: List<String> = emptyList()): String {
        val lines = mutableListOf(say(R.string.summary_title))
        lines += say(R.string.summary_type, typeLabel(paper))
        issuerName(paper, masked)?.let { lines += say(R.string.summary_issuer, it) }
        val amount = amount(paper, masked)
        amount?.let { lines += say(R.string.summary_amount, it) }
        if (isReceipt(paper)) {
            parseDate(paper.date)?.let { lines += say(R.string.summary_date, spoken(it)) }
            lines += say(R.string.answer_already_paid)
        } else {
            deadline(paper, masked)?.let {
                lines += say(if (isPassed(paper)) R.string.summary_deadline_passed else R.string.summary_deadline, it)
            }
            if (amount != null) lines += whereToPay(paper)
        }
        return NumberFilter.clean(lines.joinToString("\n"), masked)
    }

    /** What /ask gets. Every value is checked or cleaned; a value that was blacked out on the photo is left out. */
    fun askRequest(question: String, paper: PaperFacts, masked: List<String> = emptyList()): AskRequest {
        fun clean(text: String?) =
            text?.let { NumberFilter.clean(it, masked) }?.take(MAX_ASK_TEXT)?.takeIf { it.isNotEmpty() }
        return AskRequest(
            question = NumberFilter.clean(question, masked).take(MAX_ASK_QUESTION),
            // A refused paper is named as such, so that the backend never passes a question on it to a model.
            type = (if (paper.refused) paper.docType ?: paper.type else paper.type)?.takeIf { it.length <= 40 && it.all { c -> c.isLetter() || c == '_' || c == ' ' } },
            issuer = clean(paper.issuer),
            amount = paper.amount?.takeIf { money(it, masked) != null }?.trim(),
            deadline = parseDate(paper.deadline)?.let { iso(it) } ?: clean(paper.deadline),
            recap = NumberFilter.clean(paper.recap, masked).take(MAX_ASK_TEXT),
            steps = paper.steps.mapNotNull(::clean).take(MAX_ASK_STEPS),
        )
    }

    internal fun say(id: Int, vararg args: String) = words(id, args.toList())

    /** "الصوناد", or the name as printed; null without an issuer. */
    fun issuerLabel(issuer: String?): String? =
        issuerName(PaperFacts(null, issuer, null, null, null, "", emptyList()), emptyList())

    internal fun isReceipt(paper: PaperFacts) = paper.type?.trim()?.lowercase()?.replace(' ', '_') == "payment_receipt"

    internal fun isPassed(paper: PaperFacts): Boolean {
        val d = parseDate(paper.deadline) ?: return false
        return ReminderTimes.isOverdue(d.year, d.month, d.day, now(), zone)
    }

    /**
     * A passed deadline: contact the company. Otherwise its sourced payment places; without any, what the
     * paper itself says (the backend's sentence, kept in [PaperFacts.steps]); else "not found".
     */
    private fun whereToPay(paper: PaperFacts): String = when {
        isPassed(paper) -> say(R.string.answer_overdue_contact)
        else -> company(paper.issuer)?.where?.let { say(it) }
            ?: paper.steps.firstOrNull { it.startsWith(say(R.string.paper_says_pay)) }
            ?: say(R.string.answer_where_missing)
    }

    private fun company(issuer: String?): Company? = when (issuer?.trim()?.lowercase()) {
        "steg" -> Company(R.string.issuer_steg, R.string.where_steg, R.string.type_bill_steg)
        "sonede" -> Company(R.string.issuer_sonede, R.string.where_sonede, R.string.type_bill_sonede)
        "topnet" -> Company(R.string.issuer_topnet, R.string.where_topnet, R.string.type_bill_topnet)
        "tunisie telecom" ->
            Company(R.string.issuer_tunisie_telecom, R.string.where_tunisie_telecom, R.string.type_bill_phone)
        "ooredoo" -> Company(R.string.issuer_ooredoo, R.string.where_ooredoo, R.string.type_bill_phone)
        "onas" -> Company(R.string.issuer_onas)
        "orange" -> Company(R.string.issuer_orange)
        "cnam" -> Company(R.string.issuer_cnam)
        "cnss" -> Company(R.string.issuer_cnss)
        "la poste" -> Company(R.string.issuer_poste)
        else -> null
    }

    internal fun issuerName(paper: PaperFacts, masked: List<String>): String? =
        company(paper.issuer)?.let { say(it.name) }
            ?: paper.issuer?.let { NumberFilter.clean(it, masked) }?.takeIf { it.isNotEmpty() }

    /** The backend's name of a type, as it may be shown, said and stored; null if there is none. */
    fun cleanLabel(label: String?): String? =
        label?.let { NumberFilter.clean(it).take(MAX_LABEL).trim() }?.takeIf { it.isNotEmpty() }

    /** The backend's name of the type; without one (read on the phone, older records) the app's own. */
    internal fun typeLabel(paper: PaperFacts): String {
        cleanLabel(paper.typeLabel)?.let { return it }
        val type = paper.type?.trim()?.lowercase()?.replace(' ', '_')
        val id = when (type) {
            "utility_bill" -> company(paper.issuer)?.bill ?: R.string.type_bill
            "payment_receipt" -> R.string.type_receipt
            "tax_notice" -> R.string.type_tax
            "court_document" -> R.string.type_court
            "bank_letter" -> R.string.type_bank
            "medical" -> R.string.type_medical
            "administrative_letter" -> R.string.type_administrative
            else -> R.string.type_other
        }
        return say(id)
    }

    /** Null if there is no amount, it is not written like an amount, or it was blacked out. */
    internal fun money(text: String?, masked: List<String>): Money? {
        val match = AMOUNT.matchEntire(text?.trim() ?: return null) ?: return null
        val (whole, decimals, currency) = match.destructured
        val found = NumberFilter.digits(whole + decimals)
        if (masked.any { NumberFilter.digits(it) == found }) return null
        return Money(NumberFilter.digits(whole), decimals, currency.lowercase())
    }

    internal fun amount(paper: PaperFacts, masked: List<String>): String? =
        money(paper.amount, masked)?.let(::spoken)

    internal fun spoken(money: Money): String {
        val whole = money.whole.toLong().toString()
        val value = if (money.decimals.all { it == '0' }) whole else "$whole.${money.decimals}"
        return when (money.kind) {
            "eur" -> say(R.string.amount_euros, value)
            "usd" -> say(R.string.amount_dollars, value)
            else -> {
                val millimes = money.decimals.padEnd(3, '0').toInt()
                if (millimes == 0) say(R.string.amount_dinars, whole)
                else say(R.string.amount_dinars_millimes, whole, millimes.toString())
            }
        }
    }

    /** The deadline as it is said: a readable date, or the text as printed, cleaned. */
    internal fun deadline(paper: PaperFacts, masked: List<String>): String? =
        parseDate(paper.deadline)?.let(::spoken)
            ?: paper.deadline?.let { NumberFilter.clean(it, masked) }?.takeIf { it.isNotEmpty() }

    private fun spoken(d: Deadline) = "${d.day} ${months[d.month - 1]} ${d.year}"

    /** The day of [millis], as it is said. */
    internal fun day(millis: Long): String {
        val date = Calendar.getInstance(zone).apply { timeInMillis = millis }
        return spoken(
            Deadline(date.get(Calendar.DAY_OF_MONTH), date.get(Calendar.MONTH) + 1, date.get(Calendar.YEAR)),
        )
    }

    private fun iso(d: Deadline) = "%04d-%02d-%02d".format(java.util.Locale.ROOT, d.year, d.month, d.day)

    companion object {
        // The limits of the backend's /ask: a longer request is refused.
        private const val MAX_ASK_QUESTION = 200
        private const val MAX_ASK_TEXT = 600
        private const val MAX_ASK_STEPS = 8
        private const val MAX_LABEL = 60
        private val AMOUNT = Regex(
            """(\d{1,3}(?:[   ]\d{3})+|\d{1,6})(?:[.,](\d{1,3}))?\s*(tnd|dt|dinars?|eur|euros?|€|usd|\$|دينار)?""",
            RegexOption.IGNORE_CASE,
        )
        private val ISO_DATE = Regex("""(\d{4})-(\d{1,2})-(\d{1,2})""")
        private val DMY_DATE = Regex("""(\d{1,2})[/.\-](\d{1,2})[/.\-](\d{4})""")

        /** yyyy-MM-dd or dd/MM/yyyy. Null for anything else. */
        fun parseDate(text: String?): Deadline? {
            val value = text?.trim() ?: return null
            val iso = ISO_DATE.matchEntire(value)?.destructured
            val (day, month, year) = if (iso != null) {
                val (y, m, d) = iso
                Triple(d.toInt(), m.toInt(), y.toInt())
            } else {
                val (d, m, y) = DMY_DATE.matchEntire(value)?.destructured ?: return null
                Triple(d.toInt(), m.toInt(), y.toInt())
            }
            return if (day in 1..31 && month in 1..12) Deadline(day, month, year) else null
        }
    }
}
