package com.visionassist.ai

import android.Manifest
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.view.PreviewView
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.lifecycleScope
import com.visionassist.ai.audio.AndroidTtsEngine
import com.visionassist.ai.audio.AudioPriorityManager
import com.visionassist.ai.audio.DefaultAudioPriorityManager
import com.visionassist.ai.audio.HapticFallbackController
import com.visionassist.ai.core.AppSessionState
import com.visionassist.ai.core.DestinationCandidate
import com.visionassist.ai.core.FaultEvent
import com.visionassist.ai.core.VisionFrameResult
import com.visionassist.ai.core.VoiceLocaleConfig
import com.visionassist.ai.fault.PermissionFaultHandler
import com.visionassist.ai.fault.ThermalThrottleState
import com.visionassist.ai.navigation.NavigationEngine
import com.visionassist.ai.navigation.Slice2StubNavigationEngine
import com.visionassist.ai.ui.theme.VisionAssistAppTheme
import com.visionassist.ai.vision.CameraVisionPipeline
import com.visionassist.ai.vision.ObstacleAnalyzer
import com.visionassist.ai.voice.AndroidSttEngine
import com.visionassist.ai.voice.DefaultVoiceController
import com.visionassist.ai.voice.SessionLifecycleCallbacks
import com.visionassist.ai.voice.VoiceController
import com.visionassist.ai.voice.VoskWakeWordEngine
import java.util.Locale

class MainActivity : ComponentActivity() {

    private val localeConfig = VoiceLocaleConfig.EN_US
    private val faultHandler by lazy { PermissionFaultHandler(localeConfig = localeConfig) }

    private val ttsEngine by lazy { AndroidTtsEngine(applicationContext) }
    private val hapticsController by lazy { HapticFallbackController(applicationContext) }

    private val audioPriorityManager: AudioPriorityManager by lazy {
        DefaultAudioPriorityManager(
            ttsPort = ttsEngine,
            hapticsPort = hapticsController,
            faultHandler = faultHandler,
            localeConfig = localeConfig
        )
    }

    private val navigationEngine: NavigationEngine by lazy {
        Slice2StubNavigationEngine(
            audioPriorityManager = audioPriorityManager,
            localeConfig = localeConfig
        )
    }

    private val visionPipeline by lazy {
        CameraVisionPipeline(
            context = applicationContext,
            faultHandler = faultHandler,
            audioPriorityManager = audioPriorityManager
        )
    }

    private val voskEngine by lazy {
        VoskWakeWordEngine(
            context = applicationContext,
            localeConfig = localeConfig
        )
    }

    private val sttEngine by lazy {
        AndroidSttEngine(context = applicationContext)
    }

    @Volatile
    private var boundPreviewView: PreviewView? = null

    private val sessionCallbacks = object : SessionLifecycleCallbacks {
        override fun onStartActiveSession(destination: DestinationCandidate) {
            runOnUiThread {
                val preview = boundPreviewView
                if (preview != null && faultHandler.refreshCameraPermission(this@MainActivity)) {
                    visionPipeline.start(this@MainActivity, preview)
                }
            }
        }

        override fun onStopActiveSession() {
            runOnUiThread {
                visionPipeline.stop()
            }
        }

        override fun onExitRequested() {
            runOnUiThread {
                visionPipeline.stop()
                navigationEngine.stopNavigation()
            }
        }
    }

    private val voiceController: VoiceController by lazy {
        DefaultVoiceController(
            wakeWordPort = voskEngine,
            sttPort = sttEngine,
            audioPriorityManager = audioPriorityManager,
            navigationEngine = navigationEngine,
            faultHandler = faultHandler,
            sessionCallbacks = sessionCallbacks,
            scope = lifecycleScope,
            localeConfig = localeConfig
        )
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        faultHandler.refreshPermissions(this)
        faultHandler.startThermalMonitoring(this)
        audioPriorityManager.initialize()

        setContent {
            VisionAssistAppTheme(darkTheme = true) {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = Color(0xFF0E1116)
                ) {
                    VisionAssistDiagnosticScreen(
                        faultHandler = faultHandler,
                        visionPipeline = visionPipeline,
                        audioPriorityManager = audioPriorityManager,
                        voiceController = voiceController,
                        navigationEngine = navigationEngine,
                        onPreviewViewBound = { boundPreviewView = it }
                    )
                }
            }
        }
    }

    override fun onStop() {
        super.onStop()
        visionPipeline.stop()
        voiceController.stopListening()
    }

    override fun onDestroy() {
        boundPreviewView = null
        faultHandler.stopThermalMonitoring()
        voiceController.shutdown()
        visionPipeline.shutdown()
        audioPriorityManager.shutdown()
        super.onDestroy()
    }
}

@Composable
private fun VisionAssistDiagnosticScreen(
    faultHandler: PermissionFaultHandler,
    visionPipeline: CameraVisionPipeline,
    audioPriorityManager: AudioPriorityManager,
    voiceController: VoiceController,
    navigationEngine: NavigationEngine,
    onPreviewViewBound: (PreviewView?) -> Unit
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current

    val cameraGranted by faultHandler.cameraPermissionGranted.collectAsState()
    val micGranted by faultHandler.micPermissionGranted.collectAsState()
    val thermalState by faultHandler.thermalState.collectAsState()
    val latestFault by faultHandler.latestFault.collectAsState()

    val visionSessionState by visionPipeline.sessionState.collectAsState()
    val latestFrame by visionPipeline.latestFrame.collectAsState()

    val voiceSessionState by voiceController.sessionState.collectAsState()
    val wakeWordListening by voiceController.isListening.collectAsState()
    val activeDestination by voiceController.activeDestination.collectAsState()

    val lastSpokenText by audioPriorityManager.lastSpokenText.collectAsState()
    val isHighPriorityActive by audioPriorityManager.isHighPriorityActive.collectAsState()
    val isTtsHealthy by audioPriorityManager.isTtsHealthy.collectAsState()
    val simulatedTtsFailure by audioPriorityManager.simulatedTtsFailure.collectAsState()

    val previewView = remember(context) {
        PreviewView(context).apply {
            scaleType = PreviewView.ScaleType.FILL_CENTER
            implementationMode = PreviewView.ImplementationMode.COMPATIBLE
        }
    }

    val permissionsLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        if (Manifest.permission.CAMERA in results) {
            val granted = results[Manifest.permission.CAMERA] == true
            val prompt = faultHandler.onCameraPermissionResult(granted)
            if (granted) {
                visionPipeline.start(lifecycleOwner, previewView)
            } else if (prompt != null) {
                audioPriorityManager.announceSystemPrompt(prompt, flush = false)
            }
        }
        if (Manifest.permission.RECORD_AUDIO in results) {
            val granted = results[Manifest.permission.RECORD_AUDIO] == true
            val prompt = faultHandler.onMicPermissionResult(granted)
            if (granted) {
                voiceController.startWakeWordListening()
            } else if (prompt != null) {
                audioPriorityManager.announceSystemPrompt(prompt, flush = false)
            }
        }
    }

    LaunchedEffect(Unit) {
        val camOk = faultHandler.refreshCameraPermission(context)
        val micOk = faultHandler.refreshMicPermission(context)

        val missing = buildList {
            if (!camOk) add(Manifest.permission.CAMERA)
            if (!micOk) add(Manifest.permission.RECORD_AUDIO)
        }
        if (camOk) {
            visionPipeline.start(lifecycleOwner, previewView)
        }
        if (micOk) {
            voiceController.startWakeWordListening()
        }
        if (missing.isNotEmpty()) {
            permissionsLauncher.launch(missing.toTypedArray())
        }
    }

    DisposableEffect(lifecycleOwner, previewView) {
        onPreviewViewBound(previewView)
        onDispose {
            onPreviewViewBound(null)
            visionPipeline.stop()
            voiceController.stopListening()
        }
    }

    val isVisionActive = visionSessionState == AppSessionState.VISION_ACTIVE
    val displaySessionState = resolveDisplaySessionState(
        voiceState = voiceSessionState,
        visionState = visionSessionState
    )

    Box(modifier = Modifier.fillMaxSize()) {
        if (cameraGranted) {
            AndroidView(
                factory = { previewView },
                modifier = Modifier.fillMaxSize()
            )
            if (isVisionActive) {
                SpatialZoneOverlay(modifier = Modifier.fillMaxSize())
            } else {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(Color(0xCC0E1116)),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = stringResource(R.string.status_camera_stopped),
                        style = MaterialTheme.typography.titleMedium,
                        color = Color(0xFFB8C2CC)
                    )
                }
            }
        } else {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color(0xFF0E1116))
                    .padding(24.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = stringResource(R.string.camera_permission_rationale),
                    style = MaterialTheme.typography.bodyLarge,
                    color = Color.White
                )
            }
        }

        Column(
            modifier = Modifier
                .fillMaxSize()
                .safeDrawingPadding()
                .padding(14.dp),
            verticalArrangement = Arrangement.SpaceBetween
        ) {
            TopStatusHudCard(
                sessionState = displaySessionState,
                latestFrame = latestFrame,
                lastSpokenText = lastSpokenText,
                isHighPriorityActive = isHighPriorityActive,
                activeDestination = activeDestination,
                cameraGranted = cameraGranted,
                micGranted = micGranted,
                isTtsHealthy = isTtsHealthy
            )

            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                MetricsHudCard(
                    latestFrame = latestFrame,
                    thermalState = thermalState,
                    latestFault = latestFault
                )

                DiagnosticControlsRow(
                    cameraGranted = cameraGranted,
                    micGranted = micGranted,
                    isVisionActive = isVisionActive,
                    wakeWordListening = wakeWordListening,
                    simulatedTtsFailure = simulatedTtsFailure,
                    onToggleVision = {
                        when {
                            !cameraGranted -> permissionsLauncher.launch(arrayOf(Manifest.permission.CAMERA))
                            isVisionActive -> visionPipeline.stop()
                            else -> visionPipeline.start(lifecycleOwner, previewView)
                        }
                    },
                    onToggleWakeWord = {
                        when {
                            !micGranted -> permissionsLauncher.launch(arrayOf(Manifest.permission.RECORD_AUDIO))
                            wakeWordListening -> voiceController.stopListening()
                            else -> voiceController.startWakeWordListening()
                        }
                    },
                    onSimulateNavCue = {
                        navigationEngine.emitSimulatedNextCue()
                    },
                    onToggleSimulateTtsFailure = {
                        audioPriorityManager.setSimulatedTtsFailure(!simulatedTtsFailure)
                    }
                )
            }
        }
    }
}

private fun resolveDisplaySessionState(
    voiceState: AppSessionState,
    visionState: AppSessionState
): AppSessionState = when {
    voiceState == AppSessionState.ACTIVE_SESSION -> AppSessionState.ACTIVE_SESSION
    voiceState == AppSessionState.CAPTURING_DESTINATION -> AppSessionState.CAPTURING_DESTINATION
    voiceState == AppSessionState.CONFIRMING -> AppSessionState.CONFIRMING
    voiceState == AppSessionState.FAULT || visionState == AppSessionState.FAULT -> AppSessionState.FAULT
    voiceState == AppSessionState.LISTENING_WAKE_WORD -> AppSessionState.LISTENING_WAKE_WORD
    visionState == AppSessionState.VISION_ACTIVE -> AppSessionState.VISION_ACTIVE
    else -> AppSessionState.IDLE
}

private fun formatSessionStateLabel(state: AppSessionState): String = when (state) {
    AppSessionState.IDLE -> "Idle"
    AppSessionState.LISTENING_WAKE_WORD, AppSessionState.LISTENING -> "Listening Wake-Word"
    AppSessionState.CAPTURING_DESTINATION -> "Capturing Destination"
    AppSessionState.CONFIRMING -> "Confirming"
    AppSessionState.ACTIVE_SESSION, AppSessionState.NAVIGATING -> "Active Session"
    AppSessionState.VISION_ACTIVE -> "Vision Active"
    AppSessionState.FAULT -> "Fault"
}

@Composable
private fun SpatialZoneOverlay(modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val leftX = size.width * ObstacleAnalyzer.LEFT_ZONE_BOUNDARY
        val rightX = size.width * ObstacleAnalyzer.RIGHT_ZONE_BOUNDARY
        val guideColor = Color(0x88FFFFFF)
        drawLine(
            color = guideColor,
            start = Offset(leftX, 0f),
            end = Offset(leftX, size.height),
            strokeWidth = 2f
        )
        drawLine(
            color = guideColor,
            start = Offset(rightX, 0f),
            end = Offset(rightX, size.height),
            strokeWidth = 2f
        )
    }
}

@Composable
private fun TopStatusHudCard(
    sessionState: AppSessionState,
    latestFrame: VisionFrameResult?,
    lastSpokenText: String,
    isHighPriorityActive: Boolean,
    activeDestination: DestinationCandidate?,
    cameraGranted: Boolean,
    micGranted: Boolean,
    isTtsHealthy: Boolean
) {
    val top = latestFrame?.topObstacle
    val obstacleSummary = if (top != null) {
        val confPct = (top.confidence * 100f).toInt()
        "${top.label.uppercase(Locale.US)} • ${top.spatialZone.name} • ${top.proximityLevel.name} ($confPct%)"
    } else {
        stringResource(R.string.status_no_hazards)
    }
    val stateLabel = formatSessionStateLabel(sessionState)
    val ttsDisplay = lastSpokenText.ifBlank { stringResource(R.string.status_tts_idle) }

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .semantics {
                contentDescription = "Session $stateLabel. Top obstacle: $obstacleSummary. Last speech: $ttsDisplay"
            },
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = Color(0xE0111827))
    ) {
        Column(modifier = Modifier.padding(14.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = stringResource(R.string.hud_title),
                    style = MaterialTheme.typography.labelLarge,
                    color = Color(0xFF93C5FD),
                    fontWeight = FontWeight.SemiBold
                )
                Text(
                    text = stateLabel,
                    style = MaterialTheme.typography.labelMedium,
                    color = when (sessionState) {
                        AppSessionState.ACTIVE_SESSION,
                        AppSessionState.VISION_ACTIVE -> Color(0xFF4ADE80)
                        AppSessionState.CAPTURING_DESTINATION,
                        AppSessionState.CONFIRMING -> Color(0xFF38BDF8)
                        AppSessionState.FAULT -> Color(0xFFF87171)
                        else -> Color(0xFFFACC15)
                    },
                    fontWeight = FontWeight.Bold
                )
            }

            Spacer(modifier = Modifier.height(6.dp))

            Text(
                text = obstacleSummary,
                style = MaterialTheme.typography.titleLarge,
                color = if (top != null) Color(0xFFFDE047) else Color.White,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )

            Spacer(modifier = Modifier.height(4.dp))

            Text(
                text = if (isHighPriorityActive) "TTS [HIGH]: $ttsDisplay" else "TTS: $ttsDisplay",
                style = MaterialTheme.typography.bodySmall,
                color = if (isHighPriorityActive) Color(0xFFFCA5A5) else Color(0xFFE5E7EB),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )

            if (activeDestination != null) {
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = "Destination: ${activeDestination.resolvedName}",
                    style = MaterialTheme.typography.bodySmall,
                    color = Color(0xFF86EFAC),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }

            Spacer(modifier = Modifier.height(6.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                StatusPill(
                    label = if (cameraGranted) "CAM: OK" else "CAM: DENIED",
                    healthy = cameraGranted
                )
                StatusPill(
                    label = if (micGranted) "MIC: OK" else "MIC: DENIED",
                    healthy = micGranted
                )
                StatusPill(
                    label = if (isTtsHealthy) "TTS: OK" else "TTS: HAPTIC",
                    healthy = isTtsHealthy
                )
            }
        }
    }
}

@Composable
private fun StatusPill(label: String, healthy: Boolean) {
    Text(
        text = label,
        style = MaterialTheme.typography.labelSmall,
        fontWeight = FontWeight.Bold,
        color = if (healthy) Color(0xFF4ADE80) else Color(0xFFF87171)
    )
}

@Composable
private fun MetricsHudCard(
    latestFrame: VisionFrameResult?,
    thermalState: ThermalThrottleState,
    latestFault: FaultEvent?
) {
    val ncnnMs = latestFrame?.ncnnInferenceMs
    val totalMs = latestFrame?.totalPipelineMs
    val measuredFps = latestFrame?.measuredFps ?: 0.0

    val ncnnColor = when {
        ncnnMs == null -> Color(0xFF9CA3AF)
        ncnnMs <= 250.0 -> Color(0xFF4ADE80)
        else -> Color(0xFFF87171)
    }
    val totalColor = when {
        totalMs == null -> Color(0xFF9CA3AF)
        totalMs <= 350.0 -> Color(0xFF4ADE80)
        else -> Color(0xFFF87171)
    }

    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = Color(0xE0111827))
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                MetricItem(
                    label = "NCNN Inference (<=250ms)",
                    value = ncnnMs?.let { String.format(Locale.US, "%.1f ms", it) } ?: "-- ms",
                    valueColor = ncnnColor
                )
                MetricItem(
                    label = "Total Pipeline (<=350ms)",
                    value = totalMs?.let { String.format(Locale.US, "%.1f ms", it) } ?: "-- ms",
                    valueColor = totalColor
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                MetricItem(
                    label = "Throughput",
                    value = String.format(Locale.US, "%.1f / %d FPS", measuredFps, thermalState.targetFps),
                    valueColor = Color.White
                )
                MetricItem(
                    label = "Thermal Status",
                    value = "${thermalState.statusLabel} (${thermalState.targetFps} FPS)",
                    valueColor = if (thermalState.targetFps == 5) Color(0xFF4ADE80) else Color(0xFFFBBF24)
                )
            }
            if (latestFault != null) {
                Text(
                    text = "Fault [${latestFault.source.name}]: ${latestFault.message}",
                    style = MaterialTheme.typography.bodySmall,
                    color = Color(0xFFFCA5A5),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

@Composable
private fun DiagnosticControlsRow(
    cameraGranted: Boolean,
    micGranted: Boolean,
    isVisionActive: Boolean,
    wakeWordListening: Boolean,
    simulatedTtsFailure: Boolean,
    onToggleVision: () -> Unit,
    onToggleWakeWord: () -> Unit,
    onSimulateNavCue: () -> Unit,
    onToggleSimulateTtsFailure: () -> Unit
) {
    val visionLabel = when {
        !cameraGranted -> stringResource(R.string.action_grant_camera)
        isVisionActive -> stringResource(R.string.action_stop_vision)
        else -> stringResource(R.string.action_start_vision)
    }
    val wakeLabel = when {
        !micGranted -> stringResource(R.string.action_grant_mic)
        wakeWordListening -> stringResource(R.string.action_stop_wake_word)
        else -> stringResource(R.string.action_start_wake_word)
    }
    val navCueLabel = stringResource(R.string.action_simulate_nav_cue)
    val ttsFailLabel = if (simulatedTtsFailure) {
        stringResource(R.string.action_simulate_tts_fail_on)
    } else {
        stringResource(R.string.action_simulate_tts_fail_off)
    }

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            DiagnosticButton(
                text = visionLabel,
                containerColor = when {
                    !cameraGranted -> Color(0xFF1D4ED8)
                    isVisionActive -> Color(0xFFDC2626)
                    else -> Color(0xFF15803D)
                },
                modifier = Modifier.weight(1f),
                onClick = onToggleVision
            )
            DiagnosticButton(
                text = wakeLabel,
                containerColor = when {
                    !micGranted -> Color(0xFF1D4ED8)
                    wakeWordListening -> Color(0xFF0E7490)
                    else -> Color(0xFF374151)
                },
                modifier = Modifier.weight(1f),
                onClick = onToggleWakeWord
            )
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            DiagnosticButton(
                text = navCueLabel,
                containerColor = Color(0xFF4338CA),
                modifier = Modifier.weight(1f),
                onClick = onSimulateNavCue
            )
            DiagnosticButton(
                text = ttsFailLabel,
                containerColor = if (simulatedTtsFailure) Color(0xFFB91C1C) else Color(0xFF4B5563),
                modifier = Modifier.weight(1f),
                onClick = onToggleSimulateTtsFailure
            )
        }
    }
}

@Composable
private fun DiagnosticButton(
    text: String,
    containerColor: Color,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    Button(
        onClick = onClick,
        modifier = modifier
            .height(48.dp)
            .semantics { contentDescription = text },
        shape = RoundedCornerShape(12.dp),
        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
        colors = ButtonDefaults.buttonColors(containerColor = containerColor)
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelLarge,
            fontWeight = FontWeight.Bold,
            color = Color.White,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
private fun MetricItem(
    label: String,
    value: String,
    valueColor: Color
) {
    Column {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = Color(0xFF9CA3AF)
        )
        Text(
            text = value,
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.Bold,
            color = valueColor
        )
    }
}
