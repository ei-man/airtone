package com.airtone.discovery

import com.airtone.model.Receiver
import kotlinx.coroutines.flow.Flow

/** Continuous discovery of receivers on the local network. */
interface ReceiverDiscovery {

    /**
     * The currently visible receivers, re-emitted whenever one appears,
     * disappears, or changes its advertised capabilities.
     *
     * Discovery is active only while this flow is collected, so nothing scans
     * in the background when no screen or session needs it.
     */
    val receivers: Flow<List<Receiver>>

    /**
     * Scans now instead of at the next interval, returning once that round is
     * over or [REFRESH_TIMEOUT_MILLIS] have passed, whichever is sooner.
     *
     * Only the polled half of discovery moves: the SSDP search and the
     * liveness probe. mDNS cannot be hurried and does not need to be -- it
     * pushes arrivals as they happen, and NsdManager has no "ask again" call.
     */
    suspend fun refresh()

    companion object {
        const val RAOP_SERVICE_TYPE = "_raop._tcp"

        /**
         * A round cannot be waited on indefinitely: with nothing collecting
         * there is no loop running to answer, and a probe of several
         * unreachable receivers outlasts anyone's patience with a spinner.
         */
        const val REFRESH_TIMEOUT_MILLIS = 5_000L
    }
}
