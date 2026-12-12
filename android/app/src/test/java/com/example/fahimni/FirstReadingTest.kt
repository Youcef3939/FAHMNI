package com.example.fahimni

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FirstReadingTest {

    private val reading = FirstReading()
    private var done = 0

    @Test
    fun the_first_reading_heard_to_the_end_moves_the_flow_on_once() {
        val finished = reading.start { done++ }
        assertTrue(reading.pending)
        finished()
        finished()
        assertEquals(1, done)
        assertFalse(reading.pending)
    }

    @Test
    fun a_repeat_during_the_first_reading_still_reaches_the_end() {
        val first = reading.start { done++ }
        val repeat = reading.takeOver()
        first()  // the cut reading ends nothing
        assertEquals(0, done)
        assertTrue(reading.pending)
        repeat()
        assertEquals(1, done)
    }

    @Test
    fun only_the_last_of_several_repeats_ends_the_reading() {
        reading.start { done++ }
        val one = reading.takeOver()
        val two = reading.takeOver()
        one()
        assertEquals(0, done)
        two()
        two()
        assertEquals(1, done)
    }

    @Test
    fun a_new_scan_forgets_the_old_reading() {
        val old = reading.start { done++ }
        reading.clear()
        assertFalse(reading.pending)
        old()
        assertEquals(0, done)
        reading.start { done += 10 }
        old()
        assertEquals(0, done)
    }
}
