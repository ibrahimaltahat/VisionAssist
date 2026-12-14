package com.visionassist.ai.core

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class InMemoryFaultBufferTest {

    @Test
    fun evictsOldestEntriesOnce50ItemCapacityIsExceeded() {
        val buffer = InMemoryFaultBuffer()
        assertEquals(50, buffer.maxCapacity)
        assertEquals(0, buffer.size)
        assertNull(buffer.latest())

        for (i in 0 until 65) {
            buffer.record(
                FaultEvent(
                    timestampMs = 1_000L + i,
                    source = FaultSource.YOLO_INFERENCE,
                    severity = FaultSeverity.WARNING,
                    message = "fault-$i"
                )
            )
        }

        assertEquals(50, buffer.size)
        val snapshot = buffer.snapshot()
        assertEquals(50, snapshot.size)
        assertEquals("fault-15", snapshot.first().message)
        assertEquals("fault-64", snapshot.last().message)
        assertEquals("fault-64", buffer.latest()?.message)
    }

    @Test
    fun remainsThreadSafeUnderConcurrentWrites() {
        val buffer = InMemoryFaultBuffer(maxCapacity = 50)
        val threadCount = 8
        val writesPerThread = 25
        val executor = Executors.newFixedThreadPool(threadCount)
        val latch = CountDownLatch(threadCount)

        for (t in 0 until threadCount) {
            executor.submit {
                try {
                    for (i in 0 until writesPerThread) {
                        buffer.record(
                            FaultEvent(
                                timestampMs = (t * 100 + i).toLong(),
                                source = FaultSource.CAMERA,
                                severity = FaultSeverity.ERROR,
                                message = "t$t-$i"
                            )
                        )
                    }
                } finally {
                    latch.countDown()
                }
            }
        }

        latch.await(5, TimeUnit.SECONDS)
        executor.shutdownNow()

        assertEquals(50, buffer.size)
        assertEquals(50, buffer.snapshot().size)
    }

    @Test
    fun clearRemovesAllBufferedEvents() {
        val buffer = InMemoryFaultBuffer()
        buffer.record(
            FaultEvent(
                timestampMs = 100L,
                source = FaultSource.YOLO_MODEL,
                severity = FaultSeverity.ERROR,
                message = "model load failed"
            )
        )
        assertEquals(1, buffer.size)

        buffer.clear()
        assertEquals(0, buffer.size)
        assertNull(buffer.latest())
    }
}
