package com.airtone.streaming

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiInfo
import android.os.BatteryManager
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import com.airtone.log.LogCategory
import com.airtone.log.ProtocolLog
import com.airtone.model.ReceiverStats
import com.airtone.model.SessionHealth
import com.airtone.model.SessionStats
import kotlin.concurrent.thread

/**
 * Records the session's vital signs, once every [INTERVAL_SECONDS].
 *
 * This exists because the two questions a four-hour session raises — *did it
 * glitch* and *what did it cost* — can only be answered afterwards, and only
 * from something written down at the time. Neither is visible in a stack trace
 * and neither survives in a logcat buffer that has long since wrapped.
 *
 * One line per interval, `key=value`, so an export can be sliced with grep and
 * awk without any tooling:
 *
 * ```
 * grep HEALTH airtone-log.txt | awk '{print $1, $4, $9}'
 * ```
 *
 * Deliberately cheap: a handful of binder calls twice a minute. Everything
 * expensive — anything per packet — stays out of here, because an instrument
 * that changes what it measures is worse than no instrument.
 */
class SessionHealthMonitor(
    context: Context,
    private val log: ProtocolLog,
    private val stats: () -> SessionStats?,
    /** Re-evaluated on the same tick, so there is only one timer. */
    private val wifiPolicy: WifiLockPolicy?,
) {

    private val appContext = context.applicationContext
    private val battery = appContext.getSystemService(BatteryManager::class.java)
    private val power = appContext.getSystemService(PowerManager::class.java)
    private val connectivity = appContext.getSystemService(ConnectivityManager::class.java)

    private var worker: Thread? = null

    @Volatile private var running = false

    /** Session baselines, so every reading can be expressed as a delta. */
    private var startElapsedMillis = 0L
    private var startCpuMillis = 0L
    private var startChargeMicroAmpHours = 0L
    private var startBatteryPercent = 0

    /**
     * Where the power baseline was taken, which is not always the start of the
     * session: plugging in or unplugging invalidates it. Kept separate from
     * [startElapsedMillis] so the CPU figure still covers the whole session.
     */
    private var powerBaselineMillis = 0L
    private var baselineWhileCharging = false

    /**
     * Previous counter readings, **keyed by receiver id**.
     *
     * Per link rather than one running total for the session, because the
     * interval delta has to be taken per link and only then summed. See
     * [tick]: doing it the other way round turns one receiver's reconnect into
     * a report of every other receiver's lifetime traffic.
     */
    private var lastResendRequests: Map<String, Long> = emptyMap()
    private var lastPacketsSent: Map<String, Long> = emptyMap()

    /** The most recent reading, for the stats screen. Null before the first tick. */
    @Volatile
    var latest: SessionHealth? = null
        private set

    fun start() {
        if (running) return
        running = true
        startElapsedMillis = SystemClock.elapsedRealtime()
        startCpuMillis = Process.getElapsedCpuTime()
        rebaselinePower()

        log.log(
            LogCategory.HEALTH,
            "baseline batt=$startBatteryPercent% " +
                "charge=${startChargeMicroAmpHours / 1000}mAh " +
                "charging=$baselineWhileCharging " +
                "thermal=${thermalName()} " +
                "powersave=${power.isPowerSaveMode} " +
                "doze_exempt_fgs=true " +
                describeLink() +
                if (baselineWhileCharging) {
                    // Says so once, loudly: a soak run on the cable produces no
                    // usable power figures at all, and finding that out
                    // afterwards wastes the whole run. Use wireless adb.
                    " -- CHARGING, so no drain figures will be produced"
                } else {
                    ""
                },
        )

        worker = thread(name = "airtone-health", isDaemon = true) {
            while (running) {
                try {
                    Thread.sleep(INTERVAL_SECONDS * 1000)
                } catch (e: InterruptedException) {
                    return@thread
                }
                if (!running) break
                runCatching { tick() }
            }
        }
    }

    /** Writes a closing summary; the per-interval lines alone bury the totals. */
    fun stop() {
        if (!running) return
        running = false
        worker?.interrupt()
        worker = null

        val elapsedSeconds = (SystemClock.elapsedRealtime() - startElapsedMillis) / 1000
        val reading = sample(elapsedSeconds)
        val current = stats()
        log.log(
            LogCategory.HEALTH,
            "SUMMARY ran=${elapsedSeconds}s " +
                (if (reading.charging) {
                    "power=not_measured(charging) "
                } else {
                    "batt_used=${startBatteryPercent - reading.batteryPercent}% " +
                        "charge_used=${(reading.microAmpHoursUsed ?: 0L) / 1000}mAh " +
                        "avg=${reading.milliAmps?.let { "%.0fmA".format(it) } ?: "unknown"} " +
                        "projected=${reading.percentPerHour?.let { "%.1f%%/h".format(it) } ?: "unknown"} "
                }) +
                "cpu=%.1f%%_of_one_core ".format(reading.cpuPercentOfOneCore) +
                "thermal=${reading.thermalStatus} " +
                (current?.let {
                    // Summed across the group, except the audio lost, which is
                    // the worst any one receiver saw; see the same figure in
                    // tick() for why adding those up would overstate it.
                    val receivers = it.receivers
                    "packets=${receivers.sumOf { link -> link.packetsSent }} " +
                        "resend_req=${receivers.sumOf { link -> link.resendRequests }} " +
                        "resent=${receivers.sumOf { link -> link.packetsResent }} " +
                        "unrecoverable=${receivers.sumOf { link -> link.resendMisses }} " +
                        "discontinuities=${it.discontinuities} " +
                        "reconnects=${receivers.sumOf { link -> link.reconnects }} " +
                        "audio_lost=%.1fs ".format(
                            (receivers.maxOfOrNull { link -> link.framesDropped } ?: 0L).toDouble() /
                                it.sampleRate,
                        ) +
                        (if (receivers.size > 1) "speakers=${receivers.size} " else "") +
                        "clock_correction=%+.0fms".format(it.clockCorrectionMillis)
                } ?: "no session counters"),
        )
    }

    private fun tick() {
        val elapsedSeconds = (SystemClock.elapsedRealtime() - startElapsedMillis) / 1000
        val reading = sample(elapsedSeconds)
        latest = reading

        val current = stats()
        val receivers = current?.receivers.orEmpty()

        // A reconnect replaces one link's session and its counters start again,
        // so a raw subtraction produces a negative "delta". The interval's true
        // count is then whatever the new session has done so far.
        //
        // **Differenced per link and only then summed**, which is not cosmetic.
        // The guard above returns the whole running total, and that is bounded
        // only while the counter it guards belongs to a single link. Summed
        // first, one receiver reconnecting makes the sum dip, the guard fires,
        // and every *other* receiver's lifetime traffic is reported as this
        // interval's — feeding a made-up loss figure straight into the Wi-Fi
        // policy below, where a routine reconnect would escalate the radio.
        val perLinkPackets = receivers.map { delta(it.packetsSent, lastPacketsSent[it.receiver.id] ?: 0L) }
        val resendDelta = receivers.sumOf { delta(it.resendRequests, lastResendRequests[it.receiver.id] ?: 0L) }
        val packetDelta = perLinkPackets.sum()
        lastResendRequests = receivers.associate { it.receiver.id to it.resendRequests }
        lastPacketsSent = receivers.associate { it.receiver.id to it.packetsSent }

        // Same tick, so the Wi-Fi decision and the evidence for it appear on
        // adjacent lines in the log. The count goes with it because the
        // threshold is per receiver; see WifiLockPolicy.ESCALATE_PER_MINUTE.
        wifiPolicy?.evaluate(resendDelta, INTERVAL_SECONDS, receivers.size)

        log.log(
            LogCategory.HEALTH,
            buildString {
                append("t=${elapsedSeconds}s ")
                append("batt=${reading.batteryPercent}%")
                append(if (reading.charging) "(charging) " else " ")
                reading.microAmpHoursUsed?.let { append("used=${it / 1000}mAh ") }
                reading.milliAmps?.let { append("avg=%.0fmA ".format(it)) }
                reading.percentPerHour?.let { append("rate=%.1f%%/h ".format(it)) }
                append("cpu=%.1f%% ".format(reading.cpuPercentOfOneCore))
                append("thermal=${reading.thermalStatus} ")
                append("powersave=${power.isPowerSaveMode} ")
                reading.wifiRssiDbm?.let { append("rssi=${it}dBm ") }
                reading.wifiLinkSpeedMbps?.let { append("link=${it}Mbps ") }
                append("lock=${if (wifiPolicy?.escalated == true) "LOW_LATENCY" else "HIGH_PERF"} ")
                if (current == null) {
                    append("no_session")
                } else {
                    append("packets=${receivers.sumOf { it.packetsSent }}(+$packetDelta) ")
                    append("resend_req=${receivers.sumOf { it.resendRequests }}(+$resendDelta) ")
                    append("resent=${receivers.sumOf { it.packetsResent }} ")
                    append("unrecoverable=${receivers.sumOf { it.resendMisses }} ")
                    append("drift=%+.1fppm ".format(current.driftPpm))
                    append("correction=%+.0fms ".format(current.clockCorrectionMillis))
                    append("buffer=${current.bufferOccupancyMillis}/${current.targetLatencyMillis}ms ")
                    // Worst, not mean: one struggling link is the thing worth
                    // knowing about, and averaging it against three healthy
                    // ones is exactly how it stops being visible.
                    append("rtt=${worstRoundTrip(receivers)?.let { "%.0fms".format(it) } ?: "unknown"} ")
                    appendDegraded(receivers)
                    append("discontinuities=${current.discontinuities} ")
                    append("reconnects=${receivers.sumOf { it.reconnects }} ")
                    // In seconds as well as frames: "880561" needs arithmetic
                    // before it means anything, and the point of this line is
                    // to be readable at a glance months later.
                    //
                    // The largest, not the total: two speakers each missing
                    // three seconds is a three-second hole in the music, not a
                    // six-second one.
                    append(
                        "audio_lost=%.1fs".format(
                            (receivers.maxOfOrNull { it.framesDropped } ?: 0L).toDouble() /
                                current.sampleRate,
                        ),
                    )
                    // Only with a group, so a single-receiver line is what it
                    // always was. Counted from the packet deltas rather than
                    // from a stage word, because that is the thing this line
                    // can actually measure: a link that sent nothing in the
                    // last thirty seconds is not playing, whatever it says.
                    if (receivers.size > 1) {
                        append(" speakers=${perLinkPackets.count { it > 0 }}/${receivers.size}")
                    }
                }
            },
        )
    }

    private fun worstRoundTrip(receivers: List<ReceiverStats>): Double? =
        receivers.mapNotNull { it.roundTripMillis }.maxOrNull()

    /**
     * Reports a wedged control channel, naming the receivers only when there is
     * more than one to name. With a single receiver the token is exactly what
     * it has always been, so old logs and new ones grep the same.
     */
    private fun StringBuilder.appendDegraded(receivers: List<ReceiverStats>) {
        val degraded = receivers.filter { it.controlChannelDegraded }
        if (degraded.isEmpty()) return
        append("control=unresponsive")
        if (receivers.size > 1) {
            append("(${degraded.joinToString(",") { it.receiver.displayName }})")
        }
        append(" ")
    }

    private fun sample(elapsedSeconds: Long): SessionHealth {
        val charging = battery.isCharging

        // A cable going in or coming out makes every delta since the last
        // baseline meaningless -- charge counts up rather than down, and the
        // arithmetic silently produces negative "usage". Start again from here.
        if (charging != baselineWhileCharging) {
            rebaselinePower()
            log.log(
                LogCategory.HEALTH,
                "power baseline reset: charger ${if (charging) "connected" else "disconnected"}",
            )
        }

        val percent = batteryPercent()
        val wifi = wifiInfo()
        val powerHours = (SystemClock.elapsedRealtime() - powerBaselineMillis) / 3_600_000.0

        // Nothing is measurable on the cable: the counter climbs, and a "drain"
        // derived from it would be an invented number. Better to say nothing.
        val used = if (charging) {
            null
        } else {
            chargeCounterMicroAmpHours()
                ?.let { startChargeMicroAmpHours - it }
                ?.takeIf { startChargeMicroAmpHours > 0 && it >= 0 }
        }

        val cpuMillis = Process.getElapsedCpuTime() - startCpuMillis
        val wallMillis = maxOf(1L, elapsedSeconds * 1000)

        return SessionHealth(
            batteryPercent = percent,
            charging = charging,
            microAmpHoursUsed = used,
            // Only once a full percent has actually been used: extrapolating
            // from a level that has not moved yet says nothing at all.
            percentPerHour = if (!charging && powerHours > 0 && startBatteryPercent - percent >= 1) {
                (startBatteryPercent - percent) / powerHours
            } else {
                null
            },
            // Charge drawn over time, i.e. the whole device's average draw --
            // not ours alone. There is no per-app current on Android; this is
            // read against a baseline, so it is only meaningful if the phone is
            // otherwise idle.
            milliAmps = used?.takeIf { powerHours > 0 }?.let { it / 1000.0 / powerHours },
            thermalStatus = thermalName(),
            cpuPercentOfOneCore = cpuMillis * 100.0 / wallMillis,
            wifiRssiDbm = wifi?.rssi?.takeIf { it != WIFI_UNKNOWN_RSSI },
            wifiLinkSpeedMbps = wifi?.linkSpeed?.takeIf { it > 0 },
        )
    }

    private fun delta(current: Long, previous: Long): Long =
        if (current < previous) current else current - previous

    private fun rebaselinePower() {
        powerBaselineMillis = SystemClock.elapsedRealtime()
        startChargeMicroAmpHours = chargeCounterMicroAmpHours() ?: 0L
        startBatteryPercent = batteryPercent()
        baselineWhileCharging = battery.isCharging
    }

    private fun batteryPercent(): Int =
        battery.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)

    /**
     * Remaining charge in µAh. Far better than the percentage for a short
     * measurement: the level moves in 1% steps, which on this battery is about
     * twenty minutes of streaming, whereas the counter moves continuously.
     * Returns null on devices whose fuel gauge does not report it.
     */
    private fun chargeCounterMicroAmpHours(): Long? =
        battery.getLongProperty(BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER)
            .takeIf { it > 0 && it != Long.MIN_VALUE }

    private fun thermalName(): String = when (power.currentThermalStatus) {
        PowerManager.THERMAL_STATUS_NONE -> "NONE"
        PowerManager.THERMAL_STATUS_LIGHT -> "LIGHT"
        PowerManager.THERMAL_STATUS_MODERATE -> "MODERATE"
        PowerManager.THERMAL_STATUS_SEVERE -> "SEVERE"
        PowerManager.THERMAL_STATUS_CRITICAL -> "CRITICAL"
        PowerManager.THERMAL_STATUS_EMERGENCY -> "EMERGENCY"
        PowerManager.THERMAL_STATUS_SHUTDOWN -> "SHUTDOWN"
        else -> "UNKNOWN"
    }

    /**
     * Radio conditions, via the active network's capabilities rather than
     * `WifiManager.getConnectionInfo()`, which is deprecated and returns a
     * redacted object to apps without location permission. RSSI and link speed
     * survive that redaction; the SSID and BSSID do not, and are not asked for.
     */
    private fun wifiInfo(): WifiInfo? = runCatching {
        val network = connectivity.activeNetwork ?: return null
        val capabilities = connectivity.getNetworkCapabilities(network) ?: return null
        if (!capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) return null
        capabilities.transportInfo as? WifiInfo
    }.getOrNull()

    private fun describeLink(): String {
        val wifi = wifiInfo() ?: return "wifi=unknown"
        return "rssi=${wifi.rssi}dBm link=${wifi.linkSpeed}Mbps"
    }

    companion object {
        /**
         * Twice a minute. A four-hour soak leaves ~480 lines, which is small
         * next to the protocol traffic and fine enough to see a thermal ramp or
         * a slow leak of buffer occupancy develop.
         */
        const val INTERVAL_SECONDS = 30L

        private const val WIFI_UNKNOWN_RSSI = -127
    }
}
