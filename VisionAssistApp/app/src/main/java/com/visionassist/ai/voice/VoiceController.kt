package com.visionassist.ai.voice

import com.visionassist.ai.audio.AudioPriorityManager
import com.visionassist.ai.core.AppSessionState
import com.visionassist.ai.core.DestinationCandidate
import com.visionassist.ai.core.VoiceLocaleConfig
import com.visionassist.ai.fault.OutageRecoveryPhase
import com.visionassist.ai.fault.PermissionFaultHandler
import com.visionassist.ai.navigation.NavigationEngine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

sealed interface VoiceCommand {
    data object WakeWord : VoiceCommand
    data class Destination(val spokenText: String) : VoiceCommand
    data object Confirm : VoiceCommand
    data object Reject : VoiceCommand
    data object StopNavigation : VoiceCommand
    data object Cancel : VoiceCommand
    data object Retry : VoiceCommand
    data object Repeat : VoiceCommand
    data object Exit : VoiceCommand
}

interface VoiceController {
    val localeConfig: VoiceLocaleConfig
    val isListening: StateFlow<Boolean>
    val sessionState: StateFlow<AppSessionState>
    val pendingDestination: StateFlow<DestinationCandidate?>
    val activeDestination: StateFlow<DestinationCandidate?>
    val lastTranscript: StateFlow<String>
    val destinationRetryCount: StateFlow<Int>
    val confirmationRetryCount: StateFlow<Int>
    val stopRetryCount: StateFlow<Int>

    fun startWakeWordListening()
    fun stopListening()
    fun promptDestination()
    fun handleWakeWordDetected()
    fun triggerManualVoiceCommand() = Unit
    fun handleActiveSessionUtterance(utterance: String)
    fun handleFaultRecoveryUtterance(utterance: String)
    fun onOutageDecisionPrompted() = Unit
    fun onSessionArrived() = Unit
    fun stopSession()
    fun shutdown()
}

/**
 * Production Voice Interaction State Machine implementing FR-01..FR-05, FR-14, NFR-02, NFR-04,
 * UC-01..UC-03, UC-09, and Figure 2 with strict Microphone Arbitration between Vosk and Android STT.
 */
class DefaultVoiceController(
    private val wakeWordPort: WakeWordPort,
    private val sttPort: SttPort,
    private val audioPriorityManager: AudioPriorityManager,
    private val navigationEngine: NavigationEngine,
    private val faultHandler: PermissionFaultHandler,
    private val sessionCallbacks: SessionLifecycleCallbacks,
    private val scope: CoroutineScope,
    override val localeConfig: VoiceLocaleConfig = VoiceLocaleConfig.EN_US,
    private val intentClassifier: IntentClassifier = IntentClassifier(localeConfig)
) : VoiceController {

    private enum class ConfirmationOutcome {
        CONFIRMED,
        REJECTED,
        CANCELLED,
        ABORTED
    }

    private val _isListening = MutableStateFlow(false)
    override val isListening: StateFlow<Boolean> = _isListening.asStateFlow()

    private val _sessionState = MutableStateFlow(AppSessionState.IDLE)
    override val sessionState: StateFlow<AppSessionState> = _sessionState.asStateFlow()

    private val _pendingDestination = MutableStateFlow<DestinationCandidate?>(null)
    override val pendingDestination: StateFlow<DestinationCandidate?> = _pendingDestination.asStateFlow()

    private val _activeDestination = MutableStateFlow<DestinationCandidate?>(null)
    override val activeDestination: StateFlow<DestinationCandidate?> = _activeDestination.asStateFlow()

    private val _lastTranscript = MutableStateFlow("")
    override val lastTranscript: StateFlow<String> = _lastTranscript.asStateFlow()

    private val _destinationRetryCount = MutableStateFlow(0)
    override val destinationRetryCount: StateFlow<Int> = _destinationRetryCount.asStateFlow()

    private val _confirmationRetryCount = MutableStateFlow(0)
    override val confirmationRetryCount: StateFlow<Int> = _confirmationRetryCount.asStateFlow()

    private val _stopRetryCount = MutableStateFlow(0)
    override val stopRetryCount: StateFlow<Int> = _stopRetryCount.asStateFlow()

    @Volatile
    private var wakeWordEnabled: Boolean = false

    private var lifecycleJob: Job? = null
    private var interactionJob: Job? = null
    private var manualCommandJob: Job? = null
    private val manualCommandInProgress = AtomicBoolean(false)

    private val wakeWordListener = object : WakeWordListener {
        override fun onPhraseRecognized(text: String) {
            onVoskPhrase(text)
        }

        override fun onEngineError(reason: String) {
            val prompt = faultHandler.reportVoskFault(
                message = "Vosk runtime error: $reason",
                recoverable = false
            )
            _isListening.value = false
            if (_sessionState.value != AppSessionState.ACTIVE_SESSION) {
                _sessionState.value = AppSessionState.FAULT
                audioPriorityManager.announceSystemPrompt(prompt, flush = false)
            }
        }
    }

    override fun startWakeWordListening() {
        wakeWordEnabled = true

        if (!faultHandler.micPermissionGranted.value) {
            val notice = faultHandler.onMicPermissionResult(false)
                ?: localeConfig.micPermissionRequiredPrompt
            _isListening.value = false
            _sessionState.value = AppSessionState.FAULT
            audioPriorityManager.announceSystemPrompt(notice, flush = true)
            return
        }

        lifecycleJob?.cancel()
        lifecycleJob = scope.launch {
            val initialized = if (wakeWordPort.isInitialized) {
                true
            } else {
                wakeWordPort.initialize()
            }

            if (!initialized) {
                val prompt = faultHandler.reportVoskFault(
                    message = "Failed to initialize Vosk offline wake-word model.",
                    recoverable = false
                )
                _isListening.value = false
                _sessionState.value = AppSessionState.FAULT
                audioPriorityManager.announceSystemPrompt(prompt, flush = true)
                return@launch
            }

            faultHandler.resetVoiceHealth()
            if (_sessionState.value == AppSessionState.ACTIVE_SESSION) {
                startVoskMode(VoskGrammarMode.ACTIVE_SESSION_COMMANDS)
            } else if (_sessionState.value == AppSessionState.IDLE ||
                _sessionState.value == AppSessionState.FAULT ||
                _sessionState.value == AppSessionState.LISTENING_WAKE_WORD
            ) {
                val started = startVoskMode(VoskGrammarMode.PASSIVE_WAKE_WORD)
                if (started) {
                    _sessionState.value = AppSessionState.LISTENING_WAKE_WORD
                } else {
                    val prompt = faultHandler.reportVoskFault(
                        message = "Failed to start Vosk passive wake-word listening.",
                        recoverable = false
                    )
                    _sessionState.value = AppSessionState.FAULT
                    audioPriorityManager.announceSystemPrompt(prompt, flush = true)
                }
            }
        }
    }

    override fun stopListening() {
        wakeWordEnabled = false
        lifecycleJob?.cancel()
        lifecycleJob = null
        interactionJob?.cancel()
        interactionJob = null
        manualCommandJob?.cancel()
        manualCommandJob = null
        sttPort.cancel()
        wakeWordPort.stopListening()
        _isListening.value = false
        if (_sessionState.value != AppSessionState.ACTIVE_SESSION) {
            _sessionState.value = AppSessionState.IDLE
        }
    }

    override fun promptDestination() {
        handleWakeWordDetected()
    }

    /**
     * Entry point for UC-01 Wake-Word Activation ("Hey Vision").
     */
    override fun handleWakeWordDetected() {
        if (_sessionState.value == AppSessionState.CAPTURING_DESTINATION ||
            _sessionState.value == AppSessionState.CONFIRMING ||
            _sessionState.value == AppSessionState.ACTIVE_SESSION
        ) {
            return
        }

        if (!faultHandler.micPermissionGranted.value) {
            val notice = faultHandler.onMicPermissionResult(false)
                ?: localeConfig.micPermissionRequiredPrompt
            wakeWordPort.stopListening()
            _isListening.value = false
            _sessionState.value = AppSessionState.FAULT
            audioPriorityManager.announceSystemPrompt(notice, flush = true)
            return
        }

        interactionJob?.cancel()
        interactionJob = scope.launch {
            try {
                // Strictly release Vosk AudioRecord before TTS activation sequence and STT capture.
                stopVoskBeforeStt()
                resetRetryCounters()
                _pendingDestination.value = null

                // UC-01 Step 4 + NFR-04 / TECH_SPEC Item 15:
                // 1) "VisionAssist is ready"
                // 2) 9-word safety disclaimer
                // 3) Proceed to UC-02 destination prompt
                audioPriorityManager.speakSystemPromptAndAwait(
                    prompt = localeConfig.readyPrompt,
                    flush = true
                )
                audioPriorityManager.speakSystemPromptAndAwait(
                    prompt = localeConfig.safetyDisclaimer,
                    flush = false
                )

                runDestinationAndConfirmationFlow()
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                val prompt = faultHandler.reportVoskFault(
                    message = "Voice interaction error: ${t.message ?: t::class.java.simpleName}",
                    recoverable = true
                )
                audioPriorityManager.announceSystemPrompt(prompt, flush = false)
                returnToStandby()
            }
        }
    }

    /**
     * Manual localized voice-command trigger (e.g., Volume Up double-press accessibility shortcut).
     * - Idle / Wake-word standby: triggers activation flow as a tactile fallback for "Hey Vision".
     * - Active session / Fault: stops Vosk strictly, captures one localized STT utterance, routes it,
     *   and cleanly resumes Vosk in the appropriate grammar mode if still in an active session.
     * - Destination / Confirmation dictation: ignored safely so active capture is not interrupted.
     */
    override fun triggerManualVoiceCommand() {
        when (val state = _sessionState.value) {
            AppSessionState.CAPTURING_DESTINATION,
            AppSessionState.CONFIRMING -> return

            AppSessionState.IDLE,
            AppSessionState.LISTENING_WAKE_WORD -> {
                handleWakeWordDetected()
            }

            AppSessionState.ACTIVE_SESSION,
            AppSessionState.FAULT -> {
                if (!faultHandler.micPermissionGranted.value) {
                    val notice = faultHandler.onMicPermissionResult(false)
                        ?: localeConfig.micPermissionRequiredPrompt
                    audioPriorityManager.announceSystemPrompt(
                        prompt = notice,
                        flush = (state == AppSessionState.FAULT)
                    )
                    return
                }
                if (!manualCommandInProgress.compareAndSet(false, true)) {
                    return
                }
                val job = scope.launch {
                    try {
                        stopVoskBeforeStt()
                        val sttResult = sttPort.listenOnce(localeConfig.activeLocale)
                        if (sttResult is SttResult.Success) {
                            when (_sessionState.value) {
                                AppSessionState.ACTIVE_SESSION -> {
                                    handleActiveSessionUtterance(sttResult.transcript)
                                }

                                AppSessionState.FAULT -> {
                                    handleFaultRecoveryUtterance(sttResult.transcript)
                                }

                                else -> Unit
                            }
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } finally {
                        if (_sessionState.value == AppSessionState.ACTIVE_SESSION &&
                            !wakeWordPort.isListening &&
                            faultHandler.micPermissionGranted.value &&
                            wakeWordPort.isInitialized
                        ) {
                            val resumeMode = if (
                                faultHandler.outageState.value.phase == OutageRecoveryPhase.AWAITING_USER_DECISION
                            ) {
                                VoskGrammarMode.OUTAGE_RECOVERY
                            } else {
                                VoskGrammarMode.ACTIVE_SESSION_COMMANDS
                            }
                            startVoskMode(resumeMode)
                        }
                    }
                }
                manualCommandJob = job
                job.invokeOnCompletion {
                    if (manualCommandJob === job) {
                        manualCommandJob = null
                    }
                    manualCommandInProgress.set(false)
                }
            }

            else -> Unit
        }
    }

    private suspend fun runDestinationAndConfirmationFlow() {
        var shouldAskDestinationPrompt = true
        _destinationRetryCount.value = 0

        while (true) {
            _sessionState.value = AppSessionState.CAPTURING_DESTINATION
            if (shouldAskDestinationPrompt) {
                audioPriorityManager.speakSystemPromptAndAwait(
                    prompt = localeConfig.destinationPrompt,
                    flush = false
                )
                shouldAskDestinationPrompt = false
            }

            // Guarantee Vosk AudioRecord is strictly stopped before Android SpeechRecognizer opens.
            stopVoskBeforeStt()
            val sttResult = sttPort.listenOnce(localeConfig.activeLocale)

            when (sttResult) {
                is SttResult.Success -> {
                    _lastTranscript.value = sttResult.transcript
                    when (val command = intentClassifier.classifyDestinationUtterance(sttResult.transcript)) {
                        VoiceCommand.Cancel,
                        VoiceCommand.StopNavigation -> {
                            // UC-02 Alt 4b: Saying "Cancel" invokes UC-09 cancellation.
                            _pendingDestination.value = null
                            resetRetryCounters()
                            audioPriorityManager.speakSystemPromptAndAwait(
                                prompt = localeConfig.cancelledPrompt,
                                flush = false
                            )
                            returnToStandby()
                            return
                        }

                        VoiceCommand.Repeat -> {
                            shouldAskDestinationPrompt = true
                        }

                        is VoiceCommand.Destination -> {
                            var candidate = navigationEngine.resolveDestination(command.spokenText)
                            if (candidate == null &&
                                sttResult.alternatives.isNotEmpty() &&
                                faultHandler.mapsApiKeyConfigured.value &&
                                faultHandler.networkHealthy.value &&
                                !faultHandler.simulatedOutageActive.value
                            ) {
                                val triedQueries = mutableSetOf(
                                    command.spokenText.lowercase(localeConfig.activeLocale)
                                )
                                var attemptedAlternatives = 0
                                for (rawAlternative in sttResult.alternatives) {
                                    if (attemptedAlternatives >= 2) break
                                    if (!faultHandler.mapsApiKeyConfigured.value ||
                                        !faultHandler.networkHealthy.value ||
                                        faultHandler.simulatedOutageActive.value
                                    ) {
                                        break
                                    }
                                    val trimmedAlternative = rawAlternative.trim()
                                    if (trimmedAlternative.isEmpty()) continue
                                    val altCommand = intentClassifier.classifyDestinationUtterance(trimmedAlternative)
                                    if (altCommand !is VoiceCommand.Destination) continue
                                    if (altCommand.spokenText.equals(command.spokenText, ignoreCase = true)) continue
                                    val normalizedKey = altCommand.spokenText.lowercase(localeConfig.activeLocale)
                                    if (!triedQueries.add(normalizedKey)) continue

                                    attemptedAlternatives += 1
                                    val altCandidate = navigationEngine.resolveDestination(altCommand.spokenText)
                                    if (altCandidate != null) {
                                        candidate = altCandidate
                                        _lastTranscript.value = altCommand.spokenText
                                        break
                                    }
                                }
                            }
                            if (candidate == null) {
                                // UC-02 Exc 5a: Destination not found / unresolved.
                                val nextRetry = _destinationRetryCount.value + 1
                                _destinationRetryCount.value = nextRetry
                                if (nextRetry >= MAX_DESTINATION_RETRIES) {
                                    audioPriorityManager.speakSystemPromptAndAwait(
                                        prompt = localeConfig.destinationAbortedPrompt,
                                        flush = false
                                    )
                                    returnToStandby()
                                    return
                                } else {
                                    audioPriorityManager.speakSystemPromptAndAwait(
                                        prompt = localeConfig.destinationNotFoundPrompt,
                                        flush = false
                                    )
                                }
                            } else {
                                _pendingDestination.value = candidate
                                when (runConfirmationFlow(candidate)) {
                                    ConfirmationOutcome.CONFIRMED -> {
                                        startActiveSession(candidate)
                                        return
                                    }

                                    ConfirmationOutcome.REJECTED -> {
                                        // UC-03 Alt 4a: Discard candidate and re-prompt destination.
                                        _pendingDestination.value = null
                                        _destinationRetryCount.value = 0
                                        _confirmationRetryCount.value = 0
                                        audioPriorityManager.speakSystemPromptAndAwait(
                                            prompt = localeConfig.destinationRejectedPrompt,
                                            flush = false
                                        )
                                        shouldAskDestinationPrompt = false
                                    }

                                    ConfirmationOutcome.CANCELLED,
                                    ConfirmationOutcome.ABORTED -> {
                                        _pendingDestination.value = null
                                        resetRetryCounters()
                                        returnToStandby()
                                        return
                                    }
                                }
                            }
                        }

                        else -> {
                            if (handleUnclearDestinationRetry()) {
                                returnToStandby()
                                return
                            }
                        }
                    }
                }

                SttResult.NoMatchOrTimeout,
                is SttResult.Error -> {
                    if (handleUnclearDestinationRetry()) {
                        returnToStandby()
                        return
                    }
                }
            }
        }
    }

    /**
     * Increments destination retry count (UC-02 Alt 4a, max 3 retries).
     * Returns true if the retry cap has been reached and flow should abort to standby.
     */
    private suspend fun handleUnclearDestinationRetry(): Boolean {
        val nextRetry = _destinationRetryCount.value + 1
        _destinationRetryCount.value = nextRetry
        return if (nextRetry >= MAX_DESTINATION_RETRIES) {
            audioPriorityManager.speakSystemPromptAndAwait(
                prompt = localeConfig.destinationAbortedPrompt,
                flush = false
            )
            true
        } else {
            audioPriorityManager.speakSystemPromptAndAwait(
                prompt = localeConfig.repeatDestinationPrompt,
                flush = false
            )
            false
        }
    }

    /**
     * UC-03 Verbal Confirmation ("Yes" / "No" / "Cancel", max 2 retries per UC-03 Alt 4b).
     */
    private suspend fun runConfirmationFlow(candidate: DestinationCandidate): ConfirmationOutcome {
        _sessionState.value = AppSessionState.CONFIRMING
        _confirmationRetryCount.value = 0

        announceDestinationAndConfirmationPrompt(candidate)

        while (true) {
            stopVoskBeforeStt()
            val sttResult = sttPort.listenOnce(localeConfig.activeLocale)

            when (sttResult) {
                is SttResult.Success -> {
                    _lastTranscript.value = sttResult.transcript
                    when (intentClassifier.classifyConfirmation(sttResult.transcript)) {
                        VoiceCommand.Confirm -> return ConfirmationOutcome.CONFIRMED
                        VoiceCommand.Reject -> return ConfirmationOutcome.REJECTED
                        VoiceCommand.Cancel,
                        VoiceCommand.StopNavigation -> {
                            audioPriorityManager.speakSystemPromptAndAwait(
                                prompt = localeConfig.cancelledPrompt,
                                flush = false
                            )
                            return ConfirmationOutcome.CANCELLED
                        }

                        VoiceCommand.Repeat -> {
                            announceDestinationAndConfirmationPrompt(candidate)
                        }

                        else -> {
                            if (handleUnclearConfirmationRetry()) {
                                return ConfirmationOutcome.ABORTED
                            }
                        }
                    }
                }

                SttResult.NoMatchOrTimeout,
                is SttResult.Error -> {
                    if (handleUnclearConfirmationRetry()) {
                        return ConfirmationOutcome.ABORTED
                    }
                }
            }
        }
    }

    private suspend fun announceDestinationAndConfirmationPrompt(candidate: DestinationCandidate) {
        audioPriorityManager.speakSystemPromptAndAwait(
            prompt = localeConfig.formatDestinationAnnouncement(candidate.resolvedName),
            flush = false
        )
        audioPriorityManager.speakSystemPromptAndAwait(
            prompt = localeConfig.confirmationPrompt,
            flush = false
        )
    }

    private suspend fun handleUnclearConfirmationRetry(): Boolean {
        val nextRetry = _confirmationRetryCount.value + 1
        _confirmationRetryCount.value = nextRetry
        return if (nextRetry >= MAX_CONFIRMATION_RETRIES) {
            audioPriorityManager.speakSystemPromptAndAwait(
                prompt = localeConfig.confirmationAbortedPrompt,
                flush = false
            )
            true
        } else {
            audioPriorityManager.speakSystemPromptAndAwait(
                prompt = localeConfig.repeatConfirmationPrompt,
                flush = false
            )
            false
        }
    }

    private suspend fun startActiveSession(destination: DestinationCandidate) {
        _pendingDestination.value = null
        _activeDestination.value = destination
        resetRetryCounters()
        _sessionState.value = AppSessionState.ACTIVE_SESSION

        audioPriorityManager.speakSystemPromptAndAwait(
            prompt = localeConfig.sessionStartedPrompt,
            flush = false
        )

        navigationEngine.startNavigation(destination)
        sessionCallbacks.onStartActiveSession(destination)

        // Resume Vosk with offline active-session command grammar (FR-14, UC-09) after STT finished.
        if (faultHandler.micPermissionGranted.value && wakeWordPort.isInitialized) {
            startVoskMode(VoskGrammarMode.ACTIVE_SESSION_COMMANDS)
        }
    }

    private fun onVoskPhrase(rawText: String) {
        if (intentClassifier.isUnknownOrBlank(rawText)) {
            // UC-01 Alt 2a: ignore [unk] / false triggers silently.
            return
        }
        val cleanText = intentClassifier.extractVoskText(rawText)
        _lastTranscript.value = cleanText

        when (_sessionState.value) {
            AppSessionState.LISTENING_WAKE_WORD -> {
                if (intentClassifier.isWakeWord(cleanText)) {
                    handleWakeWordDetected()
                }
            }

            AppSessionState.ACTIVE_SESSION -> {
                handleActiveSessionUtterance(cleanText)
            }

            AppSessionState.FAULT -> {
                handleFaultRecoveryUtterance(cleanText)
            }

            else -> Unit
        }
    }

    /**
     * Handles active-session voice commands ("Stop navigation", "Cancel", "Retry", "Repeat")
     * and UC-09 Alt 2a bounded retries (max 2 retries while keeping obstacle alerts active).
     */
    override fun handleActiveSessionUtterance(utterance: String) {
        if (_sessionState.value != AppSessionState.ACTIVE_SESSION) {
            val cmd = intentClassifier.classifyActiveSessionCommand(utterance)
            if (cmd == VoiceCommand.StopNavigation || cmd == VoiceCommand.Cancel) {
                stopSession()
            }
            return
        }

        _lastTranscript.value = intentClassifier.extractVoskText(utterance)
        val awaitingOutageDecision =
            faultHandler.outageState.value.phase == OutageRecoveryPhase.AWAITING_USER_DECISION

        when (intentClassifier.classifyActiveSessionCommand(utterance)) {
            VoiceCommand.StopNavigation,
            VoiceCommand.Cancel -> {
                if (awaitingOutageDecision && sessionCallbacks.onStopNavigationDuringOutage()) {
                    _activeDestination.value = null
                    _stopRetryCount.value = 0
                    if (faultHandler.micPermissionGranted.value && wakeWordPort.isInitialized) {
                        startVoskMode(VoskGrammarMode.ACTIVE_SESSION_COMMANDS)
                    }
                } else {
                    stopSession()
                }
            }

            VoiceCommand.Repeat -> {
                _stopRetryCount.value = 0
                if (!sessionCallbacks.onRepeatCueRequested()) {
                    navigationEngine.repeatCurrentCue()
                }
            }

            VoiceCommand.Retry -> {
                _stopRetryCount.value = 0
                if (sessionCallbacks.onRetryNavigationRequested()) {
                    if (faultHandler.micPermissionGranted.value && wakeWordPort.isInitialized) {
                        startVoskMode(VoskGrammarMode.ACTIVE_SESSION_COMMANDS)
                    }
                } else {
                    navigationEngine.emitSimulatedNextCue()
                }
            }

            else -> {
                // UC-09 Alt 2a: Unclear stop/cancel command permits max 2 retries
                // while keeping real-time obstacle alerts active.
                val nextRetry = _stopRetryCount.value + 1
                _stopRetryCount.value = nextRetry
                if (nextRetry >= MAX_STOP_RETRIES) {
                    _stopRetryCount.value = 0
                    audioPriorityManager.announceSystemPrompt(
                        prompt = localeConfig.stopCommandAbortedPrompt,
                        flush = false
                    )
                } else {
                    audioPriorityManager.announceSystemPrompt(
                        prompt = localeConfig.repeatStopCommandPrompt,
                        flush = false
                    )
                }
            }
        }
    }

    /**
     * Handles UC-01 Exc 3a fault recovery ("Retry" or "Exit").
     */
    override fun handleFaultRecoveryUtterance(utterance: String) {
        if (_sessionState.value != AppSessionState.FAULT) return
        when (intentClassifier.classifyFaultRecovery(utterance)) {
            VoiceCommand.Retry -> {
                faultHandler.clearRecoveryPrompt()
                startWakeWordListening()
            }

            VoiceCommand.Exit,
            VoiceCommand.Cancel -> {
                faultHandler.clearRecoveryPrompt()
                stopListening()
                audioPriorityManager.announceSystemPrompt(
                    prompt = localeConfig.exitingPrompt,
                    flush = true
                )
                sessionCallbacks.onExitRequested()
            }

            else -> Unit
        }
    }

    override fun onOutageDecisionPrompted() {
        if (_sessionState.value == AppSessionState.ACTIVE_SESSION &&
            faultHandler.micPermissionGranted.value &&
            wakeWordPort.isInitialized
        ) {
            startVoskMode(VoskGrammarMode.OUTAGE_RECOVERY)
        }
    }

    override fun onSessionArrived() {
        interactionJob?.cancel()
        interactionJob = null
        manualCommandJob?.cancel()
        manualCommandJob = null
        sttPort.cancel()
        _activeDestination.value = null
        _pendingDestination.value = null
        resetRetryCounters()
        returnToStandby()
    }

    /**
     * UC-09 Stop / Cancel:
     * - Active session -> halts Vision + Navigation cleanly and announces "Navigation stopped".
     * - Setup flow (Destination/Confirmation) -> cancels STT cleanly and announces cancellation.
     * - Idle / Standby -> announces "No active navigation session".
     */
    override fun stopSession() {
        val currentState = _sessionState.value
        when (currentState) {
            AppSessionState.ACTIVE_SESSION -> {
                interactionJob?.cancel()
                interactionJob = null
                manualCommandJob?.cancel()
                manualCommandJob = null
                sttPort.cancel()
                wakeWordPort.stopListening()
                _isListening.value = false

                navigationEngine.stopNavigation()
                sessionCallbacks.onStopActiveSession()
                audioPriorityManager.clearAndStop()

                _activeDestination.value = null
                _pendingDestination.value = null
                resetRetryCounters()

                audioPriorityManager.announceSystemPrompt(
                    prompt = localeConfig.navigationStoppedPrompt,
                    flush = true
                )
                returnToStandby()
            }

            AppSessionState.CAPTURING_DESTINATION,
            AppSessionState.CONFIRMING -> {
                interactionJob?.cancel()
                interactionJob = null
                sttPort.cancel()
                _pendingDestination.value = null
                resetRetryCounters()
                audioPriorityManager.announceSystemPrompt(
                    prompt = localeConfig.cancelledPrompt,
                    flush = true
                )
                returnToStandby()
            }

            else -> {
                audioPriorityManager.announceSystemPrompt(
                    prompt = localeConfig.noActiveSessionPrompt,
                    flush = false
                )
            }
        }
    }

    override fun shutdown() {
        wakeWordEnabled = false
        lifecycleJob?.cancel()
        lifecycleJob = null
        interactionJob?.cancel()
        interactionJob = null
        manualCommandJob?.cancel()
        manualCommandJob = null
        sttPort.cancel()
        sttPort.shutdown()
        wakeWordPort.stopListening()
        wakeWordPort.shutdown()
        _isListening.value = false
        _sessionState.value = AppSessionState.IDLE
    }

    private fun stopVoskBeforeStt() {
        if (wakeWordPort.isListening) {
            wakeWordPort.stopListening()
        }
        _isListening.value = false
    }

    private fun startVoskMode(mode: VoskGrammarMode): Boolean {
        val started = wakeWordPort.startListening(mode, wakeWordListener)
        _isListening.value = started
        return started
    }

    private fun returnToStandby() {
        sttPort.cancel()
        if (wakeWordEnabled && faultHandler.micPermissionGranted.value && wakeWordPort.isInitialized) {
            val resumed = startVoskMode(VoskGrammarMode.PASSIVE_WAKE_WORD)
            _sessionState.value = if (resumed) {
                AppSessionState.LISTENING_WAKE_WORD
            } else {
                AppSessionState.IDLE
            }
        } else {
            wakeWordPort.stopListening()
            _isListening.value = false
            _sessionState.value = AppSessionState.IDLE
        }
    }

    private fun resetRetryCounters() {
        _destinationRetryCount.value = 0
        _confirmationRetryCount.value = 0
        _stopRetryCount.value = 0
    }

    companion object {
        const val MAX_DESTINATION_RETRIES: Int = 3
        const val MAX_CONFIRMATION_RETRIES: Int = 2
        const val MAX_STOP_RETRIES: Int = 2
    }
}

/**
 * Slice 1 no-op stub retained for isolated previews or tests without voice hardware.
 */
class NoOpVoiceController(
    override val localeConfig: VoiceLocaleConfig = VoiceLocaleConfig.EN_US
) : VoiceController {
    private val _isListening = MutableStateFlow(false)
    override val isListening: StateFlow<Boolean> = _isListening.asStateFlow()

    private val _sessionState = MutableStateFlow(AppSessionState.IDLE)
    override val sessionState: StateFlow<AppSessionState> = _sessionState.asStateFlow()

    private val _pendingDestination = MutableStateFlow<DestinationCandidate?>(null)
    override val pendingDestination: StateFlow<DestinationCandidate?> = _pendingDestination.asStateFlow()

    private val _activeDestination = MutableStateFlow<DestinationCandidate?>(null)
    override val activeDestination: StateFlow<DestinationCandidate?> = _activeDestination.asStateFlow()

    private val _lastTranscript = MutableStateFlow("")
    override val lastTranscript: StateFlow<String> = _lastTranscript.asStateFlow()

    private val _destinationRetryCount = MutableStateFlow(0)
    override val destinationRetryCount: StateFlow<Int> = _destinationRetryCount.asStateFlow()

    private val _confirmationRetryCount = MutableStateFlow(0)
    override val confirmationRetryCount: StateFlow<Int> = _confirmationRetryCount.asStateFlow()

    private val _stopRetryCount = MutableStateFlow(0)
    override val stopRetryCount: StateFlow<Int> = _stopRetryCount.asStateFlow()

    override fun startWakeWordListening() = Unit
    override fun stopListening() = Unit
    override fun promptDestination() = Unit
    override fun handleWakeWordDetected() = Unit
    override fun handleActiveSessionUtterance(utterance: String) = Unit
    override fun handleFaultRecoveryUtterance(utterance: String) = Unit
    override fun stopSession() = Unit
    override fun shutdown() = Unit
}
