package com.airtone.ui.speakers

import android.os.SystemClock
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.material.icons.outlined.Warning
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.airtone.model.AirPlayVolume
import com.airtone.model.Protocol
import com.airtone.model.Receiver
import com.airtone.model.ReceiverStatus
import com.airtone.model.SessionState
import com.airtone.ui.iconRes
import com.airtone.ui.theme.ChipStyle
import com.airtone.ui.theme.LocalLook
import java.util.Locale
import kotlinx.coroutines.delay

/** What switching this row on would do, once it is not already on. */
private enum class RowIntent {
    START,
    RETRY,
    /** Another device has it: playing here would take it back, which is the user's call. */
    TAKE_BACK,
    PASSWORD,
    NONE,
}

private fun intentFor(
    receiver: Receiver,
    status: ReceiverStatus?,
    session: SessionState,
): RowIntent {
    val groupRate = (session as? SessionState.Active)?.sampleRate
    if (!receiver.isSupported || (groupRate != null && !receiver.canStreamAt(groupRate))) return RowIntent.NONE

    val failure = status?.stage as? ReceiverStatus.Stage.Failed
        ?: (session as? SessionState.Failed)?.takeIf { it.receiver?.sameSpeakerAs(receiver) == true }?.failure
    return when {
        failure?.needsPassword == true -> RowIntent.PASSWORD
        failure?.isBusy == true -> RowIntent.TAKE_BACK
        failure != null -> RowIntent.RETRY
        status != null -> RowIntent.NONE
        else -> RowIntent.START
    }
}

@Composable
internal fun SpeakerRow(receiver: Receiver, controls: SpeakerControls) {
    val scheme = MaterialTheme.colorScheme
    val session = controls.session
    val status = session.statusFor(receiver)
    val intent = intentFor(receiver, status, session)
    // A receiver at another rate can't join, but plays on its own.
    val groupSampleRate = (session as? SessionState.Active)?.sampleRate
    val compatible = groupSampleRate == null || receiver.canStreamAt(groupSampleRate)
    val member = status?.isLive == true

    // The row and its switch are one gesture. Adding a failed receiver retries it.
    val toggle = {
        when {
            member -> controls.onRemove(status.receiver.id)
            intent == RowIntent.PASSWORD -> controls.onEnterPassword(receiver)
            intent == RowIntent.NONE -> Unit
            session.isActive -> controls.onAdd(receiver)
            else -> controls.onPlay(receiver)
        }
    }

    val actionLabel = when {
        member -> "Stop playing to ${receiver.displayName}"
        intent == RowIntent.PASSWORD -> "Enter the password for ${receiver.displayName}"
        intent == RowIntent.NONE -> null
        session.isActive -> "Also play on ${receiver.displayName}"
        else -> "Start playing to ${receiver.displayName}"
    }

    var editing by rememberSaveable { mutableStateOf(false) }
    if (editing) {
        SpeakerSheet(receiver = receiver, controls = controls, onDismiss = { editing = false })
    }

    val subtitle = subtitleFor(
        receiver = receiver,
        status = status,
        session = session,
        intent = intent,
        compatible = compatible,
        showTechnicalDetails = controls.showTechnicalDetails,
        now = rememberClock(ticking = (status?.stage as? ReceiverStatus.Stage.Reconnecting)?.givesUpAt != null),
    )
    // Taken over isn't an error: another device has it.
    val sessionFailed = (session as? SessionState.Failed)?.takeIf { it.receiver?.sameSpeakerAs(receiver) == true }?.failure
    val failed = (status?.stage as? ReceiverStatus.Stage.Failed)?.isBusy == false ||
        intent == RowIntent.RETRY ||
        (sessionFailed != null && !sessionFailed.isBusy)

    SpeakerListItem(
        itemModifier = Modifier
            .clickable(enabled = member || intent != RowIntent.NONE, onClick = toggle)
            .semantics {
                actionLabel?.let { onClick(label = it, action = null) }
            },
        leading = {
            Icon(
                painter = painterResource(receiver.kind.iconRes),
                contentDescription = if (member) "Currently streaming here" else null,
                tint = if (member) scheme.primary else scheme.onSurfaceVariant,
                modifier = Modifier.size(GLYPH_WIDTH),
            )
        },
        name = receiver.displayName,
        nameColor = scheme.onSurface,
        supporting = subtitle?.let {
            {
                Text(
                    text = it,
                    // bodyMedium truncates before the sample rate.
                    style = MaterialTheme.typography.bodySmall,
                    color = when {
                        status != null && !member || !receiver.isSupported ||
                            (sessionFailed != null && !sessionFailed.isBusy) -> scheme.error
                        else -> scheme.onSurfaceVariant
                    },
                    // A failure says what to do, so it isn't cut short.
                    maxLines = if (failed) 3 else 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        },
        slider = if (receiver.isSupported) {
            {
                VolumeSlider(
                    level = controls.volumeLevels[receiver.id] ?: AirPlayVolume.DEFAULT_LEVEL,
                    description = "Volume for ${receiver.displayName}",
                    onChange = { level -> controls.onVolumeChange(receiver.id, level) },
                    active = member,
                )
            }
        } else {
            null
        },
        nameBadge = if (receiver.requiresPassword) {
            {
                Spacer(Modifier.width(8.dp))
                Icon(
                    imageVector = Icons.Outlined.Lock,
                    contentDescription = "Password required",
                    tint = scheme.onSurfaceVariant,
                    modifier = Modifier.size(18.dp),
                )
            }
        } else {
            null
        },
        trailing = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                ProtocolLabel(receiver)
                IconButton(
                    onClick = { editing = true },
                    modifier = Modifier.size(40.dp).testTag("speaker_settings"),
                ) {
                    Icon(
                        imageVector = Icons.Outlined.MoreVert,
                        contentDescription = "Settings for ${receiver.displayName}",
                        tint = scheme.onSurfaceVariant,
                    )
                }
                if (!receiver.isSupported) {
                    Box(
                        modifier = Modifier.size(BUTTON_SIZE),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.Warning,
                            contentDescription = "Cannot be used",
                            tint = scheme.error,
                        )
                    }
                } else {
                    PlaySwitch(
                        checked = member,
                        onCheckedChange = { toggle() },
                        enabled = member || intent != RowIntent.NONE,
                        modifier = Modifier.semantics {
                            actionLabel?.let { contentDescription = it }
                        },
                    )
                }
            }
        },
    )
}

/** The protocol a speaker plays over; chosen in its [SpeakerSheet]. */
@Composable
private fun ProtocolLabel(receiver: Receiver) {
    val scheme = MaterialTheme.colorScheme
    val look = LocalLook.current
    val caps = look.chip == ChipStyle.TEXT
    Surface(
        shape = if (look.material) MaterialTheme.shapes.small else CircleShape,
        color = if (look.chip == ChipStyle.FILLED) scheme.secondaryContainer else Color.Transparent,
        contentColor = scheme.onSecondaryContainer,
        border = if (look.chip == ChipStyle.OUTLINED) BorderStroke(1.5.dp, scheme.onSecondaryContainer) else null,
    ) {
        Text(
            text = if (caps) receiver.protocol.label.uppercase() else receiver.protocol.label,
            style = MaterialTheme.typography.labelSmall.let { if (caps) it.copy(letterSpacing = 1.sp) else it },
            maxLines = 1,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
        )
    }
}

@Composable
internal fun SpeakerListItem(
    name: String,
    nameColor: Color,
    // On the item, not the column, so it doesn't fight the slider.
    itemModifier: Modifier = Modifier,
    leading: (@Composable () -> Unit)? = null,
    nameBadge: (@Composable () -> Unit)? = null,
    supporting: (@Composable () -> Unit)? = null,
    slider: (@Composable () -> Unit)? = null,
    trailing: (@Composable () -> Unit)? = null,
) {
    Column(Modifier.fillMaxWidth()) {
        ListItem(
            modifier = itemModifier.fillMaxWidth(),
            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
            leadingContent = {
                // Reserved even when empty, so names line up.
                Box(Modifier.size(GLYPH_WIDTH), contentAlignment = Alignment.Center) {
                    leading?.invoke()
                }
            },
            headlineContent = {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = name,
                        color = nameColor,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    nameBadge?.invoke()
                }
            },
            trailingContent = trailing ?: { Spacer(Modifier.width(BUTTON_SIZE)) },
        )
        // Below the item, not in its supporting slot: the buttons beside the name
        // would leave it a few characters.
        supporting?.let {
            Box(Modifier.offset(y = (-8).dp).padding(start = 16.dp + GLYPH_WIDTH + 16.dp, end = 16.dp)) { it() }
        }
        // Not in the supporting slot, where ListItem would centre the glyph on it.
        slider?.let {
            Box(Modifier.padding(start = 16.dp, end = 16.dp, bottom = 16.dp)) { it() }
        }
    }
}

private fun subtitleFor(
    receiver: Receiver,
    status: ReceiverStatus?,
    session: SessionState,
    intent: RowIntent,
    compatible: Boolean,
    showTechnicalDetails: Boolean,
    now: Long,
): String? {
    val caps = receiver.capabilities
    val sessionFailed = (session as? SessionState.Failed)
        ?.takeIf { it.receiver?.sameSpeakerAs(receiver) == true }
        ?.failure
    val state = when {
        !receiver.isSupported -> receiver.unsupportedReason
        status != null -> memberWord(status, now)
        sessionFailed != null -> sessionFailed.message
        intent == RowIntent.PASSWORD -> "Needs a password"
        intent == RowIntent.RETRY -> "Didn't connect. Turn it on to try again."
        intent == RowIntent.TAKE_BACK -> "Playing from another device. Tap to play here."
        !compatible -> "Cannot play at the same time as the others"
        receiver.requiresPassword -> "Needs a password"
        else -> null
    }
    if (!showTechnicalDetails) return state

    val format = buildString {
        append(receiver.formatLabel)
        append(" · ")
        if (receiver.protocol == Protocol.AIRPLAY) {
            append("${caps.sampleRate / 1000f} kHz")
            append(" · ")
            append(if (caps.channels == 2) "Stereo" else "${caps.channels} ch")
        } else {
            append("follows the group")
        }
    }
    return if (state == null) format else "$state · $format"
}

private fun memberWord(status: ReceiverStatus, now: Long): String? = when (val stage = status.stage) {
    is ReceiverStatus.Stage.Streaming -> null
    is ReceiverStatus.Stage.Connecting -> "Connecting…"
    is ReceiverStatus.Stage.Reconnecting -> stage.givesUpAt
        ?.let { "Reconnecting… ${timeLeft(it - now)} left" }
        ?: "Reconnecting…"
    is ReceiverStatus.Stage.Failed -> stage.message
}

/** "1:24", rounded up so it never reads 0:00 while still trying. */
private fun timeLeft(millis: Long): String {
    val seconds = ((millis + 999) / 1000).coerceAtLeast(1)
    val hours = seconds / 3600
    val minutes = seconds % 3600 / 60
    val rest = seconds % 60
    return if (hours > 0) {
        String.format(Locale.US, "%d:%02d:%02d", hours, minutes, rest)
    } else {
        String.format(Locale.US, "%d:%02d", minutes, rest)
    }
}

/** The `elapsedRealtime` clock, ticking each second while [ticking]. */
@Composable
private fun rememberClock(ticking: Boolean): Long {
    val now by produceState(SystemClock.elapsedRealtime(), ticking) {
        value = SystemClock.elapsedRealtime()
        while (ticking) {
            delay(1000)
            value = SystemClock.elapsedRealtime()
        }
    }
    return now
}

/** The M3 icon-button container, for the rows that hold a placeholder instead. */
private val BUTTON_SIZE = 40.dp

/** The receiver drawables are drawn for 24 dp. */
internal val GLYPH_WIDTH = 24.dp
