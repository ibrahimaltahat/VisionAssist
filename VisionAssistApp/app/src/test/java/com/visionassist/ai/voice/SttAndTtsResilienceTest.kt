package com.visionassist.ai.voice

import com.visionassist.ai.audio.AndroidTtsEngine
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.Locale

class SttAndTtsResilienceTest {

    @Test
    fun defaultSttTimeoutIsExtendedToFifteenSeconds() {
        assertEquals(15_000L, SttPort.DEFAULT_STT_TIMEOUT_MS)
    }

    @Test
    fun shouldSilentlyRestartSttEnforcesSpeechStartedBudgetAndRetryBoundaries() {
        // Allowed: speech has not started, remaining budget >= 2_500ms, silentRestarts < 2.
        assertTrue(
            AndroidSttEngine.shouldSilentlyRestartStt(
                speechStarted = false,
                remainingMs = 15_000L,
                silentRestarts = 0
            )
        )
        assertTrue(
            AndroidSttEngine.shouldSilentlyRestartStt(
                speechStarted = false,
                remainingMs = 2_500L,
                silentRestarts = 0
            )
        )
        assertTrue(
            AndroidSttEngine.shouldSilentlyRestartStt(
                speechStarted = false,
                remainingMs = 2_500L,
                silentRestarts = 1
            )
        )
        assertTrue(
            AndroidSttEngine.shouldSilentlyRestartStt(
                speechStarted = false,
                remainingMs = 8_000L,
                silentRestarts = 1
            )
        )

        // Blocked: speech already started via onBeginningOfSpeech().
        assertFalse(
            AndroidSttEngine.shouldSilentlyRestartStt(
                speechStarted = true,
                remainingMs = 15_000L,
                silentRestarts = 0
            )
        )
        assertFalse(
            AndroidSttEngine.shouldSilentlyRestartStt(
                speechStarted = true,
                remainingMs = 2_500L,
                silentRestarts = 1
            )
        )

        // Blocked: insufficient remaining time budget (< 2_500ms).
        assertFalse(
            AndroidSttEngine.shouldSilentlyRestartStt(
                speechStarted = false,
                remainingMs = 2_499L,
                silentRestarts = 0
            )
        )
        assertFalse(
            AndroidSttEngine.shouldSilentlyRestartStt(
                speechStarted = false,
                remainingMs = 0L,
                silentRestarts = 0
            )
        )
        assertFalse(
            AndroidSttEngine.shouldSilentlyRestartStt(
                speechStarted = false,
                remainingMs = -100L,
                silentRestarts = 0
            )
        )

        // Blocked: silent restart cap reached (silentRestarts >= 2).
        assertFalse(
            AndroidSttEngine.shouldSilentlyRestartStt(
                speechStarted = false,
                remainingMs = 10_000L,
                silentRestarts = 2
            )
        )
        assertFalse(
            AndroidSttEngine.shouldSilentlyRestartStt(
                speechStarted = false,
                remainingMs = 10_000L,
                silentRestarts = 3
            )
        )
    }

    @Test
    fun buildTtsLocaleFallbackChainForArabicJordanBuildsOrderedDeduplicatedChain() {
        val chain = AndroidTtsEngine.buildTtsLocaleFallbackChain(Locale.forLanguageTag("ar-JO"))
        val tags = chain.map { it.toLanguageTag() }

        assertEquals(
            listOf("ar-JO", "ar", "ar-SA", "ar-EG", "ar-AE", "ar-XA"),
            tags
        )
        assertEquals(tags.distinct(), tags)
    }

    @Test
    fun buildTtsLocaleFallbackChainForGenericArabicAppendsDialectsWithoutDuplicates() {
        val chain = AndroidTtsEngine.buildTtsLocaleFallbackChain(Locale.forLanguageTag("ar"))
        val tags = chain.map { it.toLanguageTag() }

        assertEquals(
            listOf("ar", "ar-SA", "ar-EG", "ar-AE", "ar-XA"),
            tags
        )
        assertEquals(tags.distinct(), tags)

        // Also verify dialect already in fallback list is not duplicated.
        val saChainTags = AndroidTtsEngine
            .buildTtsLocaleFallbackChain(Locale.forLanguageTag("ar-SA"))
            .map { it.toLanguageTag() }
        assertEquals(
            listOf("ar-SA", "ar", "ar-EG", "ar-AE", "ar-XA"),
            saChainTags
        )
        assertEquals(saChainTags.distinct(), saChainTags)
    }

    @Test
    fun buildTtsLocaleFallbackChainForEnUsAddsGenericEnglishAndUkWithoutDuplicates() {
        val chain = AndroidTtsEngine.buildTtsLocaleFallbackChain(Locale.US)
        val tags = chain.map { it.toLanguageTag() }

        assertEquals(
            listOf("en-US", "en", "en-GB"),
            tags
        )
        assertEquals(tags.distinct(), tags)
    }
}
