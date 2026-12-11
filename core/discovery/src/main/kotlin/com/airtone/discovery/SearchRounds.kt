package com.airtone.discovery

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

/** A refresh waits for a new round, even if an earlier collector stopped mid-search. */
internal class SearchRounds {
    private val requests = Channel<Unit>(Channel.CONFLATED)
    private val completed = MutableStateFlow(0L)
    @Volatile private var started = 0L

    // Only the single shared discovery loop starts and completes rounds.
    fun start(): Long = ++started

    fun finish(round: Long) {
        completed.value = round
    }

    suspend fun awaitRequest(intervalMillis: Long): Boolean =
        withTimeoutOrNull(intervalMillis) { requests.receive() } != null

    suspend fun refresh() {
        val previous = started
        requests.trySend(Unit)
        withTimeoutOrNull(ReceiverDiscovery.REFRESH_TIMEOUT_MILLIS) {
            completed.first { it > previous }
        }
    }
}
