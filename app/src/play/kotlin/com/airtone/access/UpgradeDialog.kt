package com.airtone.access

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.airtone.R
import com.airtone.ui.DetailScreen
import com.airtone.ui.settings.ActionRow
import com.airtone.ui.settings.Group

internal const val showThemeTiers = true

private val Access.title get() = if (owned == Tier.FREE) "AirTone Free" else "${owned.label} · Lifetime"

private val Access.benefits get() = when (owned) {
    Tier.PATRON -> "Unlimited speakers, saved groups and all 12 themes."
    Tier.SUPPORTER -> "Unlimited speakers, saved groups and 8 themes."
    Tier.PRO -> "Unlimited speakers, saved groups and 4 themes."
    Tier.FREE -> when {
        trialAvailable -> "Play on two speakers to start a 7-day trial of everything. No automatic charge."
        trialUntil != null -> "After the trial, keep one speaker and 4 themes. No automatic charge."
        else -> "Your trial has ended. One speaker and 4 themes are yours to keep."
    }
}

private val Access.trialExtras get() = trialEnd?.let { end ->
    when (owned) {
        Tier.FREE -> "Full access until $end"
        Tier.PRO -> "Trial · 8 extra themes until $end"
        Tier.SUPPORTER -> "4 Patron themes on trial until $end"
        Tier.PATRON -> null
    }
}

@Composable
fun UpgradeRow() {
    val access = LocalAccess.current
    val upgrade = LocalUpgrade.current
    Group("Your plan") {
        ActionRow(
            icon = R.drawable.ic_line_wave,
            title = access.title,
            description = access.trialExtras ?: access.benefits,
            tag = "setting_upgrades",
            onClick = { upgrade(Tier.FREE) },
        )
    }
}

internal data class Shop(
    val prices: Map<Product, String> = emptyMap(),
    val message: String? = null,
    val busy: Boolean = false,
    val retryable: Boolean = false,
)

@Composable
internal fun UpgradeScreen(
    shop: Shop,
    required: Tier,
    dismiss: () -> Unit,
    retry: () -> Unit,
    buy: (Product, String) -> Unit,
) {
    Dialog(
        onDismissRequest = dismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
        UpgradeContent(shop, required, dismiss, retry, buy)
    }
}

@Composable
internal fun UpgradeContent(
    shop: Shop,
    required: Tier,
    dismiss: () -> Unit,
    retry: () -> Unit,
    buy: (Product, String) -> Unit,
) {
    val access = LocalAccess.current
    val colors = MaterialTheme.colorScheme
    val type = MaterialTheme.typography
    DetailScreen("Your plan", dismiss) { insets ->
        Box(Modifier.fillMaxSize().padding(insets), contentAlignment = Alignment.TopCenter) {
            val scroll = key(access.owned) { rememberScrollState() }
            Column(
                Modifier.widthIn(max = 600.dp).fillMaxWidth().verticalScroll(scroll)
                    .padding(horizontal = 20.dp, vertical = 16.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(access.title, style = type.headlineSmall)
                    Text(access.benefits, style = type.bodyLarge, color = colors.onSurfaceVariant)
                    access.trialExtras?.let {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Icon(painterResource(R.drawable.ic_line_timer), null, Modifier.size(20.dp), tint = colors.primary)
                            Text(it, style = type.bodyMedium)
                        }
                    }
                }
                if (access.owned == Tier.PATRON) {
                    Text("Thank you for supporting AirTone!", style = type.titleMedium)
                } else {
                    val heading = when {
                        required == Tier.PRO && access.owned < required -> "Play on more speakers"
                        required > access.owned -> "Unlock this theme"
                        else -> "Lifetime upgrades"
                    }
                    Text(heading, Modifier.padding(top = 16.dp), style = type.titleMedium)
                    for (product in Product.entries.filter { it.from == access.owned && it.to >= required }) {
                        OfferCard(product, shop, buy)
                    }
                }
                if (shop.busy) Text("Checking Google Play…", style = type.bodyMedium)
                shop.message?.let { Text(it, style = type.bodyMedium, color = colors.onSurfaceVariant) }
                if (shop.retryable) TextButton(onClick = retry) { Text("Retry") }
            }
        }
    }
}

@Composable
private fun OfferCard(product: Product, shop: Shop, buy: (Product, String) -> Unit) {
    val colors = MaterialTheme.colorScheme
    val type = MaterialTheme.typography
    val description = when (product) {
        Product.PRO -> "Unlimited speakers and saved groups"
        Product.SUPPORTER -> "Pro plus 4 extra themes"
        Product.PATRON -> "Pro and all 12 themes"
        Product.PRO_SUPPORTER -> "Add 4 themes"
        Product.PRO_PATRON -> "Unlock all 12 themes"
        Product.SUPPORTER_PATRON -> if (LocalAccess.current.trialUntil != null) "Keep all 4 Patron themes" else "Unlock the last 4 themes"
    }
    Surface(shape = MaterialTheme.shapes.large, color = colors.surfaceContainerHigh) {
        Column(Modifier.fillMaxWidth().padding(20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            FlowRow(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                itemVerticalAlignment = Alignment.CenterVertically,
            ) {
                Text(product.to.label, Modifier.padding(end = 12.dp), style = type.titleLarge)
                shop.prices[product]?.let { price ->
                    Button(onClick = { buy(product, price) }, enabled = !shop.busy) { Text(price) }
                }
            }
            Text(description, style = type.bodyLarge, color = colors.onSurfaceVariant)
        }
    }
}
