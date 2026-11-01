package com.airtone.discovery

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MdnsTest {
    private val type = listOf("_raop", "_tcp", "local")
    private val instance = listOf("AABBCCDDEEFF@Kitchen") + type
    private val hostName = listOf("kitchen", "local")

    private fun complete() = MdnsPacket()
        .ptr(type, instance)
        .srv(instance, hostName, 7000)
        .txt(instance, "et=0,1", "cn=0,1", "am=One")
        .a(hostName, 192, 168, 2, 40)
        .build()

    private fun services(packet: ByteArray) = MdnsAnswers(type).apply {
        add(MdnsWire.parse(packet), "192.168.2.99")
    }.services()

    @Test
    fun `reads a complete answer`() {
        assertEquals(
            listOf(
                MdnsService(
                    instance = "AABBCCDDEEFF@Kitchen",
                    host = "192.168.2.40",
                    port = 7000,
                    txt = mapOf("et" to "0,1", "cn" to "0,1", "am" to "One"),
                ),
            ),
            services(complete()),
        )
    }

    @Test
    fun `follows compressed names`() {
        // Header, then the PTR owner at offset 12, its target pointing back at it.
        val owner = byteArrayOf(5) + "_raop".toByteArray() + byteArrayOf(4) + "_tcp".toByteArray() +
            byteArrayOf(5) + "local".toByteArray() + byteArrayOf(0)
        val target = byteArrayOf(2) + "Hi".toByteArray() + byteArrayOf(0xC0.toByte(), 12)
        val packet = MdnsPacket().record(owner, MdnsWire.TYPE_PTR, target).build()

        assertEquals(
            listOf(MdnsRecord.Ptr(type, listOf("Hi") + type)),
            MdnsWire.parse(packet),
        )
    }

    @Test
    fun `an instance name keeps its dots`() {
        val dotted = listOf("Mr. Speaker") + type
        val found = services(
            MdnsPacket().ptr(type, dotted).srv(dotted, hostName, 7000).txt(dotted, "et=1").a(hostName, 10, 0, 0, 1).build(),
        )
        assertEquals("Mr. Speaker", found.single().instance)
    }

    @Test
    fun `names match whatever their case`() {
        val shouted = listOf("Kitchen") + listOf("_RAOP", "_TCP", "LOCAL")
        val found = services(
            MdnsPacket().ptr(type, listOf("Kitchen") + type).srv(shouted, listOf("HOST", "local"), 7000)
                .txt(shouted, "et=1").a(listOf("host", "LOCAL"), 10, 0, 0, 1).build(),
        )
        assertEquals("10.0.0.1", found.single().host)
    }

    @Test
    fun `falls back on who answered when no address came`() {
        val found = services(MdnsPacket().ptr(type, instance).srv(instance, hostName, 7000).txt(instance, "et=1").build())
        assertEquals("192.168.2.99", found.single().host)
    }

    @Test
    fun `leaves out a service with no capabilities or port yet`() {
        assertTrue(services(MdnsPacket().ptr(type, instance).srv(instance, hostName, 7000).build()).isEmpty())
        assertTrue(services(MdnsPacket().ptr(type, instance).txt(instance, "et=1").build()).isEmpty())
    }

    @Test
    fun `ignores a goodbye and other services`() {
        assertTrue(MdnsWire.parse(MdnsPacket().ptr(type, instance, ttl = 0).build()).isEmpty())
        val other = listOf("_ipp", "_tcp", "local")
        assertTrue(services(MdnsPacket().ptr(other, listOf("Printer") + other).build()).isEmpty())
    }

    @Test
    fun `the first of a repeated TXT key wins and a bare key is empty`() {
        val found = services(
            MdnsPacket().ptr(type, instance).srv(instance, hostName, 7000)
                .txt(instance, "a=1", "a=2", "flag", "=orphan").build(),
        )
        assertEquals(mapOf("a" to "1", "flag" to ""), found.single().txt)
    }

    @Test
    fun `malformed packets come to nothing rather than throw`() {
        val good = complete()
        for (length in good.indices) MdnsWire.parse(good, length)

        // A name pointing at itself.
        val loop = ByteArray(12) + byteArrayOf(0xC0.toByte(), 12)
        loop[5] = 1
        loop[2] = 0x84.toByte()
        assertTrue(MdnsWire.parse(loop).isEmpty())

        // Every byte flipped in turn: only the absence of an exception matters.
        for (index in good.indices) {
            val damaged = good.copyOf()
            damaged[index] = (damaged[index].toInt() xor 0xFF).toByte()
            MdnsWire.parse(damaged)
        }
    }

    @Test
    fun `a query is not an answer`() {
        assertTrue(MdnsWire.parse(MdnsWire.query(listOf(MdnsQuestion(type, MdnsWire.TYPE_PTR)))).isEmpty())
    }

    @Test
    fun `search asks for what the first answer left out`() {
        FakeMdnsResponder { question ->
            when (question) {
                MdnsQuestion(type, MdnsWire.TYPE_PTR) -> MdnsPacket().ptr(type, instance).build()
                MdnsQuestion(instance, MdnsWire.TYPE_SRV) -> MdnsPacket().srv(instance, hostName, 7000).build()
                MdnsQuestion(instance, MdnsWire.TYPE_TXT) -> MdnsPacket().txt(instance, "et=1").build()
                MdnsQuestion(hostName, MdnsWire.TYPE_A) -> MdnsPacket().a(hostName, 192, 168, 2, 40).build()
                else -> null
            }
        }.use { speaker ->
            val found = Mdns.search(500, "_raop._tcp.local", speaker.address)

            assertEquals(
                listOf(MdnsService("AABBCCDDEEFF@Kitchen", "192.168.2.40", 7000, mapOf("et" to "1"))),
                found,
            )
            assertEquals(4, speaker.questions.size)
            assertEquals(speaker.questions.toSet().size, speaker.questions.size)
        }
    }

    @Test
    fun `search asks nothing more of a speaker that answered in full`() {
        FakeMdnsResponder { complete() }.use { speaker ->
            assertEquals(1, Mdns.search(300, "_raop._tcp.local", speaker.address).size)
            assertEquals(listOf(MdnsQuestion(type, MdnsWire.TYPE_PTR)), speaker.questions.toList())
        }
    }

    @Test
    fun `search with no speakers finds none`() {
        FakeMdnsResponder { null }.use { speaker ->
            assertFalse(speaker.questions.isNotEmpty())
            assertTrue(Mdns.search(100, "_raop._tcp.local", speaker.address).isEmpty())
        }
    }
}
