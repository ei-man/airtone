package com.airtone.discovery

/**
 * Decides when an unresponsive receiver should be dropped from the list.
 *
 * mDNS cannot do this on its own: a receiver that loses power never sends
 * goodbye packets, so its records linger in the resolver cache until their TTL
 * expires, which for a typical RAOP PTR record is 75 minutes. Requiring a few
 * consecutive failures absorbs a single lost packet or a brief Wi-Fi stall, so
 * receivers do not flap in and out of the list.
 *
 * Not thread-safe; callers confine it to their state thread.
 */
class LivenessTracker(
    private val failuresBeforeRemoval: Int = DEFAULT_FAILURES_BEFORE_REMOVAL,
) {
    init {
        require(failuresBeforeRemoval >= 1) { "failuresBeforeRemoval must be at least 1" }
    }

    private val failures = HashMap<String, Int>()

    /**
     * Records one probe result for [id]. Returns true when the receiver has
     * now failed enough consecutive probes to be removed.
     */
    fun record(id: String, reachable: Boolean): Boolean {
        if (reachable) {
            failures.remove(id)
            return false
        }
        val count = (failures[id] ?: 0) + 1
        failures[id] = count
        return count >= failuresBeforeRemoval
    }

    /**
     * Clears any accumulated failures for [id]. Called when the receiver
     * re-advertises itself, which is independent proof of life, and when it is
     * removed for any reason.
     */
    fun forget(id: String) {
        failures.remove(id)
    }

    /** Current consecutive failure count, for diagnostics. */
    fun failureCount(id: String): Int = failures[id] ?: 0

    companion object {
        const val DEFAULT_FAILURES_BEFORE_REMOVAL = 2
    }
}
