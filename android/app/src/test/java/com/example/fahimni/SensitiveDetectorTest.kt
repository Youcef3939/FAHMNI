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

    private fun hidden(vararg lines: String) = SensitiveDetector.find(lines.map { line(it) })

    @Test
    fun an_8_digit_cin_is_hidden_even_without_a_keyword() {
        assertEquals(listOf(SensitiveLabel.NUMBER), hidden("01234567").map { it.label })
        assertEquals(listOf("09876543"), hidden("Mr Exemple 09 876 543").map { it.value })
        assertEquals(listOf(SensitiveLabel.CIN), hidden("CIN:01234567").map { it.label })
        // Near the keyword it is always hidden, whatever it looks like.
        assertEquals(listOf(SensitiveLabel.CIN), hidden("CIN 98123456").map { it.label })
        assertEquals(listOf(SensitiveLabel.CIN), hidden("Carte d'identité 12122001").map { it.label })
    }

    @Test
    fun a_phone_number_stays() {
        assertTrue(hidden("98123456").isEmpty())
        assertTrue(hidden("Service client 71 234 567").isEmpty())
        assertTrue(hidden("Tél : 12345678").isEmpty())
        assertTrue(hidden("+216 12345678").isEmpty())
    }

    @Test
    fun a_date_stays() {
        assertTrue(hidden("12122026").isEmpty())
        assertTrue(hidden("Date limite 12-12-2026").isEmpty())
        assertTrue(hidden("Echeance 20261212").isEmpty())
        assertTrue(hidden("Solde a regler avant le 20/12/2026").isEmpty())
    }

    @Test
    fun an_amount_stays() {
        assertTrue(hidden("10000000 DT").isEmpty())
        assertTrue(hidden("Montant 12345600").isEmpty())
        assertTrue(hidden("Montant à payer 45,200 DT").isEmpty())
        // On a line whose other numbers are hidden, the amount still stays.
        assertEquals(listOf("004411"), hidden("Code 004411 Montant 45,200 DT").map { it.value })
        assertEquals(1, hidden("Solde 1234,500 DT").size)  // a balance, not an amount to pay
    }

    @Test
    fun a_bill_reference_is_hidden_only_if_it_could_be_a_cin() {
        assertEquals(1, hidden("Référence 10457788").size)  // 8 digits alone: hidden, in doubt
        assertTrue(hidden("Référence FAC-10457788").isEmpty())  // letters: not a CIN
        assertTrue(hidden("Référence 1045778812345").isEmpty())  // longer than 8
        assertTrue(hidden("Référence 1045 7788 1234").isEmpty())
    }

    @Test
    fun a_bill_keeps_its_amount_and_deadline() {
        val bill = listOf(
            "Facture STEG N° 2026-00417", "Tél 71 234 567", "CIN 01234567", "28-12-2026",
            "Total à payer : 45,200 DT", "Date limite de paiement 28/12/2026", "28122026",
        ).map { line(it) }
        val boxes = SensitiveDetector.find(bill).flatMap { it.boxes }
        assertEquals(1, boxes.size)  // the CIN only
    }
}

