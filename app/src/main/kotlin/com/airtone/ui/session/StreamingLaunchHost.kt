package com.airtone.ui.session

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.airtone.AirToneApplication
import com.airtone.capture.CaptureSource
import com.airtone.capture.ConsentShortcutState
import com.airtone.model.Fix
import com.airtone.model.Receiver
import com.airtone.model.ReceiverStatus
import com.airtone.ui.RefreshOnResume
import com.airtone.ui.capture.SourcePickerDialog
import com.airtone.ui.permission.CaptureExplanationSheet
import com.airtone.ui.permission.NotificationPermission
import com.airtone.ui.permission.PasswordPromptSheet
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * Plays to a receiver, adds one to what is already playing, and re-asks for a
 * password the receiver refused.
 */
class StreamingLaunch internal constructor(
    private val onPlay: (Receiver) -> Unit,
    private val onAdd: (Receiver) -> Unit,
    private val onPasswordRetry: (Receiver, Boolean) -> Unit,
    private val onChooseSource: () -> Unit,
    /** True while a permission, password, explanation, or source sheet is shown. */
    val overlayOpen: Boolean,
) {
    /** Plays to this receiver, moving a live session there without a consent dialog. */
    fun play(receiver: Receiver) = onPlay(receiver)

    /** Plays to this receiver as well, leaving the rest of the session alone. */
    fun add(receiver: Receiver) = onAdd(receiver)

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
 * consent), hence a composable. [onStarted] and [onCancelled] let the picker
 * close itself.
 */
@Composable
fun StreamingLaunchHost(
    onStarted: () -> Unit = {},
    onCancelled: () -> Unit = {},
    content: @Composable (StreamingLaunch) -> Unit,
) {
    val context = LocalContext.current
    val container = (context.applicationContext as AirToneApplication).container
    val controller = container.streaming
    val settings = container.settings
    val passwords = container.passwords
    val scope = rememberCoroutineScope()

    // The result callbacks outlive this composition.
    val started by rememberUpdatedState(onStarted)
    val cancelled by rememberUpdatedState(onCancelled)

    val launch: LaunchState = viewModel()
    var step by launch::step

    fun abandon() {
        step = LaunchStep.Idle
        cancelled()
    }

    val projectionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        val consent = step as? LaunchStep.Consent
        val data = result.data
        if (result.resultCode == Activity.RESULT_OK && data != null && consent != null) {
            controller.start(consent.receiver, result.resultCode, data, consent.source)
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
        if (context.isGranted(Manifest.permission.RECORD_AUDIO)) {
            projectionLauncher.launch(captureIntent(context))
        } else {
            if (consent != null) {
                controller.failStart(
                    consent.receiver,
                    ReceiverStatus.Stage.Failed("AirTone needs microphone access to capture audio.", fix = Fix.MICROPHONE),
                )
            }
            abandon()
        }
    }

    fun askForConsent(receiver: Receiver, source: CaptureSource) {
        step = LaunchStep.Consent(receiver, source)
        val missing = REQUIRED_PERMISSIONS.filterNot { context.isGranted(it) }
        if (missing.isEmpty()) {
            projectionLauncher.launch(captureIntent(context))
        } else {
            permissionLauncher.launch(missing.toTypedArray())
        }
    }

    /**
     * Password first (advertised as `pw`), since a wrong one after the
     * per-session capture consent would waste it. A receiver joining a live
     * session stops there: it reuses the session's capture. Otherwise the
     * capture explanation, once, before Android's screen-capture warning.
     * [started] fires for a move, not an add: it closes the picker, and adding
     * is something you may do twice.
     */
    suspend fun continueAfterPassword(receiver: Receiver, add: Boolean) {
        val joined = if (add) controller.addReceiver(receiver) else controller.moveTo(receiver)
        if (joined) {
            step = LaunchStep.Idle
            if (!add) started()
            return
        }
        val source = settings.captureChoice.first().source
        if (settings.captureExplained.first()) {
            askForConsent(receiver, source)
        } else {
            step = LaunchStep.Explain(receiver, source)
        }
    }

    fun beginStreaming(receiver: Receiver, add: Boolean) {
        scope.launch {
            if (receiver.requiresPassword && passwords.get(receiver.id) == null) {
                step = LaunchStep.Password(receiver, wasRejected = false, add = add)
            } else {
                continueAfterPassword(receiver, add)
            }
        }
    }

    val captureChoice by settings.captureChoice.collectAsStateWithLifecycle(initialValue = null)
    val session by controller.state.collectAsStateWithLifecycle()
    RefreshOnResume { ConsentShortcutState.refresh(context) }
    val consentSkipped by ConsentShortcutState.allowed.collectAsStateWithLifecycle()
    if (launch.pickingSource) {
        SourcePickerDialog(
            selected = captureChoice?.source,
            recent = captureChoice?.lastApp,
            asksConsent = !consentSkipped && !session.isActive,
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
        is LaunchStep.Password -> PasswordPromptSheet(
            receiverName = current.receiver.displayName,
            wasRejected = current.wasRejected,
            onSubmit = { password ->
                scope.launch {
                    passwords.put(current.receiver.id, password)
                    continueAfterPassword(current.receiver, current.add)
                }
            },
            onDismiss = ::abandon,
        )
        is LaunchStep.Explain -> CaptureExplanationSheet(
            receiverName = current.receiver.displayName,
            onContinue = {
                scope.launch { settings.setCaptureExplained(true) }
                askForConsent(current.receiver, current.source)
            },
            onDismiss = ::abandon,
        )
        LaunchStep.Idle, is LaunchStep.Consent -> Unit
    }

    // Not remembered: it closes over this composition's launchers and state.
    content(
        StreamingLaunch(
            onPlay = { receiver -> beginStreaming(receiver, add = false) },
            onAdd = { receiver -> beginStreaming(receiver, add = true) },
            onPasswordRetry = { receiver, join ->
                scope.launch { passwords.forget(receiver.id) }
                controller.dismissError()
                step = LaunchStep.Password(receiver, wasRejected = true, add = join)
            },
            onChooseSource = { launch.pickingSource = true },
            overlayOpen = step != LaunchStep.Idle || launch.pickingSource,
        ),
    )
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

    /** [wasRejected]: a stored password was just refused. [add]: join, don't move or start. */
    data class Password(val receiver: Receiver, val wasRejected: Boolean, val add: Boolean) : LaunchStep

    /** The one-time explanation before Android's screen-capture warning. */
    data class Explain(val receiver: Receiver, val source: CaptureSource) : LaunchStep

    /** Waiting on Android: runtime permissions, then capture consent. */
    data class Consent(val receiver: Receiver, val source: CaptureSource) : LaunchStep
}

private val REQUIRED_PERMISSIONS = buildList {
    add(Manifest.permission.RECORD_AUDIO)
    if (NotificationPermission.isRequired) add(NotificationPermission.NAME)
}

private fun Context.isGranted(permission: String): Boolean =
    ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED
