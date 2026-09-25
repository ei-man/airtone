package com.airtone.model

/** A codec advertised in the `cn` TXT key. */
enum class AudioCodec(val txtValue: Int, val displayName: String, val isLossless: Boolean) {
    PCM(0, "Uncompressed PCM", true),
    ALAC(1, "Apple Lossless (ALAC)", true),
    AAC(2, "AAC", false),
    AAC_ELD(3, "AAC-ELD", false),
    ;

    companion object {
        fun fromTxtValue(value: Int): AudioCodec? = entries.firstOrNull { it.txtValue == value }
    }
}

/** An encryption scheme advertised in the `et` TXT key. */
enum class EncryptionType(val txtValue: Int, val displayName: String, val isSupported: Boolean) {
    NONE(0, "None", true),
    RSA(1, "RSA/AES-128", true),
    FAIRPLAY(3, "FairPlay", false),
    MFI(4, "MFi-SAP", false),
    FAIRPLAY_SAP25(5, "FairPlay SAPv2.5", false),
    ;

    companion object {
        fun fromTxtValue(value: Int): EncryptionType? = entries.firstOrNull { it.txtValue == value }
    }
}

/** Metadata kinds a receiver accepts, from the `md` TXT key. */
data class MetadataSupport(
    val text: Boolean = false,
    val artwork: Boolean = false,
    val progress: Boolean = false,
) {
    val any: Boolean get() = text || artwork || progress

    companion object {
        val NONE = MetadataSupport()
    }
}

/**
 * A receiver's advertised capabilities, decoded from its `_raop._tcp` TXT
 * record. [unknownKeys] preserves anything we did not interpret so the details
 * view can still show it verbatim -- useful when diagnosing an odd receiver.
 */
data class Capabilities(
    val codecs: Set<AudioCodec> = emptySet(),
    val encryptionTypes: Set<EncryptionType> = emptySet(),
    val sampleRate: Int = DEFAULT_SAMPLE_RATE,
    val sampleSize: Int = DEFAULT_SAMPLE_SIZE,
    /**
     * Informational. The stream is always stereo whatever this says; see the
     * comment beside `silenceScratch` in `RaopSession.openWith` for why we
     * neither honour nor refuse a receiver that advertises something else.
     */
    val channels: Int = DEFAULT_CHANNELS,
    val requiresPassword: Boolean = false,
    val metadata: MetadataSupport = MetadataSupport.NONE,
    val transports: Set<String> = emptySet(),
    val serverVersion: String? = null,
    val model: String? = null,
    val hasPublicKey: Boolean = false,
    /** The `ft` feature mask, low word | high word << 32; null if not advertised. */
    val features: Long? = null,
    val unknownKeys: Map<String, String> = emptyMap(),
    /**
     * TXT keys the receiver actually sent. Most RAOP devices omit `sr`, `ss`
     * and `ch` and rely on the defaults, so a diagnostic view needs to be able
     * to say which values were advertised and which we assumed.
     */
    val advertisedKeys: Set<String> = emptySet(),
) {
    /** True when [key] was present in the TXT record rather than defaulted. */
    fun isAdvertised(key: String): Boolean = key.lowercase() in advertisedKeys

    /**
     * Lossless codecs to try, best first. Lossy formats are never included, so
     * this is empty when the receiver offers nothing we will use.
     *
     * **ALAC always leads; PCM is only used when ALAC is unavailable.** This is
     * a deliberate, user-approved deviation from the brief, which asks for
     * uncompressed PCM whenever a receiver advertises it.
     *
     * The evidence is an isolated A/B on real hardware. A Sonos One advertises
     * `cn=0`, accepts the entire L16 handshake, reports itself playing, answers
     * timing requests, requests no retransmissions — and emits nothing. ALAC
     * plays on the same speaker. PCM was re-tested afterwards with every other
     * protocol fix already in place (progress parameter, SDP field order,
     * unsigned rtptime, buffer priming) and was still silent, so the codec is
     * the cause rather than a confound.
     *
     * `cn=0` is therefore a claim, not a promise. ALAC also halves the bitrate
     * (~1411 kbps to ~700-900), which means less radio airtime and better
     * battery over a long session, so this costs nothing in practice: both
     * formats are bit-exact lossless.
     */
    val codecPreferenceOrder: List<AudioCodec>
        get() = buildList {
            if (AudioCodec.ALAC in codecs) add(AudioCodec.ALAC)
            if (AudioCodec.PCM in codecs) add(AudioCodec.PCM)
        }

    /** The codec we will actually stream with, or null if none is usable. */
    val preferredCodec: AudioCodec?
        get() = codecPreferenceOrder.firstOrNull()

    /**
     * The encryption to negotiate. Prefers none; falls back to RSA/AES. Null
     * means the receiver only offers FairPlay/MFi, which we cannot satisfy.
     */
    val preferredEncryption: EncryptionType?
        get() = when {
            EncryptionType.NONE in encryptionTypes -> EncryptionType.NONE
            EncryptionType.RSA in encryptionTypes -> EncryptionType.RSA
            else -> null
        }

    /** True when a `pk` key is present, meaning the receiver also speaks AirPlay 2. */
    val isAirPlay2Capable: Boolean get() = hasPublicKey

    /**
     * Worth trying AirPlay 2 with transient pairing: unified media control
     * (bit 38) or CoreUtils pairing (bit 48) in `ft` -- the test pyatv uses. A
     * password-protected receiver is left to AirPlay 1, whose digest auth we do.
     */
    val supportsAirPlay2: Boolean
        get() = !requiresPassword && features?.let {
            (it and (1L shl 38)) != 0L || (it and (1L shl 48)) != 0L
        } == true

    /** Why this receiver cannot be streamed to, or null if it can. */
    val unsupportedReason: String?
        get() = when {
            preferredCodec == null ->
                "Offers no lossless format (advertised: " +
                    (codecs.joinToString { it.displayName }.ifEmpty { "none" }) + ")"

            preferredEncryption == null ->
                "Requires unsupported encryption (" +
                    encryptionTypes.joinToString { it.displayName } + ")"

            transports.isNotEmpty() && transports.none { it.equals("UDP", ignoreCase = true) } ->
                "Does not support UDP transport"

            else -> null
        }

    val isSupported: Boolean get() = unsupportedReason == null

    companion object {
        const val DEFAULT_SAMPLE_RATE = 44100
        const val DEFAULT_SAMPLE_SIZE = 16
        const val DEFAULT_CHANNELS = 2
    }
}
