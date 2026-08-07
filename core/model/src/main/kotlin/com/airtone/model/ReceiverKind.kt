package com.airtone.model

/**
 * What sort of box a receiver is, so a picker can put a glyph beside its name.
 *
 * Guessed, because RAOP carries no field for it. Two strings are all there is,
 * and they are read in this order:
 *
 * 1. The `am` TXT key — the manufacturer's own model identifier. Apple's are
 *    precise and machine-readable (`AppleTV5,3`, `MacBookPro18,3`), which
 *    settles most of the cases where the answer is not "speaker".
 * 2. The friendly name, when the model says nothing useful. Most non-Apple
 *    receivers put something uselessly generic in `am` — the Sonos One sends
 *    `One` — or omit it entirely. But people name a thing "Living Room TV" for
 *    exactly the reason we are asking: to tell it apart from the others.
 *
 * The keyword lists are deliberately short, and everything ambiguous is left to
 * fall through to [SPEAKER]. A longer list would not be more correct, only more
 * confident, and the whole thing is only allowed to guess because the cost of
 * being wrong is one wrong glyph next to a right name.
 */
enum class ReceiverKind {
    /** The fallback, and the truth for most of them: something audio comes out of. */
    SPEAKER,
    TELEVISION,
    COMPUTER,

    /** A hi-fi or home-cinema amplifier — the Denon, and its competitors. */
    AV_RECEIVER,
    ;

    companion object {
        fun infer(model: String?, displayName: String): ReceiverKind =
            match(model.orEmpty()) ?: match(displayName) ?: SPEAKER

        private fun match(text: String): ReceiverKind? {
            val lower = text.lowercase()
            // Model identifiers separate their parts with punctuation as often
            // as with spaces: "Denon AVC-X3800H" has to yield "avc".
            val words = lower.split(SEPARATORS).filter(String::isNotEmpty)
            return when {
                // "tv" is only trusted as a whole word. As a substring it turns
                // up inside enough ordinary words to be worse than nothing.
                lower.contains("appletv") || lower.contains("webos") ||
                    words.any { it in TELEVISION_WORDS } -> TELEVISION

                // Apple's Mac identifiers, matched at the start so that a
                // speaker with "mac" buried in its name does not qualify.
                // Shairport Sync names the software rather than the box, and
                // that software only ever runs on a general-purpose machine.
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
         * Brands whose AirPlay hardware is amplifiers rather than speakers,
         * plus the model-number fragments they all share. Yamaha and Pioneer
         * also sell powered speakers, which those do not put a brand name in
         * `am` — they advertise the product line instead, so they miss this
         * list and land on [SPEAKER] correctly.
         */
        private val AV_RECEIVER_WORDS = setOf(
            "avr", "avc", "amp", "amplifier", "receiver",
            "denon", "marantz", "onkyo", "integra", "yamaha", "pioneer",
        )
    }
}
