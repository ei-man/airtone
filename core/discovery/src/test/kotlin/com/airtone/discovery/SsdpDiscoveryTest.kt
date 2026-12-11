package com.airtone.discovery

import com.airtone.dlna.RendererDescription
import com.airtone.dlna.SsdpReply
import com.airtone.model.DlnaEndpoint
import com.airtone.model.Protocol
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SsdpDiscoveryTest {

    private fun reply(host: String) = SsdpReply(
        location = "http://$host:1400/xml/device_description.xml",
        usn = "uuid:$host::urn:schemas-upnp-org:device:MediaRenderer:1",
        server = null,
    )

    private fun description(location: String, name: String) = RendererDescription(
        friendlyName = name,
        displayName = name,
        endpoint = DlnaEndpoint(
            udn = "uuid:$name",
            descriptionUrl = location,
            avTransportUrl = location.substringBeforeLast('/') + "/AVTransport/Control",
            renderingControlUrl = null,
            model = "Sonos One",
            manufacturer = "Sonos, Inc.",
        ),
    )

    @Test
    fun `refresh finishes after the first fresh search even if the previous search was cancelled`() = runBlocking {
        val firstSearch = CompletableDeferred<Unit>()
        val discovery = SsdpDiscovery(
            searchIntervalMillis = 60_000,
            search = {
                if (firstSearch.complete(Unit)) awaitCancellation()
                listOf(reply("10.0.0.2"))
            },
            describe = { description(it, "Kitchen") },
        )
        val first = launch { discovery.receivers.collect {} }
        withTimeout(3_000) { firstSearch.await() }
        first.cancelAndJoin()
        delay(5_500) // WhileSubscribed keeps the old search alive for five seconds.
        val found = CompletableDeferred<Unit>()
        val second = launch {
            discovery.receivers.collect { if (it.singleOrNull()?.name == "Kitchen") found.complete(Unit) }
        }
        try {
            withTimeout(3_000) {
                found.await()
                discovery.refresh()
            }
        } finally {
            second.cancelAndJoin()
        }
    }

    @Test
    fun `renderers appear after one search and leave after enough silent ones`() = runTest {
        val round = AtomicInteger()
        val described = AtomicInteger()
        val discovery = SsdpDiscovery(
            searchIntervalMillis = 50,
            missesBeforeRemoval = 2,
            search = { if (round.getAndIncrement() < 2) listOf(reply("10.0.0.2")) else emptyList() },
            describe = { location -> described.incrementAndGet(); description(location, "Gym") },
        )

        val lists = discovery.receivers.take(3).toList()

        assertEquals(emptyList<Any>(), lists[0])
        val gym = lists[1].single()
        assertEquals("uuid:Gym", gym.id)
        assertEquals("Gym", gym.displayName)
        assertEquals("10.0.0.2", gym.host)
        assertEquals(0, gym.port)
        assertEquals(Protocol.DLNA, gym.protocol)
        assertEquals(setOf(Protocol.DLNA), gym.protocols)
        assertTrue(gym.isSupported)
        assertEquals("http://10.0.0.2:1400/xml/AVTransport/Control", gym.dlna!!.avTransportUrl)
        // Round 2 answered too, and the description was not fetched again.
        assertEquals(1, described.get())
        // Round 3 missed once (kept silently); round 4 missed twice (dropped).
        assertEquals(4, round.get())
        assertEquals(0, lists[2].size)
    }

    @Test
    fun `an unchanged renderer publishes nothing new`() = runBlocking {
        val round = AtomicInteger()
        val discovery = SsdpDiscovery(
            searchIntervalMillis = 1,
            search = { round.incrementAndGet(); listOf(reply("10.0.0.2")) },
            describe = { location -> description(location, "Gym") },
        )

        val collected = mutableListOf<List<com.airtone.model.Receiver>>()
        val job = launch(Dispatchers.Default) { discovery.receivers.collect { collected += it } }
        withTimeout(5_000) { while (round.get() < 4) delay(5) }
        job.cancel()

        assertEquals(listOf(0, 1), collected.map { it.size })
    }

    @Test
    fun `a renderer whose description cannot be read is tried again next round`() = runTest {
        var attempts = 0
        val discovery = SsdpDiscovery(
            searchIntervalMillis = 1,
            search = { listOf(reply("10.0.0.3")) },
            describe = { location -> if (attempts++ == 0) null else description(location, "Desk") },
        )
        // The empty round after the failed fetch is indistinguishable from the initial list.
        val lists = discovery.receivers.take(2).toList()
        assertEquals("Desk", lists[1].single().displayName)
        assertEquals(2, attempts)
    }

    /** Real time: the search loop runs on Dispatchers.Default, not the test dispatcher. */
    @Test
    fun `refresh searches at once rather than waiting out the interval`() = runBlocking {
        val searches = AtomicInteger()
        val discovery = SsdpDiscovery(
            searchIntervalMillis = 30_000,
            search = { searches.incrementAndGet(); emptyList() },
            describe = { null },
        )

        val collecting = launch(Dispatchers.Default) { discovery.receivers.collect {} }
        // The first round runs as soon as there is a collector.
        withTimeout(5_000) { while (searches.get() == 0) delay(5) }

        discovery.refresh()

        assertEquals(2, searches.get())
        collecting.cancel()
    }
}
