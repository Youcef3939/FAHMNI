package com.example.fahimni

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Fake numbers only. */
class SensitiveDetectorTest {

    /** A line made of words split on spaces, each with a fake box. */
    private fun line(text: String) = TextLine(
        text.split(" ").mapIndexed { i, w -> Word(w, Box(i * 10, 0, i * 10 + 9, 10)) }
    )

    @Test
    fun rib_with_groups_is_found() {
        val findings = SensitiveDetector.find(listOf(line("RIB : 12 345 6789012345678 90")))
        assertEquals(1, findings.size)
        assertEquals(SensitiveLabel.RIB, findings[0].label)
        assertEquals(20, findings[0].value.length)
        assertEquals(4, findings[0].boxes.size)  // one box per group of digits, not the ":" or "RIB"
    }

    @Test
    fun rib_with_dashes_is_found() {
        val findings = SensitiveDetector.find(listOf(line("12-345-6789012345678-90")))
        assertEquals(listOf(SensitiveLabel.RIB), findings.map { it.label })
    }

    @Test
    fun card_is_found_only_if_luhn_passes() {
        val good = SensitiveDetector.find(listOf(line("4111 1111 1111 1111")))
        assertEquals(listOf(SensitiveLabel.CARD), good.map { it.label })
        assertEquals(4, good[0].boxes.size)

        val bad = SensitiveDetector.find(listOf(line("4111 1111 1111 1112")))
        assertTrue(bad.isEmpty())
        assertTrue(SensitiveDetector.luhnValid("4111111111111111"))
        assertFalse(SensitiveDetector.luhnValid("4111111111111112"))
    }

    @Test
    fun cin_needs_the_keyword_on_the_same_or_previous_line() {
        val sameLine = SensitiveDetector.find(listOf(line("N° CIN 12345678")))
        assertEquals(listOf(SensitiveLabel.CIN), sameLine.map { it.label })

        val previousLine = SensitiveDetector.find(listOf(line("Identité"), line("12345678")))
        assertEquals(listOf(SensitiveLabel.CIN), previousLine.map { it.label })

        val noKeyword = SensitiveDetector.find(listOf(line("Tel"), line("12345678")))
        assertTrue(noKeyword.isEmpty())
    }
}
