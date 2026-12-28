package com.visionassist.ai.ui

import com.visionassist.ai.core.BoundingBox
import com.visionassist.ai.core.DestinationCandidate
import com.visionassist.ai.core.DetectedObstacle
import com.visionassist.ai.core.ProximityLevel
import com.visionassist.ai.core.SpatialZone
import com.visionassist.ai.navigation.GeoPoint
import com.visionassist.ai.navigation.WalkingRoute
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class MapAndPipUiStateTest {

    private fun sampleObstacle(level: ProximityLevel): DetectedObstacle = DetectedObstacle(
        classId = 0,
        label = "person",
        confidence = 0.92f,
        boundingBox = BoundingBox(0.3f, 0.25f, 0.7f, 0.85f),
        spatialZone = SpatialZone.CENTER,
        proximityLevel = level,
        proximityScore = 0.85f
    )

    private fun sampleRoute(
        overviewPoints: List<GeoPoint>,
        resolvedName: String = "Yarmouk University"
    ): WalkingRoute = WalkingRoute(
        destination = DestinationCandidate(
            spokenQuery = resolvedName,
            resolvedName = resolvedName,
            latitude = 32.5378,
            longitude = 35.8551
        ),
        origin = GeoPoint(latitude = 32.5556, longitude = 35.8500),
        overviewPolylinePoints = overviewPoints,
        steps = emptyList(),
        totalDistanceMeters = 2_100.0,
        totalSteps = 2_800
    )

    @Test
    fun resolveCameraPipBorderStateReturnsDisabledWhenCameraDeniedUnhealthyOrStopped() {
        val immediateHazard = sampleObstacle(ProximityLevel.IMMEDIATE)

        assertEquals(
            CameraPipBorderState.DISABLED,
            resolveCameraPipBorderState(
                cameraGranted = false,
                visionHealthy = true,
                isVisionActive = true,
                topObstacle = immediateHazard
            )
        )
        assertEquals(
            CameraPipBorderState.DISABLED,
            resolveCameraPipBorderState(
                cameraGranted = true,
                visionHealthy = false,
                isVisionActive = true,
                topObstacle = immediateHazard
            )
        )
        assertEquals(
            CameraPipBorderState.DISABLED,
            resolveCameraPipBorderState(
                cameraGranted = true,
                visionHealthy = true,
                isVisionActive = false,
                topObstacle = immediateHazard
            )
        )
    }

    @Test
    fun resolveCameraPipBorderStateReturnsClearWhenNoObstacleOrFarObstacle() {
        assertEquals(
            CameraPipBorderState.CLEAR,
            resolveCameraPipBorderState(
                cameraGranted = true,
                visionHealthy = true,
                isVisionActive = true,
                topObstacle = null
            )
        )
        assertEquals(
            CameraPipBorderState.CLEAR,
            resolveCameraPipBorderState(
                cameraGranted = true,
                visionHealthy = true,
                isVisionActive = true,
                topObstacle = sampleObstacle(ProximityLevel.FAR)
            )
        )
    }

    @Test
    fun resolveCameraPipBorderStateReturnsNearAndImmediateHazardStates() {
        assertEquals(
            CameraPipBorderState.NEAR_HAZARD,
            resolveCameraPipBorderState(
                cameraGranted = true,
                visionHealthy = true,
                isVisionActive = true,
                topObstacle = sampleObstacle(ProximityLevel.NEAR)
            )
        )
        assertEquals(
            CameraPipBorderState.IMMEDIATE_HAZARD,
            resolveCameraPipBorderState(
                cameraGranted = true,
                visionHealthy = true,
                isVisionActive = true,
                topObstacle = sampleObstacle(ProximityLevel.IMMEDIATE)
            )
        )
    }

    @Test
    fun extractRoutePolylinePointsReturnsEmptyListWhenRouteIsNull() {
        assertTrue(extractRoutePolylinePoints(null).isEmpty())
    }

    @Test
    fun extractRoutePolylinePointsUsesOverviewPolylineWhenAtLeastTwoPointsExist() {
        val overview = listOf(
            GeoPoint(32.5556, 35.8500),
            GeoPoint(32.5480, 35.8520),
            GeoPoint(32.5378, 35.8551)
        )
        val route = sampleRoute(overviewPoints = overview)

        assertEquals(overview, extractRoutePolylinePoints(route))
    }

    @Test
    fun extractRoutePolylinePointsFallsBackToOriginAndDestinationWhenOverviewEmptyOrSinglePoint() {
        val expectedFallback = listOf(
            GeoPoint(32.5556, 35.8500),
            GeoPoint(32.5378, 35.8551)
        )

        val emptyOverviewRoute = sampleRoute(overviewPoints = emptyList())
        assertEquals(expectedFallback, extractRoutePolylinePoints(emptyOverviewRoute))

        val singlePointRoute = sampleRoute(overviewPoints = listOf(GeoPoint(32.5500, 35.8510)))
        assertEquals(expectedFallback, extractRoutePolylinePoints(singlePointRoute))
    }

    @Test
    fun buildMapStateJsonSafelySerializesArabicDestinationUserLocationRouteAndRecenterToken() {
        val arabicDestination = "جامعة اليرموك \"البوابة الشمالية\""
        val overview = listOf(
            GeoPoint(32.5556, 35.8500),
            GeoPoint(32.5460, 35.8525),
            GeoPoint(32.5378, 35.8551)
        )
        val route = sampleRoute(overviewPoints = overview, resolvedName = arabicDestination)
        val userLoc = GeoPoint(32.5512, 35.8511)

        val rawJson = buildMapStateJson(
            userLocation = userLoc,
            activeRoute = route,
            startLabel = "نقطة البداية",
            endLabel = "الوجهة",
            recenterToken = 4,
            topPaddingPx = 280,
            rightPaddingPx = 360,
            bottomPaddingPx = 420
        )

        val parsed = Json.parseToJsonElement(rawJson).jsonObject
        assertEquals(4, parsed["recenterToken"]!!.jsonPrimitive.int)
        assertEquals(280, parsed["topPaddingPx"]!!.jsonPrimitive.int)
        assertEquals(360, parsed["rightPaddingPx"]!!.jsonPrimitive.int)
        assertEquals(420, parsed["bottomPaddingPx"]!!.jsonPrimitive.int)

        val parsedUser = parsed["userLocation"]!!.jsonObject
        assertEquals(32.5512, parsedUser["lat"]!!.jsonPrimitive.double, 1e-6)
        assertEquals(35.8511, parsedUser["lng"]!!.jsonPrimitive.double, 1e-6)

        val parsedRoute = parsed["route"]!!.jsonObject
        assertEquals("نقطة البداية", parsedRoute["startLabel"]!!.jsonPrimitive.content)
        assertEquals("الوجهة", parsedRoute["endLabel"]!!.jsonPrimitive.content)
        assertEquals(32.5556, parsedRoute["origin"]!!.jsonObject["lat"]!!.jsonPrimitive.double, 1e-6)
        assertEquals(35.8500, parsedRoute["origin"]!!.jsonObject["lng"]!!.jsonPrimitive.double, 1e-6)

        val parsedDest = parsedRoute["destination"]!!.jsonObject
        assertEquals(arabicDestination, parsedDest["label"]!!.jsonPrimitive.content)
        assertEquals(32.5378, parsedDest["lat"]!!.jsonPrimitive.double, 1e-6)
        assertEquals(35.8551, parsedDest["lng"]!!.jsonPrimitive.double, 1e-6)

        val parsedPoints = parsedRoute["points"]!!.jsonArray
        assertEquals(3, parsedPoints.size)
        assertEquals(32.5460, parsedPoints[1].jsonObject["lat"]!!.jsonPrimitive.double, 1e-6)
        assertEquals(35.8525, parsedPoints[1].jsonObject["lng"]!!.jsonPrimitive.double, 1e-6)
    }

    @Test
    fun buildMapStateJsonHandlesStandbyNullRouteAndClampsNegativePadding() {
        val rawJson = buildMapStateJson(
            userLocation = GeoPoint(31.9539, 35.9106),
            activeRoute = null,
            startLabel = "Start",
            endLabel = "Destination",
            recenterToken = 0,
            topPaddingPx = -10,
            rightPaddingPx = -5,
            bottomPaddingPx = 200
        )

        val parsed = Json.parseToJsonElement(rawJson).jsonObject
        assertTrue(parsed["route"] is JsonNull)
        assertEquals(0, parsed["topPaddingPx"]!!.jsonPrimitive.int)
        assertEquals(0, parsed["rightPaddingPx"]!!.jsonPrimitive.int)
        assertEquals(200, parsed["bottomPaddingPx"]!!.jsonPrimitive.int)
        assertEquals(31.9539, parsed["userLocation"]!!.jsonObject["lat"]!!.jsonPrimitive.double, 1e-6)
    }

    @Test
    fun buildMapsJsHtmlConfiguresModernArabicAndEnglishMapsApiWithoutLegacyMarker() {
        val arabicHtml = buildMapsJsHtml(
            apiKey = "test-key+1&2",
            languageCode = "ar-JO",
            regionCode = "JO"
        )

        assertTrue(arabicHtml.contains("language=ar&region=JO"))
        assertTrue(arabicHtml.contains("key=test-key%2B1%262"))
        assertTrue(arabicHtml.contains("dir=\"rtl\""))
        assertTrue(arabicHtml.contains("mapId: \"DEMO_MAP_ID\""))
        assertTrue(arabicHtml.contains("AdvancedMarkerElement"))
        assertTrue(arabicHtml.contains("PinElement"))
        assertTrue(arabicHtml.contains("gmp_git_agentskills_v1"))
        assertTrue(arabicHtml.contains("gm_authFailure"))
        assertTrue(arabicHtml.contains("window.__pendingState"))
        assertTrue(arabicHtml.contains("height: 100vh"))
        assertFalse(arabicHtml.contains("new google.maps.Marker("))
        assertFalse(arabicHtml.contains("pin.element"))
        assertFalse(arabicHtml.contains("DirectionsService"))

        val englishHtml = buildMapsJsHtml(
            apiKey = "test-en-key",
            languageCode = "en-US"
        )

        assertTrue(englishHtml.contains("language=en&region=JO"))
        assertTrue(englishHtml.contains("dir=\"ltr\""))
        assertTrue(englishHtml.contains("mapId: \"DEMO_MAP_ID\""))
        assertTrue(englishHtml.contains("AdvancedMarkerElement"))
        assertTrue(englishHtml.contains("PinElement"))
        assertTrue(englishHtml.contains("gmp_git_agentskills_v1"))
        assertFalse(englishHtml.contains("new google.maps.Marker("))
    }
}
