package com.airtone.ui.discovery

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import com.airtone.model.AirPlayVersion
import com.airtone.model.AudioCodec
import com.airtone.model.Protocol
import com.airtone.model.Receiver

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ReceiverDetailsScreen(
    receiver: Receiver,
    /** True while a session is running that this receiver is not already part of. */
    canAdd: Boolean,
    onBack: () -> Unit,
    onStream: () -> Unit,
    onAdd: () -> Unit,
    airPlayVersion: AirPlayVersion = AirPlayVersion.AUTOMATIC,
    /** This receiver fell back to AirPlay 1 before and is remembered as such. */
    airPlay1Only: Boolean = false,
) {
    val caps = receiver.capabilities
    val airplay = Protocol.AIRPLAY in receiver.protocols
    val renderer = receiver.dlna

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(receiver.displayName) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                },
            )
        },
    ) { insets ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(insets),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (receiver.isSupported) {
                item {
                    Button(onClick = onStream, modifier = Modifier.fillMaxWidth()) {
                        Text("Stream system audio here")
                    }
                }
                // Only while there is a session to join. The filled button above
                // moves the audio here; this one leaves the others playing, so
                // the weaker emphasis matches the smaller commitment.
                if (canAdd) {
                    item {
                        OutlinedButton(onClick = onAdd, modifier = Modifier.fillMaxWidth()) {
                            Text("Also play here")
                        }
                    }
                }
            }

            if (!receiver.isSupported) {
                item {
                    Card(
                        colors = CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.errorContainer,
                        ),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(Modifier.padding(16.dp)) {
                            Text(
                                "Cannot stream to this receiver",
                                style = MaterialTheme.typography.titleSmall,
                            )
                            Spacer(Modifier.size(4.dp))
                            Text(
                                receiver.unsupportedReason.orEmpty(),
                                style = MaterialTheme.typography.bodyMedium,
                            )
                        }
                    }
                }
            }

            item {
                DetailSection("Streaming") {
                    DetailRow("Protocol", receiver.protocol.label)
                    DetailRow("Speaks", receiver.protocols.joinToString { it.label })
                    DetailRow(
                        "Will stream as",
                        when {
                            receiver.protocol == Protocol.DLNA -> "Uncompressed PCM over HTTP (WAV)"
                            caps.preferredCodec == AudioCodec.PCM -> "Uncompressed PCM (no encoding)"
                            caps.preferredCodec == AudioCodec.ALAC -> "ALAC (lossless)"
                            else -> "unavailable"
                        },
                    )
                }
            }

            if (renderer != null) {
                item {
                    DetailSection("DLNA renderer") {
                        DetailRow("Unique device name", renderer.udn, monospace = true)
                        renderer.manufacturer?.let { DetailRow("Manufacturer", it) }
                        renderer.model?.let { DetailRow("Model", it) }
                        DetailRow("Description", renderer.descriptionUrl, monospace = true)
                        DetailRow("AVTransport", renderer.avTransportUrl, monospace = true)
                        DetailRow(
                            "RenderingControl",
                            renderer.renderingControlUrl ?: "none — volume stays on the speaker",
                            monospace = renderer.renderingControlUrl != null,
                        )
                    }
                }
            }

            if (airplay) item {
                DetailSection("Audio") {
                    DetailRow(
                        "Compression formats",
                        caps.codecs
                            .sortedBy { it.txtValue }
                            .joinToString { it.displayName }
                            .ifEmpty { "none advertised" },
                    )
                    if (caps.codecPreferenceOrder.size > 1) {
                        DetailRow(
                            "If that fails",
                            caps.codecPreferenceOrder.drop(1).joinToString { it.displayName },
                        )
                    }
                    // Most receivers omit sr/ss/ch entirely and rely on the
                    // RAOP defaults, so say which values were actually sent.
                    DetailRow(
                        "Sample rate",
                        "${caps.sampleRate} Hz".orDefaulted(caps.isAdvertised("sr")),
                    )
                    DetailRow(
                        "Sample size",
                        "${caps.sampleSize}-bit".orDefaulted(caps.isAdvertised("ss")),
                    )
                    DetailRow(
                        "Channels",
                        (if (caps.channels == 2) "2 (stereo)" else caps.channels.toString())
                            .orDefaulted(caps.isAdvertised("ch")),
                    )
                }
            }

            if (airplay) item {
                DetailSection("Security") {
                    DetailRow(
                        "Encryption offered",
                        caps.encryptionTypes
                            .sortedBy { it.txtValue }
                            .joinToString { it.displayName },
                    )
                    DetailRow(
                        "Will negotiate",
                        caps.preferredEncryption?.displayName ?: "unsupported",
                    )
                    DetailRow("Password required", if (caps.requiresPassword) "Yes" else "No")
                }
            }

            if (airplay) item {
                DetailSection("Metadata support") {
                    DetailRow("Track text", yesNo(caps.metadata.text))
                    DetailRow("Artwork", yesNo(caps.metadata.artwork))
                    DetailRow("Playback position", yesNo(caps.metadata.progress))
                }
            }

            item {
                DetailSection("Device") {
                    DetailRow("Address", if (airplay) "${receiver.host}:${receiver.port}" else receiver.host)
                    receiver.hardwareAddress?.let { DetailRow("Hardware address", it) }
                    receiver.model?.let { DetailRow("Model", it) }
                    if (airplay) {
                        caps.serverVersion?.let { DetailRow("Server version", it) }
                        DetailRow(
                            "Transport",
                            caps.transports.joinToString().ifEmpty { "unspecified" },
                        )
                        DetailRow(
                            "AirPlay 2 capable",
                            when {
                                !caps.isAirPlay2Capable && !caps.supportsAirPlay2 -> "No"
                                airPlayVersion == AirPlayVersion.AIRPLAY_1 -> "Yes — AirPlay 1 chosen in Settings"
                                airPlayVersion == AirPlayVersion.AIRPLAY_2 -> "Yes — streams over AirPlay 2"
                                !caps.supportsAirPlay2 -> "Yes — streams over AirPlay 1"
                                airPlay1Only -> "Yes — AirPlay 1, after AirPlay 2 failed here"
                                else -> "Yes — streams over AirPlay 2"
                            },
                        )
                    }
                }
            }

            if (airplay) item {
                DetailSection("Raw service record") {
                    DetailRow("Service name", receiver.id, monospace = true)
                    if (caps.unknownKeys.isEmpty()) {
                        DetailRow("Unrecognised keys", "none")
                    } else {
                        caps.unknownKeys.toSortedMap().forEach { (key, value) ->
                            DetailRow(key, value, monospace = true)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun DetailSection(title: String, content: @Composable () -> Unit) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp)) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.primary,
            )
            Spacer(Modifier.size(8.dp))
            content()
        }
    }
}

@Composable
private fun DetailRow(label: String, value: String, monospace: Boolean = false) {
    Row(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.width(150.dp),
        )
        Spacer(Modifier.width(8.dp))
        Text(
            text = value,
            style = if (monospace) {
                MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace)
            } else {
                MaterialTheme.typography.bodyMedium
            },
            modifier = Modifier.weight(1f),
        )
    }
    HorizontalDivider(color = MaterialTheme.colorScheme.surfaceVariant)
}

private fun yesNo(value: Boolean) = if (value) "Yes" else "No"

/** Marks values the receiver did not advertise and that we defaulted. */
private fun String.orDefaulted(advertised: Boolean) =
    if (advertised) this else "$this (assumed)"
