package com.airtone.discovery

import android.annotation.SuppressLint
import android.content.Context
import android.net.Network
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import com.airtone.model.Receiver
import com.airtone.model.TxtRecordParser
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.coroutineScope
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
import kotlin.coroutines.coroutineContext

/**
 * Discovery backed by the platform's mDNS responder, which needs no
 * `MulticastLock`. `registerServiceInfoCallback` keeps delivering TXT and
 * address changes, unlike the one-shot `resolveService`.
 */
@SuppressLint("NewApi") // Android 14 and up: AppContainer picks MdnsRaopDiscovery below it.
class NsdRaopDiscovery(
    context: Context,
    private val probe: ReachabilityProbe = TcpReachabilityProbe(),
    private val probeIntervalMillis: Long = PROBE_INTERVAL_MILLIS,
    private val failuresBeforeRemoval: Int = LivenessTracker.DEFAULT_FAILURES_BEFORE_REMOVAL,
    private val log: (String) -> Unit = {},
) : ReceiverDiscovery {

    private val nsdManager =
        context.applicationContext.getSystemService(Context.NSD_SERVICE) as NsdManager

    /** Hosts the shared discovery; idle unless something is collecting. */
    private val sharingScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /** Cuts the wait between probe rounds short. */
    private val probeNow = Channel<Unit>(Channel.CONFLATED)

    /** Counts started and completed probe rounds, so [refresh] waits for a fresh round. */
    private val startedRounds = MutableStateFlow(0L)
    private val completedRounds = MutableStateFlow(0L)

    override val receivers: Flow<List<Receiver>> = callbackFlow {
        // Every callback, coroutine and change to `found` runs here, one at a
        // time. It is never shut down: the platform confirms a stop by posting
        // back after the flow has closed, and a probe cut off mid-connect must
        // be able to resume here to finish. A shut-down executor that dropped
        // that resumption left the flow unable to complete, so discovery never
        // restarted while the app ran.
        val stateDispatcher = Dispatchers.Default.limitedParallelism(1, "raop-discovery")
        val executor = stateDispatcher.asExecutor()
        // Callbacks the platform delivers after close must not track anything.
        var closed = false
        val found = LinkedHashMap<String, Receiver>()
        val serviceCallbacks = HashMap<String, NsdManager.ServiceInfoCallback>()
        val liveness = LivenessTracker(failuresBeforeRemoval)

        fun publish() {
            trySend(found.values.sortedBy { it.displayName.lowercase() })
        }

        fun evictUnreachable(serviceName: String) {
            liveness.forget(serviceName)
            if (found.remove(serviceName) != null) {
                log("removed $serviceName")
                publish()
            }
        }

        fun stopTracking(serviceName: String) {
            serviceCallbacks.remove(serviceName)?.let { callback ->
                // Throws if the service already went away on its own.
                runCatching { nsdManager.unregisterServiceInfoCallback(callback) }
            }
            evictUnreachable(serviceName)
        }

        fun track(service: NsdServiceInfo) {
            val serviceName = service.serviceName
            if (closed || serviceCallbacks.containsKey(serviceName)) return

            val callback = object : NsdManager.ServiceInfoCallback {
                override fun onServiceUpdated(info: NsdServiceInfo) {
                    if (closed) return
                    val receiver = info.toReceiver()
                    if (receiver == null) {
                        log("ignoring $serviceName: no usable address or port")
                        return
                    }
                    // A fresh advertisement is proof of life.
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
        var retryJob: Job? = null
        lateinit var startDiscovery: () -> Unit

        fun scheduleRetry() {
            retryJob?.cancel()
            retryJob = launch(stateDispatcher) {
                delay(START_RETRY_MILLIS)
                if (!closed) startDiscovery()
            }
        }

        startDiscovery = {
            val listener = object : NsdManager.DiscoveryListener {
                override fun onDiscoveryStarted(serviceType: String) {
                    log("discovery started for $serviceType")
                }

                override fun onServiceFound(service: NsdServiceInfo) {
                    if (closed || discoveryListener !== this) return
                    track(service)
                }

                override fun onServiceLost(service: NsdServiceInfo) {
                    if (closed || discoveryListener !== this) return
                    stopTracking(service.serviceName)
                }

                override fun onDiscoveryStopped(serviceType: String) {
                    log("discovery stopped for $serviceType")
                }

                /**
                 * Retried, not fatal: the reasons are transient, and failing the
                 * flow would fail the `shareIn` coroutine and the process with it.
                 */
                override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                    log("could not start discovery (error $errorCode); retrying")
                    if (closed || discoveryListener !== this) return
                    discoveryListener = null
                    scheduleRetry()
                }

                override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {
                    log("stop discovery failed: $errorCode")
                }
            }
            discoveryListener = listener

            // Null Network means all networks; the only overload taking an Executor.
            runCatching {
                nsdManager.discoverServices(
                    ReceiverDiscovery.RAOP_SERVICE_TYPE,
                    NsdManager.PROTOCOL_DNS_SD,
                    null as Network?,
                    executor,
                    listener,
                )
            }.onFailure {
                log("discoverServices threw (${it.message}); retrying")
                if (discoveryListener === listener) discoveryListener = null
                scheduleRetry()
            }
        }

        fun restartDiscovery() {
            if (closed) return
            retryJob?.cancel()
            retryJob = null
            discoveryListener?.let { listener ->
                discoveryListener = null
                runCatching { nsdManager.stopServiceDiscovery(listener) }
            }
            startDiscovery()
        }

        publish()

        // A receiver that loses power sends no goodbye, and mDNS caches it for
        // its TTL (75 minutes for a typical PTR). So probe it: a bare TCP
        // connect to the RAOP port, sending nothing, so a busy receiver isn't
        // disturbed. Runs only while the flow is collected.
        launch(stateDispatcher) {
            while (coroutineContext.isActive) {
                val manual = withTimeoutOrNull(probeIntervalMillis) {
                    probeNow.receive()
                    true
                } ?: false

                val roundStartNanos = System.nanoTime()
                if (manual) restartDiscovery()
                startedRounds.value++

                val candidates = found.values.toList()
                if (candidates.isNotEmpty()) {
                    // Probed concurrently so several offline speakers fit well inside REFRESH_TIMEOUT_MILLIS.
                    val results = coroutineScope {
                        candidates.map { candidate ->
                            async { candidate to probe.isReachable(candidate) }
                        }.awaitAll()
                    }

                    var unreachableCount = 0
                    for ((candidate, reachable) in results) {
                        if (!reachable) unreachableCount++
                        // Skip recording if a fresh update arrived while the TCP probe was in flight.
                        if (found[candidate.id] !== candidate) continue
                        if (liveness.record(candidate.id, reachable)) {
                            log("${candidate.id} failed $failuresBeforeRemoval probes, dropping")
                            // Keep ServiceInfoCallback registered: Android's DiscoveryListener caches
                            // dead PTR records for 75 min and won't re-fire onServiceFound on power-on.
                            evictUnreachable(candidate.id)
                        }
                    }
                    log("probed ${results.size}, unreachable $unreachableCount")
                }
                if (manual) {
                    val elapsedMillis = (System.nanoTime() - roundStartNanos) / 1_000_000L
                    val remaining = RESCAN_SETTLE_MILLIS - elapsedMillis
                    if (remaining > 0) delay(remaining)
                }
                completedRounds.value++
            }
        }

        startDiscovery()

        awaitClose {
            // On the state dispatcher, after anything already queued there.
            executor.execute {
                closed = true
                retryJob?.cancel()
                retryJob = null
                discoveryListener?.let { runCatching { nsdManager.stopServiceDiscovery(it) } }
                discoveryListener = null
                serviceCallbacks.values.forEach { callback ->
                    runCatching { nsdManager.unregisterServiceInfoCallback(callback) }
                }
                serviceCallbacks.clear()
            }
        }
    }
        .conflate()
        .distinctUntilChanged()
        // One platform discovery however many screens collect it; replay = 1
        // gives a new one the current list at once, expiring immediately on idle
        // so background reconnects do not read a stale pre-sleep IP.
        .shareIn(
            scope = sharingScope,
            // Survives a configuration change or a hop between screens.
            started = SharingStarted.WhileSubscribed(stopTimeoutMillis = 5_000, replayExpirationMillis = 0),
            replay = 1,
        )

    /**
     * Restarts mDNS browsing and probes every known receiver now, so missed
     * arrivals and departed speakers both catch up right away.
     */
    override suspend fun refresh() {
        val target = startedRounds.value + 1
        probeNow.trySend(Unit)
        withTimeoutOrNull(ReceiverDiscovery.REFRESH_TIMEOUT_MILLIS) {
            completedRounds.first { it >= target }
        }
    }

    companion object {

        /** With two failures to remove, a dead receiver goes within 20-30 s. */
        const val PROBE_INTERVAL_MILLIS = 10_000L

        const val START_RETRY_MILLIS = 3_000L

        private const val RESCAN_SETTLE_MILLIS = 500L
    }
}

/**
 * Converts a resolved service into a [Receiver], or null when it lacks a
 * usable address or port.
 */
@SuppressLint("NewApi")
private fun NsdServiceInfo.toReceiver(): Receiver? {
    if (port <= 0) return null

    // IPv4: every RAOP receiver takes it, and link-local IPv6 needs a scope id.
    val address = hostAddresses.firstOrNull { it is Inet4Address }
        ?: hostAddresses.firstOrNull()
        ?: return null

    val txt = attributes.mapValues { (_, value) ->
        value?.toString(Charsets.UTF_8).orEmpty()
    }

    return Receiver(
        id = serviceName,
        name = Receiver.displayNameFrom(serviceName),
        host = address.hostAddress ?: return null,
        port = port,
        capabilities = TxtRecordParser.parse(txt),
    )
}
