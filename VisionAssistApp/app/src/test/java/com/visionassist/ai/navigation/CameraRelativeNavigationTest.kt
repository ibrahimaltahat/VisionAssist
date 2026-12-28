package com.visionassist.ai.navigation

import com.visionassist.ai.audio.ConcisenessGate
import com.visionassist.ai.audio.DefaultAudioPriorityManager
import com.visionassist.ai.audio.HapticsPort
import com.visionassist.ai.audio.TtsPort
import com.visionassist.ai.audio.TtsQueueMode
import com.visionassist.ai.audio.TtsUtteranceListener
import com.visionassist.ai.core.DestinationCandidate
import com.visionassist.ai.core.VoiceLocaleConfig
import com.visionassist.ai.fault.PermissionFaultHandler
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.Locale
import kotlin.math.cos

@OptIn(ExperimentalCoroutinesApi::class)
class CameraRelativeNavigationTest {

    @Test
    fun initialBearingDegreesMatchesCardinalAndNortheastVectors() {
        val origin = GeoPoint(32.0000, 35.9000)

        // Due North (~0°)
        val north = RouteGeometry.initialBearingDegrees(origin, GeoPoint(32.0010, 35.9000))
        assertEquals(0.0, north, 0.5)

        // Due East (~90°)
        val east = RouteGeometry.initialBearingDegrees(origin, GeoPoint(32.0000, 35.9010))
        assertEquals(90.0, east, 0.5)

        // Due South (~180°)
        val south = RouteGeometry.initialBearingDegrees(origin, GeoPoint(31.9990, 35.9000))
        assertEquals(180.0, south, 0.5)

        // Due West (~270°)
        val west = RouteGeometry.initialBearingDegrees(origin, GeoPoint(32.0000, 35.8990))
        assertEquals(270.0, west, 0.5)

        // Northeast (~45°): scale dLng by 1 / cos(lat) for equal east/north meters
        val dLat = 0.0010
        val dLng = dLat / cos(Math.toRadians(origin.latitude))
        val northeast = RouteGeometry.initialBearingDegrees(
            origin,
            GeoPoint(origin.latitude + dLat, origin.longitude + dLng)
        )
        assertEquals(45.0, northeast, 0.5)
    }

    @Test
    fun relativeBearingDegreesHandlesWrapAroundAndSignedRange() {
        assertEquals(20.0, RouteGeometry.relativeBearingDegrees(10.0, 350.0), 1e-6)
        assertEquals(-20.0, RouteGeometry.relativeBearingDegrees(350.0, 10.0), 1e-6)
        assertEquals(180.0, RouteGeometry.relativeBearingDegrees(180.0, 0.0), 1e-6)
        assertEquals(180.0, RouteGeometry.relativeBearingDegrees(0.0, 180.0), 1e-6)
        assertEquals(90.0, RouteGeometry.relativeBearingDegrees(45.0, 315.0), 1e-6)
        assertEquals(-90.0, RouteGeometry.relativeBearingDegrees(315.0, 45.0), 1e-6)
        assertEquals(0.0, RouteGeometry.relativeBearingDegrees(360.0, 0.0), 1e-6)
    }

    @Test
    fun stepTargetBearingSelectsLookaheadPolylinePointOrFallsBackToEndLocation() {
        val origin = GeoPoint(32.00000, 35.90000)
        val tooClose = GeoPoint(32.00001, 35.90000) // ~1.1 m north (< 3.0 m)
        val eastLookahead = GeoPoint(32.00000, 35.90006) // ~5.6 m east (>= 3.0 m)
        val northEnd = GeoPoint(32.00030, 35.90000) // ~33 m north

        val stepWithPolyline = RouteStep(
            index = 0,
            instruction = "اتجه شرقاً",
            maneuver = null,
            distanceMeters = 33.0,
            initialSteps = 44,
            startLocation = origin,
            endLocation = northEnd,
            polylinePoints = listOf(origin, tooClose, eastLookahead, northEnd)
        )
        val lookaheadBearing = RouteGeometry.stepTargetBearingDegrees(origin, stepWithPolyline)
        assertNotNull(lookaheadBearing)
        assertEquals(90.0, lookaheadBearing!!, 1.0)

        // Fallback to endLocation when no polyline point is >= 3.0 m, provided endLocation >= 1.0 m.
        val shortEnd = GeoPoint(32.000018, 35.90000) // ~2.0 m north
        val shortStep = stepWithPolyline.copy(
            endLocation = shortEnd,
            polylinePoints = listOf(origin, tooClose)
        )
        val fallbackBearing = RouteGeometry.stepTargetBearingDegrees(origin, shortStep)
        assertNotNull(fallbackBearing)
        assertEquals(0.0, fallbackBearing!!, 1.0)

        // Returns null when user is already < 1.0 m from endLocation and no lookahead point >= 3.0 m.
        val zeroStep = stepWithPolyline.copy(
            endLocation = origin,
            polylinePoints = listOf(origin)
        )
        assertNull(RouteGeometry.stepTargetBearingDegrees(origin, zeroStep))
    }

    @Test
    fun circularHeadingSmootherTransitionsAcross355To5WithoutWrappingThrough180() {
        val smoother = CircularHeadingSmoother(alpha = 0.25)

        val first = smoother.update(355.0)
        assertEquals(355.0, first, 1e-6)

        val readings = mutableListOf(first)
        repeat(15) {
            val smoothed = smoother.update(5.0)
            readings.add(smoothed)
            val nearNorthArc = smoothed >= 354.9 || smoothed <= 5.1
            assertTrue(
                nearNorthArc,
                "Smoothed heading wrapped backwards instead of crossing 0°: $smoothed"
            )
            assertFalse(
                smoothed in 90.0..270.0,
                "Smoothed heading must never jump through 180°: $smoothed"
            )
        }
        assertTrue(readings.last() in 3.5..5.1, "Expected convergence near 5.0°, got ${readings.last()}")

        // Reverse crossing 5° -> 355°
        smoother.reset()
        assertEquals(5.0, smoother.update(5.0), 1e-6)
        repeat(15) {
            val smoothed = smoother.update(355.0)
            val nearNorthArc = smoothed >= 354.9 || smoothed <= 5.1
            assertTrue(
                nearNorthArc,
                "Reverse crossing 5° -> 355° wrapped backwards: $smoothed"
            )
        }
    }

    @Test
    fun allEightRelativeTurnDirectionBucketsMapAccuratelyInArabicAndEnglish() {
        data class BucketCase(
            val delta: Double,
            val expectedBucket: RelativeTurnDirection,
            val expectedArabic: String,
            val expectedEnglish: String
        )

        val cases = listOf(
            BucketCase(0.0, RelativeTurnDirection.STRAIGHT, "سر للأمام مباشرة", "Walk straight ahead"),
            BucketCase(25.0, RelativeTurnDirection.STRAIGHT, "سر للأمام مباشرة", "Walk straight ahead"),
            BucketCase(-25.0, RelativeTurnDirection.STRAIGHT, "سر للأمام مباشرة", "Walk straight ahead"),
            BucketCase(45.0, RelativeTurnDirection.SLIGHT_RIGHT, "مل قليلاً لليمين", "Bear slightly right"),
            BucketCase(90.0, RelativeTurnDirection.RIGHT, "استدر لليمين", "Turn right"),
            BucketCase(135.0, RelativeTurnDirection.SHARP_RIGHT, "استدر لليمين للخلف", "Turn sharp right"),
            BucketCase(-45.0, RelativeTurnDirection.SLIGHT_LEFT, "مل قليلاً لليسار", "Bear slightly left"),
            BucketCase(-90.0, RelativeTurnDirection.LEFT, "استدر لليسار", "Turn left"),
            BucketCase(-135.0, RelativeTurnDirection.SHARP_LEFT, "استدر لليسار للخلف", "Turn sharp left"),
            BucketCase(180.0, RelativeTurnDirection.TURN_AROUND, "استدر للخلف", "Turn around"),
            BucketCase(-160.0, RelativeTurnDirection.TURN_AROUND, "استدر للخلف", "Turn around")
        )

        for (case in cases) {
            assertEquals(
                case.expectedBucket,
                CardinalInstructionRewriter.classifyRelativeTurn(case.delta),
                "Bucket mismatch for delta=${case.delta}"
            )
            val targetBearing = RouteGeometry.normalizeBearingDegrees(case.delta)
            val rewrittenAr = CardinalInstructionRewriter.rewriteIfCardinal(
                instruction = "اتجه شمال شرق",
                targetBearingDegrees = targetBearing,
                cameraHeadingDegrees = 0.0,
                isArabic = true
            )
            assertEquals(case.expectedArabic, rewrittenAr, "Arabic mismatch for delta=${case.delta}")

            val rewrittenEn = CardinalInstructionRewriter.rewriteIfCardinal(
                instruction = "Head northeast",
                targetBearingDegrees = targetBearing,
                cameraHeadingDegrees = 0.0,
                isArabic = false
            )
            assertEquals(case.expectedEnglish, rewrittenEn, "English mismatch for delta=${case.delta}")
        }
    }

    @Test
    fun rewriterTransformsArabicAndEnglishCardinalInstructionsPreservesSuffixAndLeavesRelativeUntouched() {
        // 1. Arabic +90° (turn right) preserving "على شارع الجامعة"
        assertEquals(
            "استدر لليمين على شارع الجامعة",
            CardinalInstructionRewriter.rewriteIfCardinal(
                instruction = "اتجه شمال شرق على شارع الجامعة",
                targetBearingDegrees = 45.0,
                cameraHeadingDegrees = 315.0,
                isArabic = true
            )
        )

        // 2. Arabic +5° (straight) preserving "على شارع الجامعة"
        assertEquals(
            "سر للأمام مباشرة على شارع الجامعة",
            CardinalInstructionRewriter.rewriteIfCardinal(
                instruction = "اتجه شمال شرق على شارع الجامعة",
                targetBearingDegrees = 45.0,
                cameraHeadingDegrees = 40.0,
                isArabic = true
            )
        )

        // 3. Arabic 180° (turn around) preserving "نحو شارع الجامعة" without duplicated preposition
        assertEquals(
            "استدر للخلف نحو شارع الجامعة",
            CardinalInstructionRewriter.rewriteIfCardinal(
                instruction = "اتجه شمال شرق نحو شارع الجامعة",
                targetBearingDegrees = 45.0,
                cameraHeadingDegrees = 225.0,
                isArabic = true
            )
        )

        // 4. Arabic diacritics & al-prefix forms
        assertEquals(
            "استدر لليسار على شارع الملك",
            CardinalInstructionRewriter.rewriteIfCardinal(
                instruction = "اتَّجِهْ شَمَالاً على شارع الملك",
                targetBearingDegrees = 0.0,
                cameraHeadingDegrees = 90.0,
                isArabic = true
            )
        )
        assertEquals(
            "استدر لليمين على شارع الجامعة",
            CardinalInstructionRewriter.rewriteIfCardinal(
                instruction = "اتجه نحو الشمال الشرقي على شارع الجامعة",
                targetBearingDegrees = 45.0,
                cameraHeadingDegrees = 315.0,
                isArabic = true
            )
        )

        // 5. Compass unavailable (null) -> strips cardinal words completely and falls back cleanly
        val nullHeadingArabic = CardinalInstructionRewriter.rewriteIfCardinal(
            instruction = "اتجه شمال شرق على شارع الجامعة",
            targetBearingDegrees = 45.0,
            cameraHeadingDegrees = null,
            isArabic = true
        )
        assertEquals("ابدأ السير على شارع الجامعة", nullHeadingArabic)
        assertFalse(nullHeadingArabic.contains("شمال"))
        assertFalse(nullHeadingArabic.contains("شرق"))

        val nullHeadingEnglish = CardinalInstructionRewriter.rewriteIfCardinal(
            instruction = "Head northeast on Main Street",
            targetBearingDegrees = 45.0,
            cameraHeadingDegrees = null,
            isArabic = false
        )
        assertEquals("Start walking on Main Street", nullHeadingEnglish)
        assertFalse(nullHeadingEnglish.lowercase(Locale.US).contains("north"))
        assertFalse(nullHeadingEnglish.lowercase(Locale.US).contains("east"))

        // 6. Already-relative instructions remain 100% untouched (including street names with cardinal words)
        val relativeArabic = "انعطف يميناً عند الدوار"
        assertFalse(CardinalInstructionRewriter.containsCardinalDirection(relativeArabic))
        assertEquals(
            relativeArabic,
            CardinalInstructionRewriter.rewriteIfCardinal(relativeArabic, 45.0, 315.0, isArabic = true)
        )

        val relativeEnglish = "Turn left onto Oak Ave"
        assertFalse(CardinalInstructionRewriter.containsCardinalDirection(relativeEnglish))
        assertEquals(
            relativeEnglish,
            CardinalInstructionRewriter.rewriteIfCardinal(relativeEnglish, 45.0, 315.0, isArabic = false)
        )

        val relativeEnglishWithCardinalStreet = "Turn left onto North Main Street"
        assertFalse(CardinalInstructionRewriter.containsCardinalDirection(relativeEnglishWithCardinalStreet))
        assertEquals(
            relativeEnglishWithCardinalStreet,
            CardinalInstructionRewriter.rewriteIfCardinal(
                relativeEnglishWithCardinalStreet,
                45.0,
                315.0,
                isArabic = false
            )
        )
    }

    @Test
    fun formatStepCueEnforcesTwelveWordCapInBothArabicAndEnglish() {
        val origin = GeoPoint(32.0000, 35.9000)
        val dLat = 0.0010
        val dLng = dLat / cos(Math.toRadians(origin.latitude))
        val target = GeoPoint(origin.latitude + dLat, origin.longitude + dLng)

        val longArabicStep = RouteStep(
            index = 0,
            instruction = "اتجه شمال شرق على شارع الجامعة الأردنية الرئيسي القديم بجانب البوابة الجنوبية المركزية الواسعة",
            maneuver = null,
            distanceMeters = 30.0,
            initialSteps = 40,
            startLocation = origin,
            endLocation = target,
            polylinePoints = listOf(origin, target)
        )
        val arabicTracker = RouteProgressTracker(localeConfig = VoiceLocaleConfig.AR)
        val arabicCue = arabicTracker.formatStepCue(
            step = longArabicStep,
            remainingSteps = 40,
            userPoint = origin,
            cameraHeadingDegrees = 315.0
        )
        assertTrue(arabicCue.startsWith("استدر لليمين"), "Expected right-turn Arabic cue, got: $arabicCue")
        assertFalse(arabicCue.contains("شمال"))
        assertFalse(arabicCue.contains("شرق"))
        assertTrue(
            ConcisenessGate.wordCount(arabicCue) <= ConcisenessGate.MAX_WORDS,
            "Arabic cue exceeded 12 words: $arabicCue"
        )

        val longEnglishStep = RouteStep(
            index = 0,
            instruction = "Head northeast on Historic University Grand Boulevard Plaza Avenue toward Central Campus Gate",
            maneuver = null,
            distanceMeters = 30.0,
            initialSteps = 40,
            startLocation = origin,
            endLocation = target,
            polylinePoints = listOf(origin, target)
        )
        val englishTracker = RouteProgressTracker(localeConfig = VoiceLocaleConfig.EN_US)
        val englishCue = englishTracker.formatStepCue(
            step = longEnglishStep,
            remainingSteps = 40,
            userPoint = origin,
            cameraHeadingDegrees = 315.0
        )
        assertTrue(englishCue.startsWith("Turn right"), "Expected right-turn English cue, got: $englishCue")
        assertFalse(englishCue.lowercase(Locale.US).contains("northeast"))
        assertTrue(
            ConcisenessGate.wordCount(englishCue) <= ConcisenessGate.MAX_WORDS,
            "English cue exceeded 12 words: $englishCue"
        )
    }

    @Test
    fun routeProgressTrackerCurrentCueTextUpdatesDynamicallyAsCameraHeadingRotates() {
        val origin = GeoPoint(32.0000, 35.9000)
        val dLat = 0.0006
        val dLng = dLat / cos(Math.toRadians(origin.latitude))
        val target = GeoPoint(origin.latitude + dLat, origin.longitude + dLng) // ~45° NE
        val dist = RouteGeometry.haversineMeters(origin, target)

        val route = WalkingRoute(
            destination = DestinationCandidate("الجامعة", "الجامعة الأردنية", target.latitude, target.longitude),
            origin = origin,
            overviewPolylinePoints = listOf(origin, target),
            steps = listOf(
                RouteStep(
                    index = 0,
                    instruction = "اتجه شمال شرق على شارع الجامعة",
                    maneuver = null,
                    distanceMeters = dist,
                    initialSteps = RouteGeometry.metersToSteps(dist),
                    startLocation = origin,
                    endLocation = target,
                    polylinePoints = listOf(origin, target)
                )
            ),
            totalDistanceMeters = dist,
            totalSteps = RouteGeometry.metersToSteps(dist)
        )

        val tracker = RouteProgressTracker(localeConfig = VoiceLocaleConfig.AR)
        tracker.setRoute(route)

        // Camera facing 315° (NW) while street runs 45° (NE) -> delta = +90° -> "استدر لليمين"
        val rightTurnCue = tracker.currentCueText(userPoint = origin, cameraHeadingDegrees = 315.0)
        assertNotNull(rightTurnCue)
        assertTrue(
            rightTurnCue!!.startsWith("استدر لليمين على شارع الجامعة"),
            "Expected right-turn cue, got: $rightTurnCue"
        )
        assertTrue(ConcisenessGate.wordCount(rightTurnCue) <= ConcisenessGate.MAX_WORDS)

        // User rotates phone right to 45° (NE) -> delta = 0° -> "سر للأمام مباشرة"
        val straightCue = tracker.currentCueText(userPoint = origin, cameraHeadingDegrees = 45.0)
        assertNotNull(straightCue)
        assertTrue(
            straightCue!!.startsWith("سر للأمام مباشرة على شارع الجامعة"),
            "Expected straight-ahead cue after turning, got: $straightCue"
        )
        assertTrue(ConcisenessGate.wordCount(straightCue) <= ConcisenessGate.MAX_WORDS)
    }

    @Test
    fun navigationEngineWiresHeadingPortForInitialCueRepeatHudAndCleanup() = runTest {
        val origin = GeoPoint(32.0000, 35.9000)
        val dLat = 0.0006
        val dLng = dLat / cos(Math.toRadians(origin.latitude))
        val target = GeoPoint(origin.latitude + dLat, origin.longitude + dLng)
        val dist = RouteGeometry.haversineMeters(origin, target)

        val destination = DestinationCandidate("الجامعة", "الجامعة الأردنية", target.latitude, target.longitude)
        val route = WalkingRoute(
            destination = destination,
            origin = origin,
            overviewPolylinePoints = listOf(origin, target),
            steps = listOf(
                RouteStep(
                    index = 0,
                    instruction = "اتجه شمال شرق على شارع الجامعة",
                    maneuver = null,
                    distanceMeters = dist,
                    initialSteps = RouteGeometry.metersToSteps(dist),
                    startLocation = origin,
                    endLocation = target,
                    polylinePoints = listOf(origin, target)
                )
            ),
            totalDistanceMeters = dist,
            totalSteps = RouteGeometry.metersToSteps(dist)
        )

        val fakeHeading = FakeHeadingPort(initialHeading = 315.0) // +90° delta to 45° street
        val spokenTexts = mutableListOf<String>()
        val tts = object : TtsPort {
            override var isReady: Boolean = true
            private var listener: TtsUtteranceListener? = null
            override fun setListener(listener: TtsUtteranceListener?) {
                this.listener = listener
            }
            override fun initialize(locale: Locale, onReady: (Boolean) -> Unit) = onReady(true)
            override fun speak(text: String, queueMode: TtsQueueMode, utteranceId: String): Boolean {
                spokenTexts.add(text)
                listener?.onStart(utteranceId)
                listener?.onDone(utteranceId)
                return true
            }
            override fun stop() = Unit
            override fun shutdown() = Unit
        }
        val haptics = object : HapticsPort {
            override fun triggerUrgentObstacleFallback(): Boolean = true
        }
        val localeConfig = VoiceLocaleConfig.AR
        val faultHandler = PermissionFaultHandler(localeConfig = localeConfig).apply {
            onLocationPermissionResult(true)
        }
        val audio = DefaultAudioPriorityManager(tts, haptics, faultHandler, localeConfig)
        val updatesFlow = MutableSharedFlow<LocationUpdate>(extraBufferCapacity = 8)
        val locationPort = object : LocationPort {
            override suspend fun getCurrentLocation(timeoutMs: Long): LocationFix =
                LocationFix(origin.latitude, origin.longitude, 5.0f, 1_000L)
            override fun locationUpdates(): Flow<LocationUpdate> = flow {
                updatesFlow.collect { emit(it) }
            }
        }
        val mapsApi = object : MapsApiPort {
            override val hasApiKey: Boolean = true
            override suspend fun geocodeDestination(query: String): MapsApiResult<DestinationCandidate> =
                MapsApiResult.Success(destination)
            override suspend fun fetchWalkingRoute(
                origin: GeoPoint,
                destination: DestinationCandidate
            ): MapsApiResult<WalkingRoute> = MapsApiResult.Success(route)
        }
        val networkMonitor = object : NetworkMonitorPort {
            override val isNetworkAvailable: StateFlow<Boolean> = MutableStateFlow(true)
            override fun startMonitoring() = Unit
            override fun stopMonitoring() = Unit
        }

        val engine = GoogleMapsNavigationEngine(
            mapsApiPort = mapsApi,
            locationPort = locationPort,
            networkMonitor = networkMonitor,
            audioPriorityManager = audio,
            faultHandler = faultHandler,
            localeConfig = localeConfig,
            reconnectDelayMs = 0L,
            headingPort = fakeHeading
        )

        val navJob = launch {
            engine.runNavigationLoop(
                destination = destination,
                onArrived = {},
                onOutageAwaitingDecision = {}
            )
        }
        advanceUntilIdle()

        assertEquals(1, fakeHeading.startCount)
        assertEquals(origin, fakeHeading.lastDeclinationPoint)
        assertEquals("استدر لليمين على شارع الجامعة", engine.currentStepInstruction.value)
        assertTrue(spokenTexts.last().startsWith("استدر لليمين على شارع الجامعة"))

        // User rotates rear camera to face the street (45°) and asks to repeat ("كرر").
        fakeHeading.setHeading(45.0)
        val repeated = engine.repeatCurrentCue()
        assertNotNull(repeated)
        assertTrue(repeated!!.startsWith("سر للأمام مباشرة على شارع الجامعة"))
        assertEquals("سر للأمام مباشرة على شارع الجامعة", engine.currentStepInstruction.value)

        // Cancelling navigation stops the heading sensor cleanly.
        navJob.cancel()
        advanceUntilIdle()
        assertTrue(fakeHeading.stopCount >= 1)
    }

    private class FakeHeadingPort(initialHeading: Double?) : HeadingPort {
        private val _heading = MutableStateFlow(initialHeading)
        override val currentHeadingDegrees: StateFlow<Double?> = _heading.asStateFlow()
        var startCount: Int = 0
        var stopCount: Int = 0
        var lastDeclinationPoint: GeoPoint? = null

        fun setHeading(degrees: Double?) {
            _heading.value = degrees
        }

        override fun start() {
            startCount++
        }

        override fun updateLocationForDeclination(point: GeoPoint) {
            lastDeclinationPoint = point
        }

        override fun stop() {
            stopCount++
        }
    }
}
