package com.example.fahimni

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * On a device, with the real text reader: a fake bill is masked, the masked copy is read again, then sent to
 * the backend (adb reverse). Fake numbers only.
 */
@RunWith(AndroidJUnit4::class)
class MaskingDeviceTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val cin = "01234567"
    private val card = "4111 1111 1111 1111"
    private val rib = "12 345 6789012345678 90"

    private fun masked(): File {
        val photo = File(context.cacheDir, "mask_test.jpg")
        val bitmap = Bitmap.createBitmap(1400, 1300, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(Color.WHITE)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.BLACK; textSize = 46f }
        listOf(
            "SPECIMEN - FAUX DOCUMENT", "STEG  Facture d'electricite", "Client: Personne Exemple",
            "Numero personnel $cin", "Telephone 71 234 567", "Carte $card", "RIB $rib",
            "Montant a payer: 45,200 DT", "Date limite de paiement: 28/12/2026",
        ).forEachIndexed { i, line -> canvas.drawText(line, 80f, 120f + i * 130f, paint) }
        photo.outputStream().use { bitmap.compress(Bitmap.CompressFormat.JPEG, 92, it) }
        bitmap.recycle()

        val out = File(context.cacheDir, "mask_test_masked.jpg")
        val result = SensitiveMasker().mask(photo, out)
        photo.delete()
        assertNotNull("masking failed", result)
        Log.i("MaskingDeviceTest", "hidden labels=${result!!.labels}")
        return out
    }

    private fun read(jpeg: File): String {
        val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
        val bitmap = BitmapFactory.decodeFile(jpeg.path)
        return try {
            Tasks.await(recognizer.process(InputImage.fromBitmap(bitmap, 0))).text
        } finally {
            recognizer.close()
        }
    }

    @Test
    fun numbersAreUnreadableAndTheRestIsNot() {
        val text = read(masked())
        val digits = text.filter { it.isDigit() }
        assertFalse("CIN still readable", digits.contains(cin))
        assertFalse("card still readable", digits.contains(card.filter { it.isDigit() }))
        assertFalse("RIB still readable", digits.contains(rib.filter { it.isDigit() }))
        assertTrue("amount lost", text.contains("45,200"))
        assertTrue("deadline lost", text.contains("28/12/2026"))
        assertTrue("phone lost", digits.contains("71234567"))
    }

    @Test
    fun theAnswerStillGivesAmountAndDeadline() {
        val outcome = BackendClient().read(masked())
        assertTrue("no answer: $outcome", outcome is OnlineOutcome.Answer)
        val fields = (outcome as OnlineOutcome.Answer).fields
        assertNotNull(fields)
        assertTrue("amount ${fields!!.amount}", fields.amount.orEmpty().replace(',', '.').startsWith("45.2"))
        assertEquals("2026-12-28", fields.deadline)
        assertTrue("amount not spoken", outcome.message.contains("45"))
    }
}
