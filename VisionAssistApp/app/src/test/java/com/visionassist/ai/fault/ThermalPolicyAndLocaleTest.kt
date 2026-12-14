package com.visionassist.ai.fault

import com.visionassist.ai.core.BoundingBox
import com.visionassist.ai.core.DetectedObstacle
import com.visionassist.ai.core.ProximityLevel
import com.visionassist.ai.core.SpatialZone
import com.visionassist.ai.core.VoiceLocaleConfig
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ThermalPolicyAndLocaleTest {

    @Test
    fun thermalPolicyMapsStatusesTo5_3_2FpsCaps() {
        val none = ThermalPolicy.fromThermalStatus(ThermalPolicy.STATUS_NONE)
        assertEquals(5, none.targetFps)
        assertEquals(200L, none.minFrameIntervalMs)

        val light = ThermalPolicy.fromThermalStatus(ThermalPolicy.STATUS_LIGHT)
        assertEquals(5, light.targetFps)
        assertEquals(200L, light.minFrameIntervalMs)

        val moderate = ThermalPolicy.fromThermalStatus(ThermalPolicy.STATUS_MODERATE)
        assertEquals(3, moderate.targetFps)
        assertEquals(333L, moderate.minFrameIntervalMs)

        val severe = ThermalPolicy.fromThermalStatus(ThermalPolicy.STATUS_SEVERE)
        assertEquals(2, severe.targetFps)
        assertEquals(500L, severe.minFrameIntervalMs)

        val critical = ThermalPolicy.fromThermalStatus(ThermalPolicy.STATUS_CRITICAL)
        assertEquals(2, critical.targetFps)
        assertEquals(500L, critical.minFrameIntervalMs)
    }

    @Test
    fun voiceLocaleConfigFollowsEnUsAndConcisenessGate() {
        val config = VoiceLocaleConfig.EN_US
        assertEquals("en-US", config.languageTag)
        assertEquals(
            "Alerts assist your awareness only; stay cautious while walking.",
            config.safetyDisclaimer
        )
        assertTrue(config.safetyDisclaimer.split(" ").size <= 12)

        val obstacle = DetectedObstacle(
            classId = 2,
            label = "car",
            confidence = 0.91f,
            boundingBox = BoundingBox(0.35f, 0.30f, 0.65f, 0.85f),
            spatialZone = SpatialZone.CENTER,
            proximityLevel = ProximityLevel.IMMEDIATE,
            proximityScore = 0.85f
        )
        val phrase = config.formatObstacleWarning(obstacle)
        assertEquals("Car ahead center", phrase)
        assertTrue(phrase.split(" ").size <= 12)
    }
}
