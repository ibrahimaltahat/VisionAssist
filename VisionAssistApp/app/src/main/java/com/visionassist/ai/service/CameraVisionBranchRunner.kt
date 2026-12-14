package com.visionassist.ai.service

import androidx.camera.view.PreviewView
import androidx.lifecycle.LifecycleOwner
import com.visionassist.ai.core.AppSessionState
import com.visionassist.ai.vision.CameraVisionPipeline
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext

/**
 * Adapter binding CameraVisionPipeline into SessionOrchestrator Branch 2 (Figure 3).
 * Runs CameraX on the active LifecycleOwner (preferring VisionAssistForegroundService so
 * obstacle detection survives screen lock and backgrounding) and releases CameraX + NCNN
 * synchronously during Join.
 */
class CameraVisionBranchRunner(
    private val visionPipeline: CameraVisionPipeline,
    private val lifecycleOwnerProvider: () -> LifecycleOwner?,
    private val previewViewProvider: () -> PreviewView?
) : VisionBranchRunner {

    override suspend fun runVision() {
        val owner = lifecycleOwnerProvider()
            ?: throw IllegalStateException("No LifecycleOwner available to bind CameraX.")

        withContext(Dispatchers.Main.immediate) {
            visionPipeline.start(owner, previewViewProvider())
        }

        // Stay active until cancelled by Join OR until Vision pipeline enters FAULT state.
        visionPipeline.sessionState.first { state ->
            state == AppSessionState.FAULT
        }
    }

    override suspend fun releaseVisionResources() {
        visionPipeline.stopAndJoin()
    }
}
