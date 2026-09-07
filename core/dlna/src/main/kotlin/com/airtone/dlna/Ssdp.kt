package com.airtone.dlna

import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketTimeoutException

/** One device's answer to an M-SEARCH. */
data class SsdpReply(
    val location: String,
    val usn: String,
    val server: String?,
)

/**
 * SSDP search, the discovery half of UPnP.
 *
 * Only M-SEARCH is used, never NOTIFY listening. Replies to a search are
 * unicast back to the socket that asked, so no `MulticastLock` is needed and
 * the radio is not kept awake for multicast between searches; the price is
 * that a new renderer is seen at the next search rather than the instant it
 * announces itself.
 */
object Ssdp {

    const val ADDRESS = "239.255.255.250"
    const val PORT = 1900
    const val MEDIA_RENDERER = "urn:schemas-upnp-org:device:MediaRenderer:1"

    fun searchRequest(target: String = MEDIA_RENDERER, mx: Int = DEFAULT_MX): ByteArray =
        ("M-SEARCH * HTTP/1.1\r\n" +
            "HOST: $ADDRESS:$PORT\r\n" +
            "MAN: \"ssdp:discover\"\r\n" +
            "MX: $mx\r\n" +
            "ST: $target\r\n" +
            "\r\n").toByteArray(Charsets.US_ASCII)

    /** Null unless [datagram] is a 200 reply carrying a LOCATION and a USN. */
    fun parseReply(datagram: ByteArray, length: Int = datagram.size): SsdpReply? {
        val text = String(datagram, 0, length, Charsets.ISO_8859_1)
        val lines = text.split("\r\n", "\n")
        val status = lines.firstOrNull().orEmpty()
        if (!status.startsWith("HTTP/1.1 200", ignoreCase = true)) return null

        val headers = HashMap<String, String>()
        for (line in lines.drop(1)) {
            if (line.isBlank()) break
            val colon = line.indexOf(':')
            if (colon <= 0) continue
            headers[line.substring(0, colon).trim().lowercase()] = line.substring(colon + 1).trim()
        }
        val location = headers["location"]?.takeIf { it.startsWith("http", ignoreCase = true) }
            ?: return null
        val usn = headers["usn"] ?: return null
        return SsdpReply(location = location, usn = usn, server = headers["server"])
    }

    /**
     * Sends one search and collects what answers within [windowMillis].
     * Blocking; deduplicated by location, since a device answers once per
     * matching device it hosts.
     */
    fun search(windowMillis: Long, target: String = MEDIA_RENDERER, mx: Int = DEFAULT_MX): List<SsdpReply> {
        val request = searchRequest(target, mx)
        val group = InetSocketAddress(InetAddress.getByName(ADDRESS), PORT)
        val replies = LinkedHashMap<String, SsdpReply>()
        DatagramSocket().use { socket ->
            socket.send(DatagramPacket(request, request.size, group))
            val buffer = ByteArray(4096)
            val packet = DatagramPacket(buffer, buffer.size)
            val deadline = System.nanoTime() + windowMillis * 1_000_000L
            while (true) {
                val remaining = (deadline - System.nanoTime()) / 1_000_000L
                if (remaining <= 0) break
                socket.soTimeout = remaining.toInt()
                try {
                    socket.receive(packet)
                } catch (e: SocketTimeoutException) {
                    break
                }
                parseReply(packet.data, packet.length)?.let { replies.putIfAbsent(it.location, it) }
            }
        }
        return replies.values.toList()
    }

    /** Seconds a device may spread its reply over; both target receivers answer well inside it. */
    const val DEFAULT_MX = 2
}
