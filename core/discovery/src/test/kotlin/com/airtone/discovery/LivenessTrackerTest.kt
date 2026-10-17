package com.airtone.discovery

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Too eager and receivers flap on a Wi-Fi stall; too lax and dead ones linger. */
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
        tracker.record("a", reachable = true)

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

        assertFalse(tracker.record("b", reachable = false))
        assertTrue(tracker.record("a", reachable = false))
    }

    /** Re-advertisement is independent proof of life and clears the run. */
    @Test
    fun forgetClearsAccumulatedFailures() {
        val tracker = LivenessTracker(failuresBeforeRemoval = 2)
        tracker.record("a", reachable = false)
        tracker.forget("a")
        assertFalse(tracker.record("a", reachable = false))
    }
}
