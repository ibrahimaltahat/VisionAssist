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

/**
 * Runtime permission enforcement, thermal throttling listener, and isolated fault handler
 * backed strictly by volatile in-memory logging (FR-15, NFR-03, NFR-05, TECH_SPEC Items 14 & 16).
 */
class PermissionFaultHandler(
    val faultBuffer: InMemoryFaultBuffer = InMemoryFaultBuffer()
) {
    private val _cameraPermissionGranted = MutableStateFlow(false)
    val cameraPermissionGranted: StateFlow<Boolean> = _cameraPermissionGranted.asStateFlow()

    private val _thermalState = MutableStateFlow(ThermalPolicy.fromThermalStatus(ThermalPolicy.STATUS_NONE))
    val thermalState: StateFlow<ThermalThrottleState> = _thermalState.asStateFlow()

    private val _visionHealthy = MutableStateFlow(true)
    val visionHealthy: StateFlow<Boolean> = _visionHealthy.asStateFlow()

    private val _latestFault = MutableStateFlow<FaultEvent?>(null)
    val latestFault: StateFlow<FaultEvent?> = _latestFault.asStateFlow()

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

    fun onCameraPermissionResult(granted: Boolean) {
        _cameraPermissionGranted.value = granted
        if (!granted) {
            recordFault(
                source = FaultSource.PERMISSION,
                severity = FaultSeverity.WARNING,
                message = "Camera permission denied; obstacle detection disabled safely.",
                recoverable = true
            )
        }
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
    ) {
        if (!recoverable) {
            _visionHealthy.value = false
        }
        recordFault(
            source = source,
            severity = FaultSeverity.ERROR,
            message = message,
            recoverable = recoverable
        )
    }

    fun reportCameraFault(message: String, recoverable: Boolean = false) {
        if (!recoverable) {
            _visionHealthy.value = false
        }
        recordFault(
            source = FaultSource.CAMERA,
            severity = FaultSeverity.ERROR,
            message = message,
            recoverable = recoverable
        )
    }

    fun resetVisionHealth() {
        _visionHealthy.value = true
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

        if (BuildConfig.DEBUG) {
            when (severity) {
                FaultSeverity.INFO -> Log.i(TAG, "[${source.name}] $message")
                FaultSeverity.WARNING -> Log.w(TAG, "[${source.name}] $message")
                FaultSeverity.ERROR -> Log.e(TAG, "[${source.name}] $message")
            }
        }
    }

    companion object {
        private const val TAG = "VisionAssistFault"
    }
}
