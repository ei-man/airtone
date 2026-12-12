package com.airtone.network

import java.net.DatagramPacket
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.NetworkInterface
import java.net.SocketTimeoutException

/** On isolated speaker Wi-Fi, Android may keep cellular or a VPN as the default route. */
fun MulticastSocket.sendQuery(query: ByteArray, group: InetSocketAddress) {
    val packet = DatagramPacket(query, query.size, group)
    if (group.address.isLoopbackAddress) return send(packet)

    var sent = false
    val interfaces = runCatching { NetworkInterface.getNetworkInterfaces()?.toList() }.getOrNull().orEmpty()
    for (nif in interfaces) {
        runCatching {
            if (nif.isUp && !nif.isLoopback && nif.supportsMulticast() &&
                nif.interfaceAddresses.any { it.address is Inet4Address }
            ) {
                networkInterface = nif
                send(packet)
                sent = true
            }
        }
    }
    if (!sent) send(packet)
}

/** The packet is reused. Read each reply before returning from [onReply]. */
fun MulticastSocket.receiveReplies(windowMillis: Long, maxBytes: Int, onReply: (DatagramPacket) -> Unit) {
    val packet = DatagramPacket(ByteArray(maxBytes), maxBytes)
    val deadline = System.nanoTime() + windowMillis * 1_000_000L
    while (true) {
        val remaining = (deadline - System.nanoTime()) / 1_000_000L
        if (remaining <= 0) return
        soTimeout = remaining.toInt()
        try {
            receive(packet)
        } catch (_: SocketTimeoutException) {
            return
        }
        onReply(packet)
    }
}
