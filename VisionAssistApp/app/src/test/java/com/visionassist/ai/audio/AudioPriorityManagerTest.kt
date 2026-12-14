package com.visionassist.ai.audio

import com.visionassist.ai.core.BoundingBox
import com.visionassist.ai.core.Clock
import com.visionassist.ai.core.DetectedObstacle
import com.visionassist.ai.core.FaultSource
import com.visionassist.ai.core.ProximityLevel
import com.visionassist.ai.core.SpatialZone
import com.visionassist.ai.fault.PermissionFaultHandler
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.Locale

class AudioPriorityManagerTest {

    private data class SpokenCall(
        val text: String,
        val queueMode: TtsQueueMode,
        val utteranceId: String
    )

    private class FakeTtsPort(
        override var isReady: Boolean = true,
        var initResult: Boolean = true,
        var speakShouldSucceed: Boolean = true
    ) : TtsPort {
        private var activeListener: TtsUtteranceListener? = null
        val calls = mutableListOf<SpokenCall>()
        var stopCount = 0

        override fun setListener(listener: TtsUtteranceListener?) {
            activeListener = listener
        }

        override fun initialize(locale: Locale, onReady: (Boolean) -> Unit) {
            isReady = initResult
            onReady(initResult)
        }

        override fun speak(text: String, queueMode: TtsQueueMode, utteranceId: String): Boolean {
            if (!isReady || !speakShouldSucceed) {
                return false
            }
            calls.add(SpokenCall(text, queueMode, utteranceId))
            return true
        }

        override fun stop() {
            stopCount++
        }

        override fun shutdown() {
            isReady = false
        }

        fun completeLastUtterance() {
            val last = calls.lastOrNull() ?: return
            activeListener?.onDone(last.utteranceId)
        }

        fun failLastUtterance(reason: String = "audio sink error") {
            val last = calls.lastOrNull() ?: return
            activeListener?.onError(last.utteranceId, reason)
        }
    }

    private class FakeHapticsPort : HapticsPort {
        var triggerCount = 0

        override fun triggerUrgentObstacleFallback(): Boolean {
            triggerCount++
            return true
        }
    }

    private class MutableClock(var currentMs: Long = 10_000L) : Clock {
        override fun nowMs(): Long = currentMs
        fun advanceBy(deltaMs: Long) {
            currentMs += deltaMs
        }
    }

    private fun sampleObstacle(
        label: String = "car",
        zone: SpatialZone = SpatialZone.CENTER,
        classId: Int = 2
    ): DetectedObstacle = DetectedObstacle(
        classId = classId,
        label = label,
        confidence = 0.92f,
        boundingBox = BoundingBox(0.35f, 0.30f, 0.65f, 0.85f),
        spatialZone = zone,
        proximityLevel = ProximityLevel.IMMEDIATE,
        proximityScore = 0.85f
    )

    @Test
    fun highPriorityObstaclePreemptsNormalCueWithFlushAndDefersSubsequentNormalCues() {
        val tts = FakeTtsPort()
        val haptics = FakeHapticsPort()
        val clock = MutableClock()
        val manager = DefaultAudioPriorityManager(tts, haptics, clock = clock)

        // Normal navigation cue dispatches via QUEUE_ADD when no high alert is active.
        assertTrue(manager.enqueueNavigationCue("Turn left in 12 steps."))
        assertEquals(1, tts.calls.size)
        assertEquals(TtsQueueMode.ADD, tts.calls[0].queueMode)
        assertEquals("Turn left in 12 steps.", tts.calls[0].text)
        assertFalse(manager.isHighPriorityActive.value)

        // Urgent obstacle immediately preempts via QUEUE_FLUSH and marks high priority active.
        assertTrue(manager.enqueueObstacleAlert(sampleObstacle(label = "car", zone = SpatialZone.CENTER)))
        assertEquals(2, tts.calls.size)
        assertEquals(TtsQueueMode.FLUSH, tts.calls[1].queueMode)
        assertEquals("Car ahead center", tts.calls[1].text)
        assertTrue(manager.isHighPriorityActive.value)

        // Routine navigation cue arriving while high alert is active is deferred (NOT spoken yet).
        assertFalse(manager.enqueueNavigationCue("Continue straight 15 steps."))
        assertEquals(2, tts.calls.size)

        // Once high-priority utterance finishes, deferred normal cue dispatches via QUEUE_ADD.
        tts.completeLastUtterance()
        assertFalse(manager.isHighPriorityActive.value)
        assertEquals(3, tts.calls.size)
        assertEquals(TtsQueueMode.ADD, tts.calls[2].queueMode)
        assertEquals("Continue straight 15 steps.", tts.calls[2].text)
        assertEquals(0, haptics.triggerCount)
    }

    @Test
    fun deduplicatesIdenticalClassAndZoneForThreeSecondsWhileAllowingDistinctKeys() {
        val tts = FakeTtsPort()
        val haptics = FakeHapticsPort()
        val clock = MutableClock(1_000L)
        val manager = DefaultAudioPriorityManager(tts, haptics, clock = clock)

        val centerCar = sampleObstacle(label = "car", zone = SpatialZone.CENTER)
        val leftCar = sampleObstacle(label = "car", zone = SpatialZone.LEFT)
        val centerPerson = sampleObstacle(label = "person", zone = SpatialZone.CENTER, classId = 0)

        assertTrue(manager.enqueueObstacleAlert(centerCar))
        tts.completeLastUtterance()
        assertEquals(1, tts.calls.size)

        // Suppressed at +1000ms and +2999ms.
        clock.advanceBy(1_000L)
        assertFalse(manager.enqueueObstacleAlert(centerCar))
        clock.advanceBy(1_999L)
        assertFalse(manager.enqueueObstacleAlert(centerCar))
        assertEquals(1, tts.calls.size)

        // Different zone or different class dispatches immediately despite centerCar cooldown.
        assertTrue(manager.enqueueObstacleAlert(leftCar))
        tts.completeLastUtterance()
        assertTrue(manager.enqueueObstacleAlert(centerPerson))
        tts.completeLastUtterance()
        assertEquals(3, tts.calls.size)

        // At exactly +3000ms since centerCar's initial alert, centerCar fires again.
        clock.advanceBy(1L)
        assertTrue(manager.enqueueObstacleAlert(centerCar))
        assertEquals(4, tts.calls.size)
        assertEquals("Car ahead center", tts.calls.last().text)
    }

    @Test
    fun twoConsecutiveAbsentFramesResetCooldownImmediatelyWhileSingleAbsentFrameDoesNot() {
        val tts = FakeTtsPort()
        val haptics = FakeHapticsPort()
        val clock = MutableClock(5_000L)
        val manager = DefaultAudioPriorityManager(tts, haptics, clock = clock)

        val centerPerson = sampleObstacle(label = "person", zone = SpatialZone.CENTER, classId = 0)

        // Frame 1: person detected -> spoken.
        assertTrue(manager.onVisionFrameProcessed(listOf(centerPerson)))
        tts.completeLastUtterance()
        assertEquals(1, tts.calls.size)

        // Frame 2: 1 absent frame -> cooldown must NOT reset yet.
        clock.advanceBy(200L)
        assertFalse(manager.onVisionFrameProcessed(emptyList()))

        // Frame 3: person returns after only 1 absent frame (within 3s) -> still suppressed!
        clock.advanceBy(200L)
        assertFalse(manager.onVisionFrameProcessed(listOf(centerPerson)))
        assertEquals(1, tts.calls.size)

        // Frames 4 & 5: 2 consecutive absent frames -> cooldown immediately resets!
        clock.advanceBy(200L)
        assertFalse(manager.onVisionFrameProcessed(emptyList()))
        clock.advanceBy(200L)
        assertFalse(manager.onVisionFrameProcessed(emptyList()))

        // Frame 6: person returns at only +1000ms total -> spoken immediately!
        clock.advanceBy(200L)
        assertTrue(manager.onVisionFrameProcessed(listOf(centerPerson)))
        assertEquals(2, tts.calls.size)
        assertEquals("Person ahead center", tts.calls.last().text)
    }

    @Test
    fun concisenessGateEnforcesMaxTwelveWordsOnAllSpokenOutputs() {
        val longCue = "Please proceed straight ahead carefully down this very long sidewalk toward the next intersection now"
        assertTrue(ConcisenessGate.wordCount(longCue) > 12)
        val enforced = ConcisenessGate.enforce(longCue)
        assertEquals(12, ConcisenessGate.wordCount(enforced))

        val tts = FakeTtsPort()
        val haptics = FakeHapticsPort()
        val manager = DefaultAudioPriorityManager(tts, haptics)

        assertTrue(manager.enqueueNavigationCue(longCue))
        assertEquals(1, tts.calls.size)
        assertTrue(ConcisenessGate.wordCount(tts.calls[0].text) <= 12)
        assertEquals(enforced, tts.calls[0].text)
    }

    @Test
    fun hapticFallbackTriggersOnTtsInitFailureSynchronousSpeakFailureAndAsyncUtteranceError() {
        val faultHandler = PermissionFaultHandler()
        val haptics = FakeHapticsPort()
        val clock = MutableClock(1_000L)

        // Case 1: TTS fails to initialize -> urgent obstacle immediately triggers haptic fallback.
        val uninitTts = FakeTtsPort(isReady = false, initResult = false)
        val manager1 = DefaultAudioPriorityManager(uninitTts, haptics, faultHandler = faultHandler, clock = clock)
        var initReadyResult = true
        manager1.initialize { initReadyResult = it }
        assertFalse(initReadyResult)
        assertFalse(manager1.isTtsHealthy.value)
        assertFalse(faultHandler.ttsHealthy.value)

        assertTrue(manager1.enqueueObstacleAlert(sampleObstacle(label = "car", zone = SpatialZone.CENTER)))
        assertEquals(1, haptics.triggerCount)
        assertEquals(FaultSource.AUDIO, faultHandler.latestFault.value?.source)

        // Case 2: TTS speak() fails synchronously on urgent obstacle -> haptic fallback triggers.
        val syncFailTts = FakeTtsPort(isReady = true, speakShouldSucceed = false)
        val manager2 = DefaultAudioPriorityManager(syncFailTts, haptics, faultHandler = faultHandler, clock = clock)
        assertTrue(manager2.enqueueObstacleAlert(sampleObstacle(label = "bicycle", zone = SpatialZone.LEFT, classId = 1)))
        assertEquals(2, haptics.triggerCount)
        assertFalse(manager2.isHighPriorityActive.value)

        // Case 3: TTS async onError fires during active urgent obstacle utterance -> haptic fallback triggers.
        val asyncFailTts = FakeTtsPort(isReady = true, speakShouldSucceed = true)
        val manager3 = DefaultAudioPriorityManager(asyncFailTts, haptics, faultHandler = faultHandler, clock = clock)
        assertTrue(manager3.enqueueObstacleAlert(sampleObstacle(label = "bus", zone = SpatialZone.RIGHT, classId = 5)))
        assertTrue(manager3.isHighPriorityActive.value)
        assertEquals(2, haptics.triggerCount)

        asyncFailTts.failLastUtterance("synthesis failed")
        assertEquals(3, haptics.triggerCount)
        assertFalse(manager3.isHighPriorityActive.value)
        assertFalse(manager3.isTtsHealthy.value)

        // Case 4: Verify exact TECH_SPEC Item 13 waveform constants.
        assertArrayEquals(longArrayOf(0L, 200L, 100L, 200L, 100L, 300L), HapticFallbackController.URGENT_TIMINGS_MS)
        assertArrayEquals(intArrayOf(0, 255, 0, 255, 0, 255), HapticFallbackController.URGENT_AMPLITUDES)
        assertEquals(-1, HapticFallbackController.NO_REPEAT)
    }
}
