 ى package com.visionassist.ai.navigation

import com.visionassist.ai.audio.AudioPriorityManager
import com.visionassist.ai.core.DestinationCandidate
import com.visionassist.ai.core.VoiceLocaleConfig
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.atomic.AtomicInteger

data class WalkingStepCue(
    val instruction: String,
    val distanceMeters: Double,
    val steps: Int
)

interface NavigationEngine {
    val isNavigating: StateFlow<Boolean>
    val activeDestination: StateFlow<DestinationCandidate?>

    suspend fun resolveDestination(spokenQuery: String): DestinationCandidate?
    fun startNavigation(destination: DestinationCandidate)
    fun startNavigation(destinationName: String) {
        val cleaned = destinationName.trim()
        startNavigation(
            DestinationCandidate(
                spokenQuery = cleaned,
                resolvedName = cleaned,
                latitude = 0.0,
                longitude = 0.0
            )
        )
    }

    /**
     * Emits a routine normal-priority walking cue (<= 12 words) into AudioPriorityManager.
     * Used in Slice 2 to verify end-to-end voice->nav->audio priority arbitration without GPS/Maps.
     */
    fun emitSimulatedNextCue(): String?

    /**
     * Repeats the current turn-by-turn walking step cue into AudioPriorityManager (FR-02 Repeat).
     */
    fun repeatCurrentCue(): String? = emitSimulatedNextCue()

    fun stopNavigation()
}

/**
 * Slice 2 mock/stub NavigationEngine echoing a simulated resolved destination candidate and
 * normal-priority walking cues without Google Maps APIs, Retrofit, or GPS (reserved for Slice 3).
 */
class Slice2StubNavigationEngine(
    private val audioPriorityManager: AudioPriorityManager,
    private val localeConfig: VoiceLocaleConfig = VoiceLocaleConfig.EN_US
) : NavigationEngine {

    private val _isNavigating = MutableStateFlow(false)
    override val isNavigating: StateFlow<Boolean> = _isNavigating.asStateFlow()

    private val _activeDestination = MutableStateFlow<DestinationCandidate?>(null)
    override val activeDestination: StateFlow<DestinationCandidate?> = _activeDestination.asStateFlow()

    private val cueIndex = AtomicInteger(0)

    override suspend fun resolveDestination(spokenQuery: String): DestinationCandidate? {
        val cleaned = spokenQuery.trim().replace(Regex("\\s+"), " ")
        if (cleaned.length < 2) {
            return null
        }
        val formatted = cleaned.split(" ").joinToString(" ") { word ->
            word.replaceFirstChar { ch ->
                if (ch.isLowerCase()) ch.titlecase(localeConfig.activeLocale) else ch.toString()
            }
        }
        return DestinationCandidate(
            spokenQuery = cleaned,
            resolvedName = formatted,
            latitude = SIMULATED_LAT,
            longitude = SIMULATED_LNG
        )
    }

    override fun startNavigation(destination: DestinationCandidate) {
        _activeDestination.value = destination
        _isNavigating.value = true
        cueIndex.set(0)
        val initialCue = localeConfig.formatSimulatedNavigationCue(
            destinationName = destination.resolvedName,
            steps = 20
        )
        audioPriorityManager.enqueueNavigationCue(initialCue)
    }

    override fun emitSimulatedNextCue(): String? {
        val destination = _activeDestination.value
        val cue = if (destination != null) {
            val cues = listOf(
                localeConfig.formatSimulatedNavigationCue(destination.resolvedName, 15),
                "Turn left in 12 steps.",
                "Continue straight 18 steps ahead.",
                "Turn right in 10 steps toward ${destination.resolvedName}."
            )
            cues[cueIndex.getAndIncrement() % cues.size]
        } else {
            val demoCues = listOf(
                "Turn left in 12 steps.",
                "Continue straight for 20 steps.",
                "Turn right in 8 steps."
            )
            demoCues[cueIndex.getAndIncrement() % demoCues.size]
        }
        audioPriorityManager.enqueueNavigationCue(cue)
        return cue
    }

    override fun stopNavigation() {
        _isNavigating.value = false
        _activeDestination.value = null
        cueIndex.set(0)
    }

    companion object {
        private const val SIMULATED_LAT: Double = 30.0444
        private const val SIMULATED_LNG: Double = 31.2357
    }
}

/**
 * No-op stub retained for Slice 1 compatibility or isolated unit tests.
 */
class NoOpNavigationEngine : NavigationEngine {
    private val _isNavigating = MutableStateFlow(false)
    override val isNavigating: StateFlow<Boolean> = _isNavigating.asStateFlow()

    private val _activeDestination = MutableStateFlow<DestinationCandidate?>(null)
    override val activeDestination: StateFlow<DestinationCandidate?> = _activeDestination.asStateFlow()

    override suspend fun resolveDestination(spokenQuery: String): DestinationCandidate? = null
    override fun startNavigation(destination: DestinationCandidate) = Unit
    override fun emitSimulatedNextCue(): String? = null
    override fun stopNavigation() = Unit
}
