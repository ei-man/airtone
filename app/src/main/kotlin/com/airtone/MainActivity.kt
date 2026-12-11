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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.airtone.model.AirPlayVersion
import com.airtone.model.SessionState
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
    // LocalActivity directly: LocalContext can wrap a ContextWrapper and break the cast, leaving bar icons unstyled.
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

    // Screens over the speaker list, the top one showing. Only a receiver's id
    // is kept: the receiver is re-read from the live list, so its details
    // track address changes and close by themselves if it disappears.
    var stack by rememberSaveable(stateSaver = DestinationListSaver) {
        mutableStateOf(emptyList<Destination>())
    }
    fun open(destination: Destination) {
        stack = stack + destination
    }
    fun back() {
        stack = stack.dropLast(1)
    }

    StreamingLaunchHost { launch ->
        val discovered = (discoveryState as? DiscoveryUiState.Receivers)?.receivers.orEmpty()
        val controls = speakerControls(launch, receivers = discovered, onInspect = { open(Destination.Details(it.id)) })
        val session = controls.session
        // Above the branches, so the stored choice survives other screens.
        val capture = captureSourceControls(launch)
        val top = stack.lastOrNull()
        val selected = (top as? Destination.Details)?.let { details ->
            discovered.firstOrNull { it.id == details.receiverId }
                ?: session.receivers.firstOrNull { it.receiver.id == details.receiverId }?.receiver
        }

        LaunchedEffect(top, selected, controls.showTechnicalDetails) {
            val cannotShow = when {
                top == Destination.Stats -> !controls.showTechnicalDetails
                top is Destination.Details -> selected == null || !controls.showTechnicalDetails
                else -> false
            }
            if (cannotShow) back()
        }

        if (top != null) BackHandler(onBack = ::back)
        when {
            top == Destination.Stats && controls.showTechnicalDetails -> StatsScreen(onBack = ::back)
            top == Destination.Licences -> LicencesScreen(onBack = ::back)
            top == Destination.Privacy -> PrivacyPolicyScreen(onBack = ::back)
            top == Destination.Settings -> SettingsScreen(
                onBack = ::back,
                onLicences = { open(Destination.Licences) },
                onPrivacy = { open(Destination.Privacy) },
            )
            top is Destination.Details && selected != null && controls.showTechnicalDetails -> {
                val settings = (LocalContext.current.applicationContext as AirToneApplication).container.settings
                val airPlayVersion by settings.airPlayVersion
                    .collectAsStateWithLifecycle(initialValue = AirPlayVersion.AUTOMATIC)
                val airPlay1Only by remember(selected.id) { settings.airPlay1OnlyFor(selected.id) }
                    .collectAsStateWithLifecycle(initialValue = false)
                val groupRate = (session as? SessionState.Active)?.sampleRate
                ReceiverDetailsScreen(
                    airPlayVersion = airPlayVersion,
                    airPlay1Only = airPlay1Only,
                    receiver = selected,
                    isStreamingHere = session.statusFor(selected)?.isLive == true,
                    canAdd = session.isActive &&
                        session.statusFor(selected) == null &&
                        (groupRate == null || selected.canStreamAt(groupRate)),
                    onBack = ::back,
                    onStream = {
                        launch.play(selected)
                        back()
                    },
                    onAdd = {
                        launch.add(selected)
                        back()
                    },
                )
            }
            else -> {
                ReceiverListScreen(
                    state = discoveryState,
                    controls = controls,
                    capture = capture,
                    refreshing = refreshing,
                    onRefresh = viewModel::refresh,
                    onSettings = { open(Destination.Settings) },
                    onShowStats = { open(Destination.Stats) },
                )
            }
        }
    }
}

private sealed interface Destination {
    data object Settings : Destination
    data object Licences : Destination
    data object Privacy : Destination
    data object Stats : Destination
    data class Details(val receiverId: String) : Destination

    fun encode(): String = when (this) {
        Settings -> "settings"
        Licences -> "licences"
        Privacy -> "privacy"
        Stats -> "stats"
        is Details -> "details:$receiverId"
    }

    companion object {
        fun decode(encoded: String): Destination? = when {
            encoded == "settings" -> Settings
            encoded == "licences" -> Licences
            encoded == "privacy" -> Privacy
            encoded == "stats" -> Stats
            encoded.startsWith("details:") -> Details(encoded.removePrefix("details:"))
            else -> null
        }
    }
}

private val DestinationListSaver = listSaver<List<Destination>, String>(
    save = { stack -> stack.map(Destination::encode) },
    restore = { encoded -> encoded.mapNotNull(Destination::decode) },
)
