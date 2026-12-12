package com.example.fahimni

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LeftoverFilesTest {

    @Test
    fun every_temporary_file_of_a_run_is_a_leftover() {
        listOf(
            "paper_1765500000000.jpg",
            "paper_1765500000000_masked.jpg",
            "waiting_tmp.jpg",
            "voice_123456.m4a",
            "tts_8812345.audio",
        ).forEach { assertTrue(it, isLeftoverTempFile(it)) }
    }

    @Test
    fun other_files_are_kept() {
        listOf("waiting_tmp.png", "tts_cache.json", "notes.audio", "photo.jpg", "paper_1.enc")
            .forEach { assertFalse(it, isLeftoverTempFile(it)) }
    }
}
