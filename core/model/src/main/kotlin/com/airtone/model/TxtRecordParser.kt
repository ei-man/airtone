package com.airtone.model

/**
 * Decodes a `_raop._tcp` TXT record into [Capabilities].
 *
 * Kept free of Android types so it can be unit-tested on the JVM -- TXT
 * decoding is the single most receiver-specific part of discovery and the
 * easiest to get subtly wrong.
 */
object TxtRecordParser {

    private val KNOWN_KEYS = setOf(
        "cn", "et", "sr", "ss", "ch", "pw", "md", "tp", "vs", "am", "pk", "txtvers",
    )

    fun parse(txt: Map<String, String>): Capabilities {
        // Keys are case-insensitive in practice; receivers are inconsistent.
        val map = txt.mapKeys { it.key.lowercase() }

        return Capabilities(
            codecs = parseCsvInts(map["cn"]).mapNotNull(AudioCodec::fromTxtValue).toSet(),
            encryptionTypes = parseCsvInts(map["et"])
                .mapNotNull(EncryptionType::fromTxtValue)
                .toSet()
                .ifEmpty { setOf(EncryptionType.NONE) },
            sampleRate = map["sr"]?.toIntOrNull() ?: Capabilities.DEFAULT_SAMPLE_RATE,
            sampleSize = map["ss"]?.toIntOrNull() ?: Capabilities.DEFAULT_SAMPLE_SIZE,
            channels = map["ch"]?.toIntOrNull() ?: Capabilities.DEFAULT_CHANNELS,
            requiresPassword = parseBoolean(map["pw"]),
            metadata = parseMetadata(map["md"]),
            transports = map["tp"]?.split(',')
                ?.map { it.trim() }
                ?.filter { it.isNotEmpty() }
                ?.toSet()
                .orEmpty(),
            serverVersion = map["vs"],
            model = map["am"],
            hasPublicKey = !map["pk"].isNullOrBlank(),
            features = parseFeatures(map["ft"] ?: map["features"]),
            unknownKeys = map.filterKeys { it !in KNOWN_KEYS },
            advertisedKeys = map.keys,
        )
    }

    /** `ft` is one hex word, or two as `low,high`. */
    private fun parseFeatures(value: String?): Long? {
        val words = value?.split(',')?.map { it.trim().removePrefix("0x").removePrefix("0X") } ?: return null
        val low = words.getOrNull(0)?.toLongOrNull(16) ?: return null
        val high = words.getOrNull(1)?.toLongOrNull(16) ?: 0L
        return (low and 0xFFFFFFFFL) or (high shl 32)
    }

    /**
     * `pw` is normally "true"/"false", but some receivers send "1"/"0" and a
     * few send an empty value to mean true.
     */
    private fun parseBoolean(value: String?): Boolean = when (value?.trim()?.lowercase()) {
        null -> false
        "true", "1", "yes" -> true
        else -> false
    }

    /**
     * `md` is a comma-separated list of supported metadata types, not a
     * bitmask: 0 = text, 1 = artwork, 2 = progress.
     */
    private fun parseMetadata(value: String?): MetadataSupport {
        if (value.isNullOrBlank()) return MetadataSupport.NONE
        val types = parseCsvInts(value)
        return MetadataSupport(
            text = 0 in types,
            artwork = 1 in types,
            progress = 2 in types,
        )
    }

    private fun parseCsvInts(value: String?): List<Int> =
        value?.split(',')
            ?.mapNotNull { it.trim().toIntOrNull() }
            .orEmpty()
}
