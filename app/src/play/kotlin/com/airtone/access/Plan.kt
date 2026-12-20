package com.airtone.access

import android.content.Context
import androidx.core.content.edit
import com.airtone.model.SessionState
import java.security.MessageDigest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

private const val CODE_HASH = "190db08ff4c5ce0bd0eff97631470b52bde210e43e05ea7bfdb77618cb13ba64"

abstract class Plan internal constructor(
    context: Context,
    private val sessions: StateFlow<SessionState>,
    name: String,
    private val codeHash: String = CODE_HASH,
) {
    protected val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val prefs = context.getSharedPreferences(name, Context.MODE_PRIVATE)
    private var start = prefs.getLong("trial_start", 0).takeIf { it > 0 }
    protected var receipts = prefs.getStringSet("purchases", emptySet()).orEmpty()
        private set
    private var catalog = Catalog(receipts)
    private var activation: Job? = null
    private var expiry: Job? = null
    private val current = MutableStateFlow(resolveAccess(System.currentTimeMillis()))
    val access: StateFlow<Access> = current

    private fun resolveAccess(now: Long): Access {
        val access = catalog.access(start, now)
        if (access.owned == Tier.PATRON || prefs.getString("redeemed", null) != codeHash) return access
        return access.copy(complimentary = true)
    }

    internal fun redeem(code: String): Boolean {
        val normalized = code.filterNot { it.isWhitespace() || it == '-' }.uppercase()
        val hash = MessageDigest.getInstance("SHA-256").digest(normalized.toByteArray()).toHexString()
        if (hash != codeHash) return false
        // Saving the matching digest ties the grant to this code across app updates.
        prefs.edit { putString("redeemed", hash) }
        activation?.cancel()
        update()
        return true
    }

    protected fun purchases(ids: Set<String>) {
        prefs.edit { putStringSet("purchases", ids) }
        receipts = ids
        catalog = Catalog(ids)
        if (catalog.owned != Tier.FREE) activation?.cancel()
        update()
    }

    fun activateOnPlayback() {
        if (start != null || current.value.canStartGroup || activation?.isActive == true) return
        activation = scope.launch {
            sessions.first { it.streamingReceivers.size >= 2 }
            activateTrial()
        }
    }

    internal fun activateTrial() {
        if (start == null && !current.value.complimentary) trial(System.currentTimeMillis())
    }

    protected fun trial(time: Long?) {
        activation?.cancel()
        start = time
        prefs.edit { if (time == null) remove("trial_start") else putLong("trial_start", time) }
        update()
    }

    protected fun update() {
        val now = System.currentTimeMillis()
        current.value = resolveAccess(now)
        expiry?.cancel()
        expiry = current.value.trialUntil?.let { end ->
            scope.launch {
                delay(end - now)
                update()
            }
        }
    }
}
