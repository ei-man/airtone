package com.airtone.streaming

import com.airtone.discovery.ReceiverDiscovery
import com.airtone.model.Receiver
import com.airtone.model.ReceiverStatus.Stage
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** A background session needs discovery only while a speaker is missing. */
internal class ReconnectDiscovery(
    private val discovery: ReceiverDiscovery,
    private val log: (String) -> Unit,
) {
    suspend fun watch(speakers: SpeakerGroup) {
        speakers.members
            .map { members -> members.any { it.stage is Stage.Reconnecting } }
            .distinctUntilChanged()
            .collectLatest { reconnecting ->
                if (reconnecting) searchUntilCancelled()
            }
    }

    private suspend fun searchUntilCancelled() = coroutineScope {
        launch { discovery.receivers.collect() }
        while (true) {
            discovery.refresh()
            delay(RESCAN_MILLIS)
        }
    }

    /**
     * Looks the receiver up again, since a roam or DHCP renewal can move it.
     * Falls back to the address already known. A listing without the session's
     * protocol is skipped: taking it would quietly reconnect over the other one.
     */
    suspend fun resolve(previous: Receiver): Receiver =
        withTimeoutOrNull(RESOLVE_TIMEOUT_MILLIS) {
            val match: (List<Receiver>) -> Receiver? = { list ->
                list.firstOrNull { it.sameSpeakerAs(previous) && previous.protocol in it.protocols }
            }
            val flow = discovery.receivers
            match(flow.first()) ?: run {
                discovery.refresh()
                flow.mapNotNull(match).first()
            }
        } ?: previous.also { log("re-resolve timed out; reusing ${it.host}") }

    private companion object {
        const val RESOLVE_TIMEOUT_MILLIS = 5_000L
        const val RESCAN_MILLIS = 5_000L
    }
}
