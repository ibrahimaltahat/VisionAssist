package com.visionassist.ai

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.camera.view.PreviewView
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.absolutePadding
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.AbsoluteAlignment
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.lifecycleScope
import com.visionassist.ai.audio.AndroidTtsEngine
import com.visionassist.ai.audio.AudioPriorityManager
import com.visionassist.ai.audio.DefaultAudioPriorityManager
import com.visionassist.ai.audio.HapticFallbackController
import com.visionassist.ai.core.AppSessionState
import com.visionassist.ai.core.DestinationCandidate
import com.visionassist.ai.core.FaultEvent
import com.visionassist.ai.core.OperatingMode
import com.visionassist.ai.core.ProximityLevel
import com.visionassist.ai.core.VisionFrameResult
import com.visionassist.ai.core.VoiceLocaleConfig
import com.visionassist.ai.fault.AndroidNetworkMonitor
import com.visionassist.ai.fault.NavigationFaultType
import com.visionassist.ai.fault.NavigationOutageState
import com.visionassist.ai.fault.OutageRecoveryPhase
import com.visionassist.ai.fault.PermissionFaultHandler
import com.visionassist.ai.fault.ThermalThrottleState
import com.visionassist.ai.navigation.AndroidCameraHeadingProvider
import com.visionassist.ai.navigation.AndroidLocationProvider
import com.visionassist.ai.navigation.GeoPoint
import com.visionassist.ai.navigation.GoogleMapsApiClient
import com.visionassist.ai.navigation.GoogleMapsNavigationEngine
import com.visionassist.ai.navigation.LocationPort
import com.visionassist.ai.service.CameraVisionBranchRunner
import com.visionassist.ai.service.ForegroundServiceTypeResolver
import com.visionassist.ai.service.GoogleMapsNavigationBranchRunner
import com.visionassist.ai.service.SessionOrchestrator
import com.visionassist.ai.service.SessionStopReason
import com.visionassist.ai.service.VisionAssistForegroundService
import com.visionassist.ai.ui.CameraPipBorderState
import com.visionassist.ai.ui.NavigationMapCanvas
import com.visionassist.ai.ui.resolveCameraPipBorderState
import com.visionassist.ai.ui.theme.VisionAssistAppTheme
import com.visionassist.ai.vision.CameraVisionPipeline
import com.visionassist.ai.vision.ObstacleAnalyzer
import com.visionassist.ai.voice.AndroidSttEngine
import com.visionassist.ai.voice.DefaultVoiceController
import com.visionassist.ai.voice.SessionLifecycleCallbacks
import com.visionassist.ai.voice.VoiceController
import com.visionassist.ai.voice.VoskWakeWordEngine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import java.util.Locale

internal class VolumeUpDoublePressDetector(
    private val windowMs: Long = DEFAULT_DOUBLE_PRESS_WINDOW_MS
) {
    private var lastPressElapsedMs: Long = NO_PREVIOUS_PRESS

    fun onVolumeUpDown(eventTimeMs: Long, repeatCount: Int = 0): Boolean {
        if (repeatCount != 0) {
            return false
        }
        val previous = lastPressElapsedMs
        if (previous != NO_PREVIOUS_PRESS &&
            eventTimeMs >= previous &&
            (eventTimeMs - previous) <= windowMs
        ) {
            lastPressElapsedMs = NO_PREVIOUS_PRESS
            return true
        }
        lastPressElapsedMs = eventTimeMs
        return false
    }

    fun reset() {
        lastPressElapsedMs = NO_PREVIOUS_PRESS
    }

    companion object {
        const val DEFAULT_DOUBLE_PRESS_WINDOW_MS: Long = 450L
        private const val NO_PREVIOUS_PRESS: Long = Long.MIN_VALUE
    }
}

class MainActivity : ComponentActivity() {

    private val localeConfig by lazy { VoiceLocaleConfig.forLocale(Locale.getDefault()) }
    private val volumeUpDoublePressDetector = VolumeUpDoublePressDetector()
    private val faultHandler by lazy { PermissionFaultHandler(localeConfig = localeConfig) }

    private val networkMonitor by lazy {
        AndroidNetworkMonitor(applicationContext) { available ->
            faultHandler.onNetworkAvailabilityChanged(available)
        }
    }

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

    private val mapsApiClient by lazy {
        GoogleMapsApiClient(
            apiKey = BuildConfig.MAPS_API_KEY,
            localeConfig = localeConfig
        )
    }

    private val locationProvider by lazy {
        AndroidLocationProvider(context = applicationContext)
    }

    private val cameraHeadingProvider by lazy {
        AndroidCameraHeadingProvider(applicationContext)
    }

    private val navigationEngine by lazy {
        GoogleMapsNavigationEngine(
            mapsApiPort = mapsApiClient,
            locationPort = locationProvider,
            networkMonitor = networkMonitor,
            audioPriorityManager = audioPriorityManager,
            faultHandler = faultHandler,
            localeConfig = localeConfig,
            headingPort = cameraHeadingProvider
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

    @Volatile
    private var foregroundService: VisionAssistForegroundService? = null

    @Volatile
    private var isServiceBound: Boolean = false

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            val binder = service as? VisionAssistForegroundService.LocalBinder ?: return
            val fgs = binder.getService()
            foregroundService = fgs
            isServiceBound = true

            if (sessionOrchestrator.isSessionActive.value) {
                promoteForegroundService(buildForegroundNotificationText())
                if (visionPipeline.isRunning) {
                    visionPipeline.rebindPreview(fgs, boundPreviewView)
                }
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            foregroundService = null
            isServiceBound = false
        }
    }

    private val visionBranchRunner by lazy {
        CameraVisionBranchRunner(
            visionPipeline = visionPipeline,
            lifecycleOwnerProvider = { foregroundService ?: this@MainActivity },
            previewViewProvider = { boundPreviewView }
        )
    }

    private val navigationBranchRunner by lazy {
        GoogleMapsNavigationBranchRunner(navigationEngine)
    }

    private val sessionOrchestrator by lazy {
        SessionOrchestrator(
            navigationRunner = navigationBranchRunner,
            visionRunner = visionBranchRunner,
            audioPriorityManager = audioPriorityManager,
            faultHandler = faultHandler,
            parentScope = lifecycleScope,
            localeConfig = localeConfig,
            onSessionTerminated = { reason ->
                runOnUiThread {
                    if (reason == SessionStopReason.ARRIVED) {
                        voiceController.onSessionArrived()
                    }
                    stopForegroundSessionService()
                }
            },
            onOutageDecisionPrompted = {
                runOnUiThread {
                    voiceController.onOutageDecisionPrompted()
                    foregroundService?.updateNotification(getString(R.string.notif_outage_decision))
                }
            }
        )
    }

    private val sessionCallbacks = object : SessionLifecycleCallbacks {
        override fun onStartActiveSession(destination: DestinationCandidate) {
            runOnUiThread {
                faultHandler.refreshPermissions(this@MainActivity)
                promoteForegroundService(getString(R.string.notif_guiding_to, destination.resolvedName))
                lifecycleScope.launch {
                    sessionOrchestrator.startSession(destination)
                }
            }
        }

        override fun onStopActiveSession() {
            runOnUiThread {
                lifecycleScope.launch {
                    sessionOrchestrator.stopSession(
                        reason = SessionStopReason.USER_STOPPED,
                        announce = false
                    )
                    stopForegroundSessionService()
                }
            }
        }

        override fun onRetryNavigationRequested(): Boolean {
            val phase = faultHandler.outageState.value.phase
            if ((phase == OutageRecoveryPhase.AWAITING_USER_DECISION ||
                    phase == OutageRecoveryPhase.DEGRADED_VISION_ONLY) &&
                sessionOrchestrator.activeDestination.value != null
            ) {
                lifecycleScope.launch {
                    sessionOrchestrator.retryNavigationAfterOutage()
                }
                return true
            }
            return false
        }

        override fun onStopNavigationDuringOutage(): Boolean {
            val keepVision = sessionOrchestrator.isVisionBranchActive.value &&
                faultHandler.cameraPermissionGranted.value &&
                faultHandler.visionHealthy.value
            lifecycleScope.launch {
                sessionOrchestrator.stopNavigationKeepVision()
                if (keepVision) {
                    promoteForegroundService(getString(R.string.notif_local_vision_only))
                } else {
                    stopForegroundSessionService()
                }
            }
            return keepVision
        }

        override fun onRepeatCueRequested(): Boolean {
            return navigationEngine.repeatCurrentCue() != null
        }

        override fun onExitRequested() {
            runOnUiThread {
                lifecycleScope.launch {
                    sessionOrchestrator.stopSession(
                        reason = SessionStopReason.USER_STOPPED,
                        announce = false
                    )
                    stopForegroundSessionService()
                }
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
        networkMonitor.startMonitoring()
        faultHandler.onNetworkAvailabilityChanged(networkMonitor.isNetworkAvailable.value)
        faultHandler.setMapsApiKeyConfigured(mapsApiClient.hasApiKey)
        audioPriorityManager.initialize()

        if (!mapsApiClient.hasApiKey) {
            faultHandler.reportMapsApiKeyMissing()
        }

        bindForegroundService()

        setContent {
            VisionAssistAppTheme(darkTheme = true) {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = Color(0xFF0E1116)
                ) {
                    VisionAssistMainScreen(
                        faultHandler = faultHandler,
                        visionPipeline = visionPipeline,
                        audioPriorityManager = audioPriorityManager,
                        voiceController = voiceController,
                        navigationEngine = navigationEngine,
                        locationProvider = locationProvider,
                        sessionOrchestrator = sessionOrchestrator,
                        onPreviewViewBound = { view ->
                            boundPreviewView = view
                            if (view != null && visionPipeline.isRunning) {
                                visionPipeline.rebindPreview(foregroundService ?: this, view)
                            }
                        },
                        onStartStandaloneVision = { preview ->
                            val owner = foregroundService ?: this
                            visionPipeline.start(owner, preview)
                            faultHandler.recomputeOperatingMode(
                                navigationActive = sessionOrchestrator.isNavigationBranchActive.value,
                                visionActive = true
                            )
                        },
                        onStopStandaloneVision = {
                            visionPipeline.stop()
                            faultHandler.recomputeOperatingMode(
                                navigationActive = sessionOrchestrator.isNavigationBranchActive.value,
                                visionActive = false
                            )
                        }
                    )
                }
            }
        }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.keyCode == KeyEvent.KEYCODE_VOLUME_UP &&
            event.action == KeyEvent.ACTION_DOWN &&
            event.repeatCount == 0 &&
            volumeUpDoublePressDetector.onVolumeUpDown(event.eventTime, event.repeatCount)
        ) {
            voiceController.triggerManualVoiceCommand()
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onStart() {
        super.onStart()
        faultHandler.refreshPermissions(this)
        val preview = boundPreviewView
        if (sessionOrchestrator.isSessionActive.value && visionPipeline.isRunning && preview != null) {
            visionPipeline.rebindPreview(foregroundService ?: this, preview)
        }
    }

    override fun onStop() {
        super.onStop()
        if (sessionOrchestrator.isSessionActive.value) {
            // Keep Navigation + Vision + Vosk running in Foreground Service across screen lock / backgrounding.
            val fgs = foregroundService
            if (fgs != null && visionPipeline.isRunning) {
                visionPipeline.rebindPreview(fgs, null)
            }
        } else {
            visionPipeline.stop()
            voiceController.stopListening()
            faultHandler.setOperatingMode(OperatingMode.IDLE)
        }
    }

    override fun onDestroy() {
        boundPreviewView = null
        networkMonitor.stopMonitoring()
        faultHandler.stopThermalMonitoring()
        voiceController.shutdown()
        navigationEngine.stopNavigation()
        cameraHeadingProvider.stop()
        visionPipeline.shutdown()
        audioPriorityManager.shutdown()
        stopForegroundSessionService()
        unbindForegroundService()
        super.onDestroy()
    }

    private fun bindForegroundService() {
        val intent = Intent(this, VisionAssistForegroundService::class.java)
        try {
            bindService(intent, serviceConnection, Context.BIND_AUTO_CREATE)
        } catch (_: Exception) {
            isServiceBound = false
        }
    }

    private fun unbindForegroundService() {
        if (isServiceBound) {
            try {
                unbindService(serviceConnection)
            } catch (_: Exception) {
                // Safe teardown.
            }
            isServiceBound = false
            foregroundService = null
        }
    }

    private fun promoteForegroundService(statusText: String) {
        val micGranted = faultHandler.micPermissionGranted.value
        val camGranted = faultHandler.cameraPermissionGranted.value
        val locGranted = faultHandler.locationPermissionGranted.value

        val mask = ForegroundServiceTypeResolver.resolveMask(
            sdkInt = Build.VERSION.SDK_INT,
            micGranted = micGranted,
            cameraGranted = camGranted,
            locationGranted = locGranted
        )
        if (mask == ForegroundServiceTypeResolver.TYPE_NONE) {
            return
        }

        val fgs = foregroundService
        if (fgs != null) {
            fgs.promoteToForeground(
                statusText = statusText,
                micGranted = micGranted,
                cameraGranted = camGranted,
                locationGranted = locGranted
            )
        } else {
            val startIntent = VisionAssistForegroundService.createStartIntent(
                context = this,
                statusText = statusText,
                micGranted = micGranted,
                cameraGranted = camGranted,
                locationGranted = locGranted
            )
            try {
                ContextCompat.startForegroundService(this, startIntent)
                bindForegroundService()
            } catch (_: Exception) {
                // Handled gracefully without crashing if OS disallows background start.
            }
        }
    }

    private fun stopForegroundSessionService() {
        val fgs = foregroundService
        if (fgs != null) {
            fgs.demoteAndStop()
        } else {
            try {
                stopService(VisionAssistForegroundService.createStopIntent(this))
            } catch (_: Exception) {
                // Safe teardown.
            }
        }
    }

    private fun buildForegroundNotificationText(): String {
        val dest = navigationEngine.activeDestination.value?.resolvedName
        val mode = getString(operatingModeLabelRes(faultHandler.operatingMode.value))
        return if (dest != null) {
            getString(R.string.notif_mode_guiding, mode, dest)
        } else {
            getString(R.string.notif_mode_active, mode)
        }
    }
}

@Composable
private fun VisionAssistMainScreen(
    faultHandler: PermissionFaultHandler,
    visionPipeline: CameraVisionPipeline,
    audioPriorityManager: AudioPriorityManager,
    voiceController: VoiceController,
    navigationEngine: GoogleMapsNavigationEngine,
    locationProvider: LocationPort,
    sessionOrchestrator: SessionOrchestrator,
    onPreviewViewBound: (PreviewView?) -> Unit,
    onStartStandaloneVision: (PreviewView) -> Unit,
    onStopStandaloneVision: () -> Unit
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val density = LocalDensity.current

    val cameraGranted by faultHandler.cameraPermissionGranted.collectAsState()
    val micGranted by faultHandler.micPermissionGranted.collectAsState()
    val locationGranted by faultHandler.locationPermissionGranted.collectAsState()
    val visionHealthy by faultHandler.visionHealthy.collectAsState()
    val gpsHealthy by faultHandler.gpsHealthy.collectAsState()
    val networkHealthy by faultHandler.networkHealthy.collectAsState()
    val mapsApiKeyConfigured by faultHandler.mapsApiKeyConfigured.collectAsState()
    val simulatedOutage by faultHandler.simulatedOutageActive.collectAsState()
    val outageState by faultHandler.outageState.collectAsState()
    val operatingMode by faultHandler.operatingMode.collectAsState()
    val thermalState by faultHandler.thermalState.collectAsState()
    val latestFault by faultHandler.latestFault.collectAsState()

    val visionSessionState by visionPipeline.sessionState.collectAsState()
    val latestFrame by visionPipeline.latestFrame.collectAsState()

    val voiceSessionState by voiceController.sessionState.collectAsState()
    val wakeWordListening by voiceController.isListening.collectAsState()
    val voiceActiveDestination by voiceController.activeDestination.collectAsState()

    val navActiveDestination by navigationEngine.activeDestination.collectAsState()
    val activeRoute by navigationEngine.activeRoute.collectAsState()
    val navLastLocation by navigationEngine.lastKnownLocation.collectAsState()
    val currentStepInstruction by navigationEngine.currentStepInstruction.collectAsState()
    val remainingSteps by navigationEngine.remainingSteps.collectAsState()
    val gpsAccuracyMeters by navigationEngine.gpsAccuracyMeters.collectAsState()
    val isOffRoute by navigationEngine.isOffRoute.collectAsState()

    val isSessionActive by sessionOrchestrator.isSessionActive.collectAsState()

    val lastSpokenText by audioPriorityManager.lastSpokenText.collectAsState()
    val isHighPriorityActive by audioPriorityManager.isHighPriorityActive.collectAsState()
    val isTtsHealthy by audioPriorityManager.isTtsHealthy.collectAsState()
    val simulatedTtsFailure by audioPriorityManager.simulatedTtsFailure.collectAsState()

    var standbyLocation by remember { mutableStateOf<GeoPoint?>(null) }
    var isCameraExpanded by remember { mutableStateOf(false) }
    var isDiagnosticsExpanded by remember { mutableStateOf(false) }
    var recenterSignal by remember { mutableIntStateOf(0) }
    var measuredBottomCardHeightDp by remember { mutableStateOf(168.dp) }

    BackHandler(enabled = isCameraExpanded) {
        isCameraExpanded = false
    }

    LaunchedEffect(locationGranted) {
        if (locationGranted && navLastLocation == null && standbyLocation == null) {
            standbyLocation = try {
                locationProvider.getCurrentLocation(timeoutMs = 5_000L)?.toGeoPoint()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
        }
    }

    val displayedUserLocation = navLastLocation?.toGeoPoint() ?: standbyLocation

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
                onStartStandaloneVision(previewView)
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
        if (Manifest.permission.ACCESS_FINE_LOCATION in results) {
            val granted = results[Manifest.permission.ACCESS_FINE_LOCATION] == true
            val prompt = faultHandler.onLocationPermissionResult(granted)
            if (!granted && prompt != null) {
                audioPriorityManager.announceSystemPrompt(prompt, flush = false)
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            Manifest.permission.POST_NOTIFICATIONS in results
        ) {
            val granted = results[Manifest.permission.POST_NOTIFICATIONS] == true
            faultHandler.onNotificationsPermissionResult(granted)
        }
    }

    LaunchedEffect(Unit) {
        val camOk = faultHandler.refreshCameraPermission(context)
        val micOk = faultHandler.refreshMicPermission(context)
        val locOk = faultHandler.refreshLocationPermission(context)
        val notifOk = faultHandler.refreshNotificationsPermission(context)

        val missing = buildList {
            if (!camOk) add(Manifest.permission.CAMERA)
            if (!micOk) add(Manifest.permission.RECORD_AUDIO)
            if (!locOk) add(Manifest.permission.ACCESS_FINE_LOCATION)
            if (!notifOk && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                add(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
        if (camOk && !visionPipeline.isRunning) {
            onStartStandaloneVision(previewView)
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
        }
    }

    val isVisionActive = visionSessionState == AppSessionState.VISION_ACTIVE
    val activeDestination = navActiveDestination ?: voiceActiveDestination
    val displaySessionState = resolveDisplaySessionState(
        voiceState = voiceSessionState,
        visionState = visionSessionState,
        isSessionActive = isSessionActive
    )

    val topObstacle = latestFrame?.topObstacle
    val obstacleSummary = formatObstacleSummary(
        latestFrame = latestFrame,
        localeConfig = voiceController.localeConfig
    )
    val obstacleColor = when (topObstacle?.proximityLevel) {
        ProximityLevel.IMMEDIATE -> Color(0xFFF87171)
        ProximityLevel.NEAR -> Color(0xFFFDE047)
        ProximityLevel.FAR -> Color(0xFF93C5FD)
        null -> Color.White
    }
    val ttsDisplay = lastSpokenText.ifBlank { stringResource(R.string.status_tts_idle) }
    val ttsLine = if (isHighPriorityActive) {
        stringResource(R.string.hud_tts_high, ttsDisplay)
    } else {
        stringResource(R.string.hud_tts_normal, ttsDisplay)
    }

    val pipBorderState = resolveCameraPipBorderState(
        cameraGranted = cameraGranted,
        visionHealthy = visionHealthy,
        isVisionActive = isVisionActive,
        topObstacle = topObstacle
    )
    val pipBorderColor = when (pipBorderState) {
        CameraPipBorderState.IMMEDIATE_HAZARD -> Color(0xFFEF4444)
        CameraPipBorderState.NEAR_HAZARD -> Color(0xFFF59E0B)
        CameraPipBorderState.CLEAR -> Color(0xFF22C55E)
        CameraPipBorderState.DISABLED -> Color(0xFF6B7280)
    }

    val safeInsets = WindowInsets.safeDrawing.asPaddingValues()
    val topMapContentPadding = (safeInsets.calculateTopPadding() + 116.dp).coerceAtMost(180.dp)
    val rightMapContentPadding = safeInsets.calculateRightPadding(LayoutDirection.Ltr) + 140.dp
    val bottomMapContentPadding = (safeInsets.calculateBottomPadding() + measuredBottomCardHeightDp + 16.dp)
        .coerceIn(160.dp, 280.dp)
    val mapLanguageCode = if (voiceController.localeConfig.isArabic) "ar" else "en"
    val topMapPaddingPx = with(density) { topMapContentPadding.roundToPx() }
    val rightMapPaddingPx = with(density) { rightMapContentPadding.roundToPx() }
    val bottomMapPaddingPx = with(density) { bottomMapContentPadding.roundToPx() }

    val expandCameraDescription = stringResource(R.string.cd_camera_pip_expand)
    val minimizeCameraDescription = stringResource(R.string.cd_camera_minimize)
    val pipShape = RoundedCornerShape(16.dp)

    Box(modifier = Modifier.fillMaxSize()) {
        // Layer 1 (Background — Full Screen): Live Google Map via Maps JavaScript API in WebView.
        NavigationMapCanvas(
            apiKey = BuildConfig.MAPS_API_KEY,
            languageCode = mapLanguageCode,
            networkHealthy = networkHealthy,
            activeRoute = activeRoute,
            userLocation = displayedUserLocation,
            recenterSignal = recenterSignal,
            topPaddingPx = topMapPaddingPx,
            rightPaddingPx = rightMapPaddingPx,
            bottomPaddingPx = bottomMapPaddingPx,
            modifier = Modifier.fillMaxSize()
        )

        // Layer 2 (Top-Left Compact Status Header — visible when camera is in PiP mode).
        if (!isCameraExpanded) {
            CompactTopStatusHeader(
                sessionState = displaySessionState,
                operatingMode = operatingMode,
                obstacleSummary = obstacleSummary,
                ttsDisplay = ttsDisplay,
                micGranted = micGranted,
                cameraGranted = cameraGranted,
                locationHealthy = locationGranted && gpsHealthy,
                networkHealthy = networkHealthy,
                isTtsHealthy = isTtsHealthy,
                yoloHealthy = visionHealthy,
                modifier = Modifier
                    .align(AbsoluteAlignment.TopLeft)
                    .safeDrawingPadding()
                    .absolutePadding(left = 12.dp, top = 12.dp, right = 140.dp)
            )

            // Layer 3 (Bottom Compact Panel + Re-center Button — visible when camera is in PiP mode).
            Column(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .safeDrawingPadding()
                    .padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                if (displayedUserLocation != null || activeRoute != null) {
                    RecenterMapButton(
                        onClick = { recenterSignal++ },
                        modifier = Modifier.align(Alignment.End)
                    )
                }

                BottomNavigationAndDiagnosticsCard(
                    activeDestination = activeDestination,
                    currentStepInstruction = currentStepInstruction,
                    remainingSteps = remainingSteps,
                    gpsAccuracyMeters = gpsAccuracyMeters,
                    isOffRoute = isOffRoute,
                    outageState = outageState,
                    mapsApiKeyConfigured = mapsApiKeyConfigured,
                    obstacleSummary = obstacleSummary,
                    obstacleColor = obstacleColor,
                    ttsLine = ttsLine,
                    isHighPriorityActive = isHighPriorityActive,
                    isDiagnosticsExpanded = isDiagnosticsExpanded,
                    onToggleDiagnostics = { isDiagnosticsExpanded = !isDiagnosticsExpanded },
                    latestFrame = latestFrame,
                    thermalState = thermalState,
                    latestFault = latestFault,
                    cameraGranted = cameraGranted,
                    micGranted = micGranted,
                    locationGranted = locationGranted,
                    isVisionActive = isVisionActive,
                    wakeWordListening = wakeWordListening,
                    simulatedOutage = simulatedOutage,
                    simulatedTtsFailure = simulatedTtsFailure,
                    onToggleWakeWord = {
                        when {
                            !micGranted -> permissionsLauncher.launch(arrayOf(Manifest.permission.RECORD_AUDIO))
                            wakeWordListening -> voiceController.stopListening()
                            else -> voiceController.startWakeWordListening()
                        }
                    },
                    onToggleVision = {
                        when {
                            !cameraGranted -> permissionsLauncher.launch(arrayOf(Manifest.permission.CAMERA))
                            isVisionActive -> onStopStandaloneVision()
                            else -> onStartStandaloneVision(previewView)
                        }
                    },
                    onToggleOutageOrGrantGps = {
                        if (!locationGranted) {
                            permissionsLauncher.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION))
                        } else {
                            faultHandler.setSimulatedOutage(!simulatedOutage)
                        }
                    },
                    onToggleSimulateTtsFailure = {
                        audioPriorityManager.setSimulatedTtsFailure(!simulatedTtsFailure)
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .onSizeChanged { size ->
                            if (!isDiagnosticsExpanded && size.height > 0) {
                                measuredBottomCardHeightDp = with(density) { size.height.toDp() }
                            }
                        }
                )
            }
        }

        // Layer 4 (Camera PiP / Expanded View — single persistent AndroidView invariant).
        val cameraContainerModifier = if (isCameraExpanded) {
            Modifier
                .fillMaxSize()
                .background(Color(0xFF0E1116))
        } else {
            Modifier
                .align(AbsoluteAlignment.TopRight)
                .safeDrawingPadding()
                .absolutePadding(top = 12.dp, right = 12.dp)
                .size(width = 116.dp, height = 156.dp)
                .clip(pipShape)
                .background(Color(0xFF0E1116))
                .border(width = 2.5.dp, color = pipBorderColor, shape = pipShape)
        }

        Box(modifier = cameraContainerModifier) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .clickable(
                        onClickLabel = if (isCameraExpanded) {
                            minimizeCameraDescription
                        } else {
                            expandCameraDescription
                        },
                        onClick = { isCameraExpanded = !isCameraExpanded }
                    )
                    .semantics {
                        contentDescription = if (isCameraExpanded) {
                            minimizeCameraDescription
                        } else {
                            expandCameraDescription
                        }
                    }
            ) {
                if (cameraGranted && visionHealthy) {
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
                                .background(Color(0xCC0E1116))
                                .padding(if (isCameraExpanded) 24.dp else 8.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = if (operatingMode == OperatingMode.AUDIO_GPS_ONLY) {
                                    stringResource(R.string.status_audio_gps_only)
                                } else {
                                    stringResource(R.string.status_camera_stopped)
                                },
                                style = if (isCameraExpanded) {
                                    MaterialTheme.typography.titleMedium
                                } else {
                                    MaterialTheme.typography.labelSmall
                                },
                                color = Color(0xFFB8C2CC),
                                textAlign = TextAlign.Center,
                                maxLines = if (isCameraExpanded) 4 else 3,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                } else {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(Color(0xFF0E1116))
                            .padding(if (isCameraExpanded) 24.dp else 8.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = if (operatingMode == OperatingMode.AUDIO_GPS_ONLY) {
                                stringResource(R.string.status_audio_gps_only)
                            } else if (isCameraExpanded) {
                                stringResource(R.string.camera_permission_rationale)
                            } else {
                                stringResource(R.string.action_grant_camera)
                            },
                            style = if (isCameraExpanded) {
                                MaterialTheme.typography.bodyLarge
                            } else {
                                MaterialTheme.typography.labelSmall
                            },
                            color = Color.White,
                            textAlign = TextAlign.Center,
                            maxLines = if (isCameraExpanded) 6 else 3,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }

            if (!isCameraExpanded) {
                Row(
                    modifier = Modifier
                        .align(AbsoluteAlignment.TopRight)
                        .padding(6.dp)
                        .background(Color(0xAA0E1116), shape = RoundedCornerShape(8.dp))
                        .padding(horizontal = 5.dp, vertical = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .size(7.dp)
                            .background(pipBorderColor, shape = CircleShape)
                    )
                    Text(
                        text = "⤢",
                        style = MaterialTheme.typography.labelSmall,
                        fontSize = 11.sp,
                        color = Color.White,
                        fontWeight = FontWeight.Bold
                    )
                }
            } else {
                Button(
                    onClick = { isCameraExpanded = false },
                    modifier = Modifier
                        .align(AbsoluteAlignment.TopRight)
                        .safeDrawingPadding()
                        .absolutePadding(top = 12.dp, right = 12.dp)
                        .heightIn(min = 40.dp)
                        .semantics {
                            contentDescription = minimizeCameraDescription
                        },
                    shape = RoundedCornerShape(20.dp),
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xE6111827))
                ) {
                    Text(
                        text = stringResource(R.string.action_minimize_camera),
                        style = MaterialTheme.typography.labelLarge,
                        color = Color.White,
                        fontWeight = FontWeight.Bold
                    )
                }

                Card(
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth()
                        .safeDrawingPadding()
                        .padding(12.dp),
                    shape = RoundedCornerShape(16.dp),
                    colors = CardDefaults.cardColors(containerColor = Color(0xE6111827))
                ) {
                    Column(
                        modifier = Modifier.padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Text(
                            text = obstacleSummary,
                            style = MaterialTheme.typography.titleMedium,
                            color = obstacleColor,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            text = ttsLine,
                            style = MaterialTheme.typography.bodySmall,
                            color = if (isHighPriorityActive) Color(0xFFFCA5A5) else Color(0xFFE5E7EB),
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }
        }
    }
}

private fun resolveDisplaySessionState(
    voiceState: AppSessionState,
    visionState: AppSessionState,
    isSessionActive: Boolean
): AppSessionState = when {
    voiceState == AppSessionState.ACTIVE_SESSION || isSessionActive -> AppSessionState.ACTIVE_SESSION
    voiceState == AppSessionState.CAPTURING_DESTINATION -> AppSessionState.CAPTURING_DESTINATION
    voiceState == AppSessionState.CONFIRMING -> AppSessionState.CONFIRMING
    voiceState == AppSessionState.FAULT || visionState == AppSessionState.FAULT -> AppSessionState.FAULT
    voiceState == AppSessionState.LISTENING_WAKE_WORD -> AppSessionState.LISTENING_WAKE_WORD
    visionState == AppSessionState.VISION_ACTIVE -> AppSessionState.VISION_ACTIVE
    else -> AppSessionState.IDLE
}

@StringRes
private fun sessionStateLabelRes(state: AppSessionState): Int = when (state) {
    AppSessionState.IDLE -> R.string.state_idle
    AppSessionState.LISTENING_WAKE_WORD, AppSessionState.LISTENING -> R.string.state_listening
    AppSessionState.CAPTURING_DESTINATION -> R.string.state_destination
    AppSessionState.CONFIRMING -> R.string.state_confirming
    AppSessionState.ACTIVE_SESSION, AppSessionState.NAVIGATING -> R.string.state_active
    AppSessionState.VISION_ACTIVE -> R.string.state_vision
    AppSessionState.FAULT -> R.string.state_fault
}

@StringRes
private fun operatingModeLabelRes(mode: OperatingMode): Int = when (mode) {
    OperatingMode.IDLE -> R.string.mode_idle
    OperatingMode.FULL_ASSIST -> R.string.mode_full_assist
    OperatingMode.AUDIO_GPS_ONLY -> R.string.mode_audio_gps_only
    OperatingMode.LOCAL_VISION_ONLY -> R.string.mode_local_vision_only
}

@StringRes
private fun proximityLabelRes(level: ProximityLevel): Int = when (level) {
    ProximityLevel.IMMEDIATE -> R.string.proximity_immediate
    ProximityLevel.NEAR -> R.string.proximity_near
    ProximityLevel.FAR -> R.string.proximity_far
}

@StringRes
private fun navigationFaultTypeLabelRes(faultType: NavigationFaultType?): Int = when (faultType) {
    NavigationFaultType.GPS -> R.string.fault_type_gps
    NavigationFaultType.NETWORK -> R.string.fault_type_network
    NavigationFaultType.MAPS_API -> R.string.fault_type_maps_api
    null -> R.string.fault_type_service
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
private fun formatObstacleSummary(
    latestFrame: VisionFrameResult?,
    localeConfig: VoiceLocaleConfig
): String {
    val top = latestFrame?.topObstacle ?: return stringResource(R.string.status_no_hazards)
    val confPct = (top.confidence * 100f).toInt()
    return if (localeConfig.isArabic) {
        val localizedLabel = localeConfig.localizedObstacleLabel(top.label)
        val localizedZone = localeConfig.localizedZoneLabel(top.spatialZone)
        val localizedProximity = stringResource(proximityLabelRes(top.proximityLevel))
        "$localizedLabel • $localizedZone • $localizedProximity ($confPct%)"
    } else {
        "${top.label.uppercase(Locale.US)} • ${top.spatialZone.name} • ${top.proximityLevel.name} ($confPct%)"
    }
}

@Composable
private fun CompactTopStatusHeader(
    sessionState: AppSessionState,
    operatingMode: OperatingMode,
    obstacleSummary: String,
    ttsDisplay: String,
    micGranted: Boolean,
    cameraGranted: Boolean,
    locationHealthy: Boolean,
    networkHealthy: Boolean,
    isTtsHealthy: Boolean,
    yoloHealthy: Boolean,
    modifier: Modifier = Modifier
) {
    val stateLabel = stringResource(sessionStateLabelRes(sessionState))
    val modeLabel = stringResource(operatingModeLabelRes(operatingMode))
    val topHudDescription = stringResource(
        R.string.cd_top_status_hud,
        modeLabel,
        stateLabel,
        obstacleSummary,
        ttsDisplay
    )

    Card(
        modifier = modifier
            .fillMaxWidth()
            .semantics {
                contentDescription = topHudDescription
            },
        shape = RoundedCornerShape(14.dp),
        colors = CardDefaults.cardColors(containerColor = Color(0xE6111827))
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(5.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = stringResource(R.string.hud_title),
                    style = MaterialTheme.typography.labelLarge,
                    color = Color(0xFF93C5FD),
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                Spacer(modifier = Modifier.width(6.dp))
                Text(
                    text = stateLabel,
                    style = MaterialTheme.typography.labelSmall,
                    color = when (sessionState) {
                        AppSessionState.ACTIVE_SESSION,
                        AppSessionState.VISION_ACTIVE -> Color(0xFF4ADE80)
                        AppSessionState.CAPTURING_DESTINATION,
                        AppSessionState.CONFIRMING -> Color(0xFF38BDF8)
                        AppSessionState.FAULT -> Color(0xFFF87171)
                        else -> Color(0xFFFACC15)
                    },
                    fontWeight = FontWeight.Bold,
                    maxLines = 1
                )
            }

            ModeBadge(mode = operatingMode, label = modeLabel)

            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    StatusPill(label = "MIC", healthy = micGranted)
                    StatusPill(label = "CAM", healthy = cameraGranted)
                    StatusPill(label = "GPS", healthy = locationHealthy)
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    StatusPill(label = "NET", healthy = networkHealthy)
                    StatusPill(label = "TTS", healthy = isTtsHealthy)
                    StatusPill(label = "YOLO", healthy = yoloHealthy)
                }
            }
        }
    }
}

@Composable
private fun RecenterMapButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val recenterDescription = stringResource(R.string.cd_recenter_map)
    Button(
        onClick = onClick,
        modifier = modifier
            .heightIn(min = 40.dp)
            .border(
                width = 1.dp,
                color = Color(0x5593C5FD),
                shape = RoundedCornerShape(20.dp)
            )
            .semantics {
                contentDescription = recenterDescription
            },
        shape = RoundedCornerShape(20.dp),
        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
        colors = ButtonDefaults.buttonColors(containerColor = Color(0xEB111827))
    ) {
        Text(
            text = "◎ ${stringResource(R.string.action_recenter_map)}",
            style = MaterialTheme.typography.labelMedium,
            color = Color(0xFF93C5FD),
            fontWeight = FontWeight.Bold,
            maxLines = 1
        )
    }
}

@Composable
private fun ModeBadge(mode: OperatingMode, label: String) {
    val bgColor = when (mode) {
        OperatingMode.FULL_ASSIST -> Color(0xFF166534)
        OperatingMode.AUDIO_GPS_ONLY -> Color(0xFF9A3412)
        OperatingMode.LOCAL_VISION_ONLY -> Color(0xFF1E40AF)
        OperatingMode.IDLE -> Color(0xFF374151)
    }
    val activeModeDescription = stringResource(R.string.cd_active_mode, label)
    Box(
        modifier = Modifier
            .background(color = bgColor, shape = RoundedCornerShape(8.dp))
            .padding(horizontal = 8.dp, vertical = 2.dp)
            .semantics { contentDescription = activeModeDescription }
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = Color.White,
            fontWeight = FontWeight.Bold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
private fun BottomNavigationAndDiagnosticsCard(
    activeDestination: DestinationCandidate?,
    currentStepInstruction: String,
    remainingSteps: Int,
    gpsAccuracyMeters: Float?,
    isOffRoute: Boolean,
    outageState: NavigationOutageState,
    mapsApiKeyConfigured: Boolean,
    obstacleSummary: String,
    obstacleColor: Color,
    ttsLine: String,
    isHighPriorityActive: Boolean,
    isDiagnosticsExpanded: Boolean,
    onToggleDiagnostics: () -> Unit,
    latestFrame: VisionFrameResult?,
    thermalState: ThermalThrottleState,
    latestFault: FaultEvent?,
    cameraGranted: Boolean,
    micGranted: Boolean,
    locationGranted: Boolean,
    isVisionActive: Boolean,
    wakeWordListening: Boolean,
    simulatedOutage: Boolean,
    simulatedTtsFailure: Boolean,
    onToggleWakeWord: () -> Unit,
    onToggleVision: () -> Unit,
    onToggleOutageOrGrantGps: () -> Unit,
    onToggleSimulateTtsFailure: () -> Unit,
    modifier: Modifier = Modifier
) {
    val destinationText = activeDestination?.resolvedName ?: stringResource(R.string.status_nav_standby)
    val accuracyText = gpsAccuracyMeters?.let {
        stringResource(R.string.hud_gps_accuracy, String.format(Locale.US, "%.1f", it))
    } ?: stringResource(R.string.hud_gps_unknown)
    val stepsText = when {
        remainingSteps <= 0 -> stringResource(R.string.hud_steps_unknown)
        remainingSteps == 1 -> stringResource(R.string.hud_steps_one)
        remainingSteps == 2 -> stringResource(R.string.hud_steps_two)
        remainingSteps in 3..10 -> stringResource(R.string.hud_steps_few, remainingSteps)
        else -> stringResource(R.string.hud_steps_many, remainingSteps)
    }
    val navHudDescription = stringResource(
        R.string.cd_nav_hud,
        destinationText,
        currentStepInstruction,
        stepsText,
        accuracyText
    )
    val diagnosticsToggleLabel = if (isDiagnosticsExpanded) {
        stringResource(R.string.action_hide_diagnostics)
    } else {
        stringResource(R.string.action_show_diagnostics)
    }
    val diagnosticsChevron = if (isDiagnosticsExpanded) "▴" else "▾"

    Card(
        modifier = modifier,
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = Color(0xEB111827))
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .semantics {
                        contentDescription = navHudDescription
                    },
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = if (activeDestination != null) {
                            stringResource(R.string.hud_dest_prefix, destinationText)
                        } else {
                            destinationText
                        },
                        style = MaterialTheme.typography.labelLarge,
                        color = if (activeDestination != null) Color(0xFF86EFAC) else Color(0xFFCBD5E1),
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = accuracyText,
                        style = MaterialTheme.typography.labelSmall,
                        color = when {
                            gpsAccuracyMeters == null -> Color(0xFF9CA3AF)
                            gpsAccuracyMeters <= 20.0f -> Color(0xFF4ADE80)
                            else -> Color(0xFFF87171)
                        },
                        fontWeight = FontWeight.Bold
                    )
                }

                if (activeDestination != null || currentStepInstruction.isNotBlank()) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = currentStepInstruction.ifBlank { stringResource(R.string.status_acquiring_route) },
                            style = MaterialTheme.typography.bodyMedium,
                            color = if (isOffRoute) Color(0xFFFBBF24) else Color.White,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f)
                        )
                        Text(
                            text = stepsText,
                            style = MaterialTheme.typography.titleSmall,
                            color = Color(0xFF38BDF8),
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier.padding(start = 8.dp)
                        )
                    }
                }

                when (outageState.phase) {
                    OutageRecoveryPhase.RECONNECTING -> {
                        val faultLabel = stringResource(navigationFaultTypeLabelRes(outageState.faultType))
                        Text(
                            text = stringResource(
                                R.string.status_reconnecting,
                                faultLabel,
                                outageState.retryCount,
                                outageState.maxRetries
                            ),
                            style = MaterialTheme.typography.labelMedium,
                            color = Color(0xFFFBBF24),
                            fontWeight = FontWeight.Bold
                        )
                    }

                    OutageRecoveryPhase.AWAITING_USER_DECISION -> {
                        Text(
                            text = outageState.prompt ?: stringResource(R.string.status_retry_or_stop_nav),
                            style = MaterialTheme.typography.labelMedium,
                            color = Color(0xFFF87171),
                            fontWeight = FontWeight.Bold
                        )
                    }

                    OutageRecoveryPhase.DEGRADED_VISION_ONLY -> {
                        Text(
                            text = stringResource(R.string.status_degraded_vision_only),
                            style = MaterialTheme.typography.labelSmall,
                            color = Color(0xFF93C5FD),
                            fontWeight = FontWeight.SemiBold
                        )
                    }

                    OutageRecoveryPhase.HEALTHY -> Unit
                }

                if (!mapsApiKeyConfigured) {
                    Text(
                        text = stringResource(R.string.status_maps_key_missing),
                        style = MaterialTheme.typography.labelSmall,
                        color = Color(0xFFFBBF24),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }

            HorizontalDivider(color = Color(0x26FFFFFF))

            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = obstacleSummary,
                    style = MaterialTheme.typography.titleSmall,
                    color = obstacleColor,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = ttsLine,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (isHighPriorityActive) Color(0xFFFCA5A5) else Color(0xFFE5E7EB),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .background(Color(0x1FFFFFFF))
                    .clickable(
                        onClickLabel = diagnosticsToggleLabel,
                        onClick = onToggleDiagnostics
                    )
                    .padding(horizontal = 12.dp, vertical = 8.dp)
                    .semantics {
                        contentDescription = diagnosticsToggleLabel
                    },
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = diagnosticsToggleLabel,
                    style = MaterialTheme.typography.labelMedium,
                    color = Color(0xFFCBD5E1),
                    fontWeight = FontWeight.SemiBold
                )
                Text(
                    text = diagnosticsChevron,
                    style = MaterialTheme.typography.labelLarge,
                    color = Color(0xFF93C5FD),
                    fontWeight = FontWeight.Bold
                )
            }

            AnimatedVisibility(visible = isDiagnosticsExpanded) {
                Column(
                    modifier = Modifier.padding(top = 4.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    MetricsHudCard(
                        latestFrame = latestFrame,
                        thermalState = thermalState,
                        latestFault = latestFault
                    )

                    DiagnosticControlsRow(
                        cameraGranted = cameraGranted,
                        micGranted = micGranted,
                        locationGranted = locationGranted,
                        isVisionActive = isVisionActive,
                        wakeWordListening = wakeWordListening,
                        simulatedOutage = simulatedOutage,
                        simulatedTtsFailure = simulatedTtsFailure,
                        onToggleWakeWord = onToggleWakeWord,
                        onToggleVision = onToggleVision,
                        onToggleOutageOrGrantGps = onToggleOutageOrGrantGps,
                        onToggleSimulateTtsFailure = onToggleSimulateTtsFailure
                    )
                }
            }
        }
    }
}

@Composable
private fun StatusPill(label: String, healthy: Boolean) {
    Text(
        text = if (healthy) "$label:OK" else "$label:ERR",
        style = MaterialTheme.typography.labelSmall,
        fontSize = 10.sp,
        fontWeight = FontWeight.Bold,
        color = if (healthy) Color(0xFF4ADE80) else Color(0xFFF87171),
        maxLines = 1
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
        colors = CardDefaults.cardColors(containerColor = Color(0xE6111827))
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                MetricItem(
                    label = "NCNN (<=250ms)",
                    value = ncnnMs?.let { String.format(Locale.US, "%.1f ms", it) } ?: "-- ms",
                    valueColor = ncnnColor
                )
                MetricItem(
                    label = "Total (<=350ms)",
                    value = totalMs?.let { String.format(Locale.US, "%.1f ms", it) } ?: "-- ms",
                    valueColor = totalColor
                )
                MetricItem(
                    label = "FPS / Thermal",
                    value = String.format(
                        Locale.US,
                        "%.1f/%d • %s",
                        measuredFps,
                        thermalState.targetFps,
                        thermalState.statusLabel
                    ),
                    valueColor = if (thermalState.targetFps == 5) Color(0xFF4ADE80) else Color(0xFFFBBF24)
                )
            }
            if (latestFault != null) {
                Text(
                    text = stringResource(R.string.hud_fault_line, latestFault.source.name, latestFault.message),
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
    locationGranted: Boolean,
    isVisionActive: Boolean,
    wakeWordListening: Boolean,
    simulatedOutage: Boolean,
    simulatedTtsFailure: Boolean,
    onToggleWakeWord: () -> Unit,
    onToggleVision: () -> Unit,
    onToggleOutageOrGrantGps: () -> Unit,
    onToggleSimulateTtsFailure: () -> Unit
) {
    val wakeLabel = when {
        !micGranted -> stringResource(R.string.action_grant_mic)
        wakeWordListening -> stringResource(R.string.action_stop_wake_word)
        else -> stringResource(R.string.action_start_wake_word)
    }
    val visionLabel = when {
        !cameraGranted -> stringResource(R.string.action_grant_camera)
        isVisionActive -> stringResource(R.string.action_stop_vision)
        else -> stringResource(R.string.action_start_vision)
    }
    val outageOrGpsLabel = when {
        !locationGranted -> stringResource(R.string.action_grant_gps)
        simulatedOutage -> stringResource(R.string.action_simulate_outage_on)
        else -> stringResource(R.string.action_simulate_outage_off)
    }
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
                text = wakeLabel,
                containerColor = when {
                    !micGranted -> Color(0xFF1D4ED8)
                    wakeWordListening -> Color(0xFF0E7490)
                    else -> Color(0xFF374151)
                },
                modifier = Modifier.weight(1f),
                onClick = onToggleWakeWord
            )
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
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            DiagnosticButton(
                text = outageOrGpsLabel,
                containerColor = when {
                    !locationGranted -> Color(0xFF1D4ED8)
                    simulatedOutage -> Color(0xFFB45309)
                    else -> Color(0xFF4338CA)
                },
                modifier = Modifier.weight(1f),
                onClick = onToggleOutageOrGrantGps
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
            style = MaterialTheme.typography.labelLarge,
            fontWeight = FontWeight.Bold,
            color = valueColor
        )
    }
}
