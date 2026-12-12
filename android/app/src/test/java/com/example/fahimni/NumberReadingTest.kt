package com.example.fahimni

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NumberReadingTest {

    private val findings = listOf(
        Finding(SensitiveLabel.CIN, "0123 4567", emptyList()),
        Finding(SensitiveLabel.CARD, "89-10", emptyList()),
    )

    @Test
    fun the_numbers_go_to_the_phone_voice_digit_by_digit() {
        val said = mutableListOf<String>()
        var done = false
        val spoke = readNumbersAloud(findings, { it.name }, { text, onDone -> said += text; onDone(); true }) {
            done = true
        }
        assertTrue(spoke)
        assertTrue(done)
        assertEquals(listOf("CIN. 0 1 2 3 4 5 6 7. CARD. 8 9 1 0"), said)
    }

    @Test
    fun without_an_on_device_voice_it_says_so() {
        assertFalse(readNumbersAloud(findings, { it.name }, { _, _ -> false }) {})
    }

    // MainActivity cannot run in a unit test, so the path is checked in its source.
    @Test
    fun the_read_numbers_path_makes_no_network_call() {
        fun source(name: String) = File("src/main/java/com/example/fahimni/$name").readText().replace("\r\n", "\n")
        val activity = source("MainActivity.kt")
        val start = activity.indexOf("private fun readNumbers()")
        assertTrue(start >= 0)
        val body = activity.substring(start, activity.indexOf("\n    }\n", start))
        assertTrue(body.contains("readNumbersAloud("))
        assertTrue(body.contains("speakOnDevice("))

        // Every way from the app to a server; and audio.play, whose phone voice may be a network one.
        val network = listOf(
            "backend", "BackendClient", "okhttp", "java.net", "speakSentences", "say(", "fetchAudio",
            "ttsExecutor", "voiceExecutor", "sendRecording", "checkBackend", "replayAnswer", "audio.play",
        )
        val path = body + source("NumberReading.kt").substringAfter("package com.example.fahimni")
            .lines().filterNot { it.trimStart().startsWith("//") || it.trimStart().startsWith("/**") }
            .joinToString("\n")
        for (word in network) assertFalse(word, path.contains(word, ignoreCase = word == "backend"))
    }
}
