package com.airtone.access

import android.content.Context
import android.widget.Toast
import androidx.core.content.edit
import com.airtone.model.SessionState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

abstract class Plan internal constructor(context: Context, sessions: StateFlow<SessionState>, name: String) {
    protected val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val prefs = context.getSharedPreferences(name, Context.MODE_PRIVATE)
    private val start = MutableStateFlow(prefs.getLong("trial_start", 0).takeIf { it > 0 })
    protected var receipts = prefs.getStringSet("purchases", emptySet()).orEmpty()
        private set
    private var catalog = Catalog(receipts)
    private var expiry: Job? = null
    private val current = MutableStateFlow(catalog.access(start.value, System.currentTimeMillis()))
    val access: StateFlow<Access> = current

    protected fun purchases(ids: Set<String>) {
        prefs.edit { putStringSet("purchases", ids) }
        receipts = ids
        catalog = Catalog(ids)
        update()
    }

    init {
        scope.launch {
            start.collectLatest { time ->
                if (time != null) return@collectLatest
                sessions.first { it.streamingReceivers.size >= 2 }
                trial(System.currentTimeMillis())
                val message = when (catalog.owned) {
                    Tier.FREE -> "All features unlocked for 7 days. No automatic charge."
                    Tier.PRO, Tier.SUPPORTER -> "Try all 12 themes for 7 days. Your lifetime plan stays the same."
                    Tier.PATRON -> return@collectLatest
                }
                Toast.makeText(context, message, Toast.LENGTH_LONG).show()
            }
        }
    }

    protected fun trial(time: Long?) {
        start.value = time
        prefs.edit { if (time == null) remove("trial_start") else putLong("trial_start", time) }
        update()
    }

    protected fun update() {
        val now = System.currentTimeMillis()
        current.value = catalog.access(start.value, now)
        expiry?.cancel()
        expiry = current.value.trialUntil?.let { end ->
            scope.launch {
                delay(end - now)
                update()
            }
        }
    }
}
