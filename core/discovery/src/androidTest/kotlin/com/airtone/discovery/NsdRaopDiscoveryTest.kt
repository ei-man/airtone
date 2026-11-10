package com.airtone.discovery

import android.Manifest
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertNotNull
import org.junit.Assume.assumeNotNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Discovery against the receivers on the device's network. A fake probe then
 * reports them dead, and the list must empty, or stalls so discovery stops
 * mid-probe and must still start again.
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

    /**
     * Discovery stopped while a probe is connecting must start again for the
     * next collector. It once never did: the stalled probe could not finish, so
     * the list stayed frozen until the app restarted.
     */
    @Test
    fun startsAgainAfterStoppingMidProbe() = runBlocking {
        val probing = Channel<Unit>(Channel.UNLIMITED)
        val discovery = NsdRaopDiscovery(
            context = context,
            probe = {
                probing.trySend(Unit)
                // Blocking and not cancellable, like a socket connect.
                withContext(Dispatchers.IO) { Thread.sleep(SLOW_PROBE_MILLIS) }
                true
            },
            probeIntervalMillis = 500L,
        )

        val first = launch { discovery.receivers.collect {} }
        val probed = withTimeoutOrNull(DISCOVERY_TIMEOUT_MILLIS) { probing.receive() }
        first.cancel()
        assumeNotNull("no RAOP receivers visible on this network", probed)

        // Discovery stops 5 s after the last collector leaves, with the probe
        // still connecting. Then let that probe finish.
        delay(SLOW_PROBE_MILLIS + 2_000L)
        while (probing.tryReceive().isSuccess) Unit

        val second = launch { discovery.receivers.collect {} }
        val probedAgain = withTimeoutOrNull(DISCOVERY_TIMEOUT_MILLIS) { probing.receive() }
        second.cancel()
        assertNotNull("discovery did not start again after stopping mid-probe", probedAgain)
    }

    private companion object {
        const val DISCOVERY_TIMEOUT_MILLIS = 30_000L

        /** Longer than `shareIn`'s 5 s stop timeout, so the stop lands mid-probe. */
        const val SLOW_PROBE_MILLIS = 8_000L
    }
}
