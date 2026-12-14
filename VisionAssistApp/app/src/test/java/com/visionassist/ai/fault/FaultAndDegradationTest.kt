package com.visionassist.ai.fault

import com.visionassist.ai.audio.ConcisenessGate
import com.visionassist.ai.core.FaultSource
import com.visionassist.ai.core.OperatingMode
import com.visionassist.ai.core.VoiceLocaleConfig
import com.visionassist.ai.service.ForegroundServiceTypeResolver
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class FaultAndDegradationTest {

    private val config = VoiceLocaleConfig.EN_US

    @Test
    fun boundedThreeRetryOutagePromptsRetryOrStopAndHandlesRetryRecoveryAndLocalVisionOnlyStop() =
        runTest {
            val handler = PermissionFaultHandler(localeConfig = config).apply {
                onCameraPermissionResult(true)
                onLocationPermissionResult(true)
                onMicPermissionResult(true)
                setOperatingMode(OperatingMode.FULL_ASSIST)
            }
            val spoken = mutableListOf<String>()
            var attempts = 0

            // 1. Outage fails all 3 bounded reconnection attempts -> prompts "Say Retry or Stop Navigation".
            val outcome1 = handler.executeBoundedReconnection(
                faultType = NavigationFaultType.GPS,
                reason = "GPS signal lost in tunnel",
                attemptReconnect = {
                    attempts++
                    false
                },
                onSpeakPrompt = { spoken.add(it) },
                retryDelayMs = 0L
            )

            assertEquals(ReconnectionOutcome.AWAITING_USER_DECISION, outcome1)
            assertEquals(3, attempts, "Reconnection loop must execute strictly 3 bounded retries")
            assertEquals(OutageRecoveryPhase.AWAITING_USER_DECISION, handler.outageState.value.phase)
            assertEquals(3, handler.outageState.value.retryCount)
            assertFalse(handler.gpsHealthy.value)
            assertTrue(handler.visionHealthy.value, "GPS outage must NOT corrupt Vision health")
            assertEquals(config.gpsUnavailablePrompt, spoken.first())
            assertEquals("Say Retry or Stop Navigation", spoken.last())

            // 2. User says "Retry" -> resets retry count and re-enters bounded loop, recovering on attempt 2.
            assertTrue(handler.onUserRetryNavigation { spoken.add(it) })
            assertEquals(0, handler.outageState.value.retryCount)
            assertEquals(OutageRecoveryPhase.RECONNECTING, handler.outageState.value.phase)

            var retryAttempts = 0
            val outcome2 = handler.executeBoundedReconnection(
                faultType = NavigationFaultType.GPS,
                reason = "User requested GPS retry",
                attemptReconnect = {
                    retryAttempts++
                    retryAttempts == 2
                },
                onSpeakPrompt = { spoken.add(it) },
                retryDelayMs = 0L
            )

            assertEquals(ReconnectionOutcome.RECOVERED, outcome2)
            assertEquals(2, retryAttempts)
            assertTrue(handler.gpsHealthy.value)
            assertEquals(OutageRecoveryPhase.HEALTHY, handler.outageState.value.phase)
            assertEquals(0, handler.outageState.value.retryCount)
            assertEquals(config.serviceRecoveredPrompt, spoken.last())

            // 3. Network outage exhausts 3 retries -> User says "Stop" with healthy camera -> Local Vision-Only!
            val outcome3 = handler.executeBoundedReconnection(
                faultType = NavigationFaultType.NETWORK,
                reason = "Cellular data disconnected",
                attemptReconnect = { false },
                onSpeakPrompt = { spoken.add(it) },
                retryDelayMs = 0L
            )
            assertEquals(ReconnectionOutcome.AWAITING_USER_DECISION, outcome3)
            assertEquals("Say Retry or Stop Navigation", spoken.last())

            val stopDegraded = handler.onUserStopNavigationOnOutage(
                cameraAndVisionHealthy = true
            ) { spoken.add(it) }
            assertEquals(OutageStopResult.DEGRADED_LOCAL_VISION_ONLY, stopDegraded)
            assertEquals(OperatingMode.LOCAL_VISION_ONLY, handler.operatingMode.value)
            assertEquals(OutageRecoveryPhase.DEGRADED_VISION_ONLY, handler.outageState.value.phase)
            assertTrue(handler.visionHealthy.value)
            assertEquals(config.localVisionOnlyModePrompt, spoken.last())

            // 4. Maps API outage + "Stop" when camera is NOT healthy -> full stop to IDLE.
            handler.onCameraPermissionResult(false)
            val stopIdle = handler.onUserStopNavigationOnOutage(
                cameraAndVisionHealthy = false
            ) { spoken.add(it) }
            assertEquals(OutageStopResult.FULL_STOP_IDLE, stopIdle)
            assertEquals(OperatingMode.IDLE, handler.operatingMode.value)
            assertEquals(config.navigationStoppedPrompt, spoken.last())
        }

    @Test
    fun cameraAndYoloFaultsIsolateToAudioGpsOnlyWithoutAffectingNavigationHealth() {
        val handler = PermissionFaultHandler(localeConfig = config).apply {
            onCameraPermissionResult(true)
            onLocationPermissionResult(true)
            onMicPermissionResult(true)
            onNetworkAvailabilityChanged(true)
            setOperatingMode(OperatingMode.FULL_ASSIST)
        }

        // YOLO inference/load fatal fault isolates Vision into Audio GPS-Only mode.
        val yoloPrompt = handler.reportYoloFault(
            source = FaultSource.YOLO_MODEL,
            message = "Failed to load model.ncnn.bin",
            recoverable = false
        )
        assertFalse(handler.visionHealthy.value)
        assertEquals(OperatingMode.AUDIO_GPS_ONLY, handler.operatingMode.value)
        assertEquals(config.audioGpsOnlyModePrompt, yoloPrompt)
        assertTrue(handler.gpsHealthy.value, "YOLO fault must NOT degrade GPS health")
        assertTrue(handler.networkHealthy.value, "YOLO fault must NOT degrade Network health")
        assertTrue(handler.mapsApiHealthy.value, "YOLO fault must NOT degrade Maps API health")
        assertEquals(FaultSource.YOLO_MODEL, handler.faultBuffer.latest()?.source)

        // Reset to FULL_ASSIST and verify Camera hardware fault also isolates to Audio GPS-Only.
        handler.resetVisionHealth()
        handler.setOperatingMode(OperatingMode.FULL_ASSIST)
        val cameraPrompt = handler.reportCameraFault(
            message = "Camera2 disconnected by OS",
            recoverable = false
        )
        assertFalse(handler.visionHealthy.value)
        assertEquals(OperatingMode.AUDIO_GPS_ONLY, handler.operatingMode.value)
        assertEquals(config.audioGpsOnlyModePrompt, cameraPrompt)
        assertTrue(handler.gpsHealthy.value)
        assertEquals(FaultSource.CAMERA, handler.faultBuffer.latest()?.source)
    }

    @Test
    fun locationPermissionDenialAndDynamicForegroundServiceTypesPreventAndroid14SecurityException() {
        val handler = PermissionFaultHandler(localeConfig = config)
        val notice = handler.onLocationPermissionResult(false)
        assertEquals(config.locationPermissionRequiredPrompt, notice)
        assertFalse(handler.locationPermissionGranted.value)
        assertFalse(handler.gpsHealthy.value)
        assertEquals(FaultSource.PERMISSION, handler.latestFault.value?.source)

        // Granting location restores GPS health and returns null prompt.
        assertNull(handler.onLocationPermissionResult(true))
        assertTrue(handler.locationPermissionGranted.value)
        assertTrue(handler.gpsHealthy.value)

        // Android 14 (API 34) dynamic Foreground Service Type masks:
        // 1. All granted -> LOCATION | CAMERA | MICROPHONE
        assertEquals(
            ForegroundServiceTypeResolver.TYPE_LOCATION or
                ForegroundServiceTypeResolver.TYPE_CAMERA or
                ForegroundServiceTypeResolver.TYPE_MICROPHONE,
            ForegroundServiceTypeResolver.resolveMask(
                sdkInt = 34,
                micGranted = true,
                cameraGranted = true,
                locationGranted = true
            )
        )

        // 2. Audio GPS-Only (Camera DENIED) -> LOCATION | MICROPHONE only (never requests CAMERA!)
        assertEquals(
            ForegroundServiceTypeResolver.TYPE_LOCATION or
                ForegroundServiceTypeResolver.TYPE_MICROPHONE,
            ForegroundServiceTypeResolver.resolveMask(
                sdkInt = 34,
                micGranted = true,
                cameraGranted = false,
                locationGranted = true
            )
        )

        // 3. Local Vision-Only (Location DENIED) -> CAMERA | MICROPHONE only (never requests LOCATION!)
        assertEquals(
            ForegroundServiceTypeResolver.TYPE_CAMERA or
                ForegroundServiceTypeResolver.TYPE_MICROPHONE,
            ForegroundServiceTypeResolver.resolveMask(
                sdkInt = 34,
                micGranted = true,
                cameraGranted = true,
                locationGranted = false
            )
        )

        // 4. All denied -> TYPE_NONE (0) so service skips startForeground safely.
        assertEquals(
            ForegroundServiceTypeResolver.TYPE_NONE,
            ForegroundServiceTypeResolver.resolveMask(
                sdkInt = 34,
                micGranted = false,
                cameraGranted = false,
                locationGranted = false
            )
        )

        // 5. Android 10 (API 29) only includes LOCATION (CAMERA/MICROPHONE FGS types were added in API 30).
        assertEquals(
            ForegroundServiceTypeResolver.TYPE_LOCATION,
            ForegroundServiceTypeResolver.resolveMask(
                sdkInt = 29,
                micGranted = true,
                cameraGranted = true,
                locationGranted = true
            )
        )
    }

    @Test
    fun allSlice3SpokenPromptsMeetTwelveWordConcisenessCap() {
        val slice3Prompts = listOf(
            config.locationPermissionRequiredPrompt,
            config.mapsApiKeyMissingPrompt,
            config.gpsUnavailablePrompt,
            config.networkUnavailablePrompt,
            config.mapsApiUnavailablePrompt,
            config.serviceRecoveredPrompt,
            config.retryOrStopNavigationPrompt,
            config.retryingNavigationPrompt,
            config.noWalkingRoutePrompt,
            config.reroutingPrompt,
            config.audioGpsOnlyModePrompt,
            config.localVisionOnlyModePrompt
        )
        for (prompt in slice3Prompts) {
            assertTrue(
                ConcisenessGate.wordCount(prompt) <= ConcisenessGate.MAX_WORDS,
                "Slice 3 prompt exceeded 12 words: '$prompt'"
            )
        }
    }
}
