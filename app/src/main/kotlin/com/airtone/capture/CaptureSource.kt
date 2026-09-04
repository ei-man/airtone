package com.airtone.capture

/**
 * What a session captures: everything the phone plays, or one app. Fixed for
 * the life of a session — the projection grant cannot be re-scoped.
 */
sealed interface CaptureSource {

    data object SystemAudio : CaptureSource

    data class App(val packageName: String) : CaptureSource
}

/**
 * The stored choice. [source] is null until anything has been picked, which is
 * what makes a first run lead with "Choose app"; [lastApp] outlives a switch
 * back to system audio so the picker can keep offering it.
 */
data class CaptureChoice(val source: CaptureSource?, val lastApp: String?)
