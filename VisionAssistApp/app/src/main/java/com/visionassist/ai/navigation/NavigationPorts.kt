package com.visionassist.ai.navigation

import com.visionassist.ai.core.DestinationCandidate
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

/**
 * Pure Kotlin geographic coordinate in WGS-84 degrees (transient in-memory only, NFR-05).
 */
data class GeoPoint(
    val latitude: Double,
    val longitude: Double
)

/**
 * Transient in-memory GPS reading emitted by Android Location Service (FR-06, TECH_SPEC Item 6).
 */
data class LocationFix(
    val latitude: Double,
    val longitude: Double,
    val accuracyMeters: Float,
    val timestampMs: Long
) {
    fun toGeoPoint(): GeoPoint = GeoPoint(latitude, longitude)
}

/**
 * Single walking step parsed from Google Maps Directions API (FR-07, FR-08, UC-05).
 */
data class RouteStep(
    val index: Int,
    val instruction: String,
    val maneuver: String?,
    val distanceMeters: Double,
    val initialSteps: Int,
    val startLocation: GeoPoint,
    val endLocation: GeoPoint,
    val polylinePoints: List<GeoPoint> = emptyList()
)

/**
 * Transient active walking route kept exclusively in device memory for the active session (NFR-05).
 */
data class WalkingRoute(
    val destination: DestinationCandidate,
    val origin: GeoPoint,
    val overviewPolylinePoints: List<GeoPoint>,
    val steps: List<RouteStep>,
    val totalDistanceMeters: Double,
    val totalSteps: Int
)

/**
 * Deterministic result contract for Google Geocoding & Directions API calls.
 */
sealed interface MapsApiResult<out T> {
    data class Success<T>(val data: T) : MapsApiResult<T>
    data object ZeroResults : MapsApiResult<Nothing>
    data class ApiKeyMissing(val message: String) : MapsApiResult<Nothing>
    data class NetworkError(val message: String) : MapsApiResult<Nothing>
    data class ApiError(val status: String, val message: String) : MapsApiResult<Nothing>
}

/**
 * Pure Kotlin port abstracting Google Geocoding API and Directions API (walking mode).
 */
interface MapsApiPort {
    val hasApiKey: Boolean
    suspend fun geocodeDestination(query: String): MapsApiResult<DestinationCandidate>
    suspend fun geocodeDestination(
        query: String,
        userLocation: GeoPoint?
    ): MapsApiResult<DestinationCandidate> = geocodeDestination(query)
    suspend fun fetchWalkingRoute(
        origin: GeoPoint,
        destination: DestinationCandidate
    ): MapsApiResult<WalkingRoute>
}

/**
 * Stream events from Android Location Service (GPS).
 */
sealed interface LocationUpdate {
    data class Fix(val fix: LocationFix) : LocationUpdate
    data class ProviderUnavailable(val reason: String) : LocationUpdate
    data class PermissionDenied(val reason: String) : LocationUpdate
}

/**
 * Pure Kotlin port abstracting FusedLocationProviderClient for deterministic JUnit 5 testing.
 */
interface LocationPort {
    suspend fun getCurrentLocation(timeoutMs: Long = DEFAULT_ORIGIN_TIMEOUT_MS): LocationFix?
    fun locationUpdates(): Flow<LocationUpdate>

    companion object {
        const val DEFAULT_ORIGIN_TIMEOUT_MS: Long = 8_000L
    }
}

/**
 * Pure Kotlin port abstracting real-time ConnectivityManager network availability monitoring.
 */
interface NetworkMonitorPort {
    val isNetworkAvailable: StateFlow<Boolean>
    fun startMonitoring()
    fun stopMonitoring()
}

/**
 * Pure Kotlin port supplying the rear camera's True-North heading in degrees [0.0, 360.0),
 * or null when sensors are unavailable / not yet stabilized (NFR-05: transient in-memory only).
 */
interface HeadingPort {
    val currentHeadingDegrees: StateFlow<Double?>
    fun start()
    fun updateLocationForDeclination(point: GeoPoint) = Unit
    fun stop()
}

object NoOpHeadingPort : HeadingPort {
    private val empty = kotlinx.coroutines.flow.MutableStateFlow<Double?>(null)
    override val currentHeadingDegrees: StateFlow<Double?> = empty
    override fun start() = Unit
    override fun stop() = Unit
}
