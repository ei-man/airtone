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
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.airtone.model.Receiver
import com.airtone.model.SessionState
import kotlinx.coroutines.delay

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ReceiverListScreen(
    state: DiscoveryUiState,
    sessionState: SessionState,
    volumeLevel: Int?,
    /** Shows the protocol detail and the capability inspector. See settings. */
    showTechnicalDetails: Boolean,
    onVolumeChange: (Int) -> Unit,
    onReceiverClick: (Receiver) -> Unit,
    onStream: (Receiver) -> Unit,
    onStop: () -> Unit,
    onDismissError: () -> Unit,
    onEnterPassword: () -> Unit,
    onSettings: () -> Unit,
    onShowStats: () -> Unit,
) {
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Speakers") },
                actions = {
                    IconButton(onClick = onSettings) {
                        Icon(Icons.Default.Settings, contentDescription = "Settings")
                    }
                },
            )
        },
    ) { insets ->
        Column(Modifier.fillMaxSize().padding(insets)) {
            SessionBanner(
                state = sessionState,
                volumeLevel = volumeLevel,
                showTechnicalDetails = showTechnicalDetails,
                onVolumeChange = onVolumeChange,
                onStop = onStop,
                onDismissError = onDismissError,
                onEnterPassword = onEnterPassword,
                onShowStats = onShowStats,
            )

            Box(Modifier.fillMaxSize()) {
                when (state) {
                    is DiscoveryUiState.Starting ->
                        CenteredMessage("Looking for speakers…", busy = true)

                    is DiscoveryUiState.Failed -> CenteredMessage(state.message, busy = false)

                    is DiscoveryUiState.Receivers -> if (state.receivers.isEmpty()) {
                        EmptyState()
                    } else {
                        ReceiverList(
                            receivers = state.receivers,
                            activeReceiverId = sessionState.activeReceiver?.id,
                            showTechnicalDetails = showTechnicalDetails,
                            onReceiverClick = onReceiverClick,
                            onStream = onStream,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ReceiverList(
    receivers: List<Receiver>,
    activeReceiverId: String?,
    showTechnicalDetails: Boolean,
    onReceiverClick: (Receiver) -> Unit,
    onStream: (Receiver) -> Unit,
) {
    // No progress bar across the top. Discovery genuinely never stops, but a
    // permanently animating indicator reads as "something is stuck", and it was
    // the single strongest reason the list looked like a diagnostic tool. The
    // list updates itself; that is the feedback.
    LazyColumn(
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        items(receivers, key = { it.id }) { receiver ->
            ReceiverCard(
                receiver = receiver,
                isActive = receiver.id == activeReceiverId,
                showTechnicalDetails = showTechnicalDetails,
                onClick = { onStream(receiver) },
                onInspect = { onReceiverClick(receiver) },
            )
        }
    }
}

/**
 * One speaker.
 *
 * The whole card starts streaming, rather than a small play button doing it and
 * the card opening an inspector — playing to this speaker is the only thing
 * most people ever want here, so it gets the largest possible target. The
 * capability inspector moves to an explicit icon that only appears when
 * technical details are switched on.
 */
@Composable
private fun ReceiverCard(
    receiver: Receiver,
    isActive: Boolean,
    showTechnicalDetails: Boolean,
    onClick: () -> Unit,
    onInspect: () -> Unit,
) {
    val caps = receiver.capabilities
    val playable = caps.isSupported && !isActive

    Card(
        onClick = onClick,
        enabled = playable,
        // Without this a screen reader announces the speaker's name and
        // nothing about what tapping does: the play glyph is decorative now
        // that the whole card is the action, so the label has to live here.
        modifier = Modifier
            .fillMaxWidth()
            .semantics {
                if (playable) onClick(label = "Play to ${receiver.displayName}", action = null)
            },
        colors = if (isActive) {
            CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.primaryContainer,
                contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
            )
        } else {
            CardDefaults.cardColors()
        },
    ) {
        Row(
            modifier = Modifier.padding(start = 16.dp, end = 8.dp, top = 16.dp, bottom = 16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text(receiver.displayName, style = MaterialTheme.typography.titleMedium)
                subtitleFor(receiver, isActive, showTechnicalDetails)?.let { subtitle ->
                    Spacer(Modifier.size(2.dp))
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = if (isActive) {
                            MaterialTheme.colorScheme.onPrimaryContainer
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                    )
                }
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
            if (showTechnicalDetails) {
                IconButton(onClick = onInspect) {
                    Icon(
                        imageVector = Icons.Outlined.Info,
                        contentDescription = "Details for ${receiver.displayName}",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            when {
                !caps.isSupported -> Icon(
                    imageVector = Icons.Default.Warning,
                    contentDescription = "Cannot be used",
                    tint = MaterialTheme.colorScheme.error,
                    modifier = Modifier.padding(end = 8.dp),
                )

                // A tick, not a speaker glyph: the volume icons live only in
                // material-icons-extended, and the switch dialog already marks
                // the active receiver this way.
                isActive -> Icon(
                    imageVector = Icons.Default.Check,
                    contentDescription = "Playing here",
                    modifier = Modifier.padding(end = 8.dp),
                )

                else -> Icon(
                    imageVector = Icons.Default.PlayArrow,
                    contentDescription = null, // The card itself carries the action.
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(end = 8.dp),
                )
            }
        }
    }
}

/**
 * What sits under the speaker's name.
 *
 * Nothing at all in the ordinary case: the codec and sample rate were on every
 * card and told a normal user nothing they could act on. Only states that
 * matter — playing here, or unusable — earn a line of their own.
 */
private fun subtitleFor(
    receiver: Receiver,
    isActive: Boolean,
    showTechnicalDetails: Boolean,
): String? {
    val caps = receiver.capabilities
    if (showTechnicalDetails) {
        return buildString {
            append(caps.preferredCodec?.displayName ?: "No lossless format")
            append(" · ")
            append("${caps.sampleRate / 1000f} kHz")
            append(" · ")
            append(if (caps.channels == 2) "Stereo" else "${caps.channels} ch")
        }
    }
    return when {
        isActive -> "Playing"
        !caps.isSupported -> null // The reason is shown in full below.
        caps.requiresPassword -> "Needs a password"
        else -> null
    }
}

/**
 * Nothing found yet.
 *
 * Spins for [SEARCH_PATIENCE_SECONDS] and then stops, because an indicator
 * that never stops is the same lie as the progress bar that used to sit across
 * the top of this list: it says "wait" long after waiting has stopped being
 * the answer. Discovery genuinely keeps running — a speaker appearing later
 * still shows up — so the message switches from "looking" to what to check.
 */
@Composable
private fun EmptyState() {
    var patient by remember { mutableStateOf(true) }
    LaunchedEffect(Unit) {
        delay(SEARCH_PATIENCE_SECONDS * 1000L)
        patient = false
    }

    if (patient) {
        CenteredMessage("Looking for speakers…", busy = true)
    } else {
        CenteredMessage(
            message = "No speakers found.\n\n" +
                "Check the speaker is switched on, and that this phone is on " +
                "the same Wi-Fi network as it.\n\n" +
                "AirTone keeps looking, so one will appear here as soon as it " +
                "is reachable.",
            busy = false,
        )
    }
}

/** Long enough for mDNS on a slow network, short enough not to feel stuck. */
private const val SEARCH_PATIENCE_SECONDS = 20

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
