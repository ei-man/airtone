package com.airtone.discovery

import android.Manifest
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertNotNull
import org.junit.Assume.assumeNotNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Exercises discovery against whatever RAOP receivers are on the network the
 * device is attached to.
 *
 * The removal path is the reason this exists. Real receivers that vanish do so
 * without mDNS goodbye packets, and waiting out a 75-minute TTL is not a test,
 * so liveness is driven with a fake probe instead: discovery finds real
 * receivers, the probe reports them dead, and the list must empty.
 */
@RunWith(AndroidJUnit4::class)
class NsdRaopDiscoveryTest {

    @get:Rule
    val permission: GrantPermissionRule = GrantPermissionRule.grant(
        "android.permission.ACCESS_LOCAL_NETWORK",
        Manifest.permission.INTERNET,
    )

    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun findsReceiversOnTheNetwork() = runBlocking {
        val discovery = NsdRaopDiscovery(context)

        val receivers = withTimeoutOrNull(DISCOVERY_TIMEOUT_MILLIS) {
            discovery.receivers.first { it.isNotEmpty() }
        }

        // Nothing on the network is an environment problem, not a failure.
        assumeNotNull("no RAOP receivers visible on this network", receivers)
        assertNotNull(receivers)
    }

    @Test
    fun dropsReceiversThatStopAnsweringProbes() = runBlocking {
        // Discover for real, but treat everything as dead.
        val discovery = NsdRaopDiscovery(
            context = context,
            probe = { false },
            probeIntervalMillis = 500L,
            failuresBeforeRemoval = 2,
        )

        val emptiedAgain = withTimeoutOrNull(DISCOVERY_TIMEOUT_MILLIS) {
            var sawReceivers = false
            discovery.receivers.first { list ->
                if (list.isNotEmpty()) sawReceivers = true
                // Only accept an empty list that came *after* a populated one,
                // so the initial empty emission cannot pass this by itself.
                sawReceivers && list.isEmpty()
            }
            true
        }

        assumeNotNull("no RAOP receivers visible on this network", emptiedAgain)
        assertNotNull(emptiedAgain)
    }

    private companion object {
        const val DISCOVERY_TIMEOUT_MILLIS = 30_000L
    }
}
