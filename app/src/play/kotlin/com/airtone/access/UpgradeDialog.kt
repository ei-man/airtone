package com.airtone.access

import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.airtone.R
import com.airtone.ui.settings.ActionRow
import com.airtone.ui.settings.Group
import com.airtone.ui.theme.AppTheme
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import kotlinx.coroutines.launch

private fun Access.summary(): String = when {
    owned == Tier.PATRON -> "All features and themes unlocked"
    trialUntil != null -> {
        val date = Instant.ofEpochMilli(trialUntil).atZone(ZoneId.systemDefault())
        "Full access until " + date.format(DateTimeFormatter.ofLocalizedDateTime(FormatStyle.SHORT))
    }
    owned >= Tier.PRO -> "Unlimited speakers and saved groups"
    trialAvailable -> "Play on two speakers to start a 7-day trial of everything. No automatic charge."
    else -> "Your trial has ended. You can still play on one speaker for free."
}

@Composable
fun UpgradeRow() {
    val access = LocalAccess.current
    val upgrade = LocalUpgrade.current
    Group("Your plan") {
        ActionRow(
            icon = R.drawable.ic_line_wave,
            title = "AirTone ${access.owned.label}",
            description = access.summary(),
            tag = "setting_upgrades",
            onClick = { upgrade(Tier.FREE) },
        )
    }
}

@Composable
internal fun UpgradeDialog(billing: PlayBilling, required: Tier, dismiss: () -> Unit) {
    val activity = LocalActivity.current ?: return
    val scope = rememberCoroutineScope()
    val shop by billing.shop.collectAsStateWithLifecycle()
    LaunchedEffect(billing) { billing.refresh(showPrices = true) }
    Dialog(onDismissRequest = dismiss) {
        UpgradeContent(shop, required, dismiss, restore = { billing.refresh(showPrices = true, restore = true) }) { product, price ->
            scope.launch { billing.buy(activity, product, price) }
        }
    }
}

@Composable
internal fun UpgradeContent(
    shop: Shop,
    required: Tier,
    dismiss: () -> Unit,
    restore: () -> Unit,
    buy: (Product, String) -> Unit,
) {
    val access = LocalAccess.current
    val colors = MaterialTheme.colorScheme
    val type = MaterialTheme.typography
    Surface(shape = MaterialTheme.shapes.extraLarge, color = colors.surfaceContainerHigh) {
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            val title = when {
                required <= access.owned -> "AirTone ${access.owned.label}"
                required == Tier.PRO -> "Play on more speakers"
                else -> "Unlock this theme"
            }
            Text(title, style = type.headlineSmall)
            Text(access.summary(), style = type.bodyMedium)
            if (access.owned != Tier.PATRON) {
                val note = if (access.owned == Tier.FREE) "One-time purchases. No subscriptions."
                    else "Lifetime upgrades. Prices include credit for ${access.owned.label}."
                Text(note, style = type.bodySmall, color = colors.onSurfaceVariant)
            }
            for (product in Product.entries.filter { it.from == access.owned && it.to >= required }) {
                HorizontalDivider()
                val tier = product.to
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(tier.label, Modifier.weight(1f), style = type.titleMedium)
                    val price = shop.prices[product]
                    if (price != null) {
                        Button(onClick = { buy(product, price) }, enabled = !shop.busy) { Text(price) }
                    }
                }
                val themes = AppTheme.entries.filter { it.tier == tier }.joinToString { it.label }
                val description = when (tier) {
                    Tier.SUPPORTER -> "Support development and get Pro plus $themes."
                    Tier.PATRON -> "Give extra support and get everything in Supporter plus $themes."
                    else -> "Play on any number of speakers and save groups."
                }
                Text(description, style = type.bodyMedium)
            }
            if (shop.busy) Text("Checking Google Play…", style = type.bodyMedium)
            shop.message?.let { Text(it, color = colors.primary, style = type.bodyMedium) }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                TextButton(onClick = restore, enabled = !shop.busy) { Text("Restore purchases") }
                TextButton(onClick = dismiss) { Text("Close") }
            }
        }
    }
}
