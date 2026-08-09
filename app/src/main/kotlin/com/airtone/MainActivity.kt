package com.airtone

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.airtone.ui.discovery.DiscoveryUiState
import com.airtone.ui.discovery.DiscoveryViewModel
import com.airtone.ui.discovery.ReceiverDetailsScreen
import com.airtone.ui.discovery.ReceiverListScreen
import com.airtone.ui.permission.LocalNetworkPermissionGate
import com.airtone.ui.session.StreamingLaunchHost
import com.airtone.ui.settings.SettingsScreen
import com.airtone.ui.stats.StatsScreen
import com.airtone.ui.theme.AirToneTheme
import com.airtone.ui.theme.ThemeColor
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            val settings = (application as AirToneApplication).container.settings
            val themeColor by settings.themeColor
                .collectAsStateWithLifecycle(initialValue = ThemeColor.DEFAULT)
            AirToneTheme(themeColor = themeColor) {
                LocalNetworkPermissionGate {
                    AirToneApp()
                }
            }
        }
    }
}

@Composable
private fun AirToneApp(
    viewModel: DiscoveryViewModel = viewModel(factory = DiscoveryViewModel.Factory),
) {
    val context = LocalContext.current
    val container = (context.applicationContext as AirToneApplication).container
    val controller = container.streaming
    val settings = container.settings
    val showTechnicalDetails by settings.showTechnicalDetails
        .collectAsStateWithLifecycle(initialValue = false)
    val scaleGroupVolume by settings.scaleGroupVolume.collectAsStateWithLifecycle(initialValue = true)
    val scope = rememberCoroutineScope()

    val discoveryState by viewModel.state.collectAsStateWithLifecycle()
    val sessionState by controller.state.collectAsStateWithLifecycle()
    val volumeLevels by controller.volumeLevels.collectAsStateWithLifecycle()

    // Only the id is retained: the receiver itself is re-read from the live
    // list each recomposition, so the details view tracks capability and
    // address changes, and closes by itself if the receiver disappears.
    var selectedId by rememberSaveable { mutableStateOf<String?>(null) }

    var showSettings by rememberSaveable { mutableStateOf(false) }
    var showStats by rememberSaveable { mutableStateOf(false) }

    StreamingLaunchHost { launch ->
        val selected = (discoveryState as? DiscoveryUiState.Receivers)
            ?.receivers
            ?.firstOrNull { it.id == selectedId }

        if (showStats && showTechnicalDetails) {
            BackHandler { showStats = false }
            StatsScreen(onBack = { showStats = false })
        } else if (showSettings) {
            BackHandler { showSettings = false }
            SettingsScreen(onBack = { showSettings = false })
        } else if (selected != null && showTechnicalDetails) {
            BackHandler { selectedId = null }
            ReceiverDetailsScreen(
                receiver = selected,
                canAdd = sessionState.isActive && sessionState.statusFor(selected.id) == null,
                onBack = { selectedId = null },
                onStream = { launch.play(selected) },
                onAdd = { launch.add(selected) },
            )
        } else {
            if (selectedId != null) selectedId = null
            ReceiverListScreen(
                state = discoveryState,
                sessionState = sessionState,
                volumeLevels = volumeLevels,
                showTechnicalDetails = showTechnicalDetails,
                onVolumeChange = { id, level ->
                    controller.setVolume(id, level)
                    // Moving one of several playing speakers off the others is
                    // what Different means, so the mode follows the gesture.
                    // Only the setting is written, never setGroupVolumeSpread:
                    // that would restore the offsets Same replaced and undo the
                    // drag that got here.
                    val playing = sessionState.activeReceivers
                    if (!scaleGroupVolume && playing.size > 1 &&
                        playing.any { it.receiver.id == id }
                    ) {
                        scope.launch { settings.setScaleGroupVolume(true) }
                    }
                },
                onGroupVolumeChange = controller::setGroupVolume,
                scaleVolume = scaleGroupVolume,
                onScaleVolumeChange = {
                    controller.setGroupVolumeSpread(it)
                    scope.launch { settings.setScaleGroupVolume(it) }
                },
                onReceiverClick = { selectedId = it.id },
                onPlay = launch::play,
                onAdd = launch::add,
                onRemove = controller::remove,
                onStop = controller::stop,
                // A password asked for while something is playing belongs to a
                // receiver joining that session; one asked for from a
                // whole-session failure has no session left to join.
                onEnterPassword = { receiver ->
                    launch.promptForPassword(receiver, join = sessionState.isActive)
                },
                onSettings = { showSettings = true },
                onShowStats = { showStats = true },
            )
        }
    }
}
