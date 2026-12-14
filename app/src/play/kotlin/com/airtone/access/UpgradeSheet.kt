package com.airtone.access

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.airtone.R
import com.airtone.ui.AirToneSheet
import com.airtone.ui.settings.ActionRow
import com.airtone.ui.settings.Group

internal const val showThemeTiers = true

private val Tier.benefits get() = when (this) {
    Tier.FREE -> listOf("1 speaker", "4 themes")
    Tier.PRO -> listOf("Unlimited speakers", "Saved groups", "4 themes")
    Tier.SUPPORTER -> listOf("Unlimited speakers", "Saved groups", "8 themes")
    Tier.PATRON -> listOf("Unlimited speakers", "Saved groups", "All 12 themes")
}

private val Access.trialBenefit get() = when (owned) {
    Tier.FREE -> "Full access"
    Tier.PRO -> "8 extra themes"
    Tier.SUPPORTER -> "4 Patron themes"
    Tier.PATRON -> null
}

@Composable
fun UpgradeRow() {
    val access = LocalAccess.current
    val upgrade = LocalUpgrade.current
    Group("Your plan") {
        ActionRow(
            icon = R.drawable.ic_line_wave,
            title = if (access.owned == Tier.FREE) "AirTone Free" else "${access.owned.label} · Lifetime",
            description = when {
                access.trialEnd != null -> "${access.trialBenefit} until ${access.trialEnd}"
                access.trialAvailable && access.owned == Tier.FREE -> "7-day trial · Starts with your second speaker"
                else -> access.owned.benefits.joinToString(" · ")
            },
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
internal fun UpgradeSheet(
    shop: Shop,
    required: Tier,
    dismiss: () -> Unit,
    retry: () -> Unit,
    buy: (Product, String) -> Unit,
) {
    val access = LocalAccess.current
    val colors = MaterialTheme.colorScheme
    val type = MaterialTheme.typography
    AirToneSheet(onDismiss = dismiss) {
        PlanSummary(access)
        if (access.owned == Tier.PATRON) {
            Text("Thanks for supporting AirTone!", Modifier.padding(top = 20.dp), style = type.titleMedium)
        } else {
            val heading = when {
                required == Tier.PRO && access.owned < required -> "More speakers"
                required > access.owned -> "Unlock this theme"
                else -> "Lifetime upgrades"
            }
            Text(heading, Modifier.padding(top = 24.dp, bottom = 10.dp).semantics { heading() }, style = type.titleMedium)
            Surface(shape = MaterialTheme.shapes.large, color = colors.surfaceContainerLow) {
                Column {
                    val offers = Product.entries.filter { it.from == access.owned && it.to >= required }
                    for ((index, product) in offers.withIndex()) {
                        if (index > 0) HorizontalDivider(Modifier.padding(horizontal = 16.dp), color = colors.outlineVariant)
                        OfferRow(product, shop, buy)
                    }
                }
            }
        }
        val notice = if (shop.busy) "Checking Google Play…" else shop.message
        if (notice != null) {
            Text(notice, Modifier.padding(top = 14.dp), style = type.bodyMedium, color = colors.onSurfaceVariant)
        }
        if (shop.retryable) TextButton(onClick = retry) { Text("Retry") }
    }
}

@Composable
private fun PlanSummary(access: Access) {
    val colors = MaterialTheme.colorScheme
    val type = MaterialTheme.typography
    FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp), itemVerticalAlignment = Alignment.CenterVertically) {
        Text(access.owned.label, Modifier.semantics { heading() }, style = type.headlineMedium)
        if (access.owned != Tier.FREE) {
            Surface(shape = CircleShape, color = colors.primaryContainer, contentColor = colors.onPrimaryContainer) {
                Text("Lifetime", Modifier.padding(horizontal = 12.dp, vertical = 5.dp), style = type.labelLarge)
            }
        }
    }
    FlowRow(
        Modifier.padding(top = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(16.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        for (benefit in access.owned.benefits) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                Icon(painterResource(R.drawable.ic_line_check), null, Modifier.size(16.dp), tint = colors.primary)
                Text(benefit, style = type.bodyMedium)
            }
        }
    }
    val end = access.trialEnd
    if (end != null || (access.trialAvailable && access.owned == Tier.FREE)) {
        Row(Modifier.padding(top = 20.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Icon(painterResource(R.drawable.ic_line_timer), null, Modifier.size(22.dp), tint = colors.primary)
            Column {
                Text(if (end == null) "7-day trial · All features" else "Trial · ${access.trialBenefit}", style = type.titleSmall)
                Text(if (end == null) "Starts with your second speaker · No charge" else "Until $end",
                    style = type.bodyMedium, color = colors.onSurfaceVariant)
            }
        }
    }
}

@Composable
private fun OfferRow(product: Product, shop: Shop, buy: (Product, String) -> Unit) {
    val description = when (product) {
        Product.PRO -> "Unlimited speakers · Saved groups"
        Product.SUPPORTER -> "Pro + 4 extra themes"
        Product.PATRON -> "Pro + all 12 themes"
        Product.PRO_SUPPORTER -> "4 extra themes"
        Product.PRO_PATRON -> "All 12 themes"
        Product.SUPPORTER_PATRON -> "4 more themes · 12 total"
    }
    FlowRow(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalArrangement = Arrangement.spacedBy(8.dp),
        itemVerticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.padding(end = 8.dp)) {
            Text(product.to.label, style = MaterialTheme.typography.titleMedium)
            Text(description, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        shop.prices[product]?.let { price ->
            Button(onClick = { buy(product, price) }, enabled = !shop.busy) { Text(price) }
        }
    }
}
