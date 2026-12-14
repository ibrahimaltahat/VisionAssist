package com.visionassist.ai.navigation

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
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
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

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

    @SuppressLint("MissingPermission")
    override suspend fun getCurrentLocation(timeoutMs: Long): LocationFix? {
        if (!hasLocationPermission()) {
            return null
        }

        val immediate = withTimeoutOrNull(timeoutMs / 2L) {
            fetchSingleHighAccuracyFix()
        }
        if (immediate != null && immediate.accuracyMeters <= RouteProgressTracker.MAX_ACCEPTED_GPS_ACCURACY_METERS) {
            return immediate
        }

        // Fallback: collect first valid high-accuracy update within remaining timeout.
        return withTimeoutOrNull(timeoutMs) {
            locationUpdates()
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
    override fun locationUpdates(): Flow<LocationUpdate> = callbackFlow {
        if (!hasLocationPermission()) {
            trySend(LocationUpdate.PermissionDenied("Location permission not granted."))
            close()
            return@callbackFlow
        }

        val request = buildLocationRequest()
        val callback = object : LocationCallback() {
            override fun onLocationResult(result: LocationResult) {
                for (location in result.locations) {
                    trySend(LocationUpdate.Fix(location.toLocationFix(clock.nowMs())))
                }
            }

            override fun onLocationAvailability(availability: LocationAvailability) {
                if (!availability.isLocationAvailable) {
                    trySend(LocationUpdate.ProviderUnavailable("Android GPS location unavailable."))
                }
            }
        }

        try {
            fusedClient.requestLocationUpdates(request, callback, Looper.getMainLooper())
                .addOnFailureListener { e ->
                    trySend(
                        LocationUpdate.ProviderUnavailable(
                            e.message ?: "Failed to subscribe to location updates."
                        )
                    )
                }
        } catch (se: SecurityException) {
            trySend(LocationUpdate.PermissionDenied(se.message ?: "Location permission denied."))
            close()
            return@callbackFlow
        } catch (e: Exception) {
            trySend(LocationUpdate.ProviderUnavailable(e.message ?: "Location service error."))
            close()
            return@callbackFlow
        }

        awaitClose {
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

        fun buildLocationRequest(): LocationRequest =
            LocationRequest.Builder(Priority.PRIORITY_HIGH_ACCURACY, UPDATE_INTERVAL_MS)
                .setMinUpdateIntervalMillis(MIN_UPDATE_INTERVAL_MS)
                .setMinUpdateDistanceMeters(MIN_UPDATE_DISTANCE_METERS)
                .setWaitForAccurateLocation(false)
                .build()
    }
}
