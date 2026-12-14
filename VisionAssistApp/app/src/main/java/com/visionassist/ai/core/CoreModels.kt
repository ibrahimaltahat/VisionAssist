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
    AUDIO,
    GPS,
    NETWORK,
    MAPS_API,
    SERVICE
}

enum class OperatingMode {
    IDLE,
    FULL_ASSIST,
    AUDIO_GPS_ONLY,
    LOCAL_VISION_ONLY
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
    val locationPermissionRequiredPrompt: String = "Location permission is required for walking navigation.",
    val mapsApiKeyMissingPrompt: String = "Maps API key missing. Navigation unavailable.",
    val gpsUnavailablePrompt: String = "GPS signal lost. Attempting to reconnect.",
    val networkUnavailablePrompt: String = "Network connection lost. Attempting to reconnect.",
    val mapsApiUnavailablePrompt: String = "Maps service unavailable. Attempting to reconnect.",
    val serviceRecoveredPrompt: String = "Navigation connection restored.",
    val retryOrStopNavigationPrompt: String = "Say Retry or Stop Navigation",
    val retryingNavigationPrompt: String = "Retrying navigation connection.",
    val noWalkingRoutePrompt: String = "No walking route found. Say another place name.",
    val reroutingPrompt: String = "Off route. Recalculating walking path.",
    val audioGpsOnlyModePrompt: String = "Obstacle detection unavailable. Continuing audio GPS navigation.",
    val localVisionOnlyModePrompt: String = "Navigation stopped. Local obstacle alerts remain active.",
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

    val outageRecoveryGrammar: List<String>
        get() = listOf("retry", "stop", "stop navigation", "cancel", UNKNOWN_GRAMMAR_TOKEN)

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

    /**
     * Formats a concise walking turn-by-turn cue strictly capped at <= 12 words (FR-08, NFR-02),
     * always preserving the step count suffix inside the 12-word budget.
     */
    fun formatWalkingStepCue(cleanInstruction: String, remainingSteps: Int, maxWords: Int = 12): String {
        val safeSteps = remainingSteps.coerceAtLeast(1)
        val stepUnit = if (safeSteps == 1) "step" else "steps"
        val cleaned = cleanInstruction
            .trim()
            .replace(Regex("\\s+"), " ")
            .trimEnd('.', ',', ';', ':')

        if (cleaned.isEmpty()) {
            return "Continue straight for $safeSteps $stepUnit"
        }

        val words = cleaned.split(" ").filter { it.isNotEmpty() }
        val firstLower = words.first().lowercase(activeLocale)
        val preposition = when (firstLower) {
            "head", "walk", "continue", "proceed", "go", "follow" -> "for"
            else -> "in"
        }
        val suffixWords = listOf(preposition, safeSteps.toString(), stepUnit)
        val maxPrefixWords = (maxWords - suffixWords.size).coerceAtLeast(1)
        val prefix = words.take(maxPrefixWords).joinToString(" ")
        return "$prefix $preposition $safeSteps $stepUnit"
    }

    companion object {
        const val UNKNOWN_GRAMMAR_TOKEN: String = "[unk]"
        val EN_US: VoiceLocaleConfig = VoiceLocaleConfig()
    }
}
