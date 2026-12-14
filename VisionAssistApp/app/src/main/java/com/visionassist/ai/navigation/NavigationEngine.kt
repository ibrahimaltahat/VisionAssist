package com.visionassist.ai.navigation

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class WalkingStepCue(
    val instruction: String,
    val distanceMeters: Double,
    val steps: Int
)

interface NavigationEngine {
    val isNavigating: StateFlow<Boolean>

    fun startNavigation(destinationName: String)
    fun stopNavigation()
}

/**
 * Slice 1 no-op stub for Navigation Engine (GPS & Google Maps Directions implemented in Slice 3).
 */
class NoOpNavigationEngine : NavigationEngine {
    private val _isNavigating = MutableStateFlow(false)
    override val isNavigating: StateFlow<Boolean> = _isNavigating.asStateFlow()

    override fun startNavigation(destinationName: String) = Unit
    override fun stopNavigation() = Unit
}
