package com.airtone.shizuku

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.IBinder
import android.util.Log
import androidx.core.net.toUri
import kotlin.coroutines.resume
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import rikka.shizuku.Shizuku

/**
 * Allows this package's capture app op through Shizuku, for the many people
 * with no computer with adb on it. Everything here is best-effort: Shizuku may
 * be absent, stopped, or running and not yet permitted.
 */
object ShizukuGrant {

    private const val PACKAGE = "moe.shizuku.privileged.api"

    private const val PERMISSION_REQUEST_CODE = 4713

    private const val BIND_TIMEOUT_MS = 15_000L

    enum class State {
        ABSENT,

        /** Installed but not running; an unrooted phone restarts it after every boot. */
        STOPPED,

        UNPERMITTED,

        READY,
    }

    fun state(context: Context): State {
        // pingBinder is the one call that is safe before the binder arrives;
        // everything else on Shizuku throws until it has.
        if (!runCatching { Shizuku.pingBinder() }.getOrDefault(false)) {
            return if (isInstalled(context)) State.STOPPED else State.ABSENT
        }
        val granted = runCatching {
            Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)
        return if (granted) State.READY else State.UNPERMITTED
    }

    private fun isInstalled(context: Context): Boolean = try {
        context.packageManager.getPackageInfo(PACKAGE, 0)
        true
    } catch (_: PackageManager.NameNotFoundException) {
        false
    }

    /** Shizuku's own dialog, not an Android runtime permission prompt. */
    fun requestPermission() {
        runCatching { Shizuku.requestPermission(PERMISSION_REQUEST_CODE) }
            .onFailure { Log.w(TAG, "could not ask Shizuku for permission", it) }
    }

    fun installIntent(): Intent =
        Intent(Intent.ACTION_VIEW, "https://shizuku.rikka.app/download/".toUri())

    fun launchIntent(context: Context): Intent? =
        context.packageManager.getLaunchIntentForPackage(PACKAGE)

    /**
     * Binds the user service, changes the app op and lets go again: it runs one
     * command the phone then remembers for good, so nothing is kept open.
     */
    suspend fun allowCaptureConsent(context: Context): Boolean =
        runConsentOp(context) { it.allowCaptureConsent(context.packageName) }

    suspend fun resetCaptureConsent(context: Context): Boolean =
        runConsentOp(context) { it.resetCaptureConsent(context.packageName) }

    private suspend fun runConsentOp(
        context: Context,
        call: (IConsentOps) -> Boolean,
    ): Boolean = withTimeoutOrNull(BIND_TIMEOUT_MS) {
        coroutineScope {
            val ioScope = this
            suspendCancellableCoroutine { continuation ->
                val args = Shizuku.UserServiceArgs(
                    ComponentName(context.packageName, ConsentOpsService::class.java.name),
                )
                    // Explicit: the class name it otherwise uses is not stable under R8.
                    // Bump the version when IConsentOps changes so Shizuku spawns the new stub.
                    .tag("airtone-consent-ops")
                    .processNameSuffix("consent")
                    .version(2)
                    .daemon(false)

                val connection = object : ServiceConnection {
                    override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
                        val connection = this
                        // Offload the blocking AIDL call so a slow `cmd appops` does not stall main/binder callbacks.
                        ioScope.launch(Dispatchers.IO) {
                            val succeeded = try {
                                IConsentOps.Stub.asInterface(binder)?.let(call) == true
                            } catch (failure: Throwable) {
                                Log.w(TAG, "consent op call failed", failure)
                                false
                            } finally {
                                runCatching { Shizuku.unbindUserService(args, connection, true) }
                            }
                            if (continuation.isActive) continuation.resume(succeeded)
                        }
                    }

                    override fun onServiceDisconnected(name: ComponentName?) {
                        if (continuation.isActive) continuation.resume(false)
                    }
                }

                // A service that never connects would otherwise hold the caller forever.
                continuation.invokeOnCancellation {
                    runCatching { Shizuku.unbindUserService(args, connection, true) }
                }

                runCatching { Shizuku.bindUserService(args, connection) }.onFailure {
                    Log.w(TAG, "could not bind the Shizuku user service", it)
                    if (continuation.isActive) continuation.resume(false)
                }
            }
        }
    } ?: false

    private const val TAG = "AirTone"
}
