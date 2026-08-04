package com.airtone.discovery

import com.airtone.model.Receiver
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.InetSocketAddress
import java.net.Socket

/** Checks whether a receiver is still answering on the network. */
fun interface ReachabilityProbe {
    suspend fun isReachable(receiver: Receiver): Boolean
}

/**
 * Opens and immediately closes a TCP connection to the receiver's RAOP port.
 *
 * This is exactly the socket streaming would open, which makes it a truthful
 * availability signal, and unlike ICMP it is not silently dropped by receivers.
 * Nothing is written, so a receiver busy serving another sender is undisturbed.
 */
class TcpReachabilityProbe(
    private val timeoutMillis: Int = DEFAULT_TIMEOUT_MILLIS,
) : ReachabilityProbe {

    override suspend fun isReachable(receiver: Receiver): Boolean =
        withContext(Dispatchers.IO) {
            runCatching {
                Socket().use { socket ->
                    socket.connect(
                        InetSocketAddress(receiver.host, receiver.port),
                        timeoutMillis,
                    )
                    true
                }
            }.getOrDefault(false)
        }

    companion object {
        const val DEFAULT_TIMEOUT_MILLIS = 2_000
    }
}
