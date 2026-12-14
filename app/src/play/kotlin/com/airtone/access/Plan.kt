package com.airtone.access

import android.content.Context
import androidx.core.content.edit
import com.airtone.model.SessionState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

abstract class Plan internal constructor(context: Context, private val sessions: StateFlow<SessionState>, name: String) {
    protected val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val prefs = context.getSharedPreferences(name, Context.MODE_PRIVATE)
    private var start = prefs.getLong("trial_start", 0).takeIf { it > 0 }
    protected var receipts = prefs.getStringSet("purchases", emptySet()).orEmpty()
        private set
    private var catalog = Catalog(receipts)
    private var activation: Job? = null
    private var expiry: Job? = null
    private val current = MutableStateFlow(catalog.access(start, System.currentTimeMillis()))
    val access: StateFlow<Access> = current

    protected fun purchases(ids: Set<String>) {
        prefs.edit { putStringSet("purchases", ids) }
        receipts = ids
        catalog = Catalog(ids)
        if (catalog.owned != Tier.FREE) activation?.cancel()
        update()
    }

    fun activateOnPlayback() {
        if (start != null || catalog.owned != Tier.FREE || activation?.isActive == true) return
        activation = scope.launch {
            sessions.first { it.streamingReceivers.size >= 2 }
            activateTrial()
        }
    }

    internal fun activateTrial() {
        if (start == null) trial(System.currentTimeMillis())
    }

    protected fun trial(time: Long?) {
        activation?.cancel()
        start = time
        prefs.edit { if (time == null) remove("trial_start") else putLong("trial_start", time) }
        update()
    }

    protected fun update() {
        val now = System.currentTimeMillis()
        current.value = catalog.access(start, now)
        expiry?.cancel()
        expiry = current.value.trialUntil?.let { end ->
            scope.launch {
                delay(end - now)
                update()
            }
        }
    }
}
