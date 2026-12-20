package com.airtone.access

import android.content.Context
import androidx.activity.compose.LocalActivity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import com.airtone.model.SessionState
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

class AccessStore(context: Context, sessions: StateFlow<SessionState>) : Plan(context, sessions, "play_access") {
    private val billing by lazy { PlayBilling(context, scope, ::purchases) }

    fun resume() {
        update()
        billing.refresh()
    }

    @Composable
    fun Upgrades(required: Tier, onTrial: (() -> Unit)? = null, dismiss: () -> Unit) {
        val billing = this.billing
        val activity = LocalActivity.current ?: return
        val scope = rememberCoroutineScope()
        val shop by billing.shop.collectAsState()
        LaunchedEffect(billing) { billing.refresh(showPrices = true) }
        UpgradeSheet(
            shop, required, dismiss, retry = { billing.refresh(showPrices = true) },
            activateTrial = ::activateTrial, joinWithTrial = onTrial, redeem = ::redeem,
        ) { product, price ->
            scope.launch { billing.buy(activity, product, price) }
        }
    }
}

@Composable
internal fun BillingControls() = Unit
