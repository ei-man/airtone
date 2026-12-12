package com.airtone.model

/**
 * A discovered receiver, over one or both of [Protocol].
 *
 * [id] is the mDNS service name (`<MAC>@<Name>`), stable across address
 * changes, or the renderer's UDN for DLNA only. [port] is 0 for DLNA only.
 * [dlna] is a renderer at the same address. [preferredProtocol] is the user's
 * explicit choice, or null for automatic; see [protocol]. [name] is what the
 * speaker advertises, [nickname] what the user calls it.
 */
data class Receiver(
    val id: String,
    val name: String,
    val host: String,
    val port: Int,
    val capabilities: Capabilities,
    val dlna: DlnaEndpoint? = null,
    val preferredProtocol: Protocol? = null,
    val nickname: String? = null,
) {
    val displayName: String get() = nickname ?: name

    val hardwareAddress: String? = id.substringBefore('@', "").takeIf { it.length == 12 }

    val protocols: Set<Protocol> = buildSet {
        if (port > 0 || dlna == null) add(Protocol.AIRPLAY)
        if (dlna != null) add(Protocol.DLNA)
    }

    /**
     * The protocol streaming will use: the explicit choice if available,
     * otherwise AirPlay when usable, falling back to DLNA if AirPlay cannot stream.
     */
    val protocol: Protocol = when {
        preferredProtocol != null && preferredProtocol in protocols -> preferredProtocol
        Protocol.AIRPLAY in protocols && capabilities.isSupported -> Protocol.AIRPLAY
        Protocol.DLNA in protocols -> Protocol.DLNA
        else -> protocols.first()
    }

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

    /** A DLNA-only listing uses its UDN before AirPlay discovery supplies the merged id. */
    fun <T> savedValue(values: Map<String, T>): T? =
        values[id] ?: dlna?.let { values[it.udn] }

    fun withProtocol(choice: Protocol?): Receiver =
        if (choice == preferredProtocol) this else copy(preferredProtocol = choice)

    fun withNickname(nickname: String?): Receiver =
        if (nickname == this.nickname) this else copy(nickname = nickname)

    /** Discovery may merge SSDP and mDNS while playing. Keep the member's key, name and transport. */
    fun refreshedFrom(discovered: Receiver): Receiver {
        if (protocol !in discovered.protocols || !sameSpeakerAs(discovered)) return this
        return discovered.copy(id = id, nickname = nickname, preferredProtocol = protocol)
    }

    /** True when both refer to the same physical speaker across mDNS/SSDP merge transitions. */
    fun sameSpeakerAs(other: Receiver): Boolean =
        id == other.id ||
            (dlna != null && (other.id == dlna.udn || other.dlna?.udn == dlna.udn)) ||
            (other.dlna != null && id == other.dlna.udn)

    companion object {
        /** Strips the `<MAC>@` prefix mDNS service names carry. */
        fun displayNameFrom(serviceName: String): String =
            serviceName.substringAfter('@', serviceName).ifBlank { serviceName }
    }
}
