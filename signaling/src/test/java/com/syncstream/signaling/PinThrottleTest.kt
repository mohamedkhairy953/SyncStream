package com.syncstream.signaling

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PinThrottleTest {

    private var fakeNow = 0L

    private val throttle = PinThrottle(
        now = { fakeNow },
        maxFailures = 5,
        lockoutMs = 30_000L,
    )

    @Test
    fun `locks only after five consecutive failures`() {
        repeat(4) {
            throttle.recordFailure("1.1.1.1")
            assertFalse(throttle.isLocked("1.1.1.1"))
        }
        throttle.recordFailure("1.1.1.1")
        assertTrue(throttle.isLocked("1.1.1.1"))
    }

    @Test
    fun `lock expires after the window`() {
        repeat(5) { throttle.recordFailure("1.1.1.1") }
        assertTrue(throttle.isLocked("1.1.1.1"))
        fakeNow += 30_000L
        assertFalse(throttle.isLocked("1.1.1.1"))
        // The expired window also resets the failure budget.
        throttle.recordFailure("1.1.1.1")
        assertFalse(throttle.isLocked("1.1.1.1"))
    }

    @Test
    fun `success resets the consecutive counter`() {
        repeat(4) { throttle.recordFailure("1.1.1.1") }
        throttle.recordSuccess("1.1.1.1")
        repeat(4) { throttle.recordFailure("1.1.1.1") }
        assertFalse(throttle.isLocked("1.1.1.1"))
        throttle.recordFailure("1.1.1.1")
        assertTrue(throttle.isLocked("1.1.1.1"))
    }

    @Test
    fun `counters are isolated per address`() {
        repeat(5) { throttle.recordFailure("1.1.1.1") }
        assertTrue(throttle.isLocked("1.1.1.1"))
        assertFalse(throttle.isLocked("2.2.2.2"))
        throttle.recordFailure("2.2.2.2")
        assertFalse(throttle.isLocked("2.2.2.2"))
    }

    @Test
    fun `success after a lock still unlocks immediately`() {
        repeat(5) { throttle.recordFailure("1.1.1.1") }
        throttle.recordSuccess("1.1.1.1")
        assertFalse(throttle.isLocked("1.1.1.1"))
    }
}
