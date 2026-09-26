package com.airtone.streaming

import android.content.Context
import android.net.wifi.WifiManager
import com.airtone.log.LogCategory
import com.airtone.log.ProtocolLog

/**
 * Holds a Wi-Fi lock for the session, raising it only when the link needs it.
 *
 * Wi-Fi power save parks the radio between beacons, which costs a few tens of
 * milliseconds of latency and, on a busy channel, packets. Pinning it off for
 * four hours is real battery. The resolution is to let the link tell us: when
 * the receiver starts asking for retransmissions the radio goes to low latency,
 * and when it has been quiet for a couple of minutes it comes back down.
 *
 * `WIFI_MODE_FULL_HIGH_PERF` is deprecated as of API 34, which is this app's
 * minimum, so it is used only as the resting mode and nothing depends on it
 * doing anything. `WIFI_MODE_FULL_LOW_LATENCY` is the current API and the one
 * that matters. Note the platform only honours low latency **while the screen is
 * on and this app is in the foreground** — during a screen-off soak it is inert,
 * which is why every transition is logged rather than assumed.
 */
class WifiLockPolicy(
    context: Context,
    private val log: ProtocolLog,
    /** When false the resting lock is held and never raised. */
    private val adaptive: Boolean,
) {

    private val wifi = context.applicationContext.getSystemService(WifiManager::class.java)

    private var lock: WifiManager.WifiLock? = null

    /** True while the low-latency lock is the one being held. */
    var escalated: Boolean = false
        private set

    /** Consecutive evaluations with an acceptable resend rate. */
    private var cleanIntervals = 0

    /**
     * Set by [release], after which nothing may take a lock again. The health
     * monitor's [evaluate] can still be running when the session releases this
     * policy, and a lock taken then would be held with nothing left to free it.
     */
    private var released = false

    @Synchronized
    fun acquire() {
        @Suppress("DEPRECATION") // Deprecated at API 34; see the class comment.
        applyMode(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "resting")
    }

    /**
     * Reconsiders the lock from the loss seen since the last call.
     *
     * [resendsSinceLast] is resend *requests*, not packets: one request can
     * cover a burst, and it is the number of separate times a receiver noticed
     * a hole that says whether the link is struggling. Summed across the group,
     * which is why [receivers] has to come with it — see [ESCALATE_PER_MINUTE].
     */
    @Synchronized
    fun evaluate(resendsSinceLast: Long, intervalSeconds: Long, receivers: Int) {
        if (!adaptive || released || intervalSeconds <= 0) return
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

    /** Keeps the single-receiver wording byte-identical to what it always was. */
    private fun describeRate(perMinute: Long, group: Int): String =
        if (group == 1) {
            "$perMinute resend requests/min"
        } else {
            "$perMinute resend requests/min across $group receivers"
        }

    /**
     * A lock's mode is fixed at creation, so a change means a new lock. The new
     * one is acquired before the old is released: the reverse would leave the
     * radio unlocked for the moment in between, which is precisely when a
     * struggling link can least afford it.
     */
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
         * Roughly 0.3% loss at 125 packets/s. Below that the retransmissions
         * are already covering it and the radio change would not pay for
         * itself; above it, holes are arriving faster than one every six
         * seconds and the link is genuinely struggling.
         *
         * **Per receiver**, which is why [evaluate] multiplies it by their
         * number. What was measured is a *ratio* — that share of the packets
         * going out — and a group of N sends N × 125 packets/s. Held at the
         * flat figure it would be a 0.3%/N threshold, escalating the radio for
         * three healthy speakers on the loss any one of them would shrug off.
         */
        const val ESCALATE_PER_MINUTE = 20L

        /**
         * Hysteresis: relaxing at the escalation point would oscillate. Scaled
         * by the same factor as [ESCALATE_PER_MINUTE] and for the same reason —
         * left flat, the dead band would widen with every speaker added and the
         * radio would stay pinned long after the link recovered, which is the
         * battery cost this whole class exists to avoid.
         */
        const val DEESCALATE_PER_MINUTE = 4L

        /** At the 30 s health interval, four clean intervals is two minutes. */
        const val CLEAN_INTERVALS_BEFORE_RELAX = 4
    }
}
