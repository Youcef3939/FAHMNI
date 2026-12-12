package com.example.fahimni

import android.content.Context
import android.os.SystemClock
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import java.util.Locale

/** Thin wrapper around Android TextToSpeech, so the engine can be swapped later. */
class SpeechHelper(context: Context, onReady: (Boolean) -> Unit = {}) {

    private companion object {
        const val SPEECH_RATE = 0.85f  // a bit slower, for the TTS fallback
    }

    private var onDone: (() -> Unit)? = null

    /** True from the moment [speak] is called until the message ends or fails. */
    @Volatile var isSpeaking = false
        private set

    /** When the last message ended or was stopped (SystemClock.elapsedRealtime). */
    @Volatile var lastEndedAt = 0L
        private set

    private val tts: TextToSpeech = TextToSpeech(context.applicationContext) { status ->
        val ok = status == TextToSpeech.SUCCESS && setArabic()
        if (ok) tts.setSpeechRate(SPEECH_RATE)
        onReady(ok)
    }

    init {
        tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {}
            override fun onDone(utteranceId: String?) = finish()
            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) = finish()
        })
    }

    private fun setArabic(): Boolean {
        val result = tts.setLanguage(Locale.forLanguageTag("ar"))
        return result != TextToSpeech.LANG_MISSING_DATA && result != TextToSpeech.LANG_NOT_SUPPORTED
    }

    private fun finish() {
        isSpeaking = false
        lastEndedAt = SystemClock.elapsedRealtime()
        val callback = onDone
        onDone = null
        callback?.invoke()
    }

    /** Speaks [text]. [whenDone] is called when it ends (or fails). Called on a background thread. */
    fun speak(text: String, whenDone: (() -> Unit)? = null) {
        onDone = whenDone
        isSpeaking = true
        val result = tts.speak(text, TextToSpeech.QUEUE_FLUSH, null, "fahimni")
        if (result != TextToSpeech.SUCCESS) finish()
    }

    /**
     * Like [speak], with an Arabic voice that is installed on the phone and needs no connection, so the text is
     * not sent anywhere. False if there is no such voice: then nothing is said.
     */
    fun speakOnDevice(text: String, whenDone: (() -> Unit)? = null): Boolean {
        val before = runCatching { tts.voice }.getOrNull()
        val local = runCatching {
            tts.voices.orEmpty()
                .filter {
                    it.locale.language == "ar" && !it.isNetworkConnectionRequired &&
                        TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED !in it.features
                }
                .minByOrNull { it.name }  // always the same one
        }.getOrNull() ?: return false
        if (tts.setVoice(local) != TextToSpeech.SUCCESS) return false
        speak(text, whenDone)
        before?.let { tts.setVoice(it) }  // the voice is taken when speak() is called
        return true
    }

    /** Stops speaking now. No callback is called. */
    fun stop() {
        onDone = null
        isSpeaking = false
        lastEndedAt = SystemClock.elapsedRealtime()
        tts.stop()
    }

    fun shutdown() {
        tts.stop()
        tts.shutdown()
    }
}

/**
 * Lets a scan message through only if:
 * - no message is still playing (never interrupts),
 * - the same message was not spoken within [ScanConfig.SAME_MESSAGE_GAP_MS].
 */
class SpeechCoordinator(
    private val isBusy: () -> Boolean,
    private val output: (Guide) -> Unit,
) {

    private var lastGuide: Guide? = null
    private var lastTime = 0L

    /** Returns true if the message was played. */
    @Synchronized
    fun say(guide: Guide): Boolean {
        if (isBusy()) return false
        val now = SystemClock.elapsedRealtime()
        if (guide == lastGuide && now - lastTime < ScanConfig.SAME_MESSAGE_GAP_MS) return false
        lastGuide = guide
        lastTime = now
        output(guide)  // plays it, shows it, sets the avatar and vibrates
        return true
    }
}
