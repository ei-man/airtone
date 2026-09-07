package com.airtone.discovery

import com.airtone.model.Capabilities
import com.airtone.model.DlnaEndpoint
import com.airtone.model.Protocol
import com.airtone.model.Receiver
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MergedDiscoveryTest {

    private fun airplay(name: String, host: String) = Receiver(
        id = "AABBCCDDEEFF@$name",
        displayName = name,
        host = host,
        port = 7000,
        capabilities = Capabilities(),
        lastSeenAtMillis = 0L,
    )

    private fun renderer(name: String, host: String) = Receiver(
        id = "uuid:$name",
        displayName = name,
        host = host,
        port = 0,
        capabilities = Capabilities(),
        lastSeenAtMillis = 0L,
        dlna = DlnaEndpoint("uuid:$name", "http://$host/d.xml", "http://$host/av", null, "Sonos One", null),
        preferredProtocol = Protocol.DLNA,
    )

    @Test
    fun `a renderer at an AirPlay receiver's address becomes its second protocol`() {
        val merged = MergedDiscovery.merge(
            airplay = listOf(airplay("Gym", "10.0.0.2"), airplay("Study", "10.0.0.9")),
            renderers = listOf(renderer("Gym", "10.0.0.2"), renderer("TV", "10.0.0.5")),
        )
        assertEquals(listOf("Gym", "Study", "TV"), merged.map { it.displayName })

        val gym = merged[0]
        assertEquals("AABBCCDDEEFF@Gym", gym.id)
        assertEquals(setOf(Protocol.AIRPLAY, Protocol.DLNA), gym.protocols)
        assertEquals(Protocol.AIRPLAY, gym.protocol)
        assertEquals(Protocol.DLNA, gym.withProtocol(Protocol.DLNA).protocol)
        assertEquals("http://10.0.0.2/av", gym.dlna!!.avTransportUrl)

        assertNull(merged[1].dlna)
        assertEquals(setOf(Protocol.AIRPLAY), merged[1].protocols)

        val tv = merged[2]
        assertEquals("uuid:TV", tv.id)
        assertEquals(Protocol.DLNA, tv.protocol)
        assertEquals(Protocol.DLNA, tv.withProtocol(Protocol.AIRPLAY).protocol)
    }

    @Test
    fun `refresh reaches both protocols`() = runTest {
        val airplay = CountingDiscovery()
        val dlna = CountingDiscovery()

        MergedDiscovery(airplay, dlna).refresh()

        assertEquals(1, airplay.refreshes)
        assertEquals(1, dlna.refreshes)
    }

    private class CountingDiscovery : ReceiverDiscovery {
        var refreshes = 0
        override val receivers: Flow<List<Receiver>> = flowOf(emptyList())
        override suspend fun refresh() {
            refreshes++
        }
    }
}
