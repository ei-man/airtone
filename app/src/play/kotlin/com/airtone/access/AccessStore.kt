package com.airtone.access

import android.content.Context
import android.widget.Toast
import androidx.compose.runtime.Composable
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

class AccessStore(context: Context, sessions: StateFlow<SessionState>) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val prefs = context.getSharedPreferences("play_access", Context.MODE_PRIVATE)
    private var start = prefs.getLong("trial_start", 0).takeIf { it > 0 }
    private var catalog = Catalog(prefs.getStringSet("purchases", emptySet()).orEmpty())
    private var expiry: Job? = null
    private val current = MutableStateFlow(catalog.access(start, System.currentTimeMillis()))
    val access: StateFlow<Access> = current
    private val billing by lazy {
        PlayBilling(context, scope) { ids ->
            prefs.edit { putStringSet("purchases", ids) }
            catalog = Catalog(ids)
            update()
        }
    }

    init {
        if (start == null) scope.launch {
            sessions.first { it.streamingReceivers.size >= 2 }
            val now = System.currentTimeMillis()
            start = now
            prefs.edit { putLong("trial_start", now) }
            update()
            if (catalog.owned != Tier.PATRON) {
                Toast.makeText(context, "All features unlocked for 7 days. No automatic charge.", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun update() {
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

    fun resume() {
        update()
        billing.refresh()
    }

    @Composable
    fun Upgrades(required: Tier, dismiss: () -> Unit) = UpgradeDialog(billing, required, dismiss)
}
