package com.airtone.ui.session

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.os.Build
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
import com.airtone.model.Receiver
import com.airtone.ui.capture.AppPickerDialog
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
    private val onChooseApp: () -> Unit,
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

    /** Opens the app picker; hosted here because it also gates a first-ever start. */
    fun chooseCaptureApp() = onChooseApp()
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
    var pendingTarget by launch::pendingTarget
    var pendingSource by launch::pendingSource
    var appPickFor by launch::appPickFor
    var passwordFor by launch::passwordFor
    var explainCaptureFor by launch::explainCaptureFor

    fun abandon() {
        pendingTarget = null
        cancelled()
    }

    val projectionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        val target = pendingTarget
        val data = result.data
        if (result.resultCode == Activity.RESULT_OK && data != null && target != null) {
            controller.start(target, result.resultCode, data, pendingSource)
            pendingTarget = null
            started()
        } else {
            abandon()
        }
    }

    fun requestCaptureConsent() {
        val manager = context.getSystemService(MediaProjectionManager::class.java)
        projectionLauncher.launch(captureIntent(manager))
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { grants ->
        // Notifications are optional; without RECORD_AUDIO there is nothing to send.
        if (grants[Manifest.permission.RECORD_AUDIO] != false) {
            requestCaptureConsent()
        } else {
            abandon()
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
     * Hands the receiver to a running session, if any; it already holds the
     * grant. [started] fires for a move, not an add: it closes the picker, and
     * adding is something you may do twice.
     */
    fun joinLiveSession(receiver: Receiver, add: Boolean): Boolean {
        val joined = if (add) controller.addReceiver(receiver) else controller.moveTo(receiver)
        if (joined && !add) started()
        return joined
    }

    /**
     * Password first (advertised as `pw`), since a wrong one after the
     * per-session capture consent would waste it. Then the capture explanation,
     * before Android's screen-capture warning. A receiver joining a live session
     * stops after the password: the rest belongs to the capture.
     */
    suspend fun continueAfterPassword(receiver: Receiver, add: Boolean) {
        if (joinLiveSession(receiver, add)) return

        // Nothing chosen yet is a first-ever start: ask before asking Android.
        val source = settings.captureChoice.first().source ?: run {
            appPickFor = AppPickRequest(receiver, add)
            return
        }

        pendingTarget = receiver
        pendingSource = source
        if (settings.captureExplained.first()) {
            requestRuntimePermissions()
        } else {
            explainCaptureFor = receiver
        }
    }

    fun beginStreaming(receiver: Receiver, add: Boolean) {
        scope.launch {
            if (receiver.requiresPassword && passwords.get(receiver.id) == null) {
                passwordFor = PasswordRequest(receiver, wasRejected = false, add = add)
                return@launch
            }
            continueAfterPassword(receiver, add)
        }
    }

    /** Stores the password and picks the flow back up where it left off. */
    fun submitPassword(request: PasswordRequest, password: String) {
        passwordFor = null
        scope.launch {
            passwords.put(request.receiver.id, password)
            continueAfterPassword(request.receiver, request.add)
        }
    }

    val captureChoice by settings.captureChoice.collectAsStateWithLifecycle(initialValue = null)
    appPickFor?.let { request ->
        AppPickerDialog(
            recent = captureChoice?.lastApp,
            onPick = { app ->
                appPickFor = null
                scope.launch {
                    settings.setCaptureSource(CaptureSource.App(app.packageName))
                    request.receiver?.let { continueAfterPassword(it, request.add) }
                }
            },
            onDismiss = {
                appPickFor = null
                if (request.receiver != null) abandon()
            },
        )
    }

    passwordFor?.let { request ->
        PasswordPromptSheet(
            receiverName = request.receiver.displayName,
            wasRejected = request.wasRejected,
            onSubmit = { password -> submitPassword(request, password) },
            onDismiss = {
                passwordFor = null
                abandon()
            },
        )
    }

    explainCaptureFor?.let { receiver ->
        CaptureExplanationSheet(
            receiverName = receiver.displayName,
            onContinue = {
                explainCaptureFor = null
                scope.launch { settings.setCaptureExplained(true) }
                requestRuntimePermissions()
            },
            onDismiss = {
                explainCaptureFor = null
                abandon()
            },
        )
    }

    // Not remembered: it closes over this composition's launchers and state.
    content(
        StreamingLaunch(
            onPlay = { receiver -> beginStreaming(receiver, add = false) },
            onAdd = { receiver -> beginStreaming(receiver, add = true) },
            onPasswordRetry = { receiver, join ->
                scope.launch { passwords.forget(receiver.id) }
                controller.dismissError()
                passwordFor = PasswordRequest(receiver, wasRejected = true, add = join)
            },
            onChooseApp = { appPickFor = AppPickRequest(receiver = null, add = false) },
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
private fun captureIntent(manager: MediaProjectionManager): Intent {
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
    /** The receiver awaiting permission grants and capture consent. */
    var pendingTarget by mutableStateOf<Receiver?>(null)

    /** What that start will capture, resolved before the consent dialog. */
    var pendingSource by mutableStateOf<CaptureSource>(CaptureSource.SystemAudio)

    var appPickFor by mutableStateOf<AppPickRequest?>(null)

    /** The receiver awaiting a password, and what to do once it has one. */
    var passwordFor by mutableStateOf<PasswordRequest?>(null)

    /** Receiver awaiting the one-time screen-capture explanation. */
    var explainCaptureFor by mutableStateOf<Receiver?>(null)
}

/** A receiver waiting on an app to stream, or none when only the choice is being made. */
internal data class AppPickRequest(val receiver: Receiver?, val add: Boolean)

/** A receiver waiting on a password; [add] is decided when the prompt is raised. */
internal data class PasswordRequest(
    val receiver: Receiver,
    /** True when a stored password was just rejected, so the prompt can say so. */
    val wasRejected: Boolean,
    /** True to join a running session rather than move it or start one. */
    val add: Boolean,
)

private val REQUIRED_PERMISSIONS = buildList {
    add(Manifest.permission.RECORD_AUDIO)
    if (NotificationPermission.isRequired) add(NotificationPermission.NAME)
}

private fun Context.isGranted(permission: String): Boolean =
    ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED
