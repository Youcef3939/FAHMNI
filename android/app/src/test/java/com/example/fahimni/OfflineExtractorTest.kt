package com.example.fahimni

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Fake values only. */
class OfflineExtractorTest {

    @Test
    fun amount_with_comma_dot_and_spaces() {
        assertEquals("125,500", OfflineExtractor.extract("Total à payer : 125,500 DT").amount)
        assertEquals("125,500", OfflineExtractor.extract("Montant 125.500 TND").amount)
        assertEquals("1250,500", OfflineExtractor.extract("Net : 1 250,500 dt").amount)
        assertEquals("45", OfflineExtractor.extract("Frais 45 dinars").amount)
    }

    @Test
    fun amount_is_not_confused_with_a_number_before_it() {
        assertEquals("125,500", OfflineExtractor.extract("Facture 2026 125,500 DT").amount)
    }

    @Test
    fun largest_amount_wins_and_no_unit_means_no_amount() {
        assertEquals("300,000", OfflineExtractor.extract("Timbre 1,000 DT\nTotal 300,000 DT").amount)
        assertNull(OfflineExtractor.extract("Facture numéro 123456").amount)
    }

    @Test
    fun deadline_numeric_and_with_month_name() {
        val a = OfflineExtractor.extract("Échéance : 20/12/2026").deadline
        assertNotNull(a)
        assertEquals(Triple(20, 12, 2026), Triple(a!!.day, a.month, a.year))

        val b = OfflineExtractor.extract("Payer avant le 5 janvier 2027").deadline
        assertEquals(Triple(5, 1, 2027), Triple(b!!.day, b.month, b.year))

        val c = OfflineExtractor.extract("Date limite de paiement : 01-02-27").deadline
        assertEquals(Triple(1, 2, 2027), Triple(c!!.day, c.month, c.year))

        val d = OfflineExtractor.extract("ECHEANCE 3 décembre 2026").deadline
        assertEquals(Triple(3, 12, 2026), Triple(d!!.day, d.month, d.year))
    }

    @Test
    fun a_date_without_a_keyword_is_not_a_deadline() {
        assertNull(OfflineExtractor.extract("Date de facture : 01/12/2026").deadline)
        assertNull(OfflineExtractor.extract("Échéance : 45/13/2026").deadline)  // not a real date
    }

    @Test
    fun issuer_and_empty_paper() {
        assertEquals(Issuer.STEG, OfflineExtractor.extract("STEG - Facture").issuer)
        assertEquals(Issuer.SONEDE, OfflineExtractor.extract("Sonede Tunisie").issuer)
        assertTrue(OfflineExtractor.extract("Bonjour tout le monde").isEmpty)
    }
}
