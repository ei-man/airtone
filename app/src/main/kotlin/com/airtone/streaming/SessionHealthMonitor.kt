package com.airtone.streaming

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.wifi.WifiInfo
import android.os.BatteryManager
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import java.util.Locale
import com.airtone.log.LogCategory
import com.airtone.log.ProtocolLog
import com.airtone.model.ReceiverStats
import com.airtone.model.SessionHealth
import com.airtone.model.SessionStats
import kotlin.concurrent.thread

/**
 * Logs the session's vital signs every [INTERVAL_SECONDS], so *did it glitch*
 * and *what did it cost* can be answered afterwards. One `key=value` line per
 * interval, for grep and awk:
 *
 * ```
 * grep HEALTH airtone-log.txt | awk '{print $1, $4, $9}'
 * ```
 *
 * A few binder calls per tick and nothing per packet, so it doesn't change what
 * it measures.
 */
class SessionHealthMonitor(
    context: Context,
    private val log: ProtocolLog,
    private val stats: () -> SessionStats?,
) {

    private val appContext = context.applicationContext
    private val battery = appContext.getSystemService(BatteryManager::class.java)
    private val power = appContext.getSystemService(PowerManager::class.java)
    private val connectivity = appContext.getSystemService(ConnectivityManager::class.java)

    private var worker: Thread? = null

    @Volatile private var running = false

    /** Session baselines, so every reading is a delta. */
    private var startElapsedMillis = 0L
    private var startCpuMillis = 0L
    private var startChargeMicroAmpHours = 0L
    private var startBatteryPercent = 0

    /** Reset by plugging in or out; the CPU figure still covers the whole session. */
    private var powerBaselineMillis = 0L
    private var baselineWhileCharging = false

    /** Previous counter readings **by receiver id**, as [tick] differences per link. */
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
                    // Loudly: a soak on the cable produces no power figures. Use wireless adb.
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
        val thread = worker
        worker = null
        thread?.interrupt()
        if (thread != null && thread != Thread.currentThread()) {
            runCatching { thread.join(1_000) }
        }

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
                        "avg=${reading.milliAmps?.let { "%.0fmA".format(Locale.US, it) } ?: "unknown"} " +
                        "projected=${reading.percentPerHour?.let { "%.1f%%/h".format(Locale.US, it) } ?: "unknown"} "
                }) +
                "cpu=%.1f%%_of_one_core ".format(Locale.US, reading.cpuPercentOfOneCore) +
                "thermal=${reading.thermalStatus} " +
                (current?.let {
                    // Summed, except audio lost: the worst receiver, as in tick().
                    val receivers = it.receivers
                    "packets=${receivers.sumOf { link -> link.packetsSent }} " +
                        "resend_req=${receivers.sumOf { link -> link.resendRequests }} " +
                        "resent=${receivers.sumOf { link -> link.packetsResent }} " +
                        "unrecoverable=${receivers.sumOf { link -> link.resendMisses }} " +
                        "discontinuities=${it.discontinuities} " +
                        "reconnects=${receivers.sumOf { link -> link.reconnects }} " +
                        "audio_lost=%.1fs ".format(
                            Locale.US,
                            (receivers.maxOfOrNull { link -> link.framesDropped } ?: 0L).toDouble() /
                                it.sampleRate,
                        ) +
                        (if (receivers.size > 1) "speakers=${receivers.size} " else "") +
                        "clock_correction=%+.0fms".format(Locale.US, it.clockCorrectionMillis)
                } ?: "no session counters"),
        )
    }

    private fun tick() {
        val elapsedSeconds = (SystemClock.elapsedRealtime() - startElapsedMillis) / 1000
        val reading = sample(elapsedSeconds)
        latest = reading

        val current = stats()
        val receivers = current?.receivers.orEmpty()

        // A reconnect restarts a link's counters, and delta() then takes the new
        // total. **Per link, then summed:** summed first, one reconnect would
        // report every other link's lifetime traffic as this interval's.
        val perLinkPackets = receivers.map { delta(it.packetsSent, lastPacketsSent[it.receiver.id] ?: 0L) }
        val resendDelta = receivers.sumOf { delta(it.resendRequests, lastResendRequests[it.receiver.id] ?: 0L) }
        val packetDelta = perLinkPackets.sum()
        lastResendRequests = receivers.associate { it.receiver.id to it.resendRequests }
        lastPacketsSent = receivers.associate { it.receiver.id to it.packetsSent }

        log.log(
            LogCategory.HEALTH,
            buildString {
                append("t=${elapsedSeconds}s ")
                append("batt=${reading.batteryPercent}%")
                append(if (reading.charging) "(charging) " else " ")
                reading.microAmpHoursUsed?.let { append("used=${it / 1000}mAh ") }
                reading.milliAmps?.let { append("avg=%.0fmA ".format(Locale.US, it)) }
                reading.percentPerHour?.let { append("rate=%.1f%%/h ".format(Locale.US, it)) }
                append("cpu=%.1f%% ".format(Locale.US, reading.cpuPercentOfOneCore))
                append("thermal=${reading.thermalStatus} ")
                append("powersave=${power.isPowerSaveMode} ")
                reading.wifiRssiDbm?.let { append("rssi=${it}dBm ") }
                reading.wifiLinkSpeedMbps?.let { append("link=${it}Mbps ") }
                if (current == null) {
                    append("no_session")
                } else {
                    append("packets=${receivers.sumOf { it.packetsSent }}(+$packetDelta) ")
                    append("resend_req=${receivers.sumOf { it.resendRequests }}(+$resendDelta) ")
                    append("resent=${receivers.sumOf { it.packetsResent }} ")
                    append("unrecoverable=${receivers.sumOf { it.resendMisses }} ")
                    append("drift=%+.1fppm ".format(Locale.US, current.driftPpm))
                    append("correction=%+.0fms ".format(Locale.US, current.clockCorrectionMillis))
                    append("buffer=${current.bufferOccupancyMillis}/${current.targetLatencyMillis}ms ")
                    // Worst, not mean, so one struggling link stays visible.
                    append("rtt=${worstRoundTrip(receivers)?.let { "%.0fms".format(Locale.US, it) } ?: "unknown"} ")
                    append("discontinuities=${current.discontinuities} ")
                    append("reconnects=${receivers.sumOf { it.reconnects }} ")
                    // The largest, not the total: two speakers missing the same
                    // three seconds is a three-second hole.
                    append(
                        "audio_lost=%.1fs".format(
                            Locale.US,
                            (receivers.maxOfOrNull { it.framesDropped } ?: 0L).toDouble() /
                                current.sampleRate,
                        ),
                    )
                    // From packet deltas, not stages: a link that sent nothing
                    // isn't playing, whatever it says.
                    if (receivers.size > 1) {
                        append(" speakers=${perLinkPackets.count { it > 0 }}/${receivers.size}")
                    }
                }
            },
        )
    }

    private fun worstRoundTrip(receivers: List<ReceiverStats>): Double? =
        receivers.mapNotNull { it.roundTripMillis }.maxOrNull()

    private fun sample(elapsedSeconds: Long): SessionHealth {
        val charging = battery.isCharging

        // Plugging in or out invalidates the baseline: start again.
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

        // Nothing is measurable on the cable.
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
            // Only once a full percent has gone.
            percentPerHour = if (!charging && powerHours > 0 && startBatteryPercent - percent >= 1) {
                (startBatteryPercent - percent) / powerHours
            } else {
                null
            },
            // The whole device's average draw: Android has no per-app current.
            milliAmps = used?.takeIf { powerHours > 0 }?.let { it / 1000.0 / powerHours },
            thermalStatus = thermalName(),
            cpuPercentOfOneCore = cpuMillis * 100.0 / wallMillis,
            wifiRssiDbm = wifi?.validRssi(),
            wifiLinkSpeedMbps = wifi?.validLinkSpeed(),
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
     * Remaining charge in µAh, finer than the 1% level steps. Null where the
     * fuel gauge doesn't report it.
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
     * Radio conditions from the network's capabilities: RSSI and link speed
     * survive the redaction without location permission. SSID and BSSID don't.
     * Check every network because `activeNetwork` is the VPN tunnel when one is up.
     */
    @Suppress("DEPRECATION") // Sampled every 30s; activeNetwork alone hides Wi-Fi behind a VPN.
    private fun wifiInfo(): WifiInfo? = runCatching {
        val networks: List<Network> = connectivity.allNetworks.takeIf { it.isNotEmpty() }?.toList()
            ?: listOfNotNull(connectivity.activeNetwork)
        networks.firstNotNullOfOrNull { network ->
            val capabilities = connectivity.getNetworkCapabilities(network) ?: return@firstNotNullOfOrNull null
            if (!capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) return@firstNotNullOfOrNull null
            capabilities.transportInfo as? WifiInfo
        }
    }.getOrNull()

    private fun WifiInfo.validRssi(): Int? = rssi.takeIf { it > WIFI_UNKNOWN_RSSI && it < 0 }

    private fun WifiInfo.validLinkSpeed(): Int? = linkSpeed.takeIf { it > 0 }

    private fun describeLink(): String {
        val wifi = wifiInfo() ?: return "wifi=unknown"
        val rssi = wifi.validRssi()?.let { "${it}dBm" } ?: "unknown"
        val speed = wifi.validLinkSpeed()?.let { "${it}Mbps" } ?: "unknown"
        return "rssi=$rssi link=$speed"
    }

    companion object {
        /** Fine enough to see a thermal ramp or a slow occupancy leak. */
        const val INTERVAL_SECONDS = 30L

        private const val WIFI_UNKNOWN_RSSI = -127
    }
}
