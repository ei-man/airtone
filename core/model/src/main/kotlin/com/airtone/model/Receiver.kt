package com.airtone.model

/**
 * A discovered receiver, reachable over one or both of [Protocol].
 *
 * [id] is the raw mDNS service name (`<MAC>@<Friendly Name>`) when the receiver
 * speaks AirPlay, which is stable across address changes, so it survives the
 * receiver moving to a new IP after a DHCP lease renewal or an access-point
 * roam. A DLNA-only receiver is identified by its renderer's UDN instead.
 * [displayName] is the name with any MAC prefix stripped for presentation.
 *
 * [port] is the RAOP port, 0 when the receiver only speaks DLNA. [dlna] is the
 * renderer found at the same address, if any. [preferredProtocol] is the
 * user's choice, honoured when the receiver offers it; see [protocol].
 */
data class Receiver(
    val id: String,
    val displayName: String,
    val host: String,
    val port: Int,
    val capabilities: Capabilities,
    val lastSeenAtMillis: Long,
    val dlna: DlnaEndpoint? = null,
    val preferredProtocol: Protocol = Protocol.AIRPLAY,
) {
    val hardwareAddress: String? = id.substringBefore('@', "").takeIf { it.length == 12 }

    val protocols: Set<Protocol> = buildSet {
        if (port > 0 || dlna == null) add(Protocol.AIRPLAY)
        if (dlna != null) add(Protocol.DLNA)
    }

    /** The protocol streaming will use: the preferred one, or the only one. */
    val protocol: Protocol =
        if (preferredProtocol in protocols) preferredProtocol else protocols.first()

    /** Guessed from the model and the name; see [ReceiverKind]. */
    val kind: ReceiverKind = ReceiverKind.infer(capabilities.model ?: dlna?.model, displayName)

    val model: String? get() = capabilities.model ?: dlna?.model

    val requiresPassword: Boolean
        get() = protocol == Protocol.AIRPLAY && capabilities.requiresPassword

    /** Why this receiver cannot be streamed to over [protocol], or null if it can. */
    val unsupportedReason: String?
        get() = if (protocol == Protocol.AIRPLAY) capabilities.unsupportedReason else null

    val isSupported: Boolean get() = unsupportedReason == null

    /** The rate a group started from this receiver streams at. */
    val preferredSampleRate: Int
        get() = if (protocol == Protocol.AIRPLAY) capabilities.sampleRate else Capabilities.DEFAULT_SAMPLE_RATE

    /** DLNA takes whatever the group runs at; RAOP receivers fix their rate. */
    fun canStreamAt(sampleRate: Int): Boolean =
        protocol == Protocol.DLNA || capabilities.sampleRate == sampleRate

    /** The format a session will try first; DLNA carries PCM only. */
    val defaultCodec: AudioCodec
        get() = if (protocol == Protocol.AIRPLAY) capabilities.preferredCodec ?: AudioCodec.PCM else AudioCodec.PCM

    /** What the wire will carry, for the format line. */
    val formatLabel: String
        get() = when (protocol) {
            Protocol.AIRPLAY -> capabilities.preferredCodec?.displayName ?: "No lossless format"
            Protocol.DLNA -> AudioCodec.PCM.displayName
        }

    fun withProtocol(choice: Protocol?): Receiver =
        if (choice == null || choice == preferredProtocol) this else copy(preferredProtocol = choice)

    companion object {
        /** Strips the `<MAC>@` prefix mDNS service names carry. */
        fun displayNameFrom(serviceName: String): String =
            serviceName.substringAfter('@', serviceName).ifBlank { serviceName }
    }
}
