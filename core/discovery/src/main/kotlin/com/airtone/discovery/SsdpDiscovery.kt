package com.airtone.discovery

import com.airtone.dlna.DeviceDescription
import com.airtone.dlna.RendererDescription
import com.airtone.dlna.Ssdp
import com.airtone.dlna.SsdpReply
import com.airtone.model.Capabilities
import com.airtone.model.Protocol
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
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL

/**
 * Discovery of UPnP MediaRenderers by periodic SSDP search.
 *
 * Each round is one M-SEARCH and a short wait for unicast replies, which
 * needs no multicast lock and leaves the radio alone between rounds. A
 * renderer's description is fetched once per location and kept until it stops
 * answering; [missesBeforeRemoval] consecutive silent rounds drop it, since
 * a reply to a search is a single multicast round trip and Wi-Fi loses those.
 */
class SsdpDiscovery(
    private val searchIntervalMillis: Long = SEARCH_INTERVAL_MILLIS,
    private val searchWindowMillis: Long = SEARCH_WINDOW_MILLIS,
    private val missesBeforeRemoval: Int = MISSES_BEFORE_REMOVAL,
    private val search: suspend (Long) -> List<SsdpReply> = { window ->
        withContext(Dispatchers.IO) { Ssdp.search(window) }
    },
    private val log: (String) -> Unit = {},
    private val describe: suspend (String) -> RendererDescription? = { location ->
        withContext(Dispatchers.IO) { fetchDescription(location, log) }
    },
) : ReceiverDiscovery {

    private val sharingScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /**
     * Cuts the wait between rounds short. Conflated because two pulls in a row
     * still only mean "search now".
     */
    private val searchNow = Channel<Unit>(Channel.CONFLATED)

    /** Counted up after every round, which is how [refresh] knows one ran. */
    private val rounds = MutableStateFlow(0L)

    override val receivers: Flow<List<Receiver>> = flow {
        val known = LinkedHashMap<String, Receiver>()
        val liveness = LivenessTracker(missesBeforeRemoval)
        emit(emptyList())
        while (true) {
            val replies = runCatching { search(searchWindowMillis) }
                .onFailure { log("search failed: ${it.message}") }
                .getOrDefault(emptyList())

            val seen = HashSet<String>()
            for (reply in replies) {
                val host = runCatching { URI(reply.location).host }.getOrNull() ?: continue
                val cached = known.values.firstOrNull { it.dlna?.descriptionUrl == reply.location }
                val receiver = cached?.copy(lastSeenAtMillis = System.currentTimeMillis())
                    ?: describe(reply.location)?.let { description ->
                        log("found ${description.displayName} at ${reply.location}")
                        Receiver(
                            id = description.endpoint.udn,
                            displayName = description.displayName,
                            host = host,
                            port = 0,
                            capabilities = Capabilities(),
                            lastSeenAtMillis = System.currentTimeMillis(),
                            dlna = description.endpoint,
                            preferredProtocol = Protocol.DLNA,
                        )
                    }
                    ?: continue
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

    companion object {
        const val SEARCH_INTERVAL_MILLIS = 10_000L

        /** Longer than the MX the search asks for, plus a margin for a slow answer. */
        const val SEARCH_WINDOW_MILLIS = 2_500L

        const val MISSES_BEFORE_REMOVAL = 3

        const val DESCRIPTION_TIMEOUT_MILLIS = 5_000

        fun fetchDescription(location: String, log: (String) -> Unit = {}): RendererDescription? {
            val connection = URL(location).openConnection() as HttpURLConnection
            return try {
                connection.connectTimeout = DESCRIPTION_TIMEOUT_MILLIS
                connection.readTimeout = DESCRIPTION_TIMEOUT_MILLIS
                if (connection.responseCode != 200) {
                    log("description at $location answered ${connection.responseCode}")
                    return null
                }
                val xml = connection.inputStream.use { it.readBytes().toString(Charsets.UTF_8) }
                DeviceDescription.parseRenderer(xml, location)
            } catch (e: IOException) {
                // Once the only symptom of cleartext HTTP being blocked, which
                // hid every renderer; see network_security_config.xml.
                log("description at $location failed: ${e.message}")
                null
            } finally {
                connection.disconnect()
            }
        }
    }
}
