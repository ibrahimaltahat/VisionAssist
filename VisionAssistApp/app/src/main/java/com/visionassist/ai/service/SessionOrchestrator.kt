package com.visionassist.ai.service

import com.visionassist.ai.audio.AudioPriorityManager
import com.visionassist.ai.core.DestinationCandidate
import com.visionassist.ai.core.FaultSeverity
import com.visionassist.ai.core.FaultSource
import com.visionassist.ai.core.OperatingMode
import com.visionassist.ai.core.VoiceLocaleConfig
import com.visionassist.ai.fault.NavigationFaultType
import com.visionassist.ai.fault.OutageStopResult
import com.visionassist.ai.fault.PermissionFaultHandler
import com.visionassist.ai.navigation.GoogleMapsNavigationEngine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Pure Kotlin port for Branch 1 (Navigation Loop) of the UML Fork/Join block (Figure 3).
 */
interface NavigationBranchRunner {
    suspend fun runNavigation(
        destination: DestinationCandidate,
        onArrived: suspend () -> Unit,
        onOutageAwaitingDecision: suspend (NavigationFaultType) -> Unit
    )

    suspend fun releaseNavigationResources()
}

/**
 * Pure Kotlin port for Branch 2 (Vision & Real-Time Obstacle Loop) of the UML Fork/Join block.
 */
interface VisionBranchRunner {
    suspend fun runVision()
    suspend fun releaseVisionResources()
}

/**
 * Adapter binding GoogleMapsNavigationEngine into SessionOrchestrator Branch 1.
 */
class GoogleMapsNavigationBranchRunner(
    private val engine: GoogleMapsNavigationEngine
) : NavigationBranchRunner {
    override suspend fun runNavigation(
        destination: DestinationCandidate,
        onArrived: suspend () -> Unit,
        onOutageAwaitingDecision: suspend (NavigationFaultType) -> Unit
    ) {
        engine.runNavigationLoop(
            destination = destination,
            onArrived = onArrived,
            onOutageAwaitingDecision = onOutageAwaitingDecision
        )
    }

    override suspend fun releaseNavigationResources() {
        engine.clearTransientState()
    }
}

enum class SessionStopReason {
    USER_STOPPED,
    ARRIVED,
    FAULT_ABORT
}

/**
 * Concurrent Fork/Join session coordinator implementing Figure 3, FR-14, NFR-03, UC-06, UC-09,
 * and TECH_SPEC Item 12:
 * - Uses SupervisorJob so a fault in Branch 1 (Navigation) NEVER cancels Branch 2 (Vision)
 *   and a fault in Branch 2 (Camera/YOLO) NEVER cancels Branch 1 (Navigation).
 * - Runs Branch 1 on Dispatchers.IO and Branch 2 on Dispatchers.Default.limitedParallelism(1).
 * - Synchronously cancels & joins both branches before releasing GPS & Camera and announcing
 *   "You have arrived to your destination" or "Navigation stopped".
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SessionOrchestrator(
    private val navigationRunner: NavigationBranchRunner,
    private val visionRunner: VisionBranchRunner,
    private val audioPriorityManager: AudioPriorityManager,
    private val faultHandler: PermissionFaultHandler,
    private val parentScope: CoroutineScope,
    private val localeConfig: VoiceLocaleConfig = VoiceLocaleConfig.EN_US,
    private val navigationDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val visionDispatcher: CoroutineDispatcher = Dispatchers.Default.limitedParallelism(1),
    private val onSessionTerminated: (SessionStopReason) -> Unit = {},
    private val onOutageDecisionPrompted: (NavigationFaultType) -> Unit = {}
) {
    private val lifecycleMutex = Mutex()

    private var sessionSupervisorJob: Job? = null
    private var sessionScope: CoroutineScope? = null
    private var navigationJob: Job? = null
    private var visionJob: Job? = null

    private val _isSessionActive = MutableStateFlow(false)
    val isSessionActive: StateFlow<Boolean> = _isSessionActive.asStateFlow()

    private val _isNavigationBranchActive = MutableStateFlow(false)
    val isNavigationBranchActive: StateFlow<Boolean> = _isNavigationBranchActive.asStateFlow()

    private val _isVisionBranchActive = MutableStateFlow(false)
    val isVisionBranchActive: StateFlow<Boolean> = _isVisionBranchActive.asStateFlow()

    private val _activeDestination = MutableStateFlow<DestinationCandidate?>(null)
    val activeDestination: StateFlow<DestinationCandidate?> = _activeDestination.asStateFlow()

    val operatingMode: StateFlow<OperatingMode> = faultHandler.operatingMode

    /**
     * UML Fork: starts Navigation (Branch 1) and Vision (Branch 2) concurrently under SupervisorJob.
     */
    suspend fun startSession(destination: DestinationCandidate) {
        lifecycleMutex.withLock {
            // Ensure any previous session is synchronously joined first.
            if (_isSessionActive.value) {
                joinAndReleaseLocked(clearVision = true, clearNavigation = true)
            }

            val supervisor = SupervisorJob(parentScope.coroutineContext[Job])
            val exceptionHandler = CoroutineExceptionHandler { _, throwable ->
                faultHandler.recordFault(
                    source = FaultSource.SERVICE,
                    severity = FaultSeverity.ERROR,
                    message = "Isolated coroutine fault: ${throwable.message ?: throwable::class.java.simpleName}",
                    recoverable = true
                )
            }
            val scope = CoroutineScope(parentScope.coroutineContext + supervisor + exceptionHandler)

            sessionSupervisorJob = supervisor
            sessionScope = scope
            _activeDestination.value = destination
            _isSessionActive.value = true

            val canStartVision = faultHandler.cameraPermissionGranted.value && faultHandler.visionHealthy.value
            if (canStartVision) {
                visionJob = launchVisionBranch(scope)
            } else {
                _isVisionBranchActive.value = false
                audioPriorityManager.announceSystemPrompt(
                    prompt = localeConfig.audioGpsOnlyModePrompt,
                    flush = false
                )
            }

            navigationJob = launchNavigationBranch(scope, destination)
            recomputeMode()
        }
    }

    /**
     * Re-enters the bounded 3-retry navigation loop when user speaks "Retry" (Figure 4)
     * while leaving Branch 2 (Vision) completely uninterrupted.
     */
    suspend fun retryNavigationAfterOutage(): Boolean {
        val destination = _activeDestination.value ?: return false
        return lifecycleMutex.withLock {
            val scope = sessionScope ?: return@withLock false
            faultHandler.onUserRetryNavigation { prompt ->
                audioPriorityManager.announceSystemPrompt(prompt, flush = false)
            }
            val previousNav = navigationJob
            navigationJob = null
            previousNav?.cancel()
            previousNav?.join()

            navigationJob = launchNavigationBranch(scope, destination)
            recomputeMode()
            true
        }
    }

    /**
     * Handles user speaking "Stop" / "Stop Navigation" during GPS/Network/Maps API outage
     * (Figure 4, UC-05 Exc 2a, UC-06 Exc 2a):
     * - Halts Navigation branch and releases GPS synchronously.
     * - Keeps local YOLO Vision branch running in LOCAL_VISION_ONLY mode if camera & YOLO are healthy.
     */
    suspend fun stopNavigationKeepVision(): OutageStopResult {
        return lifecycleMutex.withLock {
            joinAndReleaseLocked(clearVision = false, clearNavigation = true)
            _activeDestination.value = null

            val keepVision = _isVisionBranchActive.value &&
                faultHandler.cameraPermissionGranted.value &&
                faultHandler.visionHealthy.value

            val result = faultHandler.onUserStopNavigationOnOutage(
                cameraAndVisionHealthy = keepVision
            ) { prompt ->
                audioPriorityManager.announceSystemPrompt(prompt, flush = true)
            }

            if (result == OutageStopResult.FULL_STOP_IDLE) {
                joinAndReleaseLocked(clearVision = true, clearNavigation = false)
                sessionSupervisorJob?.cancel()
                sessionSupervisorJob = null
                sessionScope = null
                _isSessionActive.value = false
                onSessionTerminated(SessionStopReason.USER_STOPPED)
            } else {
                _isSessionActive.value = true
            }
            result
        }
    }

    /**
     * UML Synchronous Join (Figure 3, FR-14, UC-06, UC-09):
     * Cancels both active branches, joins them synchronously so GPS and Camera are released first,
     * clears transient route state, and announces Arrival or "Navigation stopped".
     */
    suspend fun stopSession(
        reason: SessionStopReason = SessionStopReason.USER_STOPPED,
        announce: Boolean = true
    ) {
        val wasActive: Boolean
        lifecycleMutex.withLock {
            wasActive = _isSessionActive.value ||
                navigationJob != null ||
                visionJob != null ||
                _activeDestination.value != null

            joinAndReleaseLocked(clearVision = true, clearNavigation = true)

            sessionSupervisorJob?.cancel()
            sessionSupervisorJob = null
            sessionScope = null

            _activeDestination.value = null
            _isSessionActive.value = false
            _isNavigationBranchActive.value = false
            _isVisionBranchActive.value = false
            faultHandler.setOperatingMode(OperatingMode.IDLE)
            faultHandler.clearRecoveryPrompt()
        }

        if (!wasActive) {
            return
        }

        if (announce) {
            audioPriorityManager.clearAndStop()
            when (reason) {
                SessionStopReason.ARRIVED -> {
                    audioPriorityManager.announceSystemPrompt(
                        prompt = localeConfig.arrivedPrompt,
                        flush = true
                    )
                }

                SessionStopReason.USER_STOPPED -> {
                    audioPriorityManager.announceSystemPrompt(
                        prompt = localeConfig.navigationStoppedPrompt,
                        flush = true
                    )
                }

                SessionStopReason.FAULT_ABORT -> Unit
            }
        }
        onSessionTerminated(reason)
    }

    private fun launchNavigationBranch(
        scope: CoroutineScope,
        destination: DestinationCandidate
    ): Job {
        _isNavigationBranchActive.value = true
        return scope.launch(navigationDispatcher) {
            try {
                navigationRunner.runNavigation(
                    destination = destination,
                    onArrived = {
                        // Dispatch synchronous Join from parentScope so navJob does not self-join.
                        parentScope.launch {
                            stopSession(reason = SessionStopReason.ARRIVED, announce = true)
                        }
                    },
                    onOutageAwaitingDecision = { faultType ->
                        onOutageDecisionPrompted(faultType)
                    }
                )
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                // SupervisorJob fault isolation: Navigation exception NEVER cancels Vision branch.
                faultHandler.recordFault(
                    source = FaultSource.NAVIGATION,
                    severity = FaultSeverity.ERROR,
                    message = "Navigation branch fault isolated: ${t.message ?: t::class.java.simpleName}",
                    recoverable = true
                )
                audioPriorityManager.announceSystemPrompt(
                    prompt = localeConfig.mapsApiUnavailablePrompt,
                    flush = false
                )
            } finally {
                withContext(NonCancellable) {
                    _isNavigationBranchActive.value = false
                    navigationRunner.releaseNavigationResources()
                    recomputeMode()
                }
            }
        }
    }

    private fun launchVisionBranch(scope: CoroutineScope): Job {
        _isVisionBranchActive.value = true
        return scope.launch(visionDispatcher) {
            try {
                visionRunner.runVision()
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                // SupervisorJob fault isolation (Figure 4): Camera/YOLO failure isolates into
                // Audio GPS-Only mode and NEVER cancels Navigation branch.
                _isVisionBranchActive.value = false
                val prompt = faultHandler.reportYoloFault(
                    source = FaultSource.YOLO_INFERENCE,
                    message = "Vision branch fault isolated: ${t.message ?: t::class.java.simpleName}",
                    recoverable = false
                )
                recomputeMode()
                audioPriorityManager.announceSystemPrompt(prompt, flush = false)
            } finally {
                withContext(NonCancellable) {
                    _isVisionBranchActive.value = false
                    visionRunner.releaseVisionResources()
                    recomputeMode()
                }
            }
        }
    }

    private suspend fun joinAndReleaseLocked(
        clearVision: Boolean,
        clearNavigation: Boolean
    ) {
        val nav = if (clearNavigation) navigationJob.also { navigationJob = null } else null
        val vis = if (clearVision) visionJob.also { visionJob = null } else null

        nav?.cancel()
        vis?.cancel()

        nav?.join()
        vis?.join()

        if (clearNavigation) {
            _isNavigationBranchActive.value = false
            navigationRunner.releaseNavigationResources()
        }
        if (clearVision) {
            _isVisionBranchActive.value = false
            visionRunner.releaseVisionResources()
        }
    }

    private fun recomputeMode() {
        faultHandler.recomputeOperatingMode(
            navigationActive = _isNavigationBranchActive.value,
            visionActive = _isVisionBranchActive.value
        )
    }
}
