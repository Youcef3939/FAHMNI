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
        assertEquals(VoiceIntent.ASK_AMOUNT, VoiceIntent.fromWire("ask_amount"))
        assertEquals(VoiceIntent.ASK_DEADLINE, VoiceIntent.fromWire("ask_deadline"))
        assertEquals(VoiceIntent.ASK_WHERE_TO_GO, VoiceIntent.fromWire("ask_where_to_go"))
        assertEquals(VoiceIntent.ASK_ISSUER, VoiceIntent.fromWire("ask_issuer"))
        assertEquals(VoiceIntent.SHARE, VoiceIntent.fromWire("share"))
    }

    @Test
    fun yes_said_with_the_command_being_asked_about_is_a_yes() {
        val share = VoiceIntent.SHARE
        val deleteAll = VoiceIntent.DELETE_ALL
        assertEquals(YesNoStep.YES, yesNoStep(share, 0, affirmed = true, asked = share))
        assertEquals(YesNoStep.YES, yesNoStep(deleteAll, 1, affirmed = true, asked = deleteAll))
    }

    @Test
    fun a_command_without_yes_or_about_something_else_is_not_a_yes() {
        val share = VoiceIntent.SHARE
        val deleteAll = VoiceIntent.DELETE_ALL
        // "امسح الكل" alone never confirms a deletion.
        assertEquals(YesNoStep.ASK_AGAIN, yesNoStep(deleteAll, 0, affirmed = false, asked = deleteAll))
        assertEquals(YesNoStep.ASK_AGAIN, yesNoStep(share, 0, affirmed = false, asked = share))
        // "آه ابعثها" to a delete question, or "آه امسح الكل" to deleting one paper.
        assertEquals(YesNoStep.ASK_AGAIN, yesNoStep(share, 0, affirmed = true, asked = deleteAll))
        assertEquals(YesNoStep.ASK_AGAIN, yesNoStep(deleteAll, 0, affirmed = true, asked = null))
    }

    @Test
    fun the_saved_papers_intents_become_their_commands() {
        val commands = mapOf(
            "my_papers" to VoiceCommand.MY_PAPERS,
            "find_saved_paper" to VoiceCommand.MY_PAPERS,
            "next_deadline" to VoiceCommand.NEXT_DEADLINE,
            "total_due" to VoiceCommand.TOTAL_DUE,
            "delete_all" to VoiceCommand.DELETE_ALL,
        )
        for ((wire, command) in commands) {
            assertEquals(wire, command, commandFor(VoiceIntent.fromWire(wire), "x", hasSensitive = false))
        }
    }

    @Test
    fun go_back_is_a_command_and_never_answers_a_question() {
        val back = VoiceIntent.fromWire("go_back")
        assertEquals(VoiceIntent.GO_BACK, back)
        assertEquals(VoiceCommand.GO_BACK, commandFor(back, "ارجع", hasSensitive = false))
        assertEquals(YesNoStep.ASK_AGAIN, yesNoStep(back, 0))
        assertEquals(YesNoStep.ASK_AGAIN, yesNoStep(back, 0, affirmed = true, asked = VoiceIntent.SHARE))
    }

    @Test
    fun unknown_null_and_unused_intents_are_unknown() {
        assertEquals(VoiceIntent.UNKNOWN, VoiceIntent.fromWire("unknown"))
        assertEquals(VoiceIntent.UNKNOWN, VoiceIntent.fromWire(null))
        assertEquals(VoiceIntent.UNKNOWN, VoiceIntent.fromWire(""))
        // The backend knows this one; the app does not use it.
        assertEquals(VoiceIntent.UNKNOWN, VoiceIntent.fromWire("take_photo"))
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
        assertEquals(VoiceCommand.REPEAT, commandFor(VoiceIntent.REPEAT, "عاود", false))
        assertEquals(VoiceCommand.SCAN_ANOTHER, commandFor(VoiceIntent.SCAN_ANOTHER, "ورقة أخرى", false))
        assertEquals(VoiceCommand.STOP, commandFor(VoiceIntent.STOP, "وقف", false))
        assertEquals(VoiceCommand.READ_NUMBERS, commandFor(VoiceIntent.READ_NUMBERS, "الأرقام", true))
        assertEquals(VoiceCommand.SHARE, commandFor(VoiceIntent.SHARE, "ابعثها", false))
        assertEquals(VoiceCommand.ASK_AMOUNT, commandFor(VoiceIntent.ASK_AMOUNT, "قداش", false))
        assertEquals(VoiceCommand.ASK_DEADLINE, commandFor(VoiceIntent.ASK_DEADLINE, "وقتاش", false))
        assertEquals(VoiceCommand.ASK_WHERE_TO_GO, commandFor(VoiceIntent.ASK_WHERE_TO_GO, "وين نخلص", false))
        assertEquals(VoiceCommand.ASK_ISSUER, commandFor(VoiceIntent.ASK_ISSUER, "شكون", false))
    }

    @Test
    fun an_unknown_intent_is_silence_a_question_or_not_understood() {
        assertEquals(VoiceCommand.SILENCE, commandFor(VoiceIntent.UNKNOWN, "", false))
        assertEquals(VoiceCommand.SILENCE, commandFor(VoiceIntent.UNKNOWN, "   ", false))
        assertEquals(VoiceCommand.NOT_UNDERSTOOD, commandFor(VoiceIntent.UNKNOWN, "شنوة", false))
        assertEquals(VoiceCommand.NOT_UNDERSTOOD, commandFor(VoiceIntent.UNKNOWN, "شنوة ؟", false))  // one word
        assertEquals(VoiceCommand.ASK_FREE, commandFor(VoiceIntent.UNKNOWN, "نجم نقسّطها؟", false))
    }

    @Test
    fun words_are_counted_without_punctuation() {
        assertEquals(0, wordCount(" ؟ ! "))
        assertEquals(1, wordCount("باهي."))
        assertEquals(3, wordCount("  كيفاش  نخلّص 2 ؟"))
    }

    @Test
    fun two_silences_in_a_row_stop_the_listening() {
        val once = ListenTurns().silence()
        assertEquals(ListenTurns(1, 1), once)
        assertEquals(null, once!!.silence())
        // Something heard in between: the silences are no longer in a row.
        assertEquals(0, once.miss()!!.silences)
    }

    @Test
    fun turns_that_give_nothing_cannot_go_on_for_ever() {
        val twice = ListenTurns().miss()!!.miss()
        assertEquals(ListenTurns(0, 2), twice)
        assertEquals(null, twice!!.miss())
        assertEquals(null, twice.silence())
    }

    @Test
    fun read_numbers_does_nothing_when_no_numbers_were_hidden() {
        assertEquals(VoiceCommand.IGNORE, commandFor(VoiceIntent.READ_NUMBERS, "الأرقام", false))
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
    fun yes_and_no_are_not_commands() {
        for (heard in listOf(VoiceIntent.YES, VoiceIntent.NO)) {
            assertEquals(heard.name, VoiceCommand.NOT_UNDERSTOOD, commandFor(heard, "ايه باهي", true))
        }
    }
}
