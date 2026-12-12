package com.example.fahimni

import android.os.SystemClock
import android.util.Log
import androidx.camera.core.ExperimentalGetImage
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions

/** All the numbers to tune on the phone. Luma values go from 0 (black) to 255 (white). */
object ScanConfig {
    // --- Timing (milliseconds) ---
    const val ANALYZE_INTERVAL_MS = 700L    // one analysis about every 0.7 seconds
    const val SETTLE_MS = 800L              // quiet time after any audio ends, before analyzing again
    const val WELCOME_WAIT_MS = 3000L       // quiet time after the welcome ends, before the first analysis
    const val CAPTURE_WAIT_MS = 2000L       // after guide_ready ends, wait this long, re-check READY, then capture
    const val REPEAT_PROBLEM_MS = 12000L    // a problem state that persists repeats its message this often
    const val PREPARE_WAIT_MS = 1500L       // wait this long for a recording to be loaded, then use TTS
    const val CLIP_END_MARGIN_MS = 100L     // a clip is "finished" this long after its duration
    const val SAME_MESSAGE_GAP_MS = 4000L   // never speak the same message again within this time

    // --- Debounce ---
    const val DEBOUNCE_ANALYSES = 2         // a state must be seen on this many analyses in a row

    // --- Image thresholds ---
    const val DARK_MEAN_LUMA = 40           // mean luma below this = TOO_DARK
    const val BRIGHT_LUMA = 150             // a pixel brighter than this counts as "paper"
    const val MIN_PAPER_FRACTION = 0.15f    // less bright area than this = NO_PAPER
    const val MIN_CHARS = 10                // fewer letters/digits than this = NO_TEXT
    const val UPSIDE_DOWN_FACTOR = 2        // rotated text must have this many times more chars
    const val MIN_SHARPNESS = 100.0         // Laplacian variance below this = BLURRY
    const val MIN_LINES = 3                 // fewer text lines than this = BLURRY
    const val SAMPLE_STEP = 4               // look at 1 pixel out of 4 in x and y (speed)
}

enum class ScanState(val guide: Guide) {
    NO_PAPER(Guide.NO_PAPER),
    TOO_DARK(Guide.DARK),
    UPSIDE_DOWN(Guide.UPSIDE),
    BLANK_OR_BACK(Guide.BLANK),
    BLURRY(Guide.BLUR),
    READY(Guide.READY),
}

/** States whose message is repeated while the problem lasts. */
private val PROBLEM_STATES = setOf(
    ScanState.NO_PAPER, ScanState.TOO_DARK, ScanState.BLURRY,
    ScanState.BLANK_OR_BACK, ScanState.UPSIDE_DOWN,
)

/**
 * Looks at one frame about once per second, decides a [ScanState], and speaks it.
 * Frames stay in memory only: nothing is saved or sent.
 *
 * Pacing:
 * - no analysis while audio plays; [ScanConfig.SETTLE_MS] of quiet after it ends
 *   (a longer wait after the welcome, and before the capture check),
 * - a state is announced only after [ScanConfig.DEBOUNCE_ANALYSES] identical analyses in a row,
 * - a problem state that lasts is repeated every [ScanConfig.REPEAT_PROBLEM_MS],
 * - READY: announce it, wait for the audio and [ScanConfig.CAPTURE_WAIT_MS], and only if the next
 *   frame is still READY, capture.
 */
class ScanAnalyzer(
    private val speech: SpeechCoordinator,
    private val idleMs: () -> Long,
    private val setTorch: (Boolean) -> Unit,
) : ImageAnalysis.Analyzer {

    /** Called (on the analysis thread) when READY still holds after the wait. */
    var onReadyToCapture: () -> Unit = {}

    private val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)

    @Volatile private var stopped = false
    private var lastRun = 0L
    private var firstDone = false       // false until the first analysis: wait for the welcome
    private var candidate: ScanState? = null
    private var candidateCount = 0
    private var announced: ScanState? = null
    private var announcedAt = 0L
    private var confirming = false      // READY announced, waiting to re-check and capture
    private var torchOn = false

    /** Fully stop: no more analysis, no more auto-capture, until [restart] or [resume]. */
    fun stop() {
        stopped = true
    }

    /** Start looking again after a failed capture. */
    @Synchronized
    fun resume() {
        clearState()
        announced = null
        stopped = false
    }

    /** Start a new scan (after a capture): fresh state machine, NO_PAPER already announced. */
    @Synchronized
    fun restart() {
        clearState()
        announced = ScanState.NO_PAPER
        announcedAt = SystemClock.elapsedRealtime()
        firstDone = true
        stopped = false
    }

    /** Turn the torch off (after the photo). */
    @Synchronized
    fun torchOff() {
        if (torchOn) {
            torchOn = false
            setTorch(false)
        }
    }

    private fun clearState() {
        candidate = null
        candidateCount = 0
        confirming = false
    }

    @androidx.annotation.OptIn(ExperimentalGetImage::class)
    override fun analyze(image: ImageProxy) {
        try {
            if (stopped) return
            val now = SystemClock.elapsedRealtime()
            if (now - lastRun < ScanConfig.ANALYZE_INTERVAL_MS) return
            // Not while audio plays; then wait for the quiet time.
            val quietNeeded = when {
                confirming -> ScanConfig.CAPTURE_WAIT_MS
                !firstDone -> ScanConfig.WELCOME_WAIT_MS
                else -> ScanConfig.SETTLE_MS
            }
            if (idleMs() < quietNeeded) return
            lastRun = now
            val state = classify(image) ?: return
            handle(state, now)
        } catch (e: Exception) {
            Log.w(TAG, "Analysis failed", e)
        } finally {
            image.close()
        }
    }

    @Synchronized
    private fun handle(state: ScanState, now: Long) {
        if (stopped) return
        firstDone = true

        if (confirming) {
            confirming = false
            if (state == ScanState.READY) {
                stopped = true
                onReadyToCapture()
                return
            }
            // READY no longer holds: back to guidance, no photo.
            announced = null
            candidate = state
            candidateCount = 1
            return
        }

        // Debounce: the same state on several analyses in a row.
        if (state == candidate) candidateCount++ else { candidate = state; candidateCount = 1 }
        if (candidateCount < ScanConfig.DEBOUNCE_ANALYSES) return

        if (state != announced) {
            announce(state, now)
        } else if (state in PROBLEM_STATES && now - announcedAt >= ScanConfig.REPEAT_PROBLEM_MS) {
            announce(state, now)
        }
    }

    private fun announce(state: ScanState, now: Long) {
        // Dark: turn the torch on together with the message.
        if (state == ScanState.TOO_DARK && !torchOn) {
            torchOn = true
            setTorch(true)
        }
        if (speech.say(state.guide)) {
            announced = state
            announcedAt = now
            if (state == ScanState.READY) confirming = true
        }
    }

    @androidx.annotation.OptIn(ExperimentalGetImage::class)
    private fun classify(image: ImageProxy): ScanState? {
        // 1. Brightness and sharpness, from the grey (Y) plane only.
        val plane = image.planes[0]
        val buf = plane.buffer
        val rowStride = plane.rowStride
        val pixelStride = plane.pixelStride
        fun luma(x: Int, y: Int) = buf.get(y * rowStride + x * pixelStride).toInt() and 0xFF

        val step = ScanConfig.SAMPLE_STEP
        var count = 0
        var sum = 0L
        var bright = 0
        var lapSum = 0.0
        var lapSumSq = 0.0
        var y = 1
        while (y < image.height - 1) {
            var x = 1
            while (x < image.width - 1) {
                val c = luma(x, y)
                sum += c
                if (c > ScanConfig.BRIGHT_LUMA) bright++
                val lap = 4 * c - luma(x - 1, y) - luma(x + 1, y) - luma(x, y - 1) - luma(x, y + 1)
                lapSum += lap
                lapSumSq += lap.toDouble() * lap
                count++
                x += step
            }
            y += step
        }
        if (count == 0) return null
        val mean = sum.toDouble() / count
        val paperFraction = bright.toFloat() / count
        val sharpness = lapSumSq / count - (lapSum / count) * (lapSum / count)

        if (mean < ScanConfig.DARK_MEAN_LUMA) return log(ScanState.TOO_DARK, mean, paperFraction, sharpness)
        if (paperFraction < ScanConfig.MIN_PAPER_FRACTION) return log(ScanState.NO_PAPER, mean, paperFraction, sharpness)

        // 2. Text, on the phone (ML Kit, Latin script).
        val media = image.image ?: return null
        val rotation = image.imageInfo.rotationDegrees
        val text = recognize(InputImage.fromMediaImage(media, rotation))
        val chars = countChars(text)

        if (chars < ScanConfig.MIN_CHARS) {
            val flipped = recognize(InputImage.fromMediaImage(media, (rotation + 180) % 360))
            val flippedChars = countChars(flipped)
            val state = if (flippedChars >= ScanConfig.MIN_CHARS &&
                flippedChars >= ScanConfig.UPSIDE_DOWN_FACTOR * chars
            ) ScanState.UPSIDE_DOWN else ScanState.BLANK_OR_BACK
            return log(state, mean, paperFraction, sharpness, chars, 0, flippedChars)
        }

        val lines = text.textBlocks.sumOf { it.lines.size }
        val state = if (sharpness < ScanConfig.MIN_SHARPNESS || lines < ScanConfig.MIN_LINES) {
            ScanState.BLURRY
        } else {
            ScanState.READY
        }
        return log(state, mean, paperFraction, sharpness, chars, lines)
    }

    private fun recognize(input: InputImage): Text = Tasks.await(recognizer.process(input))

    private fun countChars(text: Text) = text.text.count { it.isLetterOrDigit() }

    /** One log line per analysis, to help tuning. Numbers only, never the image. */
    private fun log(
        state: ScanState, mean: Double, paper: Float, sharp: Double,
        chars: Int = -1, lines: Int = -1, flippedChars: Int = -1,
    ): ScanState {
        Log.d(TAG, "state=$state mean=%.0f paper=%.2f sharp=%.0f chars=$chars lines=$lines flipped=$flippedChars"
            .format(mean, paper, sharp))
        return state
    }

    private companion object {
        const val TAG = "ScanAnalyzer"
    }
}
