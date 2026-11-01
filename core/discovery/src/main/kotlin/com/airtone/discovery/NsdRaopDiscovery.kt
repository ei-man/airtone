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

    /** Counts probe rounds, so [refresh] knows one ran. */
    private val rounds = MutableStateFlow(0L)

    override val receivers: Flow<List<Receiver>> = callbackFlow {
        // One thread for every callback and every change to `found`.
        //
        // DiscardPolicy matters: the platform confirms a stop by posting back
        // here, possibly after shutdown, and AbortPolicy's exception would kill
        // the process from NsdManager's thread.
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
                // Throws if the service already went away on its own.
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
                 * Retried, not fatal: the reasons are transient, and failing the
                 * flow would fail the `shareIn` coroutine and the process with it.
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

            // Null Network means all networks; the only overload taking an Executor.
            nsdManager.discoverServices(
                ReceiverDiscovery.RAOP_SERVICE_TYPE,
                NsdManager.PROTOCOL_DNS_SD,
                null as Network?,
                executor,
                listener,
            )
        }

        publish()

        // A receiver that loses power sends no goodbye, and mDNS caches it for
        // its TTL (75 minutes for a typical PTR). So probe it: a bare TCP
        // connect to the RAOP port, sending nothing, so a busy receiver isn't
        // disturbed. Runs only while the flow is collected.
        val probeJob = launch(stateDispatcher) {
            while (coroutineContext.isActive) {
                withTimeoutOrNull(probeIntervalMillis) { probeNow.receive() }

                val candidates = found.values.toList()
                if (candidates.isNotEmpty()) {
                    // Results land back on the state thread.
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
                // Even with nothing to probe, so a refresh doesn't wait out its timeout.
                rounds.value++
            }
        }

        startDiscovery()

        awaitClose {
            // Before the executor shuts down: the probe loop runs on it.
            probeJob.cancel()
            discoveryListener?.let { runCatching { nsdManager.stopServiceDiscovery(it) } }
            serviceCallbacks.values.forEach { callback ->
                runCatching { nsdManager.unregisterServiceInfoCallback(callback) }
            }
            serviceCallbacks.clear()
            executor.shutdown()
        }
    }
        .conflate()
        .distinctUntilChanged()
        // One platform discovery however many screens collect it; replay = 1
        // gives a new one the current list at once.
        .shareIn(
            scope = sharingScope,
            // Survives a configuration change or a hop between screens.
            started = SharingStarted.WhileSubscribed(stopTimeoutMillis = 5_000),
            replay = 1,
        )

    /**
     * Probes every known receiver now. Arrivals already show within a second;
     * departures need a probe.
     */
    override suspend fun refresh() {
        val before = rounds.value
        probeNow.trySend(Unit)
        withTimeoutOrNull(ReceiverDiscovery.REFRESH_TIMEOUT_MILLIS) {
            rounds.first { it != before }
        }
    }

    companion object {

        /** With two failures to remove, a dead receiver goes within 20-30 s. */
        const val PROBE_INTERVAL_MILLIS = 10_000L

        const val START_RETRY_MILLIS = 3_000L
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
        lastSeenAtMillis = System.currentTimeMillis(),
    )
}
