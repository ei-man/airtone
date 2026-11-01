package com.airtone.discovery

import com.airtone.model.Receiver
import com.airtone.model.TxtRecordParser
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
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * AirPlay discovery by periodic mDNS lookup, for Android older than 14, whose
 * `resolveService` handles one service at a time and misses later changes. A
 * new speaker shows at the next search; [missesBeforeRemoval] silent rounds
 * drop one, as Wi-Fi loses multicast.
 */
class MdnsRaopDiscovery(
    private val searchIntervalMillis: Long = SEARCH_INTERVAL_MILLIS,
    private val searchWindowMillis: Long = SEARCH_WINDOW_MILLIS,
    private val missesBeforeRemoval: Int = MISSES_BEFORE_REMOVAL,
    private val search: suspend (Long) -> List<MdnsService> = { window ->
        withContext(Dispatchers.IO) { Mdns.search(window, SERVICE_TYPE) }
    },
    private val log: (String) -> Unit = {},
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
            val services = runCatching { search(searchWindowMillis) }
                .onFailure { log("search failed: ${it.message}") }
                .getOrDefault(emptyList())

            val seen = HashSet<String>()
            for (service in services) {
                val receiver = receiverFrom(service)
                if (receiver.id !in known) log("found ${receiver.id} at ${receiver.host}:${receiver.port}")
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
        .distinctUntilChanged { old, new -> old.map(::comparable) == new.map(::comparable) }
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

    /** The timestamp changes every round; that alone isn't news. */
    private fun comparable(receiver: Receiver) = receiver.copy(lastSeenAtMillis = 0)

    companion object {
        /** The same id and name as `NsdRaopDiscovery`, so settings follow a speaker across both. */
        fun receiverFrom(service: MdnsService) = Receiver(
            id = service.instance,
            name = Receiver.displayNameFrom(service.instance),
            host = service.host,
            port = service.port,
            capabilities = TxtRecordParser.parse(service.txt),
            lastSeenAtMillis = System.currentTimeMillis(),
        )

        const val SERVICE_TYPE = ReceiverDiscovery.RAOP_SERVICE_TYPE + ".local"

        const val SEARCH_INTERVAL_MILLIS = 10_000L

        /** Follow-up questions need a second round trip within it. */
        const val SEARCH_WINDOW_MILLIS = 2_500L

        const val MISSES_BEFORE_REMOVAL = 3
    }
}
