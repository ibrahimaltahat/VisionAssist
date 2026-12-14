package com.visionassist.ai.vision

import com.visionassist.ai.core.BoundingBox
import com.visionassist.ai.core.DetectedObstacle
import com.visionassist.ai.core.ProximityLevel
import com.visionassist.ai.core.SpatialZone

data class RawDetection(
    val classId: Int,
    val confidence: Float,
    val boundingBox: BoundingBox
)

/**
 * Pure Kotlin obstacle filtering, spatial zone partitioning, proximity classification,
 * and priority ranking engine (TECH_SPEC Items 9 & 10, FR-11, FR-12, NFR-04, UC-08 Alt 2a).
 */
class ObstacleAnalyzer {

    fun classifyZone(xCenter: Float): SpatialZone = when {
        xCenter < LEFT_ZONE_BOUNDARY -> SpatialZone.LEFT
        xCenter > RIGHT_ZONE_BOUNDARY -> SpatialZone.RIGHT
        else -> SpatialZone.CENTER
    }

    fun classifyProximity(heightRatio: Float, yBottom: Float): ProximityLevel = when {
        heightRatio >= IMMEDIATE_HEIGHT_THRESHOLD || yBottom >= IMMEDIATE_BOTTOM_THRESHOLD -> {
            ProximityLevel.IMMEDIATE
        }
        heightRatio >= NEAR_HEIGHT_THRESHOLD -> {
            ProximityLevel.NEAR
        }
        else -> {
            ProximityLevel.FAR
        }
    }

    fun analyze(rawDetections: List<RawDetection>): List<DetectedObstacle> {
        if (rawDetections.isEmpty()) {
            return emptyList()
        }

        return rawDetections
            .asSequence()
            .filter { it.confidence >= CONFIDENCE_THRESHOLD }
            .mapNotNull { raw ->
                val label = COCO_OBSTACLE_WHITELIST[raw.classId] ?: return@mapNotNull null
                val box = raw.boundingBox
                val proximity = classifyProximity(box.heightRatio, box.yBottom)
                if (proximity == ProximityLevel.FAR) {
                    return@mapNotNull null
                }
                DetectedObstacle(
                    classId = raw.classId,
                    label = label,
                    confidence = raw.confidence,
                    boundingBox = box,
                    spatialZone = classifyZone(box.xCenter),
                    proximityLevel = proximity,
                    proximityScore = box.proximityScore
                )
            }
            .sortedWith(OBSTACLE_PRIORITY_COMPARATOR)
            .toList()
    }

    companion object {
        const val CONFIDENCE_THRESHOLD: Float = 0.60f
        const val NMS_IOU_THRESHOLD: Float = 0.45f

        const val LEFT_ZONE_BOUNDARY: Float = 0.33f
        const val RIGHT_ZONE_BOUNDARY: Float = 0.67f

        const val IMMEDIATE_HEIGHT_THRESHOLD: Float = 0.40f
        const val IMMEDIATE_BOTTOM_THRESHOLD: Float = 0.85f
        const val NEAR_HEIGHT_THRESHOLD: Float = 0.25f

        /**
         * Walking-path obstacle whitelist verified against COCO class indices in metadata.yaml.
         */
        val COCO_OBSTACLE_WHITELIST: Map<Int, String> = mapOf(
            0 to "person",
            1 to "bicycle",
            2 to "car",
            3 to "motorcycle",
            5 to "bus",
            7 to "truck",
            9 to "traffic light",
            10 to "fire hydrant",
            11 to "stop sign",
            13 to "bench",
            16 to "dog",
            56 to "chair",
            58 to "potted plant"
        )

        /**
         * UC-08 Alt 2a / TECH_SPEC Item 10 prioritization:
         * 1. CENTER zone strictly before LEFT / RIGHT zones.
         * 2. Higher proximity score max(hRatio, yBottom).
         * 3. Higher confidence score as tie-breaker.
         */
        val OBSTACLE_PRIORITY_COMPARATOR: Comparator<DetectedObstacle> = Comparator { a, b ->
            val zoneRankA = if (a.spatialZone == SpatialZone.CENTER) 0 else 1
            val zoneRankB = if (b.spatialZone == SpatialZone.CENTER) 0 else 1
            if (zoneRankA != zoneRankB) {
                return@Comparator zoneRankA.compareTo(zoneRankB)
            }
            val proxCmp = b.proximityScore.compareTo(a.proximityScore)
            if (proxCmp != 0) {
                return@Comparator proxCmp
            }
            b.confidence.compareTo(a.confidence)
        }
    }
}
