package com.airtone.discovery

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * This is what actually retires a receiver that vanished without sending mDNS
 * goodbye packets, so the thresholds matter: too eager and receivers flap on a
 * momentary Wi-Fi stall, too lax and a dead speaker lingers.
 */
class LivenessTrackerTest {

    @Test
    fun doesNotRemoveOnASingleFailure() {
        val tracker = LivenessTracker(failuresBeforeRemoval = 2)
        assertFalse(tracker.record("a", reachable = false))
    }

    @Test
    fun removesAfterConsecutiveFailuresReachThreshold() {
        val tracker = LivenessTracker(failuresBeforeRemoval = 2)
        assertFalse(tracker.record("a", reachable = false))
        assertTrue(tracker.record("a", reachable = false))
    }

    /** A single successful probe must fully clear the history, not decrement it. */
    @Test
    fun oneSuccessResetsTheFailureRun() {
        val tracker = LivenessTracker(failuresBeforeRemoval = 3)
        tracker.record("a", reachable = false)
        tracker.record("a", reachable = false)
        assertEquals(2, tracker.failureCount("a"))

        tracker.record("a", reachable = true)
        assertEquals(0, tracker.failureCount("a"))

        // Needs a full new run of three, not one more.
        assertFalse(tracker.record("a", reachable = false))
        assertFalse(tracker.record("a", reachable = false))
        assertTrue(tracker.record("a", reachable = false))
    }

    @Test
    fun tracksReceiversIndependently() {
        val tracker = LivenessTracker(failuresBeforeRemoval = 2)
        tracker.record("a", reachable = false)
        tracker.record("b", reachable = true)

        assertEquals(1, tracker.failureCount("a"))
        assertEquals(0, tracker.failureCount("b"))
        assertFalse(tracker.record("b", reachable = false))
        assertTrue(tracker.record("a", reachable = false))
    }

    /** Re-advertisement is independent proof of life and clears the run. */
    @Test
    fun forgetClearsAccumulatedFailures() {
        val tracker = LivenessTracker(failuresBeforeRemoval = 2)
        tracker.record("a", reachable = false)
        tracker.forget("a")
        assertEquals(0, tracker.failureCount("a"))
        assertFalse(tracker.record("a", reachable = false))
    }

    @Test
    fun thresholdOfOneRemovesImmediately() {
        val tracker = LivenessTracker(failuresBeforeRemoval = 1)
        assertTrue(tracker.record("a", reachable = false))
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsThresholdBelowOne() {
        LivenessTracker(failuresBeforeRemoval = 0)
    }
}
