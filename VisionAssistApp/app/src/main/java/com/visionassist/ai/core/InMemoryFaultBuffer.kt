package com.visionassist.ai.core

/**
 * Thread-safe volatile circular buffer for internal fault events (TECH_SPEC Item 14, NFR-05).
 * Strictly in-memory: zero disk writes, zero SQLite/Room persistence, purged on process exit.
 */
class InMemoryFaultBuffer(
    val maxCapacity: Int = DEFAULT_CAPACITY
) {
    init {
        require(maxCapacity > 0) { "maxCapacity must be positive, was $maxCapacity" }
    }

    private val lock = Any()
    private val buffer = ArrayDeque<FaultEvent>(maxCapacity)

    val size: Int
        get() = synchronized(lock) { buffer.size }

    fun record(event: FaultEvent) {
        synchronized(lock) {
            if (buffer.size >= maxCapacity) {
                buffer.removeFirst()
            }
            buffer.addLast(event)
        }
    }

    fun snapshot(): List<FaultEvent> = synchronized(lock) {
        buffer.toList()
    }

    fun latest(): FaultEvent? = synchronized(lock) {
        buffer.lastOrNull()
    }

    fun clear() {
        synchronized(lock) {
            buffer.clear()
        }
    }

    companion object {
        const val DEFAULT_CAPACITY: Int = 50
    }
}
