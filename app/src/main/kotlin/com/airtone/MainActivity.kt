package com.airtone

import android.graphics.Color
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.setContent
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.airtone.model.AirPlayVersion
import com.airtone.ui.capture.captureSourceControls
import com.airtone.ui.discovery.DiscoveryUiState
import com.airtone.ui.discovery.DiscoveryViewModel
import com.airtone.ui.discovery.ReceiverDetailsScreen
import com.airtone.ui.discovery.ReceiverListScreen
import com.airtone.ui.permission.PermissionGate
import com.airtone.ui.session.StreamingLaunchHost
import com.airtone.ui.settings.LicencesScreen
import com.airtone.ui.settings.PrivacyPolicyScreen
import com.airtone.ui.settings.SettingsScreen
import com.airtone.ui.speakers.speakerControls
import com.airtone.ui.stats.StatsScreen
import com.airtone.ui.theme.AirToneTheme
import com.airtone.ui.theme.Backdrop
import com.airtone.ui.theme.LocalLook

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            AirToneTheme((application as AirToneApplication).container.settings) {
                SystemBarIcons()
                Backdrop {
                    PermissionGate {
                        AirToneApp()
                    }
                }
            }
        }
    }
}

/** Bar icons to suit the app's theme, which the settings can set apart from the phone's. */
@Composable
private fun SystemBarIcons() {
    val activity = LocalActivity.current as? ComponentActivity ?: return
    val dark = LocalLook.current.dark
    DisposableEffect(dark) {
        val style = SystemBarStyle.auto(Color.TRANSPARENT, Color.TRANSPARENT) { dark }
        activity.enableEdgeToEdge(statusBarStyle = style, navigationBarStyle = style)
        onDispose {}
    }
}

@Composable
private fun AirToneApp(
    viewModel: DiscoveryViewModel = viewModel(factory = DiscoveryViewModel.Factory),
) {
    val discoveryState by viewModel.state.collectAsStateWithLifecycle()
    val refreshing by viewModel.refreshing.collectAsStateWithLifecycle()

    // Only the id is retained: the receiver itself is re-read from the live
    // list each recomposition, so the details view tracks capability and
    // address changes, and closes by itself if the receiver disappears.
    var selectedId by rememberSaveable { mutableStateOf<String?>(null) }

    var showSettings by rememberSaveable { mutableStateOf(false) }
    var showStats by rememberSaveable { mutableStateOf(false) }
    var showLicences by rememberSaveable { mutableStateOf(false) }
    var showPrivacy by rememberSaveable { mutableStateOf(false) }

    StreamingLaunchHost { launch ->
        val controls = speakerControls(launch, onInspect = { selectedId = it.id })
        val session = controls.session
        // Above the branches, so the stored choice survives other screens.
        val capture = captureSourceControls(launch, streaming = session.isActive)
        val selected = (discoveryState as? DiscoveryUiState.Receivers)
            ?.receivers
            ?.firstOrNull { it.id == selectedId }

        if (showStats && controls.showTechnicalDetails) {
            BackHandler { showStats = false }
            StatsScreen(onBack = { showStats = false })
        } else if (showSettings && showLicences) {
            BackHandler { showLicences = false }
            LicencesScreen(onBack = { showLicences = false })
        } else if (showSettings && showPrivacy) {
            BackHandler { showPrivacy = false }
            PrivacyPolicyScreen(onBack = { showPrivacy = false })
        } else if (showSettings) {
            BackHandler { showSettings = false }
            SettingsScreen(
                onBack = { showSettings = false },
                onLicences = { showLicences = true },
                onPrivacy = { showPrivacy = true },
            )
        } else if (selected != null && controls.showTechnicalDetails) {
            BackHandler { selectedId = null }
            val settings = (LocalContext.current.applicationContext as AirToneApplication).container.settings
            val airPlayVersion by settings.airPlayVersion
                .collectAsStateWithLifecycle(initialValue = AirPlayVersion.AUTOMATIC)
            val airPlay1Only by remember(selected.id) { settings.airPlay1OnlyFor(selected.id) }
                .collectAsStateWithLifecycle(initialValue = false)
            ReceiverDetailsScreen(
                airPlayVersion = airPlayVersion,
                airPlay1Only = airPlay1Only,
                receiver = selected,
                canAdd = session.isActive && session.statusFor(selected.id) == null,
                onBack = { selectedId = null },
                onStream = { launch.play(selected) },
                onAdd = { launch.add(selected) },
            )
        } else {
            if (selectedId != null) selectedId = null
            ReceiverListScreen(
                state = discoveryState,
                controls = controls,
                capture = capture,
                refreshing = refreshing,
                onRefresh = viewModel::refresh,
                onSettings = { showSettings = true },
                onShowStats = { showStats = true },
            )
        }
    }
}
