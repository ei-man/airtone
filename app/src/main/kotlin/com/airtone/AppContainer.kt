package com.airtone

import android.content.Context
import android.content.pm.ApplicationInfo
import android.os.Build
import android.util.Log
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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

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
                ) { receivers, protocols, nicknames ->
                    receivers
                        .map { it.withProtocol(protocols[it.id]).withNickname(nicknames[it.id]) }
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

    private val pendingVolumeWrites = MutableStateFlow<Map<String, Int>>(emptyMap())

    @OptIn(FlowPreview::class)
    val streaming: StreamingController by lazy {
        StreamingController(appContext).also { controller ->
            controller.persistVolume = { id, level ->
                pendingVolumeWrites.update { it + (id to level) }
            }
            scope.launch {
                pendingVolumeWrites
                    .debounce(VOLUME_SAVE_DEBOUNCE_MILLIS)
                    .collect {
                        val batch = pendingVolumeWrites.getAndUpdate { emptyMap() }
                        if (batch.isNotEmpty()) settings.setReceiverVolumes(batch)
                    }
            }
            // Merged under what's there, so a slider moved meanwhile wins.
            scope.launch { controller.seedVolumes(settings.receiverVolumes.first()) }
        }
    }

    private companion object {
        const val VOLUME_SAVE_DEBOUNCE_MILLIS = 300L
    }

    val settings: AirToneSettings by lazy { AirToneSettings(appContext) }

    fun reportTile(added: Boolean) {
        scope.launch { settings.setTileAdded(added) }
    }

    val passwords: PasswordVault by lazy { PasswordVault(appContext) }
}
