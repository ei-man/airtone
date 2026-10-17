package com.airtone.discovery

/**
 * Decides when an unresponsive receiver leaves the list (mDNS caches one that
 * lost power for its TTL). A few consecutive failures, so a lost packet doesn't
 * make it flap. Not thread-safe.
 */
class LivenessTracker(
    private val failuresBeforeRemoval: Int = DEFAULT_FAILURES_BEFORE_REMOVAL,
) {
    init {
        require(failuresBeforeRemoval >= 1) { "failuresBeforeRemoval must be at least 1" }
    }

    private val failures = HashMap<String, Int>()

    /** Records one probe result; true when [id] should be removed. */
    fun record(id: String, reachable: Boolean): Boolean {
        if (reachable) {
            failures.remove(id)
            return false
        }
        val count = (failures[id] ?: 0) + 1
        failures[id] = count
        return count >= failuresBeforeRemoval
    }

    /** Clears [id]'s failures, on a fresh advertisement or removal. */
    fun forget(id: String) {
        failures.remove(id)
    }

    /** Current consecutive failure count, for diagnostics. */
    fun failureCount(id: String): Int = failures[id] ?: 0

    companion object {
        const val DEFAULT_FAILURES_BEFORE_REMOVAL = 2
    }
}
