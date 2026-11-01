package com.airtone.streaming

import android.net.ConnectivityManager
import android.net.IpPrefix
import android.net.NetworkCapabilities
import android.net.RouteInfo
import android.os.Build
import java.net.InetAddress

/**
 * Whether a VPN on this phone carries the traffic to a receiver. One that routes
 * the local subnet tunnels the packets even on that LAN, and the handshake dies
 * at SETUP as if the speaker were off. An app can't route around a VPN that
 * doesn't allow bypass, so we can only say so.
 */
class VpnRoute(private val connectivity: ConnectivityManager) {

    fun carries(host: String): Boolean {
        val address = runCatching { InetAddress.getByName(host) }.getOrNull() ?: return false
        val network = connectivity.activeNetwork ?: return false
        val capabilities = connectivity.getNetworkCapabilities(network) ?: return false
        if (!capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return false
        val routes = connectivity.getLinkProperties(network)?.routes ?: return false
        return carries(address, routes.map { Route(it.destination, excluded = isExcluded(it)) })
    }

    /** VPNs could only exclude routes from Android 13. */
    private fun isExcluded(route: RouteInfo): Boolean =
        Build.VERSION.SDK_INT >= 33 && route.type == RouteInfo.RTN_THROW

    /** One of the VPN's routes; [excluded] is `excludeRoute`, how a VPN lets the local network past it. */
    class Route(val destination: IpPrefix, val excluded: Boolean)

    companion object {
        /** Longest match decides, as in the kernel; what matches nothing is not the VPN's. */
        fun carries(address: InetAddress, routes: List<Route>): Boolean {
            val best = routes
                .filter { it.destination.contains(address) }
                .maxByOrNull { it.destination.prefixLength }
                ?: return false
            return !best.excluded
        }
    }
}
