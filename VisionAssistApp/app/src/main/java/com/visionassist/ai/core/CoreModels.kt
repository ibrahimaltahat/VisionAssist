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
    LISTENING_WAKE_WORD,
    CAPTURING_DESTINATION,
    CONFIRMING,
    ACTIVE_SESSION,
    LISTENING,
    NAVIGATING,
    VISION_ACTIVE,
    FAULT
}

/**
 * Pure JVM monotonic clock abstraction for deterministic timing in tests and production.
 */
fun interface Clock {
    fun nowMs(): Long
}

object MonotonicClock : Clock {
    override fun nowMs(): Long = System.nanoTime() / 1_000_000L
}

data class DestinationCandidate(
    val spokenQuery: String,
    val resolvedName: String,
    val latitude: Double,
    val longitude: Double
)

/**
 * Centralized locale and spoken-prompt configuration (TECH_SPEC Item 4 & Item 15).
 * Keeps all spoken phrases and keyword matchers decoupled from module logic for future localization.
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
    val noActiveSessionPrompt: String = "No active navigation session",
    val arrivedPrompt: String = "You have arrived to your destination",
    val micPermissionRequiredPrompt: String = "Microphone permission is required to activate voice control.",
    val cameraPermissionRequiredPrompt: String = "Camera permission is required for obstacle alerts.",
    val visionFaultPrompt: String = "Obstacle detection unavailable.",
    val initFailurePrompt: String = "Initialization failed. Say Retry or Exit.",
    val voskFaultPrompt: String = "Voice engine unavailable. Say Retry or Exit.",
    val repeatDestinationPrompt: String = "I did not catch that. Please repeat your destination.",
    val destinationNotFoundPrompt: String = "Destination not found. Please say another place name.",
    val destinationAbortedPrompt: String = "Could not recognize destination. Returning to standby.",
    val repeatConfirmationPrompt: String = "Please say Yes, No, or Cancel.",
    val confirmationAbortedPrompt: String = "Destination confirmation cancelled. Returning to standby.",
    val repeatStopCommandPrompt: String = "Command unclear. Say Stop navigation or Cancel.",
    val stopCommandAbortedPrompt: String = "Continuing active session.",
    val cancelledPrompt: String = "Request cancelled.",
    val destinationRejectedPrompt: String = "Destination discarded. Where would you like to go?",
    val sessionStartedPrompt: String = "Starting guidance and obstacle detection.",
    val exitingPrompt: String = "Exiting VisionAssist.",
    val confirmKeywords: Set<String> = setOf("yes", "confirm", "correct"),
    val rejectKeywords: Set<String> = setOf("no", "wrong"),
    val stopNavigationKeywords: Set<String> = setOf("stop navigation"),
    val cancelKeywords: Set<String> = setOf("cancel", "stop", "stop navigation"),
    val retryKeywords: Set<String> = setOf("retry", "try again"),
    val repeatKeywords: Set<String> = setOf("repeat"),
    val exitKeywords: Set<String> = setOf("exit", "quit")
) {
    val passiveWakeWordGrammar: List<String>
        get() = listOf(wakePhrase, UNKNOWN_GRAMMAR_TOKEN)

    val activeCommandGrammar: List<String>
        get() = listOf("stop navigation", "cancel", "retry", "repeat", UNKNOWN_GRAMMAR_TOKEN)

    val faultRecoveryGrammar: List<String>
        get() = listOf("retry", "exit", "cancel", UNKNOWN_GRAMMAR_TOKEN)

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

    fun formatDestinationAnnouncement(destinationName: String): String {
        return "Destination $destinationName."
    }

    fun formatSimulatedNavigationCue(destinationName: String, steps: Int): String {
        return "Walk straight $steps steps toward $destinationName."
    }

    companion object {
        const val UNKNOWN_GRAMMAR_TOKEN: String = "[unk]"
        val EN_US: VoiceLocaleConfig = VoiceLocaleConfig()
    }
}
