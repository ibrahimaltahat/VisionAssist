package com.visionassist.ai.fault

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.PowerManager
import android.util.Log
import androidx.core.content.ContextCompat
import com.visionassist.ai.BuildConfig
import com.visionassist.ai.core.FaultEvent
import com.visionassist.ai.core.FaultSeverity
import com.visionassist.ai.core.FaultSource
import com.visionassist.ai.core.InMemoryFaultBuffer
import com.visionassist.ai.core.VoiceLocaleConfig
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
 * Runtime permission enforcement (Camera, Microphone), thermal throttling listener,
 * and isolated fault handler (Vision/YOLO, Vosk/Voice, TTS/Audio) backed strictly by
 * volatile in-memory logging (FR-15, NFR-03, NFR-05, UC-01 Exc 2a/3a, UC-08 Exc 5a).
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

    private val _thermalState = MutableStateFlow(ThermalPolicy.fromThermalStatus(ThermalPolicy.STATUS_NONE))
    val thermalState: StateFlow<ThermalThrottleState> = _thermalState.asStateFlow()

    private val _visionHealthy = MutableStateFlow(true)
    val visionHealthy: StateFlow<Boolean> = _visionHealthy.asStateFlow()

    private val _voiceHealthy = MutableStateFlow(true)
    val voiceHealthy: StateFlow<Boolean> = _voiceHealthy.asStateFlow()

    private val _ttsHealthy = MutableStateFlow(true)
    val ttsHealthy: StateFlow<Boolean> = _ttsHealthy.asStateFlow()

    private val _latestFault = MutableStateFlow<FaultEvent?>(null)
    val latestFault: StateFlow<FaultEvent?> = _latestFault.asStateFlow()

    private val _pendingRecoveryPrompt = MutableStateFlow<String?>(null)
    val pendingRecoveryPrompt: StateFlow<String?> = _pendingRecoveryPrompt.asStateFlow()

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

    fun refreshPermissions(context: Context) {
        refreshCameraPermission(context)
        refreshMicPermission(context)
    }

    fun onCameraPermissionResult(granted: Boolean): String? {
        _cameraPermissionGranted.value = granted
        if (!granted) {
            recordFault(
                source = FaultSource.PERMISSION,
                severity = FaultSeverity.WARNING,
                message = "Camera permission denied; obstacle detection disabled safely.",
                recoverable = true
            )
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

    fun reportYoloFault(
        source: FaultSource = FaultSource.YOLO_INFERENCE,
        message: String,
        recoverable: Boolean = false
    ): String {
        if (!recoverable) {
            _visionHealthy.value = false
        }
        recordFault(
            source = source,
            severity = FaultSeverity.ERROR,
            message = message,
            recoverable = recoverable
        )
        _pendingRecoveryPrompt.value = localeConfig.visionFaultPrompt
        return localeConfig.visionFaultPrompt
    }

    fun reportCameraFault(message: String, recoverable: Boolean = false): String {
        if (!recoverable) {
            _visionHealthy.value = false
        }
        recordFault(
            source = FaultSource.CAMERA,
            severity = FaultSeverity.ERROR,
            message = message,
            recoverable = recoverable
        )
        _pendingRecoveryPrompt.value = localeConfig.visionFaultPrompt
        return localeConfig.visionFaultPrompt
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

    fun resetVisionHealth() {
        _visionHealthy.value = true
    }

    fun resetVoiceHealth() {
        _voiceHealthy.value = true
    }

    fun resetTtsHealth() {
        _ttsHealthy.value = true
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
    }
}
