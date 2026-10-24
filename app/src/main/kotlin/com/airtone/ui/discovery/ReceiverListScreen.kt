package com.airtone.ui.discovery

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withLink
import androidx.compose.ui.unit.dp
import com.airtone.model.SessionState
import com.airtone.ui.capture.CaptureSourceControls
import com.airtone.ui.capture.CaptureSourceRow
import com.airtone.ui.rememberOnResume
import com.airtone.ui.speakers.SessionErrorCard
import com.airtone.ui.speakers.SpeakerControls
import com.airtone.ui.speakers.SpeakerList
import com.airtone.volumekeys.VolumeKeyInterception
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
                title = { Text("Speakers") },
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
        bottomBar = { VolumeKeyTip(visible = sessionState.streamingReceivers.isNotEmpty()) },
    ) { insets ->
        Column(Modifier.fillMaxSize().padding(insets)) {
            CaptureSourceRow(controls = capture)

            if (sessionState is SessionState.Failed) {
                SessionErrorCard(
                    session = sessionState,
                    onDismiss = controls.onDismissError,
                    modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 8.dp),
                )
            } else if (state is DiscoveryUiState.Receivers && state.receivers.isNotEmpty()) {
                Hint()
            }

            PullToRefreshBox(
                isRefreshing = refreshing,
                onRefresh = onRefresh,
                modifier = Modifier.fillMaxSize(),
            ) {
                when (state) {
                    is DiscoveryUiState.Starting ->
                        CenteredMessage("Looking for speakers…", busy = true)

                    is DiscoveryUiState.Failed -> CenteredMessage(state.message, busy = false)

                    is DiscoveryUiState.Receivers -> if (state.receivers.isEmpty()) {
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
        text = "Turn on a speaker to start streaming to it. You can set the " +
            "volume before starting the stream to the speaker.",
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 16.dp, end = 16.dp, bottom = 8.dp)
            .testTag("list_instruction"),
    )
}

@Composable
private fun VolumeKeyTip(visible: Boolean) {
    if (!visible) return

    val context = LocalContext.current
    val enabled = rememberOnResume { VolumeKeyInterception.isEnabled(context) }
    var explaining by remember { mutableStateOf(false) }

    if (explaining) {
        VolumeKeyHelpDialog(enabled = enabled, onDismiss = { explaining = false })
    }

    val linkStyles = TextLinkStyles(
        style = SpanStyle(
            color = MaterialTheme.colorScheme.primary,
            textDecoration = TextDecoration.Underline,
        ),
    )

    Surface(color = MaterialTheme.colorScheme.surfaceContainer) {
        Text(
            text = buildAnnotatedString {
                append(
                    "You can control speaker volume with your phone's physical " +
                        "volume buttons. If they do not control the speaker volume, ",
                )
                withLink(
                    LinkAnnotation.Clickable(
                        tag = "read-more",
                        styles = linkStyles,
                        linkInteractionListener = { explaining = true },
                    ),
                ) {
                    append("read more")
                }
            },
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 12.dp)
                .testTag("volume_key_tip"),
        )
    }
}

/**
 * Why the volume buttons sometimes miss the speaker, worded per flavour: `play`
 * has no key filter to grant.
 */
@Composable
private fun VolumeKeyHelpDialog(enabled: Boolean, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val everywhere = VolumeKeyInterception.isSupported && enabled
    val canSetUp = VolumeKeyInterception.isSupported && !enabled

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Volume buttons") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(
                    if (everywhere) {
                        "AirTone's volume key service is switched on, so the " +
                            "buttons reach the speaker from any app."
                    } else {
                        "The buttons reach the speaker while AirTone is on " +
                            "screen, and from the home screen and the lock screen."
                    },
                )
                Text(
                    when {
                        everywhere ->
                            "If they stop working, check the service is still " +
                                "switched on under Accessibility in your phone's " +
                                "settings — Android turns services off after an " +
                                "update or a restore."

                        canSetUp ->
                            "While another app is in the foreground, Android " +
                                "hands the volume buttons to that app instead. " +
                                "AirTone can take them back, but it needs " +
                                "accessibility permission to see the presses. It " +
                                "reads nothing on your screen and does nothing " +
                                "else with it."

                        else ->
                            "While another app is in the foreground, Android " +
                                "hands the volume buttons to that app instead, " +
                                "and the only way to take them back is a service " +
                                "Google Play allows in accessibility apps alone. " +
                                "This build therefore does not contain one. The " +
                                "version of AirTone distributed outside Google " +
                                "Play does."
                    },
                )
            }
        },
        confirmButton = {
            if (canSetUp) {
                TextButton(
                    onClick = {
                        VolumeKeyInterception.settingsIntent()?.let(context::startActivity)
                        onDismiss()
                    },
                ) { Text("Open settings") }
            } else {
                TextButton(onClick = onDismiss) { Text("Got it") }
            }
        },
        dismissButton = if (canSetUp) {
            { TextButton(onClick = onDismiss) { Text("Not now") } }
        } else {
            null
        },
    )
}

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
                "is reachable. Pull down to search again now.",
            busy = false,
        )
    }
}

/** Scrollable so it can be pulled to refresh; the minimum height keeps it centred. */
@Composable
private fun CenteredMessage(message: String, busy: Boolean) {
    BoxWithConstraints(Modifier.fillMaxSize()) {
        Column(
            modifier = Modifier
                .verticalScroll(rememberScrollState())
                .heightIn(min = maxHeight)
                .fillMaxWidth()
                .padding(32.dp),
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
                modifier = Modifier.testTag("discovery_message"),
            )
        }
    }
}

private const val SEARCH_PATIENCE_SECONDS = 20
