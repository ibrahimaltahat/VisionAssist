package com.visionassist.ai.vision

import android.content.Context
import android.os.SystemClock
import android.util.Size
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import com.visionassist.ai.audio.AudioPriorityManager
import com.visionassist.ai.audio.NoOpAudioPriorityManager
import com.visionassist.ai.core.AppSessionState
import com.visionassist.ai.core.FaultSource
import com.visionassist.ai.core.VisionFrameResult
import com.visionassist.ai.fault.PermissionFaultHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Stateless CameraX + YOLO11s NCNN real-time Vision Pipeline (TECH_SPEC Items 5, 9, 10, 12, 16).
 *
 * - Captures transient 640x480 RGBA_8888 frames in memory (zero disk writes, NFR-05).
 * - Uses STRATEGY_KEEP_ONLY_LATEST and closes every ImageProxy in a finally block.
 * - Executes sequentially on Dispatchers.Default.limitedParallelism(1).
 * - Dynamically enforces thermal-governed 5 / 3 / 2 FPS caps from PermissionFaultHandler.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class CameraVisionPipeline(
    private val context: Context,
    private val faultHandler: PermissionFaultHandler,
    private val obstacleAnalyzer: ObstacleAnalyzer = ObstacleAnalyzer(),
    private val detector: YoloDetector = YoloNcnnDetector(),
    private val audioPriorityManager: AudioPriorityManager = NoOpAudioPriorityManager()
) {
    private val visionDispatcher = Dispatchers.Default.limitedParallelism(1)
    private val visionExecutor = visionDispatcher.asExecutor()
    private val pipelineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val running = AtomicBoolean(false)
    private val starting = AtomicBoolean(false)

    private val _sessionState = MutableStateFlow(AppSessionState.IDLE)
    val sessionState: StateFlow<AppSessionState> = _sessionState.asStateFlow()

    private val _latestFrame = MutableStateFlow<VisionFrameResult?>(null)
    val latestFrame: StateFlow<VisionFrameResult?> = _latestFrame.asStateFlow()

    private var cameraProvider: ProcessCameraProvider? = null
    private var imageAnalysis: ImageAnalysis? = null
    private var boundLifecycleOwner: LifecycleOwner? = null

    private var lastProcessedElapsedMs: Long = 0L
    private val recentFrameTimestampsMs = ArrayDeque<Long>(FPS_WINDOW_SIZE)

    val isRunning: Boolean
        get() = running.get() || starting.get()

    fun start(lifecycleOwner: LifecycleOwner, previewView: PreviewView? = null) {
        if (running.get() || !starting.compareAndSet(false, true)) {
            if (running.get() && previewView != null) {
                rebindPreview(lifecycleOwner, previewView)
            }
            return
        }

        if (!faultHandler.refreshCameraPermission(context)) {
            starting.set(false)
            val prompt = faultHandler.onCameraPermissionResult(false)
            if (prompt != null) {
                audioPriorityManager.announceSystemPrompt(prompt, flush = false)
            }
            _sessionState.value = AppSessionState.FAULT
            return
        }

        faultHandler.resetVisionHealth()
        boundLifecycleOwner = lifecycleOwner
        lastProcessedElapsedMs = 0L
        recentFrameTimestampsMs.clear()

        pipelineScope.launch {
            val initialized = withContext(visionDispatcher) {
                detector.initialize(context.applicationContext.assets)
            }

            if (!initialized) {
                starting.set(false)
                val prompt = faultHandler.reportYoloFault(
                    source = FaultSource.YOLO_MODEL,
                    message = "Failed to initialize YOLO11s NCNN native engine.",
                    recoverable = false
                )
                audioPriorityManager.announceSystemPrompt(prompt, flush = false)
                _sessionState.value = AppSessionState.FAULT
                return@launch
            }

            val providerFuture = ProcessCameraProvider.getInstance(context)
            providerFuture.addListener(
                {
                    if (!starting.get()) {
                        // Stop was requested while CameraProvider was resolving.
                        pipelineScope.launch(visionDispatcher) { detector.release() }
                        return@addListener
                    }

                    try {
                        val provider = providerFuture.get()
                        cameraProvider = provider
                        bindUseCases(provider, lifecycleOwner, previewView)

                        running.set(true)
                        starting.set(false)
                        _sessionState.value = AppSessionState.VISION_ACTIVE
                    } catch (e: Exception) {
                        running.set(false)
                        starting.set(false)
                        val prompt = faultHandler.reportCameraFault(
                            message = "CameraX startup failed: ${e.message ?: e::class.java.simpleName}",
                            recoverable = false
                        )
                        audioPriorityManager.announceSystemPrompt(prompt, flush = false)
                        _sessionState.value = AppSessionState.FAULT
                        pipelineScope.launch(visionDispatcher) { detector.release() }
                    }
                },
                ContextCompat.getMainExecutor(context)
            )
        }
    }

    /**
     * Rebinds CameraX use cases to attach or detach a PreviewView without interrupting
     * background ImageAnalysis running on VisionAssistForegroundService's lifecycle.
     */
    fun rebindPreview(lifecycleOwner: LifecycleOwner, previewView: PreviewView?) {
        if (!running.get()) return
        val provider = cameraProvider ?: return
        boundLifecycleOwner = lifecycleOwner
        try {
            bindUseCases(provider, lifecycleOwner, previewView)
        } catch (e: Exception) {
            val prompt = faultHandler.reportCameraFault(
                message = "CameraX rebind failed: ${e.message ?: e::class.java.simpleName}",
                recoverable = false
            )
            audioPriorityManager.announceSystemPrompt(prompt, flush = false)
            stop()
            _sessionState.value = AppSessionState.FAULT
        }
    }

    private fun bindUseCases(
        provider: ProcessCameraProvider,
        lifecycleOwner: LifecycleOwner,
        previewView: PreviewView?
    ) {
        val resolutionSelector = ResolutionSelector.Builder()
            .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
            .setResolutionStrategy(
                ResolutionStrategy(
                    TARGET_ANALYSIS_SIZE,
                    ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER
                )
            )
            .build()

        val analysis = ImageAnalysis.Builder()
            .setResolutionSelector(resolutionSelector)
            .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            .build()
            .also { it.setAnalyzer(visionExecutor, ::processFrame) }

        imageAnalysis = analysis
        provider.unbindAll()

        if (previewView != null) {
            val preview = Preview.Builder()
                .setResolutionSelector(resolutionSelector)
                .build()
                .also { it.surfaceProvider = previewView.surfaceProvider }

            provider.bindToLifecycle(
                lifecycleOwner,
                CameraSelector.DEFAULT_BACK_CAMERA,
                preview,
                analysis
            )
        } else {
            provider.bindToLifecycle(
                lifecycleOwner,
                CameraSelector.DEFAULT_BACK_CAMERA,
                analysis
            )
        }
    }

    private fun processFrame(imageProxy: ImageProxy) {
        val frameStartNanos = SystemClock.elapsedRealtimeNanos()
        try {
            if (!running.get()) {
                return
            }

            val nowElapsedMs = SystemClock.elapsedRealtime()
            val thermal = faultHandler.thermalState.value
            if (lastProcessedElapsedMs != 0L &&
                (nowElapsedMs - lastProcessedElapsedMs) < thermal.minFrameIntervalMs
            ) {
                return
            }
            lastProcessedElapsedMs = nowElapsedMs

            val plane = imageProxy.planes[0]
            val buffer = plane.buffer
            if (buffer.position() != 0) {
                buffer.rewind()
            }

            val nativeOutput = detector.detectRgba(
                rgbaBuffer = buffer,
                width = imageProxy.width,
                height = imageProxy.height,
                rowStride = plane.rowStride,
                rotationDegrees = imageProxy.imageInfo.rotationDegrees,
                confThreshold = ObstacleAnalyzer.CONFIDENCE_THRESHOLD,
                iouThreshold = ObstacleAnalyzer.NMS_IOU_THRESHOLD
            )

            if (nativeOutput == null) {
                faultHandler.reportYoloFault(
                    source = FaultSource.YOLO_INFERENCE,
                    message = "Native YOLO11s inference returned null output.",
                    recoverable = true
                )
                return
            }

            val rankedObstacles = obstacleAnalyzer.analyze(nativeOutput.detections)
            val topObstacle = rankedObstacles.firstOrNull()

            // Live Slice 2 Vision-to-Audio dispatch (includes 2-frame absence tracking & TTS/haptic dispatch)
            // measured strictly inside totalPipelineMs (capture -> NCNN -> AudioPriorityManager -> TTS dispatch).
            audioPriorityManager.onVisionFrameProcessed(rankedObstacles)

            val frameEndNanos = SystemClock.elapsedRealtimeNanos()
            val totalPipelineMs = (frameEndNanos - frameStartNanos) / 1_000_000.0
            val measuredFps = recordAndComputeFps(nowElapsedMs)

            _latestFrame.value = VisionFrameResult(
                timestampMs = System.currentTimeMillis(),
                ncnnInferenceMs = nativeOutput.ncnnInferenceMs,
                totalPipelineMs = totalPipelineMs,
                obstacles = rankedObstacles,
                topObstacle = topObstacle,
                measuredFps = measuredFps,
                targetFps = thermal.targetFps
            )
        } catch (t: Throwable) {
            faultHandler.reportYoloFault(
                source = FaultSource.YOLO_INFERENCE,
                message = "Vision pipeline error: ${t.message ?: t::class.java.simpleName}",
                recoverable = true
            )
        } finally {
            imageProxy.close()
        }
    }

    private fun recordAndComputeFps(timestampMs: Long): Double {
        if (recentFrameTimestampsMs.size >= FPS_WINDOW_SIZE) {
            recentFrameTimestampsMs.removeFirst()
        }
        recentFrameTimestampsMs.addLast(timestampMs)
        if (recentFrameTimestampsMs.size < 2) {
            return 0.0
        }
        val spanMs = recentFrameTimestampsMs.last() - recentFrameTimestampsMs.first()
        if (spanMs <= 0L) {
            return 0.0
        }
        return ((recentFrameTimestampsMs.size - 1) * 1000.0) / spanMs.toDouble()
    }

    fun stop() {
        starting.set(false)
        running.set(false)

        imageAnalysis?.clearAnalyzer()
        imageAnalysis = null

        try {
            cameraProvider?.unbindAll()
        } catch (_: Exception) {
            // Safe cleanup when lifecycle is already tearing down.
        }
        cameraProvider = null
        boundLifecycleOwner = null

        _latestFrame.value = null
        _sessionState.value = AppSessionState.IDLE

        // Serialize native NCNN handle release onto the single-threaded vision dispatcher
        // so it strictly runs after any in-flight frame finishes.
        pipelineScope.launch(visionDispatcher) {
            detector.release()
        }
    }

    /**
     * Synchronous Join helper releasing CameraX on Main thread and awaiting native NCNN
     * handle release on the single-threaded vision dispatcher.
     */
    suspend fun stopAndJoin() {
        withContext(Dispatchers.Main.immediate) {
            starting.set(false)
            running.set(false)
            imageAnalysis?.clearAnalyzer()
            imageAnalysis = null
            try {
                cameraProvider?.unbindAll()
            } catch (_: Exception) {
                // Safe cleanup.
            }
            cameraProvider = null
            boundLifecycleOwner = null
            _latestFrame.value = null
            _sessionState.value = AppSessionState.IDLE
        }
        withContext(visionDispatcher) {
            detector.release()
        }
    }

    fun shutdown() {
        stop()
        pipelineScope.launch(visionDispatcher) {
            detector.release()
            pipelineScope.cancel()
        }
    }

    companion object {
        val TARGET_ANALYSIS_SIZE: Size = Size(640, 480)
        private const val FPS_WINDOW_SIZE: Int = 6
    }
}
