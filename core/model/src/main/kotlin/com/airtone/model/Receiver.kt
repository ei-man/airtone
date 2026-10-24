package com.airtone.model

/**
 * A discovered receiver, over one or both of [Protocol].
 *
 * [id] is the mDNS service name (`<MAC>@<Name>`), stable across address
 * changes, or the renderer's UDN for DLNA only. [port] is 0 for DLNA only.
 * [dlna] is a renderer at the same address. [preferredProtocol] is the user's
 * choice; see [protocol]. [name] is what the speaker advertises, [nickname] what
 * the user calls it.
 */
data class Receiver(
    val id: String,
    val name: String,
    val host: String,
    val port: Int,
    val capabilities: Capabilities,
    val lastSeenAtMillis: Long,
    val dlna: DlnaEndpoint? = null,
    val preferredProtocol: Protocol = Protocol.AIRPLAY,
    val nickname: String? = null,
) {
    val displayName: String get() = nickname ?: name

    val hardwareAddress: String? = id.substringBefore('@', "").takeIf { it.length == 12 }

    val protocols: Set<Protocol> = buildSet {
        if (port > 0 || dlna == null) add(Protocol.AIRPLAY)
        if (dlna != null) add(Protocol.DLNA)
    }

    /** The protocol streaming will use: the preferred one, or the only one. */
    val protocol: Protocol =
        if (preferredProtocol in protocols) preferredProtocol else protocols.first()

    /** Guessed from the model and the name; see [ReceiverKind]. */
    val kind: ReceiverKind = ReceiverKind.infer(capabilities.model ?: dlna?.model, name)

    val model: String? get() = capabilities.model ?: dlna?.model

    val requiresPassword: Boolean
        get() = protocol == Protocol.AIRPLAY && capabilities.requiresPassword

    val unsupportedReason: String?
        get() = if (protocol == Protocol.AIRPLAY) capabilities.unsupportedReason else null

    val isSupported: Boolean get() = unsupportedReason == null

    /** The rate a group started from this receiver streams at. */
    val preferredSampleRate: Int
        get() = if (protocol == Protocol.AIRPLAY) capabilities.sampleRate else Capabilities.DEFAULT_SAMPLE_RATE

    /** DLNA takes whatever the group runs at; RAOP receivers fix their rate. */
    fun canStreamAt(sampleRate: Int): Boolean =
        protocol == Protocol.DLNA || capabilities.sampleRate == sampleRate

    /** The format a session streams in: ALAC over AirPlay, PCM over DLNA. */
    val defaultCodec: AudioCodec
        get() = if (protocol == Protocol.AIRPLAY) AudioCodec.ALAC else AudioCodec.PCM

    val formatLabel: String
        get() = when (protocol) {
            Protocol.AIRPLAY -> if (capabilities.offersAlac) AudioCodec.ALAC.displayName else "No ALAC"
            Protocol.DLNA -> AudioCodec.PCM.displayName
        }

    fun withProtocol(choice: Protocol?): Receiver =
        if (choice == null || choice == preferredProtocol) this else copy(preferredProtocol = choice)

    fun withNickname(nickname: String?): Receiver =
        if (nickname == this.nickname) this else copy(nickname = nickname)

    companion object {
        /** Strips the `<MAC>@` prefix mDNS service names carry. */
        fun displayNameFrom(serviceName: String): String =
            serviceName.substringAfter('@', serviceName).ifBlank { serviceName }
    }
}
