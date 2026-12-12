package com.example.fahimni

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PaperPreprocessorInstrumentedTest {

    @Test
    fun cropsAndFixesLandscapePaperToPortraitUnderMaxLongEdge() {
        // 2400x1800 dark table with a tilted landscape white paper (>25% of frame).
        val input = Bitmap.createBitmap(2400, 1800, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(input)
        canvas.drawColor(Color.rgb(25, 25, 25))

        val paperPath = Path().apply {
            moveTo(300f, 350f)
            lineTo(2050f, 300f)
            lineTo(2100f, 1450f)
            lineTo(260f, 1400f)
            close()
        }
        val paint = Paint().apply { color = Color.rgb(240, 240, 240); style = Paint.Style.FILL }
        canvas.drawPath(paperPath, paint)

        val result = PaperPreprocessor().process(input)
        assertNotSame(input, result)
        assertTrue("Expected portrait orientation, got ${result.width}x${result.height}", result.height >= result.width)
        assertTrue("Expected long edge <= 1600, got ${maxOf(result.width, result.height)}", maxOf(result.width, result.height) <= 1600)

        result.recycle()
        input.recycle()
    }

    @Test
    fun returnsOriginalBitmapWhenNoPaperFound() {
        val input = Bitmap.createBitmap(1200, 1600, Bitmap.Config.ARGB_8888)
        Canvas(input).drawColor(Color.rgb(40, 40, 40))

        val result = PaperPreprocessor().process(input)
        assertSame(input, result)
        assertEquals(1200, result.width)
        assertEquals(1600, result.height)
        input.recycle()
    }

    @Test
    fun returnsOriginalBitmapWhenPaperCoversLessThan25Percent() {
        val input = Bitmap.createBitmap(1000, 1000, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(input)
        canvas.drawColor(Color.BLACK)
        val paint = Paint().apply { color = Color.WHITE; style = Paint.Style.FILL }
        // 300x300 = 9% of frame (< 25%)
        canvas.drawRect(350f, 350f, 650f, 650f, paint)

        val result = PaperPreprocessor().process(input)
        assertSame(input, result)
        input.recycle()
    }
}
