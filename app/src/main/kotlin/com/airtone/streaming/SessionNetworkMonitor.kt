package com.airtone.streaming

import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Handler
import android.util.Log
import com.airtone.log.LogCategory
import com.airtone.log.ProtocolLog

internal class SessionNetworkMonitor(
    private val connectivity: ConnectivityManager,
    private val main: Handler,
    private val speakers: SpeakerGroup,
    private val protocolLog: ProtocolLog,
) : AutoCloseable {
    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    /**
     * Watches the Wi-Fi. Losing it or a changed local address counts as a
     * link failure: neither reliably causes a send error (UDP keeps
     * "sending" from a stale address, and with mobile data packets leave
     * over cellular), so otherwise only the two-minute silence would notice.
     */
    fun start() {
        val addressesByNetwork = LinkedHashMap<Network, Set<String>>()
        var lastAddresses: Set<String>? = null
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                protocolLog.log(LogCategory.NET, "network available")
                speakers.networkAvailable()
            }

            override fun onLost(network: Network) {
                addressesByNetwork.remove(network)
                if (addressesByNetwork.isEmpty()) {
                    protocolLog.log(LogCategory.NET, "network lost")
                    speakers.networkLost("Wi-Fi network lost")
                }
            }

            /**
             * IPv4 only: IPv6 privacy addresses rotate several times a day,
             * and each would tear down a healthy session. A speaker reached
             * over IPv6 still has the keep-alive as a backstop.
             */
            override fun onLinkPropertiesChanged(network: Network, properties: LinkProperties) {
                val current = properties.linkAddresses
                    .mapNotNull { (it.address as? java.net.Inet4Address)?.hostAddress }
                    .toSet()
                if (current.isEmpty()) {
                    addressesByNetwork.remove(network)
                    return
                }
                addressesByNetwork[network] = current
                val union = addressesByNetwork.values.flatten().toSet()
                val previous = lastAddresses
                lastAddresses = union
                if (previous != null && previous != union) {
                    protocolLog.log(LogCategory.NET, "local IPv4 address changed $previous -> $union")
                    speakers.networkLost("local address changed")
                }
            }
        }
        runCatching {
            // Wi-Fi transport, not INTERNET: a speaker on an isolated LAN is reachable.
            connectivity.registerNetworkCallback(
                NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build(),
                callback,
                main,
            )
            networkCallback = callback
        }.onFailure { Log.w("AirTone/service", "could not watch the network", it) }
    }

    override fun close() {
        networkCallback?.let { callback ->
            runCatching { connectivity.unregisterNetworkCallback(callback) }
        }
        networkCallback = null
    }
}
