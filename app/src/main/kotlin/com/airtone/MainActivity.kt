package com.airtone

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.airtone.model.Receiver
import com.airtone.ui.discovery.DiscoveryUiState
import com.airtone.ui.discovery.DiscoveryViewModel
import com.airtone.ui.discovery.ReceiverDetailsScreen
import com.airtone.ui.discovery.ReceiverListScreen
import com.airtone.ui.permission.LocalNetworkPermissionGate
import com.airtone.ui.settings.SettingsScreen
import com.airtone.ui.stats.StatsScreen
import com.airtone.ui.theme.AirToneTheme

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            AirToneTheme {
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
    val controller = (context.applicationContext as AirToneApplication).container.streaming

    val discoveryState by viewModel.state.collectAsStateWithLifecycle()
    val sessionState by controller.state.collectAsStateWithLifecycle()
    val volumeLevel by controller.volumeLevel.collectAsStateWithLifecycle()

    // Only the id is retained: the receiver itself is re-read from the live
    // list each recomposition, so the details view tracks capability and
    // address changes, and closes by itself if the receiver disappears.
    var selectedId by rememberSaveable { mutableStateOf<String?>(null) }

    // The receiver awaiting permission grants and capture consent.
    var pendingTarget by remember { mutableStateOf<Receiver?>(null) }

    var showSettings by rememberSaveable { mutableStateOf(false) }
    var showStats by rememberSaveable { mutableStateOf(false) }

    val projectionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        val target = pendingTarget
        val data = result.data
        if (result.resultCode == Activity.RESULT_OK && data != null && target != null) {
            controller.start(target, result.resultCode, data)
        }
        pendingTarget = null
    }

    fun requestCaptureConsent() {
        val manager = context.getSystemService(MediaProjectionManager::class.java)
        projectionLauncher.launch(manager.createScreenCaptureIntent())
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { grants ->
        // Notifications are optional; without RECORD_AUDIO there is nothing to send.
        if (grants[Manifest.permission.RECORD_AUDIO] != false) {
            requestCaptureConsent()
        } else {
            pendingTarget = null
        }
    }

    fun beginStreaming(receiver: Receiver) {
        pendingTarget = receiver
        val missing = REQUIRED_PERMISSIONS.filterNot { context.isGranted(it) }
        if (missing.isEmpty()) requestCaptureConsent() else permissionLauncher.launch(missing.toTypedArray())
    }

    val selected = (discoveryState as? DiscoveryUiState.Receivers)
        ?.receivers
        ?.firstOrNull { it.id == selectedId }

    if (showStats) {
        BackHandler { showStats = false }
        StatsScreen(onBack = { showStats = false })
    } else if (showSettings) {
        BackHandler { showSettings = false }
        SettingsScreen(onBack = { showSettings = false })
    } else if (selected != null) {
        BackHandler { selectedId = null }
        ReceiverDetailsScreen(
            receiver = selected,
            onBack = { selectedId = null },
            onStream = { beginStreaming(selected) },
        )
    } else {
        if (selectedId != null) selectedId = null
        ReceiverListScreen(
            state = discoveryState,
            sessionState = sessionState,
            volumeLevel = volumeLevel,
            onVolumeChange = controller::setVolume,
            onReceiverClick = { selectedId = it.id },
            onStream = ::beginStreaming,
            onStop = controller::stop,
            onDismissError = controller::dismissError,
            onSettings = { showSettings = true },
            onShowStats = { showStats = true },
        )
    }
}

private val REQUIRED_PERMISSIONS = listOf(
    Manifest.permission.RECORD_AUDIO,
    Manifest.permission.POST_NOTIFICATIONS,
)

private fun Context.isGranted(permission: String): Boolean =
    ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED
