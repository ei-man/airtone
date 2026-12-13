package com.airtone

import android.content.Context
import android.content.pm.ApplicationInfo
import android.net.Uri
import android.os.Build
import android.util.Log
import android.widget.Toast
import com.airtone.capture.CaptureSource
import com.airtone.access.AccessStore
import com.airtone.discovery.MdnsRaopDiscovery
import com.airtone.discovery.MergedDiscovery
import com.airtone.discovery.NsdRaopDiscovery
import com.airtone.discovery.ReceiverDiscovery
import com.airtone.discovery.SsdpDiscovery
import com.airtone.log.LogCategory
import com.airtone.log.ProtocolLog
import com.airtone.model.Receiver
import com.airtone.settings.AirToneSettings
import com.airtone.settings.PasswordVault
import com.airtone.streaming.StreamingController
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Manual dependency container: a handful of singletons doesn't justify Hilt. */
class AppContainer(context: Context) {
    private val appContext = context.applicationContext

    /** Session history, mirrored to logcat under one tag (`adb logcat -s AirTone:V`). */
    val protocolLog = ProtocolLog(
        // Private until the user exports it.
        directory = File(appContext.filesDir, "logs"),
        mirror = { Log.i("AirTone", "${it.category} ${it.message}") },
    )

    /**
     * Every receiver on the network, AirPlay and DLNA merged by address, each
     * carrying the protocol and nickname the user chose for it.
     */
    val discovery: ReceiverDiscovery by lazy {
        val merged = MergedDiscovery(
            airplay = airPlayDiscovery(),
            dlna = SsdpDiscovery(log = protocolLog.sinkFor(LogCategory.SSDP)),
        )
        object : ReceiverDiscovery {
            override val receivers: Flow<List<Receiver>> =
                combine(
                    merged.receivers,
                    settings.receiverProtocols,
                    settings.receiverNicknames,
                    settings.hiddenSpeakers,
                ) { receivers, protocols, nicknames, hidden ->
                    val hiddenIds = hidden.keys + hidden.values.mapNotNull { it.udn }
                    receivers
                        .filterNot { it.id in hiddenIds || it.dlna?.udn in hiddenIds }
                        .map { receiver ->
                            receiver.withProtocol(receiver.savedValue(protocols))
                                .withNickname(receiver.savedValue(nicknames)?.ifBlank { null })
                        }
                        .sortedBy { it.displayName.lowercase() }
                }.distinctUntilChanged()

            override suspend fun refresh() = merged.refresh()
        }
    }

    private fun airPlayDiscovery(): ReceiverDiscovery {
        val log = protocolLog.sinkFor(LogCategory.MDNS)
        return if (Build.VERSION.SDK_INT >= 34 && !forcesOwnLookup()) {
            NsdRaopDiscovery(appContext, log = log)
        } else {
            MdnsRaopDiscovery(log = log)
        }
    }

    /** Debug builds only, to try the older path on a new phone; see AGENTS.md. */
    private fun forcesOwnLookup(): Boolean =
        appContext.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0 &&
            File(appContext.filesDir, "force_own_lookup").exists()

    /** For work that outlives a screen; never cancelled. */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** Eagerly constructed so DataStore snapshots warm up before the first UI frame. */
    val settings = AirToneSettings(appContext)

    val passwords: PasswordVault by lazy { PasswordVault(appContext) }

    val volumesSeeded = CompletableDeferred<Unit>()

    private val pendingVolumeWrites = mutableMapOf<String, Int>()
    private val pendingVolumesLock = Any()
    private val volumeWriteTriggers = Channel<Unit>(Channel.CONFLATED)

    @OptIn(FlowPreview::class)
    val streaming: StreamingController = StreamingController(appContext).also { controller ->
        scope.launch {
            if (!settings.hasPlayed.first()) {
                controller.state.first { it.streamingReceivers.isNotEmpty() }
                settings.markPlayed()
            }
        }
        controller.persistVolume = { id, level ->
            synchronized(pendingVolumesLock) { pendingVolumeWrites[id] = level }
            volumeWriteTriggers.trySend(Unit)
        }
        scope.launch {
            // Drain from a separate map rather than updating a StateFlow so clearing never re-triggers debounce.
            volumeWriteTriggers.receiveAsFlow()
                .debounce(VOLUME_SAVE_DEBOUNCE_MILLIS)
                .collect {
                    val batch = synchronized(pendingVolumesLock) {
                        pendingVolumeWrites.toMap().also { pendingVolumeWrites.clear() }
                    }
                    if (batch.isNotEmpty()) {
                        runCatching { settings.setReceiverVolumes(batch) }
                            .onFailure { Log.w("AirTone", "could not save speaker volumes", it) }
                    }
                }
        }
        // Merged under what's there, so a slider moved meanwhile wins.
        scope.launch {
            try {
                runCatching { controller.seedVolumes(settings.receiverVolumes.first()) }
                    .onFailure { Log.w("AirTone", "could not read saved speaker volumes", it) }
            } finally {
                volumesSeeded.complete(Unit)
            }
        }
    }

    val accessStore by lazy { AccessStore(appContext, streaming.state) }

    suspend fun selectCaptureSource(source: CaptureSource): Boolean {
        if (!streaming.changeSource(source)) return false
        // The Quick Settings panel can close as soon as the user picks a source.
        withContext(NonCancellable) { settings.setCaptureSource(source) }
        return true
    }

    fun reportTile(added: Boolean) {
        scope.launch { settings.setTileAdded(added) }
    }

    /** Writes the full log off the UI thread so rotating or leaving Settings does not abort it. */
    fun exportLog(uri: Uri) {
        scope.launch {
            val exported = runCatching {
                val stream = appContext.contentResolver.openOutputStream(uri)
                    ?: error("could not open output stream")
                stream.use { protocolLog.writeTo(it) }
            }.onFailure { Log.w("AirTone", "log export failed", it) }.isSuccess
            if (!exported) {
                withContext(Dispatchers.Main) {
                    Toast.makeText(appContext, "Could not save log", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private companion object {
        const val VOLUME_SAVE_DEBOUNCE_MILLIS = 300L
    }
}
