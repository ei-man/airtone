package com.airtone.ui.stats

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.airtone.AirToneApplication
import com.airtone.model.Protocol
import com.airtone.model.ReceiverStatus
import com.airtone.model.SessionHealth
import com.airtone.model.SessionStats
import com.airtone.model.bitrateBetween
import com.airtone.streaming.SessionHealthMonitor
import kotlinx.coroutines.delay

/** Twice a second: fast enough to look live, slow enough to cost nothing. */
private const val SAMPLE_INTERVAL_MILLIS = 500L

/**
 * Live session figures.
 *
 * Polls the session while it is on screen and stops the moment it leaves, so
 * there is no background sampling to suspend.
 *
 * Everything shown is measured. Anything that cannot be measured yet says so in
 * words rather than showing a zero, which would be indistinguishable from a real
 * reading — the round trip before the first keep-alive, the bitrate before there
 * are two samples to difference, the power figures on a charging phone.
 *
 * Laid out shared-first: the rate, the capture and the clock belong to the
 * stream and are one set of figures however many speakers are listening, then a
 * block per receiver for the counters that really are its own. Nothing is
 * behind an expander — this is the screen for the person who wants the numbers,
 * and hiding them is the opposite of its job.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun StatsScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val controller = (context.applicationContext as AirToneApplication).container.streaming

    // Holds the previous reading alongside the current one: bitrate is a
    // difference, not an absolute.
    val samples by produceState(initialValue = null as Pair<SessionStats?, SessionStats?>?) {
        var previous: SessionStats? = null
        while (true) {
            val current = controller.stats()
            value = previous to current
            previous = current
            delay(SAMPLE_INTERVAL_MILLIS)
        }
    }

    val current = samples?.second

    // Only for the stage word beside each receiver's heading: the counters
    // themselves come from the poll above, which is the live reading.
    val session by controller.state.collectAsStateWithLifecycle()

    // Sampled by the service once every half minute, so this only re-reads
    // whatever the last tick left behind.
    val health by produceState(initialValue = null as SessionHealth?) {
        while (true) {
            value = controller.health()
            delay(SAMPLE_INTERVAL_MILLIS)
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Session stats") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                },
            )
        },
    ) { insets ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(insets)
                .padding(horizontal = 16.dp)
                .verticalScroll(rememberScrollState()),
        ) {
            if (current == null) {
                Text(
                    text = "Nothing is streaming.",
                    style = MaterialTheme.typography.bodyLarge,
                    modifier = Modifier.padding(vertical = 16.dp),
                )
                return@Column
            }

            Section("Session")
            Stat("Sample rate", "${current.sampleRate / 1000f} kHz")
            Stat("Speakers", current.receivers.size.toString())
            Stat("Running for", formatDuration(current.elapsedMillis))

            Section("Capture")
            Stat(
                label = "Peak level",
                value = if (current.capturePeak < 1e-6f) {
                    "silent — nothing is playing, or the source opted out"
                } else {
                    "%.3f".format(current.capturePeak)
                },
            )
            Stat("Frames captured", current.framesCaptured.toString())
            // A capture figure, not a per-receiver one: it counts gaps in what
            // came out of the phone, which every speaker gets a copy of. Under
            // a per-receiver heading the same fault would read as several.
            Stat(
                label = "Capture discontinuities",
                value = if (current.discontinuities == 0) {
                    "0 — no gaps in the captured audio"
                } else {
                    current.discontinuities.toString()
                },
            )

            Section("Timing")
            Stat("Buffer depth held", "${current.targetLatencyMillis} ms")
            Stat(
                label = "Buffer occupancy",
                value = "${current.bufferOccupancyMillis} ms " +
                    "(%+.0f ms off setpoint)".format(
                        (current.bufferOccupancyFrames - current.targetLatencyFrames) * 1000.0 /
                            current.sampleRate,
                    ),
            )
            Stat("Clock trim", "%+.1f ppm".format(current.driftPpm))
            Stat("Clock correction applied", "%+.0f ms".format(current.clockCorrectionMillis))

            current.receivers.forEach { link ->
                Section(
                    title = link.receiver.displayName,
                    note = stageWordFor(session.statusFor(link.receiver.id)),
                )
                Stat("Protocol", link.airPlayVersion?.let { "AirPlay $it" } ?: link.receiver.protocol.label)
                Stat("Format", link.codec.displayName)
                Stat(
                    label = "Bitrate",
                    value = bitrateBetween(samples?.first, current, link.receiver.id)
                        ?.let { "${it / 1000} kbps" }
                        ?: "measuring…",
                )
                Stat("Packets sent", link.packetsSent.toString())
                Stat("Data sent", formatBytes(link.bytesSent))
                Stat("Reconnects", link.reconnects.toString())
                Stat(
                    label = "Audio lost while disconnected",
                    value = if (link.framesDropped == 0L) {
                        "none"
                    } else {
                        "%.1f s".format(link.framesDropped.toDouble() / current.sampleRate)
                    },
                )
                if (link.receiver.protocol != Protocol.AIRPLAY) return@forEach
                Stat("Sync packets sent", link.syncsSent.toString())
                Stat(
                    label = "Clock queries answered",
                    value = if (link.timingRequests == 0L) {
                        "0 — the receiver never asked"
                    } else {
                        link.timingRequests.toString()
                    },
                )
                Stat(
                    label = "Round-trip to receiver",
                    value = link.roundTripMillis?.let { "%.0f ms".format(it) }
                        ?: if (link.controlChannelDegraded) {
                            "no reply — control channel is down"
                        } else {
                            "waiting for the first keep-alive"
                        },
                )
                if (link.controlChannelDegraded) {
                    Stat(
                        label = "Control channel",
                        value = "unresponsive — audio still sending",
                    )
                }
                Stat("Resend requests received", link.resendRequests.toString())
                Stat("Packets resent", link.packetsResent.toString())
                // The two are worth separating: a served request is a dropout that
                // was avoided, a miss is one the listener heard.
                Stat(
                    label = "Asked for too late",
                    value = if (link.resendMisses == 0L) {
                        "0 — everything asked for was still buffered"
                    } else {
                        "${link.resendMisses} — buffer depth may be too shallow"
                    },
                )
                Stat(
                    label = "Receiver buffer (advertised)",
                    value = link.advertisedLatencyMillisAt(current.sampleRate)?.let { "$it ms" }
                        ?: "not reported — the depth above is our choice",
                )
            }

            health?.let { reading ->
                Section("Power")
                Stat(
                    label = "Battery",
                    value = "${reading.batteryPercent}%" + if (reading.charging) " (charging)" else "",
                )
                Stat(
                    label = "Used this session",
                    value = reading.microAmpHoursUsed?.let { "${it / 1000} mAh" } ?: "measuring…",
                )
                Stat(
                    label = "Average draw",
                    value = reading.milliAmps?.let { "%.0f mA (whole device)".format(it) }
                        ?: "measuring…",
                )
                Stat(
                    label = "Drain rate",
                    value = reading.percentPerHour?.let { "%.1f %%/hour".format(it) }
                        ?: "measuring…",
                )
                Stat("CPU", "%.1f%% of one core".format(reading.cpuPercentOfOneCore))
                Stat("Thermal state", reading.thermalStatus)
                Stat(
                    label = "Wi-Fi signal",
                    value = reading.wifiRssiDbm?.let { rssi ->
                        "$rssi dBm" + (reading.wifiLinkSpeedMbps?.let { ", $it Mbps" } ?: "")
                    } ?: "unknown",
                )
                Text(
                    text = "Power figures come from the device's fuel gauge, which " +
                        "measures the whole phone rather than this app. They are only " +
                        "meaningful when little else is running. The full history is in " +
                        "the protocol log, one line every " +
                        "${SessionHealthMonitor.INTERVAL_SECONDS} seconds.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 8.dp, bottom = 16.dp),
                )
            }
        }
    }
}

/**
 * [note] carries a receiver's stage beside its name, and is absent when it is
 * simply playing — the same "state the exception" rule the banner rows follow,
 * so a healthy group of three reads as three headings and no commentary.
 */
@Composable
private fun Section(title: String, note: String? = null) {
    HorizontalDivider(Modifier.padding(top = 16.dp))
    Row(
        modifier = Modifier.fillMaxWidth().padding(top = 12.dp, bottom = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.weight(1f),
        )
        note?.let {
            Text(
                text = it,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.End,
            )
        }
    }
}

private fun stageWordFor(status: ReceiverStatus?): String? = when (val stage = status?.stage) {
    null, is ReceiverStatus.Stage.Streaming -> null
    is ReceiverStatus.Stage.Connecting -> "Connecting…"
    is ReceiverStatus.Stage.Reconnecting ->
        if (stage.attempt > 1) "Reconnecting… (attempt ${stage.attempt})" else "Reconnecting…"
    is ReceiverStatus.Stage.Failed -> stage.message
}

@Composable
private fun Stat(label: String, value: String) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(1f),
        )
        // Also weighted. Without this a long value takes whatever width it
        // wants and squeezes the label down to one character per line.
        Text(
            text = value,
            style = MaterialTheme.typography.bodyMedium,
            fontFamily = FontFamily.Monospace,
            textAlign = TextAlign.End,
            modifier = Modifier.weight(1.4f),
        )
    }
}

/**
 * Scales the unit to the value. ALAC compresses silence to almost nothing, so a
 * fixed MB display spends most of a quiet session reading "0 MB".
 */
private fun formatBytes(bytes: Long): String = when {
    bytes >= 1024 * 1024 -> "%.1f MB".format(bytes / (1024.0 * 1024.0))
    bytes >= 1024 -> "${bytes / 1024} KB"
    else -> "$bytes B"
}

private fun formatDuration(millis: Long): String {
    val totalSeconds = millis / 1000
    val hours = totalSeconds / 3600
    val minutes = (totalSeconds % 3600) / 60
    val seconds = totalSeconds % 60
    return if (hours > 0) {
        "%d:%02d:%02d".format(hours, minutes, seconds)
    } else {
        "%d:%02d".format(minutes, seconds)
    }
}
