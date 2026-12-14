package com.visionassist.ai.fault

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.PowerManager
import android.util.Log
import androidx.core.content.ContextCompat
import com.visionassist.ai.BuildConfig
import com.visionassist.ai.core.FaultEvent
import com.visionassist.ai.core.FaultSeverity
import com.visionassist.ai.core.FaultSource
import com.visionassist.ai.core.InMemoryFaultBuffer
import com.visionassist.ai.core.OperatingMode
import com.visionassist.ai.core.VoiceLocaleConfig
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class ThermalThrottleState(
    val thermalStatusCode: Int,
    val statusLabel: String,
    val targetFps: Int,
    val minFrameIntervalMs: Long
)

/**
 * Pure JVM thermal throttling policy mapping Android PowerManager thermal status codes (API 29+)
 * to target Vision FPS caps per TECH_SPEC Item 16.
 */
object ThermalPolicy {
    const val STATUS_NONE = 0
    const val STATUS_LIGHT = 1
    const val STATUS_MODERATE = 2
    const val STATUS_SEVERE = 3
    const val STATUS_CRITICAL = 4
    const val STATUS_EMERGENCY = 5
    const val STATUS_SHUTDOWN = 6

    fun fromThermalStatus(statusCode: Int): ThermalThrottleState = when (statusCode) {
        STATUS_NONE -> ThermalThrottleState(
            thermalStatusCode = STATUS_NONE,
            statusLabel = "NONE",
            targetFps = 5,
            minFrameIntervalMs = 200L
        )
        STATUS_LIGHT -> ThermalThrottleState(
            thermalStatusCode = STATUS_LIGHT,
            statusLabel = "LIGHT",
            targetFps = 5,
            minFrameIntervalMs = 200L
        )
        STATUS_MODERATE -> ThermalThrottleState(
            thermalStatusCode = STATUS_MODERATE,
            statusLabel = "MODERATE",
            targetFps = 3,
            minFrameIntervalMs = 333L
        )
        STATUS_SEVERE -> ThermalThrottleState(
            thermalStatusCode = STATUS_SEVERE,
            statusLabel = "SEVERE",
            targetFps = 2,
            minFrameIntervalMs = 500L
        )
        STATUS_CRITICAL -> ThermalThrottleState(
            thermalStatusCode = STATUS_CRITICAL,
            statusLabel = "CRITICAL",
            targetFps = 2,
            minFrameIntervalMs = 500L
        )
        STATUS_EMERGENCY -> ThermalThrottleState(
            thermalStatusCode = STATUS_EMERGENCY,
            statusLabel = "EMERGENCY",
            targetFps = 2,
            minFrameIntervalMs = 500L
        )
        STATUS_SHUTDOWN -> ThermalThrottleState(
            thermalStatusCode = STATUS_SHUTDOWN,
            statusLabel = "SHUTDOWN",
            targetFps = 2,
            minFrameIntervalMs = 500L
        )
        else -> ThermalThrottleState(
            thermalStatusCode = statusCode,
            statusLabel = "UNKNOWN($statusCode)",
            targetFps = 2,
            minFrameIntervalMs = 500L
        )
    }
}

enum class NavigationFaultType {
    GPS,
    NETWORK,
    MAPS_API
}

enum class OutageRecoveryPhase {
    HEALTHY,
    RECONNECTING,
    AWAITING_USER_DECISION,
    DEGRADED_VISION_ONLY
}

enum class ReconnectionOutcome {
    RECOVERED,
    AWAITING_USER_DECISION
}

enum class OutageStopResult {
    DEGRADED_LOCAL_VISION_ONLY,
    FULL_STOP_IDLE
}

data class NavigationOutageState(
    val phase: OutageRecoveryPhase = OutageRecoveryPhase.HEALTHY,
    val faultType: NavigationFaultType? = null,
    val retryCount: Int = 0,
    val maxRetries: Int = PermissionFaultHandler.MAX_RECONNECTION_RETRIES,
    val prompt: String? = null
)

fun interface FaultLogSink {
    fun log(severity: FaultSeverity, tag: String, message: String)
}

object AndroidDebugLogSink : FaultLogSink {
    override fun log(severity: FaultSeverity, tag: String, message: String) {
        if (!BuildConfig.DEBUG) return
        try {
            when (severity) {
                FaultSeverity.INFO -> Log.i(tag, message)
                FaultSeverity.WARNING -> Log.w(tag, message)
                FaultSeverity.ERROR -> Log.e(tag, message)
            }
        } catch (_: RuntimeException) {
            // Safe no-op under pure JVM unit tests where android.util.Log is unmocked.
        }
    }
}

/**
 * Runtime permission enforcement (Camera, Microphone, Location, optional Notifications API 33+),
 * thermal throttling listener, real-time service health monitoring, bounded 3-retry GPS/Net/Maps
 * reconnection state machine, and isolated graceful degradation (Audio GPS-Only vs Local Vision-Only)
 * backed strictly by volatile in-memory logging (FR-15, NFR-03, NFR-05, UC-01, UC-04..UC-09, Figure 4).
 */
class PermissionFaultHandler(
    val faultBuffer: InMemoryFaultBuffer = InMemoryFaultBuffer(),
    val localeConfig: VoiceLocaleConfig = VoiceLocaleConfig.EN_US,
    private val logSink: FaultLogSink = AndroidDebugLogSink
) {
    private val _cameraPermissionGranted = MutableStateFlow(false)
    val cameraPermissionGranted: StateFlow<Boolean> = _cameraPermissionGranted.asStateFlow()

    private val _micPermissionGranted = MutableStateFlow(false)
    val micPermissionGranted: StateFlow<Boolean> = _micPermissionGranted.asStateFlow()

    private val _locationPermissionGranted = MutableStateFlow(false)
    val locationPermissionGranted: StateFlow<Boolean> = _locationPermissionGranted.asStateFlow()

    private val _notificationsPermissionGranted = MutableStateFlow(true)
    val notificationsPermissionGranted: StateFlow<Boolean> = _notificationsPermissionGranted.asStateFlow()

    private val _thermalState = MutableStateFlow(ThermalPolicy.fromThermalStatus(ThermalPolicy.STATUS_NONE))
    val thermalState: StateFlow<ThermalThrottleState> = _thermalState.asStateFlow()

    private val _visionHealthy = MutableStateFlow(true)
    val visionHealthy: StateFlow<Boolean> = _visionHealthy.asStateFlow()

    private val _voiceHealthy = MutableStateFlow(true)
    val voiceHealthy: StateFlow<Boolean> = _voiceHealthy.asStateFlow()

    private val _ttsHealthy = MutableStateFlow(true)
    val ttsHealthy: StateFlow<Boolean> = _ttsHealthy.asStateFlow()

    private val _gpsHealthy = MutableStateFlow(true)
    val gpsHealthy: StateFlow<Boolean> = _gpsHealthy.asStateFlow()

    private val _networkHealthy = MutableStateFlow(true)
    val networkHealthy: StateFlow<Boolean> = _networkHealthy.asStateFlow()

    private val _mapsApiHealthy = MutableStateFlow(true)
    val mapsApiHealthy: StateFlow<Boolean> = _mapsApiHealthy.asStateFlow()

    private val _mapsApiKeyConfigured = MutableStateFlow(true)
    val mapsApiKeyConfigured: StateFlow<Boolean> = _mapsApiKeyConfigured.asStateFlow()

    private val _simulatedOutageActive = MutableStateFlow(false)
    val simulatedOutageActive: StateFlow<Boolean> = _simulatedOutageActive.asStateFlow()

    private val _outageState = MutableStateFlow(NavigationOutageState())
    val outageState: StateFlow<NavigationOutageState> = _outageState.asStateFlow()

    private val _operatingMode = MutableStateFlow(OperatingMode.IDLE)
    val operatingMode: StateFlow<OperatingMode> = _operatingMode.asStateFlow()

    private val _latestFault = MutableStateFlow<FaultEvent?>(null)
    val latestFault: StateFlow<FaultEvent?> = _latestFault.asStateFlow()

    private val _pendingRecoveryPrompt = MutableStateFlow<String?>(null)
    val pendingRecoveryPrompt: StateFlow<String?> = _pendingRecoveryPrompt.asStateFlow()

    private var rawNetworkAvailable: Boolean = true
    private var powerManager: PowerManager? = null
    private var thermalListener: PowerManager.OnThermalStatusChangedListener? = null

    fun refreshCameraPermission(context: Context): Boolean {
        val granted = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.CAMERA
        ) == PackageManager.PERMISSION_GRANTED
        _cameraPermissionGranted.value = granted
        return granted
    }

    fun refreshMicPermission(context: Context): Boolean {
        val granted = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        _micPermissionGranted.value = granted
        return granted
    }

    fun refreshLocationPermission(context: Context): Boolean {
        val granted = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
        _locationPermissionGranted.value = granted
        return granted
    }

    fun refreshNotificationsPermission(context: Context): Boolean {
        val granted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
        _notificationsPermissionGranted.value = granted
        return granted
    }

    fun refreshPermissions(context: Context) {
        refreshCameraPermission(context)
        refreshMicPermission(context)
        refreshLocationPermission(context)
        refreshNotificationsPermission(context)
    }

    fun onCameraPermissionResult(granted: Boolean): String? {
        _cameraPermissionGranted.value = granted
        if (!granted) {
            recordFault(
                source = FaultSource.PERMISSION,
                severity = FaultSeverity.WARNING,
                message = "Camera permission denied; obstacle detection disabled safely (UC-07 Exc 1a).",
                recoverable = true
            )
            if (_operatingMode.value == OperatingMode.FULL_ASSIST) {
                _operatingMode.value = OperatingMode.AUDIO_GPS_ONLY
            }
            _pendingRecoveryPrompt.value = localeConfig.cameraPermissionRequiredPrompt
            return localeConfig.cameraPermissionRequiredPrompt
        }
        return null
    }

    /**
     * Enforces RECORD_AUDIO permission check (UC-01 Exc 2a).
     * Returns the spoken notice when denied so VoiceController/AudioPriorityManager can announce it.
     */
    fun onMicPermissionResult(granted: Boolean): String? {
        _micPermissionGranted.value = granted
        if (!granted) {
            recordFault(
                source = FaultSource.PERMISSION,
                severity = FaultSeverity.WARNING,
                message = "Microphone permission denied; voice activation aborted safely (UC-01 Exc 2a).",
                recoverable = true
            )
            _pendingRecoveryPrompt.value = localeConfig.micPermissionRequiredPrompt
            return localeConfig.micPermissionRequiredPrompt
        }
        return null
    }

    /**
     * Enforces ACCESS_FINE_LOCATION permission check (UC-04 Exc 1a, Figure 4).
     */
    fun onLocationPermissionResult(granted: Boolean): String? {
        _locationPermissionGranted.value = granted
        if (!granted) {
            _gpsHealthy.value = false
            recordFault(
                source = FaultSource.PERMISSION,
                severity = FaultSeverity.WARNING,
                message = "Location permission denied; walking navigation aborted safely (UC-04 Exc 1a).",
                recoverable = true
            )
            _pendingRecoveryPrompt.value = localeConfig.locationPermissionRequiredPrompt
            return localeConfig.locationPermissionRequiredPrompt
        }
        _gpsHealthy.value = !_simulatedOutageActive.value
        return null
    }

    fun onNotificationsPermissionResult(granted: Boolean) {
        _notificationsPermissionGranted.value = granted
        if (!granted) {
            recordFault(
                source = FaultSource.PERMISSION,
                severity = FaultSeverity.INFO,
                message = "POST_NOTIFICATIONS denied; foreground notification may be hidden on API 33+.",
                recoverable = true
            )
        }
    }

    fun onNetworkAvailabilityChanged(available: Boolean) {
        rawNetworkAvailable = available
        val effective = available && !_simulatedOutageActive.value
        _networkHealthy.value = effective
        if (!available) {
            recordFault(
                source = FaultSource.NETWORK,
                severity = FaultSeverity.WARNING,
                message = "Network connectivity lost (ConnectivityManager callback).",
                recoverable = true
            )
        } else if (effective) {
            recordFault(
                source = FaultSource.NETWORK,
                severity = FaultSeverity.INFO,
                message = "Network connectivity restored.",
                recoverable = true
            )
        }
    }

    fun setSimulatedOutage(enabled: Boolean) {
        _simulatedOutageActive.value = enabled
        if (enabled) {
            _gpsHealthy.value = false
            _networkHealthy.value = false
            recordFault(
                source = FaultSource.GPS,
                severity = FaultSeverity.WARNING,
                message = "Simulated GPS/Network outage enabled for degradation verification.",
                recoverable = true
            )
        } else {
            _gpsHealthy.value = _locationPermissionGranted.value
            _networkHealthy.value = rawNetworkAvailable
            if (_outageState.value.phase == OutageRecoveryPhase.DEGRADED_VISION_ONLY) {
                // Keep degraded state until user starts a new navigation session.
            }
        }
    }

    fun setMapsApiKeyConfigured(configured: Boolean) {
        _mapsApiKeyConfigured.value = configured
        if (!configured) {
            _mapsApiHealthy.value = false
        }
    }

    fun setOperatingMode(mode: OperatingMode) {
        _operatingMode.value = mode
    }

    fun recomputeOperatingMode(navigationActive: Boolean, visionActive: Boolean): OperatingMode {
        val mode = when {
            navigationActive && visionActive -> OperatingMode.FULL_ASSIST
            navigationActive && !visionActive -> OperatingMode.AUDIO_GPS_ONLY
            !navigationActive && visionActive -> OperatingMode.LOCAL_VISION_ONLY
            else -> OperatingMode.IDLE
        }
        _operatingMode.value = mode
        return mode
    }

    fun startThermalMonitoring(context: Context) {
        if (thermalListener != null) {
            return
        }
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
        powerManager = pm
        updateThermalStatus(pm.currentThermalStatus)

        val listener = PowerManager.OnThermalStatusChangedListener { status ->
            updateThermalStatus(status)
        }
        thermalListener = listener
        pm.addThermalStatusListener(listener)
    }

    fun stopThermalMonitoring() {
        val listener = thermalListener
        val pm = powerManager
        if (listener != null && pm != null) {
            pm.removeThermalStatusListener(listener)
        }
        thermalListener = null
        powerManager = null
    }

    internal fun updateThermalStatus(statusCode: Int) {
        val next = ThermalPolicy.fromThermalStatus(statusCode)
        val previous = _thermalState.value
        _thermalState.value = next
        if (next.targetFps != previous.targetFps) {
            recordFault(
                source = FaultSource.THERMAL,
                severity = if (next.targetFps <= 2) FaultSeverity.WARNING else FaultSeverity.INFO,
                message = "Thermal status ${next.statusLabel}: Vision FPS cap set to ${next.targetFps} FPS.",
                recoverable = true
            )
        }
    }

    /**
     * Isolates YOLO load or inference failure (UC-07 Exc 3a, Figure 4) without crashing
     * Navigation or Voice. Transitions Full Assist cleanly into Audio GPS-Only mode.
     */
    fun reportYoloFault(
        source: FaultSource = FaultSource.YOLO_INFERENCE,
        message: String,
        recoverable: Boolean = false
    ): String {
        if (!recoverable) {
            _visionHealthy.value = false
            if (_operatingMode.value == OperatingMode.FULL_ASSIST) {
                _operatingMode.value = OperatingMode.AUDIO_GPS_ONLY
            }
        }
        recordFault(
            source = source,
            severity = FaultSeverity.ERROR,
            message = message,
            recoverable = recoverable
        )
        val prompt = if (!recoverable && _operatingMode.value == OperatingMode.AUDIO_GPS_ONLY) {
            localeConfig.audioGpsOnlyModePrompt
        } else {
            localeConfig.visionFaultPrompt
        }
        _pendingRecoveryPrompt.value = prompt
        return prompt
    }

    /**
     * Isolates Camera unavailability / CameraX error (Figure 4) into Audio GPS-Only mode
     * without affecting GPS or Google Maps navigation.
     */
    fun reportCameraFault(message: String, recoverable: Boolean = false): String {
        if (!recoverable) {
            _visionHealthy.value = false
            if (_operatingMode.value == OperatingMode.FULL_ASSIST) {
                _operatingMode.value = OperatingMode.AUDIO_GPS_ONLY
            }
        }
        recordFault(
            source = FaultSource.CAMERA,
            severity = FaultSeverity.ERROR,
            message = message,
            recoverable = recoverable
        )
        val prompt = if (!recoverable && _operatingMode.value == OperatingMode.AUDIO_GPS_ONLY) {
            localeConfig.audioGpsOnlyModePrompt
        } else {
            localeConfig.visionFaultPrompt
        }
        _pendingRecoveryPrompt.value = prompt
        return prompt
    }

    /**
     * Isolates Vosk / Voice initialization or runtime failure without crashing Vision or Audio
     * and yields the UC-01 Exc 3a Retry/Exit recovery prompt.
     */
    fun reportVoskFault(message: String, recoverable: Boolean = false): String {
        if (!recoverable) {
            _voiceHealthy.value = false
        }
        recordFault(
            source = FaultSource.VOICE,
            severity = FaultSeverity.ERROR,
            message = message,
            recoverable = recoverable
        )
        val prompt = localeConfig.initFailurePrompt
        _pendingRecoveryPrompt.value = prompt
        return prompt
    }

    /**
     * Isolates Android TTS initialization or utterance failure (UC-08 Exc 5a).
     * AudioPriorityManager immediately activates haptic vibration fallback for urgent obstacles.
     */
    fun reportTtsFault(message: String, recoverable: Boolean = true) {
        _ttsHealthy.value = false
        recordFault(
            source = FaultSource.AUDIO,
            severity = FaultSeverity.ERROR,
            message = message,
            recoverable = recoverable
        )
    }

    /**
     * Emits a clean audible fault when MAPS_API_KEY is absent from local.properties (Item 8),
     * preventing any crash while leaving local YOLO obstacle alerts intact.
     */
    fun reportMapsApiKeyMissing(
        message: String = "MAPS_API_KEY is blank in local.properties; navigation disabled safely."
    ): String {
        _mapsApiKeyConfigured.value = false
        _mapsApiHealthy.value = false
        recordFault(
            source = FaultSource.MAPS_API,
            severity = FaultSeverity.ERROR,
            message = message,
            recoverable = false
        )
        _pendingRecoveryPrompt.value = localeConfig.mapsApiKeyMissingPrompt
        return localeConfig.mapsApiKeyMissingPrompt
    }

    fun outageAnnouncementFor(faultType: NavigationFaultType): String = when (faultType) {
        NavigationFaultType.GPS -> localeConfig.gpsUnavailablePrompt
        NavigationFaultType.NETWORK -> localeConfig.networkUnavailablePrompt
        NavigationFaultType.MAPS_API -> localeConfig.mapsApiUnavailablePrompt
    }

    /**
     * Executes the Figure 4 / UC-04 Exc 2a / UC-05 Exc 2a-2b / UC-06 Exc 2a bounded automatic
     * reconnection state machine for GPS / Network / Maps API outages:
     * - Announces service outage via TTS.
     * - Retries automatically while retryCount < 3 (up to 3 attempts).
     * - On recovery, resets retry counter and resumes normal navigation.
     * - At retryCount >= 3, prompts "Say Retry or Stop Navigation" and awaits user decision.
     */
    suspend fun executeBoundedReconnection(
        faultType: NavigationFaultType,
        reason: String,
        attemptReconnect: suspend () -> Boolean,
        onSpeakPrompt: (String) -> Unit,
        retryDelayMs: Long = DEFAULT_RECONNECT_DELAY_MS
    ): ReconnectionOutcome {
        markNavigationServiceUnhealthy(faultType, reason)

        val outageNotice = outageAnnouncementFor(faultType)
        _outageState.value = NavigationOutageState(
            phase = OutageRecoveryPhase.RECONNECTING,
            faultType = faultType,
            retryCount = 0,
            maxRetries = MAX_RECONNECTION_RETRIES,
            prompt = outageNotice
        )
        onSpeakPrompt(outageNotice)

        var retryCount = 0
        while (retryCount < MAX_RECONNECTION_RETRIES) {
            retryCount += 1
            _outageState.value = NavigationOutageState(
                phase = OutageRecoveryPhase.RECONNECTING,
                faultType = faultType,
                retryCount = retryCount,
                maxRetries = MAX_RECONNECTION_RETRIES,
                prompt = outageNotice
            )

            val recovered = try {
                attemptReconnect()
            } catch (e: Exception) {
                recordFault(
                    source = faultSourceFor(faultType),
                    severity = FaultSeverity.WARNING,
                    message = "Reconnection attempt $retryCount/$MAX_RECONNECTION_RETRIES failed: ${e.message}",
                    recoverable = true
                )
                false
            }

            if (recovered) {
                markNavigationServiceRecovered(faultType)
                _outageState.value = NavigationOutageState(
                    phase = OutageRecoveryPhase.HEALTHY,
                    faultType = null,
                    retryCount = 0,
                    maxRetries = MAX_RECONNECTION_RETRIES,
                    prompt = null
                )
                _pendingRecoveryPrompt.value = null
                onSpeakPrompt(localeConfig.serviceRecoveredPrompt)
                return ReconnectionOutcome.RECOVERED
            }

            if (retryCount < MAX_RECONNECTION_RETRIES && retryDelayMs > 0L) {
                delay(retryDelayMs)
            }
        }

        val decisionPrompt = localeConfig.retryOrStopNavigationPrompt
        _outageState.value = NavigationOutageState(
            phase = OutageRecoveryPhase.AWAITING_USER_DECISION,
            faultType = faultType,
            retryCount = MAX_RECONNECTION_RETRIES,
            maxRetries = MAX_RECONNECTION_RETRIES,
            prompt = decisionPrompt
        )
        _pendingRecoveryPrompt.value = decisionPrompt
        onSpeakPrompt(decisionPrompt)
        return ReconnectionOutcome.AWAITING_USER_DECISION
    }

    /**
     * Handles user speaking "Retry" after retryCount >= 3 (Figure 4).
     * Resets the retry counter so the caller can re-enter the bounded 3-retry loop.
     */
    fun onUserRetryNavigation(onSpeakPrompt: (String) -> Unit = {}): Boolean {
        val current = _outageState.value
        if (current.phase != OutageRecoveryPhase.AWAITING_USER_DECISION &&
            current.phase != OutageRecoveryPhase.DEGRADED_VISION_ONLY
        ) {
            return false
        }
        _outageState.value = current.copy(
            phase = OutageRecoveryPhase.RECONNECTING,
            retryCount = 0,
            prompt = localeConfig.retryingNavigationPrompt
        )
        _pendingRecoveryPrompt.value = null
        onSpeakPrompt(localeConfig.retryingNavigationPrompt)
        return true
    }

    /**
     * Handles user speaking "Stop" / "Stop Navigation" after retryCount >= 3 (Figure 4,
     * UC-05 Exc 2a, UC-06 Exc 2a): halts navigation cleanly while keeping local YOLO
     * obstacle alerts active if Camera & YOLO are healthy.
     */
    fun onUserStopNavigationOnOutage(
        cameraAndVisionHealthy: Boolean = _cameraPermissionGranted.value && _visionHealthy.value,
        onSpeakPrompt: (String) -> Unit = {}
    ): OutageStopResult {
        _pendingRecoveryPrompt.value = null
        return if (cameraAndVisionHealthy) {
            _outageState.value = NavigationOutageState(
                phase = OutageRecoveryPhase.DEGRADED_VISION_ONLY,
                faultType = _outageState.value.faultType,
                retryCount = 0,
                maxRetries = MAX_RECONNECTION_RETRIES,
                prompt = localeConfig.localVisionOnlyModePrompt
            )
            _operatingMode.value = OperatingMode.LOCAL_VISION_ONLY
            onSpeakPrompt(localeConfig.localVisionOnlyModePrompt)
            OutageStopResult.DEGRADED_LOCAL_VISION_ONLY
        } else {
            _outageState.value = NavigationOutageState()
            _operatingMode.value = OperatingMode.IDLE
            onSpeakPrompt(localeConfig.navigationStoppedPrompt)
            OutageStopResult.FULL_STOP_IDLE
        }
    }

    private fun markNavigationServiceUnhealthy(faultType: NavigationFaultType, reason: String) {
        when (faultType) {
            NavigationFaultType.GPS -> _gpsHealthy.value = false
            NavigationFaultType.NETWORK -> _networkHealthy.value = false
            NavigationFaultType.MAPS_API -> _mapsApiHealthy.value = false
        }
        recordFault(
            source = faultSourceFor(faultType),
            severity = FaultSeverity.ERROR,
            message = reason,
            recoverable = true
        )
    }

    private fun markNavigationServiceRecovered(faultType: NavigationFaultType) {
        when (faultType) {
            NavigationFaultType.GPS -> _gpsHealthy.value = true
            NavigationFaultType.NETWORK -> _networkHealthy.value = true
            NavigationFaultType.MAPS_API -> _mapsApiHealthy.value = true
        }
        recordFault(
            source = faultSourceFor(faultType),
            severity = FaultSeverity.INFO,
            message = "${faultType.name} recovered during bounded reconnection.",
            recoverable = true
        )
    }

    private fun faultSourceFor(faultType: NavigationFaultType): FaultSource = when (faultType) {
        NavigationFaultType.GPS -> FaultSource.GPS
        NavigationFaultType.NETWORK -> FaultSource.NETWORK
        NavigationFaultType.MAPS_API -> FaultSource.MAPS_API
    }

    fun resetVisionHealth() {
        _visionHealthy.value = true
    }

    fun resetVoiceHealth() {
        _voiceHealthy.value = true
    }

    fun resetTtsHealth() {
        _ttsHealthy.value = true
    }

    fun resetNavigationHealth() {
        _gpsHealthy.value = _locationPermissionGranted.value && !_simulatedOutageActive.value
        _networkHealthy.value = rawNetworkAvailable && !_simulatedOutageActive.value
        _mapsApiHealthy.value = _mapsApiKeyConfigured.value
        _outageState.value = NavigationOutageState()
        _pendingRecoveryPrompt.value = null
    }

    fun clearRecoveryPrompt() {
        _pendingRecoveryPrompt.value = null
    }

    fun recordFault(
        source: FaultSource,
        severity: FaultSeverity,
        message: String,
        recoverable: Boolean = true
    ) {
        val event = FaultEvent(
            timestampMs = System.currentTimeMillis(),
            source = source,
            severity = severity,
            message = message,
            recoverable = recoverable
        )
        faultBuffer.record(event)
        _latestFault.value = event
        logSink.log(severity, TAG, "[${source.name}] $message")
    }

    companion object {
        private const val TAG = "VisionAssistFault"
        const val MAX_RECONNECTION_RETRIES: Int = 3
        const val DEFAULT_RECONNECT_DELAY_MS: Long = 1_500L
    }
}
