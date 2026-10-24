package com.airtone.model

/** Which AirPlay a RAOP session speaks. A setting, because the choice can need overriding. */
enum class AirPlayVersion(val label: String) {
    /** AirPlay 2 where the receiver offers it, AirPlay 1 if that handshake fails. */
    AUTOMATIC("Automatic"),
    /** AirPlay 2 with no fallback. For LiveReceiverTest only; Settings doesn't offer it. */
    AIRPLAY_2("AirPlay 2"),
    AIRPLAY_1("AirPlay 1"),
    ;

    companion object {
        fun fromName(name: String?): AirPlayVersion = entries.firstOrNull { it.name == name } ?: AUTOMATIC
    }
}
