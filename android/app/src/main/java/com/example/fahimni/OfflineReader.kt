package com.example.fahimni

import android.graphics.BitmapFactory
import android.util.Log
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import java.io.File
import java.math.BigDecimal
import java.text.Normalizer

// ---------------------------------------------------------------------------------------------
// Level 1 offline read: regular expressions on the recognized text. Plain Kotlin, unit-tested.
// Nothing here is ever logged with its value.
// ---------------------------------------------------------------------------------------------

enum class Issuer { STEG, SONEDE }

/** A date, as read from the paper. toString() never shows it. */
class Deadline(val day: Int, val month: Int, val year: Int) {
    override fun toString() = "Deadline"
}

/** What was found on the paper. [amount] is the text as written, for example "125,500". */
class OfflineFacts(val amount: String?, val deadline: Deadline?, val issuer: Issuer?) {
    val isEmpty get() = amount == null && deadline == null && issuer == null

    /** Safe for logs: says only what was found, never the values. */
    override fun toString() = "OfflineFacts(amount=${amount != null}, deadline=${deadline != null}, issuer=$issuer)"
}

object OfflineExtractor {

    // Number followed by DT, TND or dinar(s). "1 250,500 DT", "125.500 TND", "45 dinars".
    private val amountRegex =
        Regex("""(?<!\d)(\d{1,3}(?:[  ]\d{3})+|\d+)(?:[.,](\d{1,3}))?\s*(?:dt|tnd|dinars?)\b""")

    private const val MONTHS = "janvier|fevrier|mars|avril|mai|juin|juillet|aout|septembre|octobre|novembre|decembre"
    private val monthNames = MONTHS.split("|")

    // A keyword (Echéance, Date limite, avant le), then dd/mm/yyyy or "20 décembre 2026".
    private val deadlineRegex = Regex(
        """(?:echeance|date\s+limite|avant\s+le)\D{0,40}?""" +
            """(?:(\d{1,2})[/.\-](\d{1,2})[/.\-](\d{4}|\d{2})|(\d{1,2})\s+($MONTHS)\s+(\d{4}))"""
    )

    private val stegRegex = Regex("""\bsteg\b""")
    private val sonedeRegex = Regex("""\bsonede\b""")

    fun extract(text: String): OfflineFacts {
        val t = normalize(text)
        return OfflineFacts(amount = findAmount(t), deadline = findDeadline(t), issuer = findIssuer(t))
    }

    /** With several amounts, the largest one (usually the total). */
    private fun findAmount(t: String): String? {
        var best: BigDecimal? = null
        var bestText: String? = null
        for (m in amountRegex.findAll(t)) {
            val whole = m.groupValues[1].filter { it.isDigit() }
            val decimals = m.groupValues[2]
            val value = BigDecimal(if (decimals.isEmpty()) whole else "$whole.$decimals")
            if (best == null || value > best) {
                best = value
                bestText = if (decimals.isEmpty()) whole else "$whole,$decimals"
            }
        }
        return bestText
    }

    /** The first valid date that follows one of the keywords. */
    private fun findDeadline(t: String): Deadline? {
        for (m in deadlineRegex.findAll(t)) {
            val g = m.groupValues
            val deadline = if (g[1].isNotEmpty()) {
                val year = g[3].toInt().let { if (g[3].length == 2) 2000 + it else it }
                build(g[1].toInt(), g[2].toInt(), year)
            } else {
                build(g[4].toInt(), monthNames.indexOf(g[5]) + 1, g[6].toInt())
            }
            if (deadline != null) return deadline
        }
        return null
    }

    private fun build(day: Int, month: Int, year: Int) =
        if (day in 1..31 && month in 1..12) Deadline(day, month, year) else null

    private fun findIssuer(t: String) = when {
        stegRegex.containsMatchIn(t) -> Issuer.STEG
        sonedeRegex.containsMatchIn(t) -> Issuer.SONEDE
        else -> null
    }

    /** Lower case, accents removed: "Échéance" becomes "echeance". */
    private fun normalize(text: String) =
        Normalizer.normalize(text.lowercase(), Normalizer.Form.NFD).replace(Regex("\\p{M}+"), "")
}

// ---------------------------------------------------------------------------------------------
// Reading the masked photo on the phone.
// ---------------------------------------------------------------------------------------------

object OfflineReader {
    private const val TAG = "OfflineReader"
    private const val MAX_SIDE_PX = 3000

    /** Reads the masked photo with ML Kit (Latin) and extracts the facts. Null if reading fails. */
    fun read(maskedPhoto: File): OfflineFacts? {
        val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
        try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(maskedPhoto.path, bounds)
            var sample = 1
            while (maxOf(bounds.outWidth, bounds.outHeight) / sample > MAX_SIDE_PX) sample *= 2
            val bitmap = BitmapFactory.decodeFile(
                maskedPhoto.path, BitmapFactory.Options().apply { inSampleSize = sample }
            ) ?: return null
            try {
                val text = Tasks.await(recognizer.process(InputImage.fromBitmap(bitmap, 0)))
                val facts = OfflineExtractor.extract(text.text)
                Log.d(TAG, "Offline read: $facts")  // what was found, never the values
                return facts
            } finally {
                bitmap.recycle()
            }
        } catch (e: Exception) {
            Log.w(TAG, "Offline read failed: ${e.javaClass.simpleName}")
            return null
        } finally {
            recognizer.close()
        }
    }
}
