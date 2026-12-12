package com.airtone.discovery

import com.airtone.model.Receiver
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MdnsRaopDiscoveryTest {
    private val kitchen = MdnsService("AABBCCDDEEFF@Kitchen", "192.168.2.40", 7000, mapOf("et" to "0,1", "cn" to "1"))

    private fun discovery(misses: Int = 2, search: suspend (Long) -> List<MdnsService>) = MdnsRaopDiscovery(
        searchIntervalMillis = 1,
        searchWindowMillis = 1,
        missesBeforeRemoval = misses,
        search = search,
    )

    private fun <T> slow(block: suspend () -> T) = runBlocking {
        withContext(Dispatchers.Default) { withTimeout(5_000) { block() } }
    }

    @Test
    fun `a speaker becomes the same receiver the platform path makes`() = slow {
        val receiver = discovery { listOf(kitchen) }.receivers.first { it.isNotEmpty() }.single()

        assertEquals("AABBCCDDEEFF@Kitchen", receiver.id)
        assertEquals(Receiver.displayNameFrom("AABBCCDDEEFF@Kitchen"), receiver.name)
        assertEquals("192.168.2.40", receiver.host)
        assertEquals(7000, receiver.port)
    }

    @Test
    fun `a returning speaker stays listed while a silent neighbour disappears`() = slow {
        val other = kitchen.copy(instance = "112233445566@Study", host = "192.0.2.3")
        val round = AtomicInteger()
        val lists = discovery(misses = 3) {
            when (round.getAndIncrement()) {
                0 -> listOf(kitchen, other)
                3 -> listOf(kitchen)
                else -> emptyList()
            }
        }.receivers.take(4).toList()

        assertEquals(listOf(emptyList(), listOf("Kitchen", "Study"), listOf("Kitchen"), emptyList()),
            lists.map { receivers -> receivers.map { it.name } })
        assertTrue(round.get() >= 7)
    }

    @Test
    fun `a failed search counts as silence, not a crash`() = slow {
        val round = AtomicInteger()
        val lists = discovery { if (round.getAndIncrement() == 0) throw java.io.IOException("no network") else listOf(kitchen) }
            .receivers
            .take(2)
            .toList()
        assertEquals(listOf(0, 1), lists.map { it.size })
    }
}
