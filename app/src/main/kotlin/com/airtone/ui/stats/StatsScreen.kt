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
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.airtone.AirToneApplication
import com.airtone.model.SessionStats
import com.airtone.model.bitrateBetween
import kotlinx.coroutines.delay

/** Twice a second: fast enough to look live, slow enough to cost nothing. */
private const val SAMPLE_INTERVAL_MILLIS = 500L

/**
 * Live session figures.
 *
 * Polls the session while it is on screen and stops the moment it leaves, so
 * there is no background sampling to suspend. Everything shown is measured;
 * figures that M5 will produce are listed separately as not yet measured rather
 * than displayed as zero, which would be indistinguishable from a real zero.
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
    val bitrate = current?.let { bitrateBetween(samples?.first, it) }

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

            Section("Stream")
            Stat("Format", current.codec.displayName)
            Stat("Sample rate", "${current.sampleRate / 1000f} kHz")
            Stat("Bitrate", bitrate?.let { "${it / 1000} kbps" } ?: "measuring…")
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

            Section("Network")
            Stat("Packets sent", current.packetsSent.toString())
            Stat("Data sent", formatBytes(current.bytesSent))
            Stat("Sync packets sent", current.syncsSent.toString())
            Stat(
                label = "Clock queries answered",
                value = if (current.timingRequests == 0L) {
                    "0 — the receiver never asked"
                } else {
                    current.timingRequests.toString()
                },
            )
            Stat("Resend requests received", current.resendRequests.toString())

            Section("Latency")
            Stat("Receiver buffer (advertised)", "${current.advertisedLatencyMillis} ms")

            Section("Not yet measured")
            Text(
                text = "These come from the sync and retransmission work in the " +
                    "final milestone. They are listed here rather than shown as " +
                    "zero, because a zero would look like a real measurement.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(bottom = 8.dp),
            )
            Stat("Packets resent", "not yet measured")
            Stat("Buffer occupancy", "not yet measured")
            Stat("Clock correction applied", "not yet measured")
            Stat("Round-trip to receiver", "not yet measured")
        }
    }
}

@Composable
private fun Section(title: String) {
    HorizontalDivider(Modifier.padding(top = 16.dp))
    Text(
        text = title,
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(top = 12.dp, bottom = 4.dp),
    )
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
