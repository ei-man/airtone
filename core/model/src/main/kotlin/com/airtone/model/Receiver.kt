package com.airtone.model

/**
 * A discovered AirPlay receiver.
 *
 * [id] is the raw mDNS service name (`<MAC>@<Friendly Name>`) and is stable
 * across address changes, so it survives the receiver moving to a new IP after
 * a DHCP lease renewal or an access-point roam. [displayName] is the same
 * string with the MAC prefix stripped for presentation.
 */
data class Receiver(
    val id: String,
    val displayName: String,
    val host: String,
    val port: Int,
    val capabilities: Capabilities,
    val lastSeenAtMillis: Long,
) {
    val hardwareAddress: String? = id.substringBefore('@', "").takeIf { it.length == 12 }

    /** Guessed from the model and the name; see [ReceiverKind]. */
    val kind: ReceiverKind = ReceiverKind.infer(capabilities.model, displayName)

    companion object {
        /** Strips the `<MAC>@` prefix mDNS service names carry. */
        fun displayNameFrom(serviceName: String): String =
            serviceName.substringAfter('@', serviceName).ifBlank { serviceName }
    }
}
