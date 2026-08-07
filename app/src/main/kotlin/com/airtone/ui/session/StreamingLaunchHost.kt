package com.airtone.ui.session

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import com.airtone.AirToneApplication
import com.airtone.model.Receiver
import com.airtone.ui.permission.CaptureExplanationDialog
import com.airtone.ui.permission.PasswordPromptDialog
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/** Starts a session, and re-asks for a password the receiver refused. */
class StreamingLaunch internal constructor(
    private val onBegin: (Receiver) -> Unit,
    private val onPasswordRetry: (Receiver) -> Unit,
) {
    fun begin(receiver: Receiver) = onBegin(receiver)

    /**
     * Clears the stored password and asks again. Separate from [begin] because
     * the stored value is what was just refused: leaving it in place would let
     * a reconnect silently retry with the same wrong password.
     */
    fun promptForPassword(receiver: Receiver) = onPasswordRetry(receiver)
}

/**
 * Everything that has to happen between "stream here" and audio flowing,
 * hoisted out of any one screen.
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

    // The receiver awaiting permission grants and capture consent.
    var pendingTarget by remember { mutableStateOf<Receiver?>(null) }

    /** Receiver awaiting a password, and whether a stored one was just rejected. */
    var passwordFor by remember { mutableStateOf<Pair<Receiver, Boolean>?>(null) }

    /** Receiver awaiting the one-time screen-capture explanation. */
    var explainCaptureFor by remember { mutableStateOf<Receiver?>(null) }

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
            controller.start(target, result.resultCode, data)
            pendingTarget = null
            started()
        } else {
            abandon()
        }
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
            onBegin = ::beginStreaming,
            onPasswordRetry = { receiver ->
                scope.launch { passwords.forget(receiver.id) }
                controller.dismissError()
                passwordFor = receiver to true
            },
        ),
    )
}

private val REQUIRED_PERMISSIONS = listOf(
    Manifest.permission.RECORD_AUDIO,
    Manifest.permission.POST_NOTIFICATIONS,
)

private fun Context.isGranted(permission: String): Boolean =
    ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED
