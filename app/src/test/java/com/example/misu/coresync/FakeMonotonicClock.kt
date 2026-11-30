package com.example.misu.coresync

class FakeMonotonicClock(initialNanos: Long = 1_000_000_000L) : MonotonicClock {
    private var currentNanos: Long = initialNanos

    override fun elapsedRealtimeNanos(): Long = currentNanos

    fun advanceByNanos(deltaNanos: Long) {
        require(deltaNanos >= 0L) { "Monotonic clock cannot move backwards" }
        currentNanos += deltaNanos
    }

    fun advanceByMs(deltaMs: Long) {
        advanceByNanos(deltaMs * 1_000_000L)
    }
}
