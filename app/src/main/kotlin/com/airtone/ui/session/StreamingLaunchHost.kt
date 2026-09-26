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
import androidx.lifecycle.viewmodel.compose.viewModel
import com.airtone.AirToneApplication
import com.airtone.capture.CaptureSource
import com.airtone.capture.ConsentShortcut
import com.airtone.model.Receiver
import com.airtone.ui.capture.AppPickerDialog
import com.airtone.ui.permission.CaptureExplanationDialog
import com.airtone.ui.permission.PasswordPromptDialog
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
    /**
     * Plays to this receiver, moving a live session there rather than starting
     * a second one — which is what makes an in-app move cost no consent dialog.
     */
    fun play(receiver: Receiver) = onPlay(receiver)

    /** Plays to this receiver as well, leaving the rest of the session alone. */
    fun add(receiver: Receiver) = onAdd(receiver)

    /**
     * Clears the stored password and asks again. Separate from [play] because
     * the stored value is what was just refused: leaving it in place would let
     * a reconnect silently retry with the same wrong password.
     *
     * [join] says the receiver is rejoining a session that is still running, so
     * what follows the password is an add rather than a start.
     */
    fun promptForPassword(receiver: Receiver, join: Boolean) = onPasswordRetry(receiver, join)

    /** Opens the app picker; hosted here because it also gates a first-ever start. */
    fun chooseCaptureApp() = onChooseApp()
}

/**
 * Everything that has to happen between "play here" and audio flowing, hoisted
 * out of any one screen.
 *
 * Two places start sessions — the receiver list, and the Quick Settings picker,
 * which has to manage it from a cold process where the app has never been
 * opened. All of it needs an activity (runtime permissions and the capture
 * consent both do), which is why the service cannot own any of it, and why the
 * shared piece is a composable rather than a plain class.
 *
 * [onStarted] and [onCancelled] exist for the picker: it is a one-shot surface
 * over someone else's screen and has to close itself when the flow ends either
 * way. The full app ignores both.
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

    // The result callbacks below outlive the composition that created them, so
    // they must not capture the caller's lambdas by value.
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
     * Hands the receiver to a session that is already running, and says whether
     * there was one. A live session holds the capture grant — the service
     * releases it on every path that leaves the active state — so nothing below
     * this point has to happen at all.
     *
     * [started] fires for a move and deliberately not for an add. It is what
     * closes the Quick Settings picker, and a move is the end of that visit
     * while adding speakers is something you may want to do twice.
     */
    fun joinLiveSession(receiver: Receiver, add: Boolean): Boolean {
        val joined = if (add) controller.addReceiver(receiver) else controller.moveTo(receiver)
        if (joined && !add) started()
        return joined
    }

    /**
     * The steps in the order that wastes the least of the user's time.
     *
     * The password comes first because a receiver advertises `pw` in its mDNS
     * record, so we know before asking for anything else. Capture consent is
     * expensive to spend — Android 14 makes it per-session — and a wrong
     * password after it would throw it away.
     *
     * The capture explanation then sits between the user's tap and Android's
     * "AirTone will start capturing everything displayed on your screen",
     * which is otherwise the first thing they learn about this app.
     *
     * A receiver joining a live session skips everything after the password:
     * the consent, the explanation and the runtime grants all belong to the
     * capture, and the capture is already running. The password does not — it
     * is advertised per receiver, so a speaker joining a group can need one
     * that the speaker already playing never did.
     */
    suspend fun continueAfterPassword(receiver: Receiver, add: Boolean) {
        if (joinLiveSession(receiver, add)) return

        // No picker is drawn where Android still asks on every start (see
        // CaptureSourceControls.visible), so a remembered app must not be honoured.
        val source = if (!ConsentShortcut.isActive(context)) {
            CaptureSource.SystemAudio
        } else {
            // Nothing chosen yet is a first-ever start: ask before asking Android.
            settings.captureChoice.first().source ?: run {
                appPickFor = AppPickRequest(receiver, add)
                return
            }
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

    appPickFor?.let { request ->
        AppPickerDialog(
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
        PasswordPromptDialog(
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
        CaptureExplanationDialog(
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

    // Deliberately not remembered: the handle closes over this composition's
    // launchers and state, and rebuilding it each pass is cheaper than
    // reasoning about whether a stale capture could still be correct.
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
 * `setAudioRequested` only asks the consent UI to offer audio *alongside* the
 * screen; nothing declares an audio-only request or rewords the screen-capture
 * warning, which is why `CaptureExplanationDialog` still exists.
 *
 * The dialog's single-app choice does not reach the audio: the capture mix is
 * built from usages, capture policy and manifest opt-in, and the projection's
 * chosen app is not among its inputs, nor does the result Intent name it.
 * It is offered anyway — a greyed-out entry reads worse than one that works
 * for the screen and is ignored for the sound — and opened on, because a
 * display-wide projection makes the system treat the shade as shared for the
 * hours a session runs, though no VirtualDisplay is ever created here. Scoping
 * the audio to an app for real is AirTone's own picker, by uid.
 */
private fun captureIntent(manager: MediaProjectionManager): Intent {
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
 * A start in progress, kept in a ViewModel so it outlives the activity.
 *
 * Android's capture consent is another activity on top of this one, and
 * rotating or changing theme under it recreates ours. Held in the composition,
 * the receiver was gone by the time the grant came back, and the grant was
 * thrown away.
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

/**
 * A receiver waiting on a password.
 *
 * Named rather than a pair because it has to survive the dialog: [add] is
 * decided when the prompt is raised — the `+` on a live session, or the tap
 * that starts one — and there is nothing left at the point the password comes
 * back to work it out from.
 */
internal data class PasswordRequest(
    val receiver: Receiver,
    /** True when a stored password was just rejected, so the prompt can say so. */
    val wasRejected: Boolean,
    /** True to join a running session rather than move it or start one. */
    val add: Boolean,
)

private val REQUIRED_PERMISSIONS = listOf(
    Manifest.permission.RECORD_AUDIO,
    Manifest.permission.POST_NOTIFICATIONS,
)

private fun Context.isGranted(permission: String): Boolean =
    ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED
