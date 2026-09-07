package com.airtone.discovery

import android.content.Context
import android.net.Network
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import com.airtone.model.Receiver
import com.airtone.model.TxtRecordParser
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.shareIn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.net.Inet4Address
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import kotlin.coroutines.coroutineContext

/**
 * Discovery backed by the platform's mDNS responder.
 *
 * `registerServiceInfoCallback` (API 34+) is used rather than the deprecated
 * one-shot `resolveService`, because it keeps delivering updates for the life
 * of the registration: a receiver that changes its TXT record -- or its address
 * after a DHCP renewal or access-point roam -- is reflected without a rescan.
 * Sharing the system responder also avoids holding a `MulticastLock`, which
 * matters for battery over long sessions.
 */
class NsdRaopDiscovery(
    context: Context,
    private val probe: ReachabilityProbe = TcpReachabilityProbe(),
    private val probeIntervalMillis: Long = PROBE_INTERVAL_MILLIS,
    private val failuresBeforeRemoval: Int = LivenessTracker.DEFAULT_FAILURES_BEFORE_REMOVAL,
    /** Defaults to discarding: the tests do not need a log. */
    private val log: (String) -> Unit = {},
) : ReceiverDiscovery {

    private val nsdManager =
        context.applicationContext.getSystemService(Context.NSD_SERVICE) as NsdManager

    /**
     * Hosts the shared discovery. Process-lifetime because this class is a
     * process-wide singleton; nothing runs in it unless something is collecting.
     */
    private val sharingScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /**
     * Cuts the wait between probe rounds short. Conflated because two pulls in
     * a row still only mean "probe now".
     */
    private val probeNow = Channel<Unit>(Channel.CONFLATED)

    /** Counted up after every probe round, which is how [refresh] knows one ran. */
    private val rounds = MutableStateFlow(0L)

    override val receivers: Flow<List<Receiver>> = callbackFlow {
        // Every callback and every mutation of `found` runs on this single
        // thread, which is what makes the map safe without synchronisation.
        //
        // DiscardPolicy is load-bearing, not a detail. stopServiceDiscovery and
        // unregisterServiceInfoCallback are asynchronous: the platform confirms
        // them by posting onDiscoveryStopped / onServiceInfoCallbackUnregistered
        // back to this same executor, which can happen after teardown has shut
        // it down. Executors.newSingleThreadExecutor uses AbortPolicy, so those
        // late posts throw RejectedExecutionException on NsdManager's internal
        // handler thread and take the process with them. Discarding them is
        // correct -- by then we no longer care what they say.
        val executor = ThreadPoolExecutor(
            /* corePoolSize = */ 1,
            /* maximumPoolSize = */ 1,
            /* keepAliveTime = */ 0L,
            TimeUnit.MILLISECONDS,
            LinkedBlockingQueue(),
            { r -> Thread(r, "raop-discovery") },
            ThreadPoolExecutor.DiscardPolicy(),
        )
        val stateDispatcher = executor.asCoroutineDispatcher()
        val found = LinkedHashMap<String, Receiver>()
        val serviceCallbacks = HashMap<String, NsdManager.ServiceInfoCallback>()
        val liveness = LivenessTracker(failuresBeforeRemoval)

        fun publish() {
            trySend(found.values.sortedBy { it.displayName.lowercase() })
        }

        fun stopTracking(serviceName: String) {
            serviceCallbacks.remove(serviceName)?.let { callback ->
                // Throws if the callback is already unregistered, which races
                // with the service disappearing on its own.
                runCatching { nsdManager.unregisterServiceInfoCallback(callback) }
            }
            liveness.forget(serviceName)
            if (found.remove(serviceName) != null) {
                log("removed $serviceName")
                publish()
            }
        }

        fun track(service: NsdServiceInfo) {
            val serviceName = service.serviceName
            if (serviceCallbacks.containsKey(serviceName)) return

            val callback = object : NsdManager.ServiceInfoCallback {
                override fun onServiceUpdated(info: NsdServiceInfo) {
                    val receiver = info.toReceiver()
                    if (receiver == null) {
                        log("ignoring $serviceName: no usable address or port")
                        return
                    }
                    // A fresh advertisement is proof of life; forget any
                    // probe failures accumulated against the old address.
                    liveness.forget(serviceName)
                    found[serviceName] = receiver
                    publish()
                }

                override fun onServiceLost() = stopTracking(serviceName)

                override fun onServiceInfoCallbackUnregistered() = Unit

                override fun onServiceInfoCallbackRegistrationFailed(errorCode: Int) {
                    log("callback registration failed for $serviceName: $errorCode")
                    stopTracking(serviceName)
                }
            }

            serviceCallbacks[serviceName] = callback
            runCatching {
                nsdManager.registerServiceInfoCallback(service, executor, callback)
            }.onFailure {
                log("could not track $serviceName: ${it.message}")
                serviceCallbacks.remove(serviceName)
            }
        }

        // Replaced on every start: a listener that failed to start is done with.
        var discoveryListener: NsdManager.DiscoveryListener? = null

        fun startDiscovery() {
            val listener = object : NsdManager.DiscoveryListener {
                override fun onDiscoveryStarted(serviceType: String) {
                    log("discovery started for $serviceType")
                }

                override fun onServiceFound(service: NsdServiceInfo) {
                    executor.execute { track(service) }
                }

                override fun onServiceLost(service: NsdServiceInfo) {
                    executor.execute { stopTracking(service.serviceName) }
                }

                override fun onDiscoveryStopped(serviceType: String) {
                    log("discovery stopped for $serviceType")
                }

                /**
                 * Not fatal. Closing the flow with an exception would fail the
                 * sharing coroutine -- a `shareIn` subscriber is never handed the
                 * error -- and an unhandled failure there takes the process down.
                 * The platform's reasons are transient (an internal error, or the
                 * per-app listener limit while stale ones drain), so try again.
                 */
                override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                    log("could not start discovery (error $errorCode); retrying")
                    discoveryListener = null
                    launch(stateDispatcher) {
                        delay(START_RETRY_MILLIS)
                        startDiscovery()
                    }
                }

                override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {
                    log("stop discovery failed: $errorCode")
                }
            }
            discoveryListener = listener

            // Passing a null Network means "all networks". There is no
            // (String, int, Executor, Listener) overload, so this is the only way
            // to keep callbacks off the main thread.
            nsdManager.discoverServices(
                ReceiverDiscovery.RAOP_SERVICE_TYPE,
                NsdManager.PROTOCOL_DNS_SD,
                null as Network?,
                executor,
                listener,
            )
        }

        // Emit an empty list immediately so the UI can distinguish "searching"
        // from "nothing found yet" without waiting on the first callback.
        publish()

        // mDNS alone cannot retire a receiver that vanished abruptly. A device
        // that loses power never sends goodbye packets, so its records sit in
        // the resolver cache until their TTL expires -- 75 minutes for a
        // typical RAOP PTR record. Verified: after a Sonos was unplugged, both
        // NsdManager and avahi kept listing it. So liveness is checked
        // directly.
        //
        // The probe is a bare TCP connect to the RAOP port, which is exactly
        // the socket streaming would open, making it a truthful availability
        // signal -- and unlike ICMP it is not silently dropped by receivers.
        // It is opened and closed without sending anything, so it does not
        // disturb a receiver that is busy serving another sender.
        //
        // Cost is bounded: this loop runs only while the flow is collected,
        // and a handful of connects per interval is negligible next to the
        // audio stream itself.
        val probeJob = launch(stateDispatcher) {
            while (coroutineContext.isActive) {
                withTimeoutOrNull(probeIntervalMillis) { probeNow.receive() }

                val candidates = found.values.toList()
                if (candidates.isNotEmpty()) {
                    // Probing suspends on IO; results come back here, on the
                    // state thread, so touching the maps stays safe.
                    val results = candidates.map { it.id to probe.isReachable(it) }

                    var unreachableCount = 0
                    for ((id, reachable) in results) {
                        if (!reachable) unreachableCount++
                        if (liveness.record(id, reachable)) {
                            log("$id failed $failuresBeforeRemoval probes, dropping")
                            stopTracking(id)
                        }
                    }
                    log("probed ${results.size}, unreachable $unreachableCount")
                }
                // Counted even with nothing to probe, so that a refresh over an
                // empty list returns instead of waiting out its timeout.
                rounds.value++
            }
        }

        startDiscovery()

        awaitClose {
            // Cancel before shutting the executor down: the probe loop runs on
            // it and would otherwise be rejected mid-flight.
            probeJob.cancel()
            discoveryListener?.let { runCatching { nsdManager.stopServiceDiscovery(it) } }
            serviceCallbacks.values.forEach { callback ->
                runCatching { nsdManager.unregisterServiceInfoCallback(callback) }
            }
            serviceCallbacks.clear()
            executor.shutdown()
        }
    }
        // Only the newest list matters, and dropping an intermediate snapshot
        // is harmless -- unlike trySend silently failing on a full buffer.
        .conflate()
        .distinctUntilChanged()
        // One platform discovery no matter how many collectors there are. The
        // receiver list and the switch dialog can be on screen together, and
        // without this each would start its own scan and its own probe loop --
        // twice the radio wakeups for identical results.
        //
        // replay = 1 also means a screen opening onto an already-running
        // discovery gets the current list immediately instead of showing
        // "looking for receivers" for a beat.
        .shareIn(
            scope = sharingScope,
            // Outliving the last collector by a few seconds covers a
            // configuration change or a hop between screens without tearing
            // the platform discovery down and starting it again.
            started = SharingStarted.WhileSubscribed(stopTimeoutMillis = 5_000),
            replay = 1,
        )

    /**
     * Probes every known receiver now.
     *
     * This is all a pull can usefully do here: `NsdManager` browses
     * continuously and reports an arrival within a second of the receiver
     * advertising itself, so there is no query to repeat. What is worth
     * hurrying is the other direction -- a receiver switched off seconds ago
     * still sits in the resolver cache, and only a probe retires it.
     */
    override suspend fun refresh() {
        val before = rounds.value
        probeNow.trySend(Unit)
        withTimeoutOrNull(ReceiverDiscovery.REFRESH_TIMEOUT_MILLIS) {
            rounds.first { it != before }
        }
    }

    companion object {

        /**
         * How often each known receiver is checked for liveness. With the
         * default two-failure threshold a dead receiver disappears within
         * roughly 20-30 s, versus the 75 minutes mDNS TTL would take.
         */
        const val PROBE_INTERVAL_MILLIS = 10_000L

        const val START_RETRY_MILLIS = 3_000L
    }
}

/**
 * Converts a resolved service into a [Receiver], or null when it lacks a
 * usable address or port.
 */
private fun NsdServiceInfo.toReceiver(): Receiver? {
    if (port <= 0) return null

    // Prefer IPv4: RAOP receivers universally accept it, whereas IPv6 support
    // varies and link-local addresses need a scope id we would have to carry
    // through the whole RTSP/RTP stack.
    val address = hostAddresses.firstOrNull { it is Inet4Address }
        ?: hostAddresses.firstOrNull()
        ?: return null

    val txt = attributes.mapValues { (_, value) ->
        value?.toString(Charsets.UTF_8).orEmpty()
    }

    return Receiver(
        id = serviceName,
        displayName = Receiver.displayNameFrom(serviceName),
        host = address.hostAddress ?: return null,
        port = port,
        capabilities = TxtRecordParser.parse(txt),
        lastSeenAtMillis = System.currentTimeMillis(),
    )
}
