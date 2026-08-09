package com.airtone

import android.content.Context
import android.util.Log
import com.airtone.discovery.NsdRaopDiscovery
import com.airtone.discovery.RaopDiscovery
import com.airtone.log.LogCategory
import com.airtone.log.ProtocolLog
import com.airtone.settings.AirToneSettings
import com.airtone.settings.PasswordVault
import com.airtone.streaming.LocalPlaybackSilencer
import com.airtone.streaming.StreamingController
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * Manual dependency container.
 *
 * The object graph is a handful of process-wide singletons, so constructor
 * injection by hand is cheaper than wiring Hilt and coupling the build to KSP's
 * Kotlin version matrix. Revisit if this grows past a screenful.
 */
class AppContainer(context: Context) {
    private val appContext = context.applicationContext

    /**
     * Session history, kept for the log view and export.
     *
     * Mirrored to logcat under a single tag so `adb logcat -s AirTone:V` still
     * shows everything during development — the on-device log is an addition to
     * that workflow, not a replacement for it.
     */
    val protocolLog = ProtocolLog(
        // Internal storage: the record is private to the app until the user
        // exports it somewhere themselves.
        directory = File(appContext.filesDir, "logs"),
        mirror = { Log.i("AirTone", "${it.category} ${it.message}") },
    )

    val discovery: RaopDiscovery by lazy {
        NsdRaopDiscovery(appContext, log = protocolLog.sinkFor(LogCategory.MDNS))
    }

    /**
     * Whatever has to outlive a screen but not the process. Never cancelled:
     * the container lives as long as the app does.
     */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    val streaming: StreamingController by lazy {
        StreamingController(appContext).also { controller ->
            controller.persistVolume = { id, level ->
                scope.launch { settings.setReceiverVolume(id, level) }
            }
            // Seeded after the hook is installed, and merged under whatever is
            // already there, so a slider touched during this first disk read
            // wins over the value it is being told about.
            scope.launch { controller.seedVolumes(settings.receiverVolumes.first()) }
        }
    }

    val settings: AirToneSettings by lazy { AirToneSettings(appContext) }

    /** Receiver passwords, encrypted under an Android Keystore key. */
    val passwords: PasswordVault by lazy { PasswordVault(appContext) }

    val silencer: LocalPlaybackSilencer by lazy { LocalPlaybackSilencer(appContext) }
}
