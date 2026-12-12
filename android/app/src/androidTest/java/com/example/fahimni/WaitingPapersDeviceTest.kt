package com.example.fahimni

import android.Manifest
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.SystemClock
import android.view.KeyEvent
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * End to end on a device: a paper waits (encrypted), the app is only opened, nothing is touched.
 * Run one method at a time with `am instrument`, so that the app and its saved papers stay installed:
 * [isSentFromTheCameraScreen] with the backend reachable (adb reverse), [waitsWhileTheBackendIsDown] without.
 */
@RunWith(AndroidJUnit4::class)
class WaitingPapersDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context: Context = instrumentation.targetContext
    private val store = WaitingPapers(context)
    private val id = "device_test_paper"

    private fun waits() = store.files().any { it.nameWithoutExtension == id }

    @Before
    fun aPaperWaits() {
        // The app sends nothing while it is not on screen.
        listOf("input keyevent KEYCODE_WAKEUP", "wm dismiss-keyguard").forEach {
            instrumentation.uiAutomation.executeShellCommand(it).close()
        }
        listOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO).forEach {
            instrumentation.uiAutomation.grantRuntimePermission(context.packageName, it)
        }
        context.getSharedPreferences("fahimni", Context.MODE_PRIVATE).edit()
            .putBoolean("consent_process", true).commit()
        val photo = File(context.cacheDir, "device_test.jpg")
        fakeBill(photo)
        assertTrue("the paper must be stored", store.save(photo, id) != null)
        photo.delete()
    }

    @After
    fun removeOnlyThisPaper() = store.delete(id)

    @Test
    fun isSentFromTheCameraScreen() {
        ActivityScenario.launch(MainActivity::class.java).use {
            val end = SystemClock.elapsedRealtime() + 90_000
            while (waits() && SystemClock.elapsedRealtime() < end) SystemClock.sleep(500)
            assertTrue("still waiting after 90 s", !waits())
            SystemClock.sleep(8_000)  // the save question
            instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_VOLUME_DOWN)  // no: then the help is played
            SystemClock.sleep(15_000)
        }
    }

    @Test
    fun waitsWhileTheBackendIsDown() {
        ActivityScenario.launch(MainActivity::class.java).use {
            SystemClock.sleep(30_000)
            assertTrue("the paper must be kept", waits())
        }
    }

    private fun fakeBill(out: File) {
        val bitmap = Bitmap.createBitmap(1240, 900, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(Color.WHITE)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.BLACK; textSize = 48f }
        listOf(
            "SPECIMEN - FAUX DOCUMENT", "STEG", "Facture d'electricite", "Client: Personne Exemple",
            "Montant a payer: 45,200 DT", "Date limite de paiement: 28/12/2026",
        ).forEachIndexed { i, line -> canvas.drawText(line, 80f, 120f + i * 110f, paint) }
        out.outputStream().use { bitmap.compress(Bitmap.CompressFormat.JPEG, 92, it) }
        bitmap.recycle()
    }
}
