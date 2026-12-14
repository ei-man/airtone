package com.airtone.access

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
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
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import com.airtone.R
import com.airtone.ui.settings.ActionRow
import com.airtone.ui.settings.Group
import com.airtone.ui.theme.AppTheme
import com.airtone.ui.theme.LocalLook
import com.airtone.ui.theme.look

internal const val showThemeTiers = true

private val Access.title get() = if (owned == Tier.FREE) "AirTone Free" else "AirTone ${owned.label} · Lifetime"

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
        Tier.SUPPORTER -> "Trial · 4 Patron themes until $end"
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
    Surface(shape = MaterialTheme.shapes.extraLarge, color = colors.surfaceContainer) {
        Column(Modifier.fillMaxWidth()) {
            key(access.owned) {
                Column(
                    Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    PlanHeader(access)
                    shop.message?.let {
                        Row(
                            Modifier.padding(horizontal = 20.dp),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(painterResource(R.drawable.ic_line_info), null, Modifier.size(16.dp))
                            Text(it, style = type.labelLarge)
                        }
                    }
                    if (access.owned != Tier.PATRON) {
                        val note = when {
                            required == Tier.PRO && access.owned < required -> "Play on more speakers with a one-time upgrade."
                            required > access.owned -> "Unlock this theme with ${required.label}."
                            access.owned == Tier.FREE -> "One-time purchases. No subscriptions."
                            else -> "Pay only the difference from ${access.owned.label}."
                        }
                        Text(note, Modifier.padding(horizontal = 20.dp), style = type.bodyMedium, color = colors.onSurfaceVariant)
                    }
                    if (shop.busy) Text("Checking Google Play…", Modifier.padding(horizontal = 20.dp), style = type.bodyMedium)
                    for (product in Product.entries.filter { it.from == access.owned && it.to >= required }) {
                        OfferCard(product, shop, buy)
                    }
                }
            }
            Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp), horizontalArrangement = Arrangement.End) {
                if (shop.retryable) TextButton(onClick = retry) { Text("Retry") }
                TextButton(onClick = dismiss) { Text("Close") }
            }
        }
    }
}

@Composable
private fun PlanHeader(access: Access) {
    val colors = MaterialTheme.colorScheme
    val type = MaterialTheme.typography
    val tint = Brush.linearGradient(listOf(colors.primary.copy(alpha = 0.15f), colors.surfaceContainer))
    Column(
        Modifier.fillMaxWidth().background(tint).padding(start = 20.dp, end = 20.dp, top = 20.dp, bottom = 6.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Icon(painterResource(R.drawable.ic_line_wave), null, tint = colors.primary)
            Text(access.title, style = type.titleLarge)
        }
        Text(access.benefits, style = type.bodyMedium)
        access.trialExtras?.let {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Icon(painterResource(R.drawable.ic_line_timer), null, Modifier.size(18.dp), tint = colors.primary)
                Text(it, style = type.labelLarge)
            }
        }
        if (access.owned == Tier.PATRON) {
            Text("Thank you for supporting AirTone!", style = type.titleMedium)
        }
    }
}

@Composable
private fun OfferCard(product: Product, shop: Shop, buy: (Product, String) -> Unit) {
    val tier = product.to
    val price = shop.prices[product]
    val colors = MaterialTheme.colorScheme
    val type = MaterialTheme.typography
    val themes = AppTheme.entries.filter { it.tier == tier }
    Surface(
        modifier = Modifier.padding(horizontal = 12.dp),
        shape = MaterialTheme.shapes.large,
        color = colors.surfaceContainerHigh,
    ) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(tier.label, Modifier.weight(1f), style = type.titleLarge)
                if (price != null) Button(onClick = { buy(product, price) }, enabled = !shop.busy) { Text(price) }
            }
            val description = when (product) {
                Product.PRO -> "Play on unlimited speakers and save your favourite groups."
                Product.SUPPORTER -> "Support AirTone and get Pro plus 4 extra themes."
                Product.PATRON -> "Give extra support and get Pro with all 12 themes."
                Product.PRO_SUPPORTER -> "Support development and unlock 4 extra themes."
                Product.PRO_PATRON -> "Give extra support and unlock all 12 themes."
                Product.SUPPORTER_PATRON -> "Give extra support and unlock the last 4 themes."
            }
            Text(description, style = type.bodyMedium)
            if (themes.isNotEmpty()) {
                Row(Modifier.padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Row(horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                        for (theme in themes) {
                            val look = theme.look(LocalLook.current.dark)
                            Box(Modifier.size(11.dp).background(look.scheme.primary, CircleShape))
                        }
                    }
                    Text(themes.joinToString { it.label }, Modifier.padding(start = 8.dp),
                        style = type.bodySmall, color = colors.onSurfaceVariant)
                }
            }
        }
    }
}
