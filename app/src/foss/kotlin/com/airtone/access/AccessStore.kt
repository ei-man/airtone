package com.airtone.access

import android.content.Context
import androidx.compose.runtime.Composable
import com.airtone.model.SessionState
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.MutableStateFlow

@Suppress("UNUSED_PARAMETER")
class AccessStore(context: Context, sessions: StateFlow<SessionState>) {
    val access: StateFlow<Access> = MutableStateFlow(Access(Tier.PATRON))
    fun resume() = Unit
    fun activateOnPlayback() = Unit

    @Composable
    fun Upgrades(required: Tier, onTrial: (() -> Unit)? = null, dismiss: () -> Unit) = Unit
}

@Composable
fun UpgradeRow() = Unit

@Composable
internal fun BillingControls() = Unit

internal const val showThemeTiers = false
