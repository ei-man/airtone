package com.airtone

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.airtone.model.SessionState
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

    val discoveryState by viewModel.state.collectAsStateWithLifecycle()
    val sessionState by controller.state.collectAsStateWithLifecycle()
    val volumeLevel by controller.volumeLevel.collectAsStateWithLifecycle()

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
                onBack = { selectedId = null },
                onStream = { launch.begin(selected) },
            )
        } else {
            if (selectedId != null) selectedId = null
            ReceiverListScreen(
                state = discoveryState,
                sessionState = sessionState,
                volumeLevel = volumeLevel,
                showTechnicalDetails = showTechnicalDetails,
                onVolumeChange = controller::setVolume,
                onReceiverClick = { selectedId = it.id },
                onStream = launch::begin,
                onStop = controller::stop,
                onDismissError = controller::dismissError,
                onEnterPassword = {
                    val receiver = (sessionState as? SessionState.Failed)?.receiver
                        ?: return@ReceiverListScreen
                    launch.promptForPassword(receiver)
                },
                onSettings = { showSettings = true },
                onShowStats = { showStats = true },
            )
        }
    }
}
