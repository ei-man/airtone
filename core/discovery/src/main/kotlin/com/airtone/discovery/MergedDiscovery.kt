package com.airtone.discovery

import com.airtone.model.Receiver
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch

/**
 * One list from AirPlay and DLNA discovery. A renderer at the same address
 * as an AirPlay receiver is the same speaker and becomes that receiver's
 * second protocol; any other renderer is listed on its own.
 */
class MergedDiscovery(
    private val airplay: ReceiverDiscovery,
    private val dlna: ReceiverDiscovery,
) : ReceiverDiscovery {

    override val receivers: Flow<List<Receiver>> =
        combine(airplay.receivers, dlna.receivers, ::merge).distinctUntilChanged()

    /** Both at once, so the wait is the slower of the two rather than their sum. */
    override suspend fun refresh() {
        coroutineScope {
            launch { airplay.refresh() }
            launch { dlna.refresh() }
        }
    }

    companion object {
        fun merge(airplay: List<Receiver>, renderers: List<Receiver>): List<Receiver> {
            val airplayByHost = airplay.groupBy { it.host }
            val renderersByHost = renderers.groupBy { it.host }
            val claimed = HashSet<String>()
            val merged = airplay.map { receiver ->
                val candidates = renderersByHost[receiver.host].orEmpty().filter { it.id !in claimed }
                // Match by room name first so multi-room bridges on one IP never attach DLNA to the wrong room.
                val renderer = candidates.firstOrNull { it.name.equals(receiver.name, ignoreCase = true) }
                    ?: candidates.singleOrNull()?.takeIf {
                        airplayByHost[receiver.host]?.size == 1 && renderersByHost[receiver.host]?.size == 1
                    }
                    ?: return@map receiver
                claimed += renderer.id
                receiver.copy(dlna = renderer.dlna)
            }
            val alone = renderers.filter { it.id !in claimed }
            return (merged + alone).sortedBy { it.displayName.lowercase() }
        }
    }
}
