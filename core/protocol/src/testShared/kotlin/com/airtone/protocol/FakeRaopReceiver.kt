package com.airtone.protocol

import com.airtone.model.Receiver
import com.airtone.model.TxtRecordParser
import java.io.BufferedInputStream
import java.io.InputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/**
 * An AirPlay 1 receiver on loopback, for driving a real [RaopSession] in a JVM
 * test. It answers the handshake, records every RTSP request and audio packet,
 * and can misbehave on demand: stop answering RTSP, hang up, turn senders away
 * as busy, ask for a packet again, or query the sender's clock.
 *
 * Packets are decoded here from their byte offsets rather than through
 * [RaopPackets], so a mistake there is not mirrored on both sides.
 */
class FakeRaopReceiver(private val audioLatency: Int? = null) : AutoCloseable {

    var portSeparator = ";"
    var advertisedControlPort: Int? = null

    class Request(val method: String, val headers: Map<String, String>, val body: ByteArray) {
        val text: String get() = body.toString(Charsets.UTF_8)
    }

    class AudioPacket(val sequence: Int, val timestamp: Int, val marker: Boolean, val bytes: ByteArray)

    class Sync(val first: Boolean, val nowPlaying: Int, val next: Int)

    private val loopback = InetAddress.getLoopbackAddress()
    private val rtsp = ServerSocket(0, 4, loopback)
    private val audio = udp()
    private val control = udp()
    private val timing = udp()

    val requests = CopyOnWriteArrayList<Request>()
    val audioPackets = CopyOnWriteArrayList<AudioPacket>()
    val syncs = CopyOnWriteArrayList<Sync>()
    val resent = CopyOnWriteArrayList<ByteArray>()
    val timingReplies = AtomicInteger()

    /** False to keep reading RTSP requests but never answer them. */
    @Volatile var answersRtsp = true

    /** True to answer every request 453, as a receiver another device holds does. */
    @Volatile var busy = false

    /** Optional hook run before replying to an RTSP method in a test. */
    @Volatile var onMethod: ((String) -> Unit)? = null

    @Volatile private var connection: Socket? = null
    @Volatile private var senderControl: InetSocketAddress? = null
    @Volatile private var senderTiming: InetSocketAddress? = null
    @Volatile private var closed = false

    val methods: List<String> get() = requests.map { it.method }

    /** A [Receiver] that points at this fake, advertising ALAC only, metadata and no encryption. */
    val receiver: Receiver
        get() = Receiver(
            id = "AABBCCDDEEFF@Fake ${rtsp.localPort}",
            name = "Fake ${rtsp.localPort}",
            host = loopback.hostAddress,
            port = rtsp.localPort,
            capabilities = TxtRecordParser.parse(
                mapOf("cn" to "1", "et" to "0", "tp" to "UDP", "md" to "0,1,2", "ch" to "2", "sr" to "44100", "ss" to "16"),
            ),
        )

    init {
        thread(name = "fake-rtsp", isDaemon = true) {
            while (!closed) {
                val socket = runCatching { rtsp.accept() }.getOrNull() ?: break
                connection = socket
                thread(name = "fake-rtsp-conn", isDaemon = true) { serve(socket) }
            }
        }
        receiveLoop(audio) { data, length ->
            audioPackets += AudioPacket(short(data, 2), int(data, 4), data[1].toInt() and 0x80 != 0, data.copyOf(length))
        }
        receiveLoop(control) { data, length ->
            when (data[1].toInt() and 0x7F) {
                0x54 -> syncs += Sync(data[0].toInt() and 0x10 != 0, int(data, 4), int(data, 16))
                0x56 -> resent += data.copyOf(length)
            }
        }
        receiveLoop(timing) { data, _ ->
            if (data[1].toInt() and 0x7F == 0x53) timingReplies.incrementAndGet()
        }
    }

    /** Closes the RTSP connection, as a receiver ending the session does. */
    fun hangUp() {
        connection?.close()
    }

    /** Asks for [count] packets from [first] again, as a receiver that lost them does. */
    fun requestResend(first: Int, count: Int) {
        val request = byteArrayOf(0x80.toByte(), 0xD5.toByte(), 0, 1, (first ushr 8).toByte(), first.toByte(), 0, count.toByte())
        control.send(DatagramPacket(request, request.size, senderControl))
    }

    /** Sends one clock query to the sender's timing port. */
    fun queryClock() {
        val request = ByteArray(32)
        request[0] = 0x80.toByte()
        request[1] = 0xD2.toByte()
        request[3] = 7
        timing.send(DatagramPacket(request, request.size, senderTiming))
    }

    override fun close() {
        closed = true
        runCatching { rtsp.close() }
        runCatching { connection?.close() }
        audio.close()
        control.close()
        timing.close()
    }

    private fun serve(socket: Socket) = runCatching {
        socket.use {
            val input = BufferedInputStream(socket.getInputStream())
            val output = socket.getOutputStream()
            while (!closed) {
                val requestLine = readLine(input) ?: break
                val headers = mutableMapOf<String, String>()
                while (true) {
                    val line = readLine(input) ?: return@use
                    if (line.isEmpty()) break
                    headers[line.substringBefore(':').trim().lowercase()] = line.substringAfter(':').trim()
                }
                val body = ByteArray(headers["content-length"]?.toInt() ?: 0)
                var read = 0
                while (read < body.size) read += input.read(body, read, body.size - read).also { if (it < 0) return@use }

                val parts = requestLine.split(' ')
                val method = parts[0]
                val uri = parts.getOrElse(1) { "" }
                requests += Request(method, headers, body)
                onMethod?.invoke(method)
                if (!answersRtsp) continue
                if (busy) {
                    output.write("RTSP/1.0 453 Not Enough Bandwidth\r\nCSeq: ${headers["cseq"]}\r\n\r\n".toByteArray())
                    output.flush()
                    continue
                }
                if (method == "GET" && uri == "/info") {
                    output.write("RTSP/1.0 501 Not Implemented\r\nCSeq: ${headers["cseq"]}\r\n\r\n".toByteArray())
                    output.flush()
                    continue
                }

                val reply = StringBuilder("RTSP/1.0 200 OK\r\nCSeq: ${headers["cseq"]}\r\nServer: AirTunes/366.0\r\n")
                when (method) {
                    "SETUP" -> {
                        val transport = headers.getValue("transport")
                        fun port(key: String) = Regex("$key=(\\d+)").find(transport)!!.groupValues[1].toInt()
                        senderControl = InetSocketAddress(socket.inetAddress, port("control_port"))
                        senderTiming = InetSocketAddress(socket.inetAddress, port("timing_port"))
                        reply.append("Session: 1\r\n")
                        reply.append(
                            "Transport: RTP/AVP/UDP;unicast;mode=record${portSeparator}server_port=${audio.localPort}$portSeparator" +
                                "control_port=${advertisedControlPort ?: control.localPort}${portSeparator}timing_port=${timing.localPort}\r\n",
                        )
                    }
                    "RECORD" -> audioLatency?.let { reply.append("Audio-Latency: $it\r\n") }
                }
                output.write(reply.append("\r\n").toString().toByteArray())
                output.flush()
            }
        }
    }

    private fun udp() = DatagramSocket(0, InetAddress.getLoopbackAddress()).apply { receiveBufferSize = 1 shl 20 }

    private fun receiveLoop(socket: DatagramSocket, handle: (ByteArray, Int) -> Unit) =
        thread(name = "fake-udp-${socket.localPort}", isDaemon = true) {
            val buffer = ByteArray(4096)
            while (!closed) {
                val packet = DatagramPacket(buffer, buffer.size)
                runCatching { socket.receive(packet) }.onFailure { return@thread }
                handle(buffer, packet.length)
            }
        }

    private fun readLine(input: InputStream): String? {
        val line = StringBuilder()
        while (true) {
            val b = input.read()
            if (b < 0) return null
            if (b == '\n'.code) return line.toString().trimEnd('\r')
            line.append(b.toChar())
        }
    }

    private fun short(data: ByteArray, at: Int) = ((data[at].toInt() and 0xFF) shl 8) or (data[at + 1].toInt() and 0xFF)

    private fun int(data: ByteArray, at: Int) = (short(data, at) shl 16) or short(data, at + 2)
}
