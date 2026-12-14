package com.visionassist.ai.navigation

import com.visionassist.ai.audio.ConcisenessGate
import com.visionassist.ai.core.Clock
import com.visionassist.ai.core.MonotonicClock
import com.visionassist.ai.core.VoiceLocaleConfig
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.round
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Pure Kotlin geographic math, step conversion (FR-08), and Google Encoded Polyline decoding.
 */
object RouteGeometry {
    const val STRIDE_METERS: Double = 0.75
    private const val EARTH_RADIUS_METERS: Double = 6_371_000.0

    /**
     * Exact FR-08 / TECH_SPEC Item 11 walking step conversion: steps = round(meters / 0.75).
     */
    fun metersToSteps(meters: Double): Int {
        if (!meters.isFinite() || meters <= 0.0) return 0
        return round(meters / STRIDE_METERS).toInt()
    }

    /**
     * Decodes a Google Encoded Polyline string (precision 1e5) into WGS-84 GeoPoints.
     */
    fun decodePolyline(encoded: String): List<GeoPoint> {
        if (encoded.isEmpty()) return emptyList()
        val points = ArrayList<GeoPoint>()
        var index = 0
        val length = encoded.length
        var lat = 0
        var lng = 0

        while (index < length) {
            var shift = 0
            var result = 0
            var b: Int
            do {
                if (index >= length) return points
                b = encoded[index++].code - 63
                result = result or ((b and 0x1f) shl shift)
                shift += 5
            } while (b >= 0x20)
            val dLat = if ((result and 1) != 0) (result shr 1).inv() else (result shr 1)
            lat += dLat

            shift = 0
            result = 0
            do {
                if (index >= length) return points
                b = encoded[index++].code - 63
                result = result or ((b and 0x1f) shl shift)
                shift += 5
            } while (b >= 0x20)
            val dLng = if ((result and 1) != 0) (result shr 1).inv() else (result shr 1)
            lng += dLng

            points.add(GeoPoint(lat / 1e5, lng / 1e5))
        }
        return points
    }

    /**
     * Great-circle distance in meters between two WGS-84 coordinates via Haversine formula.
     */
    fun haversineMeters(a: GeoPoint, b: GeoPoint): Double {
        val dLat = Math.toRadians(b.latitude - a.latitude)
        val dLng = Math.toRadians(b.longitude - a.longitude)
        val lat1 = Math.toRadians(a.latitude)
        val lat2 = Math.toRadians(b.latitude)

        val sinLat = sin(dLat / 2.0)
        val sinLng = sin(dLng / 2.0)
        val h = sinLat * sinLat + cos(lat1) * cos(lat2) * sinLng * sinLng
        val c = 2.0 * atan2(sqrt(h), sqrt((1.0 - h).coerceAtLeast(0.0)))
        return EARTH_RADIUS_METERS * c
    }

    /**
     * Shortest distance in meters from [point] to line segment [segStart]..[segEnd].
     */
    fun pointToSegmentDistanceMeters(
        point: GeoPoint,
        segStart: GeoPoint,
        segEnd: GeoPoint
    ): Double {
        val refLatRad = Math.toRadians(point.latitude)
        val cosLat = cos(refLatRad).coerceAtLeast(1e-6)
        val metersPerDegLat = Math.toRadians(1.0) * EARTH_RADIUS_METERS
        val metersPerDegLng = metersPerDegLat * cosLat

        val ax = (segStart.longitude - point.longitude) * metersPerDegLng
        val ay = (segStart.latitude - point.latitude) * metersPerDegLat
        val bx = (segEnd.longitude - point.longitude) * metersPerDegLng
        val by = (segEnd.latitude - point.latitude) * metersPerDegLat

        val dx = bx - ax
        val dy = by - ay
        val segLenSq = dx * dx + dy * dy
        if (segLenSq <= 1e-9) {
            return haversineMeters(point, segStart)
        }

        // Project origin (point) onto segment A -> B, clamped to [0, 1].
        val t = (-(ax * dx + ay * dy) / segLenSq).coerceIn(0.0, 1.0)
        val closestLat = segStart.latitude + t * (segEnd.latitude - segStart.latitude)
        val closestLng = segStart.longitude + t * (segEnd.longitude - segStart.longitude)
        return haversineMeters(point, GeoPoint(closestLat, closestLng))
    }

    /**
     * Minimum distance in meters from [point] to any segment along [polyline].
     */
    fun distanceToPolylineMeters(point: GeoPoint, polyline: List<GeoPoint>): Double {
        if (polyline.isEmpty()) return Double.POSITIVE_INFINITY
        if (polyline.size == 1) return haversineMeters(point, polyline[0])

        var minDistance = Double.POSITIVE_INFINITY
        for (i in 0 until polyline.lastIndex) {
            val d = pointToSegmentDistanceMeters(point, polyline[i], polyline[i + 1])
            if (d < minDistance) {
                minDistance = d
            }
        }
        return minDistance
    }
}

/**
 * Pure Kotlin HTML tag & entity sanitizer for Google Directions html_instructions.
 */
object HtmlInstructionSanitizer {
    private val BLOCK_BREAK_REGEX = Regex("(?i)<\\s*(?:div|br|p)[^>]*>")
    private val TAG_REGEX = Regex("<[^>]+>")
    private val WHITESPACE_REGEX = Regex("\\s+")
    private val SPACE_BEFORE_PUNCT_REGEX = Regex("\\s+([.,;:])")

    fun stripHtml(html: String): String {
        if (html.isBlank()) return ""
        val withBreaks = BLOCK_BREAK_REGEX.replace(html, ". ")
        val withoutTags = TAG_REGEX.replace(withBreaks, " ")
        val decoded = withoutTags
            .replace("&nbsp;", " ")
            .replace("&amp;", "&")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace("&#39;", "'")
            .replace("&apos;", "'")
        return SPACE_BEFORE_PUNCT_REGEX.replace(
            WHITESPACE_REGEX.replace(decoded, " ").trim(),
            "$1"
        ).replace("..", ".").trim().trimStart('.').trim()
    }
}

/**
 * Output of evaluating a single GPS fix against the active walking route.
 */
sealed interface RouteProgressUpdate {
    data class RejectedLowAccuracy(val accuracyMeters: Float) : RouteProgressUpdate
    data object NoActiveRoute : RouteProgressUpdate
    data class Progress(
        val currentStepIndex: Int,
        val currentStep: RouteStep,
        val remainingStepMeters: Double,
        val remainingSteps: Int,
        val distanceToDestinationMeters: Double,
        val distanceFromPolylineMeters: Double,
        val spokenCue: String?,
        val advancedToNewStep: Boolean,
        val isOffRoute: Boolean,
        val shouldReroute: Boolean
    ) : RouteProgressUpdate

    data class Arrived(
        val distanceToDestinationMeters: Double,
        val spokenCue: String
    ) : RouteProgressUpdate
}

/**
 * Pure Kotlin stateful walking route progress tracker implementing TECH_SPEC Items 6 & 11,
 * FR-06..FR-09, and UC-05..UC-06:
 * - Rejects GPS fixes where accuracy > 20.0 m.
 * - Converts distances via round(meters / 0.75).
 * - Advances to next maneuver when distance to current step end-point <= 8.0 m.
 * - Triggers arrival ONLY when distance to destination <= 10.0 m across 2 consecutive valid fixes.
 * - Detects off-route when > 20.0 m from active polyline continuously for >= 10 s,
 *   enforcing a >= 15 s cooldown between re-route requests.
 * - Emits concise spoken turn-by-turn cues guaranteed <= 12 words.
 */
class RouteProgressTracker(
    private val localeConfig: VoiceLocaleConfig = VoiceLocaleConfig.EN_US,
    private val clock: Clock = MonotonicClock
) {
    private var activeRoute: WalkingRoute? = null
    private var activePolyline: List<GeoPoint> = emptyList()
    private var currentStepIndex: Int = 0
    private var consecutiveArrivalFixes: Int = 0
    private var offRouteSinceMs: Long? = null
    private var lastRerouteRequestMs: Long? = null
    private var lastAnnouncedStepIndex: Int = -1
    private var lastAnnouncedRemainingSteps: Int = Int.MAX_VALUE
    private var latestRemainingSteps: Int = 0
    private var arrived: Boolean = false

    val route: WalkingRoute?
        get() = activeRoute

    val currentStep: RouteStep?
        get() = activeRoute?.steps?.getOrNull(currentStepIndex)

    val stepIndex: Int
        get() = currentStepIndex

    val arrivalFixCount: Int
        get() = consecutiveArrivalFixes

    val hasArrived: Boolean
        get() = arrived

    fun setRoute(route: WalkingRoute, preserveRerouteCooldown: Boolean = false) {
        activeRoute = route
        activePolyline = resolvePolyline(route)
        currentStepIndex = 0
        consecutiveArrivalFixes = 0
        offRouteSinceMs = null
        if (!preserveRerouteCooldown) {
            lastRerouteRequestMs = null
        }
        lastAnnouncedStepIndex = -1
        lastAnnouncedRemainingSteps = Int.MAX_VALUE
        latestRemainingSteps = route.steps.firstOrNull()?.initialSteps ?: route.totalSteps
        arrived = false
    }

    fun clear() {
        activeRoute = null
        activePolyline = emptyList()
        currentStepIndex = 0
        consecutiveArrivalFixes = 0
        offRouteSinceMs = null
        lastRerouteRequestMs = null
        lastAnnouncedStepIndex = -1
        lastAnnouncedRemainingSteps = Int.MAX_VALUE
        latestRemainingSteps = 0
        arrived = false
    }

    fun formatStepCue(step: RouteStep, remainingSteps: Int): String {
        val raw = localeConfig.formatWalkingStepCue(
            cleanInstruction = step.instruction,
            remainingSteps = remainingSteps,
            maxWords = ConcisenessGate.MAX_WORDS
        )
        return ConcisenessGate.enforce(raw, ConcisenessGate.MAX_WORDS)
    }

    fun currentCueText(): String? {
        val step = currentStep ?: return null
        val steps = if (latestRemainingSteps > 0) latestRemainingSteps else step.initialSteps
        return formatStepCue(step, steps)
    }

    fun onLocationFix(fix: LocationFix, nowMs: Long = clock.nowMs()): RouteProgressUpdate {
        if (!fix.accuracyMeters.isFinite() ||
            fix.accuracyMeters < 0.0f ||
            fix.accuracyMeters > MAX_ACCEPTED_GPS_ACCURACY_METERS
        ) {
            return RouteProgressUpdate.RejectedLowAccuracy(fix.accuracyMeters)
        }

        val currentRoute = activeRoute ?: return RouteProgressUpdate.NoActiveRoute
        if (arrived || currentRoute.steps.isEmpty()) {
            return RouteProgressUpdate.NoActiveRoute
        }

        val userPoint = fix.toGeoPoint()
        val destinationPoint = GeoPoint(
            latitude = currentRoute.destination.latitude,
            longitude = currentRoute.destination.longitude
        )
        val distanceToDestination = RouteGeometry.haversineMeters(userPoint, destinationPoint)

        // UC-06 Step 6 / TECH_SPEC Item 11: 2-consecutive-fix arrival hysteresis <= 10.0 m.
        if (distanceToDestination <= ARRIVAL_THRESHOLD_METERS) {
            consecutiveArrivalFixes += 1
            if (consecutiveArrivalFixes >= ARRIVAL_CONSECUTIVE_FIXES) {
                arrived = true
                return RouteProgressUpdate.Arrived(
                    distanceToDestinationMeters = distanceToDestination,
                    spokenCue = ConcisenessGate.enforce(localeConfig.arrivedPrompt)
                )
            }
        } else {
            consecutiveArrivalFixes = 0
        }

        // Advance to next step when within <= 8.0 m of current step end-point.
        var advanced = false
        while (currentStepIndex < currentRoute.steps.lastIndex) {
            val stepEnd = currentRoute.steps[currentStepIndex].endLocation
            val distToEnd = RouteGeometry.haversineMeters(userPoint, stepEnd)
            if (distToEnd <= STEP_ADVANCEMENT_THRESHOLD_METERS) {
                currentStepIndex += 1
                advanced = true
            } else {
                break
            }
        }

        val activeStep = currentRoute.steps[currentStepIndex]
        val remainingStepMeters = RouteGeometry.haversineMeters(userPoint, activeStep.endLocation)
        val remainingSteps = RouteGeometry.metersToSteps(remainingStepMeters)
        latestRemainingSteps = remainingSteps

        // Off-route detection: > 20.0 m continuously for >= 10 s, subject to 15 s re-route cooldown.
        val distanceFromPolyline = RouteGeometry.distanceToPolylineMeters(userPoint, activePolyline)
        val isOffRoute = distanceFromPolyline > OFF_ROUTE_DISTANCE_METERS
        var shouldReroute = false

        if (isOffRoute) {
            val startedOffRouteAt = offRouteSinceMs ?: nowMs.also { offRouteSinceMs = it }
            val offRouteDurationMs = nowMs - startedOffRouteAt
            if (offRouteDurationMs >= OFF_ROUTE_SUSTAINED_MS) {
                val lastReq = lastRerouteRequestMs
                if (lastReq == null || (nowMs - lastReq) >= REROUTE_COOLDOWN_MS) {
                    shouldReroute = true
                    lastRerouteRequestMs = nowMs
                }
            }
        } else {
            offRouteSinceMs = null
        }

        // Emit spoken cue on initial fix, step advancement, or meaningful progress milestone.
        val shouldSpeakCue = when {
            lastAnnouncedStepIndex != currentStepIndex -> true
            advanced -> true
            remainingSteps > 0 && (lastAnnouncedRemainingSteps - remainingSteps) >= STEP_REMINDER_DELTA -> true
            remainingSteps in 1..APPROACH_MANEUVER_STEPS &&
                lastAnnouncedRemainingSteps > APPROACH_MANEUVER_STEPS + 5 -> true
            else -> false
        }

        val spokenCue = if (shouldSpeakCue) {
            lastAnnouncedStepIndex = currentStepIndex
            lastAnnouncedRemainingSteps = remainingSteps
            formatStepCue(activeStep, remainingSteps)
        } else {
            null
        }

        return RouteProgressUpdate.Progress(
            currentStepIndex = currentStepIndex,
            currentStep = activeStep,
            remainingStepMeters = remainingStepMeters,
            remainingSteps = remainingSteps,
            distanceToDestinationMeters = distanceToDestination,
            distanceFromPolylineMeters = distanceFromPolyline,
            spokenCue = spokenCue,
            advancedToNewStep = advanced,
            isOffRoute = isOffRoute,
            shouldReroute = shouldReroute
        )
    }

    private fun resolvePolyline(route: WalkingRoute): List<GeoPoint> {
        if (route.overviewPolylinePoints.size >= 2) {
            return route.overviewPolylinePoints
        }
        val stitched = buildList {
            for (step in route.steps) {
                if (step.polylinePoints.isNotEmpty()) {
                    addAll(step.polylinePoints)
                } else {
                    add(step.startLocation)
                    add(step.endLocation)
                }
            }
        }
        return if (stitched.isNotEmpty()) {
            stitched
        } else {
            listOf(
                route.origin,
                GeoPoint(route.destination.latitude, route.destination.longitude)
            )
        }
    }

    companion object {
        const val MAX_ACCEPTED_GPS_ACCURACY_METERS: Float = 20.0f
        const val STEP_ADVANCEMENT_THRESHOLD_METERS: Double = 8.0
        const val ARRIVAL_THRESHOLD_METERS: Double = 10.0
        const val ARRIVAL_CONSECUTIVE_FIXES: Int = 2
        const val OFF_ROUTE_DISTANCE_METERS: Double = 20.0
        const val OFF_ROUTE_SUSTAINED_MS: Long = 10_000L
        const val REROUTE_COOLDOWN_MS: Long = 15_000L

        private const val STEP_REMINDER_DELTA: Int = 20
        private const val APPROACH_MANEUVER_STEPS: Int = 10
    }
}
