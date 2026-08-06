package com.airtone.ui.discovery

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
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
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.airtone.model.SessionState
import com.airtone.volumekeys.VolumeKeyInterception

/**
 * Shows the current session above the receiver list: what is streaming, or why
 * the last attempt failed.
 */
@Composable
fun SessionBanner(
    state: SessionState,
    volumeLevel: Int?,
    showTechnicalDetails: Boolean,
    onVolumeChange: (Int) -> Unit,
    onStop: () -> Unit,
    onDismissError: () -> Unit,
    onEnterPassword: () -> Unit,
    onShowStats: () -> Unit,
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

        // Deliberately not the same as Connecting. The user did not ask for
        // this and their music has stopped; the useful thing to say is that it
        // is being dealt with and they need do nothing.
        is SessionState.Reconnecting -> Banner(
            modifier = modifier,
            container = MaterialTheme.colorScheme.secondaryContainer,
            title = "Reconnecting to ${state.receiver.displayName}…",
            detail = if (state.attempt > 1) {
                "Lost the connection. Trying again (attempt ${state.attempt})."
            } else {
                "Lost the connection. Trying again."
            },
            actionLabel = "Stop",
            onAction = onStop,
        ) {
            if (volumeLevel != null) {
                VolumeRow(level = volumeLevel, onChange = onVolumeChange)
            }
        }

        is SessionState.Streaming -> Banner(
            modifier = modifier,
            container = MaterialTheme.colorScheme.primaryContainer,
            title = "Streaming to ${state.receiver.displayName}",
            // "ALAC · 44.1 kHz · buffer 2000 ms" is meaningless to someone who
            // just wants their music on a speaker, and it was the line that made
            // the app read as a diagnostic tool. It is still one switch away.
            detail = if (showTechnicalDetails) {
                buildString {
                    append(state.codec.displayName)
                    append(" · ")
                    append("${state.sampleRate / 1000f} kHz")
                    append(" · buffer ")
                    // Latency arrives in frames; ms is what a person can judge.
                    append("${state.bufferFrames * 1000 / state.sampleRate} ms")
                }
            } else {
                "Playing this phone's audio"
            },
            actionLabel = "Stop",
            onAction = onStop,
        ) {
            if (volumeLevel != null) {
                VolumeRow(level = volumeLevel, onChange = onVolumeChange)
            }
            VolumeKeyPrompt()
            if (showTechnicalDetails) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Spacer(Modifier.weight(1f))
                    TextButton(onClick = onShowStats) { Text("Stats") }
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
            onAction = if (state.needsPassword) onEnterPassword else onDismissError,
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
        modifier = modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
        colors = CardDefaults.cardColors(containerColor = container),
    ) {
        Column(Modifier.padding(start = 16.dp, end = 8.dp, top = 12.dp, bottom = 8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(title, style = MaterialTheme.typography.titleSmall)
                    Spacer(Modifier.size(2.dp))
                    Text(detail, style = MaterialTheme.typography.bodySmall)
                }
                TextButton(onClick = onAction) { Text(actionLabel) }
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
 */
@Composable
private fun VolumeRow(level: Int, onChange: (Int) -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(end = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // A text label rather than an icon: the volume glyphs live only in
        // material-icons-extended, which is a large dependency for two shapes.
        Text(
            text = if (level == 0) "Muted" else "Volume",
            style = MaterialTheme.typography.labelMedium,
            modifier = Modifier.width(52.dp),
        )
        Spacer(Modifier.size(8.dp))
        Slider(
            value = level.toFloat(),
            onValueChange = { onChange(it.roundToInt()) },
            valueRange = 0f..100f,
            modifier = Modifier.weight(1f),
        )
        Spacer(Modifier.size(12.dp))
        Text(
            text = "$level",
            style = MaterialTheme.typography.labelMedium,
            modifier = Modifier.width(28.dp),
        )
    }
}
