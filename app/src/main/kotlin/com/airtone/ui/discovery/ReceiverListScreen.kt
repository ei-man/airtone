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
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Settings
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
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.airtone.model.Receiver
import com.airtone.model.ReceiverStatus
import com.airtone.model.SessionState
import kotlinx.coroutines.delay

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ReceiverListScreen(
    state: DiscoveryUiState,
    sessionState: SessionState,
    volumeLevels: Map<String, Int>,
    /** Shows the protocol detail and the capability inspector. See settings. */
    showTechnicalDetails: Boolean,
    onVolumeChange: (String, Int) -> Unit,
    onReceiverClick: (Receiver) -> Unit,
    onPlay: (Receiver) -> Unit,
    onAdd: (Receiver) -> Unit,
    onRemove: (String) -> Unit,
    onStop: () -> Unit,
    onDismissError: () -> Unit,
    onEnterPassword: (Receiver) -> Unit,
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
                volumeLevels = volumeLevels,
                showTechnicalDetails = showTechnicalDetails,
                onVolumeChange = onVolumeChange,
                onRemove = onRemove,
                // "Try again" on a failed row is an add: the service replaces
                // a failed link with a fresh one for the same receiver.
                onRetry = onAdd,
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
                            session = sessionState,
                            showTechnicalDetails = showTechnicalDetails,
                            onReceiverClick = onReceiverClick,
                            onPlay = onPlay,
                            onAdd = onAdd,
                            onRemove = onRemove,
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
    session: SessionState,
    showTechnicalDetails: Boolean,
    onReceiverClick: (Receiver) -> Unit,
    onPlay: (Receiver) -> Unit,
    onAdd: (Receiver) -> Unit,
    onRemove: (String) -> Unit,
) {
    // No progress bar across the top. Discovery genuinely never stops, but a
    // permanently animating indicator reads as "something is stuck", and it was
    // the single strongest reason the list looked like a diagnostic tool. The
    // list updates itself; that is the feedback.
    LazyColumn(
        modifier = Modifier.testTag("receiver_list"),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        items(receivers, key = { it.id }) { receiver ->
            ReceiverCard(
                receiver = receiver,
                status = session.statusFor(receiver.id),
                sessionLive = session.isActive,
                // Null with nothing playing, which is what makes every card
                // compatible when there is no group to be compatible with.
                groupSampleRate = (session as? SessionState.Active)?.sampleRate,
                showTechnicalDetails = showTechnicalDetails,
                onClick = { onPlay(receiver) },
                onAdd = { onAdd(receiver) },
                onRemove = { onRemove(receiver.id) },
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
 *
 * Tapping the card plays here, and that is one sentence whether or not
 * something is already playing: with a session live it moves the audio, which
 * costs no capture consent. The only additions while a session is live are the
 * trailing `+` — play here *as well* — and the `×` that takes a speaker back
 * out. With nothing playing neither exists and this is the card it has always
 * been, which is the whole of what a first-time user meets.
 */
@Composable
private fun ReceiverCard(
    receiver: Receiver,
    /** This receiver's place in the live session, or null if it is not in it. */
    status: ReceiverStatus?,
    sessionLive: Boolean,
    groupSampleRate: Int?,
    showTechnicalDetails: Boolean,
    onClick: () -> Unit,
    onAdd: () -> Unit,
    onRemove: () -> Unit,
    onInspect: () -> Unit,
) {
    val caps = receiver.capabilities
    // One rate for the whole group: there is one resampler and one packet, so
    // a receiver at another rate cannot join this session. It is still
    // perfectly playable on its own once this session has stopped, which is
    // why it is disabled with a reason rather than hidden.
    val compatible = groupSampleRate == null || caps.sampleRate == groupSampleRate
    val playable = caps.isSupported && status == null && compatible

    Card(
        onClick = onClick,
        enabled = playable,
        // Without this a screen reader announces the speaker's name and
        // nothing about what tapping does: the play glyph is decorative now
        // that the whole card is the action, so the label has to live here.
        // Every card carries the same tag: what distinguishes them is the name
        // inside, and one tag that lists them all answers "which speakers are
        // on screen" in a single query.
        modifier = Modifier
            .fillMaxWidth()
            .testTag("receiver_card")
            .semantics {
                if (playable) onClick(label = "Play to ${receiver.displayName}", action = null)
            },
        // Tinted for a receiver that is in the session and has not failed. A
        // failed one keeps the ordinary surface and says why in its subtitle;
        // tinting it as though it were playing would be a lie, and tinting it
        // red would make one refusal look like a broken session.
        colors = if (status?.isLive == true) {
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
                subtitleFor(
                    receiver = receiver,
                    status = status,
                    sessionLive = sessionLive,
                    compatible = compatible,
                    showTechnicalDetails = showTechnicalDetails,
                )?.let { subtitle ->
                    Spacer(Modifier.size(2.dp))
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = when {
                            status?.isLive == true -> MaterialTheme.colorScheme.onPrimaryContainer
                            // A failure reads the same way here as the
                            // unsupported reason does below.
                            status != null -> MaterialTheme.colorScheme.error
                            else -> MaterialTheme.colorScheme.onSurfaceVariant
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

                // A button, not the tick this used to be: the tick said what
                // the card's own tint and subtitle already said, and this says
                // the one thing neither of them could.
                status != null -> IconButton(onClick = onRemove) {
                    Icon(
                        imageVector = Icons.Default.Close,
                        contentDescription = if (status.isLive) {
                            "Stop playing to ${receiver.displayName}"
                        } else {
                            "Remove ${receiver.displayName}"
                        },
                    )
                }

                sessionLive && compatible -> IconButton(onClick = onAdd) {
                    Icon(
                        imageVector = Icons.Default.Add,
                        contentDescription = "Also play on ${receiver.displayName}",
                        tint = MaterialTheme.colorScheme.primary,
                    )
                }

                // A receiver that cannot join the live group gets no control
                // at all. The subtitle says why; a button whose only possible
                // outcome is a refusal is worse than no button.
                sessionLive -> Unit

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
    status: ReceiverStatus?,
    sessionLive: Boolean,
    compatible: Boolean,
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
        status != null -> memberWord(status)
        // Only ever said while a session is live, because it is only true of
        // this session: on its own the speaker is perfectly playable.
        sessionLive && !compatible -> "Cannot play at the same time as the others"
        !caps.isSupported -> null // The reason is shown in full below.
        caps.requiresPassword -> "Needs a password"
        else -> null
    }
}

/**
 * What a receiver already in the session says here.
 *
 * The same words the banner uses, minus its attempt count: this is a list of
 * speakers rather than a report on one, and the banner is the place that
 * carries how many times a receiver has tried.
 */
private fun memberWord(status: ReceiverStatus): String = when (val stage = status.stage) {
    is ReceiverStatus.Stage.Streaming -> "Playing"
    is ReceiverStatus.Stage.Connecting -> "Connecting…"
    is ReceiverStatus.Stage.Reconnecting -> "Reconnecting…"
    is ReceiverStatus.Stage.Failed -> stage.message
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
            // Covers looking, found nothing, and discovery failed: whichever
            // of those the list is in, this is where it says so.
            modifier = Modifier.testTag("discovery_message"),
        )
    }
}
