package com.airtone.model

/** How audio reaches a receiver. A receiver may offer more than one. */
enum class Protocol(val label: String) {
    AIRPLAY("AirPlay"),
    DLNA("DLNA"),
    ;

    companion object {
        fun fromName(name: String?): Protocol? = entries.firstOrNull { it.name == name }
    }
}
