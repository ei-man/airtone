package com.airtone.dsp

/** Single load point for `libairtone.so`. */
internal object NativeLibrary {
    val available: Boolean by lazy {
        runCatching { System.loadLibrary("airtone") }.isSuccess
    }

    fun ensureLoaded() {
        check(available) { "libairtone.so failed to load" }
    }
}
