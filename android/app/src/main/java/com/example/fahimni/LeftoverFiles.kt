package com.example.fahimni

/**
 * True for a temporary file of the app's cache that an earlier run can have left behind (a crash, or the app
 * was killed): photos, masked copies, the decrypted waiting paper, voice recordings and /tts audio.
 */
fun isLeftoverTempFile(name: String): Boolean =
    name.startsWith("paper_") && name.endsWith(".jpg") ||
        name.endsWith("_masked.jpg") ||
        name == "waiting_tmp.jpg" ||
        name.startsWith(VoiceRecorder.FILE_PREFIX) ||
        name.startsWith("tts_") && name.endsWith(".audio")
