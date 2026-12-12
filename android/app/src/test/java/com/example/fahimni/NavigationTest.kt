package com.example.fahimni

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NavigationTest {

    private val depth = mapOf(
        Screen.CAPTURE to 0, Screen.ANSWER to 1, Screen.PAPERS to 1, Screen.DETAIL to 2, Screen.PHOTO to 3,
    )

    @Test
    fun every_screen_reaches_the_camera_and_my_papers_in_at_most_one_step() {
        for (screen in Screen.entries) {
            for (target in listOf(Screen.CAPTURE, Screen.PAPERS)) {
                val oneStep = Control.entries.any { destination(screen, it) == target }
                assertTrue("$screen -> $target", screen == target || oneStep)
            }
        }
    }

    @Test
    fun those_two_can_also_be_reached_without_the_voice() {
        val physical = Control.entries - setOf(Control.SAY_BACK, Control.SAY_NEW_PAPER, Control.SAY_PAPERS)
        for (screen in Screen.entries) {
            for (target in listOf(Screen.CAPTURE, Screen.PAPERS) - screen) {
                assertTrue("$screen -> $target", physical.any { destination(screen, it) == target })
            }
        }
    }

    @Test
    fun back_always_goes_up_exactly_one_level() {
        for (screen in Screen.entries) {
            val up = screen.up()
            assertEquals(up, destination(screen, Control.BACK))
            assertEquals(up, destination(screen, Control.SAY_BACK))
            if (screen == Screen.CAPTURE) assertNull(up)
            else assertEquals("$screen", depth.getValue(screen) - 1, depth.getValue(up!!))
        }
        assertEquals(Screen.DETAIL, Screen.PHOTO.up())
        assertEquals(Screen.PAPERS, Screen.DETAIL.up())
        assertEquals(Screen.CAPTURE, Screen.PAPERS.up())
        assertEquals(Screen.CAPTURE, Screen.ANSWER.up())
    }

    @Test
    fun a_control_never_leads_to_the_screen_it_is_on() {
        for (screen in Screen.entries) {
            for (control in Control.entries) assertTrue("$screen $control", destination(screen, control) != screen)
        }
        assertNull(destination(Screen.CAPTURE, Control.NEW_PAPER_BUTTON))
        assertNull(destination(Screen.PAPERS, Control.PAPERS_BUTTON))
    }

    @Test
    fun the_bar_is_on_every_screen_but_the_photo() {
        assertFalse(Screen.PHOTO.hasBottomBar)
        assertNull(destination(Screen.PHOTO, Control.NEW_PAPER_BUTTON))
        assertTrue((Screen.entries - Screen.PHOTO).all { it.hasBottomBar })
    }

    @Test
    fun volume_keys_outside_a_question() {
        assertEquals(Screen.PAPERS, destination(Screen.CAPTURE, Control.VOLUME_UP))
        assertNull(destination(Screen.CAPTURE, Control.VOLUME_DOWN))
        assertEquals(Screen.CAPTURE, destination(Screen.PAPERS, Control.VOLUME_DOWN))
        assertEquals(Screen.CAPTURE, destination(Screen.DETAIL, Control.VOLUME_DOWN))
        assertEquals(Screen.CAPTURE, destination(Screen.ANSWER, Control.VOLUME_DOWN))
        // Up stays "repeat" there.
        for (screen in listOf(Screen.ANSWER, Screen.PAPERS, Screen.DETAIL)) {
            assertNull(destination(screen, Control.VOLUME_UP))
        }
    }

    @Test
    fun the_voice_commands_that_navigate() {
        assertEquals(Control.SAY_BACK, voiceControl(VoiceIntent.fromWire("go_back")))
        assertEquals(Control.SAY_NEW_PAPER, voiceControl(VoiceIntent.fromWire("scan_another")))
        assertEquals(Control.SAY_PAPERS, voiceControl(VoiceIntent.fromWire("my_papers")))
        assertNull(voiceControl(VoiceIntent.YES))
        assertNull(voiceControl(VoiceIntent.STOP))
        for (screen in Screen.entries - Screen.CAPTURE) {
            assertEquals(Screen.CAPTURE, destination(screen, Control.SAY_NEW_PAPER))
        }
        for (screen in Screen.entries - Screen.PAPERS) {
            assertEquals(Screen.PAPERS, destination(screen, Control.SAY_PAPERS))
        }
    }

    @Test
    fun every_screen_has_its_line_except_the_answer_which_is_being_read() {
        assertNull(Screen.ANSWER.intro)
        (Screen.entries - Screen.ANSWER).forEach { assertNotNull("$it", it.intro) }
    }

    private fun leave(
        screen: Screen = Screen.ANSWER, questionOpen: Boolean = false, saving: Boolean = false,
        decided: Boolean = false, canKeep: Boolean = true, saved: Boolean = false, offlinePhoto: Boolean = false,
    ) = leaving(screen, questionOpen, saving, decided, canKeep, saved, offlinePhoto)

    @Test
    fun leaving_an_unsaved_answer_asks_first() {
        assertEquals(Leaving.ASK_TO_KEEP, leave())
        assertEquals(Leaving.ASK_TO_KEEP, leave(offlinePhoto = true))
        // Offline with nothing read: the photo would be lost.
        assertEquals(Leaving.ASK_TO_SAVE_PHOTO, leave(canKeep = false, offlinePhoto = true))
        assertEquals(Leaving.ASK_AGAIN, leave(questionOpen = true))
        assertEquals(Leaving.AFTER_SAVING, leave(saving = true, decided = true))
    }

    @Test
    fun nothing_is_asked_when_nothing_would_be_lost() {
        assertEquals(Leaving.GO, leave(saved = true))
        assertEquals(Leaving.GO, leave(decided = true))   // the user said no
        assertEquals(Leaving.GO, leave(canKeep = false))  // still processing, a retake, a medical paper
        for (screen in Screen.entries - Screen.ANSWER) assertEquals(Leaving.GO, leave(screen = screen))
    }

    @Test
    fun a_second_back_within_two_seconds_leaves_the_app() {
        assertFalse(exitsOnBack(null, 10_000))
        assertTrue(exitsOnBack(10_000, 11_500))
        assertTrue(exitsOnBack(10_000, 12_000))
        assertFalse(exitsOnBack(10_000, 12_001))
    }
}
