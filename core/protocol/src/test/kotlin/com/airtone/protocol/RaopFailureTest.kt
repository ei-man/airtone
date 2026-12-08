package com.airtone.protocol

import com.airtone.model.Fix
import java.io.IOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RaopFailureTest {

    private fun describe(cause: Throwable) = RaopFailure.describe("Kitchen", cause)

    @Test
    fun `a busy receiver says who to stop it on`() {
        val message = describe(ReceiverBusyException())
        assertTrue(message, message.startsWith("Kitchen is already playing"))
    }

    @Test
    fun `a refused connection points at the power switch`() {
        assertEquals(
            "Kitchen refused the connection. Check it is switched on.",
            // The real message Android produces, kept verbatim so the test
            // fails if the mapping ever starts depending on its wording.
            describe(
                ConnectException(
                    "failed to connect to /192.168.2.124 (port 7000) from " +
                        "/192.168.2.195 (port 38926) after 5000ms: isConnected " +
                        "failed: ECONNREFUSED (Connection refused)",
                ),
            ),
        )
    }

    @Test
    fun `a timeout mentions the network as well as the power`() {
        val message = describe(SocketTimeoutException("failed to connect after 5000ms"))
        assertTrue(message, message.contains("Wi-Fi"))
    }

    @Test
    fun `an unresolvable host is not blamed on the speaker being off`() {
        val message = describe(UnknownHostException("kitchen.local"))
        assertTrue(message, message.startsWith("Could not find Kitchen"))
    }

    /**
     * `ConnectException` and `SocketTimeoutException` are both `IOException`,
     * so a `when` that tested the supertype first would swallow them.
     */
    @Test
    fun `specific socket failures are not swallowed by the generic branch`() {
        val generic = describe(IOException("sendto failed"))
        assertTrue(generic, generic.startsWith("Could not reach Kitchen"))
        assertTrue(describe(ConnectException("x")).contains("refused"))
        assertTrue(describe(SocketTimeoutException("x")).contains("did not answer"))
    }

    @Test
    fun `losing wifi is reported as this phone's problem, not the speaker's`() {
        val message = describe(IOException("sendto failed: ENETUNREACH (Network is unreachable)"))
        assertEquals("This phone lost its Wi-Fi connection.", message)
        assertFalse("must not blame the receiver", message.contains("Kitchen"))
    }

    /**
     * The Android 17 local-network permission fails exactly like this, and it
     * is the first thing to check — see the manifest and AGENTS.md.
     */
    @Test
    fun `a permission failure points at local network access`() {
        val message = describe(IOException("sendto failed: EPERM (Operation not permitted)"))
        assertTrue(message, message.contains("local network"))
    }

    /** A VPN's LAN route dropping, in the same type as a refusal: not "refused". */
    @Test
    fun `an unreachable host wrapped as a refusal is not called refused`() {
        val message = describe(
            ConnectException(
                "failed to connect to /192.168.2.104 (port 7000) from /100.64.0.2 " +
                    "(port 42016) after 5000ms: isConnected failed: EHOSTUNREACH (No route to host)",
            ),
        )
        assertTrue(message, message.startsWith("Could not reach Kitchen"))
        assertFalse(message, message.contains("refused"))
    }

    @Test
    fun `a silence through a VPN blames the VPN, not the speaker`() {
        val silences = listOf(
            SocketTimeoutException("Read timed out"),
            ControlChannelSilentException("Kitchen"),
            NoRouteToHostException("x"),
            ConnectException("isConnected failed: EHOSTUNREACH (No route to host)"),
            IOException("sendto failed: EPERM (Operation not permitted)"),
        )
        for (cause in silences) {
            val message = RaopFailure.describe("Kitchen", cause, throughVpn = true)
            assertTrue(message, message.contains("VPN"))
            assertTrue(message, message.contains("Kitchen"))
            assertFalse("must not send anyone to the power switch: $message", message.contains("switched on"))
        }
    }

    @Test
    fun `a stream turned down through a VPN blames the VPN`() {
        val message = RaopFailure.describe("Kitchen", RaopProtocolException("SETUP failed: 520 Origin Error"), throughVpn = true)
        assertTrue(message, message.contains("VPN is blocking Kitchen"))
        assertTrue(message, message.contains("Exclude AirTone"))
    }

    /** Busy, a password, a refusal: a VPN doesn't explain those, so they stand. */
    @Test
    fun `an answer through a VPN is still an answer`() {
        val answers = listOf(
            ReceiverBusyException(),
            AuthenticationException("Password rejected by receiver"),
            ConnectException("isConnected failed: ECONNREFUSED (Connection refused)"),
            UnknownHostException("kitchen.local"),
            IOException("sendto failed: ENETUNREACH (Network is unreachable)"),
        )
        for (cause in answers) {
            assertEquals(
                cause.toString(),
                describe(cause),
                RaopFailure.describe("Kitchen", cause, throughVpn = true),
            )
        }
    }

    @Test
    fun `nothing leaks an exception class name or an errno`() {
        val causes = listOf(
            ReceiverBusyException(),
            AuthenticationException("Password rejected by receiver"),
            ConnectException("ECONNREFUSED"),
            SocketTimeoutException("after 5000ms"),
            UnknownHostException("nope"),
            RaopProtocolException("SETUP returned no Session header"),
            IOException("sendto failed: ENETUNREACH"),
            IllegalStateException("something else entirely"),
        )
        for (cause in causes) {
            for (throughVpn in listOf(false, true)) {
                val message = RaopFailure.describe("Kitchen", cause, throughVpn)
                for (leak in listOf("Exception", "ECONN", "EPERM", "ENET", "EHOST", "failed:", "/192.")) {
                    assertFalse("'$leak' leaked into: $message", message.contains(leak))
                }
                assertTrue("should read as a sentence: $message", message.endsWith("."))
            }
        }
    }

    @Test
    fun `each failure the phone can fix offers the setting that fixes it`() {
        fun fix(cause: Throwable, throughVpn: Boolean = false) =
            RaopFailure.explain("Kitchen", cause, throughVpn).fix

        assertEquals(Fix.VPN, fix(SocketTimeoutException("failed to connect after 5000ms"), throughVpn = true))
        assertEquals(Fix.WIFI, fix(IOException("sendto failed: ENETUNREACH (Network is unreachable)")))
        assertEquals(
            Fix.LOCAL_NETWORK,
            fix(ConnectException("failed to connect to /192.168.2.124 (port 7000): EPERM (Operation not permitted)")),
        )
        assertNull(fix(SocketTimeoutException("failed to connect after 5000ms")))
        assertNull(fix(ReceiverBusyException()))
    }

    /**
     * As it happened: an AirPlay session wraps every failed connect in
     * [ReceiverUnreachableException], and the cause inside was never looked at,
     * so a switched-off speaker or a missing permission read "Could not stream".
     */
    @Test
    fun `a failed connect is explained by what stopped it`() {
        fun unreachable(cause: Throwable) = ReceiverUnreachableException("Kitchen", cause)

        assertEquals(
            Fix.LOCAL_NETWORK,
            RaopFailure.explain(
                "Kitchen",
                unreachable(ConnectException("failed to connect to /192.168.2.124 (port 7000): EPERM (Operation not permitted)")),
            ).fix,
        )
        assertTrue(describe(unreachable(ConnectException("ECONNREFUSED"))).contains("refused"))
        assertEquals(
            Fix.VPN,
            RaopFailure.explain("Kitchen", unreachable(SocketTimeoutException("failed to connect after 5000ms")), throughVpn = true).fix,
        )
    }
}
