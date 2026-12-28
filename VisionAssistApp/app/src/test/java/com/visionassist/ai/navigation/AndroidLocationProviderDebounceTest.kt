package com.visionassist.ai.navigation

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

@OptIn(ExperimentalCoroutinesApi::class)
class AndroidLocationProviderDebounceTest {

    @Test
    fun transientUnavailableFollowedByAvailableWithin12SecondsEmitsZeroOutages() = runTest {
        var outageCount = 0
        val debouncer = LocationAvailabilityDebouncer(
            scope = this,
            sustainedUnavailableMs = LocationAvailabilityDebouncer.SUSTAINED_UNAVAILABLE_MS
        ) {
            outageCount++
        }

        debouncer.onLocationAvailability(isAvailable = false, isSystemLocationEnabled = true)
        advanceTimeBy(5_000L)
        runCurrent()
        assertEquals(0, outageCount)

        debouncer.onLocationAvailability(isAvailable = true, isSystemLocationEnabled = true)
        advanceTimeBy(20_000L)
        runCurrent()
        assertEquals(0, outageCount)
    }

    @Test
    fun transientUnavailableFollowedByFixReceivedWithin12SecondsCancelsTimerAndEmitsZeroOutages() =
        runTest {
            var outageCount = 0
            val debouncer = LocationAvailabilityDebouncer(
                scope = this,
                sustainedUnavailableMs = LocationAvailabilityDebouncer.SUSTAINED_UNAVAILABLE_MS
            ) {
                outageCount++
            }

            debouncer.onLocationAvailability(isAvailable = false, isSystemLocationEnabled = true)
            advanceTimeBy(11_000L)
            runCurrent()
            assertEquals(0, outageCount)

            debouncer.onFixReceived()
            advanceTimeBy(20_000L)
            runCurrent()
            assertEquals(0, outageCount)
        }

    @Test
    fun repeatedUnavailableFlickersWhileFixesArriveEvery2SecondsEmitZeroOutages() = runTest {
        var outageCount = 0
        val debouncer = LocationAvailabilityDebouncer(
            scope = this,
            sustainedUnavailableMs = LocationAvailabilityDebouncer.SUSTAINED_UNAVAILABLE_MS
        ) {
            outageCount++
        }

        // Simulate 20 cycles (40 seconds total, > 3x the 12s window) of transient flickers + 2s fixes.
        repeat(20) {
            debouncer.onLocationAvailability(isAvailable = false, isSystemLocationEnabled = true)
            advanceTimeBy(1_000L)
            runCurrent()
            debouncer.onFixReceived()
            advanceTimeBy(1_000L)
            runCurrent()
        }

        advanceTimeBy(20_000L)
        runCurrent()
        assertEquals(0, outageCount)
    }

    @Test
    fun sustainedUnavailableForFull12SecondsWithZeroFixesEmitsSingleOutageWithoutSpammingDuplicates() =
        runTest {
            var outageCount = 0
            val debouncer = LocationAvailabilityDebouncer(
                scope = this,
                sustainedUnavailableMs = LocationAvailabilityDebouncer.SUSTAINED_UNAVAILABLE_MS
            ) {
                outageCount++
            }

            debouncer.onLocationAvailability(isAvailable = false, isSystemLocationEnabled = true)

            // Repeated false callback mid-window must not reset the 12,000 ms deadline.
            advanceTimeBy(5_000L)
            runCurrent()
            debouncer.onLocationAvailability(isAvailable = false, isSystemLocationEnabled = true)

            advanceTimeBy(6_999L)
            runCurrent()
            assertEquals(0, outageCount, "Outage must not emit before full 12,000 ms elapsed")

            advanceTimeBy(1L)
            runCurrent()
            assertEquals(1, outageCount, "Outage must emit at 12,000 ms")

            // Further unavailable callbacks and elapsed time must not emit duplicates until recovered.
            debouncer.onLocationAvailability(isAvailable = false, isSystemLocationEnabled = true)
            advanceTimeBy(30_000L)
            runCurrent()
            assertEquals(1, outageCount)
        }

    @Test
    fun systemLocationDisabledEmitsSingleOutageImmediatelyWithoutWaiting12Seconds() = runTest {
        var outageCount = 0
        val debouncer = LocationAvailabilityDebouncer(
            scope = this,
            sustainedUnavailableMs = LocationAvailabilityDebouncer.SUSTAINED_UNAVAILABLE_MS
        ) {
            outageCount++
        }

        debouncer.onLocationAvailability(isAvailable = false, isSystemLocationEnabled = false)
        assertEquals(1, outageCount)

        // Repeated disabled callbacks in the same outage episode do not duplicate.
        debouncer.onLocationAvailability(isAvailable = false, isSystemLocationEnabled = false)
        advanceTimeBy(20_000L)
        runCurrent()
        assertEquals(1, outageCount)
    }

    @Test
    fun systemLocationDisabledCancelsPendingTimerAndEmitsOnceImmediately() = runTest {
        var outageCount = 0
        val debouncer = LocationAvailabilityDebouncer(
            scope = this,
            sustainedUnavailableMs = LocationAvailabilityDebouncer.SUSTAINED_UNAVAILABLE_MS
        ) {
            outageCount++
        }

        // Start pending 12s timer while location is still enabled.
        debouncer.onLocationAvailability(isAvailable = false, isSystemLocationEnabled = true)
        advanceTimeBy(4_000L)
        runCurrent()
        assertEquals(0, outageCount)

        // User turns off OS Location toggle -> emits immediately and cancels pending timer.
        debouncer.onLocationAvailability(isAvailable = false, isSystemLocationEnabled = false)
        assertEquals(1, outageCount)

        advanceTimeBy(20_000L)
        runCurrent()
        assertEquals(1, outageCount)
    }

    @Test
    fun afterRecoveryByFixOrAvailabilityLaterReal12SecondOutageTriggersAgainCleanly() = runTest {
        var outageCount = 0
        val debouncer = LocationAvailabilityDebouncer(
            scope = this,
            sustainedUnavailableMs = LocationAvailabilityDebouncer.SUSTAINED_UNAVAILABLE_MS
        ) {
            outageCount++
        }

        // Episode 1: sustained 12s outage -> count = 1.
        debouncer.onLocationAvailability(isAvailable = false, isSystemLocationEnabled = true)
        advanceTimeBy(12_000L)
        runCurrent()
        assertEquals(1, outageCount)

        // Recover via real GPS fix -> Episode 2 can trigger again after full 12s.
        debouncer.onFixReceived()
        debouncer.onLocationAvailability(isAvailable = false, isSystemLocationEnabled = true)
        advanceTimeBy(11_999L)
        runCurrent()
        assertEquals(1, outageCount)

        advanceTimeBy(1L)
        runCurrent()
        assertEquals(2, outageCount)

        // Recover via isAvailable = true -> Episode 3 can trigger again after full 12s.
        debouncer.onLocationAvailability(isAvailable = true, isSystemLocationEnabled = true)
        debouncer.onLocationAvailability(isAvailable = false, isSystemLocationEnabled = true)
        advanceTimeBy(12_000L)
        runCurrent()
        assertEquals(3, outageCount)
    }

    @Test
    fun cancelStopsPendingUnavailableTimerCleanly() = runTest {
        var outageCount = 0
        val debouncer = LocationAvailabilityDebouncer(
            scope = this,
            sustainedUnavailableMs = LocationAvailabilityDebouncer.SUSTAINED_UNAVAILABLE_MS
        ) {
            outageCount++
        }

        debouncer.onLocationAvailability(isAvailable = false, isSystemLocationEnabled = true)
        advanceTimeBy(6_000L)
        runCurrent()

        debouncer.cancel()
        advanceTimeBy(20_000L)
        runCurrent()
        assertEquals(0, outageCount)
    }
}
