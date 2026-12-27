package com.visionassist.ai.navigation

import com.visionassist.ai.audio.AudioPriorityManager
import com.visionassist.ai.core.DestinationCandidate
import com.visionassist.ai.core.FaultSeverity
import com.visionassist.ai.core.FaultSource
import com.visionassist.ai.core.VoiceLocaleConfig
import com.visionassist.ai.fault.NavigationFaultType
import com.visionassist.ai.fault.PermissionFaultHandler
import com.visionassist.ai.fault.ReconnectionOutcome
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * Production Google Maps Navigation Engine (FR-04, FR-06..FR-09, UC-02, UC-04..UC-06,
 * TECH_SPEC Items 6, 7, 8, 11) backed strictly by pure Kotlin ports and transient in-memory state.
 */
class GoogleMapsNavigationEngine(
    private val mapsApiPort: MapsApiPort,
    private val locationPort: LocationPort,
    private val networkMonitor: NetworkMonitorPort,
    private val audioPriorityManager: AudioPriorityManager,
    private val faultHandler: PermissionFaultHandler,
    private val localeConfig: VoiceLocaleConfig = VoiceLocaleConfig.EN_US,
    private val routeTracker: RouteProgressTracker = RouteProgressTracker(localeConfig),
    private val reconnectDelayMs: Long = PermissionFaultHandler.DEFAULT_RECONNECT_DELAY_MS,
    private val originTimeoutMs: Long = LocationPort.DEFAULT_ORIGIN_TIMEOUT_MS,
    private val headingPort: HeadingPort = NoOpHeadingPort
) : NavigationEngine {

    private val _isNavigating = MutableStateFlow(false)
    override val isNavigating: StateFlow<Boolean> = _isNavigating.asStateFlow()

    private val _activeDestination = MutableStateFlow<DestinationCandidate?>(null)
    override val activeDestination: StateFlow<DestinationCandidate?> = _activeDestination.asStateFlow()

    private val _activeRoute = MutableStateFlow<WalkingRoute?>(null)
    val activeRoute: StateFlow<WalkingRoute?> = _activeRoute.asStateFlow()

    private val _currentStepInstruction = MutableStateFlow("")
    val currentStepInstruction: StateFlow<String> = _currentStepInstruction.asStateFlow()

    private val _remainingSteps = MutableStateFlow(0)
    val remainingSteps: StateFlow<Int> = _remainingSteps.asStateFlow()

    private val _gpsAccuracyMeters = MutableStateFlow<Float?>(null)
    val gpsAccuracyMeters: StateFlow<Float?> = _gpsAccuracyMeters.asStateFlow()

    private val _lastKnownLocation = MutableStateFlow<LocationFix?>(null)
    val lastKnownLocation: StateFlow<LocationFix?> = _lastKnownLocation.asStateFlow()

    private val _isOffRoute = MutableStateFlow(false)
    val isOffRoute: StateFlow<Boolean> = _isOffRoute.asStateFlow()

    private val _arrivedDestination = MutableStateFlow<DestinationCandidate?>(null)
    val arrivedDestination: StateFlow<DestinationCandidate?> = _arrivedDestination.asStateFlow()

    init {
        faultHandler.setMapsApiKeyConfigured(mapsApiPort.hasApiKey)
    }

    /**
     * UC-02 Destination Geocoding via Google Geocoding API (FR-04).
     * Emits a clean audible fault if MAPS_API_KEY is blank or connectivity is unavailable.
     */
    override suspend fun resolveDestination(spokenQuery: String): DestinationCandidate? {
        val cleaned = spokenQuery.trim()
        if (cleaned.length < 2) {
            return null
        }

        if (!mapsApiPort.hasApiKey) {
            val prompt = faultHandler.reportMapsApiKeyMissing()
            audioPriorityManager.announceSystemPrompt(prompt, flush = false)
            return null
        }

        if (faultHandler.simulatedOutageActive.value || !networkMonitor.isNetworkAvailable.value) {
            faultHandler.recordFault(
                source = FaultSource.NETWORK,
                severity = FaultSeverity.ERROR,
                message = "Cannot geocode '$cleaned': network unavailable.",
                recoverable = true
            )
            audioPriorityManager.announceSystemPrompt(localeConfig.networkUnavailablePrompt, flush = false)
            return null
        }

        val userLocation = acquireFastGeocodeBiasLocation()

        return when (val result = mapsApiPort.geocodeDestination(cleaned, userLocation)) {
            is MapsApiResult.Success -> result.data
            MapsApiResult.ZeroResults -> null
            is MapsApiResult.ApiKeyMissing -> {
                val prompt = faultHandler.reportMapsApiKeyMissing(result.message)
                audioPriorityManager.announceSystemPrompt(prompt, flush = false)
                null
            }

            is MapsApiResult.NetworkError -> {
                faultHandler.recordFault(
                    source = FaultSource.NETWORK,
                    severity = FaultSeverity.ERROR,
                    message = "Geocoding network failure: ${result.message}",
                    recoverable = true
                )
                audioPriorityManager.announceSystemPrompt(localeConfig.networkUnavailablePrompt, flush = false)
                null
            }

            is MapsApiResult.ApiError -> {
                faultHandler.recordFault(
                    source = FaultSource.MAPS_API,
                    severity = FaultSeverity.ERROR,
                    message = "Geocoding API error [${result.status}]: ${result.message}",
                    recoverable = true
                )
                audioPriorityManager.announceSystemPrompt(localeConfig.mapsApiUnavailablePrompt, flush = false)
                null
            }
        }
    }

    private suspend fun acquireFastGeocodeBiasLocation(): GeoPoint? {
        if (!faultHandler.locationPermissionGranted.value || faultHandler.simulatedOutageActive.value) {
            return null
        }
        _lastKnownLocation.value?.let { cached ->
            if (cached.latitude.isFinite() && cached.longitude.isFinite()) {
                return cached.toGeoPoint()
            }
        }
        val freshFix = try {
            locationPort.getCurrentLocation(timeoutMs = FAST_GEOCODE_BIAS_TIMEOUT_MS)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
        if (freshFix != null && freshFix.latitude.isFinite() && freshFix.longitude.isFinite()) {
            _lastKnownLocation.value = freshFix
            _gpsAccuracyMeters.value = freshFix.accuracyMeters
            return freshFix.toGeoPoint()
        }
        return null
    }

    override fun startNavigation(destination: DestinationCandidate) {
        _activeDestination.value = destination
        _arrivedDestination.value = null
        _isOffRoute.value = false
        _isNavigating.value = true
    }

    /**
     * Executes Branch 1 (Navigation Loop) of the UML Fork/Join block (Figure 3):
     * 1. Validates API key & location permission.
     * 2. Acquires initial GPS origin with bounded 3-retry reconnection (UC-04).
     * 3. Fetches walking route via Google Directions API with bounded 3-retry reconnection (UC-05).
     * 4. Continuously collects GPS updates, converts distances via round(meters / 0.75),
     *    tracks step advancement (<= 8.0 m), off-route re-routing (> 20.0 m for 10 s, 15 s cooldown),
     *    and 2-consecutive-fix arrival hysteresis (<= 10.0 m) (UC-06).
     */
    suspend fun runNavigationLoop(
        destination: DestinationCandidate,
        onArrived: suspend () -> Unit,
        onOutageAwaitingDecision: suspend (NavigationFaultType) -> Unit
    ) {
        _activeDestination.value = destination
        _arrivedDestination.value = null
        _isOffRoute.value = false
        _isNavigating.value = true

        if (!mapsApiPort.hasApiKey) {
            val prompt = faultHandler.reportMapsApiKeyMissing()
            audioPriorityManager.announceSystemPrompt(prompt, flush = false)
            _isNavigating.value = false
            return
        }

        if (!faultHandler.locationPermissionGranted.value) {
            val prompt = faultHandler.onLocationPermissionResult(false)
                ?: localeConfig.locationPermissionRequiredPrompt
            audioPriorityManager.announceSystemPrompt(prompt, flush = false)
            _isNavigating.value = false
            return
        }

        headingPort.start()
        try {
            val originFix = acquireInitialOrigin(onOutageAwaitingDecision) ?: run {
                _isNavigating.value = false
                return
            }
            headingPort.updateLocationForDeclination(originFix.toGeoPoint())

            val initialRoute = fetchRouteWithRecovery(
                origin = originFix.toGeoPoint(),
                destination = destination,
                onOutageAwaitingDecision = onOutageAwaitingDecision
            ) ?: run {
                _isNavigating.value = false
                return
            }

            activateRoute(initialRoute, preserveRerouteCooldown = false)

            // Track continuous GPS stream while watching for simulated or real provider outages.
            while (_isNavigating.value) {
                var outageFaultToRecover: NavigationFaultType? = null
                var reachedArrival = false
                var streamEndedCleanly = false

                coroutineScope {
                    val collectorJob = launch {
                        locationPort.locationUpdates().collect { update ->
                            when (update) {
                                is LocationUpdate.PermissionDenied -> {
                                    val prompt = faultHandler.onLocationPermissionResult(false)
                                        ?: localeConfig.locationPermissionRequiredPrompt
                                    audioPriorityManager.announceSystemPrompt(prompt, flush = false)
                                    _isNavigating.value = false
                                    streamEndedCleanly = true
                                    return@collect
                                }

                                is LocationUpdate.ProviderUnavailable -> {
                                    outageFaultToRecover = NavigationFaultType.GPS
                                    throw OutageInterruptException(NavigationFaultType.GPS)
                                }

                                is LocationUpdate.Fix -> {
                                    val fix = update.fix
                                    _gpsAccuracyMeters.value = fix.accuracyMeters
                                    _lastKnownLocation.value = fix
                                    val currentHeading = headingPort.currentHeadingDegrees.value

                                    when (
                                        val progress = routeTracker.onLocationFix(
                                            fix = fix,
                                            cameraHeadingDegrees = currentHeading
                                        )
                                    ) {
                                        is RouteProgressUpdate.RejectedLowAccuracy -> Unit
                                        RouteProgressUpdate.NoActiveRoute -> Unit
                                        is RouteProgressUpdate.Arrived -> {
                                            _arrivedDestination.value = destination
                                            _remainingSteps.value = 0
                                            _isOffRoute.value = false
                                            _isNavigating.value = false
                                            reachedArrival = true
                                            throw ArrivalInterruptException()
                                        }

                                        is RouteProgressUpdate.Progress -> {
                                            _currentStepInstruction.value = routeTracker.resolveStepInstruction(
                                                step = progress.currentStep,
                                                userPoint = fix.toGeoPoint(),
                                                cameraHeadingDegrees = currentHeading
                                            )
                                            _remainingSteps.value = progress.remainingSteps
                                            _isOffRoute.value = progress.isOffRoute

                                            if (progress.shouldReroute) {
                                                audioPriorityManager.enqueueNavigationCue(localeConfig.reroutingPrompt)
                                                val rerouted = fetchRouteWithRecovery(
                                                    origin = fix.toGeoPoint(),
                                                    destination = destination,
                                                    onOutageAwaitingDecision = onOutageAwaitingDecision
                                                )
                                                if (rerouted != null) {
                                                    activateRoute(rerouted, preserveRerouteCooldown = true)
                                                } else {
                                                    _isNavigating.value = false
                                                    streamEndedCleanly = true
                                                    throw OutageHandedOffException()
                                                }
                                            } else if (progress.spokenCue != null) {
                                                audioPriorityManager.enqueueNavigationCue(progress.spokenCue)
                                            }
                                        }
                                    }
                                }
                            }
                        }
                        streamEndedCleanly = true
                    }

                    val simulatedOutageWatcher = launch {
                        faultHandler.simulatedOutageActive.first { it }
                        outageFaultToRecover = NavigationFaultType.GPS
                        collectorJob.cancel(OutageInterruptException(NavigationFaultType.GPS))
                    }

                    try {
                        collectorJob.join()
                    } finally {
                        simulatedOutageWatcher.cancel()
                    }
                }

                if (reachedArrival) {
                    onArrived()
                    return
                }

                val faultType = outageFaultToRecover
                if (faultType != null) {
                    val outcome = faultHandler.executeBoundedReconnection(
                        faultType = faultType,
                        reason = "Active navigation ${faultType.name} outage detected.",
                        attemptReconnect = {
                            if (faultHandler.simulatedOutageActive.value) {
                                false
                            } else {
                                val fix = locationPort.getCurrentLocation(originTimeoutMs)
                                val valid = fix != null &&
                                    fix.accuracyMeters <= RouteProgressTracker.MAX_ACCEPTED_GPS_ACCURACY_METERS
                                if (valid) {
                                    _gpsAccuracyMeters.value = fix.accuracyMeters
                                    _lastKnownLocation.value = fix
                                }
                                valid
                            }
                        },
                        onSpeakPrompt = { prompt ->
                            audioPriorityManager.announceSystemPrompt(prompt, flush = false)
                        },
                        retryDelayMs = reconnectDelayMs
                    )

                    if (outcome == ReconnectionOutcome.AWAITING_USER_DECISION) {
                        _isNavigating.value = false
                        onOutageAwaitingDecision(faultType)
                        return
                    }
                    // Recovered -> loop re-subscribes to locationUpdates() seamlessly.
                } else if (streamEndedCleanly) {
                    return
                }
            }
        } finally {
            headingPort.stop()
        }
    }

    private suspend fun acquireInitialOrigin(
        onOutageAwaitingDecision: suspend (NavigationFaultType) -> Unit
    ): LocationFix? {
        if (!faultHandler.simulatedOutageActive.value) {
            val immediate = locationPort.getCurrentLocation(originTimeoutMs)
            if (immediate != null &&
                immediate.accuracyMeters <= RouteProgressTracker.MAX_ACCEPTED_GPS_ACCURACY_METERS
            ) {
                _gpsAccuracyMeters.value = immediate.accuracyMeters
                _lastKnownLocation.value = immediate
                return immediate
            }
        }

        var acquired: LocationFix? = null
        val outcome = faultHandler.executeBoundedReconnection(
            faultType = NavigationFaultType.GPS,
            reason = "Unable to acquire initial valid GPS fix (<= 20m accuracy).",
            attemptReconnect = {
                if (faultHandler.simulatedOutageActive.value) {
                    false
                } else {
                    val candidate = locationPort.getCurrentLocation(originTimeoutMs)
                    if (candidate != null &&
                        candidate.accuracyMeters <= RouteProgressTracker.MAX_ACCEPTED_GPS_ACCURACY_METERS
                    ) {
                        acquired = candidate
                        _gpsAccuracyMeters.value = candidate.accuracyMeters
                        _lastKnownLocation.value = candidate
                        true
                    } else {
                        false
                    }
                }
            },
            onSpeakPrompt = { prompt ->
                audioPriorityManager.announceSystemPrompt(prompt, flush = false)
            },
            retryDelayMs = reconnectDelayMs
        )

        if (outcome == ReconnectionOutcome.AWAITING_USER_DECISION) {
            onOutageAwaitingDecision(NavigationFaultType.GPS)
            return null
        }
        return acquired
    }

    private suspend fun fetchRouteWithRecovery(
        origin: GeoPoint,
        destination: DestinationCandidate,
        onOutageAwaitingDecision: suspend (NavigationFaultType) -> Unit
    ): WalkingRoute? {
        if (faultHandler.simulatedOutageActive.value || !networkMonitor.isNetworkAvailable.value) {
            val netOutcome = faultHandler.executeBoundedReconnection(
                faultType = NavigationFaultType.NETWORK,
                reason = "Network offline before requesting walking directions.",
                attemptReconnect = {
                    !faultHandler.simulatedOutageActive.value && networkMonitor.isNetworkAvailable.value
                },
                onSpeakPrompt = { prompt ->
                    audioPriorityManager.announceSystemPrompt(prompt, flush = false)
                },
                retryDelayMs = reconnectDelayMs
            )
            if (netOutcome == ReconnectionOutcome.AWAITING_USER_DECISION) {
                onOutageAwaitingDecision(NavigationFaultType.NETWORK)
                return null
            }
        }

        when (val firstAttempt = mapsApiPort.fetchWalkingRoute(origin, destination)) {
            is MapsApiResult.Success -> return firstAttempt.data
            MapsApiResult.ZeroResults -> {
                // UC-05 Alt 3a: No walking route found.
                faultHandler.recordFault(
                    source = FaultSource.MAPS_API,
                    severity = FaultSeverity.WARNING,
                    message = "No walking route available to '${destination.resolvedName}'.",
                    recoverable = true
                )
                audioPriorityManager.announceSystemPrompt(localeConfig.noWalkingRoutePrompt, flush = false)
                return null
            }

            is MapsApiResult.ApiKeyMissing -> {
                val prompt = faultHandler.reportMapsApiKeyMissing(firstAttempt.message)
                audioPriorityManager.announceSystemPrompt(prompt, flush = false)
                return null
            }

            is MapsApiResult.NetworkError,
            is MapsApiResult.ApiError -> {
                val faultType = if (firstAttempt is MapsApiResult.NetworkError) {
                    NavigationFaultType.NETWORK
                } else {
                    NavigationFaultType.MAPS_API
                }
                val reason = when (firstAttempt) {
                    is MapsApiResult.NetworkError -> firstAttempt.message
                    is MapsApiResult.ApiError -> "${firstAttempt.status}: ${firstAttempt.message}"
                    else -> "Directions API unavailable."
                }
                var recoveredRoute: WalkingRoute? = null
                var fatalZeroResults = false
                var fatalKeyMissing: String? = null

                val outcome = faultHandler.executeBoundedReconnection(
                    faultType = faultType,
                    reason = reason,
                    attemptReconnect = {
                        if (faultHandler.simulatedOutageActive.value || !networkMonitor.isNetworkAvailable.value) {
                            return@executeBoundedReconnection false
                        }
                        when (val retryRes = mapsApiPort.fetchWalkingRoute(origin, destination)) {
                            is MapsApiResult.Success -> {
                                recoveredRoute = retryRes.data
                                true
                            }

                            MapsApiResult.ZeroResults -> {
                                fatalZeroResults = true
                                true
                            }

                            is MapsApiResult.ApiKeyMissing -> {
                                fatalKeyMissing = retryRes.message
                                true
                            }

                            else -> false
                        }
                    },
                    onSpeakPrompt = { prompt ->
                        audioPriorityManager.announceSystemPrompt(prompt, flush = false)
                    },
                    retryDelayMs = reconnectDelayMs
                )

                if (fatalKeyMissing != null) {
                    val prompt = faultHandler.reportMapsApiKeyMissing(fatalKeyMissing!!)
                    audioPriorityManager.announceSystemPrompt(prompt, flush = false)
                    return null
                }
                if (fatalZeroResults) {
                    audioPriorityManager.announceSystemPrompt(localeConfig.noWalkingRoutePrompt, flush = false)
                    return null
                }
                if (outcome == ReconnectionOutcome.AWAITING_USER_DECISION) {
                    onOutageAwaitingDecision(faultType)
                    return null
                }
                return recoveredRoute
            }
        }
    }

    private fun activateRoute(route: WalkingRoute, preserveRerouteCooldown: Boolean) {
        routeTracker.setRoute(route, preserveRerouteCooldown = preserveRerouteCooldown)
        _activeRoute.value = route
        _isOffRoute.value = false
        val firstStep = route.steps.firstOrNull()
        if (firstStep != null) {
            val currentHeading = headingPort.currentHeadingDegrees.value
            _currentStepInstruction.value = routeTracker.resolveStepInstruction(
                step = firstStep,
                userPoint = route.origin,
                cameraHeadingDegrees = currentHeading
            )
            _remainingSteps.value = firstStep.initialSteps
            val initialCue = routeTracker.formatStepCue(
                step = firstStep,
                remainingSteps = firstStep.initialSteps,
                userPoint = route.origin,
                cameraHeadingDegrees = currentHeading
            )
            audioPriorityManager.enqueueNavigationCue(initialCue)
        }
    }

    override fun emitSimulatedNextCue(): String? = repeatCurrentCue()

    override fun repeatCurrentCue(): String? {
        val userPoint = _lastKnownLocation.value?.toGeoPoint() ?: _activeRoute.value?.origin
        val currentHeading = headingPort.currentHeadingDegrees.value
        val cue = routeTracker.currentCueText(
            userPoint = userPoint,
            cameraHeadingDegrees = currentHeading
        ) ?: return null
        routeTracker.currentStep?.let { step ->
            _currentStepInstruction.value = routeTracker.resolveStepInstruction(
                step = step,
                userPoint = userPoint,
                cameraHeadingDegrees = currentHeading
            )
        }
        audioPriorityManager.enqueueNavigationCue(cue)
        return cue
    }

    override fun stopNavigation() {
        clearTransientState()
    }

    /**
     * Disposes all transient route, step, and GPS coordinate data in memory on Join (NFR-05, Section 7.1).
     */
    fun clearTransientState() {
        headingPort.stop()
        _isNavigating.value = false
        _activeDestination.value = null
        _activeRoute.value = null
        _currentStepInstruction.value = ""
        _remainingSteps.value = 0
        _gpsAccuracyMeters.value = null
        _lastKnownLocation.value = null
        _isOffRoute.value = false
        routeTracker.clear()
    }

    private class OutageInterruptException(val faultType: NavigationFaultType) :
        CancellationException("Navigation outage interrupt: ${faultType.name}")

    private class ArrivalInterruptException :
        CancellationException("Destination arrival reached")

    private class OutageHandedOffException :
        CancellationException("Outage handed off to user decision prompt")

    companion object {
        const val FAST_GEOCODE_BIAS_TIMEOUT_MS: Long = 2_000L
    }
}
