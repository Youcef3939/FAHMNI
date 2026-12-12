package com.example.fahimni

import android.content.Context
import android.media.AudioManager
import android.media.MediaRecorder
import android.media.ToneGenerator
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import java.io.File
import java.util.Locale

/**
 * What the user said, as the app understands it. The backend knows more intents (ask_amount,
 * take_photo, ...): the app does not use them, so they all become [UNKNOWN] here.
 */
enum class VoiceIntent {
    YES, NO, REPEAT, SCAN_ANOTHER, READ_NUMBERS, STOP, UNKNOWN;

    companion object {
        /** The "intent" of the /intent answer. null, "unknown", and any intent the app does not use: [UNKNOWN]. */
        fun fromWire(value: String?): VoiceIntent = when (value?.trim()?.lowercase(Locale.ROOT)) {
            "yes" -> YES
            "no" -> NO
            "repeat" -> REPEAT
            "scan_another" -> SCAN_ANOTHER
            "read_numbers" -> READ_NUMBERS
            "stop" -> STOP
            else -> UNKNOWN
        }
    }
}

object VoiceConfig {
    /** How long one recording lasts. */
    const val RECORD_MS = 4000L

    /** A yes/no question is asked this many times by voice, then the app waits for the volume keys. */
    const val MAX_FAILURES = 2
}

/** What to do after one voice attempt at a yes/no question. */
enum class YesNoStep {
    YES,
    NO,

    /** The user asked to hear the question again. This is not a failure. */
    REPLAY,

    /** Silence or not understood, first time: play guide_not_understood and ask again. */
    ASK_AGAIN,

    /** Failed [VoiceConfig.MAX_FAILURES] times: stop listening, the volume keys and the buttons remain. */
    WAIT_FOR_KEYS,
}

/**
 * Only a clear yes or a clear no answers a question; everything else (silence, unknown, "stop", ...) is a failure.
 * [failuresSoFar] counts the failed attempts before this one.
 */
fun yesNoStep(intent: VoiceIntent, failuresSoFar: Int): YesNoStep = when (intent) {
    VoiceIntent.YES -> YesNoStep.YES
    VoiceIntent.NO -> YesNoStep.NO
    VoiceIntent.REPEAT -> YesNoStep.REPLAY
    else ->
        if (failuresSoFar + 1 >= VoiceConfig.MAX_FAILURES) YesNoStep.WAIT_FOR_KEYS else YesNoStep.ASK_AGAIN
}

/** What the app does with a voice command heard after the answer. */
enum class VoiceCommand {
    REPEAT, SCAN_ANOTHER, READ_NUMBERS, STOP,

    /** Nothing useful was heard: guide_not_understood. */
    NOT_UNDERSTOOD,

    /** A valid command that has nothing to do (read the numbers when none were hidden). */
    IGNORE,
}

fun commandFor(intent: VoiceIntent, hasSensitive: Boolean): VoiceCommand = when (intent) {
    VoiceIntent.REPEAT -> VoiceCommand.REPEAT
    VoiceIntent.SCAN_ANOTHER -> VoiceCommand.SCAN_ANOTHER
    VoiceIntent.READ_NUMBERS -> if (hasSensitive) VoiceCommand.READ_NUMBERS else VoiceCommand.IGNORE
    VoiceIntent.STOP -> VoiceCommand.STOP
    // "yes" and "no" mean nothing when no question was asked.
    VoiceIntent.YES, VoiceIntent.NO, VoiceIntent.UNKNOWN -> VoiceCommand.NOT_UNDERSTOOD
}

/** True when the answer has text and the backend audio of every chunk is in memory (Repeat then needs no network). */
fun answerIsCached(sentences: List<String>, audio: Array<ByteArray?>): Boolean =
    sentences.isNotEmpty() && audio.size == sentences.size && audio.all { it != null }

/** A short beep that says "speak now". No sound file: the platform's ToneGenerator. */
class Beeper {
    private val handler = Handler(Looper.getMainLooper())

    /** Beeps, then calls [onDone] on the main thread once the beep is over (so the microphone never hears it). */
    fun beep(onDone: () -> Unit) {
        val tone = try {
            ToneGenerator(AudioManager.STREAM_MUSIC, 80)
        } catch (_: RuntimeException) {
            null
        }
        if (tone == null) {
            onDone()
            return
        }
        tone.startTone(ToneGenerator.TONE_PROP_BEEP, BEEP_MS)
        handler.postDelayed({
            tone.release()
            onDone()
        }, BEEP_MS + TAIL_MS)
    }

    private companion object {
        const val BEEP_MS = 150
        const val TAIL_MS = 120L
    }
}

/**
 * Records the microphone to a temporary file in the cache (AAC in MP4, mono, 16 kHz).
 * Main thread only. The caller sends the file and deletes it right after the call.
 * Nothing about the recording is ever logged.
 */
class VoiceRecorder(private val context: Context) {
    private val handler = Handler(Looper.getMainLooper())
    private var recorder: MediaRecorder? = null
    private var file: File? = null
    private var stopJob: Runnable? = null
    private var callback: ((File?) -> Unit)? = null

    /**
     * Records for [durationMs], then calls [onFinished] with the file, or null if the microphone could not be
     * used. After [cancel], [onFinished] is never called.
     */
    fun record(durationMs: Long, onFinished: (File?) -> Unit) {
        cancel()
        val target = File(context.cacheDir, "$FILE_PREFIX${SystemClock.elapsedRealtime()}.m4a")
        val newRecorder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            MediaRecorder(context)
        } else {
            @Suppress("DEPRECATION")
            MediaRecorder()
        }
        try {
            newRecorder.setAudioSource(MediaRecorder.AudioSource.MIC)
            newRecorder.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            newRecorder.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            newRecorder.setAudioChannels(1)
            newRecorder.setAudioSamplingRate(16000)
            newRecorder.setAudioEncodingBitRate(32000)
            newRecorder.setOutputFile(target.path)
            newRecorder.prepare()
            newRecorder.start()
        } catch (e: Exception) {  // microphone busy, no permission, no encoder
            Log.d(TAG, "record failed (${e.javaClass.simpleName})")
            runCatching { newRecorder.release() }
            target.delete()
            onFinished(null)
            return
        }
        recorder = newRecorder
        file = target
        callback = onFinished
        val job = Runnable { finish() }
        stopJob = job
        handler.postDelayed(job, durationMs)
    }

    private fun finish() {
        val done = callback
        val target = file
        val ok = stopRecorder()
        callback = null
        file = null
        if (!ok) target?.delete()
        done?.invoke(if (ok) target else null)
    }

    /** Stops now and deletes the file. [record]'s callback is not called. */
    fun cancel() {
        val target = file
        stopRecorder()
        callback = null
        file = null
        target?.delete()
    }

    /** Stops and releases the recorder. False if it did not produce a valid file. */
    private fun stopRecorder(): Boolean {
        stopJob?.let { handler.removeCallbacks(it) }
        stopJob = null
        val active = recorder ?: return false
        recorder = null
        val ok = try {
            active.stop()
            true
        } catch (_: RuntimeException) {  // stopped too early: no valid data
            false
        }
        runCatching { active.release() }
        return ok
    }

    companion object {
        const val FILE_PREFIX = "voice_"
        const val MIME_TYPE = "audio/mp4"
        private const val TAG = "Voice"
    }
}
