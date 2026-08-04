package com.airtone.ui.discovery

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.airtone.model.Receiver

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ReceiverListScreen(
    state: DiscoveryUiState,
    onReceiverClick: (Receiver) -> Unit,
) {
    Scaffold(
        topBar = { TopAppBar(title = { Text("AirPlay receivers") }) },
    ) { insets ->
        Box(Modifier.fillMaxSize().padding(insets)) {
            when (state) {
                is DiscoveryUiState.Starting -> CenteredMessage("Starting discovery…", busy = true)

                is DiscoveryUiState.Failed -> CenteredMessage(state.message, busy = false)

                is DiscoveryUiState.Receivers -> if (state.receivers.isEmpty()) {
                    CenteredMessage(
                        "Looking for receivers on this network…",
                        busy = true,
                    )
                } else {
                    ReceiverList(state.receivers, onReceiverClick)
                }
            }
        }
    }
}

@Composable
private fun ReceiverList(
    receivers: List<Receiver>,
    onReceiverClick: (Receiver) -> Unit,
) {
    Column {
        // Discovery is continuous, so the bar stays: receivers can still
        // appear or disappear at any moment.
        LinearProgressIndicator(Modifier.fillMaxWidth())
        LazyColumn(
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            items(receivers, key = { it.id }) { receiver ->
                ReceiverCard(receiver) { onReceiverClick(receiver) }
            }
        }
    }
}

@Composable
private fun ReceiverCard(receiver: Receiver, onClick: () -> Unit) {
    val caps = receiver.capabilities
    Card(onClick = onClick, modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.padding(16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text(receiver.displayName, style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.size(2.dp))
                Text(
                    text = buildString {
                        append(caps.preferredCodec?.displayName ?: "No lossless format")
                        append(" · ")
                        append("${caps.sampleRate / 1000f} kHz")
                        append(" · ")
                        append(if (caps.channels == 2) "Stereo" else "${caps.channels} ch")
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (!caps.isSupported) {
                    Spacer(Modifier.size(4.dp))
                    Text(
                        text = caps.unsupportedReason.orEmpty(),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }

            if (caps.requiresPassword) {
                Icon(
                    imageVector = Icons.Default.Lock,
                    contentDescription = "Password required",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.width(8.dp))
            }
            if (!caps.isSupported) {
                Icon(
                    imageVector = Icons.Default.Warning,
                    contentDescription = "Unsupported",
                    tint = MaterialTheme.colorScheme.error,
                )
            }
        }
    }
}

@Composable
private fun CenteredMessage(message: String, busy: Boolean) {
    Column(
        modifier = Modifier.fillMaxSize().padding(32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        if (busy) {
            CircularProgressIndicator()
            Spacer(Modifier.size(16.dp))
        }
        Text(
            text = message,
            style = MaterialTheme.typography.bodyLarge,
            textAlign = TextAlign.Center,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}
