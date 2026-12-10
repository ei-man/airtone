package com.airtone.capture

/** What a session captures: everything the phone plays, or one app. */
sealed interface CaptureSource {

    data object SystemAudio : CaptureSource

    data class App(val packageName: String) : CaptureSource

    companion object {
        const val ALL_AUDIO_LABEL = "All audio"
    }
}

/**
 * The stored choice, system audio until something else is picked. [lastApp]
 * outlives a switch back to system audio so the picker can keep offering it.
 */
data class CaptureChoice(val source: CaptureSource, val lastApp: String?)
