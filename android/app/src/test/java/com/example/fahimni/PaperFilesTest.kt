package com.example.fahimni

import java.io.File
import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PaperFilesTest {

    @get:Rule val folder = TemporaryFolder()

    private val forgotten = mutableListOf<String>()  // reminders and notification cancelled
    private val files by lazy { PaperFiles(folder.root) { forgotten += it } }

    private fun names() = folder.root.list()!!.sorted()

    /** A saved paper: its record, and its photo (no encryption here). */
    private fun keep(id: String, readLater: Boolean = false) {
        files.record(id).writeText("record")
        assertTrue(files.storePhoto(id, readLater) { it.writeText("photo") })
    }

    private fun waitingNames() = files.waiting().map(File::getName)

    @Test
    fun deleting_one_paper_removes_its_photo_record_reminders_and_notification() {
        keep("paper_1", readLater = true)
        keep("paper_2")
        files.delete("paper_1")
        assertEquals(listOf("paper_2.enc", "paper_2.kept", "paper_2.meta"), names())
        files.delete("paper_2")
        assertEquals(emptyList<String>(), names())
        assertEquals(listOf("paper_1", "paper_2"), forgotten)
    }

    @Test
    fun deleting_all_papers_leaves_nothing() {
        keep("paper_1")
        keep("paper_2", readLater = true)
        files.record("paper_3").writeText("record")                          // saved without a photo
        files.storePhoto("paper_4", readLater = true) { it.writeText("photo") }  // waiting, not saved
        files.deleteAll()
        assertEquals(emptyList<String>(), names())
        assertEquals(listOf("paper_1", "paper_2", "paper_3", "paper_4"), forgotten.sorted())
    }

    @Test
    fun a_saved_photo_is_not_waiting_unless_it_is_to_be_read_later() {
        keep("paper_2")
        keep("paper_1", readLater = true)
        assertEquals(listOf("paper_1.enc"), waitingNames())
    }

    @Test
    fun a_saved_paper_waiting_to_be_read_has_one_photo_which_stays_after_the_reading() {
        keep("paper_1", readLater = true)
        assertEquals(listOf("paper_1.enc", "paper_1.meta"), names())
        files.stopWaiting("paper_1")
        assertEquals(listOf("paper_1.enc", "paper_1.kept", "paper_1.meta"), names())
        assertEquals(emptyList<String>(), waitingNames())
    }

    @Test
    fun a_photo_without_a_saved_paper_goes_after_the_reading() {
        files.storePhoto("paper_1", readLater = true) { it.writeText("photo") }
        files.stopWaiting("paper_1")
        assertEquals(emptyList<String>(), names())
        assertEquals(emptyList<String>(), forgotten)
    }

    @Test
    fun a_waiting_paper_that_turns_out_refused_loses_its_photo_record_and_reminders() {
        keep("paper_1", readLater = true)                                    // saved offline, then read online
        files.storePhoto("paper_2", readLater = true) { it.writeText("photo") }  // only the photo waited
        files.delete("paper_1")
        files.delete("paper_2")
        assertEquals(emptyList<String>(), names())
        assertEquals(listOf("paper_1", "paper_2"), forgotten)
    }

    @Test
    fun deleting_the_waiting_papers_keeps_the_saved_ones_with_their_photos() {
        keep("paper_1", readLater = true)
        keep("paper_2")
        files.storePhoto("paper_3", readLater = true) { it.writeText("photo") }
        files.stopWaitingAll()
        assertEquals(emptyList<String>(), waitingNames())
        assertEquals(
            listOf("paper_1.enc", "paper_1.kept", "paper_1.meta", "paper_2.enc", "paper_2.kept", "paper_2.meta"),
            names(),
        )
    }

    @Test
    fun a_photo_that_could_not_be_written_leaves_nothing() {
        val stored = files.storePhoto("paper_1", readLater = false) {
            it.writeText("half")
            throw IOException("full")
        }
        assertFalse(stored)
        assertEquals(emptyList<String>(), names())
    }

    @Test
    fun a_saved_photo_is_at_most_1600_px_on_the_long_side() {
        assertEquals(1600 to 1200, fittedSize(3000, 2250))
        assertEquals(1200 to 1600, fittedSize(2250, 3000))
        assertEquals(800 to 600, fittedSize(800, 600))  // never made larger
        assertEquals(1600 to 1, fittedSize(5000, 1))
        assertEquals(1, sampleSize(3000, 2250))
        assertEquals(2, sampleSize(4000, 3000))  // 2000 x 1500, then scaled to 1600
    }
}
