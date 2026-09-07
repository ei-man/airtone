package com.airtone.model

import java.net.URI

/**
 * A UPnP MediaRenderer's control endpoints, from its device description.
 * [udn] identifies the renderer device itself (the embedded one, on a Sonos or
 * a Denon), not the root that advertises it.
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
    val port: Int get() = URI(avTransportUrl).port.takeIf { it > 0 } ?: 80
}
