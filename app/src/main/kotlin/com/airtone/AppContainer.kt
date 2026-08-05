package com.airtone

import android.content.Context
import com.airtone.discovery.NsdRaopDiscovery
import com.airtone.discovery.RaopDiscovery
import com.airtone.settings.AirToneSettings
import com.airtone.streaming.LocalPlaybackSilencer
import com.airtone.streaming.StreamingController

/**
 * Manual dependency container.
 *
 * The object graph is a handful of process-wide singletons, so constructor
 * injection by hand is cheaper than wiring Hilt and coupling the build to KSP's
 * Kotlin version matrix. Revisit if this grows past a screenful.
 */
class AppContainer(context: Context) {
    private val appContext = context.applicationContext

    val discovery: RaopDiscovery by lazy { NsdRaopDiscovery(appContext) }

    val streaming: StreamingController by lazy { StreamingController(appContext) }

    val settings: AirToneSettings by lazy { AirToneSettings(appContext) }

    val silencer: LocalPlaybackSilencer by lazy { LocalPlaybackSilencer(appContext) }
}
