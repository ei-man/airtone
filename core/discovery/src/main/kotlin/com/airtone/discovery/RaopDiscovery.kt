package com.airtone.discovery

import com.airtone.model.Receiver
import kotlinx.coroutines.flow.Flow

/** Continuous discovery of AirPlay 1 / RAOP receivers on the local network. */
interface RaopDiscovery {

    /**
     * The currently visible receivers, re-emitted whenever one appears,
     * disappears, or changes its advertised capabilities.
     *
     * Discovery is active only while this flow is collected, so nothing scans
     * in the background when no screen or session needs it.
     */
    val receivers: Flow<List<Receiver>>

    companion object {
        const val SERVICE_TYPE = "_raop._tcp"
    }
}
