package com.airtone.discovery

import com.airtone.dlna.DeviceDescription
import com.airtone.dlna.RendererDescription
import com.airtone.dlna.Ssdp
import com.airtone.dlna.SsdpReply
import com.airtone.model.Capabilities
import com.airtone.model.Protocol
import com.airtone.model.Receiver
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL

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
        search(searchWindowMillis).distinctBy { it.location }.mapNotNull { reply ->
            val host = runCatching { URI(reply.location).host }.getOrNull() ?: return@mapNotNull null
            known.values.firstOrNull { it.dlna?.descriptionUrl == reply.location }
                ?: describe(reply.location)?.let { description ->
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
    },
) {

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
