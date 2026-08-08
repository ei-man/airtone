package com.airtone.ui.discovery

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.airtone.model.Receiver
import com.airtone.model.ReceiverStatus
import com.airtone.model.SessionState
import com.airtone.volumekeys.VolumeKeyInterception

/**
 * Shows the current session above the receiver list: what is streaming, or why
 * the last attempt failed.
 *
 * One card whatever the session holds. A receiver that failed out of several is
 * a row inside it and not a state of it — see [ReceiverLine].
 */
@Composable
fun SessionBanner(
    state: SessionState,
    volumeLevels: Map<String, Int>,
    showTechnicalDetails: Boolean,
    onVolumeChange: (String, Int) -> Unit,
    onRemove: (String) -> Unit,
    onRetry: (Receiver) -> Unit,
    onStop: () -> Unit,
    onDismissError: () -> Unit,
    onEnterPassword: (Receiver) -> Unit,
    onShowStats: () -> Unit,
    modifier: Modifier = Modifier,
) {
    when (state) {
        is SessionState.Idle -> Unit

        is SessionState.Active -> Banner(
            modifier = modifier,
            // Tinted as playing the moment anything is: with three speakers up
            // and one still connecting, the session is playing.
            container = if (state.streamingReceivers.isEmpty()) {
                MaterialTheme.colorScheme.secondaryContainer
            } else {
                MaterialTheme.colorScheme.primaryContainer
            },
            title = titleFor(state),
            detail = detailFor(state, showTechnicalDetails),
            actionLabel = actionLabelFor(state),
            onAction = onStop,
        ) {
            val grouped = state.receivers.size > 1
            // The service's order, never re-sorted by stage: a receiver that
            // blips would otherwise jump out from under the user's thumb at
            // the moment they were reaching for it.
            state.receivers.forEach { status ->
                val id = status.receiver.id
                ReceiverLine(
                    status = status,
                    level = volumeLevels[id],
                    grouped = grouped,
                    showTechnicalDetails = showTechnicalDetails,
                    onVolumeChange = { level -> onVolumeChange(id, level) },
                    onRemove = { onRemove(id) },
                    onRetry = { onRetry(status.receiver) },
                    onEnterPassword = { onEnterPassword(status.receiver) },
                )
            }
            // Both of these are about a session that is playing: the keys have
            // nothing to move and the stats have nothing to show until at
            // least one receiver is up.
            if (state.streamingReceivers.isNotEmpty()) {
                VolumeKeyPrompt()
                if (showTechnicalDetails) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Spacer(Modifier.weight(1f))
                        TextButton(
                            onClick = onShowStats,
                            modifier = Modifier.testTag("stats_button"),
                        ) { Text("Stats") }
                    }
                }
            }
        }

        is SessionState.Failed -> Banner(
            modifier = modifier,
            container = MaterialTheme.colorScheme.errorContainer,
            title = when {
                state.isBusy -> "Speaker in use"
                state.needsPassword -> "Password needed"
                else -> "Could not play"
            },
            detail = state.message,
            // A password failure has something to do about it, so that is the
            // button; dismissing is still available underneath.
            actionLabel = if (state.needsPassword) "Enter password" else "Dismiss",
            onAction = if (state.needsPassword) {
                {
                    val receiver = state.receiver
                    if (receiver != null) onEnterPassword(receiver)
                }
            } else {
                onDismissError
            },
        ) {
            if (state.needsPassword) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Spacer(Modifier.weight(1f))
                    TextButton(onClick = onDismissError) { Text("Dismiss") }
                }
            }
            // The raw socket error, for whoever wants it. It is in the
            // protocol log either way.
            if (showTechnicalDetails) {
                state.technicalDetail?.let { detail ->
                    Text(
                        text = detail,
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                        modifier = Modifier.padding(top = 4.dp, bottom = 4.dp),
                    )
                }
            }
        }
    }
}

/**
 * Who the session is playing to.
 *
 * Counts only the receivers that have not failed, exactly as the notification
 * does, so the two can never disagree about how many speakers are in use. One
 * that refused is still listed below with its reason; it is not part of what
 * is playing.
 */
private fun titleFor(state: SessionState.Active): String {
    val alive = state.activeReceivers
    if (alive.size == 1) {
        val only = alive[0]
        return when (only.stage) {
            is ReceiverStatus.Stage.Connecting -> only.receiver.displayName
            is ReceiverStatus.Stage.Reconnecting -> "Reconnecting to ${only.receiver.displayName}…"
            else -> "Streaming to ${only.receiver.displayName}"
        }
    }
    // Only ever visible for the frame between the last receiver failing and
    // the service turning that into a whole-session failure.
    if (alive.isEmpty()) return "Could not play"

    val streaming = alive.count { it.stage is ReceiverStatus.Stage.Streaming }
    return when (streaming) {
        alive.size -> "Streaming to ${alive.size} speakers"
        0 -> "Connecting to ${alive.size} speakers"
        else -> "Streaming to $streaming of ${alive.size} speakers"
    }
}

/**
 * "Cancel" only while nothing has reached the point of playing, which is what a
 * session that has not started yet has always offered. A reconnecting one has
 * audio to stop.
 */
private fun actionLabelFor(state: SessionState.Active): String {
    val starting = state.activeReceivers.all { it.stage is ReceiverStatus.Stage.Connecting }
    return if (starting) "Cancel" else "Stop"
}

/**
 * What the stream is doing, as against what the individual links are doing.
 *
 * With several receivers those are different questions and only the first one
 * belongs here: the rate and the depth are the stream's, one packet stamped
 * once, while each link's own state is on its row.
 */
private fun detailFor(state: SessionState.Active, showTechnicalDetails: Boolean): String {
    val alive = state.activeReceivers
    if (alive.size == 1) {
        // With one receiver the link is the stream, and these say more than
        // the format would.
        when (val stage = alive[0].stage) {
            is ReceiverStatus.Stage.Connecting -> return "Connecting…"
            is ReceiverStatus.Stage.Reconnecting -> return if (stage.attempt > 1) {
                "Lost the connection. Trying again (attempt ${stage.attempt})."
            } else {
                "Lost the connection. Trying again."
            }
            else -> Unit
        }
    }
    // "ALAC · 44.1 kHz · buffer 2000 ms" is meaningless to someone who just
    // wants their music on a speaker, and it was the line that made the app
    // read as a diagnostic tool. It is still one switch away.
    if (!showTechnicalDetails) return "Playing this phone's audio"

    return buildString {
        // The codec is negotiated per receiver, so it only belongs to the
        // session while there is one of them; with several it is on each row.
        if (alive.size == 1) {
            alive[0].codec?.let {
                append(it.displayName)
                append(" · ")
            }
        }
        append("${state.sampleRate / 1000f} kHz")
        // Latency arrives in frames; ms is what a person can judge. Null until
        // the first handshake answers, and then there is nothing to say yet.
        state.bufferFrames?.let { frames ->
            if (state.sampleRate > 0) append(" · buffer ${frames * 1000 / state.sampleRate} ms")
        }
    }
}

/**
 * The word under a receiver's name, and nothing at all when it is simply
 * playing.
 *
 * Stating the exception rather than the rule — the same principle as the
 * subtitle in the receiver list — is what stops three healthy speakers from
 * reading as three separate announcements.
 */
private fun statusWordFor(status: ReceiverStatus): String? = when (val stage = status.stage) {
    is ReceiverStatus.Stage.Streaming -> null
    is ReceiverStatus.Stage.Connecting -> "Connecting…"
    is ReceiverStatus.Stage.Reconnecting ->
        if (stage.attempt > 1) "Reconnecting… (attempt ${stage.attempt})" else "Reconnecting…"
    is ReceiverStatus.Stage.Failed -> stage.message
}

/**
 * True once this receiver has a level of its own to show.
 *
 * A link's level is zero until its handshake answers, and a slider at zero
 * says "Muted" — which is a real reading, and not this one. The same rule as
 * the buffer depth: better to show nothing than a number nobody measured.
 */
private val ReceiverStatus.hasReportedVolume: Boolean
    get() = stage is ReceiverStatus.Stage.Streaming || stage is ReceiverStatus.Stage.Reconnecting

/**
 * One receiver inside the session card.
 *
 * With a single receiver there is no row at all: the card's own title and
 * detail already name it and say what it is doing, so all that is left is the
 * volume — which is exactly the layout this banner has always had, and the
 * common case does not pay for the uncommon one.
 *
 * A receiver that failed out of several never turns the card red. Two speakers
 * playing and one that refused is a working session, and recolouring the whole
 * card would say the opposite; the failure gets a surface the size of the thing
 * that actually failed.
 */
@Composable
private fun ReceiverLine(
    status: ReceiverStatus,
    level: Int?,
    grouped: Boolean,
    showTechnicalDetails: Boolean,
    onVolumeChange: (Int) -> Unit,
    onRemove: () -> Unit,
    onRetry: () -> Unit,
    onEnterPassword: () -> Unit,
) {
    if (!grouped) {
        if (level != null && status.hasReportedVolume) {
            VolumeRow(level = level, onChange = onVolumeChange)
        }
        return
    }

    if (status.stage is ReceiverStatus.Stage.Failed) {
        Surface(
            color = MaterialTheme.colorScheme.errorContainer,
            contentColor = MaterialTheme.colorScheme.onErrorContainer,
            shape = MaterialTheme.shapes.small,
            modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp),
        ) {
            ReceiverLineBody(
                status = status,
                level = level,
                showTechnicalDetails = showTechnicalDetails,
                onVolumeChange = onVolumeChange,
                onRemove = onRemove,
                onRetry = onRetry,
                onEnterPassword = onEnterPassword,
            )
        }
    } else {
        // The same inset as the surface above, so a row does not shift
        // sideways when its receiver fails or recovers.
        Column(Modifier.fillMaxWidth().padding(vertical = 2.dp)) {
            ReceiverLineBody(
                status = status,
                level = level,
                showTechnicalDetails = showTechnicalDetails,
                onVolumeChange = onVolumeChange,
                onRemove = onRemove,
                onRetry = onRetry,
                onEnterPassword = onEnterPassword,
            )
        }
    }
}

@Composable
private fun ReceiverLineBody(
    status: ReceiverStatus,
    level: Int?,
    showTechnicalDetails: Boolean,
    onVolumeChange: (Int) -> Unit,
    onRemove: () -> Unit,
    onRetry: () -> Unit,
    onEnterPassword: () -> Unit,
) {
    val failure = status.stage as? ReceiverStatus.Stage.Failed
    val name = status.receiver.displayName

    Column(Modifier.padding(horizontal = 8.dp, vertical = 4.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(name, style = MaterialTheme.typography.titleSmall)
                statusWordFor(status)?.let { word ->
                    Spacer(Modifier.size(2.dp))
                    Text(word, style = MaterialTheme.typography.bodySmall)
                }
                if (showTechnicalDetails) {
                    failure?.technicalDetail?.let { detail ->
                        Text(
                            text = detail,
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace,
                            modifier = Modifier.padding(top = 2.dp),
                        )
                    }
                }
            }
            // The one thing to do about the failure, where there is one.
            when {
                failure?.needsPassword == true ->
                    TextButton(onClick = onEnterPassword) { Text("Enter password") }
                // Adding a receiver that is already listed as failed replaces
                // the failed row, so "Try again" needs no API of its own.
                failure?.isBusy == true ->
                    TextButton(onClick = onRetry) { Text("Try again") }
            }
            IconButton(onClick = onRemove) {
                Icon(
                    imageVector = Icons.Default.Close,
                    contentDescription = if (failure == null) {
                        "Stop playing to $name"
                    } else {
                        "Remove $name"
                    },
                )
            }
        }
        if (level != null && status.hasReportedVolume) {
            VolumeRow(level = level, onChange = onVolumeChange, showLabel = false)
        }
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
    extra: @Composable (() -> Unit)? = null,
) {
    Card(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp)
            // Tagged because the banner's own presence is the answer to "is
            // anything playing", and every word inside it varies with state.
            .testTag("session_banner"),
        colors = CardDefaults.cardColors(containerColor = container),
    ) {
        Column(Modifier.padding(start = 16.dp, end = 8.dp, top = 12.dp, bottom = 8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(
                        text = title,
                        style = MaterialTheme.typography.titleSmall,
                        modifier = Modifier.testTag("session_title"),
                    )
                    Spacer(Modifier.size(2.dp))
                    Text(
                        text = detail,
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.testTag("session_detail"),
                    )
                }
                // The one button whose label is never the same twice — Stop,
                // Cancel, Dismiss and Enter password are all this node.
                TextButton(onClick = onAction, modifier = Modifier.testTag("session_action")) {
                    Text(actionLabel)
                }
            }
            extra?.invoke()
        }
    }
}

/**
 * Offers global volume-key interception, in the builds that have it.
 *
 * Compiles away entirely in the Play distribution, where `isSupported` is a
 * const false and the accessibility service does not exist.
 */
@Composable
private fun VolumeKeyPrompt() {
    if (!VolumeKeyInterception.isSupported) return

    val context = LocalContext.current
    var enabled by remember { mutableStateOf(VolumeKeyInterception.isEnabled(context)) }

    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                enabled = VolumeKeyInterception.isEnabled(context)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    if (enabled) return

    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(
            text = "Let the volume keys work from any app",
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.weight(1f),
        )
        TextButton(
            onClick = { VolumeKeyInterception.settingsIntent()?.let(context::startActivity) },
        ) {
            Text("Set up")
        }
    }
}

/**
 * Receiver volume. The slider is driven by the level the receiver reported, so
 * it also moves when the volume is changed from the speaker itself or by the
 * hardware keys.
 *
 * [showLabel] is off for a receiver in a group, where the name directly above
 * the slider already says whose volume this is and a second column of "Volume"
 * repeated down the card says nothing.
 */
@Composable
private fun VolumeRow(level: Int, onChange: (Int) -> Unit, showLabel: Boolean = true) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(end = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (showLabel) {
            // A text label rather than an icon: the volume glyphs live only in
            // material-icons-extended, which is a large dependency for two shapes.
            Text(
                text = if (level == 0) "Muted" else "Volume",
                style = MaterialTheme.typography.labelMedium,
                modifier = Modifier.width(52.dp),
            )
            Spacer(Modifier.size(8.dp))
        }
        Slider(
            value = level.toFloat(),
            onValueChange = { onChange(it.roundToInt()) },
            valueRange = 0f..100f,
            modifier = Modifier.weight(1f).testTag("volume_slider"),
        )
        Spacer(Modifier.size(12.dp))
        Text(
            text = "$level",
            style = MaterialTheme.typography.labelMedium,
            modifier = Modifier.width(28.dp),
        )
    }
}
