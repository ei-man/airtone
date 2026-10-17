package com.airtone.shizuku

import android.util.Log

/**
 * Runs inside Shizuku, as shell. Uses `cmd appops`, not `IAppOpsService` over
 * binder, whose transaction codes drift between releases. The app re-reads the
 * op afterwards.
 */
class ConsentOpsService : IConsentOps.Stub() {

    override fun allowCaptureConsent(packageName: String): Boolean {
        val command = arrayOf("cmd", "appops", "set", packageName, "PROJECT_MEDIA", "allow")
        return try {
            val process = Runtime.getRuntime().exec(command)
            val error = process.errorStream.bufferedReader().use { it.readText() }.trim()
            val status = process.waitFor()
            if (status != 0 || error.isNotEmpty()) {
                Log.w(TAG, "appops set exited $status: $error")
            }
            status == 0 && error.isEmpty()
        } catch (failure: Exception) {
            Log.w(TAG, "appops set failed", failure)
            false
        }
    }

    override fun destroy() {
        System.exit(0)
    }

    private companion object {
        const val TAG = "AirTone"
    }
}
