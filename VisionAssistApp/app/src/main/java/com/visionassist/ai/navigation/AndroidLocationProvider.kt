package com.visionassist.ai.navigation

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationManager
import android.os.Looper
import androidx.core.content.ContextCompat
import com.google.android.gms.location.FusedLocationProviderClient
import com.google.android.gms.location.LocationAvailability
import com.google.android.gms.location.LocationCallback
import com.google.android.gms.location.LocationRequest
import com.google.android.gms.location.LocationResult
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import com.google.android.gms.tasks.CancellationTokenSource
import com.visionassist.ai.core.Clock
import com.visionassist.ai.core.MonotonicClock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

/**
 * Pure-JVM debouncer for Google Play Services [LocationAvailability] callbacks.
 *
 * Play Services commonly emits transient `isLocationAvailable == false` callbacks immediately
 * upon subscribing or during brief indoor/urban GNSS flickers. Emitting a GPS outage on every
 * transient callback causes a cancel -> recover -> re-subscribe TTS loop.
 *
 * This helper:
 * - Emits immediately (once per outage episode) if device-level location services are turned off.
 * - Debounces `isAvailable == false` while system location is enabled for [sustainedUnavailableMs].
 * - Cancels any pending outage timer and marks recovered on `isAvailable == true` or any real fix.
 */
internal class LocationAvailabilityDebouncer(
    private val scope: CoroutineScope,
    private val sustainedUnavailableMs: Long = SUSTAINED_UNAVAILABLE_MS,
    private val onSustainedUnavailable: () -> Unit
) {
    private val lock = Any()
    private var unavailableTimerJob: Job? = null
    private var outageEmitted: Boolean = false
    private var currentlyUnavailable: Boolean = false
    private var timerGeneration: Long = 0L

    fun onLocationAvailability(
        isAvailable: Boolean,
        isSystemLocationEnabled: Boolean
    ) {
        if (!isSystemLocationEnabled) {
            var jobToCancel: Job? = null
            var shouldEmit = false
            synchronized(lock) {
                currentlyUnavailable = true
                timerGeneration++
                jobToCancel = unavailableTimerJob
                unavailableTimerJob = null
                if (!outageEmitted) {
                    outageEmitted = true
                    shouldEmit = true
                }
            }
            jobToCancel?.cancel()
            if (shouldEmit) {
                onSustainedUnavailable()
            }
            return
        }

        if (isAvailable) {
            val jobToCancel = synchronized(lock) {
                currentlyUnavailable = false
                outageEmitted = false
                timerGeneration++
                val existing = unavailableTimerJob
                unavailableTimerJob = null
                existing
            }
            jobToCancel?.cancel()
            return
        }

        // !isAvailable while system location is enabled: wait sustainedUnavailableMs before
        // declaring an outage unless an active timer is already running or outage was emitted.
        val jobToStart: Job? = synchronized(lock) {
            currentlyUnavailable = true
            val existing = unavailableTimerJob
            if (outageEmitted || (existing != null && !existing.isCompleted)) {
                null
            } else {
                val token = ++timerGeneration
                val job = scope.launch(start = CoroutineStart.LAZY) {
                    delay(sustainedUnavailableMs)
                    val shouldEmit = synchronized(lock) {
                        if (currentlyUnavailable && !outageEmitted && timerGeneration == token && isActive) {
                            outageEmitted = true
                            unavailableTimerJob = null
                            true
                        } else {
                            false
                        }
                    }
                    if (shouldEmit) {
                        onSustainedUnavailable()
                    }
                }
                unavailableTimerJob = job
                job
            }
        }
        jobToStart?.start()
    }

    fun onFixReceived() {
        val jobToCancel = synchronized(lock) {
            currentlyUnavailable = false
            outageEmitted = false
            timerGeneration++
            val existing = unavailableTimerJob
            unavailableTimerJob = null
            existing
        }
        jobToCancel?.cancel()
    }

    fun cancel() {
        val jobToCancel = synchronized(lock) {
            currentlyUnavailable = false
            timerGeneration++
            val existing = unavailableTimerJob
            unavailableTimerJob = null
            existing
        }
        jobToCancel?.cancel()
    }

    companion object {
        const val SUSTAINED_UNAVAILABLE_MS: Long = 12_000L
    }
}

/**
 * Android Play Services FusedLocationProviderClient adapter implementing LocationPort
 * strictly per TECH_SPEC Item 6, FR-06, and NFR-05 (transient in-memory fixes only):
 * - Priority.PRIORITY_HIGH_ACCURACY
 * - Update interval 2000 ms, min interval 1000 ms, min distance 2.0f m
 * - Rejects fixes where accuracy > 20.0f meters.
 */
class AndroidLocationProvider(
    private val context: Context,
    private val fusedClient: FusedLocationProviderClient =
        LocationServices.getFusedLocationProviderClient(context.applicationContext),
    private val clock: Clock = MonotonicClock
) : LocationPort {

    private fun hasLocationPermission(): Boolean {
        val fine = ContextCompat.checkSelfPermission(
            context.applicationContext,
            Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
        val coarse = ContextCompat.checkSelfPermission(
            context.applicationContext,
            Manifest.permission.ACCESS_COARSE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
        return fine || coarse
    }

    private fun isSystemLocationEnabled(): Boolean = try {
        val locationManager =
            context.applicationContext.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
        locationManager?.isLocationEnabled ?: true
    } catch (_: Exception) {
        true
    }

    @SuppressLint("MissingPermission")
    override suspend fun getCurrentLocation(timeoutMs: Long): LocationFix? {
        if (!hasLocationPermission() || !isSystemLocationEnabled()) {
            return null
        }

        val immediate = withTimeoutOrNull(timeoutMs / 2L) {
            fetchSingleHighAccuracyFix()
        }
        if (immediate != null && immediate.accuracyMeters <= RouteProgressTracker.MAX_ACCEPTED_GPS_ACCURACY_METERS) {
            return immediate
        }

        // Fallback: collect first valid high-accuracy update using a zero-distance request
        // so standing still during initial acquisition does not stall waiting for 2m movement.
        return withTimeoutOrNull(timeoutMs) {
            streamLocationUpdates(buildSingleFixLocationRequest())
                .filterIsInstance<LocationUpdate.Fix>()
                .firstOrNull { update ->
                    update.fix.accuracyMeters <= RouteProgressTracker.MAX_ACCEPTED_GPS_ACCURACY_METERS
                }?.fix
        }
    }

    @SuppressLint("MissingPermission")
    private suspend fun fetchSingleHighAccuracyFix(): LocationFix? =
        suspendCancellableCoroutine { continuation ->
            val tokenSource = CancellationTokenSource()
            continuation.invokeOnCancellation { tokenSource.cancel() }

            try {
                fusedClient.getCurrentLocation(Priority.PRIORITY_HIGH_ACCURACY, tokenSource.token)
                    .addOnSuccessListener { location ->
                        if (continuation.isActive) {
                            continuation.resume(location?.toLocationFix(clock.nowMs()))
                        }
                    }
                    .addOnFailureListener {
                        if (continuation.isActive) {
                            continuation.resume(null)
                        }
                    }
                    .addOnCanceledListener {
                        if (continuation.isActive) {
                            continuation.resume(null)
                        }
                    }
            } catch (_: SecurityException) {
                if (continuation.isActive) {
                    continuation.resume(null)
                }
            } catch (_: Exception) {
                if (continuation.isActive) {
                    continuation.resume(null)
                }
            }
        }

    @SuppressLint("MissingPermission")
    override fun locationUpdates(): Flow<LocationUpdate> =
        streamLocationUpdates(buildLocationRequest())

    @SuppressLint("MissingPermission")
    private fun streamLocationUpdates(request: LocationRequest): Flow<LocationUpdate> = callbackFlow {
        if (!hasLocationPermission()) {
            trySend(LocationUpdate.PermissionDenied("Location permission not granted."))
            close()
            return@callbackFlow
        }

        if (!isSystemLocationEnabled()) {
            trySend(LocationUpdate.ProviderUnavailable("Device location services are turned off."))
            close()
            return@callbackFlow
        }

        val debouncer = LocationAvailabilityDebouncer(
            scope = this,
            sustainedUnavailableMs = SUSTAINED_UNAVAILABLE_MS
        ) {
            trySend(
                LocationUpdate.ProviderUnavailable(
                    "Android GPS location unavailable for ${SUSTAINED_UNAVAILABLE_MS / 1000L}s."
                )
            )
        }

        val callback = object : LocationCallback() {
            override fun onLocationResult(result: LocationResult) {
                for (location in result.locations) {
                    debouncer.onFixReceived()
                    trySend(LocationUpdate.Fix(location.toLocationFix(clock.nowMs())))
                }
            }

            override fun onLocationAvailability(availability: LocationAvailability) {
                debouncer.onLocationAvailability(
                    isAvailable = availability.isLocationAvailable,
                    isSystemLocationEnabled = isSystemLocationEnabled()
                )
            }
        }

        try {
            fusedClient.requestLocationUpdates(request, callback, Looper.getMainLooper())
                .addOnFailureListener { e ->
                    debouncer.cancel()
                    trySend(
                        LocationUpdate.ProviderUnavailable(
                            e.message ?: "Failed to subscribe to location updates."
                        )
                    )
                    close()
                }
        } catch (se: SecurityException) {
            debouncer.cancel()
            trySend(LocationUpdate.PermissionDenied(se.message ?: "Location permission denied."))
            close()
            return@callbackFlow
        } catch (e: Exception) {
            debouncer.cancel()
            trySend(LocationUpdate.ProviderUnavailable(e.message ?: "Location service error."))
            close()
            return@callbackFlow
        }

        awaitClose {
            debouncer.cancel()
            try {
                fusedClient.removeLocationUpdates(callback)
            } catch (_: Exception) {
                // Safe GPS release on cancellation/Join.
            }
        }
    }

    private fun Location.toLocationFix(nowMs: Long): LocationFix = LocationFix(
        latitude = latitude,
        longitude = longitude,
        accuracyMeters = if (hasAccuracy()) accuracy else Float.MAX_VALUE,
        timestampMs = nowMs
    )

    companion object {
        const val UPDATE_INTERVAL_MS: Long = 2_000L
        const val MIN_UPDATE_INTERVAL_MS: Long = 1_000L
        const val MIN_UPDATE_DISTANCE_METERS: Float = 2.0f
        const val SUSTAINED_UNAVAILABLE_MS: Long =
            LocationAvailabilityDebouncer.SUSTAINED_UNAVAILABLE_MS

        fun buildLocationRequest(): LocationRequest =
            LocationRequest.Builder(Priority.PRIORITY_HIGH_ACCURACY, UPDATE_INTERVAL_MS)
                .setMinUpdateIntervalMillis(MIN_UPDATE_INTERVAL_MS)
                .setMinUpdateDistanceMeters(MIN_UPDATE_DISTANCE_METERS)
                .setWaitForAccurateLocation(false)
                .build()

        internal fun buildSingleFixLocationRequest(): LocationRequest =
            LocationRequest.Builder(Priority.PRIORITY_HIGH_ACCURACY, MIN_UPDATE_INTERVAL_MS)
                .setMinUpdateIntervalMillis(MIN_UPDATE_INTERVAL_MS)
                .setMinUpdateDistanceMeters(0f)
                .setWaitForAccurateLocation(false)
                .build()
    }
}
