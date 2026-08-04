package com.airtone.ui.discovery

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.airtone.model.SessionState

/**
 * Shows the current session above the receiver list: what is streaming, or why
 * the last attempt failed.
 */
@Composable
fun SessionBanner(
    state: SessionState,
    onStop: () -> Unit,
    onDismissError: () -> Unit,
    modifier: Modifier = Modifier,
) {
    when (state) {
        is SessionState.Idle -> Unit

        is SessionState.Connecting -> Banner(
            modifier = modifier,
            container = MaterialTheme.colorScheme.secondaryContainer,
            title = state.receiver.displayName,
            detail = "Connecting…",
            actionLabel = "Cancel",
            onAction = onStop,
        )

        is SessionState.Streaming -> Banner(
            modifier = modifier,
            container = MaterialTheme.colorScheme.primaryContainer,
            title = "Streaming to ${state.receiver.displayName}",
            detail = buildString {
                append(state.codec.displayName)
                append(" · ")
                append("${state.sampleRate / 1000f} kHz")
                append(" · buffer ")
                // Latency arrives in frames; milliseconds is what a person can judge.
                append("${state.latencyFrames * 1000 / state.sampleRate} ms")
            },
            actionLabel = "Stop",
            onAction = onStop,
        )

        is SessionState.Failed -> Banner(
            modifier = modifier,
            container = MaterialTheme.colorScheme.errorContainer,
            title = when {
                state.isBusy -> "Receiver in use"
                state.needsPassword -> "Password required"
                else -> "Could not stream"
            },
            detail = state.message,
            actionLabel = "Dismiss",
            onAction = onDismissError,
        )
    }
}

@Composable
private fun Banner(
    container: androidx.compose.ui.graphics.Color,
    title: String,
    detail: String,
    actionLabel: String,
    onAction: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Card(
        modifier = modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
        colors = CardDefaults.cardColors(containerColor = container),
    ) {
        Row(
            modifier = Modifier.padding(start = 16.dp, end = 8.dp, top = 12.dp, bottom = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.titleSmall)
                Spacer(Modifier.size(2.dp))
                Text(detail, style = MaterialTheme.typography.bodySmall)
            }
            TextButton(onClick = onAction) { Text(actionLabel) }
        }
    }
}
