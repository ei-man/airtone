package com.airtone.model

/**
 * What sort of box a receiver is, for the glyph beside its name.
 *
 * Guessed, as RAOP has no field for it: from the `am` model identifier (precise
 * for Apple, often generic or absent otherwise), then the friendly name. The
 * keyword lists stay short; anything ambiguous is a [SPEAKER]. A wrong guess
 * costs one glyph.
 */
enum class ReceiverKind {
    /** The fallback, and the truth for most of them: something audio comes out of. */
    SPEAKER,
    TELEVISION,
    COMPUTER,

    /** A hi-fi or home-cinema amplifier. */
    AV_RECEIVER,
    ;

    companion object {
        fun infer(model: String?, displayName: String): ReceiverKind =
            match(model.orEmpty()) ?: match(displayName) ?: SPEAKER

        private fun match(text: String): ReceiverKind? {
            val lower = text.lowercase()
            // Model identifiers separate parts with punctuation too: "AVC-X3800H".
            val words = lower.split(SEPARATORS).filter(String::isNotEmpty)
            return when {
                // "tv" only as a whole word.
                lower.contains("appletv") || lower.contains("webos") ||
                    words.any { it in TELEVISION_WORDS } -> TELEVISION

                // Mac identifiers at the start only. Shairport Sync runs on computers.
                APPLE_COMPUTER.containsMatchIn(lower) || lower.contains("shairport") ||
                    lower.contains("raspberr") || words.any { it in COMPUTER_WORDS } -> COMPUTER

                words.any { it in AV_RECEIVER_WORDS } -> AV_RECEIVER

                else -> null
            }
        }

        private val SEPARATORS = Regex("[^a-z0-9]+")

        private val TELEVISION_WORDS = setOf("tv", "television", "bravia")

        /** `Macmini8,1`, `MacBookPro18,3`, `iMac21,1`, `Mac14,3`. */
        private val APPLE_COMPUTER = Regex("""^(macbook|macmini|macpro|macstudio|imac|mac\d)""")

        private val COMPUTER_WORDS = setOf(
            "mac", "macbook", "imac", "pc", "laptop", "desktop", "computer", "server",
        )

        /**
         * Brands whose AirPlay hardware is amplifiers, plus shared model-number
         * fragments. Their powered speakers advertise a product line in `am`, not
         * the brand, so they stay [SPEAKER].
         */
        private val AV_RECEIVER_WORDS = setOf(
            "avr", "avc", "amp", "amplifier", "receiver",
            "denon", "marantz", "onkyo", "integra", "yamaha", "pioneer",
        )
    }
}
