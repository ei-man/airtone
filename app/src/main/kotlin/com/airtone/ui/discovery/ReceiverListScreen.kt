package com.airtone.ui.discovery

import androidx.annotation.DrawableRes
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.airtone.R
import com.airtone.model.SessionState
import com.airtone.ui.capture.CaptureSourceControls
import com.airtone.ui.capture.CaptureSourceRow
import com.airtone.ui.speakers.SessionErrorCard
import com.airtone.ui.speakers.SharingStatus
import com.airtone.ui.speakers.SpeakerControls
import com.airtone.ui.speakers.SpeakerList
import com.airtone.ui.theme.LocalLook
import kotlinx.coroutines.delay

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ReceiverListScreen(
    state: DiscoveryUiState,
    controls: SpeakerControls,
    capture: CaptureSourceControls,
    refreshing: Boolean,
    onRefresh: () -> Unit,
    onSettings: () -> Unit,
    onShowStats: () -> Unit,
) {
    val sessionState = controls.session
    val scrollBehavior = TopAppBarDefaults.pinnedScrollBehavior()
    Scaffold(
        modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
        topBar = {
            TopAppBar(
                title = { Text("Speakers", fontWeight = LocalLook.current.titleWeight) },
                scrollBehavior = scrollBehavior,
                actions = {
                    if (controls.showTechnicalDetails &&
                        sessionState.streamingReceivers.isNotEmpty()
                    ) {
                        TextButton(
                            onClick = onShowStats,
                            modifier = Modifier.testTag("stats_button"),
                        ) { Text("Stats") }
                    }
                    IconButton(onClick = onSettings) {
                        Icon(Icons.Outlined.Settings, contentDescription = "Settings")
                    }
                },
            )
        },
    ) { insets ->
        Column(Modifier.fillMaxSize().padding(insets)) {
            CaptureSourceRow(controls = capture)
            SharingStatus(controls, Modifier.padding(horizontal = 16.dp))

            if (sessionState is SessionState.Failed) {
                SessionErrorCard(
                    controls = controls,
                    modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 8.dp),
                )
            } else if (!sessionState.isActive && !controls.hasPlayed &&
                state is DiscoveryUiState.Receivers &&
                (state.receivers.isNotEmpty() || sessionState.receivers.isNotEmpty())
            ) {
                Hint()
            }

            PullToRefreshBox(
                isRefreshing = refreshing,
                onRefresh = onRefresh,
                modifier = Modifier.fillMaxSize(),
            ) {
                when (state) {
                    is DiscoveryUiState.Starting -> EmptyState()

                    is DiscoveryUiState.Failed -> CenteredMessage(state.message)

                    is DiscoveryUiState.Receivers -> if (
                        state.receivers.isEmpty() && sessionState.receivers.isEmpty() && controls.groups.isEmpty() &&
                            controls.hidden.isEmpty()
                    ) {
                        EmptyState()
                    } else {
                        // Fill the box, or a short list leaves most of the screen dead to the pull.
                        SpeakerList(
                            receivers = state.receivers,
                            controls = controls,
                            modifier = Modifier.fillMaxSize(),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun Hint() {
    Text(
        text = "Turn on a speaker to stream to it.",
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 16.dp, end = 16.dp, bottom = 8.dp)
            .testTag("list_instruction"),
    )
}

/** Rings round a speaker, pulsing while the first search runs, then the usual fixes. */
@Composable
private fun EmptyState() {
    var patient by rememberSaveable { mutableStateOf(true) }
    LaunchedEffect(Unit) {
        delay(SEARCH_PATIENCE_SECONDS * 1000L)
        patient = false
    }

    Scrollable(Arrangement.Top) {
        Spacer(Modifier.height(48.dp))
        Radar(searching = patient)
        Spacer(Modifier.height(24.dp))
        Text(
            text = if (patient) "Looking for speakers…" else "No speakers found yet",
            style = MaterialTheme.typography.titleLarge,
            fontWeight = FontWeight.SemiBold,
            textAlign = TextAlign.Center,
            modifier = Modifier.testTag("discovery_message"),
        )
        if (!patient) {
            Spacer(Modifier.height(6.dp))
            Text(
                text = "AirTone keeps looking in the background.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
            Spacer(Modifier.height(24.dp))
            Tip(R.drawable.ic_line_power, "Check the speaker is switched on.")
            Tip(R.drawable.ic_line_wifi, "Check this phone is on the same Wi-Fi as the speaker.")
            Tip(R.drawable.ic_line_down, "Pull down to search again now.")
        }
    }
}

/** Animated only while [searching], which ends after a fixed wait: battery. */
@Composable
private fun Radar(searching: Boolean) {
    val accent = MaterialTheme.colorScheme.primary
    val pulse = if (searching) {
        val transition = rememberInfiniteTransition(label = "radar")
        transition.animateFloat(
            initialValue = 0f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(tween(2400, easing = LinearEasing)),
            label = "pulse",
        ).value
    } else {
        null
    }
    Box(Modifier.size(200.dp), contentAlignment = Alignment.Center) {
        Canvas(Modifier.fillMaxSize()) {
            val outer = size.minDimension / 2 - 1.dp.toPx()
            for (ring in 0 until 3) {
                // Still: the rings at fixed steps. Searching: each grows out from the core and fades.
                val phase = pulse?.let { (it + ring / 3f) % 1f }
                val reach = if (phase == null) 0.45f + ring * 0.275f else 0.36f + 0.64f * phase
                val fade = if (phase == null) 0.55f - ring * 0.21f else 0.6f * (1f - phase)
                drawCircle(accent.copy(alpha = fade), radius = outer * reach, style = Stroke(2.dp.toPx()))
            }
            drawCircle(
                Brush.radialGradient(listOf(accent.copy(alpha = 0.35f), accent.copy(alpha = 0.08f)), radius = 36.dp.toPx()),
                radius = 36.dp.toPx(),
            )
        }
        Icon(
            painterResource(R.drawable.ic_mark),
            contentDescription = null,
            tint = accent,
            modifier = Modifier.size(42.dp),
        )
    }
}

@Composable
private fun Tip(@DrawableRes icon: Int, text: String) {
    val look = LocalLook.current
    Row(
        modifier = Modifier
            .padding(bottom = 10.dp)
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .background(look.card)
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Icon(painterResource(icon), contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(22.dp))
        Text(text, style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
private fun CenteredMessage(message: String) {
    Scrollable(Arrangement.Center) {
        Text(
            text = message,
            style = MaterialTheme.typography.bodyLarge,
            textAlign = TextAlign.Center,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.testTag("discovery_message"),
        )
    }
}

/** Scrollable so it can be pulled to refresh; the minimum height fills the space. */
@Composable
private fun Scrollable(arrangement: Arrangement.Vertical, content: @Composable ColumnScope.() -> Unit) {
    BoxWithConstraints(Modifier.fillMaxSize()) {
        Column(
            modifier = Modifier
                .verticalScroll(rememberScrollState())
                .heightIn(min = maxHeight)
                .fillMaxWidth()
                .padding(horizontal = 24.dp, vertical = 16.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = arrangement,
            content = content,
        )
    }
}

private const val SEARCH_PATIENCE_SECONDS = 20
