package com.airtone.discovery

import com.airtone.dlna.DeviceDescription
import com.airtone.dlna.RendererDescription
import com.airtone.dlna.Ssdp
import com.airtone.dlna.SsdpReply
import com.airtone.dlna.readAtMost
import com.airtone.model.Capabilities
import com.airtone.model.Protocol
import com.airtone.model.Receiver
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.util.Collections

/**
 * Discovery of UPnP MediaRenderers by periodic SSDP search: no multicast lock.
 * Descriptions are fetched once per location; [missesBeforeRemoval] silent
 * rounds drop a renderer, as Wi-Fi loses multicast.
 */
class SsdpDiscovery(
    searchIntervalMillis: Long = SEARCH_INTERVAL_MILLIS,
    searchWindowMillis: Long = SEARCH_WINDOW_MILLIS,
    missesBeforeRemoval: Int = MISSES_BEFORE_REMOVAL,
    search: suspend (Long) -> List<SsdpReply> = { window ->
        withContext(Dispatchers.IO) { Ssdp.search(window) }
    },
    log: (String) -> Unit = {},
    describe: suspend (String) -> RendererDescription? = { location ->
        withContext(Dispatchers.IO) { fetchDescription(location, log) }
    },
) : ReceiverDiscovery by PollingDiscovery(
    searchIntervalMillis = searchIntervalMillis,
    missesBeforeRemoval = missesBeforeRemoval,
    log = log,
    poll = { known ->
        val replies = search(searchWindowMillis).distinctBy { it.location }
        coroutineScope {
            replies.map { reply ->
                async {
                    val host = runCatching { URI(reply.location).host }
                        .getOrNull()
                        ?.removePrefix("[")
                        ?.removeSuffix("]")
                        ?: return@async null
                    val cached = known.values.firstOrNull { it.dlna?.descriptionUrl == reply.location }
                    if (cached != null) return@async cached
                    describe(reply.location)?.let { description ->
                        log("found ${description.displayName} at ${reply.location}")
                        Receiver(
                            id = description.endpoint.udn,
                            name = description.displayName,
                            host = host,
                            port = 0,
                            capabilities = Capabilities(),
                            dlna = description.endpoint,
                            preferredProtocol = Protocol.DLNA,
                        )
                    }
                }
            }.awaitAll().filterNotNull()
        }
    },
) {

    companion object {
        const val SEARCH_INTERVAL_MILLIS = 10_000L

        /** Longer than the MX the search asks for, plus a margin for a slow answer. */
        const val SEARCH_WINDOW_MILLIS = 2_500L

        const val MISSES_BEFORE_REMOVAL = 3

        const val DESCRIPTION_TIMEOUT_MILLIS = 5_000

        private const val MAX_DESCRIPTION_BYTES = 512 * 1024
        private const val NON_RENDERER_CACHE_LIMIT = 128
        private val nonRenderers: MutableSet<String> = Collections.synchronizedSet(
            object : LinkedHashMap<String, Boolean>(16, 0.75f, true) {
                override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Boolean>?): Boolean =
                    size > NON_RENDERER_CACHE_LIMIT
            }.let(Collections::newSetFromMap),
        )

        fun fetchDescription(location: String, log: (String) -> Unit = {}): RendererDescription? {
            if (location in nonRenderers) return null
            val url = runCatching { URL(location) }.getOrNull() ?: return null
            if (url.protocol !in setOf("http", "https")) return null
            val connection = runCatching { url.openConnection() as? HttpURLConnection }.getOrNull() ?: return null
            return try {
                connection.connectTimeout = DESCRIPTION_TIMEOUT_MILLIS
                connection.readTimeout = DESCRIPTION_TIMEOUT_MILLIS
                if (connection.responseCode != 200) {
                    log("description at $location answered ${connection.responseCode}")
                    return null
                }
                val bytes = connection.inputStream.use { it.readAtMost(MAX_DESCRIPTION_BYTES) }
                val xml = bytes.toString(Charsets.UTF_8)
                val doc = DeviceDescription.parseXmlDocument(xml) ?: return null
                val renderer = DeviceDescription.parseRendererDocument(doc, location)
                // Cache valid UPnP descriptions that contain no MediaRenderer (e.g. routers)
                // so we don't re-fetch them on every 10 s poll cycle.
                if (renderer == null) nonRenderers += location
                renderer
            } catch (e: IOException) {
                // Also where blocked cleartext HTTP lands, which would hide
                // every renderer; see network_security_config.xml.
                log("description at $location failed: ${e.message}")
                null
            } finally {
                connection.disconnect()
            }
        }
    }
}
