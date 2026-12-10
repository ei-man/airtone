package com.airtone.discovery

import com.airtone.model.Receiver
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.shareIn
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Continuous discovery over periodic search rounds. Each round asks [poll] for
 * everything currently answering; [missesBeforeRemoval] silent rounds drop a
 * speaker, as Wi-Fi loses multicast.
 */
internal class PollingDiscovery(
    private val searchIntervalMillis: Long,
    private val missesBeforeRemoval: Int,
    private val log: (String) -> Unit,
    private val poll: suspend (known: Map<String, Receiver>) -> List<Receiver>,
) : ReceiverDiscovery {

    private val sharingScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /** Cuts the wait between rounds short. */
    private val searchNow = Channel<Unit>(Channel.CONFLATED)

    /** Counted up after every round, which is how [refresh] knows one ran. */
    private val rounds = MutableStateFlow(0L)

    override val receivers: Flow<List<Receiver>> = flow {
        val known = LinkedHashMap<String, Receiver>()
        val liveness = LivenessTracker(missesBeforeRemoval)
        emit(emptyList())
        while (true) {
            val found = runCatching { poll(known) }
                .onFailure { log("search failed: ${it.message}") }
                .getOrDefault(emptyList())

            val seen = HashSet<String>()
            for (receiver in found) {
                known[receiver.id] = receiver
                seen += receiver.id
            }

            for (id in known.keys.toList()) {
                if (id in seen) {
                    liveness.forget(id)
                } else if (liveness.record(id, false)) {
                    log("$id missed $missesBeforeRemoval searches, dropping")
                    known.remove(id)
                    liveness.forget(id)
                }
            }
            emit(known.values.sortedBy { it.displayName.lowercase() })
            rounds.value++
            withTimeoutOrNull(searchIntervalMillis) { searchNow.receive() }
        }
    }
        .distinctUntilChanged()
        .shareIn(
            scope = sharingScope,
            started = SharingStarted.WhileSubscribed(stopTimeoutMillis = 5_000),
            replay = 1,
        )

    override suspend fun refresh() {
        val before = rounds.value
        searchNow.trySend(Unit)
        withTimeoutOrNull(ReceiverDiscovery.REFRESH_TIMEOUT_MILLIS) {
            rounds.first { it != before }
        }
    }
}
