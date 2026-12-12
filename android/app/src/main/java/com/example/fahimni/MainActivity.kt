package com.example.fahimni

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.util.Size
import androidx.activity.ComponentActivity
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
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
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
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import com.example.fahimni.ui.theme.FahimniTheme
import java.io.File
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
    private val coordinator = SpeechCoordinator({ audio.isBusy }) { guide ->
        if (flow.value == Flow.SCANNING) announce(guide)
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

    /** A question waiting for yes (أيه) or no. */
    private enum class Confirm { READ, SAVE, DELETE, CONSENT, SHARE }

    /** Sensitive values found on the photo. Memory only: never written to disk, never logged. */
    private val sensitive = mutableStateOf<List<Finding>>(emptyList())
    private val pendingConfirm = mutableStateOf<Confirm?>(null)

    // The backend (BACKEND_URL and APP_KEY come from local.properties).
    private val backend = BackendClient()
    private val ttsExecutor = Executors.newSingleThreadExecutor()  // /tts calls, one after the other
    private val prefs by lazy { getSharedPreferences("fahimni", MODE_PRIVATE) }
    private var pendingUpload: File? = null  // the masked copy waiting for the consent answer (path only)

    // The last spoken answer, for Repeat: sentences and their audio. Memory only, never saved.
    private var answerSentences: List<String> = emptyList()
    private var answerAudio: Array<ByteArray?> = emptyArray()

    /** The summary for "share with a trusted person": built from the answer only. Memory only, never logged. */
    private var shareText: String? = null
    private val shareReady = mutableStateOf(false)

    // Offline mode.
    private lateinit var network: NetworkMonitor
    private lateinit var waiting: WaitingPapers
    private val waitingCount = mutableIntStateOf(0)
    private val ioExecutor = Executors.newSingleThreadExecutor()     // reading, saving, deleting
    private val queueExecutor = Executors.newSingleThreadExecutor()  // waiting papers, one by one
    private val queueRunning = AtomicBoolean(false)
    @Volatile private var visible = false
    private var maskedCopy: File? = null  // the masked copy of this run (path only); the original is deleted at once

    // ---- The flow: one state at a time --------------------------------------------------------

    /** The scan flow, in order. Only one state is active; [goTo] is the only way to change it. */
    private enum class Flow { SCANNING, CAPTURED, MASKING, UPLOADING, ANSWER, DONE }

    private val flow = mutableStateOf(Flow.SCANNING)

    /** Allowed moves. DONE can also be reached from any middle state when the user leaves the screen. */
    private val allowed = mapOf(
        Flow.SCANNING to setOf(Flow.CAPTURED),
        Flow.CAPTURED to setOf(Flow.MASKING, Flow.SCANNING, Flow.DONE),
        Flow.MASKING to setOf(Flow.UPLOADING, Flow.ANSWER, Flow.SCANNING, Flow.DONE),
        Flow.UPLOADING to setOf(Flow.ANSWER, Flow.SCANNING, Flow.DONE),
        Flow.ANSWER to setOf(Flow.DONE, Flow.SCANNING),
        Flow.DONE to setOf(Flow.SCANNING),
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
        audio = AudioPlayer(this) { speech }
        waiting = WaitingPapers(this)
        network = NetworkMonitor(this)
        waitingCount.intValue = waiting.count()
        // Leftovers of an earlier run (a crash, or the app was killed): delete them.
        ioExecutor.execute {
            cacheDir.listFiles { f -> f.name.startsWith("paper_") && f.name.endsWith(".jpg") ||
                f.name.endsWith("_masked.jpg") }?.forEach { it.delete() }
        }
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
        network.start { runOnUiThread { if (flow.value == Flow.DONE) processWaiting() } }
        resumeAsk?.invoke()
    }

    override fun onStop() {
        visible = false
        network.stop()
        clearSensitive()
        audio.stop()
        releaseCamera()  // not in use in the background
        cameraEpoch.intValue++  // while scanning: a new preview binds the camera when the app comes back
        // Leaving in the middle of a run: it is over. "صوّر ورقة أخرى" starts a new scan.
        if (flow.value != Flow.SCANNING && flow.value != Flow.DONE) goTo(Flow.DONE)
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
        super.onDestroy()
    }

    /** One key sets the card text, the avatar, the vibration and the sound (recording, or TTS). */
    private fun announce(guide: Guide, onDone: (() -> Unit)? = null) {
        val decidedAt = SystemClock.elapsedRealtime()
        val text = getString(guide.text)
        val isScanGuidance = guide != Guide.CAPTURED && guide != Guide.PERMISSION &&
            guide != Guide.DENIED && guide != Guide.MASKED
        if (isScanGuidance) lastGuidance = guide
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

        val papersMessage = stringResource(R.string.my_papers_placeholder)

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

        when (step) {
            Step.Asking -> Box(Modifier.fillMaxSize())

            Step.Denied -> DeniedScreen(onRetry = {
                audio.stop()
                step = Step.Asking
                launcher.launch(Manifest.permission.CAMERA)
            })

            Step.Camera -> CameraScreen(
                message = spoken.value,
                onCameraReady = {
                    if (!cameraAnnounced) {
                        cameraAnnounced = true
                        announce(Guide.WELCOME)
                    }
                },
                onMyPapers = {
                    announceText(papersMessage, AvatarState.TALK)
                },
                hasSensitive = sensitive.value.isNotEmpty(),
                confirm = pendingConfirm.value,
                waitingCount = waitingCount.intValue,
                answerMode = flow.value != Flow.SCANNING,
                canShare = flow.value == Flow.DONE && shareReady.value,
                onShare = ::requestShare,
                cameraEpoch = cameraEpoch.intValue,
                onScanAnother = { startScanning(announceNoPaper = true) },
                onRead = ::requestRead,
                onDelete = ::requestDelete,
                onYes = ::confirmYes,
                onNo = ::confirmNo,
                onRepeat = {
                    // Always enabled. announce() stops any sound first, then plays the new one.
                    when (flow.value) {
                        Flow.SCANNING -> lastGuidance?.let { announce(it) } ?: vibrate(context)
                        Flow.ANSWER, Flow.DONE ->
                            if (answerSentences.isNotEmpty()) replayAnswer() else vibrate(context)  // no network
                        else -> vibrate(context)  // CAPTURED, MASKING, UPLOADING: nothing to repeat yet
                    }
                },
            )
        }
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
        onMyPapers: () -> Unit,
        onRepeat: () -> Unit,
        hasSensitive: Boolean,
        confirm: Confirm?,
        waitingCount: Int,
        answerMode: Boolean,
        canShare: Boolean,
        onShare: () -> Unit,
        cameraEpoch: Int,
        onScanAnother: () -> Unit,
        onRead: () -> Unit,
        onDelete: () -> Unit,
        onYes: () -> Unit,
        onNo: () -> Unit,
    ) {
        if (answerMode) {
            AnswerScreen(message, confirm, canShare, onShare, onRepeat, onScanAnother, onYes, onNo)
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

                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    FahimniButton(
                        label = stringResource(R.string.my_papers),
                        description = stringResource(R.string.my_papers_description),
                        icon = Icons.AutoMirrored.Filled.List,
                        onClick = onMyPapers,
                        modifier = Modifier.weight(1f),
                    )
                    FahimniButton(
                        label = stringResource(R.string.repeat),
                        description = stringResource(R.string.repeat_description),
                        icon = Icons.Default.Refresh,
                        onClick = onRepeat,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }
    }

    /**
     * Answer mode, same screen: the camera is closed and the preview hidden. A large avatar (THINK while
     * waiting, TALK while speaking), the message card, and Repeat and "scan another paper". Only while a
     * question is waiting (consent, save) are yes / no shown instead of them.
     */
    @Composable
    private fun AnswerScreen(
        message: Spoken?,
        confirm: Confirm?,
        canShare: Boolean,
        onShare: () -> Unit,
        onRepeat: () -> Unit,
        onScanAnother: () -> Unit,
        onYes: () -> Unit,
        onNo: () -> Unit,
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(MaterialTheme.colorScheme.background)
                .statusBarsPadding()
                .navigationBarsPadding()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                FahimniAvatar(
                    state = message?.avatar ?: AvatarState.THINK,
                    modifier = Modifier.size(220.dp),
                )
            }
            if (message != null) MessageCard(message.text, 0)
            if (confirm != null) {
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
                // Only once the answer has been said, and only if there is a summary to share.
                if (canShare) {
                    FahimniButton(
                        label = stringResource(R.string.share_button),
                        description = stringResource(R.string.share_button_description),
                        icon = Icons.Default.Share,
                        onClick = onShare,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    FahimniButton(
                        label = stringResource(R.string.repeat),
                        description = stringResource(R.string.repeat_description),
                        icon = Icons.Default.Refresh,
                        onClick = onRepeat,
                        modifier = Modifier.weight(1f),
                    )
                    FahimniButton(
                        label = stringResource(R.string.scan_another),
                        description = stringResource(R.string.scan_another_description),
                        icon = Icons.Default.Add,
                        onClick = onScanAnother,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }
    }

    /** The sentence being spoken. Scrolls if it is too tall (for example at 200% font size). */
    @Composable
    private fun MessageCard(text: String, waitingCount: Int) {
        val maxHeight = (LocalConfiguration.current.screenHeightDp * 0.35f).dp
        Card(
            modifier = Modifier.fillMaxWidth(),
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
                    if (!goTo(Flow.CAPTURED)) return
                    // From here until "صوّر ورقة أخرى": no analysis, no auto-capture.
                    analysis.clearAnalyzer()
                    analyzer.stop()
                    analyzer.torchOff()
                    releaseCamera()  // the camera is closed and the preview is hidden (answer mode)
                    beginRun(file)
                }

                override fun onError(exception: ImageCaptureException) {
                    Log.e(TAG, "Photo failed", exception)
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
                if (!reachable) {
                    logPath("offline", "backend_unreachable")
                    answerOnDevice(maskedFile, session)
                } else if (goTo(Flow.UPLOADING)) {
                    if (hasConsent()) upload(maskedFile, session) else askConsent(maskedFile, session)
                }
            }
        }
    }

    // ---- UPLOADING --------------------------------------------------------------------------------

    private fun hasConsent() = prefs.getBoolean(KEY_CONSENT, false)

    /**
     * The consent text, once, before the first upload. It is spoken first (/tts, or the phone TTS if
     * that fails), and only when it has ended do the yes / no buttons appear. Yes is remembered.
     */
    private fun askConsent(maskedFile: File, session: Int) {
        pendingUpload = maskedFile
        val text = getString(R.string.backend_consent)
        CompletableFuture.supplyAsync({
            try { backend.tts(text) } catch (_: BackendException) { null }
        }, ttsExecutor).whenComplete { bytes, _ ->
            runOnUiThread {
                if (session != scanSession) return@runOnUiThread
                enqueueSound(session) { done ->
                    showSentence(text)
                    vibrate(this)
                    playSentence(text, bytes) {
                        done()
                        runOnUiThread { if (session == scanSession) pendingConfirm.value = Confirm.CONSENT }
                    }
                }
            }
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
                        else answerOnline(outcome.message, outcome.fields, session)
                    is OnlineOutcome.Retake -> retake(outcome, session)
                    // A backend error: guide_fail, then scan again. Never the on-device read.
                    OnlineOutcome.Failed, OnlineOutcome.NotAvailable -> failAndScanAgain(session)
                }
            }
        }
    }

    /** guide_fail, then back to SCANNING. */
    private fun failAndScanAgain(session: Int) {
        announceQueued(Guide.FAIL, session) {
            runOnUiThread { if (session == scanSession) startScanning(announceNoPaper = false) }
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
        val scanAgain = { runOnUiThread { if (session == scanSession) startScanning(announceNoPaper = false) } }
        val message = outcome.message
        when {
            clip != null -> announceQueued(clip, session) { scanAgain() }
            !message.isNullOrBlank() -> speakSentences(message, session) { scanAgain() }
            else -> announceQueued(Guide.FAIL, session) { scanAgain() }
        }
    }

    // ---- ANSWER -----------------------------------------------------------------------------------

    /** Online: the backend message, sentence by sentence through /tts. */
    private fun answerOnline(message: String, fields: AnswerFields?, session: Int) {
        if (!goTo(Flow.ANSWER)) return
        setShareSummary(fields, message)
        speakSentences(message, session) { enterDone(askToSave = false) }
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
                if (!cannotRead) setShareSummary(null, text)  // the sentence already says issuer, amount and date
                answerSentences = listOf(text)  // for Repeat (the phone TTS reads it again)
                answerAudio = arrayOfNulls(1)
                announceTextQueued(text, if (cannotRead) AvatarState.STOP else AvatarState.TALK, session) {
                    runOnUiThread { if (session == scanSession) enterDone(askToSave = true) }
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
            val month = resources.getStringArray(R.array.months)[it.month - 1]
            parts += getString(R.string.offline_part_deadline, "${it.day} $month ${it.year}")
        }
        parts += getString(R.string.offline_warning)
        return parts.joinToString(" ")
    }

    /**
     * Speaks [message] with one /tts call (several, one after the other, only for a long message).
     * The audio is kept in memory for Repeat, per chunk. If
     * /tts fails for a chunk, the phone TTS reads that chunk. [onAllDone] runs (on the UI thread) after the last one.
     */
    private fun speakSentences(message: String, session: Int, onAllDone: (() -> Unit)? = null) {
        val sentences = chunks(message)
        if (sentences.isEmpty()) { onAllDone?.invoke(); return }
        val seq = ++speechSeq
        answerSentences = sentences
        val cache = arrayOfNulls<ByteArray>(sentences.size)
        answerAudio = cache
        val fetches = arrayOfNulls<CompletableFuture<ByteArray?>>(sentences.size)

        fun fetch(i: Int): CompletableFuture<ByteArray?> = fetches[i]
            ?: CompletableFuture.supplyAsync({
                try { backend.tts(sentences[i]) } catch (_: BackendException) { null }
            }, ttsExecutor).also { fetches[i] = it }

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
                    cache[i] = bytes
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

    /** Repeat: the cached audio again. No network call. */
    private fun replayAnswer() {
        val sentences = answerSentences
        val cache = answerAudio
        val session = scanSession
        val seq = ++speechSeq
        clearSpeechQueue()  // Repeat takes over the audio
        vibrate(this)
        fun next(i: Int) {
            if (session != scanSession || seq != speechSeq || i >= sentences.size) return
            showSentence(sentences[i])
            playSentence(sentences[i], cache[i]) { next(i + 1) }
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

    /** The answer has been said. Offline: offer to save the photo for later. Online: send waiting papers. */
    private fun enterDone(askToSave: Boolean) {
        if (!goTo(Flow.DONE)) return
        if (askToSave) {
            askToSave()  // the masked copy stays until the answer: saved (encrypted) or deleted
        } else {
            deleteMaskedCopy()
            processWaiting()
        }
    }

    /** Deletes the clear masked copy of this run (if any). Never touches the encrypted waiting papers. */
    private fun deleteMaskedCopy() {
        val file = maskedCopy ?: return
        maskedCopy = null
        ioExecutor.execute { file.delete() }
    }

    /** DONE -> SCANNING (the "صوّر ورقة أخرى" button), or back from an error or a retake. */
    private fun startScanning(announceNoPaper: Boolean) {
        if (!goTo(Flow.SCANNING)) return
        clearSensitive()
        // Leaving answer mode shows the preview again: it builds a new analyzer and binds the camera.
        cameraEpoch.intValue++
        if (announceNoPaper) announce(Guide.NO_PAPER)
    }

    // ---- Save for later (offline answer) ------------------------------------------------------------

    private fun askToSave() {
        pendingConfirm.value = Confirm.SAVE
        announceText(getString(R.string.save_question), AvatarState.TALK)
    }

    /** Yes: the MASKED photo is encrypted into private storage. The clear copies are then deleted. */
    private fun saveForLater() {
        val masked = maskedCopy ?: return
        maskedCopy = null
        ioExecutor.execute {
            val saved = waiting.save(masked)
            masked.delete()  // saved: only the encrypted copy remains. Not saved: nothing remains.
            runOnUiThread {
                waitingCount.intValue = waiting.count()
                announceText(
                    getString(if (saved) R.string.save_done else R.string.save_failed),
                    if (saved) AvatarState.TALK else AvatarState.STOP,
                )
            }
        }
    }

    /**
     * Between two scans, with a connection: send the waiting papers one by one, while the app is open.
     * Each result is spoken, then the file is deleted. Needs the consent answer to be yes.
     */
    private fun processWaiting() {
        if (!hasConsent() || waitingCount.intValue == 0 || !queueRunning.compareAndSet(false, true)) return
        queueExecutor.execute {
            try {
                while (visible && backend.health()) {
                    val paper = waiting.files().firstOrNull() ?: break
                    val temp = File(cacheDir, "waiting_tmp.jpg")
                    try {
                        if (!waiting.decrypt(paper, temp)) { waiting.delete(paper); continue }
                        val message = when (val outcome = backend.read(temp)) {
                            is OnlineOutcome.Answer -> outcome.message
                            is OnlineOutcome.Retake -> outcome.message.orEmpty()
                            else -> break  // an error: keep the paper
                        }
                        // Speak the result, wait until it has been said, then delete the paper.
                        val session = scanSession
                        val said = CountDownLatch(1)
                        val ok = AtomicBoolean(false)
                        runOnUiThread {
                            speakSentences(getString(R.string.waiting_result_intro) + " " + message, session) {
                                ok.set(true)
                                said.countDown()
                            }
                        }
                        while (!said.await(1, TimeUnit.SECONDS)) {
                            if (session != scanSession || !visible) break  // a new scan or leaving: stop
                        }
                        if (!ok.get()) break
                        waiting.delete(paper)
                        runOnUiThread { waitingCount.intValue = waiting.count() }
                    } finally {
                        temp.delete()
                    }
                }
            } finally {
                queueRunning.set(false)
            }
        }
    }

    // ---- Questions with yes / no --------------------------------------------------------------

    /** "Read my numbers": warn first, then wait for the user to tap yes. */
    private fun requestRead() {
        pendingConfirm.value = Confirm.READ
        announceText(getString(R.string.sensitive_warning), AvatarState.STOP)
    }

    /** "Delete the waiting papers": ask first. Available at any time while papers are waiting. */
    /** "Share with a trusted person": ask first. Nothing leaves the phone until the user picks an app. */
    private fun requestShare() {
        if (shareText == null) return
        pendingConfirm.value = Confirm.SHARE
        announceText(getString(R.string.share_question), AvatarState.TALK)
    }

    /** The summary is made of the answer only: type, issuer, amount, date, then the message. */
    private fun setShareSummary(fields: AnswerFields?, message: String) {
        val lines = mutableListOf<String>()
        fields?.type?.let { lines += getString(R.string.share_line_type, it) }
        fields?.issuer?.let { lines += getString(R.string.share_line_issuer, it) }
        fields?.amount?.let { lines += getString(R.string.share_line_amount, it) }
        fields?.date?.let { lines += getString(R.string.share_line_date, it) }
        lines += message
        // Safety net: never let a long number (RIB, card, ID) into the summary.
        shareText = lines.joinToString("\n").replace(Regex("\\d(?:[\\s\\-–]?\\d){7,}"), "")
        shareReady.value = true
    }

    /** Opens the Android share sheet with the text only. The user picks the person and the app. */
    private fun shareNow() {
        val text = shareText ?: return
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
        pendingConfirm.value = Confirm.DELETE
        announceText(getString(R.string.delete_question), AvatarState.TALK)
    }

    private fun confirmYes() {
        val question = pendingConfirm.value
        pendingConfirm.value = null
        when (question) {
            Confirm.READ -> readNumbers()
            Confirm.SAVE -> saveForLater()
            Confirm.DELETE -> deleteWaiting()
            Confirm.SHARE -> shareNow()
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
        audio.stop()
        clearSpeechQueue()
        if (question == Confirm.SAVE) deleteMaskedCopy()  // not saved: nothing is kept
        // No consent: nothing is sent. The photo is read on the phone only.
        if (question == Confirm.CONSENT) {
            pendingUpload?.let {
                logPath("declined")
                answerOnDevice(it, scanSession)
            }
        }
    }

    private fun deleteWaiting() {
        ioExecutor.execute {
            waiting.deleteAll()
            runOnUiThread {
                waitingCount.intValue = 0
                announceText(getString(R.string.waiting_deleted), AvatarState.TALK)
            }
        }
    }

    /** Forget the previous run: values, cached answer, open question. Late results are dropped. */
    private fun clearSensitive() {
        scanSession++
        clearSpeechQueue()
        deleteMaskedCopy()
        pendingUpload = null
        answerSentences = emptyList()
        answerAudio = emptyArray()
        shareText = null
        shareReady.value = false
        sensitive.value = emptyList()
        pendingConfirm.value = null
    }

    /** Yes to "read my numbers": digit by digit with the phone's own TTS. Not shown, not sent anywhere. */
    private fun readNumbers() {
        val text = sensitive.value.joinToString(". ") { finding ->
            val label = getString(
                when (finding.label) {
                    SensitiveLabel.RIB -> R.string.sensitive_label_rib
                    SensitiveLabel.CARD -> R.string.sensitive_label_card
                    SensitiveLabel.CIN -> R.string.sensitive_label_cin
                    SensitiveLabel.NUMBER -> R.string.sensitive_label_number
                }
            )
            val digits = finding.value.filterNot { it.isWhitespace() || it == '-' || it == '–' }
            "$label. ${digits.toList().joinToString(" ")}"
        }
        vibrate(this)
        audio.play(null, text)
    }

    private companion object {
        const val TAG = "MainActivity"
        const val FLOW = "Flow"
        const val MAX_CHUNK_CHARS = 400
        const val KEY_CONSENT = "consent_process"
    }
}
