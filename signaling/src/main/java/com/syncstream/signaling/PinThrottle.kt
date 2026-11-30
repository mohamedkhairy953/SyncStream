package com.syncstream.signaling

import java.util.concurrent.ConcurrentHashMap

/**
 * Per-remote-address PIN failure limiter for the signaling server's Hello gate. After
 * [maxFailures] consecutive wrong PINs from one address, that address is locked out for
 * [lockoutMs]; a success clears its counter. Pure JVM (no Android deps) with an injectable
 * clock so the lockout window is unit-testable.
 */
class PinThrottle(
    private val now: () -> Long = { System.currentTimeMillis() },
    private val maxFailures: Int = 5,
    private val lockoutMs: Long = 30_000L,
) {

    private class Entry(
        @Volatile var failures: Int = 0,
        @Volatile var lockedUntil: Long = 0L,
    )

    private val entries = ConcurrentHashMap<String, Entry>()

    /** True while [key] is inside a lockout window; the window is not restarted by queries. */
    fun isLocked(key: String): Boolean {
        val entry = entries[key] ?: return false
        val until = entry.lockedUntil
        if (until == 0L || now() < until) return until != 0L
        // Window expired: reset so the address gets a fresh consecutive-failure budget.
        entry.lockedUntil = 0L
        entry.failures = 0
        return false
    }

    fun recordFailure(key: String) {
        val entry = entries.computeIfAbsent(key) { Entry() }
        if (entry.lockedUntil != 0L) return
        entry.failures += 1
        if (entry.failures >= maxFailures) {
            entry.lockedUntil = now() + lockoutMs
        }
    }

    fun recordSuccess(key: String) {
        entries.remove(key)
    }
}
