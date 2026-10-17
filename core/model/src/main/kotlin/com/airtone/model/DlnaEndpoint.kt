package com.airtone.model

import java.net.URI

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
    val port: Int get() = URI(avTransportUrl).port.takeIf { it > 0 } ?: 80
}
