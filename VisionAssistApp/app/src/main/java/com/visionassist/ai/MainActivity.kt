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
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.visionassist.ai.core.AppSessionState
import com.visionassist.ai.core.FaultEvent
import com.visionassist.ai.core.VisionFrameResult
import com.visionassist.ai.fault.PermissionFaultHandler
import com.visionassist.ai.fault.ThermalThrottleState
import com.visionassist.ai.ui.theme.VisionAssistAppTheme
import com.visionassist.ai.vision.CameraVisionPipeline
import com.visionassist.ai.vision.ObstacleAnalyzer
import java.util.Locale

class MainActivity : ComponentActivity() {

    private val faultHandler by lazy { PermissionFaultHandler() }
    private val visionPipeline by lazy { CameraVisionPipeline(applicationContext, faultHandler) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        faultHandler.refreshCameraPermission(this)
        faultHandler.startThermalMonitoring(this)

        setContent {
            VisionAssistAppTheme(darkTheme = true) {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = Color(0xFF0E1116)
                ) {
                    VisionDiagnosticScreen(
                        faultHandler = faultHandler,
                        visionPipeline = visionPipeline
                    )
                }
            }
        }
    }

    override fun onStop() {
        super.onStop()
        visionPipeline.stop()
    }

    override fun onDestroy() {
        faultHandler.stopThermalMonitoring()
        visionPipeline.shutdown()
        super.onDestroy()
    }
}

@Composable
private fun VisionDiagnosticScreen(
    faultHandler: PermissionFaultHandler,
    visionPipeline: CameraVisionPipeline
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current

    val cameraGranted by faultHandler.cameraPermissionGranted.collectAsState()
    val thermalState by faultHandler.thermalState.collectAsState()
    val latestFault by faultHandler.latestFault.collectAsState()
    val sessionState by visionPipeline.sessionState.collectAsState()
    val latestFrame by visionPipeline.latestFrame.collectAsState()

    val previewView = remember(context) {
        PreviewView(context).apply {
            scaleType = PreviewView.ScaleType.FILL_CENTER
            implementationMode = PreviewView.ImplementationMode.COMPATIBLE
        }
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        faultHandler.onCameraPermissionResult(granted)
        if (granted) {
            visionPipeline.start(lifecycleOwner, previewView)
        }
    }

    LaunchedEffect(Unit) {
        val granted = faultHandler.refreshCameraPermission(context)
        if (granted) {
            visionPipeline.start(lifecycleOwner, previewView)
        } else {
            permissionLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    DisposableEffect(lifecycleOwner) {
        onDispose {
            visionPipeline.stop()
        }
    }

    val isActive = sessionState == AppSessionState.VISION_ACTIVE

    Box(modifier = Modifier.fillMaxSize()) {
        if (cameraGranted) {
            AndroidView(
                factory = { previewView },
                modifier = Modifier.fillMaxSize()
            )
            if (isActive) {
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
                .padding(16.dp),
            verticalArrangement = Arrangement.SpaceBetween
        ) {
            TopObstacleHudCard(
                sessionState = sessionState,
                latestFrame = latestFrame
            )

            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                MetricsHudCard(
                    latestFrame = latestFrame,
                    thermalState = thermalState,
                    latestFault = latestFault
                )

                val buttonText = when {
                    !cameraGranted -> stringResource(R.string.action_grant_camera)
                    isActive -> stringResource(R.string.action_stop_vision)
                    else -> stringResource(R.string.action_start_vision)
                }
                val buttonColor = when {
                    !cameraGranted -> Color(0xFF1D4ED8)
                    isActive -> Color(0xFFDC2626)
                    else -> Color(0xFF15803D)
                }

                Button(
                    onClick = {
                        when {
                            !cameraGranted -> permissionLauncher.launch(Manifest.permission.CAMERA)
                            isActive -> visionPipeline.stop()
                            else -> visionPipeline.start(lifecycleOwner, previewView)
                        }
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(56.dp)
                        .semantics { contentDescription = buttonText },
                    shape = RoundedCornerShape(14.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = buttonColor)
                ) {
                    Text(
                        text = buttonText,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        color = Color.White
                    )
                }
            }
        }
    }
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
private fun TopObstacleHudCard(
    sessionState: AppSessionState,
    latestFrame: VisionFrameResult?
) {
    val top = latestFrame?.topObstacle
    val obstacleSummary = if (top != null) {
        val confPct = (top.confidence * 100f).toInt()
        "${top.label.uppercase(Locale.US)} • ${top.spatialZone.name} • ${top.proximityLevel.name} ($confPct%)"
    } else {
        stringResource(R.string.status_no_hazards)
    }

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .semantics {
                contentDescription = "Session ${sessionState.name}. Top obstacle: $obstacleSummary"
            },
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = Color(0xDD111827))
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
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
                    text = sessionState.name,
                    style = MaterialTheme.typography.labelMedium,
                    color = when (sessionState) {
                        AppSessionState.VISION_ACTIVE -> Color(0xFF4ADE80)
                        AppSessionState.FAULT -> Color(0xFFF87171)
                        else -> Color(0xFFFACC15)
                    },
                    fontWeight = FontWeight.Bold
                )
            }
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                text = obstacleSummary,
                style = MaterialTheme.typography.titleLarge,
                color = if (top != null) Color(0xFFFDE047) else Color.White,
                fontWeight = FontWeight.Bold
            )
            if (latestFrame != null) {
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = "Active hazards: ${latestFrame.obstacles.size}",
                    style = MaterialTheme.typography.bodySmall,
                    color = Color(0xFFD1D5DB)
                )
            }
        }
    }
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
        colors = CardDefaults.cardColors(containerColor = Color(0xDD111827))
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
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
                    color = Color(0xFFFCA5A5)
                )
            }
        }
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
