package com.visionassist.ai.vision

import com.visionassist.ai.core.BoundingBox
import com.visionassist.ai.core.ProximityLevel
import com.visionassist.ai.core.SpatialZone
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ObstacleAnalyzerTest {

    private val analyzer = ObstacleAnalyzer()

    @Test
    fun confidenceGateSuppressesBelow060AndAcceptsAtOrAbove060() {
        val centerImmediateBox = BoundingBox(0.35f, 0.30f, 0.65f, 0.80f) // hRatio=0.50
        val detections = listOf(
            RawDetection(classId = 0, confidence = 0.599f, boundingBox = centerImmediateBox),
            RawDetection(classId = 0, confidence = 0.60f, boundingBox = centerImmediateBox),
            RawDetection(classId = 2, confidence = 0.91f, boundingBox = centerImmediateBox)
        )

        val result = analyzer.analyze(detections)

        assertEquals(2, result.size)
        assertTrue(result.all { it.confidence >= 0.60f })
        assertEquals("car", result[0].label)
        assertEquals("person", result[1].label)
    }

    @Test
    fun cocoWhitelistAcceptsAll13HazardClassesAndSuppressesNonObstacles() {
        val box = BoundingBox(0.40f, 0.30f, 0.60f, 0.75f) // hRatio=0.45, CENTER
        val expectedWhitelistIds = listOf(0, 1, 2, 3, 5, 7, 9, 10, 11, 13, 16, 56, 58)
        val nonObstacleIds = listOf(4, 14, 15, 39, 41, 67, 79, -1, 999)

        val allDetections = (expectedWhitelistIds + nonObstacleIds).map { classId ->
            RawDetection(classId = classId, confidence = 0.85f, boundingBox = box)
        }

        val result = analyzer.analyze(allDetections)

        assertEquals(13, result.size)
        assertEquals(expectedWhitelistIds.toSet(), result.map { it.classId }.toSet())
        assertEquals(
            setOf(
                "person",
                "bicycle",
                "car",
                "motorcycle",
                "bus",
                "truck",
                "traffic light",
                "fire hydrant",
                "stop sign",
                "bench",
                "dog",
                "chair",
                "potted plant"
            ),
            result.map { it.label }.toSet()
        )
    }

    @Test
    fun spatialZoneBoundariesMatchSpecExactly() {
        assertEquals(SpatialZone.LEFT, analyzer.classifyZone(0.00f))
        assertEquals(SpatialZone.LEFT, analyzer.classifyZone(0.3299f))
        assertEquals(SpatialZone.CENTER, analyzer.classifyZone(0.33f))
        assertEquals(SpatialZone.CENTER, analyzer.classifyZone(0.50f))
        assertEquals(SpatialZone.CENTER, analyzer.classifyZone(0.67f))
        assertEquals(SpatialZone.RIGHT, analyzer.classifyZone(0.6701f))
        assertEquals(SpatialZone.RIGHT, analyzer.classifyZone(1.00f))
    }

    @Test
    fun proximityClassificationAndFarSuppression() {
        // Immediate via heightRatio >= 0.40
        assertEquals(ProximityLevel.IMMEDIATE, analyzer.classifyProximity(0.40f, 0.70f))
        // Immediate via yBottom >= 0.85 even when heightRatio < 0.25
        assertEquals(ProximityLevel.IMMEDIATE, analyzer.classifyProximity(0.15f, 0.85f))
        // Near via 0.25 <= heightRatio < 0.40 and yBottom < 0.85
        assertEquals(ProximityLevel.NEAR, analyzer.classifyProximity(0.25f, 0.60f))
        assertEquals(ProximityLevel.NEAR, analyzer.classifyProximity(0.399f, 0.849f))
        // Far via heightRatio < 0.25 and yBottom < 0.85
        assertEquals(ProximityLevel.FAR, analyzer.classifyProximity(0.249f, 0.849f))

        val farDetection = RawDetection(
            classId = 2,
            confidence = 0.95f,
            boundingBox = BoundingBox(0.40f, 0.50f, 0.60f, 0.74f) // hRatio=0.24, yBottom=0.74
        )
        val immediateByBottom = RawDetection(
            classId = 16,
            confidence = 0.80f,
            boundingBox = BoundingBox(0.40f, 0.70f, 0.60f, 0.86f) // hRatio=0.16, yBottom=0.86
        )

        val result = analyzer.analyze(listOf(farDetection, immediateByBottom))
        assertEquals(1, result.size)
        assertEquals("dog", result[0].label)
        assertEquals(ProximityLevel.IMMEDIATE, result[0].proximityLevel)
    }

    @Test
    fun prioritySortingRanksCenterFirstThenProximityScoreThenConfidence() {
        // Side hazard with huge proximityScore (0.95) and very high confidence (0.99)
        val hugeLeftCar = RawDetection(
            classId = 2,
            confidence = 0.99f,
            boundingBox = BoundingBox(0.02f, 0.10f, 0.30f, 0.95f) // xCenter=0.16 (LEFT), score=0.95
        )
        // Center NEAR hazard with lower proximityScore (0.65)
        val centerNearPerson = RawDetection(
            classId = 0,
            confidence = 0.90f,
            boundingBox = BoundingBox(0.40f, 0.35f, 0.60f, 0.65f) // xCenter=0.50 (CENTER), h=0.30, score=0.65
        )
        // Center IMMEDIATE hazard with higher proximityScore (0.88) and lower confidence (0.70)
        val centerImmediateBench = RawDetection(
            classId = 13,
            confidence = 0.70f,
            boundingBox = BoundingBox(0.40f, 0.45f, 0.60f, 0.88f) // xCenter=0.50 (CENTER), score=0.88
        )
        // Center IMMEDIATE hazard with identical proximityScore (0.88) and higher confidence (0.85)
        val centerImmediateBicycle = RawDetection(
            classId = 1,
            confidence = 0.85f,
            boundingBox = BoundingBox(0.40f, 0.45f, 0.60f, 0.88f) // xCenter=0.50 (CENTER), score=0.88
        )
        // Right hazard with smaller proximityScore (0.72) than hugeLeftCar
        val rightChair = RawDetection(
            classId = 56,
            confidence = 0.88f,
            boundingBox = BoundingBox(0.70f, 0.40f, 0.95f, 0.72f) // xCenter=0.825 (RIGHT), score=0.72
        )

        val ranked = analyzer.analyze(
            listOf(
                rightChair,
                hugeLeftCar,
                centerNearPerson,
                centerImmediateBench,
                centerImmediateBicycle
            )
        )

        assertEquals(
            listOf("bicycle", "bench", "person", "car", "chair"),
            ranked.map { it.label }
        )
    }

    @Test
    fun parsePackedNativeOutputDecodesLatencyAndDetections() {
        val packed = floatArrayOf(
            42.5f,
            2f, 0.88f, 0.10f, 0.20f, 0.50f, 0.90f,
            0f, 0.73f, 0.40f, 0.30f, 0.60f, 0.75f
        )

        val parsed = YoloNcnnDetector.parsePackedOutput(packed)
        assertNotNull(parsed)
        assertEquals(42.5, parsed!!.ncnnInferenceMs, 1e-4)
        assertEquals(2, parsed.detections.size)
        assertEquals(2, parsed.detections[0].classId)
        assertEquals(0.88f, parsed.detections[0].confidence, 1e-5f)
        assertEquals(0.10f, parsed.detections[0].boundingBox.xMin, 1e-5f)
        assertEquals(0, parsed.detections[1].classId)
    }
}
