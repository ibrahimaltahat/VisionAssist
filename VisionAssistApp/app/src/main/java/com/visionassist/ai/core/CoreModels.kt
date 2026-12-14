package com.visionassist.ai.core

import java.util.Locale

enum class SpatialZone {
    LEFT,
    CENTER,
    RIGHT
}

enum class ProximityLevel {
    IMMEDIATE,
    NEAR,
    FAR
}

data class BoundingBox(
    val xMin: Float,
    val yMin: Float,
    val xMax: Float,
    val yMax: Float
) {
    val xCenter: Float
        get() = (xMin + xMax) / 2.0f

    val widthRatio: Float
        get() = (xMax - xMin).coerceAtLeast(0.0f)

    val heightRatio: Float
        get() = (yMax - yMin).coerceAtLeast(0.0f)

    val yBottom: Float
        get() = yMax

    val proximityScore: Float
        get() = maxOf(heightRatio, yBottom)
}

data class DetectedObstacle(
    val classId: Int,
    val label: String,
    val confidence: Float,
    val boundingBox: BoundingBox,
    val spatialZone: SpatialZone,
    val proximityLevel: ProximityLevel,
    val proximityScore: Float
)

data class VisionFrameResult(
    val timestampMs: Long,
    val ncnnInferenceMs: Double,
    val totalPipelineMs: Double,
    val obstacles: List<DetectedObstacle>,
    val topObstacle: DetectedObstacle? = obstacles.firstOrNull(),
    val measuredFps: Double = 0.0,
    val targetFps: Int = 5
)

enum class FaultSource {
    CAMERA,
    YOLO_MODEL,
    YOLO_INFERENCE,
    PERMISSION,
    THERMAL,
    VOICE,
    NAVIGATION,
    AUDIO
}

enum class FaultSeverity {
    INFO,
    WARNING,
    ERROR
}

data class FaultEvent(
    val timestampMs: Long,
    val source: FaultSource,
    val severity: FaultSeverity,
    val message: String,
    val recoverable: Boolean = true
)

enum class AppSessionState {
    IDLE,
    LISTENING,
    CONFIRMING,
    NAVIGATING,
    VISION_ACTIVE,
    FAULT
}

/**
 * Centralized locale and spoken-prompt configuration (TECH_SPEC Item 4 & Item 15).
 * Keeps all spoken phrases decoupled from module logic for future localization.
 */
data class VoiceLocaleConfig(
    val activeLocale: Locale = Locale.US,
    val languageTag: String = "en-US",
    val wakePhrase: String = "hey vision",
    val readyPrompt: String = "VisionAssist is ready",
    val safetyDisclaimer: String = "Alerts assist your awareness only; stay cautious while walking.",
    val destinationPrompt: String = "Where would you like to go?",
    val confirmationPrompt: String = "Is this destination correct? Say Yes or No.",
    val navigationStoppedPrompt: String = "Navigation stopped",
    val arrivedPrompt: String = "You have arrived to your destination",
    val cameraPermissionRequiredPrompt: String = "Camera permission is required for obstacle alerts.",
    val visionFaultPrompt: String = "Obstacle detection unavailable.",
    val confirmKeywords: Set<String> = setOf("yes", "confirm", "correct"),
    val rejectKeywords: Set<String> = setOf("no", "wrong"),
    val cancelKeywords: Set<String> = setOf("cancel", "stop", "stop navigation"),
    val retryKeywords: Set<String> = setOf("retry", "try again"),
    val repeatKeywords: Set<String> = setOf("repeat")
) {
    fun formatObstacleWarning(obstacle: DetectedObstacle): String {
        val zoneWord = when (obstacle.spatialZone) {
            SpatialZone.LEFT -> "left"
            SpatialZone.CENTER -> "center"
            SpatialZone.RIGHT -> "right"
        }
        val capitalizedLabel = obstacle.label.replaceFirstChar { ch ->
            if (ch.isLowerCase()) ch.titlecase(activeLocale) else ch.toString()
        }
        return "$capitalizedLabel ahead $zoneWord"
    }

    companion object {
        val EN_US: VoiceLocaleConfig = VoiceLocaleConfig()
    }
}
