package com.example.fahimni

import java.math.BigDecimal
import java.text.Normalizer

// ---------------------------------------------------------------------------------------------
// "My papers": what is kept about a paper, how it is read out, the totals, and what was said about
// the list. Plain Kotlin, unit-tested. Nothing here is ever logged.
// ---------------------------------------------------------------------------------------------

/**
 * One paper of "my papers": fields only. No photo, no text read from the paper, no blacked out number.
 * [id] names the encrypted record; [savedAt] orders the list; [reminder]: the user asked for reminders.
 */
class SavedPaper(
    val id: String,
    val type: String?,
    val issuer: String?,
    val amount: String?,
    val deadline: String?,  // yyyy-MM-dd, or as printed
    val recap: String,
    val steps: List<String>,
    val savedAt: Long,
    val reminder: Boolean = false,
    val typeLabel: String? = null,  // the backend's Derja name of the type
) {
    override fun toString() = "SavedPaper"

    fun facts() = PaperFacts(
        type, issuer, amount, deadline, date = null, recap = recap, steps = steps, typeLabel = typeLabel,
    )

    fun withReminder(reminder: Boolean) =
        SavedPaper(id, type, issuer, amount, deadline, recap, steps, savedAt, reminder, typeLabel)

    /** The record as it is stored: the names and values of its JSON. */
    fun toFields(): Map<String, Any?> = mapOf(
        "type" to type, "typeLabel" to typeLabel, "issuer" to issuer, "amount" to amount, "deadline" to deadline,
        "recap" to recap, "steps" to steps, "savedAt" to savedAt, "reminder" to reminder,
    )
}

/** Record [id] from its stored values. A record of an earlier version lacks some of them. */
fun savedPaper(id: String, fields: Map<String, Any?>): SavedPaper {
    fun text(name: String) = fields[name] as? String
    fun number(name: String) = (fields[name] as? Number)?.toLong()
    // The first records held the date in three numbers.
    val oldDate = number("year")?.takeIf { it > 0 }?.let {
        "%04d-%02d-%02d".format(java.util.Locale.ROOT, it, number("month") ?: 0, number("day") ?: 0)
    }
    return SavedPaper(
        id = id,
        type = text("type"),
        issuer = text("issuer"),
        amount = text("amount"),
        deadline = text("deadline") ?: oldDate,
        recap = text("recap").orEmpty(),
        steps = (fields["steps"] as? List<*>)?.filterIsInstance<String>().orEmpty(),
        savedAt = number("savedAt") ?: id.substringAfter('_').toLongOrNull() ?: 0L,
        reminder = fields["reminder"] as? Boolean ?: true,  // the first records only existed for reminders
        typeLabel = text("typeLabel"),
    )
}

private const val RECAP_CHARS = 300

/** The first whole sentences of [text] that fit in [RECAP_CHARS] characters. */
fun shortRecap(text: String): String {
    if (text.length <= RECAP_CHARS) return text
    val head = text.take(RECAP_CHARS)
    val end = head.indexOfLast { it == '.' || it == '!' || it == '?' || it == '؟' }
    return if (end > 0) head.take(end + 1) else head.substringBeforeLast(' ')
}

/** True if the answered paper has something worth keeping. Medical and identity papers are never stored. */
fun canKeep(paper: PaperFacts?): Boolean = paper != null && !paper.refused &&
    (paper.issuer != null || paper.amount != null || paper.deadline != null)

fun newestFirst(papers: List<SavedPaper>): List<SavedPaper> =
    papers.sortedWith(compareByDescending<SavedPaper> { it.savedAt }.thenByDescending { it.id })

/** What is stored for [paper]: the same cleaning as for /ask. [masked] is what was blacked out. */
fun PaperSpeaker.record(id: String, paper: PaperFacts, masked: List<String>, savedAt: Long): SavedPaper {
    val clean = askRequest("", paper, masked)
    return SavedPaper(
        id, clean.type, clean.issuer, clean.amount, clean.deadline, shortRecap(clean.recap), clean.steps, savedAt,
        typeLabel = cleanLabel(paper.typeLabel),
    )
}

/** "فاتورة ماء، الصوناد، 45 دينار، آخر أجل 20 ديسمبر 2026" (and "فات" when the date has passed). */
fun PaperSpeaker.line(paper: SavedPaper): String {
    val facts = paper.facts()
    val parts = mutableListOf(typeLabel(facts))
    issuerName(facts, emptyList())?.let { parts += it }
    amount(facts, emptyList())?.let { parts += it }
    if (!isReceipt(facts)) {
        deadline(facts, emptyList())?.let {
            parts += say(R.string.line_deadline, it)
            if (isPassed(facts)) parts += say(R.string.line_passed)
        }
    }
    return parts.joinToString("، ")
}

/** What TalkBack says for the photo of a saved paper: type, issuer and a date. */
fun PaperSpeaker.photoDescription(paper: SavedPaper): String {
    val facts = paper.facts()
    val parts = mutableListOf(say(R.string.photo_of, typeLabel(facts)))
    issuerName(facts, emptyList())?.let { parts += say(R.string.photo_from, it) }
    // The deadline; without one (and on a receipt, where there is none), the day it was saved.
    val deadline = if (isReceipt(facts)) null else deadline(facts, emptyList())
    parts += if (deadline != null) say(R.string.line_deadline, deadline)
    else say(R.string.photo_saved_on, day(paper.savedAt))
    return parts.joinToString("، ")
}

/** The count, then each paper with its number, then how to choose. [papers] are already in list order. */
fun PaperSpeaker.papersList(papers: List<SavedPaper>): String {
    if (papers.isEmpty()) return say(R.string.papers_none)
    val count = when (papers.size) {
        1 -> say(R.string.papers_one)
        2 -> say(R.string.papers_two)
        else -> say(R.string.papers_many, papers.size.toString())
    }
    val items = papers.mapIndexed { index, paper -> say(R.string.papers_item, (index + 1).toString(), line(paper)) }
    return (listOf(count) + items + say(R.string.papers_hint)).joinToString(" ")
}

/** A chosen paper is read again: its saved answer, or the fields when the date has passed since. */
fun PaperSpeaker.replay(paper: SavedPaper): String {
    val facts = paper.facts()
    return if (paper.recap.isBlank() || isPassed(facts)) summary(facts).replace("\n", " ") else paper.recap
}

private fun dayKey(d: Deadline) = d.year * 10_000 + d.month * 100 + d.day

/** The nearest deadline still ahead (today counts), then the passed ones, labelled as passed. */
fun PaperSpeaker.nextDeadline(papers: List<SavedPaper>): String {
    val dated = papers.filterNot { isReceipt(it.facts()) }
        .mapNotNull { paper -> PaperSpeaker.parseDate(paper.deadline)?.let { paper to dayKey(it) } }
        .sortedBy { it.second }
    if (dated.isEmpty()) return say(R.string.next_no_date)
    val (passed, ahead) = dated.partition { isPassed(it.first.facts()) }
    fun lines(list: List<Pair<SavedPaper, Int>>) = list.joinToString("؛ ") { line(it.first) }
    val sentences = mutableListOf(
        if (ahead.isEmpty()) say(R.string.next_none)
        else say(R.string.next_deadline, lines(ahead.filter { it.second == ahead.first().second })),
    )
    if (passed.isNotEmpty()) sentences += say(R.string.next_passed, lines(passed))
    return sentences.joinToString(" ")
}

/** The sum of the saved amounts (receipts are paid), and how much of it has a passed deadline. */
fun PaperSpeaker.totalDue(papers: List<SavedPaper>): String {
    val bills = papers.filterNot { isReceipt(it.facts()) }
    val priced = bills.mapNotNull { paper -> money(paper.amount, emptyList())?.let { paper to it } }
    val unpriced = bills.size - priced.size
    val sentences = mutableListOf<String>()
    if (priced.isEmpty()) {
        sentences += say(R.string.total_none)
    } else {
        sentences += say(R.string.total_due, sum(priced.map { it.second }))
        val passed = priced.filter { isPassed(it.first.facts()) }
        if (passed.isNotEmpty()) sentences += say(R.string.total_passed, sum(passed.map { it.second }))
    }
    if (unpriced > 0) sentences += say(R.string.total_unpriced, unpriced.toString())
    return sentences.joinToString(" ")
}

/** Each currency is added up on its own. */
private fun PaperSpeaker.sum(amounts: List<PaperSpeaker.Money>): String =
    amounts.groupBy { it.kind }.map { (kind, list) ->
        val total = list.fold(BigDecimal.ZERO) { acc, m -> acc + BigDecimal("${m.whole}.${m.decimals.ifEmpty { "0" }}") }
        val millimes = total.remainder(BigDecimal.ONE).movePointRight(3).toInt()
        spoken(PaperSpeaker.Money(total.toBigInteger().toString(), "%03d".format(java.util.Locale.ROOT, millimes), kind))
    }.joinToString(" و ")

// ---- What was said about the list ----------------------------------------------------------

/** A request the backend has no intent for: a paper chosen by its number, or a deletion. */
sealed interface ListRequest {
    data class Open(val number: Int) : ListRequest

    /** [number] null: "delete it", without saying which. */
    data class Delete(val number: Int?) : ListRequest

    data object DeleteAll : ListRequest
}

private const val LAST = -1

private val NUMBER_WORDS: Map<String, Int> = listOf(
    "واحد وحده اول الاول اولي الاولي لولي اللولي لولا",
    "زوز ثنين اثنين تنين ثاني الثاني ثانيه الثانيه تانيه التانيه الزوز",
    "ثلاثه تلاثه ثالث الثالث ثالثه الثالثه تالته التالته",
    "اربعه رابع الرابع رابعه الرابعه",
    "خمسه خامس الخامس خامسه الخامسه",
    "سته سادس السادس سادسه السادسه",
    "سبعه سابع السابع سابعه السابعه",
    "ثمانيه تمانيه تمنيه ثامن الثامن ثامنه الثامنه",
    "تسعه تاسع التاسع تاسعه التاسعه",
    "عشره عاشر العاشر عاشره العاشره",
).flatMapIndexed { index, words -> words.split(" ").map { it to index + 1 } }.toMap() +
    listOf("الاخيره", "اخيره", "الاخر", "الاخرانيه", "الاخراني").associateWith { LAST }

private val DELETE_WORDS = setOf("فسخ", "فسخها", "نحي", "نحيها")

/** Words without vowel marks or punctuation, with alef, ya and ta marbuta in one form. */
private fun plainWords(text: String): List<String> =
    Normalizer.normalize(text, Normalizer.Form.NFD)
        .replace(Regex("[\\p{M}ـ]"), "")
        .replace('ى', 'ي').replace('ة', 'ه')
        .split(Regex("[^\\p{L}\\p{Nd}]+"))
        .filter { it.isNotEmpty() }

/** Null if the transcript says neither a number of the list (1 to [count]) nor to delete something. */
fun listRequest(transcript: String, count: Int): ListRequest? {
    val words = plainWords(transcript)
    val numbers = words.mapNotNull { word ->
        NUMBER_WORDS[word]?.let { if (it == LAST) count else it }
            ?: NumberFilter.digits(word).takeIf { it.length == word.length }?.toIntOrNull()
    }.distinct()
    val number = numbers.singleOrNull()?.takeIf { it in 1..count }
    if (words.any { it.startsWith("امسح") || it in DELETE_WORDS }) {
        if (words.any { it == "الكل" || it == "كل" }) return ListRequest.DeleteAll
        // A number that is not in the list deletes nothing.
        return if (numbers.isNotEmpty() && number == null) null else ListRequest.Delete(number)
    }
    return number?.let { ListRequest.Open(it) }
}
