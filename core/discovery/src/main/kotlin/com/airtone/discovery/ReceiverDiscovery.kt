package com.airtone.discovery

import com.airtone.model.Receiver
import kotlinx.coroutines.flow.Flow

/** Continuous discovery of receivers on the local network. */
interface ReceiverDiscovery {

    /** The visible receivers, on every change. Discovery runs only while collected. */
    val receivers: Flow<List<Receiver>>

    /**
     * Rescans for speakers and probes known AirPlay receivers now, returning
     * when done or after [REFRESH_TIMEOUT_MILLIS].
     */
    suspend fun refresh()

    companion object {
        const val RAOP_SERVICE_TYPE = "_raop._tcp"

        /** With nothing collecting, no round will come. */
        const val REFRESH_TIMEOUT_MILLIS = 5_000L
    }
}
