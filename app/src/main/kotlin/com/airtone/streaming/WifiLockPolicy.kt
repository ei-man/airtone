package com.airtone.streaming

import android.content.Context
import android.net.wifi.WifiManager
import com.airtone.log.LogCategory
import com.airtone.log.ProtocolLog

/**
 * Holds a Wi-Fi lock for the session, raising it only when the link needs it.
 *
 * Power save costs latency and, on a busy channel, packets; disabling it for
 * hours costs battery. So resend requests raise the radio to low latency, and a
 * couple of quiet minutes lower it again.
 *
 * `WIFI_MODE_FULL_HIGH_PERF` is deprecated at our minimum API and only the
 * resting mode. Low latency is honoured **only with the screen on and the app in
 * front**, so transitions are logged, not assumed.
 */
class WifiLockPolicy(
    context: Context,
    private val log: ProtocolLog,
) {

    private val wifi = context.applicationContext.getSystemService(WifiManager::class.java)

    private var lock: WifiManager.WifiLock? = null

    /** True while the low-latency lock is the one being held. */
    var escalated: Boolean = false
        private set

    /** Consecutive evaluations with an acceptable resend rate. */
    private var cleanIntervals = 0

    /** After [release], an [evaluate] still running must not take a lock. */
    private var released = false

    @Synchronized
    fun acquire() {
        @Suppress("DEPRECATION") // Deprecated at API 34; see the class comment.
        applyMode(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "resting")
    }

    /**
     * Reconsiders the lock. [resendsSinceLast] counts requests, not packets: how
     * often a hole was noticed. Summed across [receivers].
     */
    @Synchronized
    fun evaluate(resendsSinceLast: Long, intervalSeconds: Long, receivers: Int) {
        if (released || intervalSeconds <= 0) return
        val perMinute = resendsSinceLast * 60 / intervalSeconds
        val group = receivers.coerceAtLeast(1)
        val escalateAt = ESCALATE_PER_MINUTE * group

        if (!escalated && perMinute >= escalateAt) {
            cleanIntervals = 0
            applyMode(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, describeRate(perMinute, group))
            return
        }
        if (!escalated) return

        if (perMinute > DEESCALATE_PER_MINUTE * group) {
            cleanIntervals = 0
            return
        }
        cleanIntervals++
        if (cleanIntervals >= CLEAN_INTERVALS_BEFORE_RELAX) {
            @Suppress("DEPRECATION") // Deprecated at API 34; see the class comment.
            applyMode(
                WifiManager.WIFI_MODE_FULL_HIGH_PERF,
                "link quiet for $cleanIntervals intervals",
            )
            cleanIntervals = 0
        }
    }

    @Synchronized
    fun release() {
        released = true
        lock?.let { held -> if (held.isHeld) runCatching { held.release() } }
        lock = null
        escalated = false
    }

    private fun describeRate(perMinute: Long, group: Int): String =
        if (group == 1) {
            "$perMinute resend requests/min"
        } else {
            "$perMinute resend requests/min across $group receivers"
        }

    /** A new lock per mode, acquired before the old one is released. */
    private fun applyMode(mode: Int, reason: String) {
        if (released) return
        val previous = lock
        val fresh = runCatching {
            wifi.createWifiLock(mode, LOCK_TAG).apply {
                setReferenceCounted(false)
                acquire()
            }
        }.getOrElse { error ->
            log.log(LogCategory.NET, "wifi lock ($reason) refused: ${error.message}")
            return
        }
        lock = fresh
        escalated = mode == WifiManager.WIFI_MODE_FULL_LOW_LATENCY
        previous?.let { if (it.isHeld) runCatching { it.release() } }
        log.log(
            LogCategory.NET,
            "wifi lock -> ${if (escalated) "LOW_LATENCY" else "HIGH_PERF"} ($reason)" +
                if (escalated) "; only effective with the screen on and AirTone foregrounded" else "",
        )
    }

    private companion object {
        const val LOCK_TAG = "AirTone::wifi"

        /**
         * About 0.3% loss at 125 packets/s; below it resends already cope.
         * **Per receiver**: [evaluate] multiplies it by their number.
         */
        const val ESCALATE_PER_MINUTE = 20L

        /** Hysteresis, scaled per receiver like [ESCALATE_PER_MINUTE]. */
        const val DEESCALATE_PER_MINUTE = 4L

        /** At the 30 s health interval, four clean intervals is two minutes. */
        const val CLEAN_INTERVALS_BEFORE_RELAX = 4
    }
}
