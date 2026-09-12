package com.airtone.streaming

import android.net.ConnectivityManager
import android.net.IpPrefix
import android.net.NetworkCapabilities
import android.net.RouteInfo
import java.net.InetAddress

/**
 * Whether a VPN on this phone carries the traffic to a receiver.
 *
 * A VPN that routes the local subnet -- a Tailscale subnet route to the home
 * LAN, say -- takes the receiver's packets into its tunnel even with the phone
 * standing on that LAN, and the speaker's replies go to the tunnel's far end
 * rather than here. The handshake then dies at SETUP, which is exactly what a
 * speaker that is switched off looks like. Nothing in the app can route around
 * it: a VPN that does not allow bypass leaves its apps no other network to
 * bind to, which is why Tailscale itself exempts the Sonos app by default. All
 * that is left is to say so.
 */
class VpnRoute(private val connectivity: ConnectivityManager) {

    fun carries(host: String): Boolean {
        val address = runCatching { InetAddress.getByName(host) }.getOrNull() ?: return false
        val network = connectivity.activeNetwork ?: return false
        val capabilities = connectivity.getNetworkCapabilities(network) ?: return false
        if (!capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return false
        val routes = connectivity.getLinkProperties(network)?.routes ?: return false
        return carries(address, routes.map { Route(it.destination, excluded = it.type == RouteInfo.RTN_THROW) })
    }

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
