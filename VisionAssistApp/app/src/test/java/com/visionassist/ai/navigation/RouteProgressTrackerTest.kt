package com.visionassist.ai.navigation

import com.visionassist.ai.audio.ConcisenessGate
import com.visionassist.ai.core.Clock
import com.visionassist.ai.core.DestinationCandidate
import com.visionassist.ai.core.VoiceLocaleConfig
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class RouteProgressTrackerTest {

    private class MutableClock(var currentMs: Long = 10_000L) : Clock {
        override fun nowMs(): Long = currentMs
        fun advanceBy(deltaMs: Long) {
            currentMs += deltaMs
        }
    }

    /**
     * Builds a deterministic 2-step walking route near (30.0000, 31.0000):
     * - Origin: (30.00000, 31.00000)
     * - Turn point (Step 0 end): ~50 m north -> (30.00045, 31.00000)
     * - Destination (Step 1 end): ~50 m further north -> (30.00090, 31.00000)
     * At latitude 30 deg, 1e-5 deg latitude ~= 1.112 m and 1e-5 deg longitude ~= 0.963 m.
     */
    private fun sampleTwoStepRoute(): WalkingRoute {
        val origin = GeoPoint(30.00000, 31.00000)
        val turnPoint = GeoPoint(30.00045, 31.00000)
        val destPoint = GeoPoint(30.00090, 31.00000)
        val destination = DestinationCandidate(
            spokenQuery = "Central Library",
            resolvedName = "Central Library",
            latitude = destPoint.latitude,
            longitude = destPoint.longitude
        )

        val step0Dist = RouteGeometry.haversineMeters(origin, turnPoint)
        val step1Dist = RouteGeometry.haversineMeters(turnPoint, destPoint)

        val steps = listOf(
            RouteStep(
                index = 0,
                instruction = "Head north on Main Street",
                maneuver = null,
                distanceMeters = step0Dist,
                initialSteps = RouteGeometry.metersToSteps(step0Dist),
                startLocation = origin,
                endLocation = turnPoint,
                polylinePoints = listOf(origin, turnPoint)
            ),
            RouteStep(
                index = 1,
                instruction = "Turn left",
                maneuver = "turn-left",
                distanceMeters = step1Dist,
                initialSteps = RouteGeometry.metersToSteps(step1Dist),
                startLocation = turnPoint,
                endLocation = destPoint,
                polylinePoints = listOf(turnPoint, destPoint)
            )
        )

        return WalkingRoute(
            destination = destination,
            origin = origin,
            overviewPolylinePoints = listOf(origin, turnPoint, destPoint),
            steps = steps,
            totalDistanceMeters = step0Dist + step1Dist,
            totalSteps = RouteGeometry.metersToSteps(step0Dist + step1Dist)
        )
    }

    @Test
    fun stepConversionMatchesExactRoundMetersDividedBy075Formula() {
        assertEquals(0, RouteGeometry.metersToSteps(0.0))
        assertEquals(0, RouteGeometry.metersToSteps(-5.0))
        assertEquals(0, RouteGeometry.metersToSteps(Double.NaN))
        assertEquals(0, RouteGeometry.metersToSteps(0.37))
        assertEquals(1, RouteGeometry.metersToSteps(0.38))
        assertEquals(1, RouteGeometry.metersToSteps(0.75))
        assertEquals(12, RouteGeometry.metersToSteps(9.0))
        assertEquals(13, RouteGeometry.metersToSteps(10.0))
        assertEquals(21, RouteGeometry.metersToSteps(15.5))
        assertEquals(100, RouteGeometry.metersToSteps(75.0))
    }

    @Test
    fun googleEncodedPolylineDecoderMatchesOfficialReferenceVector() {
        // Official Google Encoded Polyline Algorithm specification example
        val encoded = "_p~iF~ps|U_ulLnnqC_mqNvxq`@"
        val decoded = RouteGeometry.decodePolyline(encoded)

        assertEquals(3, decoded.size)
        assertEquals(38.5, decoded[0].latitude, 1e-5)
        assertEquals(-120.2, decoded[0].longitude, 1e-5)
        assertEquals(40.7, decoded[1].latitude, 1e-5)
        assertEquals(-120.95, decoded[1].longitude, 1e-5)
        assertEquals(43.252, decoded[2].latitude, 1e-5)
        assertEquals(-126.453, decoded[2].longitude, 1e-5)

        assertTrue(RouteGeometry.decodePolyline("").isEmpty())
    }

    @Test
    fun rejectsGpsFixesWithAccuracyGreaterThan20MetersAndAcceptsAtOrBelow20Meters() {
        val clock = MutableClock(1_000L)
        val tracker = RouteProgressTracker(clock = clock)
        tracker.setRoute(sampleTwoStepRoute())

        // 20.1 m accuracy must be rejected without modifying state
        val rejected = tracker.onLocationFix(
            LocationFix(30.00090, 31.00000, accuracyMeters = 20.1f, timestampMs = 1_000L)
        )
        assertTrue(rejected is RouteProgressUpdate.RejectedLowAccuracy)
        assertEquals(0, tracker.arrivalFixCount)
        assertEquals(0, tracker.stepIndex)

        // Exactly 20.0 m accuracy is accepted
        val accepted = tracker.onLocationFix(
            LocationFix(30.00010, 31.00000, accuracyMeters = 20.0f, timestampMs = 2_000L)
        )
        assertTrue(accepted is RouteProgressUpdate.Progress)
    }

    @Test
    fun advancesToNextManeuverWhenWithin8MetersOfStepEndpoint() {
        val clock = MutableClock(1_000L)
        val tracker = RouteProgressTracker(clock = clock)
        val route = sampleTwoStepRoute()
        tracker.setRoute(route)

        // ~12 m south of turnPoint (30.00045): stays on step 0
        val beforeTurn = tracker.onLocationFix(
            LocationFix(30.00034, 31.00000, accuracyMeters = 5.0f, timestampMs = 1_000L)
        ) as RouteProgressUpdate.Progress
        assertEquals(0, beforeTurn.currentStepIndex)
        assertFalse(beforeTurn.advancedToNewStep)
        assertNotNull(beforeTurn.spokenCue)
        assertTrue(ConcisenessGate.wordCount(beforeTurn.spokenCue!!) <= 12)

        // ~5.5 m south of turnPoint (<= 8.0 m threshold): advances to step 1 ("Turn left")
        clock.advanceBy(2_000L)
        val atTurn = tracker.onLocationFix(
            LocationFix(30.00040, 31.00000, accuracyMeters = 4.0f, timestampMs = 3_000L)
        ) as RouteProgressUpdate.Progress
        assertEquals(1, atTurn.currentStepIndex)
        assertTrue(atTurn.advancedToNewStep)
        assertEquals("Turn left", atTurn.currentStep.instruction)
        assertNotNull(atTurn.spokenCue)
        assertTrue(atTurn.spokenCue!!.startsWith("Turn left in "))
        assertTrue(ConcisenessGate.wordCount(atTurn.spokenCue!!) <= 12)
    }

    @Test
    fun arrivalHysteresisRequiresTwoConsecutiveValidFixesWithin10Meters() {
        val clock = MutableClock(1_000L)
        val tracker = RouteProgressTracker(clock = clock)
        tracker.setRoute(sampleTwoStepRoute())

        // Fix 1: ~5.5 m from destination (<= 10.0 m) -> MUST NOT trigger arrival on single fix!
        val fix1 = tracker.onLocationFix(
            LocationFix(30.00085, 31.00000, accuracyMeters = 5.0f, timestampMs = 1_000L)
        )
        assertTrue(fix1 is RouteProgressUpdate.Progress, "Single fix <= 10m must NOT trigger arrival")
        assertEquals(1, tracker.arrivalFixCount)
        assertFalse(tracker.hasArrived)

        // Noisy fix (> 20 m accuracy) right at destination -> rejected, must NOT complete hysteresis!
        clock.advanceBy(2_000L)
        val noisy = tracker.onLocationFix(
            LocationFix(30.00090, 31.00000, accuracyMeters = 28.0f, timestampMs = 3_000L)
        )
        assertTrue(noisy is RouteProgressUpdate.RejectedLowAccuracy)
        assertEquals(1, tracker.arrivalFixCount)
        assertFalse(tracker.hasArrived)

        // Valid fix outside 10 m (~16.7 m away) -> resets consecutive arrival counter to 0!
        clock.advanceBy(2_000L)
        val driftedAway = tracker.onLocationFix(
            LocationFix(30.00075, 31.00000, accuracyMeters = 6.0f, timestampMs = 5_000L)
        )
        assertTrue(driftedAway is RouteProgressUpdate.Progress)
        assertEquals(0, tracker.arrivalFixCount)

        // New Fix A within 10 m (~6.7 m) -> count becomes 1, still NOT arrived.
        clock.advanceBy(2_000L)
        val fixA = tracker.onLocationFix(
            LocationFix(30.00084, 31.00000, accuracyMeters = 5.0f, timestampMs = 7_000L)
        )
        assertTrue(fixA is RouteProgressUpdate.Progress)
        assertEquals(1, tracker.arrivalFixCount)

        // New Fix B within 10 m (~3.3 m) -> 2nd consecutive valid fix triggers Arrival!
        clock.advanceBy(2_000L)
        val fixB = tracker.onLocationFix(
            LocationFix(30.00087, 31.00000, accuracyMeters = 4.0f, timestampMs = 9_000L)
        )
        assertTrue(fixB is RouteProgressUpdate.Arrived)
        val arrived = fixB as RouteProgressUpdate.Arrived
        assertEquals(VoiceLocaleConfig.EN_US.arrivedPrompt, arrived.spokenCue)
        assertTrue(arrived.distanceToDestinationMeters <= 10.0)
        assertTrue(tracker.hasArrived)
    }

    @Test
    fun offRouteTriggersAfter10ContinuousSecondsBeyond20MetersAndEnforces15SecondCooldown() {
        val clock = MutableClock(10_000L)
        val tracker = RouteProgressTracker(clock = clock)
        tracker.setRoute(sampleTwoStepRoute())

        // On route at t = 10_000
        val onRoute = tracker.onLocationFix(
            LocationFix(30.00020, 31.00000, accuracyMeters = 5.0f, timestampMs = clock.nowMs())
        ) as RouteProgressUpdate.Progress
        assertFalse(onRoute.isOffRoute)
        assertFalse(onRoute.shouldReroute)

        // Drift ~29 m east (> 20.0 m) at t = 12_000 -> starts continuous off-route timer
        clock.advanceBy(2_000L) // t = 12_000
        val offStart = tracker.onLocationFix(
            LocationFix(30.00020, 31.00030, accuracyMeters = 5.0f, timestampMs = clock.nowMs())
        ) as RouteProgressUpdate.Progress
        assertTrue(offStart.isOffRoute)
        assertTrue(offStart.distanceFromPolylineMeters > 20.0)
        assertFalse(offStart.shouldReroute)

        // Return to route briefly at t = 18_000 (6 s) -> MUST reset the 10 s timer!
        clock.advanceBy(6_000L) // t = 18_000
        val backOnRoute = tracker.onLocationFix(
            LocationFix(30.00020, 31.00005, accuracyMeters = 5.0f, timestampMs = clock.nowMs())
        ) as RouteProgressUpdate.Progress
        assertFalse(backOnRoute.isOffRoute)
        assertFalse(backOnRoute.shouldReroute)

        // Go off-route again at t = 20_000
        clock.advanceBy(2_000L) // t = 20_000
        val offAgain = tracker.onLocationFix(
            LocationFix(30.00020, 31.00030, accuracyMeters = 5.0f, timestampMs = clock.nowMs())
        ) as RouteProgressUpdate.Progress
        assertTrue(offAgain.isOffRoute)
        assertFalse(offAgain.shouldReroute)

        // At t = 29_999 (9.999 s continuous) -> NOT yet 10 s
        clock.advanceBy(9_999L) // t = 29_999
        val almostTen = tracker.onLocationFix(
            LocationFix(30.00020, 31.00030, accuracyMeters = 5.0f, timestampMs = clock.nowMs())
        ) as RouteProgressUpdate.Progress
        assertTrue(almostTen.isOffRoute)
        assertFalse(almostTen.shouldReroute)

        // At t = 30_000 (exact 10.0 s continuous) -> triggers re-route!
        clock.advanceBy(1L) // t = 30_000
        val trigger1 = tracker.onLocationFix(
            LocationFix(30.00020, 31.00030, accuracyMeters = 5.0f, timestampMs = clock.nowMs())
        ) as RouteProgressUpdate.Progress
        assertTrue(trigger1.isOffRoute)
        assertTrue(trigger1.shouldReroute)

        // At t = 44_999 (14.999 s since last re-route) -> blocked by 15 s cooldown!
        clock.advanceBy(14_999L) // t = 44_999
        val blockedByCooldown = tracker.onLocationFix(
            LocationFix(30.00020, 31.00030, accuracyMeters = 5.0f, timestampMs = clock.nowMs())
        ) as RouteProgressUpdate.Progress
        assertTrue(blockedByCooldown.isOffRoute)
        assertFalse(blockedByCooldown.shouldReroute)

        // At t = 45_000 (exact 15.0 s cooldown elapsed) -> allowed to re-route again!
        clock.advanceBy(1L) // t = 45_000
        val trigger2 = tracker.onLocationFix(
            LocationFix(30.00020, 31.00030, accuracyMeters = 5.0f, timestampMs = clock.nowMs())
        ) as RouteProgressUpdate.Progress
        assertTrue(trigger2.isOffRoute)
        assertTrue(trigger2.shouldReroute)
    }

    @Test
    fun parsesDirectionsAndGeocodingDtosStrippingHtmlAndCappingCuesToTwelveWords() {
        val client = GoogleMapsApiClient(apiKey = "test-key")

        // Geocoding OK & ZERO_RESULTS
        val geocodeOk = client.parseGeocodeResponse(
            spokenQuery = "Central Park",
            response = GeocodeResponseDto(
                status = "OK",
                results = listOf(
                    GeocodeResultDto(
                        formattedAddress = "Central Park, New York, NY",
                        geometry = GeometryDto(LatLngDto(40.7829, -73.9654))
                    )
                )
            )
        )
        assertTrue(geocodeOk is MapsApiResult.Success)
        val candidate = (geocodeOk as MapsApiResult.Success).data
        assertEquals("Central Park, New York, NY", candidate.resolvedName)
        assertEquals(40.7829, candidate.latitude, 1e-6)

        val geocodeZero = client.parseGeocodeResponse(
            spokenQuery = "Nowhere Place",
            response = GeocodeResponseDto(status = "ZERO_RESULTS")
        )
        assertEquals(MapsApiResult.ZeroResults, geocodeZero)

        // Directions OK with verbose HTML instruction -> stripped and formatted <= 12 words with step count preserved
        val directionsOk = client.parseDirectionsResponse(
            origin = GeoPoint(30.0, 31.0),
            destination = candidate,
            response = DirectionsResponseDto(
                status = "OK",
                routes = listOf(
                    DirectionsRouteDto(
                        overviewPolyline = EncodedPolylineDto("_p~iF~ps|U_ulLnnqC"),
                        legs = listOf(
                            DirectionsLegDto(
                                distance = TextValueDto("18 m", 18),
                                steps = listOf(
                                    DirectionsStepDto(
                                        distance = TextValueDto("9 m", 9),
                                        htmlInstructions = "Turn <b>left</b> onto <b>Oak &amp; Pine Ave</b><div style=\"font-size:0.9em\">Pass by the very long historic downtown monument plaza building</div>",
                                        maneuver = "turn-left",
                                        startLocation = LatLngDto(30.0, 31.0),
                                        endLocation = LatLngDto(30.0001, 31.0)
                                    )
                                )
                            )
                        )
                    )
                )
            )
        )
        assertTrue(directionsOk is MapsApiResult.Success)
        val route = (directionsOk as MapsApiResult.Success).data
        assertEquals(1, route.steps.size)
        assertEquals(12, route.steps[0].initialSteps) // round(9 / 0.75) = 12
        assertFalse(route.steps[0].instruction.contains("<b>"))
        assertTrue(route.steps[0].instruction.contains("Oak & Pine Ave"))

        val tracker = RouteProgressTracker()
        val cue = tracker.formatStepCue(route.steps[0], 12)
        assertTrue(ConcisenessGate.wordCount(cue) <= 12, "Cue exceeded 12 words: $cue")
        assertTrue(cue.endsWith("in 12 steps"), "Step count must remain intact inside 12-word cap: $cue")

        // Concise turn cue matches spec example directly
        val conciseCue = VoiceLocaleConfig.EN_US.formatWalkingStepCue("Turn left", 12)
        assertEquals("Turn left in 12 steps", conciseCue)

        // Directions ZERO_RESULTS (UC-05 Alt 3a: no walking route)
        val noRoute = client.parseDirectionsResponse(
            origin = GeoPoint(30.0, 31.0),
            destination = candidate,
            response = DirectionsResponseDto(status = "ZERO_RESULTS")
        )
        assertEquals(MapsApiResult.ZeroResults, noRoute)

        // Blank API key returns ApiKeyMissing without throwing
        val noKeyClient = GoogleMapsApiClient(apiKey = "")
        assertFalse(noKeyClient.hasApiKey)
        assertNull(tracker.currentCueText())
    }
}
