package com.airtone.model

import java.net.URL

/**
 * A UPnP MediaRenderer's control endpoints. [udn] is the renderer's own, not
 * the root device's.
 */
data class DlnaEndpoint(
    val udn: String,
    val descriptionUrl: String,
    val avTransportUrl: String,
    val renderingControlUrl: String?,
    val model: String?,
    val manufacturer: String?,
) {
    /** The port the control server listens on; what a reachability probe should try. */
    val port: Int
        get() = runCatching { URL(avTransportUrl) }
            // URL rather than URI: UPnP control paths often include unescaped `{uuid}` braces.
            .map { url -> url.port.takeIf { it > 0 } ?: url.defaultPort.takeIf { it > 0 } }
            .getOrNull() ?: 80
}
