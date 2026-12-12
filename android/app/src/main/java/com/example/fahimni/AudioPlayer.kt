package com.example.fahimni

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaMetadataRetriever
import android.media.MediaPlayer
import android.media.SoundPool
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.annotation.StringRes
import java.io.File
import java.io.IOException

/**
 * Every fixed message. One key sets the card text, the avatar, the vibration and the sound.
 * [key] matches the recording res/raw/guide_<key>.mp3 (if the file is missing, TTS reads the text,
 * unless [speakIfMissing] is false).
 */
enum class Guide(
    val key: String,
    @param:StringRes val text: Int,
    val avatar: AvatarState,
    val buzz: Buzz,
    /** False: if the recording is missing, the text is only shown (never spoken by the phone's TTS). */
    val speakIfMissing: Boolean = true,
) {
    WELCOME("welcome", R.string.welcome, AvatarState.TALK, Buzz.ONE),
    NO_PAPER("no_paper", R.string.scan_no_paper, AvatarState.TALK, Buzz.ONE),
    DARK("dark", R.string.scan_too_dark, AvatarState.TALK, Buzz.ONE),
    BLUR("blur", R.string.scan_blurry, AvatarState.TALK, Buzz.ONE),
    BLANK("blank", R.string.scan_blank_or_back, AvatarState.STOP, Buzz.TWO),
    UPSIDE("upside", R.string.scan_upside_down, AvatarState.STOP, Buzz.TWO),
    READY("ready", R.string.scan_ready, AvatarState.TALK, Buzz.ONE),
    CAPTURED("captured", R.string.scan_captured, AvatarState.CONFIRM, Buzz.LONG),
    FAIL("fail", R.string.scan_fail, AvatarState.STOP, Buzz.TWO),
    PERMISSION("permission", R.string.permission_rationale, AvatarState.TALK, Buzz.ONE),
    DENIED("denied", R.string.permission_denied, AvatarState.STOP, Buzz.TWO),
    CONSENT("consent", R.string.backend_consent, AvatarState.TALK, Buzz.ONE),
    // Recorded prompts. Until the mp3 is in res/raw, the text is shown and the phone vibrates: the phone's
    // TTS never reads them (speakIfMissing = false).
    MASKED("masked", R.string.sensitive_masked, AvatarState.TALK, Buzz.ONE, speakIfMissing = false),
    SENSITIVE_WARNING("sensitive_warning", R.string.sensitive_warning, AvatarState.STOP, Buzz.TWO, speakIfMissing = false),
    MIC_PERMISSION("mic_permission", R.string.mic_permission, AvatarState.TALK, Buzz.ONE, speakIfMissing = false),
    USE_KEYS("use_keys", R.string.use_keys, AvatarState.TALK, Buzz.TWO, speakIfMissing = false),
    ASK_YESNO("ask_yesno", R.string.ask_yesno, AvatarState.TALK, Buzz.ONE, speakIfMissing = false),
    COMMANDS_HELP("commands_help", R.string.commands_help, AvatarState.TALK, Buzz.ONE, speakIfMissing = false),
    NOT_UNDERSTOOD("not_understood", R.string.not_understood, AvatarState.STOP, Buzz.TWO, speakIfMissing = false),
    ASK_REMINDER("ask_reminder", R.string.ask_reminder, AvatarState.TALK, Buzz.ONE, speakIfMissing = false),
    NOTIF_PERMISSION("notif_permission", R.string.notif_permission, AvatarState.TALK, Buzz.ONE, speakIfMissing = false),
}

/**
 * Plays the recorded guides with SoundPool, falling back to TextToSpeech.
 *
 * All recordings are loaded once, at creation: SoundPool decodes them into memory, so [play]
 * has no seek and no prepare step. SoundPool does not say when a clip ends, so each clip's duration
 * is read at load time (MediaMetadataRetriever) and a delayed task signals the end.
 * If a clip is not loaded yet (or missing, or broken), TTS reads the text for that call.
 * One sound at a time: whatever is playing is stopped first.
 */
class AudioPlayer(
    private val context: Context,
    private val tts: () -> SpeechHelper?,
) {
    private class Clip(val key: String, val resId: Int) {
        var soundId = 0
        var loaded = false          // SoundPool finished decoding it
        var durationMs = 0L         // read with MediaMetadataRetriever
        var failed = false
        /** Wakes a message that is waiting for this clip (when it is ready, or has failed). */
        var onReady: (() -> Unit)? = null
        val ready get() = loaded && durationMs > 0 && !failed
    }

    private val handler = Handler(Looper.getMainLooper())
    private val clips = HashMap<String, Clip>()
    private val clipsBySoundId = HashMap<Int, Clip>()
    private var released = false

    private val soundPool: SoundPool = SoundPool.Builder()
        .setMaxStreams(1)
        .setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build()
        )
        .build()

    private var streamId = 0
    private var current: Clip? = null
    private var finishJob: Runnable? = null        // fires when the current clip has ended
    private var currentDone: (() -> Unit)? = null  // called when the current clip ends
    private var pending: Runnable? = null          // a message waiting for its clip to be loaded

    /** Audio received from the backend (/tts), played with MediaPlayer from a temporary file. */
    private class Streamed(
        val player: MediaPlayer, val file: File, val onDone: (() -> Unit)?, val onError: () -> Unit,
    )
    private var streamed: Streamed? = null
    private var endedAt = 0L

    init {
        soundPool.setOnLoadCompleteListener { _, soundId, status -> onLoadComplete(soundId, status) }
        synchronized(this) { Guide.entries.forEach { load(it.key) } }
        readDurations(synchronized(this) { clips.values.toList() })
    }

    /** True while a recording or a TTS message is playing (or about to). */
    val isBusy: Boolean
        @Synchronized get() = current != null || pending != null || streamed != null ||
            tts()?.isSpeaking == true

    /** Milliseconds since the last sound ended (0 while something is playing). */
    @Synchronized
    fun idleMs(): Long {
        if (isBusy) return 0
        val ended = maxOf(endedAt, tts()?.lastEndedAt ?: 0L)
        return SystemClock.elapsedRealtime() - ended
    }

    /**
     * Plays guide_[key] if it is loaded; otherwise speaks [fallbackText].
     * A null [key] means "no recording for this message": speak it.
     * [onStart] runs at the moment the sound starts, so the card, avatar and vibration match it.
     * [onDone] runs when the clip (or the TTS fallback) ends; never if the message is cancelled.
     * [decidedAt] is when the message was decided (SystemClock.elapsedRealtime), for the latency log.
     * If the clip is not loaded yet, wait up to [maxWaitMs] for it (without blocking),
     * then play it, or fall back to TTS if it is still not loaded.
     */
    @Synchronized
    fun play(
        key: String?,
        fallbackText: String,
        decidedAt: Long = SystemClock.elapsedRealtime(),
        maxWaitMs: Long = 0,
        onDone: (() -> Unit)? = null,
        onStart: () -> Unit = {},
    ) {
        stop()  // also cancels a message that was still waiting
        val clip = key?.let { clips[it] }
        if (clip != null && !clip.ready && maxWaitMs > 0) {
            val job = object : Runnable {
                override fun run() = startAfterWait(this, key, fallbackText, decidedAt, onDone, onStart)
            }
            pending = job
            clip.onReady = { handler.post(job) }       // loaded (or failed): go now
            handler.postDelayed(job, maxWaitMs)        // still not loaded: go anyway (TTS)
            return
        }
        start(key, fallbackText, decidedAt, onDone, onStart)
    }

    @Synchronized
    private fun startAfterWait(
        job: Runnable, key: String?, fallbackText: String, decidedAt: Long,
        onDone: (() -> Unit)?, onStart: () -> Unit,
    ) {
        if (pending !== job) return  // cancelled by a newer message, or already started
        pending = null
        handler.removeCallbacks(job)
        start(key, fallbackText, decidedAt, onDone, onStart)
    }

    private fun start(
        key: String?, fallbackText: String, decidedAt: Long,
        onDone: (() -> Unit)?, onStart: () -> Unit,
    ) {
        val clip = key?.let { clips[it] }
        val source: String
        var nothingPlays = false
        if (clip != null && clip.ready && startClip(clip, onDone)) {
            source = "recording"
        } else {
            source = if (clip != null) "tts (not loaded)" else "tts"
            val mayUseTts = Guide.entries.firstOrNull { it.key == key }?.speakIfMissing ?: true
            val speech = if (mayUseTts) tts() else null
            if (speech != null) speech.speak(fallbackText, onDone) else nothingPlays = true
        }
        onStart()
        if (nothingPlays) onDone?.invoke()
        Log.d(
            LATENCY_TAG,
            "key=$key source=$source decided->started=${SystemClock.elapsedRealtime() - decidedAt} ms"
        )
    }

    /**
     * Plays audio bytes (mp3 or wav) received from the backend. [onDone] runs when it ends; [onError]
     * runs if it cannot be played (the caller then uses the phone TTS). One sound at a time.
     */
    @Synchronized
    fun playAudio(bytes: ByteArray, onDone: (() -> Unit)? = null, onError: () -> Unit = {}) {
        stop()
        val file = try {
            File.createTempFile("tts_", ".audio", context.cacheDir).also { it.writeBytes(bytes) }
        } catch (_: IOException) {
            onError()
            return
        }
        val player = MediaPlayer()
        val item = Streamed(player, file, onDone, onError)
        try {
            player.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            player.setDataSource(file.path)
            player.setOnPreparedListener { startStreamed(item) }
            player.setOnCompletionListener { endStreamed(item, success = true) }
            player.setOnErrorListener { _, _, _ -> endStreamed(item, success = false); true }
            streamed = item
            player.prepareAsync()
        } catch (_: Exception) {
            discardStreamed(item)
            onError()
        }
    }

    @Synchronized
    private fun startStreamed(item: Streamed) {
        if (streamed === item) item.player.start()
    }

    @Synchronized
    private fun endStreamed(item: Streamed, success: Boolean) {
        if (streamed !== item) return  // cancelled
        streamed = null
        endedAt = SystemClock.elapsedRealtime()
        discardStreamed(item)
        if (success) item.onDone?.invoke() else item.onError()
    }

    /** Releases the player and deletes the temporary audio file. */
    private fun discardStreamed(item: Streamed) {
        item.player.release()
        item.file.delete()
    }

    /** Stops whatever is playing. The clips stay loaded. */
    @Synchronized
    fun stop() {
        streamed?.let { discardStreamed(it) }
        streamed = null
        currentDone = null  // a cancelled message never calls its onDone
        finishJob?.let { handler.removeCallbacks(it) }
        finishJob = null
        pending?.let { handler.removeCallbacks(it) }
        pending = null
        if (current != null) soundPool.stop(streamId)
        current = null
        streamId = 0
        endedAt = SystemClock.elapsedRealtime()
        tts()?.stop()
    }

    /** Call when the screen is destroyed: releases the sound pool. */
    @Synchronized
    fun release() {
        stop()
        released = true
        soundPool.release()
        clips.clear()
        clipsBySoundId.clear()
    }

    /** Starts the clip. Returns false if SoundPool could not play it (the caller then uses TTS). */
    private fun startClip(clip: Clip, onDone: (() -> Unit)?): Boolean {
        val id = soundPool.play(clip.soundId, 1f, 1f, 1, 0, 1f)
        if (id == 0) return false
        streamId = id
        current = clip
        currentDone = onDone
        val job = object : Runnable {
            override fun run() = clipEnded(this)
        }
        finishJob = job
        handler.postDelayed(job, clip.durationMs + ScanConfig.CLIP_END_MARGIN_MS)
        return true
    }

    @Synchronized
    private fun clipEnded(job: Runnable) {
        if (finishJob !== job) return  // stopped or replaced
        finishJob = null
        current = null
        streamId = 0
        endedAt = SystemClock.elapsedRealtime()
        val callback = currentDone
        currentDone = null
        callback?.invoke()
    }

    /** Asks SoundPool to load guide_[key]. No file: this key uses TTS. */
    private fun load(key: String) {
        val resId = context.resources.getIdentifier("guide_$key", "raw", context.packageName)
        if (resId == 0) return
        val clip = Clip(key, resId)
        clip.soundId = soundPool.load(context, resId, 1)
        if (clip.soundId == 0) return
        clips[key] = clip
        clipsBySoundId[clip.soundId] = clip
    }

    /** Reads each clip's length in the background (it is needed to know when a clip has ended). */
    private fun readDurations(list: List<Clip>) {
        Thread {
            for (clip in list) {
                val duration = durationOf(clip.resId)
                synchronized(this) {
                    if (released) return@Thread
                    clip.durationMs = duration
                    if (duration <= 0) fail(clip) else wake(clip)
                }
            }
        }.start()
    }

    private fun durationOf(resId: Int): Long {
        val retriever = MediaMetadataRetriever()
        return try {
            context.resources.openRawResourceFd(resId).use {
                retriever.setDataSource(it.fileDescriptor, it.startOffset, it.length)
            }
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
        } catch (e: Exception) {
            Log.w(LATENCY_TAG, "no duration for resource $resId", e)
            0L
        } finally {
            retriever.release()
        }
    }

    @Synchronized
    private fun onLoadComplete(soundId: Int, status: Int) {
        val clip = clipsBySoundId[soundId] ?: return
        if (status == 0) {
            clip.loaded = true
            wake(clip)
        } else {
            Log.w(LATENCY_TAG, "guide_${clip.key} failed to load, status=$status")
            fail(clip)
        }
    }

    /** A clip that cannot be used: drop it, that key uses TTS from now on. */
    private fun fail(clip: Clip) {
        clip.failed = true
        clips.remove(clip.key)
        clipsBySoundId.remove(clip.soundId)
        soundPool.unload(clip.soundId)
        wake(clip)
    }

    /** If the clip is ready (or failed), wake a message that is waiting for it. */
    private fun wake(clip: Clip) {
        if (clip.ready || clip.failed) {
            clip.onReady?.invoke()
            clip.onReady = null
        }
    }

    private companion object {
        const val LATENCY_TAG = "AudioLatency"
    }
}
