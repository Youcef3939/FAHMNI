package com.example.fahimni

import android.os.Looper
import android.os.Handler
import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.view.KeyEvent
import android.view.WindowManager
import android.util.Size
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import com.example.fahimni.ui.theme.FahimniTheme
import java.io.File
import java.io.IOException
import java.util.TimeZone
import java.util.concurrent.Executors
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class MainActivity : ComponentActivity() {

    /** The sentence being spoken, with the avatar pose that goes with it. */
    private data class Spoken(val text: String, val avatar: AvatarState)

    private var speech: SpeechHelper? = null
    private val spoken = mutableStateOf<Spoken?>(null)
    private lateinit var audio: AudioPlayer
    private val coordinator = SpeechCoordinator(
        { audio.isBusy || SystemClock.elapsedRealtime() < introUntil },  // the screen's line is not talked over
    ) { guide ->
        runOnUiThread {
            // Never over a question: it would be cut, and its answer not listened to.
            if (flow.value == Flow.SCANNING && pendingConfirm.value == null) {
                takeOverAudio()
                announce(guide)
            }
        }
    }
    private val analysisExecutor = Executors.newSingleThreadExecutor()

    // Set when the camera is bound. Used by the Repeat button to start a new scan.
    private var cameraProvider: ProcessCameraProvider? = null

    /** Changes when the camera was released in the background: the preview is then built again. */
    private val cameraEpoch = mutableIntStateOf(0)

    /** The last guidance message (never "captured"). The Repeat button replays it while scanning. */
    @Volatile private var lastGuidance: Guide? = null

    /** The welcome and the first scan guidance wait for their recording to be prepared (see ScanConfig). */
    private val prepareWaitsLeft = AtomicInteger(2)

    /** Set while the permission explanation is playing and the dialog has not opened yet. */
    private var resumeAsk: (() -> Unit)? = null

    /** The photo of the saved paper on screen, with what TalkBack says for it. Memory only. */
    private class PaperPhoto(val image: ImageBitmap, val description: String)

    /** A question waiting for yes (أيه) or no. */
    private enum class Confirm { READ, SAVE, DELETE, CONSENT, SHARE, REMINDER, KEEP, DELETE_ONE, DELETE_ALL }

    /** Sensitive values found on the photo. Memory only: never written to disk, never logged. */
    private val sensitive = mutableStateOf<List<Finding>>(emptyList())
    private val pendingConfirm = mutableStateOf<Confirm?>(null)

    // The backend (BACKEND_URL and APP_KEY come from local.properties).
    private val backend = BackendClient()
    private val ttsExecutor = Executors.newSingleThreadExecutor()  // /tts calls, one after the other
    private val prefs by lazy { getSharedPreferences("fahimni", MODE_PRIVATE) }
    private var pendingUpload: File? = null  // the masked copy waiting for the consent answer (path only)
    private var consentClipPlaying = false   // until the consent clip ends, volume down is ignored

    // The last spoken answer, for Repeat: sentences and their audio. Memory only, never saved.
    private var answerSentences: List<String> = emptyList()
    private var answerAudio: Array<ByteArray?> = emptyArray()

    /** What is known about the answered paper: for questions and for sending a summary. Memory only, never logged. */
    private var paper: PaperFacts? = null
    private val shareReady = mutableStateOf(false)
    private val speaker by lazy { paperSpeaker() }

    // "My papers". UI thread only.
    private val savedPapers = mutableStateOf<List<SavedPaper>?>(null)  // the list on screen; null while loading
    private var keptId: String? = null                   // the saved paper the answer on screen belongs to
    private val paperPhoto = mutableStateOf<PaperPhoto?>(null)
    private var readLater = false                        // no backend: a kept photo also waits to be read
    private var pendingDelete: SavedPaper? = null        // the paper the delete question is about
    private var afterSave: (() -> Unit)? = null          // what follows the save and reminder questions
    private val firstReading = FirstReading()            // ends the first reading of an answer (ANSWER -> DONE)

    // Navigation (see Navigation.kt). UI thread only.
    private val detail = mutableStateOf<SavedPaper?>(null)  // the saved paper on screen (DETAIL)
    private val photoOpen = mutableStateOf(false)           // its photo, full screen (PHOTO)
    private val answerText = mutableStateOf("")             // the last answer, shown under the photo
    private val shownType = mutableStateOf<String?>(null)   // the type of the paper on the answer screen
    private var afterLeave: (() -> Unit)? = null            // where the user is going once "save it?" is answered
    private var keepDecided = false                         // "save it?" was answered for this paper
    private var offlineAnswer = false                       // the answer on screen was read on the phone
    private var lastBackAt: Long? = null                    // the first back on the camera
    @Volatile private var introUntil = 0L                   // scan guidance waits for the line of the screen

    // Voice answers (yes/no, commands). Everything here is UI-thread only unless said otherwise.
    private val voice by lazy { VoiceRecorder(this) }
    private val beeper = Beeper()
    private val voiceExecutor = Executors.newSingleThreadExecutor()  // /intent calls
    private var voiceToken = 0                    // changes to cancel any listening that is in progress
    private var commandsHelpPlayed = false        // guide_commands_help is played once per app session
    private var micContinuation: ((Boolean) -> Unit)? = null  // what to do when the microphone dialog is answered
    /** False once the backend cannot be reached or consent was declined: no recording is ever sent then. */
    @Volatile private var voiceOnline = true
    private val micLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        onMicResult(granted)
    }

    // Deadline reminders. Memory only, except the record that WaitingPapers keeps (encrypted).
    private var pendingReminderId: String? = null        // the saved paper the reminder question is about
    private var pendingOpenPaper: String? = null         // a tapped notification waits for the screen to be ready
    private var cameraShown = false                      // the camera has been on screen (the app is ready for it)
    private var notifContinuation: (() -> Unit)? = null  // what to do when the notification dialog is answered
    private val notifLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        onNotifResult(granted)
    }

    // Offline mode.
    private val offline = mutableStateOf(false)  // the backend cannot be reached: "no internet" is on screen
    private lateinit var network: NetworkMonitor
    private lateinit var waiting: WaitingPapers
    private val waitingCount = mutableIntStateOf(0)
    private val ioExecutor = Executors.newSingleThreadExecutor()     // reading, saving, deleting
    private val queueExecutor = Executors.newSingleThreadExecutor()  // waiting papers, one by one
    private val queueRunning = AtomicBoolean(false)
    private val waitingHandler = Handler(Looper.getMainLooper())
    @Volatile private var nextWaitingTry = 0L  // after a failed read: not before this (elapsedRealtime)

    /** On the camera screen, sends the waiting papers: at the app start, and when the backend is back. */
    private val waitingTick = object : Runnable {
        override fun run() {
            val onCamera = cameraShown && flow.value == Flow.SCANNING
            if (mayStartWaiting(
                    onCamera, hasConsent(), waitingCount.intValue, pendingConfirm.value != null,
                    audio.isBusy || queueSpeaking, SystemClock.elapsedRealtime(), nextWaitingTry,
                )
            ) processWaiting()
            waitingHandler.postDelayed(this, WAITING_TICK_MS)
        }
    }
    @Volatile private var visible = false
    private var maskedCopy: File? = null  // the masked copy of this run (path only); deleted once no question needs it

    // ---- The flow: one state at a time --------------------------------------------------------

    /**
     * The scan flow, in order, and PAPERS (the list of saved papers). Only one state is active; [goTo] is the
     * only way to change it.
     */
    private enum class Flow { SCANNING, CAPTURED, MASKING, UPLOADING, ANSWER, DONE, PAPERS }

    private val flow = mutableStateOf(Flow.SCANNING)

    /** Allowed moves. DONE can also be reached from any middle state when the user leaves the screen. */
    private val allowed = mapOf(
        Flow.SCANNING to setOf(Flow.CAPTURED, Flow.ANSWER, Flow.PAPERS),  // ANSWER: a tapped reminder
        Flow.CAPTURED to setOf(Flow.MASKING, Flow.SCANNING, Flow.DONE),
        Flow.MASKING to setOf(Flow.UPLOADING, Flow.ANSWER, Flow.SCANNING, Flow.DONE),
        Flow.UPLOADING to setOf(Flow.ANSWER, Flow.SCANNING, Flow.DONE),
        Flow.ANSWER to setOf(Flow.DONE, Flow.SCANNING),
        Flow.DONE to setOf(Flow.SCANNING, Flow.PAPERS),
        Flow.PAPERS to setOf(Flow.SCANNING, Flow.ANSWER),  // ANSWER: a chosen paper is read again
    )

    /** Changes the state (UI thread only) and logs it. Returns false, and does nothing, if the move is not allowed. */
    private fun goTo(next: Flow): Boolean {
        val from = flow.value
        if (next !in allowed.getValue(from)) {
            Log.w(FLOW, "refused $from -> $next")
            return false
        }
        Log.d(FLOW, "$from -> $next")
        flow.value = next
        return true
    }

    /**
     * The path taken after masking: "online", "offline" (the backend cannot be reached) or
     * "declined" (no consent). [reason] says why.
     */
    private fun logPath(path: String, reason: String? = null) =
        Log.d(FLOW, if (reason == null) "path=$path" else "path=$path reason=$reason")

    /** Changes on every new scan and when leaving the screen: late results of an old run are dropped. */
    @Volatile private var scanSession = 0

    /** Changes on every spoken sequence, so an old sequence never talks over a newer one. */
    @Volatile private var speechSeq = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)  // while the app is on screen
        audio = AudioPlayer(this) { speech }
        waiting = WaitingPapers(this)
        network = NetworkMonitor(this)
        waitingCount.intValue = waiting.count()
        // Leftovers of an earlier run (a crash, or the app was killed): delete them.
        ioExecutor.execute {

            PaperPreprocessor.initOpenCv()
            cacheDir.listFiles { f -> f.name.startsWith("paper_") && f.name.endsWith(".jpg") ||
                f.name.endsWith("_masked.jpg") || f.name.startsWith(VoiceRecorder.FILE_PREFIX) }
                ?.forEach { it.delete() }
            waiting.purgeOldRecords()
        }
        rememberOpenRequest(intent)
        setContent {
            FahimniTheme {
                // The app is Arabic: always right-to-left, whatever the phone language is.
                CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
                    FahimniApp()
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        visible = true
        // While the app is open, when the connection is there: waiting papers, but only between two scans.
        network.start {
            runOnUiThread {
                if (offline.value) checkBackend()
                if (flow.value == Flow.DONE) processWaiting()
            }
        }
        resumeAsk?.invoke()
        waitingHandler.postDelayed(waitingTick, WAITING_TICK_MS)
        if (cameraShown) maybeOpenSavedPaper()  // not on a cold start: onCameraReady does it
    }

    /** A tapped reminder notification, when the app was already open. */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        rememberOpenRequest(intent)
        if (visible && cameraShown) maybeOpenSavedPaper()
    }

    override fun onStop() {
        visible = false
        network.stop()
        waitingHandler.removeCallbacks(waitingTick)
        val fromSavedPaper = detail.value != null
        clearSensitive()
        audio.stop()
        releaseCamera()  // not in use in the background
        cameraEpoch.intValue++  // while scanning: a new preview binds the camera when the app comes back
        // Leaving in the middle of a run: it is over. "ورقة جديدة" starts a new scan. From "my papers": the camera.
        if (flow.value == Flow.PAPERS || fromSavedPaper) goTo(Flow.SCANNING)
        else if (flow.value != Flow.SCANNING && flow.value != Flow.DONE) goTo(Flow.DONE)
        super.onStop()
    }

    override fun onDestroy() {
        clearSensitive()
        audio.release()
        speech?.shutdown()
        analysisExecutor.shutdown()
        ioExecutor.shutdown()
        queueExecutor.shutdown()
        ttsExecutor.shutdown()
        voiceExecutor.shutdown()
        super.onDestroy()
    }

    /** One key sets the card text, the avatar, the vibration and the sound (recording, or TTS). */
    private fun announce(guide: Guide, onDone: (() -> Unit)? = null) {
        val decidedAt = SystemClock.elapsedRealtime()
        val text = getString(guide.text)
        if (guide !in NOT_SCAN_GUIDANCE) lastGuidance = guide
        val wait = when {
            guide == Guide.PERMISSION || guide == Guide.DENIED -> ScanConfig.PREPARE_WAIT_MS
            prepareWaitsLeft.getAndUpdate { if (it > 0) it - 1 else 0 } > 0 -> ScanConfig.PREPARE_WAIT_MS
            else -> 0L
        }
        audio.play(guide.key, text, decidedAt, wait, onDone) {
            // Runs at the moment the sound starts: card, avatar and vibration together with it.
            runOnUiThread { spoken.value = Spoken(text, guide.avatar) }
            vibrate(this, guide.buzz)
        }
    }

    /** A message with no recording: shown in the card and read by TTS. */
    /**
     * Plays the permission explanation, and only when it has ended calls [launch] (the system dialog).
     * If the app goes to the background meanwhile, onStart() explains again.
     */
    private fun explainThenAsk(launch: () -> Unit) {
        resumeAsk = { explainThenAsk(launch) }
        announce(Guide.PERMISSION) {
            runOnUiThread {
                resumeAsk = null
                launch()
            }
        }
    }

    private fun announceText(text: String, avatar: AvatarState, onDone: (() -> Unit)? = null) {
        val decidedAt = SystemClock.elapsedRealtime()
        audio.play(null, text, decidedAt, 0L, onDone) {
            runOnUiThread { spoken.value = Spoken(text, avatar) }
            vibrate(this)
        }
    }

    private enum class Step { Asking, Denied, Camera }

    @Composable
    private fun FahimniApp() {
        val context = LocalContext.current
        val granted = ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED
        var step by remember { mutableStateOf(if (granted) Step.Camera else Step.Asking) }
        var cameraAnnounced by remember { mutableStateOf(false) }

        val launcher = rememberLauncherForActivityResult(
            ActivityResultContracts.RequestPermission()
        ) { isGranted ->
            if (isGranted) {
                step = Step.Camera
            } else {
                step = Step.Denied
                announce(Guide.DENIED)
            }
        }

        // Start speech once (it is the fallback voice). If permission is missing: play the
        // explanation, and open the system dialog only after it has ended.
        LaunchedEffect(Unit) {
            speech = SpeechHelper(context) {
                if (step == Step.Asking) explainThenAsk { launcher.launch(Manifest.permission.CAMERA) }
            }
        }

        Box(Modifier.fillMaxSize()) {
            when (step) {
                Step.Asking -> Box(Modifier.fillMaxSize())

                Step.Denied -> DeniedScreen(onRetry = {
                    audio.stop()
                    step = Step.Asking
                    launcher.launch(Manifest.permission.CAMERA)
                })

                Step.Camera -> {
                    BackHandler { onBack() }
                    val shown = screen()
                    val saved = detail.value
                    val photo = paperPhoto.value
                    if (shown == Screen.PAPERS) {
                        PapersScreen(savedPapers.value, spoken.value, pendingConfirm.value)
                    } else if (shown == Screen.PHOTO && photo != null) {
                        PhotoScreen(photo)
                    } else if (shown == Screen.DETAIL && saved != null) {
                        DetailScreen(saved, photo, spoken.value, pendingConfirm.value)
                    } else CameraScreen(
                    message = spoken.value,
                    onCameraReady = {
                        cameraShown = true
                        if (!cameraAnnounced) {
                            cameraAnnounced = true
                            // Opened from a reminder: the saved paper is spoken instead of the welcome.
                            if (pendingOpenPaper == null) announce(Guide.WELCOME)
                        }
                        maybeOpenSavedPaper()
                    },
                    hasSensitive = sensitive.value.isNotEmpty(),
                    confirm = pendingConfirm.value,
                    waitingCount = waitingCount.intValue,
                    answerMode = flow.value != Flow.SCANNING,
                    canShare = flow.value == Flow.DONE && shareReady.value,
                    canReadNumbers = flow.value == Flow.DONE && sensitive.value.isNotEmpty(),
                    onShare = { requestShare() },
                    cameraEpoch = cameraEpoch.intValue,
                    onRead = ::requestRead,
                    onDelete = ::requestDelete,
                    onYes = ::confirmYes,
                    onNo = ::confirmNo,
                    onRepeat = ::repeatAction,
                    )
                }
            }
            // Over every screen; it takes no touches.
            if (offline.value) {
                Text(
                    text = stringResource(R.string.offline_banner),
                    style = MaterialTheme.typography.titleLarge,
                    color = MaterialTheme.colorScheme.onErrorContainer,
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .statusBarsPadding()
                        .background(MaterialTheme.colorScheme.errorContainer)
                        .padding(horizontal = 16.dp, vertical = 4.dp),
                )
            }
        }
    }

    /** Repeat: the button, the top half of the answer screen, volume up and the voice command. */
    private fun repeatAction() {
        // Always enabled. announce() stops any sound first, then plays the new one.
        // An open microphone is closed first: it would record the replay.
        when (flow.value) {
            Flow.SCANNING -> lastGuidance?.let { cancelListening(); announce(it) } ?: vibrate(this)
            // Replaying cuts the first reading, whose end moves the flow on: the replay takes that over.
            Flow.ANSWER ->
                if (!firstReading.pending) vibrate(this)  // nothing to replay yet
                else { cancelListening(); repeatAnswer(firstReading.takeOver()) }
            Flow.PAPERS -> {
                cancelListening()
                if (answerSentences.isEmpty()) readPapers(scanSession)  // nothing said yet, or one was deleted
                else repeatAnswer { listenCommand(scanSession) }
            }
            // After the replay the app listens again (and sends the waiting papers when that is over).
            Flow.DONE -> if (saving()) vibrate(this)
                else { cancelListening(); repeatAnswer { startCommandMode(scanSession) } }
            else -> vibrate(this)  // CAPTURED, MASKING, UPLOADING: nothing to repeat yet
        }
    }

    /**
     * The one Repeat for the answer, for the button, the tap zone, the volume key AND the voice command:
     * the cached answer audio again, from the beginning. /tts is only called for a part that had not arrived
     * yet, and never a label read by the phone's TTS.
     * [onFinished] runs (UI thread) when it has been replayed, or at once if there is nothing to replay.
     */
    private fun repeatAnswer(onFinished: (() -> Unit)? = null) {
        if (answerSentences.isNotEmpty()) {
            replayAnswer(onFinished)
        } else {
            vibrate(this)
            onFinished?.invoke()
        }
    }

    // ---- Navigation (see Navigation.kt) ----------------------------------------------------------

    private fun screen(): Screen = when {
        flow.value == Flow.SCANNING -> Screen.CAPTURE
        flow.value == Flow.PAPERS -> Screen.PAPERS
        detail.value == null -> Screen.ANSWER
        // A question is answered on the paper's screen, which has the yes / no buttons.
        photoOpen.value && paperPhoto.value != null && pendingConfirm.value == null -> Screen.PHOTO
        else -> Screen.DETAIL
    }

    /** Every move between screens: the bar, the back button, the keys and the voice commands. */
    private fun navigate(to: Screen) {
        if (to == screen()) return vibrate(this)
        whenLeaving { show(to) }
    }

    private fun show(to: Screen) {
        when (to) {
            Screen.CAPTURE -> startScanning(introduce = true)
            Screen.PAPERS -> openPapers()
            Screen.DETAIL -> setPhotoOpen(false)
            Screen.PHOTO -> setPhotoOpen(true)
            Screen.ANSWER -> Unit
        }
    }

    /** Runs [go], after asking to save the paper if it would otherwise be lost. */
    private fun whenLeaving(go: () -> Unit) {
        val pending = pendingConfirm.value
        val step = leaving(
            screen = screen(),
            questionOpen = pending == Confirm.KEEP || pending == Confirm.SAVE,
            saving = saving(),
            decided = keepDecided,
            canKeep = canKeep(paper),
            saved = keptId != null,
            offlinePhoto = offlineAnswer && maskedCopy != null,
        )
        when (step) {
            Leaving.GO -> {
                afterLeave = null
                go()
            }
            Leaving.ASK_AGAIN -> {
                afterLeave = go
                stopVoiceAndAudio()
                askByVoice(pending!!)
            }
            // A second request goes at once: a sentence that never ends must not hold the user.
            Leaving.AFTER_SAVING ->
                if (afterLeave == null) {
                    afterLeave = go
                    vibrate(this)
                } else {
                    afterLeave = null
                    go()
                }
            Leaving.ASK_TO_KEEP -> {
                endReading()
                afterLeave = go
                offerToKeep {}
            }
            Leaving.ASK_TO_SAVE_PHOTO -> {
                endReading()
                afterLeave = go
                askToSave()
            }
        }
    }

    /** The answer is not heard to the end: the user is leaving. */
    private fun endReading() {
        stopVoiceAndAudio()
        speechSeq++
        firstReading.clear()
        if (flow.value == Flow.ANSWER) goTo(Flow.DONE)
    }

    private fun onBack() {
        val up = screen().up()
        if (up != null) return navigate(up)
        // The camera: asks nothing, and leaves on a second press.
        val now = SystemClock.elapsedRealtime()
        if (exitsOnBack(lastBackAt, now)) {
            finish()
        } else {
            lastBackAt = now
            vibrate(this)
        }
    }

    /** Full screen or back. The photo's line is said, and the listening goes on, if nothing is being read. */
    private fun setPhotoOpen(open: Boolean) {
        val reading = firstReading.pending || audio.isBusy || queueSpeaking
        if (!reading) cancelListening()  // the microphone would record the line
        photoOpen.value = open
        if (reading) return
        val session = scanSession
        introduce(if (open) Screen.PHOTO else Screen.DETAIL) { listenCommand(session) }
    }

    /**
     * The one line said on entering a screen: where this is and what comes next. Then [then] runs. Nothing is
     * said over a question or a first reading.
     */
    private fun introduce(screen: Screen, then: () -> Unit = {}) {
        val line = screen.intro
        if (line == null || pendingConfirm.value != null || firstReading.pending) return then()
        val session = scanSession
        introUntil = SystemClock.elapsedRealtime() + INTRO_MAX_MS
        say(getString(line), session, remember = false) {
            if (session == scanSession) {
                introUntil = 0
                then()
            }
        }
    }

    /** Something else speaks now: the queue is emptied and a sentence on its way is dropped. */
    private fun takeOverAudio() {
        clearSpeechQueue()
        speechSeq++
        introUntil = 0
    }

    // ---- Volume keys -----------------------------------------------------------------------------
    // Yes / no while a question is waiting. Otherwise see the table in Navigation.kt: up repeats (on the camera
    // it opens "my papers"), down goes to the camera. The keys are used by the app: the volume does not change.

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode != KeyEvent.KEYCODE_VOLUME_UP && keyCode != KeyEvent.KEYCODE_VOLUME_DOWN) {
            return super.onKeyDown(keyCode, event)
        }
        val up = keyCode == KeyEvent.KEYCODE_VOLUME_UP
        // While the consent clip is playing, volume down does nothing: no accidental refusal.
        if (!up && consentClipPlaying) return true
        if (event.repeatCount == 0) {  // a held key counts once
            vibrate(this, Buzz.ONE)
            if (pendingConfirm.value != null) {
                if (up) confirmYes() else confirmNo()
            } else {
                val to = destination(screen(), if (up) Control.VOLUME_UP else Control.VOLUME_DOWN)
                when {
                    !cameraShown -> Unit  // the permission screens have nowhere to go
                    to != null -> navigate(to)
                    up -> repeatAction()
                    else -> vibrate(this)
                }
            }
        }
        return true
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) return true
        return super.onKeyUp(keyCode, event)
    }

    @Composable
    private fun DeniedScreen(onRetry: () -> Unit) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding()
                .verticalScroll(rememberScrollState())
                .padding(24.dp),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(
                text = stringResource(R.string.permission_denied),
                style = MaterialTheme.typography.headlineSmall,
                color = MaterialTheme.colorScheme.onBackground,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 32.dp),
            )
            FahimniButton(
                label = stringResource(R.string.try_again),
                description = stringResource(R.string.try_again_description),
                icon = Icons.Default.Refresh,
                onClick = onRetry,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }

    @Composable
    private fun CameraScreen(
        message: Spoken?,
        onCameraReady: () -> Unit,
        onRepeat: () -> Unit,
        hasSensitive: Boolean,
        confirm: Confirm?,
        waitingCount: Int,
        answerMode: Boolean,
        canShare: Boolean,
        canReadNumbers: Boolean,
        onShare: () -> Unit,
        cameraEpoch: Int,
        onRead: () -> Unit,
        onDelete: () -> Unit,
        onYes: () -> Unit,
        onNo: () -> Unit,
    ) {
        if (answerMode) {
            AnswerScreen(message, confirm, canShare, onShare, canReadNumbers, onRead, onRepeat, onYes, onNo)
            return
        }
        val previewDescription = stringResource(R.string.camera_preview_description)

        Box(Modifier.fillMaxSize()) {
            key(cameraEpoch) { AndroidView(
                modifier = Modifier
                    .fillMaxSize()
                    .semantics { contentDescription = previewDescription },
                factory = { ctx ->
                    PreviewView(ctx).also { previewView ->
                        val preview = Preview.Builder().build()
                            .also { it.setSurfaceProvider(previewView.surfaceProvider) }
                        // Latest frame only: one analysis at a time, older frames are dropped.
                        val analysis = ImageAnalysis.Builder()
                            .setResolutionSelector(
                                ResolutionSelector.Builder()
                                    .setResolutionStrategy(
                                        ResolutionStrategy(
                                            Size(1280, 960),
                                            ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER,
                                        )
                                    )
                                    .build()
                            )
                            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                            .build()
                        val capture = ImageCapture.Builder().build()

                        var camera: Camera? = null
                        val analyzer = ScanAnalyzer(
                            speech = coordinator,
                            idleMs = { audio.idleMs() },
                            setTorch = { on -> camera?.cameraControl?.enableTorch(on) },
                        )
                        analyzer.onReadyToCapture = { capturePhoto(capture, analysis, analyzer) }

                        val providerFuture = ProcessCameraProvider.getInstance(ctx)
                        providerFuture.addListener({
                            val provider = providerFuture.get()
                            cameraProvider = provider
                            provider.unbindAll()
                            camera = provider.bindToLifecycle(
                                this@MainActivity,
                                CameraSelector.DEFAULT_BACK_CAMERA,
                                preview,
                                analysis,
                                capture,
                            )
                        }, ContextCompat.getMainExecutor(ctx))

                        // Start analysing once the preview runs (the welcome plays first).
                        var analysisStarted = false
                        previewView.previewStreamState.observe(this@MainActivity) { state ->
                            if (state == PreviewView.StreamState.STREAMING) {
                                onCameraReady()
                                if (!analysisStarted) {
                                    analysisStarted = true
                                    analysis.setAnalyzer(analysisExecutor, analyzer)
                                }
                            }
                        }
                    }
                },
            ) }

            // Decorative avatar, top corner, over the camera preview.
            FahimniAvatar(
                state = message?.avatar ?: AvatarState.TALK,
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .statusBarsPadding()
                    .padding(16.dp),
            )

            Column(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .navigationBarsPadding()
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                if (message != null) MessageCard(message.text, waitingCount)

                if (confirm != null) {
                    // A question is waiting: yes or no.
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        FahimniButton(
                            label = stringResource(R.string.answer_yes),
                            description = stringResource(R.string.answer_yes_description),
                            icon = Icons.Default.Check,
                            onClick = onYes,
                            modifier = Modifier.weight(1f),
                        )
                        FahimniButton(
                            label = stringResource(R.string.answer_no),
                            description = stringResource(R.string.answer_no_description),
                            icon = Icons.Default.Close,
                            onClick = onNo,
                            modifier = Modifier.weight(1f),
                        )
                    }
                } else {
                    if (hasSensitive || waitingCount > 0) {
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        // Only when sensitive numbers were hidden: ask first, then read (never shown).
                        if (hasSensitive) {
                            FahimniButton(
                                label = stringResource(R.string.read_numbers),
                                description = stringResource(R.string.read_numbers_description),
                                icon = Icons.Default.Lock,
                                onClick = onRead,
                                modifier = Modifier.weight(1f),
                            )
                        }
                        // Only while papers are waiting: delete them (after a yes).
                        if (waitingCount > 0) {
                            FahimniButton(
                                label = stringResource(R.string.delete_waiting),
                                description = stringResource(R.string.delete_waiting_description),
                                icon = Icons.Default.Delete,
                                onClick = onDelete,
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                    }
                }

                FahimniButton(
                    label = stringResource(R.string.repeat),
                    description = stringResource(R.string.repeat_description),
                    icon = Icons.Default.Refresh,
                    onClick = onRepeat,
                    modifier = Modifier.fillMaxWidth(),
                )
                BottomBar(Screen.CAPTURE)
            }
        }
    }

    /**
     * A new paper, same screen: the camera is closed and the preview hidden. A large avatar (THINK while
     * waiting, TALK while speaking) and the message card in one big tap zone that repeats; then the buttons of
     * the answer and the bar. A question replaces the zone by yes / no.
     */
    @Composable
    private fun AnswerScreen(
        message: Spoken?,
        confirm: Confirm?,
        canShare: Boolean,
        onShare: () -> Unit,
        canReadNumbers: Boolean,
        onRead: () -> Unit,
        onRepeat: () -> Unit,
        onYes: () -> Unit,
        onNo: () -> Unit,
    ) {
        val avatarState = message?.avatar ?: AvatarState.THINK
        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(MaterialTheme.colorScheme.background)
                .statusBarsPadding()
                .navigationBarsPadding()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (confirm != null) {
                Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                    FahimniAvatar(state = avatarState, modifier = Modifier.size(220.dp))
                }
                TypeHeading(shownType.value)
                if (message != null) MessageCard(message.text, 0)
                YesNoButtons(onYes, onNo)
            } else {
                TapZone(
                    description = stringResource(R.string.repeat_description),
                    onClick = onRepeat,
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier.fillMaxSize().padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                            FahimniAvatar(state = avatarState, modifier = Modifier.size(160.dp))
                        }
                        TypeHeading(shownType.value)
                        if (message != null) MessageCard(message.text, 0)
                        ZoneLabel(Icons.Default.Refresh, stringResource(R.string.repeat))
                    }
                }
                if (canReadNumbers || canShare) {
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        // Only when numbers were hidden on the photo: ask first, then read (never shown).
                        if (canReadNumbers) {
                            FahimniButton(
                                label = stringResource(R.string.read_numbers),
                                description = stringResource(R.string.read_numbers_description),
                                icon = Icons.Default.Lock,
                                onClick = onRead,
                                modifier = Modifier.weight(1f),
                            )
                        }
                        if (canShare) {
                            FahimniButton(
                                label = stringResource(R.string.share_button),
                                description = stringResource(R.string.share_button_description),
                                icon = Icons.Default.Share,
                                onClick = onShare,
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                }
            }
            if (confirm != Confirm.CONSENT) BottomBar(Screen.ANSWER)
        }
    }

    /**
     * One saved paper: its masked photo at full width over about 60% of the screen (a tap enlarges it), the
     * recap (or the last answer to a question) below, then repeat, send and the bar.
     */
    @Composable
    private fun DetailScreen(saved: SavedPaper, photo: PaperPhoto?, message: Spoken?, confirm: Confirm?) {
        val photoHeight = (LocalConfiguration.current.screenHeightDp * 0.6f).dp
        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(MaterialTheme.colorScheme.background)
                .statusBarsPadding()
                .navigationBarsPadding()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (confirm != null) {
                Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                    if (message != null) MessageCard(message.text, 0)
                }
                YesNoButtons(::confirmYes, ::confirmNo)
            } else {
                Column(
                    modifier = Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    TypeHeading(speaker.typeLabel(saved.facts()))
                    if (photo != null) {
                        Image(
                            bitmap = photo.image,
                            contentDescription = null,
                            contentScale = ContentScale.FillWidth,
                            alignment = Alignment.TopCenter,
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(photoHeight)
                                .clip(RoundedCornerShape(12.dp))
                                .clickable(onClickLabel = stringResource(R.string.open_photo)) {
                                    navigate(Screen.PHOTO)
                                }
                                .semantics { contentDescription = photo.description },
                        )
                    }
                    MessageCard(answerText.value.ifBlank { speaker.replay(saved) }, 0, screenShare = 1f)
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        FahimniButton(
                            label = stringResource(R.string.repeat),
                            description = stringResource(R.string.repeat_description),
                            icon = Icons.Default.Refresh,
                            onClick = ::repeatAction,
                            modifier = Modifier.weight(1f),
                        )
                        if (flow.value == Flow.DONE && shareReady.value) {
                            FahimniButton(
                                label = stringResource(R.string.share_button),
                                description = stringResource(R.string.share_button_description),
                                icon = Icons.Default.Share,
                                onClick = { requestShare() },
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                }
            }
            BottomBar(Screen.DETAIL)
        }
    }

    /** The photo alone. No screenshot or screen recording of it, and nothing that saves or sends it. */
    @Composable
    private fun PhotoScreen(photo: PaperPhoto) {
        DisposableEffect(Unit) {
            window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
            onDispose { window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE) }
        }
        PhotoViewer(photo.image, photo.description) { modifier ->
            FahimniButton(
                label = stringResource(R.string.close_photo),
                description = stringResource(R.string.close_photo_description),
                icon = Icons.Default.Close,
                onClick = { navigate(Screen.DETAIL) },
                modifier = modifier,
            )
        }
    }

    /**
     * "My papers", newest first: each paper is a large button that opens it, with its delete button. A question
     * (delete) replaces the list with yes / no.
     */
    @Composable
    private fun PapersScreen(papers: List<SavedPaper>?, message: Spoken?, confirm: Confirm?) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(MaterialTheme.colorScheme.background)
                .statusBarsPadding()
                .navigationBarsPadding()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (confirm != null) {
                Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                    if (message != null) MessageCard(message.text, 0)
                }
                YesNoButtons(::confirmYes, ::confirmNo)
            } else {
                Column(
                    modifier = Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    if (papers != null && papers.isEmpty()) {
                        Text(
                            text = stringResource(R.string.papers_none),
                            style = MaterialTheme.typography.headlineSmall,
                        )
                    }
                    papers?.forEachIndexed { index, paper ->
                        val line = stringResource(R.string.papers_item, (index + 1).toString(), speaker.line(paper))
                        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            FahimniButton(
                                label = line,
                                description = stringResource(R.string.open_paper_description, line),
                                icon = Icons.Default.PlayArrow,
                                onClick = { openSavedPaper(paper.id) },
                                modifier = Modifier.weight(3f),
                            )
                            FahimniButton(
                                label = stringResource(R.string.delete_paper),
                                description = stringResource(R.string.delete_paper_description, line),
                                icon = Icons.Default.Delete,
                                onClick = { requestDeletePaper(paper.id) },
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                }
                if (!papers.isNullOrEmpty()) {
                    FahimniButton(
                        label = stringResource(R.string.delete_all),
                        description = stringResource(R.string.delete_all_description),
                        icon = Icons.Default.Delete,
                        onClick = ::requestDeleteAll,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
            BottomBar(Screen.PAPERS)
        }
    }

    /** What kind of paper this is, in large letters. */
    @Composable
    private fun TypeHeading(label: String?) {
        if (label == null) return
        Text(
            text = label,
            style = MaterialTheme.typography.headlineMedium,
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth(),
        )
    }

    @Composable
    private fun YesNoButtons(onYes: () -> Unit, onNo: () -> Unit) {
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            FahimniButton(
                label = stringResource(R.string.answer_yes),
                description = stringResource(R.string.answer_yes_description),
                icon = Icons.Default.Check,
                onClick = onYes,
                modifier = Modifier.weight(1f),
            )
            FahimniButton(
                label = stringResource(R.string.answer_no),
                description = stringResource(R.string.answer_no_description),
                icon = Icons.Default.Close,
                onClick = onNo,
                modifier = Modifier.weight(1f),
            )
        }
    }

    /** The two places, at the bottom of every screen. The one you are on is highlighted and disabled. */
    @Composable
    private fun BottomBar(current: Screen) {
        val newPaper = stringResource(R.string.nav_new_paper)
        val papers = stringResource(R.string.my_papers)
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            NavButton(
                label = newPaper,
                description = if (current == Screen.CAPTURE) stringResource(R.string.nav_here, newPaper)
                else stringResource(R.string.nav_new_paper_description),
                icon = Icons.Default.Add,
                here = current == Screen.CAPTURE,
                onClick = { vibrate(this@MainActivity); navigate(Screen.CAPTURE) },
                modifier = Modifier.weight(1f),
            )
            NavButton(
                label = papers,
                description = if (current == Screen.PAPERS) stringResource(R.string.nav_here, papers)
                else stringResource(R.string.nav_papers_description),
                icon = Icons.AutoMirrored.Filled.List,
                here = current == Screen.PAPERS,
                onClick = { navigate(Screen.PAPERS) },
                modifier = Modifier.weight(1f),
            )
        }
    }

    @Composable
    private fun NavButton(
        label: String,
        description: String,
        icon: ImageVector,
        here: Boolean,
        onClick: () -> Unit,
        modifier: Modifier,
    ) {
        Button(
            onClick = onClick,
            enabled = !here,
            modifier = modifier
                .heightIn(min = 72.dp)
                .semantics { contentDescription = description },
            shape = RoundedCornerShape(20.dp),
            colors = ButtonDefaults.buttonColors(
                containerColor = MaterialTheme.colorScheme.surface,
                contentColor = MaterialTheme.colorScheme.onSurface,
                disabledContainerColor = MaterialTheme.colorScheme.primaryContainer,
                disabledContentColor = MaterialTheme.colorScheme.onPrimaryContainer,
            ),
            border = BorderStroke(
                if (here) 5.dp else 3.dp,
                if (here) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline,
            ),
            contentPadding = PaddingValues(8.dp),
        ) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Icon(imageVector = icon, contentDescription = null)
                Text(text = label, style = MaterialTheme.typography.labelLarge)
            }
        }
    }

    /** A big tap target: bordered, one action, read as one button by TalkBack. */
    @Composable
    private fun TapZone(
        description: String,
        onClick: () -> Unit,
        modifier: Modifier = Modifier,
        content: @Composable BoxScope.() -> Unit,
    ) {
        val shape = RoundedCornerShape(24.dp)
        Box(
            modifier = modifier
                .clip(shape)
                .border(3.dp, MaterialTheme.colorScheme.outline, shape)
                .clickable(onClick = onClick)
                .semantics {
                    contentDescription = description
                    role = Role.Button
                },
            content = content,
        )
    }

    @Composable
    private fun ZoneLabel(icon: ImageVector, label: String) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Icon(imageVector = icon, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(40.dp))
            Text(text = label, style = MaterialTheme.typography.headlineSmall)
        }
    }

    /** The sentence being spoken. Scrolls if it is too tall (for example at 200% font size). */
    @Composable
    private fun MessageCard(text: String, waitingCount: Int, screenShare: Float = 0.35f) {
        val maxHeight = (LocalConfiguration.current.screenHeightDp * screenShare).dp
        Card(
            // Its own TalkBack element: inside a tap zone, the zone's label would otherwise replace the text.
            modifier = Modifier.fillMaxWidth().semantics(mergeDescendants = true) {},
            shape = RoundedCornerShape(20.dp),
            colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.surface,
                contentColor = MaterialTheme.colorScheme.onSurface,
            ),
            border = BorderStroke(3.dp, MaterialTheme.colorScheme.outline),
        ) {
            Box(
                Modifier
                    .heightIn(max = maxHeight)
                    .verticalScroll(rememberScrollState())
                    .padding(16.dp)
            ) {
                Column {
                    Text(
                        text = text,
                        style = MaterialTheme.typography.headlineSmall,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    if (waitingCount > 0) {
                        Text(
                            text = pluralStringResource(R.plurals.waiting_papers, waitingCount, waitingCount),
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            }
        }
    }

    /** Large button: icon above a Derja word. The red is on the icon; the word carries the meaning. */
    @Composable
    private fun FahimniButton(
        label: String,
        description: String,
        icon: ImageVector,
        onClick: () -> Unit,
        modifier: Modifier = Modifier,
    ) {
        Button(
            onClick = onClick,
            modifier = modifier
                .heightIn(min = 80.dp)
                .semantics { contentDescription = description },
            shape = RoundedCornerShape(20.dp),
            colors = ButtonDefaults.buttonColors(
                containerColor = MaterialTheme.colorScheme.surface,
                contentColor = MaterialTheme.colorScheme.onSurface,
            ),
            border = BorderStroke(3.dp, MaterialTheme.colorScheme.outline),
            contentPadding = PaddingValues(12.dp),
        ) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                )
                Text(text = label, style = MaterialTheme.typography.labelLarge)
            }
        }
    }

    // ---- SCANNING -> CAPTURED ------------------------------------------------------------------

    /** Takes one photo. Only while SCANNING: nothing else may start a capture. */
    private fun capturePhoto(capture: ImageCapture, analysis: ImageAnalysis, analyzer: ScanAnalyzer) {
        if (flow.value != Flow.SCANNING) return
        val file = File(cacheDir, "paper_${System.currentTimeMillis()}.jpg")
        capture.takePicture(
            ImageCapture.OutputFileOptions.Builder(file).build(),
            ContextCompat.getMainExecutor(this),
            object : ImageCapture.OnImageSavedCallback {
                override fun onImageSaved(output: ImageCapture.OutputFileResults) {
                    if (!goTo(Flow.CAPTURED)) {
                        file.delete()  // the screen changed while the photo was being taken
                        return
                    }
                    // From here until "ورقة جديدة": no analysis, no auto-capture.
                    analysis.clearAnalyzer()
                    analyzer.stop()
                    analyzer.torchOff()
                    releaseCamera()  // the camera is closed and the preview is hidden (answer mode)
                    beginRun(file)
                }

                override fun onError(exception: ImageCaptureException) {
                    Log.e(TAG, "Photo failed", exception)
                    takeOverAudio()
                    announce(Guide.FAIL)  // still SCANNING
                    analyzer.resume()
                }
            },
        )
    }

    /** Unbinds every use case: the camera is off. [startScanning] shows a new preview that binds it again. */
    private fun releaseCamera() {
        cameraProvider?.unbindAll()
        cameraProvider = null
    }

    /** CAPTURED: say "captured" while the numbers are hidden in the background, then MASKING. */
    private fun beginRun(photo: File) {
        val session = ++scanSession
        val maskedFile = File(cacheDir, photo.nameWithoutExtension + "_masked.jpg")
        maskedCopy = maskedFile
        val masking = CompletableFuture.supplyAsync({
            try {
                SensitiveMasker().mask(photo, maskedFile)
            } finally {
                photo.delete()  // the original is never kept once the masked copy exists (or failed)
            }
        }, analysisExecutor)
        // The "captured" clip plays while the numbers are hidden. Nothing waits for it to end.
        takeOverAudio()
        announceQueued(Guide.CAPTURED, session)
        if (!goTo(Flow.MASKING)) return
        masking.whenComplete { result, _ ->
            runOnUiThread { if (session == scanSession) onMasked(result, session) }
        }
    }

    // ---- MASKING ----------------------------------------------------------------------------------

    /**
     * Automatic. If something was hidden, one short sentence is queued (no question). The path is chosen
     * at once: nothing waits for the clips to end.
     */
    private fun onMasked(result: SensitiveMasker.Result?, session: Int) {
        if (result == null) {  // nothing can be sent without a masked copy
            failAndScanAgain(session)
            return
        }
        // Labels and number of boxes only, never values.
        Log.d(FLOW, "masked labels=${result.labels} boxes=${result.findings.sumOf { it.boxes.size }}")
        if (result.findings.isNotEmpty()) {
            sensitive.value = result.findings
            announceQueued(Guide.MASKED, session)
        }
        choosePath(result.maskedFile, session)
    }

    /**
     * The backend cannot be reached (GET /health): the on-device read. Reachable: the backend, after the
     * one-time consent. The on-device read never runs when the backend is reachable.
     */
    private fun choosePath(maskedFile: File, session: Int) {
        ioExecutor.execute {
            val reachable = backend.health()
            runOnUiThread {
                if (session != scanSession) return@runOnUiThread
                // No backend: no voice (the buttons and the volume keys still work). Signalled for every paper.
                setReachable(reachable, signalAgain = true)
                readLater = !reachable
                if (!reachable) {
                    logPath("offline", "backend_unreachable")
                    answerOnDevice(maskedFile, session)
                } else if (goTo(Flow.UPLOADING)) {
                    if (hasConsent()) upload(maskedFile, session) else askConsent(maskedFile, session)
                }
            }
        }
    }

    // ---- Online or offline ------------------------------------------------------------------------

    /**
     * The backend can be reached or not. Falling back to offline: a short tone and a vibration, and "no
     * internet" stays on screen until it is reached again. [signalAgain]: also when already offline.
     */
    private fun setReachable(reachable: Boolean, signalAgain: Boolean = false) {
        voiceOnline = reachable
        val fell = !reachable && (signalAgain || !offline.value)
        offline.value = !reachable
        if (fell && visible) {
            enqueueSound(scanSession) { done ->
                vibrate(this, Buzz.OFFLINE)
                beeper.offline(done)
            }
        }
    }

    /** GET /health (2 seconds at most), then [then] on the UI thread. */
    private fun checkBackend(then: () -> Unit = {}) {
        if (!backend.configured) return then()
        CompletableFuture.supplyAsync { backend.health() }.whenComplete { reachable, _ ->
            runOnUiThread {
                setReachable(reachable == true)
                then()
            }
        }
    }

    /** A call failed on the network (a background thread): is the backend gone? */
    private fun noteNetworkError(e: BackendException) {
        if (e.reason != "network") return
        val reachable = backend.health()
        runOnUiThread { setReachable(reachable) }
    }

    // ---- UPLOADING --------------------------------------------------------------------------------

    private fun hasConsent() = prefs.getBoolean(KEY_CONSENT, false)

    /**
     * The consent, once, before the first upload. The yes / no buttons appear at once, while the recording
     * (res/raw/guide_consent) plays. Until it ends, volume down is ignored (the tap zones are not on screen
     * while a question is waiting). Yes is remembered.
     */
    private fun askConsent(maskedFile: File, session: Int) {
        pendingUpload = maskedFile
        consentClipPlaying = true
        pendingConfirm.value = Confirm.CONSENT  // answered by the buttons and volume keys only: no recording
        // The recording guide_consent, through the sound queue.
        announceQueued(Guide.CONSENT, session) {
            runOnUiThread { if (session == scanSession) consentClipPlaying = false }
        }
    }

    /** POST /analyze with the masked photo. */
    private fun upload(maskedFile: File, session: Int) {
        logPath("online")
        showThinking()
        ioExecutor.execute {
            val outcome = backend.read(maskedFile)
            runOnUiThread {
                if (session != scanSession) return@runOnUiThread
                when (outcome) {
                    is OnlineOutcome.Answer ->
                        if (outcome.message.isBlank()) failAndScanAgain(session)
                        else answerOnline(outcome, session)
                    is OnlineOutcome.Retake -> retake(outcome, session)
                    // A backend error: guide_fail, then scan again. Never the on-device read.
                    OnlineOutcome.Failed, OnlineOutcome.NotAvailable -> {
                        checkBackend()  // says so if the connection has gone
                        failAndScanAgain(session)
                    }
                }
            }
        }
    }

    /** guide_fail, then back to SCANNING. */
    private fun failAndScanAgain(session: Int) {
        announceQueued(Guide.FAIL, session) {
            runOnUiThread { if (session == scanSession) startScanning(introduce = true) }
        }
    }

    /** The backend asks for a new photo: the matching clip, or its message through /tts. Then scan again. */
    private fun retake(outcome: OnlineOutcome.Retake, session: Int) {
        val clip = when (outcome.reason) {
            "too_dark" -> Guide.DARK
            "blurry" -> Guide.BLUR
            "not_a_paper" -> Guide.NO_PAPER
            else -> null  // cut_off, numbers_not_clear: no clip, use the message
        }
        val scanAgain = { runOnUiThread { if (session == scanSession) startScanning(introduce = true) } }
        val message = outcome.message
        when {
            clip != null -> announceQueued(clip, session) { scanAgain() }
            !message.isNullOrBlank() -> speakSentences(message, session) { scanAgain() }
            else -> announceQueued(Guide.FAIL, session) { scanAgain() }
        }
    }

    // ---- ANSWER -----------------------------------------------------------------------------------

    /** Online: the backend message, sentence by sentence through /tts. */
    private fun answerOnline(answer: OnlineOutcome.Answer, session: Int) {
        if (!goTo(Flow.ANSWER)) return
        val facts = paperFacts(answer)
        keepPaper(facts)
        if (facts.refused) deleteMaskedCopy()  // medical or identity: the photo goes at once
        val read = firstReading.start { if (session == scanSession) enterDone(offline = false) }
        speakSentences(answer.message, session) { runOnUiThread(read) }
    }

    /** No connection, or no consent: read the masked photo on the phone and say what was found. */
    private fun answerOnDevice(maskedFile: File, session: Int) {
        if (!goTo(Flow.ANSWER)) return
        ioExecutor.execute {
            val facts = OfflineReader.read(maskedFile)
            runOnUiThread {
                if (session != scanSession) return@runOnUiThread
                val cannotRead = facts == null || facts.isEmpty
                val text = if (cannotRead) getString(R.string.offline_cannot_read) else offlineSentence(facts!!)
                if (!cannotRead) keepPaper(paperFacts(facts!!, text))
                answerSentences = listOf(text)  // for Repeat (the phone TTS reads it again)
                answerAudio = arrayOfNulls(1)
                offlineAnswer = true
                val read = firstReading.start { if (session == scanSession) enterDone(offline = true) }
                announceTextQueued(text, if (cannotRead) AvatarState.STOP else AvatarState.TALK, session) {
                    runOnUiThread(read)
                }
            }
        }
    }

    /** One fixed sentence from what was found, always followed by the "not verified" warning. */
    private fun offlineSentence(facts: OfflineFacts): String {
        val parts = mutableListOf<String>()
        facts.issuer?.let {
            val name = if (it == Issuer.STEG) R.string.issuer_steg else R.string.issuer_sonede
            parts += getString(R.string.offline_part_issuer, getString(name))
        }
        facts.amount?.let { parts += getString(R.string.offline_part_amount, it) }
        facts.deadline?.let {
            // A deadline before today is never read as upcoming.
            val passed = ReminderTimes.isOverdue(it.year, it.month, it.day, System.currentTimeMillis(), TimeZone.getDefault())
            parts += getString(
                if (passed) R.string.offline_part_deadline_passed else R.string.offline_part_deadline,
                spokenDeadline(it),
            )
        }
        parts += getString(R.string.offline_warning)
        return parts.joinToString(" ")
    }

    /**
     * Speaks [message] with one /tts call (several, one after the other, only for a long message).
     * The audio is kept in memory for Repeat, per chunk. If
     * /tts fails for a chunk, the phone TTS reads that chunk. [onAllDone] runs (on the UI thread) after the last one.
     * [remember] false: this is not an answer, so Repeat keeps the one before.
     */
    private fun speakSentences(
        message: String, session: Int, remember: Boolean = true, onAllDone: (() -> Unit)? = null,
    ) {
        val sentences = chunks(message)
        if (sentences.isEmpty()) { onAllDone?.invoke(); return }
        val seq = ++speechSeq
        val cache = arrayOfNulls<ByteArray>(sentences.size)
        if (remember) {
            answerSentences = sentences
            answerAudio = cache
            answerText.value = sentences.joinToString(" ")
        }
        val fetches = arrayOfNulls<CompletableFuture<ByteArray?>>(sentences.size)

        fun fetch(i: Int): CompletableFuture<ByteArray?> =
            fetches[i] ?: fetchAudio(sentences[i], cache, i).also { fetches[i] = it }

        fun next(i: Int) {
            if (session != scanSession || seq != speechSeq) return
            if (i >= sentences.size) { onAllDone?.invoke(); return }
            val current = fetch(i)
            // Never two /tts calls at once: ttsExecutor is a single thread, so a long message's next chunk
            // is only fetched after the current fetch is finished.
            if (i + 1 < sentences.size) fetch(i + 1)
            current.whenComplete { bytes, _ ->
                runOnUiThread {
                    if (session != scanSession || seq != speechSeq) return@runOnUiThread
                    // Starts only after any clip still playing. The card shows the text when the sound starts.
                    enqueueSound(session) { done ->
                        if (session != scanSession || seq != speechSeq) { done(); return@enqueueSound }
                        showSentence(sentences[i])
                        playSentence(sentences[i], bytes) { done(); next(i + 1) }
                    }
                }
            }
        }
        next(0)
    }

    /**
     * The audio of one chunk, from [cache] or from one /tts call, which fills [cache]. Null if it failed. All
     * calls run one after the other on ttsExecutor.
     */
    private fun fetchAudio(text: String, cache: Array<ByteArray?>, i: Int): CompletableFuture<ByteArray?> =
        CompletableFuture.supplyAsync({
            cache[i] ?: try {
                backend.tts(text).also { cache[i] = it }
            } catch (e: BackendException) {
                noteNetworkError(e)
                null
            }
        }, ttsExecutor)

    /** A new sentence: the backend's voice (/tts) when it may be used, otherwise the phone's. */
    private fun say(text: String, session: Int, remember: Boolean, onDone: () -> Unit) {
        if (backend.configured && voiceOnline && hasConsent()) {
            speakSentences(text, session, remember) { runOnUiThread(onDone) }
        } else {
            if (remember) {
                answerSentences = listOf(text)
                answerAudio = arrayOfNulls(1)
                answerText.value = text
            }
            announceTextQueued(text, AvatarState.TALK, session) { runOnUiThread(onDone) }
        }
    }

    /** Repeat: the cached audio again. A part that has not arrived yet is fetched; offline the phone reads it. */
    private fun replayAnswer(onFinished: (() -> Unit)? = null) {
        val sentences = answerSentences
        val cache = answerAudio
        val session = scanSession
        val seq = ++speechSeq
        clearSpeechQueue()  // Repeat takes over the audio
        vibrate(this)
        fun next(i: Int) {
            if (session != scanSession || seq != speechSeq) return
            if (i >= sentences.size) { onFinished?.let { runOnUiThread(it) }; return }
            fun play(bytes: ByteArray?) {
                showSentence(sentences[i])
                playSentence(sentences[i], bytes) { next(i + 1) }
            }
            val cached = cache[i]
            if (cached != null || !backendVoice()) {
                play(cached)
            } else {
                fetchAudio(sentences[i], cache, i).whenComplete { bytes, _ ->
                    runOnUiThread { if (session == scanSession && seq == speechSeq) play(bytes) }
                }
            }
        }
        next(0)
    }

    /** Plays the backend audio; without it (or if it cannot be played) the phone TTS reads the text. */
    private fun playSentence(text: String, bytes: ByteArray?, onDone: () -> Unit) {
        if (bytes == null) {
            audio.play(null, text, onDone = onDone)
        } else {
            audio.playAudio(bytes, onDone) { audio.play(null, text, onDone = onDone) }
        }
    }

    /**
     * The whole message is ONE chunk (one /tts call). Only if it is longer than [MAX_CHUNK_CHARS] is it
     * split, between sentences, into chunks that are fetched and played one after the other.
     */
    private fun chunks(message: String): List<String> {
        val text = message.trim()
        if (text.isEmpty()) return emptyList()
        if (text.length <= MAX_CHUNK_CHARS) return listOf(text)
        val result = mutableListOf<String>()
        val current = StringBuilder()
        fun flush() { if (current.isNotEmpty()) { result += current.toString(); current.clear() } }
        for (sentence in splitSentences(text)) {
            var rest = sentence
            while (rest.length > MAX_CHUNK_CHARS) {  // one very long sentence: cut at a space
                flush()
                val cut = rest.lastIndexOf(' ', MAX_CHUNK_CHARS).takeIf { it > 0 } ?: MAX_CHUNK_CHARS
                result += rest.substring(0, cut).trim()
                rest = rest.substring(cut).trim()
            }
            if (current.isNotEmpty() && current.length + 1 + rest.length > MAX_CHUNK_CHARS) flush()
            if (current.isNotEmpty()) current.append(' ')
            current.append(rest)
        }
        flush()
        return result
    }

    private fun splitSentences(message: String) =
        message.split(Regex("(?<=[.!?؟…])\\s+|\\n+")).map { it.trim() }.filter { it.isNotEmpty() }

    private fun showSentence(text: String) {
        runOnUiThread { spoken.value = Spoken(text, AvatarState.TALK) }
    }

    // ---- One sound at a time ------------------------------------------------------------------------
    // The clips of the run (captured, hidden numbers) and the answer's speech go through this queue:
    // each sound starts only when the one before it has ended. UI thread only.

    private val speechQueue = ArrayDeque<Pair<Int, (() -> Unit) -> Unit>>()
    private var queueSpeaking = false
    private var queueGen = 0

    /** [start] must begin one sound and call its argument when that sound has ended. Dropped if [session] is old. */
    private fun enqueueSound(session: Int, start: (done: () -> Unit) -> Unit) {
        speechQueue.addLast(session to start)
        pumpSpeech()
    }

    private fun pumpSpeech() {
        if (queueSpeaking) return
        while (true) {
            val (session, start) = speechQueue.removeFirstOrNull() ?: return
            if (session != scanSession) continue
            queueSpeaking = true
            val gen = queueGen
            var finished = false
            start {
                runOnUiThread {
                    if (!finished && gen == queueGen) { finished = true; queueSpeaking = false; pumpSpeech() }
                }
            }
            return
        }
    }

    /** Forget everything waiting, and stop counting the sound that is playing. Used when something takes over the audio. */
    private fun clearSpeechQueue() {
        speechQueue.clear()
        queueSpeaking = false
        queueGen++
    }

    private fun announceQueued(guide: Guide, session: Int, onDone: (() -> Unit)? = null) =
        enqueueSound(session) { done -> announce(guide) { done(); onDone?.invoke() } }

    private fun announceTextQueued(text: String, avatar: AvatarState, session: Int, onDone: (() -> Unit)? = null) =
        enqueueSound(session) { done -> announceText(text, avatar) { done(); onDone?.invoke() } }

    /** The THINK pose, while the photo is being analyzed. */
    private fun showThinking() {
        runOnUiThread { spoken.value = spoken.value?.copy(avatar = AvatarState.THINK) }
    }

    // ---- DONE -------------------------------------------------------------------------------------

    /**
     * The answer has been said. First: save its fields in "my papers"? ([offer] false: it is already saved.)
     * Then, offline, the photo for later; online, the commands and the waiting papers.
     */
    private fun enterDone(offline: Boolean, offer: Boolean = true) {
        if (!goTo(Flow.DONE)) return
        firstReading.clear()
        // The masked copy stays while a question may need it: saved (encrypted) on a yes, then deleted.
        val session = scanSession
        val next: () -> Unit = {
            if (!offline) {
                deleteMaskedCopy()
                startCommandMode(session)  // listens, then sends the waiting papers (processWaiting)
            } else if (maskedCopy != null) {
                askToSave()  // not asked once the photo is stored with the saved paper
            }
        }
        if (offer) offerToKeep(next) else next()
    }

    // ---- "My papers": save the fields ----------------------------------------------------------------

    /** Asks to save the answered paper (fields only), then runs [then]. At once if there is nothing to save. */
    private fun offerToKeep(then: () -> Unit) {
        if (!canKeep(paper)) {
            then()
            return
        }
        afterSave = then
        pendingConfirm.value = Confirm.KEEP
        askByVoice(Confirm.KEEP)
    }

    /**
     * Yes: the record and the masked photo are encrypted on the phone. A deadline still ahead: the reminder
     * is offered. Without a backend the same photo also waits to be read, with no second question.
     */
    private fun keepRecord() {
        val facts = paper ?: return finishSaving()
        val masked = maskedValues()
        val photo = maskedCopy
        maskedCopy = null  // this save owns it now: a new scan must not delete it first
        val later = readLater
        val session = scanSession
        val id = WaitingPapers.newId()
        ioExecutor.execute {
            val record = speaker.record(id, facts, masked, System.currentTimeMillis())
            val saved = waiting.saveRecord(record)
            val stored = saved && photo != null && waiting.savePhoto(photo, id, later)
            if (saved) photo?.delete()
            val remind = saved && ReminderScheduler.slotsFor(record).isNotEmpty()
            runOnUiThread {
                waitingCount.intValue = waiting.count()
                if (session != scanSession) {
                    photo?.delete()
                    return@runOnUiThread
                }
                if (saved) keptId = id else maskedCopy = photo  // not saved: what follows decides
                val result = getString(
                    when {
                        !saved -> R.string.keep_failed
                        stored && later -> R.string.keep_done_waiting
                        else -> R.string.keep_done
                    }
                )
                say(result, session, remember = false) {
                    if (session == scanSession) {
                        if (remind) askReminder(id) else finishSaving()
                    }
                }
            }
        }
    }

    private fun finishSaving() {
        val next = afterSave
        val leave = afterLeave
        afterSave = null
        afterLeave = null
        if (leave != null) leave() else next?.invoke()
    }

    /** Deletes the clear masked copy of this run (if any). Never touches the encrypted waiting papers. */
    private fun deleteMaskedCopy() {
        val file = maskedCopy ?: return
        maskedCopy = null
        ioExecutor.execute { file.delete() }
    }

    /** To the camera. [introduce] false when it is only on the way to another screen. */
    private fun startScanning(introduce: Boolean) {
        if (!goTo(Flow.SCANNING)) return
        clearSensitive()
        // Leaving answer mode shows the preview again: it builds a new analyzer and binds the camera.
        cameraEpoch.intValue++
        val session = scanSession
        val line = { if (introduce && session == scanSession) introduce(Screen.CAPTURE) }
        // The banner goes as soon as the backend answers again; the line is then said with its voice.
        if (offline.value) checkBackend { line() } else line()
    }

    // ---- Save for later (offline answer) ------------------------------------------------------------

    private fun askToSave() {
        pendingConfirm.value = Confirm.SAVE
        askByVoice(Confirm.SAVE)
    }

    /** Yes: the MASKED photo is encrypted into private storage. The clear copies are then deleted. */
    private fun saveForLater(then: (() -> Unit)?) {
        val masked = maskedCopy
        if (masked == null) {
            then?.invoke()
            return
        }
        maskedCopy = null
        val id = WaitingPapers.newId()  // no saved paper here: keepRecord would have taken the copy
        val session = scanSession
        ioExecutor.execute {
            val saved = waiting.save(masked, id) != null
            masked.delete()  // saved: only the encrypted copy remains. Not saved: nothing remains.
            runOnUiThread {
                waitingCount.intValue = waiting.count()
                if (session != scanSession) return@runOnUiThread
                val result = getString(if (saved) R.string.save_done else R.string.save_failed)
                say(result, session, remember = false) { if (session == scanSession) then?.invoke() }
            }
        }
    }

    // ---- Deadline reminders ---------------------------------------------------------------------------

    /** "Do you want a reminder?" with the existing yes / no flow (buttons, volume keys, voice). */
    private fun askReminder(id: String) {
        pendingReminderId = id
        pendingConfirm.value = Confirm.REMINDER
        askByVoice(Confirm.REMINDER)
    }

    /**
     * Yes to the reminder: on Android 13+ the notification permission comes first (spoken explanation, then the
     * system dialog, once). Refused: the alarms are set anyway and nothing more is asked; the rest of the app works.
     */
    private fun acceptReminder() {
        val id = pendingReminderId ?: return
        pendingReminderId = null
        val session = scanSession
        withNotificationPermission(session) {
            ioExecutor.execute {
                val record = waiting.record(id)?.withReminder(true)
                val count = if (record != null && waiting.saveRecord(record)) {
                    ReminderScheduler.schedule(this, record)
                } else 0
                runOnUiThread {
                    if (session != scanSession) return@runOnUiThread
                    if (count > 0) {
                        say(getString(R.string.reminder_set), session, remember = false) {
                            if (session == scanSession) finishSaving()
                        }
                    } else {
                        vibrate(this)
                        finishSaving()
                    }
                }
            }
        }
    }

    private fun withNotificationPermission(session: Int, proceed: () -> Unit) {
        val needed = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED && !prefs.getBoolean(KEY_NOTIF_REFUSED, false)
        if (!needed) {
            proceed()
            return
        }
        notifContinuation = proceed
        announce(Guide.NOTIF_PERMISSION) {
            runOnUiThread {
                if (session == scanSession && notifContinuation != null) {
                    notifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                } else {
                    notifContinuation = null
                }
            }
        }
    }

    private fun onNotifResult(granted: Boolean) {
        val next = notifContinuation
        notifContinuation = null
        if (!granted) prefs.edit().putBoolean(KEY_NOTIF_REFUSED, true).apply()  // never asked again
        next?.invoke()
    }

    // ---- A tapped reminder ----------------------------------------------------------------------------

    private fun rememberOpenRequest(intent: Intent?) {
        if (intent?.action != ReminderNotifier.ACTION_OPEN_PAPER) return
        pendingOpenPaper = intent.getStringExtra(ReminderNotifier.EXTRA_PAPER_ID)
        intent.action = null  // handled once: a rotation does not speak it again
    }

    /**
     * Speaks the paper of a tapped reminder, once the app can show it. If a scan is in the middle, the request
     * waits (the next time the camera is ready it is tried again).
     */
    private fun maybeOpenSavedPaper() {
        val id = pendingOpenPaper ?: return
        if (flow.value != Flow.SCANNING && flow.value != Flow.DONE && flow.value != Flow.PAPERS) return
        pendingOpenPaper = null
        whenLeaving { openSavedPaper(id) }
    }

    /** A paper chosen in the list, or a tapped reminder. */
    private fun openSavedPaper(id: String) {
        val session = scanSession
        ioExecutor.execute {
            val record = waiting.record(id)
            val photo = record?.let { saved ->
                waiting.photo(id)?.let { PaperPhoto(it.asImageBitmap(), speaker.photoDescription(saved)) }
            }
            runOnUiThread {
                if (session != scanSession) return@runOnUiThread
                if (record != null) showSavedPaper(record, photo) else vibrate(this)  // deleted since
            }
        }
    }

    /** Reads a saved paper with the answer path; then questions can be asked about it. */
    private fun showSavedPaper(saved: SavedPaper, photo: PaperPhoto?) {
        when (flow.value) {
            Flow.DONE -> startScanning(introduce = false)
            Flow.SCANNING, Flow.PAPERS -> clearSensitive()
            else -> return
        }
        val session = scanSession
        if (!goTo(Flow.ANSWER)) return
        releaseCamera()  // answer mode: the camera is off
        keptId = saved.id
        detail.value = saved
        paperPhoto.value = photo
        keepPaper(saved.facts())
        val read = firstReading.start { if (session == scanSession) enterDone(offline = false, offer = false) }
        say(speaker.replay(saved), session, remember = true, read)
    }

    // ---- "My papers": the list ------------------------------------------------------------------------

    /**
     * The list, on screen and read aloud; then a number, "delete", or another command. After a deletion,
     * [message] is said instead of the screen's line and the list.
     */
    private fun openPapers(message: String? = null) {
        // In the middle of a run: it is over first.
        if (flow.value != Flow.SCANNING && flow.value != Flow.DONE) startScanning(introduce = false)
        clearSensitive()
        if (!goTo(Flow.PAPERS)) return
        releaseCamera()
        vibrate(this)
        val session = scanSession
        ioExecutor.execute {
            val list = waiting.records()
            runOnUiThread { if (session == scanSession) savedPapers.value = list }
            val reachable = backend.health()
            runOnUiThread {
                if (session != scanSession) return@runOnUiThread
                setReachable(reachable)
                if (pendingConfirm.value != null) return@runOnUiThread
                if (message != null) say(message, session, remember = false) { listenCommand(session) }
                else introduce(Screen.PAPERS) { readPapers(session) }
            }
        }
    }

    private fun readPapers(session: Int) {
        val list = savedPapers.value ?: return
        say(speaker.papersList(list), session, remember = true) { listenCommand(session) }
    }

    /** next_deadline and total_due: computed on the phone from the saved fields, then spoken. */
    private fun speakFromPapers(session: Int, sentence: (List<SavedPaper>) -> String) {
        val token = voiceToken
        ioExecutor.execute {
            val text = sentence(waiting.records())
            runOnUiThread {
                if (token != voiceToken || session != scanSession) return@runOnUiThread
                say(text, session, remember = true) { listenCommand(session) }
            }
        }
    }

    private fun requestDeletePaper(id: String) {
        stopVoiceAndAudio()
        val session = scanSession
        ioExecutor.execute {
            val record = waiting.record(id)
            runOnUiThread {
                if (session != scanSession) return@runOnUiThread
                if (record == null) {
                    vibrate(this)
                } else {
                    pendingDelete = record
                    pendingConfirm.value = Confirm.DELETE_ONE
                    askByVoice(Confirm.DELETE_ONE)
                }
            }
        }
    }

    private fun requestDeleteAll() {
        stopVoiceAndAudio()
        pendingConfirm.value = Confirm.DELETE_ALL
        askByVoice(Confirm.DELETE_ALL)
    }

    /** Yes to a delete question: [id] null is delete all. Reminders are cancelled with the records. */
    private fun deleteSaved(id: String?) {
        val session = scanSession
        ioExecutor.execute {
            if (id == null) waiting.deleteAll() else waiting.delete(id)
            val list = waiting.records()
            runOnUiThread {
                waitingCount.intValue = waiting.count()
                if (session != scanSession) return@runOnUiThread
                val done = getString(if (id == null) R.string.all_deleted else R.string.paper_deleted)
                // The paper on screen is gone: up to the list.
                if (detail.value != null && (id == null || id == keptId)) return@runOnUiThread openPapers(done)
                if (id == null || id == keptId) forgetAnswer()
                if (flow.value == Flow.PAPERS) {
                    savedPapers.value = list
                    answerSentences = emptyList()  // the list that was read is out of date
                    answerAudio = emptyArray()
                }
                say(done, session, remember = false) { listenCommand(session) }
            }
        }
    }

    /** The paper on screen was deleted: nothing more can be asked or sent about it. */
    private fun forgetAnswer() {
        keptId = null
        paperPhoto.value = null
        paper = null
        shareReady.value = false
        shownType.value = null
        answerSentences = emptyList()
        answerAudio = emptyArray()
    }

    /**
     * Between two scans, with a connection: send the waiting papers one by one, while the app is open.
     * Each result is spoken, then the file is deleted. Needs the consent answer to be yes. Started after an
     * answer (DONE) or, by [waitingTick], from the camera screen.
     */
    private fun processWaiting() {
        // Never over a question, nor between the save question and what follows it.
        if (!hasConsent() || waitingCount.intValue == 0 || pendingConfirm.value != null || afterSave != null) return
        if (!queueRunning.compareAndSet(false, true)) return
        queueExecutor.execute {
            val fromCamera = AtomicInteger(-1)  // the session of an answer screen opened from the camera
            var asked = false
            try {
                while (visible) {
                    val reachable = backend.health()
                    runOnUiThread { setReachable(reachable) }
                    if (!reachable) break
                    val paper = waiting.files().firstOrNull() ?: break
                    val temp = File(cacheDir, "waiting_tmp.jpg")
                    try {
                        if (!waiting.decrypt(paper, temp)) { waiting.deletePhoto(paper); continue }
                        val started = scanSession
                        val outcome = backend.read(temp)
                        var message = when (outcome) {
                            is OnlineOutcome.Answer -> outcome.message
                            is OnlineOutcome.Retake -> outcome.message.orEmpty()
                            else -> {  // an error: keep the paper, and do not retry at once
                                nextWaitingTry = SystemClock.elapsedRealtime() + WAITING_RETRY_MS
                                break
                            }
                        }
                        val answer = outcome as? OnlineOutcome.Answer
                        // Medical or identity: deleted now, also if the sentence below is cut off.
                        val refused = answer != null && isRefused(answer.docType, answer.fields?.type)
                        if (refused) {
                            waiting.refuse(paper)
                            message += " " + getString(R.string.waiting_refused_deleted)
                            runOnUiThread { waitingCount.intValue = waiting.count() }
                        }
                        // Speak the result, wait until it has been said, then delete the paper.
                        val spokenIn = AtomicInteger(-1)
                        val said = CountDownLatch(1)
                        val ok = AtomicBoolean(false)
                        runOnUiThread {
                            // A new scan, a question or another screen while it was being read: not now.
                            val free = visible && scanSession == started && pendingConfirm.value == null &&
                                afterSave == null && (flow.value == Flow.SCANNING || flow.value == Flow.DONE)
                            if (!free) {
                                said.countDown()
                                return@runOnUiThread
                            }
                            if (flow.value == Flow.SCANNING) {  // to the answer screen, camera off
                                clearSensitive()
                                if (!goTo(Flow.ANSWER)) {
                                    said.countDown()
                                    return@runOnUiThread
                                }
                                releaseCamera()
                                fromCamera.set(scanSession)
                            }
                            val session = scanSession
                            spokenIn.set(session)
                            detail.value = null  // another paper is being read: the answer screen
                            photoOpen.value = false
                            paperPhoto.value = null
                            if (refused) forgetAnswer()  // nothing left to save, send or ask about
                            shownType.value = speaker.cleanLabel(answer?.typeLabel)
                            // Also run after a "repeat" that took over the first reading.
                            val read = firstReading.start {
                                if (session == scanSession) {
                                    if (flow.value == Flow.ANSWER) goTo(Flow.DONE)
                                    ok.set(true)
                                }
                                said.countDown()
                            }
                            speakSentences(getString(R.string.waiting_result_intro) + " " + message, session) {
                                runOnUiThread(read)
                            }
                        }
                        while (!said.await(1, TimeUnit.SECONDS)) {
                            if (!visible || spokenIn.get() >= 0 && spokenIn.get() != scanSession) break
                        }
                        if (!ok.get()) break
                        if (refused) continue
                        waiting.stopWaiting(paper)  // the photo stays only with a saved paper
                        runOnUiThread { waitingCount.intValue = waiting.count() }
                        if (answer != null &&
                            !afterWaitingAnswer(paper.nameWithoutExtension, answer, temp, spokenIn.get())
                        ) {
                            asked = true
                            break  // a question is being asked: the queue goes on after it
                        }
                    } finally {
                        temp.delete()
                    }
                }
            } finally {
                queueRunning.set(false)
                val session = fromCamera.get()
                if (session >= 0 && !asked) runOnUiThread {
                    // Came from the camera: listen, so that "a new paper" needs no screen.
                    if (session == scanSession && flow.value == Flow.DONE && pendingConfirm.value == null) {
                        startCommandMode(session)
                    }
                }
            }
        }
    }

    /**
     * A waiting paper has been read online. Already saved: its fields are updated. Not saved: ask, like after
     * any answer ([sent]: the masked photo that was uploaded, stored on a yes). Returns false when a question
     * was asked. Called on the queue thread.
     */
    private fun afterWaitingAnswer(id: String, answer: OnlineOutcome.Answer, sent: File, session: Int): Boolean {
        val facts = paperFacts(answer)
        if (!canKeep(facts)) return true
        val old = waiting.record(id)
        if (old != null) {
            val updated = speaker.record(id, facts, emptyList(), old.savedAt).withReminder(old.reminder)
            if (waiting.saveRecord(updated) && updated.reminder) {
                ReminderScheduler.cancel(this, id)  // the deadline may have been read differently
                ReminderScheduler.schedule(this, updated)
            }
            return true
        }
        val copy = File(cacheDir, "${id}_masked.jpg")  // [sent] goes now; this stays for the question
        try {
            sent.copyTo(copy, overwrite = true)
        } catch (e: IOException) {  // the paper is still offered, without its photo
            copy.delete()
        }
        runOnUiThread {
            if (session != scanSession || flow.value != Flow.DONE || pendingConfirm.value != null) {
                copy.delete()
                return@runOnUiThread
            }
            keptId = null
            keepDecided = false
            offlineAnswer = false
            deleteMaskedCopy()
            maskedCopy = copy
            readLater = false  // it has just been read
            keepPaper(facts)
            offerToKeep {
                deleteMaskedCopy()
                startCommandMode(session)
            }
        }
        return false
    }

    // ---- Questions with yes / no --------------------------------------------------------------

    /** "Read my numbers": warn first, then wait for the user to tap yes. */
    private fun requestRead() {
        if (saving()) return vibrate(this)
        stopVoiceAndAudio()  // the button can be tapped while a command is being listened for
        speechSeq++          // ... or during a replay
        pendingConfirm.value = Confirm.READ
        askByVoice(Confirm.READ)
    }

    /** True while "saved" is being said and the reminder comes next: nothing must cut that off. */
    private fun saving() = afterSave != null && pendingConfirm.value == null

    /** "Delete the waiting papers": ask first. Available at any time while papers are waiting. */
    /**
     * "Send": the summary is read, then yes / no, then the share sheet. Nothing leaves the phone until the
     * user picks an app.
     */
    private fun requestShare(confirmed: Boolean = false) {
        val facts = paper ?: return
        if (!facts.canShare) return
        if (saving()) return vibrate(this)
        stopVoiceAndAudio()  // the button can be tapped while a command is being listened for
        if (!confirmed) {
            pendingConfirm.value = Confirm.SHARE
            askByVoice(Confirm.SHARE)
            return
        }
        // "Yes, send it": the summary is read, then the share sheet opens without a question.
        val session = scanSession
        val summary = speaker.summary(facts, maskedValues()).replace("\n", " ")
        say(summary, session, remember = false) { if (session == scanSession) shareNow() }
    }

    private fun keepPaper(facts: PaperFacts) {
        paper = facts
        shareReady.value = facts.canShare
        shownType.value = speaker.cleanLabel(facts.typeLabel)
    }

    /** What /analyze said, as [PaperFacts]. */
    private fun paperFacts(answer: OnlineOutcome.Answer): PaperFacts {
        val fields = answer.fields
        return PaperFacts(
            fields?.type, fields?.issuer, fields?.amount, fields?.deadline, fields?.date,
            recap = answer.message, steps = answer.steps, docType = answer.docType, typeLabel = answer.typeLabel,
        )
    }

    /** The on-device read, as [PaperFacts]. */
    private fun paperFacts(facts: OfflineFacts, recap: String) = PaperFacts(
        type = null,
        issuer = facts.issuer?.name,
        amount = facts.amount,
        deadline = facts.deadline?.let { "${it.day}/${it.month}/${it.year}" },
        date = null,
        recap = recap,
        steps = emptyList(),
    )

    /** What was blacked out on the photo: it never goes into a summary or a question. */
    private fun maskedValues() = sensitive.value.map { it.value }

    /** Opens the Android share sheet with the text only. The user picks the person and the app. */
    private fun shareNow() {
        val text = speaker.summary(paper ?: return, maskedValues())
        vibrate(this)
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, text)
        }
        try {
            startActivity(Intent.createChooser(send, getString(R.string.share_chooser_title)))
        } catch (_: ActivityNotFoundException) {
            announce(Guide.FAIL)
        }
    }

    private fun requestDelete() {
        stopVoiceAndAudio()
        pendingConfirm.value = Confirm.DELETE
        // Asked from the camera screen: the last check of the connection may be old.
        val session = scanSession
        checkBackend {
            if (session == scanSession && pendingConfirm.value == Confirm.DELETE) askByVoice(Confirm.DELETE)
        }
    }

    private fun confirmYes() {
        val question = pendingConfirm.value
        pendingConfirm.value = null
        stopVoiceAndAudio()  // an answer by button or key ends the question prompt and the listening
        when (question) {
            Confirm.READ -> readNumbers()
            Confirm.SAVE -> {
                keepDecided = true
                val leave = afterLeave
                afterLeave = null
                saveForLater(leave)
            }
            Confirm.DELETE -> deleteWaiting()
            Confirm.SHARE -> shareNow()
            Confirm.REMINDER -> acceptReminder()
            Confirm.KEEP -> {
                keepDecided = true
                keepRecord()
            }
            Confirm.DELETE_ONE -> pendingDelete?.let { pendingDelete = null; deleteSaved(it.id) }
            Confirm.DELETE_ALL -> deleteSaved(null)
            Confirm.CONSENT -> {
                prefs.edit().putBoolean(KEY_CONSENT, true).apply()  // remembered
                pendingUpload?.let { upload(it, scanSession) }
            }
            null -> Unit
        }
    }

    private fun confirmNo() {
        val question = pendingConfirm.value
        pendingConfirm.value = null
        vibrate(this)
        stopVoiceAndAudio()
        if (question == Confirm.SAVE) {
            keepDecided = true
            deleteMaskedCopy()  // not saved: nothing is kept
            val leave = afterLeave
            afterLeave = null
            leave?.invoke()
        }
        if (question == Confirm.REMINDER) {
            pendingReminderId = null  // no reminder: the paper stays saved
            finishSaving()
        }
        if (question == Confirm.KEEP) {
            keepDecided = true
            finishSaving()
        }
        if (question == Confirm.DELETE_ONE || question == Confirm.DELETE_ALL) {
            pendingDelete = null
            listenCommand(scanSession)  // nothing deleted: back to the commands
        }
        if (question == Confirm.SHARE || question == Confirm.READ) listenCommand(scanSession)  // back to the questions
        // No consent: nothing is sent. The photo is read on the phone only.
        if (question == Confirm.CONSENT) {
            pendingUpload?.let {
                logPath("declined")
                voiceOnline = false  // no consent to process: nothing else is sent, not even a recording
                answerOnDevice(it, scanSession)
            }
        }
    }

    private fun deleteWaiting() {
        ioExecutor.execute {
            waiting.stopWaitingAll()  // the waiting photos only: "my papers" and their photos stay
            runOnUiThread {
                waitingCount.intValue = 0
                checkBackend { say(getString(R.string.waiting_deleted), scanSession, remember = false) {} }
            }
        }
    }

    /** Forget the previous run: values, cached answer, open question. Late results are dropped. */
    private fun clearSensitive() {
        scanSession++
        stopVoiceAndAudio()
        deleteMaskedCopy()
        pendingUpload = null
        answerSentences = emptyList()
        answerAudio = emptyArray()
        firstReading.clear()
        afterSave = null
        keptId = null
        paperPhoto.value = null
        readLater = false
        pendingDelete = null
        savedPapers.value = null
        detail.value = null
        photoOpen.value = false
        answerText.value = ""
        shownType.value = null
        afterLeave = null
        keepDecided = false
        offlineAnswer = false
        introUntil = 0
        pendingReminderId = null
        paper = null
        shareReady.value = false
        sensitive.value = emptyList()
        pendingConfirm.value = null
    }

    /**
     * Yes to "read my numbers": digit by digit by the phone's own voice, on-device only. Never shown, never
     * sent. Then the commands go on.
     */
    private fun readNumbers() {
        vibrate(this)
        audio.stop()
        val session = scanSession
        val resume = { if (session == scanSession) listenCommand(session) }
        val said = readNumbersAloud(
            sensitive.value,
            label = {
                getString(
                    when (it) {
                        SensitiveLabel.RIB -> R.string.sensitive_label_rib
                        SensitiveLabel.CARD -> R.string.sensitive_label_card
                        SensitiveLabel.CIN -> R.string.sensitive_label_cin
                        SensitiveLabel.NUMBER -> R.string.sensitive_label_number
                    }
                )
            },
            voice = { text, done -> speech?.speakOnDevice(text, done) == true },
            onDone = { runOnUiThread(resume) },
        )
        // No digit in this sentence.
        if (!said) announceText(getString(R.string.numbers_no_voice), AvatarState.STOP) { runOnUiThread(resume) }
    }

    // ---- Voice answers ------------------------------------------------------------------------------

    /**
     * Cancels any listening (its recording is deleted, nothing is sent). The sound queue is cleared too:
     * a cancelled recording never frees its place in it.
     */
    private fun cancelListening() {
        voiceToken++
        voice.cancel()
        micContinuation = null
        clearSpeechQueue()
    }

    /** Cancels any listening, and stops every sound. */
    private fun stopVoiceAndAudio() {
        consentClipPlaying = false
        cancelListening()
        audio.stop()
    }

    private fun micGranted() =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    /**
     * Voice needs the backend, a reachable connection and the user's consent to process. The app must be on
     * screen. The consent question itself is never answered by voice (see [listenYesNo]).
     */
    private fun voiceUsable() = visible && backend.configured && voiceOnline && hasConsent()

    /** Plays [question]'s prompt (a recording where there is one), then calls [onDone] on the UI thread. */
    private fun playQuestion(question: Confirm, onDone: () -> Unit) {
        val done = { runOnUiThread(onDone) }
        when (question) {
            Confirm.READ -> announce(Guide.SENSITIVE_WARNING, done)
            Confirm.CONSENT -> announce(Guide.CONSENT, done)
            Confirm.SAVE -> say(getString(R.string.save_question), scanSession, remember = false, done)
            Confirm.DELETE -> say(getString(R.string.delete_question), scanSession, remember = false, done)
            // The summary itself is read before the question.
            Confirm.SHARE -> paper?.let {
                val summary = speaker.summary(it, maskedValues()).replace("\n", " ")
                say(summary + " " + getString(R.string.share_question), scanSession, remember = false, done)
            }
            // A recorded clip; without it the text is shown and the phone vibrates (never read by TTS).
            Confirm.REMINDER -> announce(Guide.ASK_REMINDER, done)
            Confirm.KEEP -> say(getString(R.string.keep_question), scanSession, remember = false, done)
            Confirm.DELETE_ONE -> pendingDelete?.let {
                val text = getString(R.string.delete_one_question) + " " + speaker.line(it) + "."
                say(text, scanSession, remember = false, done)
            }
            Confirm.DELETE_ALL -> say(getString(R.string.delete_all_question), scanSession, remember = false, done)
        }
    }

    /** Asks [question] (buttons and keys are active at once), then listens for the answer. */
    private fun askByVoice(question: Confirm) {
        photoOpen.value = false
        val session = scanSession
        playQuestion(question) { listenYesNo(question, session) }
    }

    /**
     * ASK_YESNO, a beep, then about 4 seconds of recording sent to /intent. Only a clear yes or no answers.
     * Silence or anything else: NOT_UNDERSTOOD and ask again; after two failures the app waits for the volume
     * keys (USE_KEYS says so). If voice cannot be used at all (no microphone permission, no backend, an error) nothing is said.
     */
    private fun listenYesNo(question: Confirm, session: Int, failures: Int = 0) {
        fun stillAsking() = session == scanSession && pendingConfirm.value == question
        // Consent: no recording is made or sent before the user has agreed. Buttons and volume keys only.
        if (question == Confirm.CONSENT || !stillAsking() || !voiceUsable()) return
        withMic(session) {
            listenOnce(session, Guide.ASK_YESNO) { heard ->
                if (!stillAsking() || heard == null) return@listenOnce
                val move = voiceControl(heard.intent)?.let { destination(screen(), it) }
                if (move != null) return@listenOnce navigate(move)
                val asked = when (question) {
                    Confirm.SHARE -> VoiceIntent.SHARE
                    Confirm.DELETE, Confirm.DELETE_ALL -> VoiceIntent.DELETE_ALL
                    else -> null
                }
                when (yesNoStep(heard.intent, failures, heard.affirmed, asked)) {
                    YesNoStep.YES -> confirmYes()
                    YesNoStep.NO -> confirmNo()
                    YesNoStep.REPLAY -> playQuestion(question) { listenYesNo(question, session, failures) }
                    YesNoStep.ASK_AGAIN -> announceQueued(Guide.NOT_UNDERSTOOD, session) {
                        runOnUiThread { listenYesNo(question, session, failures + 1) }
                    }
                    YesNoStep.WAIT_FOR_KEYS -> announce(Guide.USE_KEYS)
                }
            }
        }
    }

    /**
     * After the answer is read: COMMANDS_HELP (once per session), then one listening. When it is over, the waiting
     * papers are sent. Without voice, the waiting papers are sent at once.
     */
    private fun startCommandMode(session: Int) {
        if (!voiceUsable() || !micGranted() && prefs.getBoolean(KEY_MIC_REFUSED, false)) {
            processWaiting()
            return
        }
        if (commandsHelpPlayed) {
            listenCommand(session)
        } else {
            commandsHelpPlayed = true
            announceQueued(Guide.COMMANDS_HELP, session) { runOnUiThread { listenCommand(session) } }
        }
    }

    /** True if the backend's voice may be used for a new sentence. */
    private fun backendVoice() = backend.configured && voiceOnline && hasConsent()

    /**
     * What the backend has no intent for: a number of the list, or "delete". Returns false if [request] is not
     * something to do here; it is then handled like any other command.
     */
    private fun handleListRequest(request: ListRequest, intent: VoiceIntent): Boolean {
        val list = if (flow.value == Flow.PAPERS) savedPapers.value.orEmpty() else null
        return when (request) {
            is ListRequest.Open -> {
                val chosen = list?.getOrNull(request.number - 1)
                val free = intent == VoiceIntent.UNKNOWN || intent == VoiceIntent.MY_PAPERS ||
                    intent == VoiceIntent.SCAN_ANOTHER  // "ورقة ثانية" in the list: the second one
                if (chosen == null || !free) false else { openSavedPaper(chosen.id); true }
            }
            is ListRequest.Delete -> {
                // Without a number: the only paper of the list, or the one being looked at.
                val id = if (list == null) keptId
                else if (request.number != null) list.getOrNull(request.number - 1)?.id
                else list.singleOrNull()?.id
                if (id == null) false else { requestDeletePaper(id); true }
            }
            ListRequest.DeleteAll -> { requestDeleteAll(); true }
        }
    }

    /**
     * One command or question. After each answer it listens again. It ends on "stop", after two silences in a
     * row (see [ListenTurns]), or when the user does something else; then the waiting papers are sent.
     */
    private fun listenCommand(session: Int, turns: ListenTurns = ListenTurns()) {
        fun stillHere() = session == scanSession && pendingConfirm.value == null &&
            (flow.value == Flow.DONE || flow.value == Flow.PAPERS)
        fun finish() { if (stillHere() && flow.value == Flow.DONE) processWaiting() }
        if (!stillHere()) return
        if (!voiceUsable()) { finish(); return }
        withMic(session, onUnavailable = { finish() }) {
            listenOnce(session, prompt = null) { heard ->
                if (!stillHere()) return@listenOnce
                if (heard == null) { finish(); return@listenOnce }
                val request = listRequest(heard.transcript, savedPapers.value?.size ?: 0)
                if (request != null && handleListRequest(request, heard.intent)) return@listenOnce
                val command = commandFor(heard.intent, heard.transcript, sensitive.value.isNotEmpty())
                // Names and a flag only: never audio, never a transcript.
                Log.d(VOICE, "intent=${heard.intent.name.lowercase()} action=${command.name.lowercase()} " +
                    "cachedAnswer=${answerIsCached(answerSentences, answerAudio)}")
                when (command) {
                    VoiceCommand.REPEAT -> repeatAnswer { listenCommand(session) }
                    VoiceCommand.SCAN_ANOTHER, VoiceCommand.GO_BACK ->
                        voiceControl(heard.intent)?.let { destination(screen(), it) }?.let { navigate(it) }
                    VoiceCommand.READ_NUMBERS -> requestRead()
                    VoiceCommand.SHARE ->
                        if (paper?.canShare == true) requestShare(confirmed = heard.affirmed)
                        else notUnderstood(session, turns.miss())
                    VoiceCommand.STOP -> {
                        stopVoiceAndAudio()
                        speechSeq++  // a replay that was running is over
                        vibrate(this)
                    }
                    VoiceCommand.MY_PAPERS ->
                        if (screen() == Screen.PAPERS) readPapers(session) else navigate(Screen.PAPERS)
                    VoiceCommand.NEXT_DEADLINE -> speakFromPapers(session) { speaker.nextDeadline(it) }
                    VoiceCommand.TOTAL_DUE -> speakFromPapers(session) { speaker.totalDue(it) }
                    VoiceCommand.DELETE_ALL -> requestDeleteAll()
                    VoiceCommand.ASK_AMOUNT -> answerQuestion(Question.AMOUNT, session, turns)
                    VoiceCommand.ASK_DEADLINE -> answerQuestion(Question.DEADLINE, session, turns)
                    VoiceCommand.ASK_WHERE_TO_GO -> answerQuestion(Question.WHERE_TO_GO, session, turns)
                    VoiceCommand.ASK_ISSUER -> answerQuestion(Question.ISSUER, session, turns)
                    VoiceCommand.ASK_FREE -> askBackend(heard.transcript, session, turns)
                    VoiceCommand.SILENCE -> {
                        val next = turns.silence()
                        if (next != null) notUnderstood(session, next) else { vibrate(this); finish() }
                    }
                    VoiceCommand.NOT_UNDERSTOOD -> notUnderstood(session, turns.miss())
                    VoiceCommand.IGNORE -> {
                        vibrate(this)
                        turns.miss()?.let { listenCommand(session, it) } ?: finish()
                    }
                }
            }
        }
    }

    /** guide_not_understood, then listen again with [next]; null: stop there and send the waiting papers. */
    private fun notUnderstood(session: Int, next: ListenTurns?) {
        announceQueued(Guide.NOT_UNDERSTOOD, session) {
            runOnUiThread {
                if (next != null) listenCommand(session, next)
                else if (session == scanSession && flow.value == Flow.DONE) processWaiting()
            }
        }
    }

    /** A question with a fixed answer, built from the fields. */
    private fun answerQuestion(question: Question, session: Int, turns: ListenTurns) {
        val facts = paper ?: return notUnderstood(session, turns.miss())
        say(speaker.answer(question, facts, maskedValues()), session, remember = true) { listenCommand(session) }
    }

    /** Any other question: POST /ask. The question and the answer are never logged. */
    private fun askBackend(question: String, session: Int, turns: ListenTurns) {
        val facts = paper ?: return notUnderstood(session, turns.miss())
        val request = speaker.askRequest(question, facts, maskedValues())
        val token = voiceToken  // a key, a button or a new scan meanwhile: the answer is dropped
        showThinking()
        voiceExecutor.execute {
            val reply = try { backend.ask(request) } catch (e: BackendException) { noteNetworkError(e); null }
            runOnUiThread {
                if (token != voiceToken || session != scanSession) return@runOnUiThread
                if (reply == null) {
                    val next = turns.miss()
                    sayVoiceFailed(session) {
                        if (next != null) listenCommand(session, next)
                        else if (session == scanSession && flow.value == Flow.DONE) processWaiting()
                    }
                } else {
                    say(reply.answer, session, remember = true) {
                        // An answer that is not from the paper counts as a miss: noise cannot loop for ever.
                        val next = if (reply.grounded) ListenTurns() else turns.miss()
                        if (next != null) listenCommand(session, next)
                        else if (session == scanSession && flow.value == Flow.DONE) processWaiting()
                    }
                }
            }
        }
    }

    /**
     * One listening: [prompt] (if any) and a beep go through the sound queue, then the recording. [onResult]
     * gets what was said, or null if voice could not be used (the buttons and keys remain).
     * The recording is deleted right after the /intent call, or at once if the listening is cancelled.
     */
    private fun listenOnce(session: Int, prompt: Guide?, onResult: (Heard?) -> Unit) {
        val token = ++voiceToken
        fun alive() = token == voiceToken && session == scanSession
        enqueueSound(session) { done ->
            fun beepAndRecord() {
                if (!alive()) { done(); return }
                beeper.beep {
                    if (!alive()) { done(); return@beep }
                    voice.record(VoiceConfig.RECORD_MS) { file ->
                        done()  // the sound queue is free while the recording is being sent
                        if (file == null) {
                            if (alive()) onResult(null)
                        } else {
                            sendRecording(file) { heard ->
                                if (!alive()) return@sendRecording
                                if (heard == null) sayVoiceFailed(session)  // never silent
                                onResult(heard)
                            }
                        }
                    }
                }
            }
            if (prompt == null) beepAndRecord() else announce(prompt) { runOnUiThread { beepAndRecord() } }
        }
    }

    /** The service did not answer a recording or a question: said by the phone itself, buttons still work. */
    private fun sayVoiceFailed(session: Int, then: () -> Unit = {}) {
        announceTextQueued(getString(R.string.voice_failed), AvatarState.STOP, session) { runOnUiThread(then) }
    }

    /** POST /intent, then delete the recording whatever happened. [onResult] runs on the UI thread. */
    private fun sendRecording(file: File, onResult: (Heard?) -> Unit) {
        voiceExecutor.execute {
            val heard = try {
                backend.intent(file)
            } catch (e: BackendException) {
                noteNetworkError(e)
                null
            } finally {
                file.delete()
            }
            runOnUiThread { onResult(heard) }
        }
    }

    /**
     * Runs [proceed] when the microphone may be used. The first time, MIC_PERMISSION is played before the system
     * dialog. If it was refused, nothing is said and [onUnavailable] runs: the volume keys and tap zones remain.
     */
    private fun withMic(session: Int, onUnavailable: () -> Unit = {}, proceed: () -> Unit) {
        when {
            micGranted() -> proceed()
            prefs.getBoolean(KEY_MIC_REFUSED, false) -> onUnavailable()
            else -> {
                val token = voiceToken
                fun current() = token == voiceToken && session == scanSession
                micContinuation = { granted -> if (granted && current()) proceed() else onUnavailable() }
                announce(Guide.MIC_PERMISSION) {
                    runOnUiThread {
                        if (current()) micLauncher.launch(Manifest.permission.RECORD_AUDIO) else micContinuation = null
                    }
                }
            }
        }
    }

    private fun onMicResult(granted: Boolean) {
        val next = micContinuation
        micContinuation = null
        // Refused: not asked again, the volume keys and tap zones remain (nothing is said).
        if (!granted) prefs.edit().putBoolean(KEY_MIC_REFUSED, true).apply()
        next?.invoke(granted)
    }

    private companion object {
        /** Messages that are not scan guidance: Repeat never replays them while scanning. */
        val NOT_SCAN_GUIDANCE = setOf(
            Guide.CAPTURED, Guide.PERMISSION, Guide.DENIED, Guide.MASKED, Guide.CONSENT, Guide.ASK_YESNO,
            Guide.COMMANDS_HELP, Guide.NOT_UNDERSTOOD, Guide.SENSITIVE_WARNING, Guide.MIC_PERMISSION,
            Guide.USE_KEYS, Guide.ASK_REMINDER, Guide.NOTIF_PERMISSION,
        )
        const val KEY_MIC_REFUSED = "mic_refused"
        const val KEY_NOTIF_REFUSED = "notif_refused"
        const val TAG = "MainActivity"
        const val VOICE = "Voice"
        const val FLOW = "Flow"
        const val MAX_CHUNK_CHARS = 400
        const val INTRO_MAX_MS = 10_000L  // scan guidance never waits longer for the camera's line
        const val KEY_CONSENT = "consent_process"
    }
}
