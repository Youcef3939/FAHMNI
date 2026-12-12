package com.example.fahimni

import org.junit.Assert.assertEquals
import org.junit.Test

class VoiceInputTest {

    @Test
    fun wire_values_the_app_uses_are_parsed() {
        assertEquals(VoiceIntent.YES, VoiceIntent.fromWire("yes"))
        assertEquals(VoiceIntent.NO, VoiceIntent.fromWire("no"))
        assertEquals(VoiceIntent.REPEAT, VoiceIntent.fromWire("repeat"))
        assertEquals(VoiceIntent.SCAN_ANOTHER, VoiceIntent.fromWire("scan_another"))
        assertEquals(VoiceIntent.READ_NUMBERS, VoiceIntent.fromWire("read_numbers"))
        assertEquals(VoiceIntent.STOP, VoiceIntent.fromWire("stop"))
    }

    @Test
    fun unknown_null_and_unused_intents_are_unknown() {
        assertEquals(VoiceIntent.UNKNOWN, VoiceIntent.fromWire("unknown"))
        assertEquals(VoiceIntent.UNKNOWN, VoiceIntent.fromWire(null))
        assertEquals(VoiceIntent.UNKNOWN, VoiceIntent.fromWire(""))
        // The backend knows these; the app does not use them.
        for (unused in listOf("take_photo", "ask_amount", "ask_deadline", "ask_where_to_go", "find_saved_paper")) {
            assertEquals(unused, VoiceIntent.UNKNOWN, VoiceIntent.fromWire(unused))
        }
        assertEquals(VoiceIntent.UNKNOWN, VoiceIntent.fromWire("something_new"))
    }

    @Test
    fun wire_parsing_ignores_case_and_spaces() {
        assertEquals(VoiceIntent.YES, VoiceIntent.fromWire(" YES "))
    }

    @Test
    fun a_clear_yes_or_no_answers_the_question() {
        assertEquals(YesNoStep.YES, yesNoStep(VoiceIntent.YES, 0))
        assertEquals(YesNoStep.NO, yesNoStep(VoiceIntent.NO, 0))
        assertEquals(YesNoStep.YES, yesNoStep(VoiceIntent.YES, 1))
        assertEquals(YesNoStep.NO, yesNoStep(VoiceIntent.NO, 1))
    }

    @Test
    fun repeat_asks_the_question_again_and_is_not_a_failure() {
        assertEquals(YesNoStep.REPLAY, yesNoStep(VoiceIntent.REPEAT, 0))
        assertEquals(YesNoStep.REPLAY, yesNoStep(VoiceIntent.REPEAT, 1))
    }

    @Test
    fun anything_that_is_not_yes_or_no_is_a_failure() {
        // Silence comes back from the backend as unknown. Other commands never count as a yes.
        for (heard in listOf(VoiceIntent.UNKNOWN, VoiceIntent.STOP, VoiceIntent.SCAN_ANOTHER, VoiceIntent.READ_NUMBERS)) {
            assertEquals(heard.name, YesNoStep.ASK_AGAIN, yesNoStep(heard, 0))
        }
    }

    @Test
    fun after_two_failures_the_app_waits_for_the_volume_keys() {
        assertEquals(2, VoiceConfig.MAX_FAILURES)
        assertEquals(YesNoStep.ASK_AGAIN, yesNoStep(VoiceIntent.UNKNOWN, 0))
        assertEquals(YesNoStep.WAIT_FOR_KEYS, yesNoStep(VoiceIntent.UNKNOWN, 1))
        assertEquals(YesNoStep.WAIT_FOR_KEYS, yesNoStep(VoiceIntent.UNKNOWN, 5))
    }

    @Test
    fun commands_map_to_actions() {
        assertEquals(VoiceCommand.REPEAT, commandFor(VoiceIntent.REPEAT, false))
        assertEquals(VoiceCommand.SCAN_ANOTHER, commandFor(VoiceIntent.SCAN_ANOTHER, false))
        assertEquals(VoiceCommand.STOP, commandFor(VoiceIntent.STOP, false))
        assertEquals(VoiceCommand.READ_NUMBERS, commandFor(VoiceIntent.READ_NUMBERS, true))
    }

    @Test
    fun read_numbers_does_nothing_when_no_numbers_were_hidden() {
        assertEquals(VoiceCommand.IGNORE, commandFor(VoiceIntent.READ_NUMBERS, false))
    }

    @Test
    fun answer_is_cached_only_when_every_chunk_has_audio() {
        val audio = byteArrayOf(1, 2)
        assertEquals(true, answerIsCached(listOf("a"), arrayOf<ByteArray?>(audio)))
        assertEquals(true, answerIsCached(listOf("a", "b"), arrayOf<ByteArray?>(audio, audio)))
        assertEquals(false, answerIsCached(emptyList(), emptyArray()))
        assertEquals(false, answerIsCached(listOf("a"), arrayOfNulls<ByteArray>(1)))        // /tts failed: phone TTS
        assertEquals(false, answerIsCached(listOf("a", "b"), arrayOf<ByteArray?>(audio, null)))
        assertEquals(false, answerIsCached(listOf("a", "b"), arrayOf<ByteArray?>(audio)))    // sizes differ
    }

    @Test
    fun yes_no_and_unknown_are_not_commands() {
        for (heard in listOf(VoiceIntent.YES, VoiceIntent.NO, VoiceIntent.UNKNOWN)) {
            assertEquals(heard.name, VoiceCommand.NOT_UNDERSTOOD, commandFor(heard, true))
        }
    }
}
