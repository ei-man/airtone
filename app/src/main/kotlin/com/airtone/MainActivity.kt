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
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import com.airtone.model.Receiver
import com.airtone.model.SessionState
import com.airtone.ui.discovery.DiscoveryUiState
import com.airtone.ui.discovery.DiscoveryViewModel
import com.airtone.ui.discovery.ReceiverDetailsScreen
import com.airtone.ui.discovery.ReceiverListScreen
import com.airtone.ui.permission.CaptureExplanationDialog
import com.airtone.ui.permission.LocalNetworkPermissionGate
import com.airtone.ui.permission.PasswordPromptDialog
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
    val passwords = container.passwords
    val scope = rememberCoroutineScope()
    val showTechnicalDetails by settings.showTechnicalDetails
        .collectAsStateWithLifecycle(initialValue = false)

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

    /** Receiver awaiting a password, and whether a stored one was just rejected. */
    var passwordFor by remember { mutableStateOf<Pair<Receiver, Boolean>?>(null) }

    /** Receiver awaiting the one-time screen-capture explanation. */
    var explainCaptureFor by remember { mutableStateOf<Receiver?>(null) }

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

    fun requestRuntimePermissions() {
        val missing = REQUIRED_PERMISSIONS.filterNot { context.isGranted(it) }
        if (missing.isEmpty()) {
            requestCaptureConsent()
        } else {
            permissionLauncher.launch(missing.toTypedArray())
        }
    }

    /**
     * Everything that has to happen before audio can flow, in the order that
     * wastes the least of the user's time.
     *
     * The password comes first because a receiver advertises `pw` in its mDNS
     * record, so we know before asking for anything else. Capture consent is
     * expensive to spend — Android 14 makes it per-session — and a wrong
     * password after it would throw it away.
     *
     * The capture explanation then sits between the user's tap and Android's
     * "AirTone will start capturing everything displayed on your screen",
     * which is otherwise the first thing they learn about this app.
     */
    fun beginStreaming(receiver: Receiver) {
        pendingTarget = receiver
        scope.launch {
            val needsPassword = receiver.capabilities.requiresPassword &&
                passwords.get(receiver.id) == null
            when {
                needsPassword -> passwordFor = receiver to false
                !settings.captureExplained.first() -> explainCaptureFor = receiver
                else -> requestRuntimePermissions()
            }
        }
    }

    /** Stores the password and picks the flow back up where it left off. */
    fun submitPassword(receiver: Receiver, password: String) {
        passwordFor = null
        scope.launch {
            passwords.put(receiver.id, password)
            pendingTarget = receiver
            if (settings.captureExplained.first()) {
                requestRuntimePermissions()
            } else {
                explainCaptureFor = receiver
            }
        }
    }

    passwordFor?.let { (receiver, wasRejected) ->
        PasswordPromptDialog(
            receiverName = receiver.displayName,
            wasRejected = wasRejected,
            onSubmit = { password -> submitPassword(receiver, password) },
            onDismiss = {
                passwordFor = null
                pendingTarget = null
            },
        )
    }

    explainCaptureFor?.let { receiver ->
        CaptureExplanationDialog(
            receiverName = receiver.displayName,
            onContinue = {
                explainCaptureFor = null
                scope.launch { settings.setCaptureExplained(true) }
                requestRuntimePermissions()
            },
            onDismiss = {
                explainCaptureFor = null
                pendingTarget = null
            },
        )
    }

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
            onStream = { beginStreaming(selected) },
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
            onStream = ::beginStreaming,
            onStop = controller::stop,
            onDismissError = controller::dismissError,
            onEnterPassword = {
                val receiver = (sessionState as? SessionState.Failed)?.receiver ?: return@ReceiverListScreen
                // The stored one is what was just refused; drop it so a
                // reconnect cannot silently retry with the same wrong value.
                scope.launch { passwords.forget(receiver.id) }
                controller.dismissError()
                passwordFor = receiver to true
            },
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
