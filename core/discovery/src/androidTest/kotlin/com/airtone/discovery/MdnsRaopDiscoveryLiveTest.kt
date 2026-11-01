package com.airtone.discovery

import android.Manifest
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import com.airtone.model.Receiver
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The lookup older Android uses, on this phone against the real speakers: it
 * must find what the platform finds, with the same address and capabilities.
 */
@RunWith(AndroidJUnit4::class)
class MdnsRaopDiscoveryLiveTest {

    @get:Rule
    val permission: GrantPermissionRule = GrantPermissionRule.grant(
        "android.permission.ACCESS_LOCAL_NETWORK",
        Manifest.permission.INTERNET,
    )

    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun findsWhatThePlatformFinds() = runBlocking {
        var platform = emptyList<Receiver>()
        withTimeoutOrNull(SETTLE_MILLIS) {
            NsdRaopDiscovery(context).receivers.collect { platform = it }
        }
        assumeTrue("no RAOP receivers visible on this network", platform.isNotEmpty())

        val seen = HashMap<String, Int>()
        val own = HashMap<String, Receiver>()
        repeat(ROUNDS) {
            val started = System.nanoTime()
            val services = Mdns.search(MdnsRaopDiscovery.SEARCH_WINDOW_MILLIS, MdnsRaopDiscovery.SERVICE_TYPE)
            Log.i(TAG, "round $it: ${services.size} in ${(System.nanoTime() - started) / 1_000_000} ms")
            for (service in services) {
                seen.merge(service.instance, 1, Int::plus)
                own[service.instance] = MdnsRaopDiscovery.receiverFrom(service)
            }
        }
        for (receiver in platform) {
            Log.i(TAG, "${receiver.id}: answered ${seen[receiver.id] ?: 0} of $ROUNDS rounds")
        }

        fun summary(list: Collection<Receiver>) = list
            .map { "${it.id} ${it.host}:${it.port} ${it.capabilities}" }
            .sorted()
        assertEquals(summary(platform), summary(own.values.filter { mine -> platform.any { it.id == mine.id } }))
    }

    private companion object {
        const val TAG = "MdnsLive"
        const val SETTLE_MILLIS = 8_000L
        const val ROUNDS = 6
    }
}
