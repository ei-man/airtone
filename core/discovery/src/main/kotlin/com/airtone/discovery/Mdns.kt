package com.airtone.discovery

import java.io.ByteArrayOutputStream
import java.net.DatagramPacket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.NetworkInterface
import java.net.SocketTimeoutException
import java.util.TreeMap

/** One advertised service, with everything needed to reach it. */
data class MdnsService(
    val instance: String,
    val host: String,
    val port: Int,
    val txt: Map<String, String>,
)

/**
 * A one-shot mDNS lookup. Asking from an ordinary port gets a unicast reply
 * (RFC 6762 §6.7), so no `MulticastLock`. The QU bit stays off: it lets a
 * responder multicast its answer instead, which this socket would never see.
 */
object Mdns {

    const val ADDRESS = "224.0.0.251"
    const val PORT = 5353

    /** Blocking. Asks again for what a responder left out of its first answer. */
    fun search(
        windowMillis: Long,
        serviceType: String,
        group: InetSocketAddress = InetSocketAddress(InetAddress.getByName(ADDRESS), PORT),
    ): List<MdnsService> {
        val answers = MdnsAnswers(serviceType.split('.'))
        val asked = HashSet<MdnsQuestion>()
        MulticastSocket().use { socket ->
            // RFC 6762 §11; no group is joined, as the replies are unicast.
            socket.timeToLive = 255
            fun ask(questions: List<MdnsQuestion>) {
                val new = questions.filter { asked.add(it) }
                if (new.isEmpty()) return
                for (chunk in new.chunked(MAX_QUESTIONS_PER_QUERY)) {
                    val query = MdnsWire.query(chunk)
                    sendMulticastQuery(socket, query, group)
                }
            }
            ask(answers.unanswered())
            val buffer = ByteArray(MAX_PACKET)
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
                answers.add(MdnsWire.parse(packet.data, packet.length), packet.address.hostAddress.orEmpty())
                ask(answers.unanswered())
            }
        }
        return answers.services()
    }

    /** RFC 6762 §17: 9000 bytes is the most a responder should send. */
    private const val MAX_PACKET = 9000
    private const val MAX_QUESTIONS_PER_QUERY = 15

    /**
     * Sends multicast queries over every active IPv4 multicast interface: on an
     * isolated speaker Wi-Fi without internet, Android keeps cellular or a VPN
     * as the default route, so an unbound multicast never reaches the Wi-Fi LAN.
     */
    private fun sendMulticastQuery(socket: MulticastSocket, query: ByteArray, group: InetSocketAddress) {
        if (group.address.isLoopbackAddress) {
            socket.send(DatagramPacket(query, query.size, group))
            return
        }
        var sent = false
        val interfaces = runCatching { NetworkInterface.getNetworkInterfaces()?.toList() }.getOrNull().orEmpty()
        for (nif in interfaces) {
            val usable = runCatching {
                nif.isUp && !nif.isLoopback && nif.supportsMulticast() &&
                    nif.interfaceAddresses.any { it.address is Inet4Address }
            }.getOrDefault(false)
            if (!usable) continue
            runCatching {
                socket.networkInterface = nif
                socket.send(DatagramPacket(query, query.size, group))
                sent = true
            }
        }
        if (!sent) socket.send(DatagramPacket(query, query.size, group))
    }
}

internal data class MdnsQuestion(val name: List<String>, val type: Int)

internal sealed interface MdnsRecord {
    val owner: List<String>

    data class Ptr(override val owner: List<String>, val target: List<String>) : MdnsRecord
    data class Srv(override val owner: List<String>, val target: List<String>, val port: Int) : MdnsRecord
    data class Txt(override val owner: List<String>, val entries: Map<String, String>) : MdnsRecord
    data class A(override val owner: List<String>, val address: String) : MdnsRecord
}

/** What the replies to one search have said so far. DNS names compare case-insensitively. */
internal class MdnsAnswers(private val serviceType: List<String>) {
    private val instances = LinkedHashMap<String, List<String>>()
    private val srv = HashMap<String, Pair<MdnsRecord.Srv, String>>()
    private val txt = HashMap<String, Map<String, String>>()
    private val addresses = HashMap<String, String>()

    fun add(records: List<MdnsRecord>, source: String) {
        for (record in records) {
            when (record) {
                is MdnsRecord.Ptr -> if (key(record.owner) == key(serviceType)) {
                    instances.putIfAbsent(key(record.target), record.target)
                }
                is MdnsRecord.Srv -> srv[key(record.owner)] = record to source
                is MdnsRecord.Txt -> txt[key(record.owner)] = record.entries
                is MdnsRecord.A -> addresses[key(record.owner)] = record.address
            }
        }
    }

    /** The first question, then what is still missing for each instance. */
    fun unanswered(): List<MdnsQuestion> = buildList {
        add(MdnsQuestion(serviceType, MdnsWire.TYPE_PTR))
        for ((instanceKey, name) in instances) {
            if (instanceKey !in txt) add(MdnsQuestion(name, MdnsWire.TYPE_TXT))
            val found = srv[instanceKey]?.first
            when {
                found == null -> add(MdnsQuestion(name, MdnsWire.TYPE_SRV))
                key(found.target) !in addresses -> add(MdnsQuestion(found.target, MdnsWire.TYPE_A))
            }
        }
    }

    /** Only complete ones: without a TXT record, a receiver's capabilities are unknown. */
    fun services(): List<MdnsService> = instances.mapNotNull { (instanceKey, name) ->
        if (name.size != serviceType.size + 1) return@mapNotNull null
        val (record, source) = srv[instanceKey] ?: return@mapNotNull null
        val entries = txt[instanceKey] ?: return@mapNotNull null
        val host = addresses[key(record.target)] ?: source
        if (record.port <= 0 || host.isEmpty()) return@mapNotNull null
        MdnsService(name.first(), host, record.port, entries)
    }

    private fun key(name: List<String>) = name.joinToString("\u0000") { it.lowercase() }
}

/** The DNS message format, RFC 1035 §4. */
internal object MdnsWire {
    const val TYPE_A = 1
    const val TYPE_PTR = 12
    const val TYPE_TXT = 16
    const val TYPE_SRV = 33

    private const val CLASS_IN = 1
    private const val RESPONSE_FLAG = 0x8000

    /** The top bit of a record's class is mDNS's cache-flush flag. */
    private const val CLASS_MASK = 0x7FFF

    private const val MAX_POINTER_JUMPS = 32

    fun query(questions: List<MdnsQuestion>): ByteArray {
        val out = ByteArrayOutputStream()
        fun u16(value: Int) {
            out.write(value shr 8)
            out.write(value)
        }
        u16(0) // RFC 6762 §18.1: the ID is zero.
        u16(0)
        u16(questions.size)
        repeat(3) { u16(0) }
        for (question in questions) {
            for (label in question.name) {
                val bytes = label.toByteArray(Charsets.UTF_8)
                out.write(bytes.size)
                out.write(bytes)
            }
            out.write(0)
            u16(question.type)
            u16(CLASS_IN)
        }
        return out.toByteArray()
    }

    /** The usable records of a response; none if it is a query or malformed. */
    fun parse(data: ByteArray, length: Int = data.size): List<MdnsRecord> =
        try {
            Reader(data, length).records()
        } catch (e: MalformedPacket) {
            emptyList()
        }

    private class MalformedPacket : Exception()

    private class Reader(private val data: ByteArray, private val end: Int) {
        private var position = 0

        fun records(): List<MdnsRecord> {
            u16()
            if (u16() and RESPONSE_FLAG == 0) return emptyList()
            val questions = u16()
            val total = u16() + u16() + u16()
            repeat(questions) {
                name()
                position += 4
            }
            return buildList {
                repeat(total) { record()?.let(::add) }
            }
        }

        private fun record(): MdnsRecord? {
            val owner = name()
            val type = u16()
            val recordClass = u16() and CLASS_MASK
            val ttl = (u16() shl 16) or u16()
            val length = u16()
            val start = position
            val next = start + length
            if (next > end) throw MalformedPacket()
            // TTL 0 is a goodbye: the service is leaving.
            val record = if (recordClass != CLASS_IN || ttl == 0) null else when (type) {
                TYPE_PTR -> MdnsRecord.Ptr(owner, name())
                TYPE_SRV -> {
                    if (length < 7) throw MalformedPacket()
                    position += 4 // priority and weight
                    val port = u16()
                    MdnsRecord.Srv(owner, name(), port)
                }
                TYPE_TXT -> MdnsRecord.Txt(owner, txt(next))
                TYPE_A -> if (length == 4) MdnsRecord.A(owner, address(start)) else null
                else -> null
            }
            if (position > next) throw MalformedPacket()
            position = next
            return record
        }

        private fun address(start: Int) =
            (0 until 4).joinToString(".") { (byteAt(start + it)).toString() }

        /** Length-prefixed strings; the first of a repeated key wins (RFC 6763 §6.4). Sorted, as the platform's are. */
        private fun txt(limit: Int): Map<String, String> {
            val entries = TreeMap<String, String>()
            while (position < limit) {
                val length = u8()
                if (position + length > limit) throw MalformedPacket()
                val entry = String(data, position, length, Charsets.UTF_8)
                position += length
                if (entry.isEmpty() || entry.startsWith('=')) continue
                entries.putIfAbsent(entry.substringBefore('='), entry.substringAfter('=', ""))
            }
            return entries
        }

        private fun name(): List<String> {
            val labels = ArrayList<String>()
            var cursor = position
            var resume = -1
            var jumps = 0
            while (true) {
                val length = byteAt(cursor++)
                when {
                    length == 0 -> break
                    length and 0xC0 == 0xC0 -> {
                        val target = ((length and 0x3F) shl 8) or byteAt(cursor++)
                        if (++jumps > MAX_POINTER_JUMPS) throw MalformedPacket()
                        if (resume < 0) resume = cursor
                        cursor = target
                    }
                    length and 0xC0 != 0 -> throw MalformedPacket()
                    else -> {
                        if (cursor + length > end) throw MalformedPacket()
                        labels += String(data, cursor, length, Charsets.UTF_8)
                        cursor += length
                    }
                }
            }
            position = if (resume >= 0) resume else cursor
            return labels
        }

        private fun byteAt(index: Int): Int {
            if (index < 0 || index >= end) throw MalformedPacket()
            return data[index].toInt() and 0xFF
        }

        private fun u8() = byteAt(position++)

        private fun u16() = (u8() shl 8) or u8()
    }
}
