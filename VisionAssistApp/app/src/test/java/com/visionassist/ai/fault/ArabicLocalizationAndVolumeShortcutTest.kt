package com.visionassist.ai.fault

import com.visionassist.ai.VolumeUpDoublePressDetector
import com.visionassist.ai.audio.ConcisenessGate
import com.visionassist.ai.audio.DefaultAudioPriorityManager
import com.visionassist.ai.audio.HapticsPort
import com.visionassist.ai.audio.TtsPort
import com.visionassist.ai.audio.TtsQueueMode
import com.visionassist.ai.audio.TtsUtteranceListener
import com.visionassist.ai.core.AppSessionState
import com.visionassist.ai.core.BoundingBox
import com.visionassist.ai.core.DestinationCandidate
import com.visionassist.ai.core.DetectedObstacle
import com.visionassist.ai.core.ProximityLevel
import com.visionassist.ai.core.SpatialZone
import com.visionassist.ai.core.VoiceLocaleConfig
import com.visionassist.ai.navigation.DirectionsLegDto
import com.visionassist.ai.navigation.DirectionsResponseDto
import com.visionassist.ai.navigation.DirectionsRouteDto
import com.visionassist.ai.navigation.DirectionsStepDto
import com.visionassist.ai.navigation.GeoPoint
import com.visionassist.ai.navigation.GoogleMapsApiClient
import com.visionassist.ai.navigation.LatLngDto
import com.visionassist.ai.navigation.MapsApiResult
import com.visionassist.ai.navigation.Slice2StubNavigationEngine
import com.visionassist.ai.navigation.TextValueDto
import com.visionassist.ai.vision.ObstacleAnalyzer
import com.visionassist.ai.voice.DefaultVoiceController
import com.visionassist.ai.voice.IntentClassifier
import com.visionassist.ai.voice.SessionLifecycleCallbacks
import com.visionassist.ai.voice.SttPort
import com.visionassist.ai.voice.SttResult
import com.visionassist.ai.voice.VoiceCommand
import com.visionassist.ai.voice.VoskGrammarMode
import com.visionassist.ai.voice.WakeWordListener
import com.visionassist.ai.voice.WakeWordPort
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.Locale

@OptIn(ExperimentalCoroutinesApi::class)
class ArabicLocalizationAndVolumeShortcutTest {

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
    }

    private class ScriptedLocaleRecordingSttPort(
        private val eventLog: MutableList<String>,
        private val wakeWordPort: FakeWakeWordPort,
        responses: List<SttResult>,
        private val gateBeforeFirstResponse: CompletableDeferred<Unit>? = null
    ) : SttPort {
        private val queue = ArrayDeque(responses)
        val recordedLocales = mutableListOf<Locale>()
        var overlapDetected = false
        var listenCount = 0

        override fun isAvailable(): Boolean = true

        override suspend fun listenOnce(locale: Locale, timeoutMs: Long): SttResult {
            listenCount++
            if (wakeWordPort.isListening) {
                overlapDetected = true
            }
            recordedLocales.add(locale)
            eventLog.add("STT_START:${locale.toLanguageTag()}")
            if (listenCount == 1 && gateBeforeFirstResponse != null) {
                gateBeforeFirstResponse.await()
            }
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
        var repeatCount = 0

        override fun onStartActiveSession(destination: DestinationCandidate) {
            startedDestinations.add(destination)
        }

        override fun onStopActiveSession() {
            stopCount++
        }

        override fun onRepeatCueRequested(): Boolean {
            repeatCount++
            return true
        }
    }

    private data class ArabicVoiceHarness(
        val controller: DefaultVoiceController,
        val wakeWordPort: FakeWakeWordPort,
        val sttPort: ScriptedLocaleRecordingSttPort,
        val ttsPort: RecordingTtsPort,
        val faultHandler: PermissionFaultHandler,
        val navEngine: Slice2StubNavigationEngine,
        val callbacks: RecordingSessionCallbacks,
        val eventLog: MutableList<String>,
        val localeConfig: VoiceLocaleConfig
    )

    private fun TestScope.createArabicHarness(
        sttResponses: List<SttResult> = emptyList(),
        micGranted: Boolean = true,
        voskInitSucceeds: Boolean = true,
        gateBeforeFirstStt: CompletableDeferred<Unit>? = null
    ): ArabicVoiceHarness {
        val localeConfig = VoiceLocaleConfig.AR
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
        val sttPort = ScriptedLocaleRecordingSttPort(
            eventLog = eventLog,
            wakeWordPort = wakeWordPort,
            responses = sttResponses,
            gateBeforeFirstResponse = gateBeforeFirstStt
        )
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

        return ArabicVoiceHarness(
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
    fun forLocaleSelectsArabicForArabicLocalesAndEnglishOtherwise() {
        val genericAr = VoiceLocaleConfig.forLocale(Locale.forLanguageTag("ar"))
        assertTrue(genericAr.isArabic)
        assertEquals("ar", genericAr.languageTag)
        assertEquals(Locale.forLanguageTag("ar-JO"), genericAr.activeLocale)
        assertEquals("hey vision", genericAr.wakePhrase)

        val jordanAr = VoiceLocaleConfig.forLocale(Locale.forLanguageTag("ar-JO"))
        assertTrue(jordanAr.isArabic)
        assertEquals("ar", jordanAr.languageTag)
        assertEquals(Locale.forLanguageTag("ar-JO"), jordanAr.activeLocale)

        val egyptAr = VoiceLocaleConfig.forLocale(Locale.forLanguageTag("ar-EG"))
        assertTrue(egyptAr.isArabic)
        assertEquals("ar", egyptAr.languageTag)
        assertEquals(Locale.forLanguageTag("ar-EG"), egyptAr.activeLocale)

        val usEn = VoiceLocaleConfig.forLocale(Locale.US)
        assertFalse(usEn.isArabic)
        assertEquals(VoiceLocaleConfig.EN_US, usEn)

        val french = VoiceLocaleConfig.forLocale(Locale.FRANCE)
        assertFalse(french.isArabic)
        assertEquals(VoiceLocaleConfig.EN_US, french)
    }

    @Test
    fun allArabicSpokenPromptsSatisfyTwelveWordConcisenessCap() {
        val ar = VoiceLocaleConfig.AR
        val allPrompts = listOf(
            ar.readyPrompt,
            ar.safetyDisclaimer,
            ar.destinationPrompt,
            ar.confirmationPrompt,
            ar.navigationStoppedPrompt,
            ar.noActiveSessionPrompt,
            ar.arrivedPrompt,
            ar.micPermissionRequiredPrompt,
            ar.cameraPermissionRequiredPrompt,
            ar.visionFaultPrompt,
            ar.initFailurePrompt,
            ar.voskFaultPrompt,
            ar.repeatDestinationPrompt,
            ar.destinationNotFoundPrompt,
            ar.destinationAbortedPrompt,
            ar.repeatConfirmationPrompt,
            ar.confirmationAbortedPrompt,
            ar.repeatStopCommandPrompt,
            ar.stopCommandAbortedPrompt,
            ar.cancelledPrompt,
            ar.destinationRejectedPrompt,
            ar.sessionStartedPrompt,
            ar.exitingPrompt,
            ar.locationPermissionRequiredPrompt,
            ar.mapsApiKeyMissingPrompt,
            ar.gpsUnavailablePrompt,
            ar.networkUnavailablePrompt,
            ar.mapsApiUnavailablePrompt,
            ar.serviceRecoveredPrompt,
            ar.retryOrStopNavigationPrompt,
            ar.retryingNavigationPrompt,
            ar.noWalkingRoutePrompt,
            ar.reroutingPrompt,
            ar.audioGpsOnlyModePrompt,
            ar.localVisionOnlyModePrompt,
            ar.formatDestinationAnnouncement("المكتبة المركزية"),
            ar.formatSimulatedNavigationCue("المكتبة المركزية", 12)
        )

        for (prompt in allPrompts) {
            assertTrue(prompt.isNotBlank(), "Arabic prompt must not be blank")
            val words = ConcisenessGate.wordCount(prompt)
            assertTrue(
                words <= ConcisenessGate.MAX_WORDS,
                "Arabic prompt exceeded 12 words ($words): '$prompt'"
            )
        }
    }

    @Test
    fun arabicObstacleWarningsTranslateAllThirteenCocoLabelsAcrossAllZonesWithinBudget() {
        val ar = VoiceLocaleConfig.AR
        assertEquals(13, ObstacleAnalyzer.COCO_OBSTACLE_WHITELIST.size)

        for ((classId, englishLabel) in ObstacleAnalyzer.COCO_OBSTACLE_WHITELIST) {
            val expectedArabicLabel = ar.obstacleLabels[englishLabel]
            assertTrue(
                !expectedArabicLabel.isNullOrBlank(),
                "Missing Arabic translation for COCO label '$englishLabel'"
            )

            for (zone in SpatialZone.entries) {
                val obstacle = DetectedObstacle(
                    classId = classId,
                    label = englishLabel,
                    confidence = 0.90f,
                    boundingBox = BoundingBox(0.3f, 0.3f, 0.6f, 0.85f),
                    spatialZone = zone,
                    proximityLevel = ProximityLevel.IMMEDIATE,
                    proximityScore = 0.85f
                )
                val warning = ar.formatObstacleWarning(obstacle)
                assertTrue(
                    warning.startsWith(expectedArabicLabel!!),
                    "Expected warning '$warning' to start with '$expectedArabicLabel'"
                )
                assertNotEquals(
                    englishLabel.lowercase(Locale.US),
                    warning.lowercase(Locale.US)
                )
                val wordCount = ConcisenessGate.wordCount(warning)
                assertTrue(
                    wordCount <= 4 && wordCount <= ConcisenessGate.MAX_WORDS,
                    "Arabic obstacle warning exceeded conciseness target ($wordCount words): '$warning'"
                )
            }
        }

        // Spot-check natural phrasing across CENTER, LEFT, RIGHT.
        assertEquals(
            "سيارة أمامك",
            ar.formatObstacleWarning(
                DetectedObstacle(2, "car", 0.9f, BoundingBox(0.35f, 0.3f, 0.65f, 0.85f), SpatialZone.CENTER, ProximityLevel.IMMEDIATE, 0.85f)
            )
        )
        assertEquals(
            "شخص على اليسار",
            ar.formatObstacleWarning(
                DetectedObstacle(0, "person", 0.9f, BoundingBox(0.05f, 0.3f, 0.25f, 0.85f), SpatialZone.LEFT, ProximityLevel.IMMEDIATE, 0.85f)
            )
        )
        assertEquals(
            "حافلة على اليمين",
            ar.formatObstacleWarning(
                DetectedObstacle(5, "bus", 0.9f, BoundingBox(0.75f, 0.3f, 0.95f, 0.85f), SpatialZone.RIGHT, ProximityLevel.IMMEDIATE, 0.85f)
            )
        )
    }

    @Test
    fun arabicWalkingStepCuePluralizesCorrectlyEnforcesTwelveWordsAndLocalizesMapsFallback() {
        val ar = VoiceLocaleConfig.AR

        val oneStep = ar.formatWalkingStepCue("انعطف يساراً", 1)
        assertEquals("انعطف يساراً لمسافة خطوة واحدة", oneStep)
        assertTrue(ConcisenessGate.wordCount(oneStep) <= 12)

        val twoSteps = ar.formatWalkingStepCue("انعطف يميناً", 2)
        assertEquals("انعطف يميناً لمسافة خطوتين", twoSteps)
        assertTrue(ConcisenessGate.wordCount(twoSteps) <= 12)

        val fiveSteps = ar.formatWalkingStepCue("تابع السير", 5)
        assertEquals("تابع السير لمسافة 5 خطوات", fiveSteps)
        assertTrue(ConcisenessGate.wordCount(fiveSteps) <= 12)

        val twentyFiveSteps = ar.formatWalkingStepCue("اتجه شمالاً نحو الشارع الرئيسي", 25)
        assertEquals("اتجه شمالاً نحو الشارع الرئيسي لمسافة 25 خطوة", twentyFiveSteps)
        assertTrue(ConcisenessGate.wordCount(twentyFiveSteps) <= 12)

        // Blank instruction falls back to localized Arabic straight instruction.
        assertEquals("تابع السير للأمام لمسافة 5 خطوات", ar.formatWalkingStepCue("   ", 5))

        // Long verbose Arabic instruction is truncated strictly to <= 12 words while keeping the step suffix intact.
        val longArabic =
            "انعطف يساراً عند التقاطع الكبير بجانب الحديقة الوطنية والمبنى التاريخي القديم ثم واصل السير عبر الرصيف الغربي الواسع جداً"
        val capped = ar.formatWalkingStepCue(longArabic, 25)
        assertTrue(
            ConcisenessGate.wordCount(capped) <= 12,
            "Long Arabic cue exceeded 12 words: '$capped'"
        )
        assertTrue(
            capped.endsWith("لمسافة 25 خطوة"),
            "Step count suffix must be preserved inside 12-word cap: '$capped'"
        )

        // GoogleMapsApiClient uses localized fallback instruction when htmlInstructions is blank.
        val client = GoogleMapsApiClient(apiKey = "test-key", localeConfig = ar)
        val parsed = client.parseDirectionsResponse(
            origin = GeoPoint(31.95, 35.91),
            destination = DestinationCandidate("الجامعة", "الجامعة الأردنية", 32.01, 35.87),
            response = DirectionsResponseDto(
                status = "OK",
                routes = listOf(
                    DirectionsRouteDto(
                        legs = listOf(
                            DirectionsLegDto(
                                distance = TextValueDto("10 m", 10),
                                steps = listOf(
                                    DirectionsStepDto(
                                        distance = TextValueDto("10 m", 10),
                                        htmlInstructions = "   ",
                                        startLocation = LatLngDto(31.95, 35.91),
                                        endLocation = LatLngDto(31.9501, 35.91)
                                    )
                                )
                            )
                        )
                    )
                )
            )
        )
        assertTrue(parsed is MapsApiResult.Success)
        assertEquals(
            ar.defaultContinueStraightInstruction,
            (parsed as MapsApiResult.Success).data.steps.first().instruction
        )
    }

    @Test
    fun arabicIntentClassifierNormalizesDiacriticsAndVariantsAndAcceptsHybridEnglishVoskCommands() {
        val classifier = IntentClassifier(VoiceLocaleConfig.AR)

        // Arabic diacritics, tatweel, Alef variants, Ta Marbuta, and Alef Maqsura normalization.
        assertEquals("الغاء", classifier.normalize("إلغاء"))
        assertEquals("الغاء", classifier.normalize("الغاء"))
        assertEquals("اوقف الملاحه", classifier.normalize("أَوْقِفْ الْمَلَاحَةَ"))
        assertEquals("اوقف الملاحه", classifier.normalize("اوقف الملاحه"))
        assertEquals("اعد", classifier.normalize("أَعِـدْ"))

        // Arabic confirmation intents.
        assertEquals(VoiceCommand.Confirm, classifier.classifyConfirmation("نَعَمْ"))
        assertEquals(VoiceCommand.Confirm, classifier.classifyConfirmation("أيوه"))
        assertEquals(VoiceCommand.Confirm, classifier.classifyConfirmation("تأكيد"))
        assertEquals(VoiceCommand.Reject, classifier.classifyConfirmation("لا"))
        assertEquals(VoiceCommand.Reject, classifier.classifyConfirmation("خطا"))
        assertEquals(VoiceCommand.Cancel, classifier.classifyConfirmation("إلغاء"))
        assertEquals(VoiceCommand.Cancel, classifier.classifyConfirmation("الغاء"))

        // Arabic active-session commands.
        assertEquals(VoiceCommand.StopNavigation, classifier.classifyActiveSessionCommand("أوقف الملاحة"))
        assertEquals(VoiceCommand.StopNavigation, classifier.classifyActiveSessionCommand("اوقف الملاحه"))
        assertEquals(VoiceCommand.Cancel, classifier.classifyActiveSessionCommand("إلغاء"))
        assertEquals(VoiceCommand.Cancel, classifier.classifyActiveSessionCommand("الغاء"))
        assertEquals(VoiceCommand.Repeat, classifier.classifyActiveSessionCommand("أعد"))
        assertEquals(VoiceCommand.Repeat, classifier.classifyActiveSessionCommand("اعد"))
        assertEquals(VoiceCommand.Repeat, classifier.classifyActiveSessionCommand("كرر"))
        assertEquals(VoiceCommand.Retry, classifier.classifyActiveSessionCommand("إعادة"))
        assertEquals(VoiceCommand.Retry, classifier.classifyActiveSessionCommand("أعد المحاولة"))
        assertEquals(VoiceCommand.Retry, classifier.classifyActiveSessionCommand("حاول مجدداً"))

        // Hybrid English Vosk offline commands still work in Arabic mode.
        assertTrue(classifier.isWakeWord("""{"text" : "hey vision"}"""))
        assertEquals(VoiceCommand.StopNavigation, classifier.classifyActiveSessionCommand("stop navigation"))
        assertEquals(VoiceCommand.Repeat, classifier.classifyActiveSessionCommand("repeat"))
        assertEquals(VoiceCommand.Retry, classifier.classifyActiveSessionCommand("retry"))
        assertEquals(VoiceCommand.Cancel, classifier.classifyActiveSessionCommand("cancel"))

        // Fault recovery supports both Arabic and English.
        assertEquals(VoiceCommand.Retry, classifier.classifyFaultRecovery("إعادة"))
        assertEquals(VoiceCommand.Exit, classifier.classifyFaultRecovery("خروج"))
        assertEquals(VoiceCommand.Exit, classifier.classifyFaultRecovery("exit"))
    }

    @Test
    fun manualVoiceCommandTriggersActivationExecutesArabicSessionCommandsAndResumesVoskSafely() =
        runTest {
            val h = createArabicHarness(
                sttResponses = listOf(
                    SttResult.Success("الجامعة الأردنية"),
                    SttResult.Success("نعم"),
                    SttResult.Success("كرر"),
                    SttResult.Success("أوقف الملاحة")
                )
            )

            h.controller.startWakeWordListening()
            advanceUntilIdle()
            assertEquals(AppSessionState.LISTENING_WAKE_WORD, h.controller.sessionState.value)
            assertEquals(VoskGrammarMode.PASSIVE_WAKE_WORD, h.wakeWordPort.currentMode)

            // 1. Trigger manual shortcut from LISTENING_WAKE_WORD -> enters activation flow & starts Arabic session.
            h.controller.triggerManualVoiceCommand()
            advanceUntilIdle()

            assertFalse(h.sttPort.overlapDetected, "Vosk must NEVER overlap with Android SpeechRecognizer")
            assertEquals(AppSessionState.ACTIVE_SESSION, h.controller.sessionState.value)
            assertEquals("الجامعة الأردنية", h.controller.activeDestination.value?.resolvedName)
            assertEquals(VoskGrammarMode.ACTIVE_SESSION_COMMANDS, h.wakeWordPort.currentMode)
            assertTrue(h.wakeWordPort.isListening)
            assertTrue(h.ttsPort.spokenTexts.contains(VoiceLocaleConfig.AR.readyPrompt))
            assertTrue(h.ttsPort.spokenTexts.contains(VoiceLocaleConfig.AR.safetyDisclaimer))

            // 2. Trigger manual shortcut during ACTIVE_SESSION -> stops Vosk, listens in Arabic, executes "كرر", resumes Vosk!
            h.controller.triggerManualVoiceCommand()
            advanceUntilIdle()

            assertFalse(h.sttPort.overlapDetected)
            assertEquals(AppSessionState.ACTIVE_SESSION, h.controller.sessionState.value)
            assertEquals(1, h.callbacks.repeatCount)
            assertTrue(h.wakeWordPort.isListening, "Vosk must resume cleanly after manual 'كرر' command")
            assertEquals(VoskGrammarMode.ACTIVE_SESSION_COMMANDS, h.wakeWordPort.currentMode)

            // 3. Trigger manual shortcut during ACTIVE_SESSION -> executes "أوقف الملاحة" and returns to standby.
            h.controller.triggerManualVoiceCommand()
            advanceUntilIdle()

            assertFalse(h.sttPort.overlapDetected)
            assertEquals(AppSessionState.LISTENING_WAKE_WORD, h.controller.sessionState.value)
            assertNull(h.controller.activeDestination.value)
            assertEquals(1, h.callbacks.stopCount)
            assertEquals(VoskGrammarMode.PASSIVE_WAKE_WORD, h.wakeWordPort.currentMode)
            assertTrue(h.ttsPort.spokenTexts.contains(VoiceLocaleConfig.AR.navigationStoppedPrompt))

            // All 4 STT invocations used the Arabic locale.
            assertEquals(4, h.sttPort.recordedLocales.size)
            assertTrue(h.sttPort.recordedLocales.all { it == VoiceLocaleConfig.AR.activeLocale })
        }

    @Test
    fun manualVoiceCommandIsSafeNoOpDuringDestinationCapture() = runTest {
        val gate = CompletableDeferred<Unit>()
        val h = createArabicHarness(
            sttResponses = listOf(
                SttResult.Success("وسط البلد"),
                SttResult.Success("نعم")
            ),
            gateBeforeFirstStt = gate
        )

        h.controller.startWakeWordListening()
        advanceUntilIdle()

        // Start destination capture and suspend inside STT listenOnce.
        h.controller.handleWakeWordDetected()
        advanceUntilIdle()
        assertEquals(AppSessionState.CAPTURING_DESTINATION, h.controller.sessionState.value)
        assertEquals(1, h.sttPort.listenCount)

        // Manual trigger during CAPTURING_DESTINATION must be a strict no-op.
        h.controller.triggerManualVoiceCommand()
        advanceUntilIdle()
        assertEquals(AppSessionState.CAPTURING_DESTINATION, h.controller.sessionState.value)
        assertEquals(1, h.sttPort.listenCount)

        // Release STT gate and confirm normal completion.
        gate.complete(Unit)
        advanceUntilIdle()
        assertEquals(AppSessionState.ACTIVE_SESSION, h.controller.sessionState.value)
        assertEquals("وسط البلد", h.controller.activeDestination.value?.resolvedName)
        assertEquals(2, h.sttPort.listenCount)
        assertFalse(h.sttPort.overlapDetected)
    }

    @Test
    fun manualVoiceCommandHandlesFaultRecoveryOutageResumeAndConcurrentReentryGuard() = runTest {
        // 1. Fault recovery via Arabic "إعادة" recovers cleanly back to LISTENING_WAKE_WORD.
        val faultHarness = createArabicHarness(
            sttResponses = listOf(SttResult.Success("إعادة")),
            voskInitSucceeds = false
        )
        faultHarness.controller.startWakeWordListening()
        advanceUntilIdle()
        assertEquals(AppSessionState.FAULT, faultHarness.controller.sessionState.value)

        faultHarness.wakeWordPort.initShouldSucceed = true
        faultHarness.controller.triggerManualVoiceCommand()
        advanceUntilIdle()

        assertEquals(AppSessionState.LISTENING_WAKE_WORD, faultHarness.controller.sessionState.value)
        assertTrue(faultHarness.wakeWordPort.isListening)
        assertEquals(VoskGrammarMode.PASSIVE_WAKE_WORD, faultHarness.wakeWordPort.currentMode)

        // 2. Active session in AWAITING_USER_DECISION resumes OUTAGE_RECOVERY on NoMatchOrTimeout,
        //    and concurrent re-entry while STT is in progress is ignored safely.
        val gate = CompletableDeferred<Unit>()
        val outageHarness = createArabicHarness(
            sttResponses = listOf(
                SttResult.Success("وسط البلد"),
                SttResult.Success("نعم")
            )
        )
        outageHarness.controller.startWakeWordListening()
        advanceUntilIdle()
        outageHarness.controller.triggerManualVoiceCommand()
        advanceUntilIdle()
        assertEquals(AppSessionState.ACTIVE_SESSION, outageHarness.controller.sessionState.value)

        // Transition outage state to AWAITING_USER_DECISION via bounded reconnection failure.
        val outcome = outageHarness.faultHandler.executeBoundedReconnection(
            faultType = NavigationFaultType.GPS,
            reason = "GPS lost",
            attemptReconnect = { false },
            onSpeakPrompt = {},
            retryDelayMs = 0L
        )
        assertEquals(ReconnectionOutcome.AWAITING_USER_DECISION, outcome)
        outageHarness.controller.onOutageDecisionPrompted()
        assertEquals(VoskGrammarMode.OUTAGE_RECOVERY, outageHarness.wakeWordPort.currentMode)

        // Next manual command gets NoMatchOrTimeout -> resumes Vosk in OUTAGE_RECOVERY.
        outageHarness.controller.triggerManualVoiceCommand()
        advanceUntilIdle()
        assertEquals(AppSessionState.ACTIVE_SESSION, outageHarness.controller.sessionState.value)
        assertTrue(outageHarness.wakeWordPort.isListening)
        assertEquals(VoskGrammarMode.OUTAGE_RECOVERY, outageHarness.wakeWordPort.currentMode)
        assertFalse(outageHarness.sttPort.overlapDetected)

        // 3. Concurrent re-entry during suspended active-session manual STT is ignored.
        val reentryHarness = createArabicHarness(
            sttResponses = listOf(SttResult.Success("كرر")),
            gateBeforeFirstStt = gate
        )
        reentryHarness.controller.startWakeWordListening()
        advanceUntilIdle()
        // Enter active session quickly using a separate direct flow isn't needed; test in FAULT with suspended STT.
        reentryHarness.wakeWordPort.shutdown()
        reentryHarness.wakeWordPort.initShouldSucceed = false
        reentryHarness.controller.startWakeWordListening()
        advanceUntilIdle()
        assertEquals(AppSessionState.FAULT, reentryHarness.controller.sessionState.value)

        reentryHarness.controller.triggerManualVoiceCommand()
        advanceUntilIdle()
        assertEquals(1, reentryHarness.sttPort.listenCount)

        // Second rapid call while first manual STT is still suspended must be ignored.
        reentryHarness.controller.triggerManualVoiceCommand()
        advanceUntilIdle()
        assertEquals(1, reentryHarness.sttPort.listenCount)

        gate.complete(Unit)
        advanceUntilIdle()
        assertEquals(1, reentryHarness.sttPort.listenCount)
    }

    @Test
    fun volumeUpDoublePressDetectorEnforcesWindowResetsAfterTriggerAndIgnoresKeyRepeats() {
        val detector = VolumeUpDoublePressDetector(windowMs = 450L)

        // Single press does not trigger.
        assertFalse(detector.onVolumeUpDown(eventTimeMs = 1_000L))

        // Second press outside 450 ms window does not trigger.
        assertFalse(detector.onVolumeUpDown(eventTimeMs = 1_451L))

        // Second press within 450 ms triggers (1_451 -> 1_850 = 399 ms).
        assertTrue(detector.onVolumeUpDown(eventTimeMs = 1_850L))

        // Triple press immediately after triggering does NOT double-trigger (state was reset).
        assertFalse(detector.onVolumeUpDown(eventTimeMs = 1_950L))

        // Exact 450 ms boundary triggers (1_950 -> 2_400 = 450 ms).
        assertTrue(detector.onVolumeUpDown(eventTimeMs = 2_400L))

        // Held key repeat events (repeatCount > 0) never trigger.
        assertFalse(detector.onVolumeUpDown(eventTimeMs = 3_000L, repeatCount = 0))
        assertFalse(detector.onVolumeUpDown(eventTimeMs = 3_100L, repeatCount = 1))
        assertFalse(detector.onVolumeUpDown(eventTimeMs = 3_200L, repeatCount = 2))
    }
}
