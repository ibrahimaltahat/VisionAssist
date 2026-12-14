package com.visionassist.ai.audio

import com.visionassist.ai.core.DetectedObstacle

enum class AudioPriority {
    HIGH_OBSTACLE,
    NORMAL_NAVIGATION,
    SYSTEM
}

interface AudioPriorityManager {
    fun announceObstacle(obstacle: DetectedObstacle)
    fun enqueueNavigationCue(cue: String)
    fun announceSystemPrompt(prompt: String)
    fun clearAndStop()
}

/**
 * Slice 1 no-op stub for Audio Priority Manager (Android TTS & haptic fallback implemented in Slice 2).
 */
class NoOpAudioPriorityManager : AudioPriorityManager {
    override fun announceObstacle(obstacle: DetectedObstacle) = Unit
    override fun enqueueNavigationCue(cue: String) = Unit
    override fun announceSystemPrompt(prompt: String) = Unit
    override fun clearAndStop() = Unit
}
