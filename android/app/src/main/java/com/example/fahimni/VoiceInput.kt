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
 * What the user said, as the app understands it. The backend also knows take_photo: the app does not
 * use it, so it becomes [UNKNOWN] here.
 */
enum class VoiceIntent {
    YES, NO, REPEAT, SCAN_ANOTHER, READ_NUMBERS, STOP,
    ASK_AMOUNT, ASK_DEADLINE, ASK_WHERE_TO_GO, ASK_ISSUER, SHARE,
    MY_PAPERS, NEXT_DEADLINE, TOTAL_DUE, DELETE_ALL, GO_BACK, UNKNOWN;

    companion object {
        /** The "intent" of the /intent answer. null, "unknown", and any intent the app does not use: [UNKNOWN]. */
        fun fromWire(value: String?): VoiceIntent = when (value?.trim()?.lowercase(Locale.ROOT)) {
            "yes" -> YES
            "no" -> NO
            "repeat" -> REPEAT
            "scan_another" -> SCAN_ANOTHER
            "read_numbers" -> READ_NUMBERS
            "stop" -> STOP
            "ask_amount" -> ASK_AMOUNT
            "ask_deadline" -> ASK_DEADLINE
            "ask_where_to_go" -> ASK_WHERE_TO_GO
            "ask_issuer" -> ASK_ISSUER
            "share" -> SHARE
            "my_papers", "find_saved_paper" -> MY_PAPERS
            "next_deadline" -> NEXT_DEADLINE
            "total_due" -> TOTAL_DUE
            "delete_all" -> DELETE_ALL
            "go_back" -> GO_BACK
            else -> UNKNOWN
        }
    }
}

/**
 * One /intent answer. [transcript] is only kept to ask a free question; toString() never shows it.
 * [affirmed]: "yes" was said together with the command ("آه ابعثها").
 */
class Heard(val intent: VoiceIntent, val transcript: String, val affirmed: Boolean = false) {
    override fun toString() = "Heard($intent)"
}

object VoiceConfig {
    /** How long one recording lasts. */
    const val RECORD_MS = 4000L

    /** A yes/no question is asked this many times by voice, then the app waits for the volume keys. */
    const val MAX_FAILURES = 2

    /** Command listening ends after this many silences in a row ... */
    const val MAX_SILENCES = 2

    /** ... or this many turns in a row that gave nothing (noise must not keep the microphone open for ever). */
    const val MAX_MISSES = 3
}

/** The turns of the command listening that gave nothing, in a row. An answered command starts again from zero. */
data class ListenTurns(val silences: Int = 0, val misses: Int = 0) {
    /** After a silence: the next state, or null to stop listening. */
    fun silence(): ListenTurns? = ListenTurns(silences + 1, misses + 1)
        .takeIf { it.silences < VoiceConfig.MAX_SILENCES && it.misses < VoiceConfig.MAX_MISSES }

    /** After something that could not be used: the next state, or null to stop listening. */
    fun miss(): ListenTurns? = ListenTurns(0, misses + 1).takeIf { it.misses < VoiceConfig.MAX_MISSES }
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
 * A yes said with the command being asked about ([asked], with [affirmed]) is a yes too: "آه ابعثها" to
 * "shall I send it?". [failuresSoFar] counts the failed attempts before this one.
 */
fun yesNoStep(
    intent: VoiceIntent, failuresSoFar: Int, affirmed: Boolean = false, asked: VoiceIntent? = null,
): YesNoStep = when {
    intent == VoiceIntent.YES || affirmed && intent == asked -> YesNoStep.YES
    intent == VoiceIntent.NO -> YesNoStep.NO
    intent == VoiceIntent.REPEAT -> YesNoStep.REPLAY
    failuresSoFar + 1 >= VoiceConfig.MAX_FAILURES -> YesNoStep.WAIT_FOR_KEYS
    else -> YesNoStep.ASK_AGAIN
}

/** What the app does with a voice command heard after the answer. */
enum class VoiceCommand {
    REPEAT, SCAN_ANOTHER, READ_NUMBERS, STOP, SHARE,

    /** A question with a fixed answer. */
    ASK_AMOUNT, ASK_DEADLINE, ASK_WHERE_TO_GO, ASK_ISSUER,

    /** "My papers". */
    MY_PAPERS, NEXT_DEADLINE, TOTAL_DUE, DELETE_ALL,

    /** One screen up (see [destination]). */
    GO_BACK,

    /** Any other question of two words or more: POST /ask. */
    ASK_FREE,

    /** Nothing was said. */
    SILENCE,

    /** Nothing useful was heard: guide_not_understood. */
    NOT_UNDERSTOOD,

    /** A valid command that has nothing to do (read the numbers when none were hidden). */
    IGNORE,
}

fun commandFor(intent: VoiceIntent, transcript: String, hasSensitive: Boolean): VoiceCommand = when (intent) {
    VoiceIntent.REPEAT -> VoiceCommand.REPEAT
    VoiceIntent.SCAN_ANOTHER -> VoiceCommand.SCAN_ANOTHER
    VoiceIntent.READ_NUMBERS -> if (hasSensitive) VoiceCommand.READ_NUMBERS else VoiceCommand.IGNORE
    VoiceIntent.STOP -> VoiceCommand.STOP
    VoiceIntent.SHARE -> VoiceCommand.SHARE
    VoiceIntent.MY_PAPERS -> VoiceCommand.MY_PAPERS
    VoiceIntent.NEXT_DEADLINE -> VoiceCommand.NEXT_DEADLINE
    VoiceIntent.TOTAL_DUE -> VoiceCommand.TOTAL_DUE
    VoiceIntent.DELETE_ALL -> VoiceCommand.DELETE_ALL
    VoiceIntent.GO_BACK -> VoiceCommand.GO_BACK
    VoiceIntent.ASK_AMOUNT -> VoiceCommand.ASK_AMOUNT
    VoiceIntent.ASK_DEADLINE -> VoiceCommand.ASK_DEADLINE
    VoiceIntent.ASK_WHERE_TO_GO -> VoiceCommand.ASK_WHERE_TO_GO
    VoiceIntent.ASK_ISSUER -> VoiceCommand.ASK_ISSUER
    // "yes" and "no" mean nothing when no question was asked.
    VoiceIntent.YES, VoiceIntent.NO -> VoiceCommand.NOT_UNDERSTOOD
    VoiceIntent.UNKNOWN -> when {
        transcript.isBlank() -> VoiceCommand.SILENCE
        wordCount(transcript) >= 2 -> VoiceCommand.ASK_FREE
        else -> VoiceCommand.NOT_UNDERSTOOD
    }
}

/** Words with at least one letter or digit: punctuation alone does not count. */
fun wordCount(text: String): Int = text.split(Regex("\\s+")).count { word -> word.any { it.isLetterOrDigit() } }

/** True when the answer has text and the backend audio of every chunk is in memory (Repeat then needs no network). */
fun answerIsCached(sentences: List<String>, audio: Array<ByteArray?>): Boolean =
    sentences.isNotEmpty() && audio.size == sentences.size && audio.all { it != null }

/** A short beep that says "speak now". No sound file: the platform's ToneGenerator. */
class Beeper {
    private val handler = Handler(Looper.getMainLooper())

    /** Beeps, then calls [onDone] on the main thread once the beep is over (so the microphone never hears it). */
    fun beep(onDone: () -> Unit) = play(ToneGenerator.TONE_PROP_BEEP, BEEP_MS, onDone)

    /** "No connection": a low double tone, unlike the "speak now" beep. */
    fun offline(onDone: () -> Unit) = play(ToneGenerator.TONE_PROP_NACK, OFFLINE_MS, onDone)

    private fun play(type: Int, ms: Int, onDone: () -> Unit) {
        val tone = try {
            ToneGenerator(AudioManager.STREAM_MUSIC, 80)
        } catch (_: RuntimeException) {
            null
        }
        if (tone == null) {
            onDone()
            return
        }
        tone.startTone(type, ms)
        handler.postDelayed({
            tone.release()
            onDone()
        }, ms + TAIL_MS)
    }

    private companion object {
        const val BEEP_MS = 150
        const val OFFLINE_MS = 500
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
