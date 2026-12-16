package com.airtone.discovery

import com.airtone.model.Capabilities
import com.airtone.model.Receiver
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket

/**
 * Uses a real listening socket rather than a mock: the probe's whole job is to
 * tell a live TCP endpoint from a dead one, which a mock cannot demonstrate.
 */
class TcpReachabilityProbeTest {

    @Test
    fun reportsListeningPortAsReachable() = runTest {
        ServerSocket(0).use { server ->
            val probe = TcpReachabilityProbe()
            assertTrue(probe.isReachable(receiverOn(server.localPort)))
        }
    }

    /** The case that matters: a receiver that has gone away. */
    @Test
    fun reportsClosedPortAsUnreachable() = runTest {
        // Hold the port without listening so no other test can claim it.
        Socket().use { socket ->
            socket.bind(InetSocketAddress("127.0.0.1", 0))
            assertFalse(TcpReachabilityProbe().isReachable(receiverOn(socket.localPort)))
        }
    }

    /**
     * An unroutable address must fail by timeout rather than hanging, or a
     * disappeared receiver would stall every subsequent probe cycle.
     */
    @Test
    fun timesOutOnUnroutableHostRatherThanHanging() = runTest {
        val probe = TcpReachabilityProbe(timeoutMillis = 250)

        val elapsed = kotlin.system.measureTimeMillis {
            // 198.51.100.0/24 is TEST-NET-2, reserved and never routable.
            assertFalse(probe.isReachable(receiverOn(7000, host = "198.51.100.1")))
        }

        assertTrue("probe took ${elapsed}ms, expected to give up quickly", elapsed < 5_000)
    }

    private fun receiverOn(port: Int, host: String = "127.0.0.1") = Receiver(
        id = "AA@Test",
        name = "Test",
        host = host,
        port = port,
        capabilities = Capabilities(),
    )
}
