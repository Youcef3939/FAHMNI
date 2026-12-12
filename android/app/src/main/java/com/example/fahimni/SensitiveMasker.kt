package com.example.fahimni

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.media.ExifInterface
import android.util.Log
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import java.io.File
import java.io.FileOutputStream
import java.text.Normalizer

// ---------------------------------------------------------------------------------------------
// Detection: plain Kotlin (no Android types), so it can be unit-tested.
// ---------------------------------------------------------------------------------------------

enum class SensitiveLabel { RIB, CARD, CIN, NUMBER }

data class Box(val left: Int, val top: Int, val right: Int, val bottom: Int) {
    val height get() = bottom - top
}

class Word(val text: String, val box: Box)

class TextLine(val words: List<Word>) {
    val text get() = words.joinToString(" ") { it.text }
}

/** A sensitive value. [value] stays in memory only: toString() never shows it (so it cannot reach logs). */
class Finding(val label: SensitiveLabel, val value: String, val boxes: List<Box>) {
    override fun toString() = "Finding($label)"
}

object SensitiveDetector {

    private val keywordRegex =
        Regex("""\b(rib|iban|carte|code|mot\s+de\s+passe|solde)\b""")
    private val cinKeywordRegex = Regex("""\b(cin|c\.i\.n|id|identite)\b""")
    private val phoneWords = """(tel|telephone|gsm|fax|mobile|portable|phone|whatsapp|appel|appelez|contact)"""
    private val phoneKeywordRegex = Regex("""\b$phoneWords\b""")
    private val phoneLabelLineRegex = Regex("""^\W*$phoneWords\W*$""")  // a line that is only the label
    private val amountKeywordRegex = Regex("""\b(montant|total|a\s+payer|net|prix|somme|ttc)\b""")
    private val currencyRegex = Regex("""^(dt|tnd|d\.t\.?|dinars?|millimes?)\W*$""")

    /** A digit word, maybe stuck to its label or punctuation ("CIN:01234567"). Group 1: the digits. */
    private val labelledNumberRegex = Regex(
        """^(?:(?:cin|c\.i\.n\.?|id|n[°ºo]\.?)[:.\-]?|[:;#(\[])*(\d[\d\-–]*)[.,;:)\]]*$""",
        RegexOption.IGNORE_CASE,
    )
    private val decimalRegex = Regex("""^\d+[.,]\d{2,3}\D*$""")
    private val fullDateRegex = Regex("""^\D*\d{1,2}[/.\-]\d{1,2}[/.\-]\d{4}\D*$""")

    /** [lines] are in reading order. */
    fun find(lines: List<TextLine>): List<Finding> {
        val findings = mutableListOf<Finding>()
        for ((index, line) in lines.withIndex()) {
            // A written date (28-12-2026) is never one of these numbers, even next to a CIN.
            val used = BooleanArray(line.words.size) { fullDateRegex.matches(line.words[it].text) }

            // RIB: 20 digits, spaces or dashes allowed between groups.
            findRuns(line, 20, used, { true }) { value, boxes ->
                findings += Finding(SensitiveLabel.RIB, value, boxes)
            }
            // Card: 16 digits, only if the Luhn check passes.
            findRuns(line, 16, used, ::luhnValid) { value, boxes ->
                findings += Finding(SensitiveLabel.CARD, value, boxes)
            }
            // CIN: 8 digits, only with CIN / ID / Identité on this line or the previous one.
            val cinWord = cinKeywordRegex.containsMatchIn(normalize(line.text)) ||
                (index > 0 && cinKeywordRegex.containsMatchIn(normalize(lines[index - 1].text)))
            if (cinWord) {
                findRuns(line, 8, used, { true }) { value, boxes ->
                    findings += Finding(SensitiveLabel.CIN, value, boxes)
                }
                line.words.forEachIndexed { i, word ->  // "CIN:01234567" read as one word
                    val digits = numberIn(word.text) ?: return@forEachIndexed
                    if (!used[i] && digits.length == 8) {
                        used[i] = true
                        findings += Finding(SensitiveLabel.CIN, digits, listOf(word.box))
                    }
                }
            }
            // Any other digits on a line with RIB, IBAN, Carte, Code, Mot de passe or Solde.
            val keyword = keywordRegex.find(normalize(line.text))?.value
            if (keyword != null) {
                // A date is never such a number, and the amount to pay stays readable.
                val rest = line.words.indices.filter { i ->
                    !used[i] && line.words[i].text.any { it.isDigit() } && !isAmountToPay(line, i)
                }
                if (rest.isNotEmpty()) {
                    rest.forEach { used[it] = true }
                    val label = when {
                        keyword == "rib" || keyword == "iban" -> SensitiveLabel.RIB
                        keyword == "carte" -> SensitiveLabel.CARD
                        else -> SensitiveLabel.NUMBER
                    }
                    findings += Finding(
                        label,
                        rest.joinToString(" ") { line.words[it].text },
                        rest.map { line.words[it].box },
                    )
                }
            }
            // Any other 8-digit number that could be a CIN: not a phone number, a date or an amount.
            findStandalone(lines, index, used) { value, boxes ->
                findings += Finding(SensitiveLabel.NUMBER, value, boxes)
            }
        }
        return findings
    }

    /**
     * Every number of exactly 8 digits that is not part of a longer one: one word, or neighbouring digit
     * words that hold 8 digits together. In doubt it is hidden; phone numbers, dates and amounts are not.
     */
    private fun findStandalone(
        lines: List<TextLine>,
        index: Int,
        used: BooleanArray,
        onMatch: (value: String, boxes: List<Box>) -> Unit,
    ) {
        val words = lines[index].words
        val numbers = words.indices.map { if (used[it]) null else numberIn(words[it].text) }
        var start = 0
        while (start < words.size) {
            if (numbers[start] == null) { start++; continue }
            var end = start
            while (end + 1 < words.size && numbers[end + 1] != null) end++
            val run = start..end
            val together = run.joinToString("") { numbers[it]!! }
            val candidates = if (together.length == 8) listOf(run) else run.map { it..it }
            for (candidate in candidates) {
                val digits = candidate.joinToString("") { numbers[it]!! }
                if (digits.length != 8 || isDate(digits) || isPhone(lines, index, candidate.first, digits) ||
                    isAmount(lines[index], candidate.last)
                ) continue
                candidate.forEach { used[it] = true }
                onMatch(digits, candidate.map { words[it].box })
            }
            start = end + 1
        }
    }

    /** The digits of a number word, or null if the word is something else (a reference with letters). */
    private fun numberIn(text: String): String? =
        labelledNumberRegex.find(text)?.groupValues?.get(1)?.filter { it.isDigit() }

    /** ddMMyyyy or yyyyMMdd. */
    private fun isDate(digits: String): Boolean {
        fun valid(day: String, month: String, year: String) =
            day.toInt() in 1..31 && month.toInt() in 1..12 && year.toInt() in 1900..2099
        return valid(digits.substring(0, 2), digits.substring(2, 4), digits.substring(4)) ||
            valid(digits.substring(6), digits.substring(4, 6), digits.substring(0, 4))
    }

    /**
     * Said to be a phone number (label or +216), or starting like one: Tunisian numbers start with 2 to 5 or
     * 7 to 9, while a CIN starts with 0 or 1.
     */
    private fun isPhone(lines: List<TextLine>, index: Int, first: Int, digits: String): Boolean {
        if (digits.first() in "2345789") return true
        val line = lines[index]
        if (phoneKeywordRegex.containsMatchIn(normalize(line.text))) return true
        if (index > 0 && phoneLabelLineRegex.containsMatchIn(normalize(lines[index - 1].text))) return true
        return first > 0 && line.words[first - 1].text.contains("216")
    }

    /** On a line about an amount, or followed by the currency. */
    private fun isAmount(line: TextLine, last: Int): Boolean =
        amountKeywordRegex.containsMatchIn(normalize(line.text)) ||
            line.words.getOrNull(last + 1)?.let { currencyRegex.containsMatchIn(normalize(it.text)) } == true

    /** An amount with decimals or a currency, on a line that says it is what has to be paid. */
    private fun isAmountToPay(line: TextLine, i: Int): Boolean =
        amountKeywordRegex.containsMatchIn(normalize(line.text)) &&
            (decimalRegex.matches(line.words[i].text) ||
                line.words.getOrNull(i + 1)?.let { currencyRegex.containsMatchIn(normalize(it.text)) } == true)

    /**
     * Looks for consecutive digit words (dash words allowed in between) holding exactly [target]
     * digits and accepted by [accept]. Words already [used] are skipped; matches are marked used.
     */
    private fun findRuns(
        line: TextLine,
        target: Int,
        used: BooleanArray,
        accept: (String) -> Boolean,
        onMatch: (value: String, boxes: List<Box>) -> Unit,
    ) {
        val words = line.words
        var start = 0
        while (start < words.size) {
            if (used[start] || !isDigitWord(words[start].text)) { start++; continue }
            val digits = StringBuilder()
            var end = start
            var matched = false
            while (end < words.size && !used[end] && (isDigitWord(words[end].text) || isDash(words[end].text))) {
                digits.append(words[end].text.filter { it.isDigit() })
                if (digits.length == target && isDigitWord(words[end].text) && accept(digits.toString())) {
                    matched = true
                    break
                }
                if (digits.length > target) break
                end++
            }
            if (matched) {
                val boxes = (start..end).filter { isDigitWord(words[it].text) }.map { words[it].box }
                (start..end).forEach { used[it] = true }
                onMatch(digits.toString(), boxes)
                start = end + 1
            } else {
                start++
            }
        }
    }

    private fun isDigitWord(text: String) =
        text.any { it.isDigit() } && text.all { it.isDigit() || it == '-' || it == '–' }

    private fun isDash(text: String) = text.isNotEmpty() && text.all { it == '-' || it == '–' }

    /** Luhn check (card numbers). */
    fun luhnValid(digits: String): Boolean {
        if (digits.isEmpty() || !digits.all { it.isDigit() }) return false
        var sum = 0
        for ((i, c) in digits.reversed().withIndex()) {
            var d = c.digitToInt()
            if (i % 2 == 1) {
                d *= 2
                if (d > 9) d -= 9
            }
            sum += d
        }
        return sum % 10 == 0
    }

    /** Lower case, accents removed, so "Identité" matches "identite". */
    private fun normalize(text: String) =
        Normalizer.normalize(text.lowercase(), Normalizer.Form.NFD).replace(Regex("\\p{M}+"), "")
}

// ---------------------------------------------------------------------------------------------
// Masking: reads the photo, finds sensitive values, paints them black on a copy, saves the copy.
// ---------------------------------------------------------------------------------------------

/**
 * Hides sensitive numbers on the phone, before anything is uploaded.
 * The original photo is never changed and never meant to be uploaded: only the masked copy is.
 * Values are never logged.
 */
class SensitiveMasker(
    private val preprocessor: PaperPreprocessor? = null,
) {

    /** [maskedFile] is the JPEG to upload. [findings] hold the real values: keep them in memory only. */
    class Result(val maskedFile: File, val findings: List<Finding>) {
        val labels: List<SensitiveLabel> get() = findings.map { it.label }.distinct()
    }

    /** Returns null if anything fails: then there is no masked file, so nothing can be uploaded. */
    fun mask(photo: File, output: File): Result? {
        val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
        var bitmap: Bitmap? = null
        try {
            val decoded = decodeUpright(photo) ?: return null
            // Crop, deskew, orient, and enhance on-device before OCR masking and upload.
            val activePreprocessor = preprocessor ?: PaperPreprocessor(debugDir = output.parentFile)
            val preprocessed = activePreprocessor.process(decoded)
            if (preprocessed !== decoded) decoded.recycle()
            bitmap = if (preprocessed.isMutable) {
                preprocessed
            } else {
                preprocessed.copy(Bitmap.Config.ARGB_8888, true).also { preprocessed.recycle() }
            }
            val text = Tasks.await(recognizer.process(InputImage.fromBitmap(bitmap, 0)))
            val findings = SensitiveDetector.find(toLines(text))

            val canvas = Canvas(bitmap)
            val paint = Paint().apply { color = Color.BLACK; style = Paint.Style.FILL }
            for (finding in findings) {
                for (box in finding.boxes) {
                    val pad = maxOf(PAD_MIN_PX, (box.height * PAD_FRACTION).toInt())
                    canvas.drawRect(
                        (box.left - pad).toFloat(), (box.top - pad).toFloat(),
                        (box.right + pad).toFloat(), (box.bottom + pad).toFloat(), paint,
                    )
                }
            }
            val saved = FileOutputStream(output).use { bitmap.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, it) }
            if (!saved) { output.delete(); return null }

            val result = Result(output, findings)
            Log.d(TAG, "Masked ${findings.size} value(s): ${result.labels}")  // labels only
            return result
        } catch (e: Exception) {
            Log.w(TAG, "Masking failed: ${e.javaClass.simpleName}")
            output.delete()
            return null
        } finally {
            recognizer.close()
            bitmap?.recycle()
        }
    }

    /** Decodes a mutable bitmap (not larger than [MAX_SIDE_PX]), turned upright using the EXIF tag. */
    private fun decodeUpright(file: File): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.path, bounds)
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / sample > MAX_SIDE_PX) sample *= 2
        val options = BitmapFactory.Options().apply { inSampleSize = sample; inMutable = true }
        val decoded = BitmapFactory.decodeFile(file.path, options) ?: return null

        val degrees = when (ExifInterface(file.path)
            .getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)) {
            ExifInterface.ORIENTATION_ROTATE_90 -> 90f
            ExifInterface.ORIENTATION_ROTATE_180 -> 180f
            ExifInterface.ORIENTATION_ROTATE_270 -> 270f
            else -> 0f
        }
        if (degrees == 0f) return decoded
        val rotated = Bitmap.createBitmap(
            decoded, 0, 0, decoded.width, decoded.height, Matrix().apply { postRotate(degrees) }, true,
        )
        if (rotated !== decoded) decoded.recycle()
        if (rotated.isMutable) return rotated
        return rotated.copy(Bitmap.Config.ARGB_8888, true).also { rotated.recycle() }
    }

    /** ML Kit result as plain lines of words. A word without its own box uses its line's box. */
    private fun toLines(text: Text): List<TextLine> =
        text.textBlocks.flatMap { block ->
            block.lines.map { line ->
                TextLine(line.elements.mapNotNull { element ->
                    val rect = element.boundingBox ?: line.boundingBox ?: return@mapNotNull null
                    Word(element.text, Box(rect.left, rect.top, rect.right, rect.bottom))
                })
            }
        }

    private companion object {
        const val TAG = "SensitiveMasker"
        const val MAX_SIDE_PX = 3000
        const val JPEG_QUALITY = PaperPreprocessor.JPEG_QUALITY
        const val PAD_MIN_PX = 4          // black boxes are a little bigger than the text
        const val PAD_FRACTION = 0.2f     // ... by 20% of the text height
    }
}
