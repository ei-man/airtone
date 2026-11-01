package com.airtone.discovery

import java.io.ByteArrayOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketException
import kotlin.concurrent.thread

/** Builds response packets the way a responder does, compressing names when asked to. */
internal class MdnsPacket {
    private val out = ByteArrayOutputStream()
    private var count = 0

    private fun u16(value: Int) {
        out.write(value shr 8)
        out.write(value)
    }

    private fun name(labels: List<String>) = ByteArrayOutputStream().apply {
        for (label in labels) {
            val bytes = label.toByteArray()
            write(bytes.size)
            write(bytes)
        }
        write(0)
    }.toByteArray()

    fun record(owner: ByteArray, type: Int, rdata: ByteArray, ttl: Int = 120, recordClass: Int = 0x8001) = apply {
        out.write(owner)
        u16(type)
        u16(recordClass)
        u16(ttl shr 16)
        u16(ttl and 0xFFFF)
        u16(rdata.size)
        out.write(rdata)
        count++
    }

    fun ptr(owner: List<String>, target: List<String>, ttl: Int = 120) =
        record(name(owner), MdnsWire.TYPE_PTR, name(target), ttl)

    fun srv(owner: List<String>, target: List<String>, port: Int) =
        record(name(owner), MdnsWire.TYPE_SRV, byteArrayOf(0, 0, 0, 0, (port shr 8).toByte(), port.toByte()) + name(target))

    fun txt(owner: List<String>, vararg entries: String) = record(
        name(owner),
        MdnsWire.TYPE_TXT,
        ByteArrayOutputStream().apply {
            for (entry in entries) {
                write(entry.toByteArray().size)
                write(entry.toByteArray())
            }
        }.toByteArray(),
    )

    fun a(owner: List<String>, vararg address: Int) =
        record(name(owner), MdnsWire.TYPE_A, ByteArray(4) { address[it].toByte() })

    fun build(): ByteArray {
        val header = ByteArrayOutputStream().apply {
            write(byteArrayOf(0, 0, 0x84.toByte(), 0, 0, 0))
            write(count shr 8)
            write(count)
            write(ByteArray(4))
        }
        return header.toByteArray() + out.toByteArray()
    }
}

/**
 * A speaker on loopback that answers exactly what it is asked, with nothing
 * extra, so each follow-up question is exercised. [answer] returning null stays
 * silent.
 */
internal class FakeMdnsResponder(
    private val answer: (MdnsQuestion) -> ByteArray?,
) : AutoCloseable {
    private val socket = DatagramSocket(0, InetAddress.getLoopbackAddress())
    val address get() = InetSocketAddress(InetAddress.getLoopbackAddress(), socket.localPort)
    val questions = java.util.Collections.synchronizedList(ArrayList<MdnsQuestion>())

    private val worker = thread(isDaemon = true, name = "fake-mdns") {
        val buffer = ByteArray(2048)
        while (true) {
            val packet = DatagramPacket(buffer, buffer.size)
            try {
                socket.receive(packet)
            } catch (e: SocketException) {
                break
            }
            for (question in parseQuestions(packet.data, packet.length)) {
                questions += question
                val reply = answer(question) ?: continue
                socket.send(DatagramPacket(reply, reply.size, packet.socketAddress))
            }
        }
    }

    private fun parseQuestions(data: ByteArray, length: Int): List<MdnsQuestion> {
        fun u16(at: Int) = ((data[at].toInt() and 0xFF) shl 8) or (data[at + 1].toInt() and 0xFF)
        var position = 12
        return List(u16(4)) {
            val labels = ArrayList<String>()
            while (position < length && data[position].toInt() != 0) {
                val size = data[position++].toInt()
                labels += String(data, position, size)
                position += size
            }
            position++
            val type = u16(position)
            position += 4
            MdnsQuestion(labels, type)
        }
    }

    override fun close() {
        socket.close()
        worker.join(1_000)
    }
}
