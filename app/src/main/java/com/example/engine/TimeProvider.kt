package com.example.engine

import android.os.SystemClock

/**
 * Abstraction over monotonic and wall clocks so timer calculations and recovery logic
 * remain deterministic and testable without relying on real-time delays.
 */
interface TimeProvider {
    fun elapsedRealtimeMs(): Long
    fun currentTimeEpochMs(): Long
}

class SystemTimeProvider : TimeProvider {
    override fun elapsedRealtimeMs(): Long = SystemClock.elapsedRealtime()
    override fun currentTimeEpochMs(): Long = System.currentTimeMillis()
}
