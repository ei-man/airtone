package com.airtone.ui.session

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.airtone.AirToneApplication
import com.airtone.access.LocalAccess
import com.airtone.access.LocalUpgrade
import com.airtone.access.Tier
import com.airtone.capture.CaptureSource
import com.airtone.capture.ConsentShortcutState
import com.airtone.model.Fix
import com.airtone.model.Receiver
import com.airtone.model.ReceiverStatus
import com.airtone.model.SessionState
import com.airtone.ui.RefreshOnResume
import com.airtone.ui.capture.SourcePickerDialog
import com.airtone.ui.permission.CaptureExplanationSheet
import com.airtone.ui.permission.Grants
import com.airtone.ui.permission.PasswordPromptSheet
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * Plays to a receiver, adds one to what is already playing, and re-asks for a
 * password the receiver refused.
 */
class StreamingLaunch internal constructor(
    private val begin: (List<Receiver>, Boolean) -> Unit,
    private val onPasswordRetry: (Receiver, Boolean) -> Unit,
    private val onChooseSource: () -> Unit,
    /** True while a permission, password, explanation, or source sheet is shown. */
    val overlayOpen: Boolean,
) {
    /** Plays to this receiver, moving a live session there without a consent dialog. */
    fun play(receiver: Receiver) = begin(listOf(receiver), false)

    fun playGroup(receivers: List<Receiver>) = begin(receivers, false)

    /** Plays to this receiver as well, leaving the rest of the session alone. */
    fun add(receiver: Receiver) = begin(listOf(receiver), true)

    /**
     * Clears the refused password and asks again, so a reconnect can't retry it.
     * [join]: the receiver rejoins a running session.
     */
    fun promptForPassword(receiver: Receiver, join: Boolean) = onPasswordRetry(receiver, join)

    /** Opens the source picker; a pick during a session switches it live. */
    fun chooseCaptureSource() = onChooseSource()
}

/**
 * Everything between "play here" and audio flowing, shared by the receiver list
 * and the Quick Settings picker. It needs an activity (permissions, capture
 * consent), hence a composable. [onStarted] lets the picker close itself.
 */
@Composable
fun StreamingLaunchHost(
    onStarted: () -> Unit = {},
    content: @Composable (StreamingLaunch) -> Unit,
) {
    val context = LocalContext.current
    val container = (context.applicationContext as AirToneApplication).container
    val store = container.accessStore
    var upgrade by rememberSaveable { mutableStateOf<Tier?>(null) }
    val controller = container.streaming
    val settings = container.settings
    val passwords = container.passwords
    val scope = rememberCoroutineScope()

    // The result callbacks outlive this composition.
    val started by rememberUpdatedState(onStarted)

    val launch: LaunchState = viewModel()
    var step by launch::step

    fun abandon() {
        step = LaunchStep.Idle
    }

    val projectionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        val consent = step as? LaunchStep.Consent
        val data = result.data
        if (result.resultCode == Activity.RESULT_OK && data != null && consent != null) {
            controller.start(consent.targets, result.resultCode, data, consent.source)
            step = LaunchStep.Idle
            started()
        } else {
            abandon()
        }
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) {
        // Notifications are optional; without RECORD_AUDIO there is nothing to send.
        // Read real permission state: an empty grant map on activity recreation isn't a grant.
        val consent = step as? LaunchStep.Consent
        if (Grants.of(context).microphone) {
            projectionLauncher.launch(captureIntent(context))
        } else {
            if (consent != null) {
                controller.failStart(
                    consent.targets.first(),
                    ReceiverStatus.Stage.Failed("AirTone needs microphone access to capture audio.", fix = Fix.MICROPHONE),
                )
            }
            abandon()
        }
    }

    fun askForConsent(targets: List<Receiver>, source: CaptureSource) {
        step = LaunchStep.Consent(targets, source)
        val missing = Grants.of(context).missingForCapture()
        if (missing.isEmpty()) {
            projectionLauncher.launch(captureIntent(context))
        } else {
            permissionLauncher.launch(missing.toTypedArray())
        }
    }

    suspend fun play(targets: List<Receiver>, add: Boolean) {
        val first = targets.first()
        val joined = if (add) controller.addReceiver(first) else controller.moveTo(first)
        if (joined) {
            targets.drop(1).forEach(controller::addReceiver)
            step = LaunchStep.Idle
            if (!add) started()
            return
        }
        val source = settings.captureChoice.first().source
        if (controller.resume(targets, source)) {
            step = LaunchStep.Idle
            started()
        } else if (settings.captureExplained.first()) {
            askForConsent(targets, source)
        } else {
            step = LaunchStep.Explain(targets, source)
        }
    }

    // Resolve every password before spending the one capture grant.
    suspend fun prepare(targets: List<Receiver>, add: Boolean) {
        val access = store.access.value
        val group = add || targets.size > 1
        val missing = targets.firstOrNull { it.requiresPassword && passwords.get(it.id) == null }
        when {
            missing != null -> step = LaunchStep.Password(missing, targets, wasRejected = false, add = add)
            group && !access.canStartGroup -> step = LaunchStep.GroupAccess(targets, add)
            else -> play(targets, add)
        }
    }

    val captureChoice by settings.captureChoice.collectAsStateWithLifecycle(initialValue = null)
    val session by controller.state.collectAsStateWithLifecycle()
    RefreshOnResume {
        ConsentShortcutState.refresh(context)
        store.resume()
    }
    upgrade?.let { store.Upgrades(it) { upgrade = null } }
    val consentSkipped by ConsentShortcutState.allowed.collectAsStateWithLifecycle()
    if (launch.pickingSource) {
        SourcePickerDialog(
            selected = captureChoice?.source,
            recent = captureChoice?.recent.orEmpty(),
            asksConsent = !consentSkipped && !session.isActive && session !is SessionState.Sharing,
            onPick = { source ->
                launch.pickingSource = false
                scope.launch {
                    if (!container.selectCaptureSource(source)) {
                        Toast.makeText(context, "Couldn’t change the audio source. Try again.", Toast.LENGTH_SHORT).show()
                    }
                }
            },
            onDismiss = { launch.pickingSource = false },
        )
    }

    when (val current = step) {
        is LaunchStep.GroupAccess -> {
            if (LocalAccess.current.canStartGroup) {
                LaunchedEffect(current) { play(current.targets, current.add) }
            } else {
                store.Upgrades(
                    required = Tier.PRO,
                    onTrial = {
                        store.activateOnPlayback()
                        scope.launch { play(current.targets, current.add) }
                    },
                    dismiss = ::abandon,
                )
            }
        }
        is LaunchStep.Password -> PasswordPromptSheet(
            receiverName = current.receiver.displayName,
            wasRejected = current.wasRejected,
            onSubmit = { password ->
                scope.launch {
                    passwords.put(current.receiver.id, password)
                    prepare(current.targets, current.add)
                }
            },
            onDismiss = ::abandon,
        )
        is LaunchStep.Explain -> CaptureExplanationSheet(
            receiverName = current.targets.joinToString { it.displayName },
            onContinue = {
                scope.launch { settings.setCaptureExplained(true) }
                askForConsent(current.targets, current.source)
            },
            onDismiss = ::abandon,
        )
        LaunchStep.Idle, is LaunchStep.Consent -> Unit
    }

    // Not remembered: it closes over this composition's launchers and state.
    val actions = StreamingLaunch(
        begin = { targets, add -> scope.launch { prepare(targets, add) } },
        onPasswordRetry = { receiver, join ->
            scope.launch { passwords.forget(receiver.id) }
            controller.dismissError()
            step = LaunchStep.Password(receiver, listOf(receiver), wasRejected = true, add = join)
        },
        onChooseSource = { launch.pickingSource = true },
        overlayOpen = step != LaunchStep.Idle || launch.pickingSource || upgrade != null,
    )
    CompositionLocalProvider(LocalUpgrade provides { upgrade = it }) {
        content(actions)
    }
}

/**
 * `setAudioRequested` only offers audio alongside the screen; nothing makes the
 * request audio-only, hence `CaptureExplanationSheet`.
 *
 * The dialog's single-app choice doesn't scope the audio, but is offered and
 * opened on: a display-wide projection makes the system treat the shade as
 * shared for the whole session. AirTone's own picker scopes audio, by uid.
 */
private fun captureIntent(context: Context): Intent {
    val manager = context.getSystemService(MediaProjectionManager::class.java)
    if (Build.VERSION.SDK_INT < 34) return manager.createScreenCaptureIntent()
    val config = if (Build.VERSION.SDK_INT >= 37) {
        MediaProjectionConfig.Builder()
            .setAudioRequested(true)
            .setSourceEnabled(MediaProjectionConfig.PROJECTION_SOURCE_DISPLAY, true)
            .setSourceEnabled(MediaProjectionConfig.PROJECTION_SOURCE_APP, true)
            .setInitiallySelectedSource(MediaProjectionConfig.PROJECTION_SOURCE_APP)
            .build()
    } else {
        MediaProjectionConfig.createConfigForUserChoice()
    }
    return manager.createScreenCaptureIntent(config)
}

/**
 * A start in progress, in a ViewModel: the consent activity on top can see ours
 * recreated, and the grant would come back to nothing.
 */
internal class LaunchState : ViewModel() {
    var step by mutableStateOf<LaunchStep>(LaunchStep.Idle)

    /** The source picker is open; independent of any start. */
    var pickingSource by mutableStateOf(false)
}

/** Where a start stands between "play here" and the service taking over. */
internal sealed interface LaunchStep {
    data object Idle : LaunchStep

    data class GroupAccess(val targets: List<Receiver>, val add: Boolean) : LaunchStep

    /** [wasRejected]: a stored password was just refused. [add]: join, don't move or start. */
    data class Password(
        val receiver: Receiver,
        val targets: List<Receiver>,
        val wasRejected: Boolean,
        val add: Boolean,
    ) : LaunchStep

    /** The one-time explanation before Android's screen-capture warning. */
    data class Explain(val targets: List<Receiver>, val source: CaptureSource) : LaunchStep

    /** Waiting on Android: runtime permissions, then capture consent. */
    data class Consent(val targets: List<Receiver>, val source: CaptureSource) : LaunchStep
}
