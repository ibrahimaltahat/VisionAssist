package com.visionassist.ai.service

import com.visionassist.ai.audio.DefaultAudioPriorityManager
import com.visionassist.ai.audio.HapticsPort
import com.visionassist.ai.audio.TtsPort
import com.visionassist.ai.audio.TtsQueueMode
import com.visionassist.ai.audio.TtsUtteranceListener
import com.visionassist.ai.core.AppSessionState
import com.visionassist.ai.core.DestinationCandidate
import com.visionassist.ai.core.FaultSource
import com.visionassist.ai.core.OperatingMode
import com.visionassist.ai.core.VoiceLocaleConfig
import com.visionassist.ai.voice.DefaultVoiceController
import com.visionassist.ai.voice.SessionLifecycleCallbacks
import com.visionassist.ai.voice.SttPort
import com.visionassist.ai.voice.SttResult
import com.visionassist.ai.voice.VoskGrammarMode
import com.visionassist.ai.voice.WakeWordListener
import com.visionassist.ai.voice.WakeWordPort
import kotlinx.coroutines.launch
import com.visionassist.ai.fault.NavigationFaultType
import com.visionassist.ai.fault.OutageRecoveryPhase
import com.visionassist.ai.fault.OutageStopResult
import com.visionassist.ai.fault.PermissionFaultHandler
import com.visionassist.ai.navigation.GeoPoint
import com.visionassist.ai.navigation.GoogleMapsApiClient
import com.visionassist.ai.navigation.GoogleMapsNavigationEngine
import com.visionassist.ai.navigation.LocationFix
import com.visionassist.ai.navigation.LocationPort
import com.visionassist.ai.navigation.LocationUpdate
import com.visionassist.ai.navigation.MapsApiPort
import com.visionassist.ai.navigation.MapsApiResult
import com.visionassist.ai.navigation.NetworkMonitorPort
import com.visionassist.ai.navigation.RouteGeometry
import com.visionassist.ai.navigation.RouteProgressTracker
import com.visionassist.ai.navigation.RouteStep
import com.visionassist.ai.navigation.WalkingRoute
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.Locale

@OptIn(ExperimentalCoroutinesApi::class)
class SessionOrchestratorTest {

    private class RecordingTtsPort : TtsPort {
        override var isReady: Boolean = true
        private var listener: TtsUtteranceListener? = null
        val spokenTexts = mutableListOf<String>()

        override fun setListener(listener: TtsUtteranceListener?) {
            this.listener = listener
        }

        override fun initialize(locale: Locale, onReady: (Boolean) -> Unit) {
            isReady = true
            onReady(true)
        }

        override fun speak(text: String, queueMode: TtsQueueMode, utteranceId: String): Boolean {
            spokenTexts.add(text)
            listener?.onStart(utteranceId)
            listener?.onDone(utteranceId)
            return true
        }

        override fun stop() = Unit
        override fun shutdown() {
            isReady = false
        }
    }

    private class NoOpHapticsPort : HapticsPort {
        override fun triggerUrgentObstacleFallback(): Boolean = true
    }

    private class FakeNetworkMonitor(initialOnline: Boolean = true) : NetworkMonitorPort {
        private val _available = MutableStateFlow(initialOnline)
        override val isNetworkAvailable: StateFlow<Boolean> = _available
        override fun startMonitoring() = Unit
        override fun stopMonitoring() = Unit
    }

    private class FakeLocationPort(
        var currentFix: LocationFix? = LocationFix(30.00000, 31.00000, 5.0f, 1_000L),
        val updatesFlow: MutableSharedFlow<LocationUpdate> = MutableSharedFlow(extraBufferCapacity = 16)
    ) : LocationPort {
        var activeSubscribers = 0
        var getCurrentLocationCalls = 0

        override suspend fun getCurrentLocation(timeoutMs: Long): LocationFix? {
            getCurrentLocationCalls++
            return currentFix
        }

        override fun locationUpdates(): Flow<LocationUpdate> = kotlinx.coroutines.flow.flow {
            activeSubscribers++
            try {
                updatesFlow.collect { emit(it) }
            } finally {
                activeSubscribers--
            }
        }
    }

    private class FakeMapsApiPort(
        override val hasApiKey: Boolean = true,
        private val routeFactory: (GeoPoint, DestinationCandidate) -> MapsApiResult<WalkingRoute>
    ) : MapsApiPort {
        override suspend fun geocodeDestination(query: String): MapsApiResult<DestinationCandidate> {
            if (!hasApiKey) return MapsApiResult.ApiKeyMissing("Missing key")
            return MapsApiResult.Success(
                DestinationCandidate(query, query, 30.00050, 31.00000)
            )
        }

        override suspend fun fetchWalkingRoute(
            origin: GeoPoint,
            destination: DestinationCandidate
        ): MapsApiResult<WalkingRoute> = routeFactory(origin, destination)
    }

    private class ControllableVisionRunner(
        var crashWith: Throwable? = null
    ) : VisionBranchRunner {
        var startCount = 0
        var releaseCount = 0
        var isActive = false
        val startedSignal = CompletableDeferred<Unit>()

        override suspend fun runVision() {
            startCount++
            isActive = true
            if (!startedSignal.isCompleted) {
                startedSignal.complete(Unit)
            }
            val crash = crashWith
            if (crash != null) {
                throw crash
            }
            awaitCancellation()
        }

        override suspend fun releaseVisionResources() {
            isActive = false
            releaseCount++
        }
    }

    private class ControllableNavRunner : NavigationBranchRunner {
        var startCount = 0
        var releaseCount = 0
        var isActive = false
        var events = mutableListOf<String>()

        override suspend fun runNavigation(
            destination: DestinationCandidate,
            onArrived: suspend () -> Unit,
            onOutageAwaitingDecision: suspend (NavigationFaultType) -> Unit
        ) {
            startCount++
            isActive = true
            events.add("NAV_STARTED")
            awaitCancellation()
        }

        override suspend fun releaseNavigationResources() {
            isActive = false
            releaseCount++
            events.add("NAV_RELEASED")
        }
    }

    private fun sampleDestination(): DestinationCandidate = DestinationCandidate(
        spokenQuery = "City Library",
        resolvedName = "City Library",
        latitude = 30.00050,
        longitude = 31.00000
    )

    private fun sampleRoute(origin: GeoPoint, destination: DestinationCandidate): WalkingRoute {
        val destPoint = GeoPoint(destination.latitude, destination.longitude)
        val dist = RouteGeometry.haversineMeters(origin, destPoint)
        return WalkingRoute(
            destination = destination,
            origin = origin,
            overviewPolylinePoints = listOf(origin, destPoint),
            steps = listOf(
                RouteStep(
                    index = 0,
                    instruction = "Walk straight toward City Library",
                    maneuver = null,
                    distanceMeters = dist,
                    initialSteps = RouteGeometry.metersToSteps(dist),
                    startLocation = origin,
                    endLocation = destPoint,
                    polylinePoints = listOf(origin, destPoint)
                )
            ),
            totalDistanceMeters = dist,
            totalSteps = RouteGeometry.metersToSteps(dist)
        )
    }

    @Test
    fun forkRunsNavigationAndVisionConcurrentlyAndSynchronousJoinReleasesBothOnStop() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val config = VoiceLocaleConfig.EN_US
        val faultHandler = PermissionFaultHandler(localeConfig = config).apply {
            onCameraPermissionResult(true)
            onLocationPermissionResult(true)
            onMicPermissionResult(true)
        }
        val tts = RecordingTtsPort()
        val audio = DefaultAudioPriorityManager(tts, NoOpHapticsPort(), faultHandler, config)
        val navRunner = ControllableNavRunner()
        val visionRunner = ControllableVisionRunner()
        val terminatedReasons = mutableListOf<SessionStopReason>()

        val orchestrator = SessionOrchestrator(
            navigationRunner = navRunner,
            visionRunner = visionRunner,
            audioPriorityManager = audio,
            faultHandler = faultHandler,
            parentScope = this,
            localeConfig = config,
            navigationDispatcher = dispatcher,
            visionDispatcher = dispatcher,
            onSessionTerminated = { terminatedReasons.add(it) }
        )

        orchestrator.startSession(sampleDestination())
        advanceUntilIdle()

        assertTrue(orchestrator.isSessionActive.value)
        assertTrue(orchestrator.isNavigationBranchActive.value)
        assertTrue(orchestrator.isVisionBranchActive.value)
        assertTrue(navRunner.isActive)
        assertTrue(visionRunner.isActive)
        assertEquals(OperatingMode.FULL_ASSIST, orchestrator.operatingMode.value)

        // UML Synchronous Join on "Stop navigation"
        orchestrator.stopSession(reason = SessionStopReason.USER_STOPPED, announce = true)
        advanceUntilIdle()

        assertFalse(orchestrator.isSessionActive.value)
        assertFalse(orchestrator.isNavigationBranchActive.value)
        assertFalse(orchestrator.isVisionBranchActive.value)
        assertFalse(navRunner.isActive)
        assertFalse(visionRunner.isActive)
        assertTrue(navRunner.releaseCount >= 1)
        assertTrue(visionRunner.releaseCount >= 1)
        assertNull(orchestrator.activeDestination.value)
        assertEquals(OperatingMode.IDLE, orchestrator.operatingMode.value)
        assertEquals(listOf(SessionStopReason.USER_STOPPED), terminatedReasons)
        assertEquals(config.navigationStoppedPrompt, tts.spokenTexts.last())
    }

    @Test
    fun arrivalTriggersSynchronousJoinReleasingGpsAndCameraBeforeAnnouncingArrived() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val config = VoiceLocaleConfig.EN_US
        val faultHandler = PermissionFaultHandler(localeConfig = config).apply {
            onCameraPermissionResult(true)
            onLocationPermissionResult(true)
            onMicPermissionResult(true)
        }
        val tts = RecordingTtsPort()
        val audio = DefaultAudioPriorityManager(tts, NoOpHapticsPort(), faultHandler, config)
        val locationPort = FakeLocationPort(
            currentFix = LocationFix(30.00000, 31.00000, 4.0f, 1_000L)
        )
        val mapsApi = FakeMapsApiPort { origin, dest ->
            MapsApiResult.Success(sampleRoute(origin, dest))
        }
        val navEngine = GoogleMapsNavigationEngine(
            mapsApiPort = mapsApi,
            locationPort = locationPort,
            networkMonitor = FakeNetworkMonitor(true),
            audioPriorityManager = audio,
            faultHandler = faultHandler,
            localeConfig = config,
            routeTracker = RouteProgressTracker(config),
            reconnectDelayMs = 0L
        )
        val visionRunner = ControllableVisionRunner()
        val terminatedReasons = mutableListOf<SessionStopReason>()

        val orchestrator = SessionOrchestrator(
            navigationRunner = GoogleMapsNavigationBranchRunner(navEngine),
            visionRunner = visionRunner,
            audioPriorityManager = audio,
            faultHandler = faultHandler,
            parentScope = this,
            localeConfig = config,
            navigationDispatcher = dispatcher,
            visionDispatcher = dispatcher,
            onSessionTerminated = { terminatedReasons.add(it) }
        )

        orchestrator.startSession(sampleDestination())
        advanceUntilIdle()

        assertTrue(orchestrator.isSessionActive.value)
        assertEquals(1, locationPort.activeSubscribers)
        assertTrue(visionRunner.isActive)

        // First GPS fix within 10 m -> hysteresis count = 1, session MUST stay active.
        locationPort.updatesFlow.emit(
            LocationUpdate.Fix(LocationFix(30.00046, 31.00000, 4.0f, 3_000L))
        )
        advanceUntilIdle()
        assertTrue(orchestrator.isSessionActive.value)
        assertTrue(visionRunner.isActive)

        // Second consecutive GPS fix within 10 m -> Arrival triggers synchronous Join!
        locationPort.updatesFlow.emit(
            LocationUpdate.Fix(LocationFix(30.00048, 31.00000, 4.0f, 5_000L))
        )
        advanceUntilIdle()

        assertFalse(orchestrator.isSessionActive.value)
        assertEquals(0, locationPort.activeSubscribers, "GPS updates subscription MUST be released on Join")
        assertFalse(visionRunner.isActive, "Camera/Vision branch MUST be released on Join")
        assertTrue(visionRunner.releaseCount >= 1)
        assertNull(navEngine.activeRoute.value, "Transient route state MUST be cleared on Join")
        assertEquals(OperatingMode.IDLE, orchestrator.operatingMode.value)
        assertEquals(listOf(SessionStopReason.ARRIVED), terminatedReasons)
        assertEquals(config.arrivedPrompt, tts.spokenTexts.last())
    }

    @Test
    fun supervisorJobIsolatesVisionCrashIntoAudioGpsOnlyWhileNavigationBranchKeepsRunning() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val config = VoiceLocaleConfig.EN_US
        val faultHandler = PermissionFaultHandler(localeConfig = config).apply {
            onCameraPermissionResult(true)
            onLocationPermissionResult(true)
            onMicPermissionResult(true)
        }
        val tts = RecordingTtsPort()
        val audio = DefaultAudioPriorityManager(tts, NoOpHapticsPort(), faultHandler, config)
        val navRunner = ControllableNavRunner()
        val crashingVisionRunner = ControllableVisionRunner(
            crashWith = IllegalStateException("Simulated YOLO/Camera crash")
        )

        val orchestrator = SessionOrchestrator(
            navigationRunner = navRunner,
            visionRunner = crashingVisionRunner,
            audioPriorityManager = audio,
            faultHandler = faultHandler,
            parentScope = this,
            localeConfig = config,
            navigationDispatcher = dispatcher,
            visionDispatcher = dispatcher
        )

        orchestrator.startSession(sampleDestination())
        advanceUntilIdle()

        // Vision crashed & released cleanly, while Navigation sibling kept running under SupervisorJob!
        assertFalse(orchestrator.isVisionBranchActive.value)
        assertFalse(faultHandler.visionHealthy.value)
        assertTrue(crashingVisionRunner.releaseCount >= 1)

        assertTrue(orchestrator.isSessionActive.value)
        assertTrue(orchestrator.isNavigationBranchActive.value)
        assertTrue(navRunner.isActive, "Sibling Navigation branch MUST NOT be cancelled by Vision failure")
        assertEquals(OperatingMode.AUDIO_GPS_ONLY, orchestrator.operatingMode.value)
        assertTrue(faultHandler.faultBuffer.snapshot().any { it.source == FaultSource.YOLO_INFERENCE })

        // Clean shutdown at end of test
        orchestrator.stopSession(SessionStopReason.USER_STOPPED, announce = false)
        advanceUntilIdle()
    }

    @Test
    fun gpsOutageAllowsVoiceRetryOrStopWhileKeepingLocalVisionBranchUninterrupted() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val config = VoiceLocaleConfig.EN_US
        val faultHandler = PermissionFaultHandler(localeConfig = config).apply {
            onCameraPermissionResult(true)
            onLocationPermissionResult(true)
            onMicPermissionResult(true)
        }
        val tts = RecordingTtsPort()
        val audio = DefaultAudioPriorityManager(tts, NoOpHapticsPort(), faultHandler, config)
        // Simulate persistent GPS outage (getCurrentLocation returns null)
        val locationPort = FakeLocationPort(currentFix = null)
        val mapsApi = FakeMapsApiPort { origin, dest ->
            MapsApiResult.Success(sampleRoute(origin, dest))
        }
        val navEngine = GoogleMapsNavigationEngine(
            mapsApiPort = mapsApi,
            locationPort = locationPort,
            networkMonitor = FakeNetworkMonitor(true),
            audioPriorityManager = audio,
            faultHandler = faultHandler,
            localeConfig = config,
            reconnectDelayMs = 0L
        )
        val visionRunner = ControllableVisionRunner()
        val outagePrompts = mutableListOf<NavigationFaultType>()

        val orchestrator = SessionOrchestrator(
            navigationRunner = GoogleMapsNavigationBranchRunner(navEngine),
            visionRunner = visionRunner,
            audioPriorityManager = audio,
            faultHandler = faultHandler,
            parentScope = this,
            localeConfig = config,
            navigationDispatcher = dispatcher,
            visionDispatcher = dispatcher,
            onOutageDecisionPrompted = { outagePrompts.add(it) }
        )

        orchestrator.startSession(sampleDestination())
        advanceUntilIdle()

        // Exhausted 3 retries -> prompted "Say Retry or Stop Navigation" while Vision stayed active!
        assertEquals(OutageRecoveryPhase.AWAITING_USER_DECISION, faultHandler.outageState.value.phase)
        assertEquals(listOf(NavigationFaultType.GPS), outagePrompts)
        assertTrue(tts.spokenTexts.contains(config.retryOrStopNavigationPrompt))
        assertTrue(visionRunner.isActive)
        assertEquals(1, visionRunner.startCount)

        // User says "Retry" -> Navigation retries without restarting Vision!
        assertTrue(orchestrator.retryNavigationAfterOutage())
        advanceUntilIdle()
        assertEquals(2, outagePrompts.size)
        assertTrue(visionRunner.isActive)
        assertEquals(1, visionRunner.startCount, "Vision must stay uninterrupted during Navigation retry")

        // User says "Stop" -> Navigation halts cleanly, Vision stays active in LOCAL_VISION_ONLY!
        val stopResult = orchestrator.stopNavigationKeepVision()
        advanceUntilIdle()

        assertEquals(OutageStopResult.DEGRADED_LOCAL_VISION_ONLY, stopResult)
        assertFalse(orchestrator.isNavigationBranchActive.value)
        assertTrue(orchestrator.isVisionBranchActive.value)
        assertTrue(visionRunner.isActive)
        assertEquals(OperatingMode.LOCAL_VISION_ONLY, orchestrator.operatingMode.value)
        assertTrue(tts.spokenTexts.contains(config.localVisionOnlyModePrompt))

        // Clean shutdown at end of test
        orchestrator.stopSession(SessionStopReason.USER_STOPPED, announce = false)
        advanceUntilIdle()
    }

    @Test
    fun blankMapsApiKeyEmitsAudibleFaultWithoutCrashingAndKeepsLocalVisionRunning() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val config = VoiceLocaleConfig.EN_US
        val faultHandler = PermissionFaultHandler(localeConfig = config).apply {
            onCameraPermissionResult(true)
            onLocationPermissionResult(true)
            onMicPermissionResult(true)
        }
        val tts = RecordingTtsPort()
        val audio = DefaultAudioPriorityManager(tts, NoOpHapticsPort(), faultHandler, config)
        val blankKeyClient = GoogleMapsApiClient(apiKey = "", localeConfig = config)
        val navEngine = GoogleMapsNavigationEngine(
            mapsApiPort = blankKeyClient,
            locationPort = FakeLocationPort(),
            networkMonitor = FakeNetworkMonitor(true),
            audioPriorityManager = audio,
            faultHandler = faultHandler,
            localeConfig = config,
            reconnectDelayMs = 0L
        )

        // Geocoding with blank API key emits clean audible fault instead of crashing.
        val resolved = navEngine.resolveDestination("Central Station")
        assertNull(resolved)
        assertFalse(faultHandler.mapsApiKeyConfigured.value)
        assertTrue(tts.spokenTexts.contains(config.mapsApiKeyMissingPrompt))
        assertEquals(FaultSource.MAPS_API, faultHandler.faultBuffer.latest()?.source)

        // Starting session with blank API key degrades cleanly to LOCAL_VISION_ONLY without crash.
        val visionRunner = ControllableVisionRunner()
        val orchestrator = SessionOrchestrator(
            navigationRunner = GoogleMapsNavigationBranchRunner(navEngine),
            visionRunner = visionRunner,
            audioPriorityManager = audio,
            faultHandler = faultHandler,
            parentScope = this,
            localeConfig = config,
            navigationDispatcher = dispatcher,
            visionDispatcher = dispatcher
        )

        orchestrator.startSession(sampleDestination())
        advanceUntilIdle()

        assertFalse(orchestrator.isNavigationBranchActive.value)
        assertTrue(orchestrator.isVisionBranchActive.value)
        assertTrue(visionRunner.isActive)
        assertEquals(OperatingMode.LOCAL_VISION_ONLY, orchestrator.operatingMode.value)

        orchestrator.stopSession(SessionStopReason.USER_STOPPED, announce = false)
        advanceUntilIdle()
    }

    @Test
    fun voiceControllerRoutesOutageRetryAndStopUtterancesToOrchestratorAndReturnsToStandbyOnArrival() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val config = VoiceLocaleConfig.EN_US
            val faultHandler = PermissionFaultHandler(localeConfig = config).apply {
                onCameraPermissionResult(true)
                onLocationPermissionResult(true)
                onMicPermissionResult(true)
            }
            val tts = RecordingTtsPort()
            val audio = DefaultAudioPriorityManager(tts, NoOpHapticsPort(), faultHandler, config)
            val locationPort = FakeLocationPort(currentFix = null)
            val mapsApi = FakeMapsApiPort { origin, dest ->
                MapsApiResult.Success(sampleRoute(origin, dest))
            }
            val navEngine = GoogleMapsNavigationEngine(
                mapsApiPort = mapsApi,
                locationPort = locationPort,
                networkMonitor = FakeNetworkMonitor(true),
                audioPriorityManager = audio,
                faultHandler = faultHandler,
                localeConfig = config,
                reconnectDelayMs = 0L
            )
            val visionRunner = ControllableVisionRunner()

            var latestMode: VoskGrammarMode? = null
            var wakeListener: WakeWordListener? = null
            val wakePort = object : WakeWordPort {
                override var isInitialized: Boolean = false
                override var isListening: Boolean = false
                override val currentMode: VoskGrammarMode? get() = latestMode
                override suspend fun initialize(): Boolean {
                    isInitialized = true
                    return true
                }

                override fun startListening(mode: VoskGrammarMode, listener: WakeWordListener): Boolean {
                    isListening = true
                    latestMode = mode
                    wakeListener = listener
                    return true
                }

                override fun stopListening() {
                    isListening = false
                    latestMode = null
                }

                override fun shutdown() {
                    stopListening()
                    isInitialized = false
                }
            }
            val sttQueue = ArrayDeque(
                listOf<SttResult>(
                    SttResult.Success("City Library"),
                    SttResult.Success("Yes")
                )
            )
            val sttPort = object : SttPort {
                override fun isAvailable(): Boolean = true
                override suspend fun listenOnce(locale: Locale, timeoutMs: Long): SttResult =
                    if (sttQueue.isNotEmpty()) sttQueue.removeFirst() else SttResult.NoMatchOrTimeout
                override fun cancel() = Unit
                override fun shutdown() = Unit
            }

            lateinit var voiceController: DefaultVoiceController
            lateinit var orchestrator: SessionOrchestrator

            orchestrator = SessionOrchestrator(
                navigationRunner = GoogleMapsNavigationBranchRunner(navEngine),
                visionRunner = visionRunner,
                audioPriorityManager = audio,
                faultHandler = faultHandler,
                parentScope = this,
                localeConfig = config,
                navigationDispatcher = dispatcher,
                visionDispatcher = dispatcher,
                onSessionTerminated = { reason ->
                    if (reason == SessionStopReason.ARRIVED) {
                        voiceController.onSessionArrived()
                    }
                },
                onOutageDecisionPrompted = {
                    voiceController.onOutageDecisionPrompted()
                }
            )

            val callbacks = object : SessionLifecycleCallbacks {
                override fun onStartActiveSession(destination: DestinationCandidate) {
                    launch(dispatcher) { orchestrator.startSession(destination) }
                }

                override fun onStopActiveSession() {
                    launch(dispatcher) {
                        orchestrator.stopSession(SessionStopReason.USER_STOPPED, announce = false)
                    }
                }

                override fun onRetryNavigationRequested(): Boolean {
                    if (faultHandler.outageState.value.phase == OutageRecoveryPhase.AWAITING_USER_DECISION) {
                        launch(dispatcher) { orchestrator.retryNavigationAfterOutage() }
                        return true
                    }
                    return false
                }

                override fun onStopNavigationDuringOutage(): Boolean {
                    val keepVision = orchestrator.isVisionBranchActive.value &&
                        faultHandler.cameraPermissionGranted.value &&
                        faultHandler.visionHealthy.value
                    launch(dispatcher) { orchestrator.stopNavigationKeepVision() }
                    return keepVision
                }
            }

            voiceController = DefaultVoiceController(
                wakeWordPort = wakePort,
                sttPort = sttPort,
                audioPriorityManager = audio,
                navigationEngine = navEngine,
                faultHandler = faultHandler,
                sessionCallbacks = callbacks,
                scope = this,
                localeConfig = config
            )

            // 1. Voice activation -> destination geocoding -> confirmation -> active session -> GPS outage!
            voiceController.startWakeWordListening()
            advanceUntilIdle()
            wakeListener?.onPhraseRecognized("hey vision")
            advanceUntilIdle()

            assertEquals(AppSessionState.ACTIVE_SESSION, voiceController.sessionState.value)
            assertEquals(OutageRecoveryPhase.AWAITING_USER_DECISION, faultHandler.outageState.value.phase)
            assertEquals(VoskGrammarMode.OUTAGE_RECOVERY, wakePort.currentMode)

            // 2. User speaks "retry" via Vosk while GPS recovers -> navigation resumes!
            locationPort.currentFix = LocationFix(30.00000, 31.00000, 4.0f, 1_000L)
            wakeListener?.onPhraseRecognized("retry")
            advanceUntilIdle()

            assertEquals(VoskGrammarMode.ACTIVE_SESSION_COMMANDS, wakePort.currentMode)
            assertTrue(orchestrator.isNavigationBranchActive.value)
            assertTrue(orchestrator.isVisionBranchActive.value)
            assertEquals(OperatingMode.FULL_ASSIST, orchestrator.operatingMode.value)

            // 3. Two consecutive arrival fixes -> Arrival -> synchronous Join -> VoiceController back to standby!
            locationPort.updatesFlow.emit(LocationUpdate.Fix(LocationFix(30.00046, 31.00000, 4.0f, 3_000L)))
            locationPort.updatesFlow.emit(LocationUpdate.Fix(LocationFix(30.00048, 31.00000, 4.0f, 5_000L)))
            advanceUntilIdle()

            assertFalse(orchestrator.isSessionActive.value)
            assertEquals(AppSessionState.LISTENING_WAKE_WORD, voiceController.sessionState.value)
            assertEquals(VoskGrammarMode.PASSIVE_WAKE_WORD, wakePort.currentMode)
            assertEquals(config.arrivedPrompt, tts.spokenTexts.last())
        }
}
