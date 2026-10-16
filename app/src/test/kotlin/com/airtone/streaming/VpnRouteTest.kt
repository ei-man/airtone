package com.airtone.streaming

import android.net.IpPrefix
import java.net.InetAddress
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class VpnRouteTest {

    private val speaker = InetAddress.getByName("192.168.2.104")

    private fun route(prefix: String, excluded: Boolean = false): VpnRoute.Route {
        val (address, length) = prefix.split('/')
        return VpnRoute.Route(IpPrefix(InetAddress.getByName(address), length.toInt()), excluded)
    }

    /** Tailscale's own addresses only: the LAN is left to Wi-Fi. */
    @Test
    fun `a VPN that routes only its own addresses does not carry the speaker`() {
        assertFalse(VpnRoute.carries(speaker, listOf(route("100.64.0.0/10"), route("100.64.0.2/32"))))
    }

    /** A subnet route to the home LAN, as a Tailscale subnet router advertises. */
    @Test
    fun `a subnet route to the LAN carries the speaker`() {
        assertTrue(VpnRoute.carries(speaker, listOf(route("100.64.0.0/10"), route("192.168.2.0/24"))))
    }

    /** An exit node with "allow LAN access": the default route is the VPN's, the LAN is thrown back. */
    @Test
    fun `an excluded LAN route wins over the default route`() {
        assertFalse(
            VpnRoute.carries(speaker, listOf(route("0.0.0.0/0"), route("192.168.2.0/24", excluded = true))),
        )
    }

    /** An exit node without it: everything, the LAN included, goes into the tunnel. */
    @Test
    fun `a default route alone carries the speaker`() {
        assertTrue(VpnRoute.carries(speaker, listOf(route("0.0.0.0/0"))))
    }

    /** Order in the list must not matter: only the length of the match does. */
    @Test
    fun `the most specific route decides whichever way round it is listed`() {
        val forward = listOf(route("192.168.0.0/16"), route("192.168.2.0/24", excluded = true))
        assertFalse(VpnRoute.carries(speaker, forward))
        assertFalse(VpnRoute.carries(speaker, forward.reversed()))
    }
}
