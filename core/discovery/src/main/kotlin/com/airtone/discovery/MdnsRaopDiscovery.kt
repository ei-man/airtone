package com.airtone.discovery

import com.airtone.model.Receiver
import com.airtone.model.TxtRecordParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * AirPlay discovery by periodic mDNS lookup, for Android older than 14, whose
 * `resolveService` handles one service at a time and misses later changes. A
 * new speaker shows at the next search; [missesBeforeRemoval] silent rounds
 * drop one, as Wi-Fi loses multicast.
 */
class MdnsRaopDiscovery(
    searchIntervalMillis: Long = SEARCH_INTERVAL_MILLIS,
    searchWindowMillis: Long = SEARCH_WINDOW_MILLIS,
    missesBeforeRemoval: Int = MISSES_BEFORE_REMOVAL,
    search: suspend (Long) -> List<MdnsService> = { window ->
        withContext(Dispatchers.IO) { Mdns.search(window, SERVICE_TYPE) }
    },
    log: (String) -> Unit = {},
) : ReceiverDiscovery by PollingDiscovery(
    searchIntervalMillis = searchIntervalMillis,
    missesBeforeRemoval = missesBeforeRemoval,
    log = log,
    poll = { known ->
        search(searchWindowMillis).map { service ->
            receiverFrom(service).also { receiver ->
                if (receiver.id !in known) log("found ${receiver.id} at ${receiver.host}:${receiver.port}")
            }
        }
    },
) {

    companion object {
        /** The same id and name as `NsdRaopDiscovery`, so settings follow a speaker across both. */
        fun receiverFrom(service: MdnsService) = Receiver(
            id = service.instance,
            name = Receiver.displayNameFrom(service.instance),
            host = service.host,
            port = service.port,
            capabilities = TxtRecordParser.parse(service.txt),
        )

        const val SERVICE_TYPE = ReceiverDiscovery.RAOP_SERVICE_TYPE + ".local"

        const val SEARCH_INTERVAL_MILLIS = 10_000L

        /** Follow-up questions need a second round trip within it. */
        const val SEARCH_WINDOW_MILLIS = 2_500L

        const val MISSES_BEFORE_REMOVAL = 3
    }
}
