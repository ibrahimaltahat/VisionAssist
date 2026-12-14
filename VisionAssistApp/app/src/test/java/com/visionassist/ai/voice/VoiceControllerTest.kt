package com.visionassist.ai.voice

import com.visionassist.ai.audio.DefaultAudioPriorityManager
import com.visionassist.ai.audio.HapticsPort
import com.visionassist.ai.audio.TtsPort
import com.visionassist.ai.audio.TtsQueueMode
import com.visionassist.ai.audio.TtsUtteranceListener
import com.visionassist.ai.core.AppSessionState
import com.visionassist.ai.core.DestinationCandidate
import com.visionassist.ai.core.FaultSource
import com.visionassist.ai.core.VoiceLocaleConfig
import com.visionassist.ai.fault.PermissionFaultHandler
import com.visionassist.ai.navigation.Slice2StubNavigationEngine
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.Locale

@OptIn(ExperimentalCoroutinesApi::class)
class VoiceControllerTest {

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
            // Complete immediately so speakSystemPromptAndAwait resolves deterministically.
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

    private class FakeWakeWordPort(
        private val eventLog: MutableList<String>,
        var initShouldSucceed: Boolean = true
    ) : WakeWordPort {
        override var isInitialized: Boolean = false
        override var isListening: Boolean = false
        override var currentMode: VoskGrammarMode? = null
        var activeListener: WakeWordListener? = null

        override suspend fun initialize(): Boolean {
            isInitialized = initShouldSucceed
            eventLog.add("VOSK_INIT:$initShouldSucceed")
            return initShouldSucceed
        }

        override fun startListening(mode: VoskGrammarMode, listener: WakeWordListener): Boolean {
            if (!isInitialized) return false
            isListening = true
            currentMode = mode
            activeListener = listener
            eventLog.add("VOSK_START:$mode")
            return true
        }

        override fun stopListening() {
            if (isListening) {
                isListening = false
                currentMode = null
                eventLog.add("VOSK_STOP")
            }
        }

        override fun shutdown() {
            stopListening()
            isInitialized = false
        }

        fun simulatePhrase(text: String) {
            activeListener?.onPhraseRecognized(text)
        }
    }

    private class ScriptedSttPort(
        private val eventLog: MutableList<String>,
        private val wakeWordPort: FakeWakeWordPort,
        responses: List<SttResult>
    ) : SttPort {
        private val queue = ArrayDeque(responses)
        var overlapDetected = false

        override fun isAvailable(): Boolean = true

        override suspend fun listenOnce(locale: Locale, timeoutMs: Long): SttResult {
            if (wakeWordPort.isListening) {
                overlapDetected = true
            }
            eventLog.add("STT_START")
            val result = if (queue.isNotEmpty()) queue.removeFirst() else SttResult.NoMatchOrTimeout
            eventLog.add("STT_END")
            return result
        }

        override fun cancel() = Unit
        override fun shutdown() = Unit
    }

    private class RecordingSessionCallbacks : SessionLifecycleCallbacks {
        val startedDestinations = mutableListOf<DestinationCandidate>()
        var stopCount = 0
        var exitCount = 0

        override fun onStartActiveSession(destination: DestinationCandidate) {
            startedDestinations.add(destination)
        }

        override fun onStopActiveSession() {
            stopCount++
        }

        override fun onExitRequested() {
            exitCount++
        }
    }

    private data class TestHarness(
        val controller: DefaultVoiceController,
        val wakeWordPort: FakeWakeWordPort,
        val sttPort: ScriptedSttPort,
        val ttsPort: RecordingTtsPort,
        val faultHandler: PermissionFaultHandler,
        val navEngine: Slice2StubNavigationEngine,
        val callbacks: RecordingSessionCallbacks,
        val eventLog: MutableList<String>,
        val localeConfig: VoiceLocaleConfig
    )

    private fun TestScope.createHarness(
        sttResponses: List<SttResult> = emptyList(),
        micGranted: Boolean = true,
        voskInitSucceeds: Boolean = true
    ): TestHarness {
        val localeConfig = VoiceLocaleConfig.EN_US
        val eventLog = mutableListOf<String>()
        val faultHandler = PermissionFaultHandler(localeConfig = localeConfig).apply {
            onMicPermissionResult(micGranted)
        }
        val ttsPort = RecordingTtsPort()
        val audioManager = DefaultAudioPriorityManager(
            ttsPort = ttsPort,
            hapticsPort = NoOpHapticsPort(),
            faultHandler = faultHandler,
            localeConfig = localeConfig
        )
        val navEngine = Slice2StubNavigationEngine(audioManager, localeConfig)
        val wakeWordPort = FakeWakeWordPort(eventLog, initShouldSucceed = voskInitSucceeds)
        val sttPort = ScriptedSttPort(eventLog, wakeWordPort, sttResponses)
        val callbacks = RecordingSessionCallbacks()

        val controller = DefaultVoiceController(
            wakeWordPort = wakeWordPort,
            sttPort = sttPort,
            audioPriorityManager = audioManager,
            navigationEngine = navEngine,
            faultHandler = faultHandler,
            sessionCallbacks = callbacks,
            scope = this,
            localeConfig = localeConfig
        )

        return TestHarness(
            controller = controller,
            wakeWordPort = wakeWordPort,
            sttPort = sttPort,
            ttsPort = ttsPort,
            faultHandler = faultHandler,
            navEngine = navEngine,
            callbacks = callbacks,
            eventLog = eventLog,
            localeConfig = localeConfig
        )
    }

    @Test
    fun fullVoiceFlowExecutesActivationDisclaimerConfirmationActiveSessionAndStopWithStrictMicArbitration() =
        runTest {
            val h = createHarness(
                sttResponses = listOf(
                    SttResult.Success("Central Station"),
                    SttResult.Success("Yes")
                )
            )

            h.controller.startWakeWordListening()
            advanceUntilIdle()
            assertEquals(AppSessionState.LISTENING_WAKE_WORD, h.controller.sessionState.value)
            assertEquals(VoskGrammarMode.PASSIVE_WAKE_WORD, h.wakeWordPort.currentMode)

            // UC-01 Alt 2a: [unk] false trigger is ignored silently.
            h.wakeWordPort.simulatePhrase("[unk]")
            advanceUntilIdle()
            assertEquals(AppSessionState.LISTENING_WAKE_WORD, h.controller.sessionState.value)
            assertTrue(h.ttsPort.spokenTexts.isEmpty())

            // UC-01 -> UC-02 -> UC-03 -> Active Session.
            h.wakeWordPort.simulatePhrase("hey vision")
            advanceUntilIdle()

            assertFalse(h.sttPort.overlapDetected, "Vosk must NEVER overlap with Android SpeechRecognizer")
            assertEquals(AppSessionState.ACTIVE_SESSION, h.controller.sessionState.value)
            assertEquals("Central Station", h.controller.activeDestination.value?.resolvedName)
            assertTrue(h.navEngine.isNavigating.value)
            assertEquals(1, h.callbacks.startedDestinations.size)
            assertEquals(VoskGrammarMode.ACTIVE_SESSION_COMMANDS, h.wakeWordPort.currentMode)

            // Verify exact UC-01 activation sequence including 9-word safety disclaimer before destination prompt.
            val readyIdx = h.ttsPort.spokenTexts.indexOf(h.localeConfig.readyPrompt)
            val disclaimerIdx = h.ttsPort.spokenTexts.indexOf(h.localeConfig.safetyDisclaimer)
            val destPromptIdx = h.ttsPort.spokenTexts.indexOf(h.localeConfig.destinationPrompt)
            val confirmPromptIdx = h.ttsPort.spokenTexts.indexOf(h.localeConfig.confirmationPrompt)
            assertTrue(readyIdx >= 0)
            assertEquals(readyIdx + 1, disclaimerIdx)
            assertEquals(disclaimerIdx + 1, destPromptIdx)
            assertTrue(confirmPromptIdx > destPromptIdx)
            assertEquals(9, h.localeConfig.safetyDisclaimer.split(" ").size)

            // Verify strict Mic Arbitration sequence: VOSK_STOP precedes STT_START, VOSK_START follows STT_END.
            assertEquals(
                listOf(
                    "VOSK_INIT:true",
                    "VOSK_START:PASSIVE_WAKE_WORD",
                    "VOSK_STOP",
                    "STT_START",
                    "STT_END",
                    "STT_START",
                    "STT_END",
                    "VOSK_START:ACTIVE_SESSION_COMMANDS"
                ),
                h.eventLog
            )

            // UC-09: "Stop navigation" halts session cleanly and resumes passive wake-word listening.
            h.wakeWordPort.simulatePhrase("stop navigation")
            advanceUntilIdle()

            assertEquals(AppSessionState.LISTENING_WAKE_WORD, h.controller.sessionState.value)
            assertFalse(h.navEngine.isNavigating.value)
            assertNull(h.controller.activeDestination.value)
            assertEquals(1, h.callbacks.stopCount)
            assertTrue(h.ttsPort.spokenTexts.contains(h.localeConfig.navigationStoppedPrompt))
            assertEquals(VoskGrammarMode.PASSIVE_WAKE_WORD, h.wakeWordPort.currentMode)
        }

    @Test
    fun rejectionNoDiscardsCandidateAndRepromptsDestinationUntilConfirmed() = runTest {
        val h = createHarness(
            sttResponses = listOf(
                SttResult.Success("Old Market"),
                SttResult.Success("No"),
                SttResult.Success("City Library"),
                SttResult.Success("Yes")
            )
        )

        h.controller.startWakeWordListening()
        advanceUntilIdle()
        h.wakeWordPort.simulatePhrase("hey vision")
        advanceUntilIdle()

        assertEquals(AppSessionState.ACTIVE_SESSION, h.controller.sessionState.value)
        assertEquals("City Library", h.controller.activeDestination.value?.resolvedName)
        assertTrue(h.ttsPort.spokenTexts.contains(h.localeConfig.destinationRejectedPrompt))
        assertFalse(h.sttPort.overlapDetected)
    }

    @Test
    fun cancelWorksAtDestinationEntryConfirmationAndIdleReportsNoActiveSession() = runTest {
        // 1. Stop/Cancel when idle -> "No active navigation session".
        val idleHarness = createHarness()
        idleHarness.controller.stopSession()
        advanceUntilIdle()
        assertEquals(listOf(idleHarness.localeConfig.noActiveSessionPrompt), idleHarness.ttsPort.spokenTexts)

        // 2. Cancel during Destination Entry (UC-02 Alt 4b).
        val destCancel = createHarness(
            sttResponses = listOf(SttResult.Success("Cancel"))
        )
        destCancel.controller.startWakeWordListening()
        advanceUntilIdle()
        destCancel.wakeWordPort.simulatePhrase("hey vision")
        advanceUntilIdle()

        assertEquals(AppSessionState.LISTENING_WAKE_WORD, destCancel.controller.sessionState.value)
        assertNull(destCancel.controller.activeDestination.value)
        assertTrue(destCancel.ttsPort.spokenTexts.contains(destCancel.localeConfig.cancelledPrompt))
        assertTrue(destCancel.wakeWordPort.isListening)
        assertFalse(destCancel.sttPort.overlapDetected)

        // 3. Cancel during Verbal Confirmation (UC-03 Alt 4c).
        val confirmCancel = createHarness(
            sttResponses = listOf(
                SttResult.Success("Grand Mosque"),
                SttResult.Success("Cancel")
            )
        )
        confirmCancel.controller.startWakeWordListening()
        advanceUntilIdle()
        confirmCancel.wakeWordPort.simulatePhrase("hey vision")
        advanceUntilIdle()

        assertEquals(AppSessionState.LISTENING_WAKE_WORD, confirmCancel.controller.sessionState.value)
        assertNull(confirmCancel.controller.pendingDestination.value)
        assertNull(confirmCancel.controller.activeDestination.value)
        assertTrue(confirmCancel.ttsPort.spokenTexts.contains(confirmCancel.localeConfig.cancelledPrompt))
        assertTrue(confirmCancel.wakeWordPort.isListening)
        assertFalse(confirmCancel.sttPort.overlapDetected)
    }

    @Test
    fun boundedRetriesEnforceThreeDestinationTwoConfirmationAndTwoStopCancelRetries() = runTest {
        // 1. Destination entry: max 3 retries (UC-02 Alt 4a) -> aborts cleanly to standby & resumes Vosk.
        val destRetry = createHarness(
            sttResponses = listOf(
                SttResult.NoMatchOrTimeout,
                SttResult.NoMatchOrTimeout,
                SttResult.NoMatchOrTimeout
            )
        )
        destRetry.controller.startWakeWordListening()
        advanceUntilIdle()
        destRetry.wakeWordPort.simulatePhrase("hey vision")
        advanceUntilIdle()

        assertEquals(3, destRetry.controller.destinationRetryCount.value)
        assertEquals(AppSessionState.LISTENING_WAKE_WORD, destRetry.controller.sessionState.value)
        assertEquals(2, destRetry.ttsPort.spokenTexts.count { it == destRetry.localeConfig.repeatDestinationPrompt })
        assertTrue(destRetry.ttsPort.spokenTexts.contains(destRetry.localeConfig.destinationAbortedPrompt))
        assertTrue(destRetry.wakeWordPort.isListening)
        assertFalse(destRetry.sttPort.overlapDetected)

        // 2. Confirmation: max 2 retries (UC-03 Alt 4b) -> aborts cleanly to standby & resumes Vosk.
        val confirmRetry = createHarness(
            sttResponses = listOf(
                SttResult.Success("Main Hospital"),
                SttResult.Success("maybe"),
                SttResult.NoMatchOrTimeout
            )
        )
        confirmRetry.controller.startWakeWordListening()
        advanceUntilIdle()
        confirmRetry.wakeWordPort.simulatePhrase("hey vision")
        advanceUntilIdle()

        assertEquals(AppSessionState.LISTENING_WAKE_WORD, confirmRetry.controller.sessionState.value)
        assertEquals(1, confirmRetry.ttsPort.spokenTexts.count { it == confirmRetry.localeConfig.repeatConfirmationPrompt })
        assertTrue(confirmRetry.ttsPort.spokenTexts.contains(confirmRetry.localeConfig.confirmationAbortedPrompt))
        assertNull(confirmRetry.controller.activeDestination.value)
        assertTrue(confirmRetry.wakeWordPort.isListening)
        assertFalse(confirmRetry.sttPort.overlapDetected)

        // 3. Stop/Cancel during active session: max 2 retries (UC-09 Alt 2a) while keeping session & obstacle alerts active.
        val stopRetry = createHarness(
            sttResponses = listOf(
                SttResult.Success("City Park"),
                SttResult.Success("Yes")
            )
        )
        stopRetry.controller.startWakeWordListening()
        advanceUntilIdle()
        stopRetry.wakeWordPort.simulatePhrase("hey vision")
        advanceUntilIdle()
        assertEquals(AppSessionState.ACTIVE_SESSION, stopRetry.controller.sessionState.value)

        // Unclear command 1 -> retry 1, stays ACTIVE_SESSION.
        stopRetry.controller.handleActiveSessionUtterance("mumble something")
        assertEquals(AppSessionState.ACTIVE_SESSION, stopRetry.controller.sessionState.value)
        assertEquals(1, stopRetry.controller.stopRetryCount.value)
        assertEquals(0, stopRetry.callbacks.stopCount)
        assertEquals(stopRetry.localeConfig.repeatStopCommandPrompt, stopRetry.ttsPort.spokenTexts.last())

        // Unclear command 2 -> hits cap (2), resets retry counter, announces continuing, stays ACTIVE_SESSION.
        stopRetry.controller.handleActiveSessionUtterance("unclear again")
        assertEquals(AppSessionState.ACTIVE_SESSION, stopRetry.controller.sessionState.value)
        assertEquals(0, stopRetry.controller.stopRetryCount.value)
        assertEquals(0, stopRetry.callbacks.stopCount)
        assertEquals(stopRetry.localeConfig.stopCommandAbortedPrompt, stopRetry.ttsPort.spokenTexts.last())
    }

    @Test
    fun micPermissionDenialAndVoskInitFailureTriggerIsolatedFaultPromptsAndRecovery() = runTest {
        // UC-01 Exc 2a: Mic permission denied announces required notice and does NOT open Vosk.
        val deniedHarness = createHarness(micGranted = false)
        deniedHarness.controller.startWakeWordListening()
        advanceUntilIdle()

        assertEquals(AppSessionState.FAULT, deniedHarness.controller.sessionState.value)
        assertFalse(deniedHarness.wakeWordPort.isListening)
        assertTrue(deniedHarness.eventLog.isEmpty())
        assertEquals(FaultSource.PERMISSION, deniedHarness.faultHandler.latestFault.value?.source)
        assertTrue(deniedHarness.ttsPort.spokenTexts.contains(deniedHarness.localeConfig.micPermissionRequiredPrompt))

        // UC-01 Exc 3a: Vosk init failure isolates fault, offers Retry or Exit, and recovers on Retry.
        val voskFailHarness = createHarness(micGranted = true, voskInitSucceeds = false)
        voskFailHarness.controller.startWakeWordListening()
        advanceUntilIdle()

        assertEquals(AppSessionState.FAULT, voskFailHarness.controller.sessionState.value)
        assertFalse(voskFailHarness.faultHandler.voiceHealthy.value)
        assertEquals(FaultSource.VOICE, voskFailHarness.faultHandler.latestFault.value?.source)
        assertTrue(voskFailHarness.ttsPort.spokenTexts.contains(voskFailHarness.localeConfig.initFailurePrompt))

        // Simulate Vosk becoming available and user saying "Retry".
        voskFailHarness.wakeWordPort.initShouldSucceed = true
        voskFailHarness.controller.handleFaultRecoveryUtterance("retry")
        advanceUntilIdle()

        assertEquals(AppSessionState.LISTENING_WAKE_WORD, voskFailHarness.controller.sessionState.value)
        assertTrue(voskFailHarness.faultHandler.voiceHealthy.value)
        assertTrue(voskFailHarness.wakeWordPort.isListening)
    }
}
