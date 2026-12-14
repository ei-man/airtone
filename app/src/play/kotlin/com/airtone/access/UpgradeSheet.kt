package com.airtone.access

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Favorite
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.airtone.R
import com.airtone.ui.AirToneSheet
import com.airtone.ui.settings.ActionRow
import com.airtone.ui.settings.Group
import com.airtone.ui.theme.AppTheme
import com.airtone.ui.theme.LocalLook
import com.airtone.ui.theme.look

internal const val showThemeTiers = true

private val Tier.thanks get() = when (this) {
    Tier.FREE -> "Support AirTone"
    Tier.PRO -> "Thanks for buying Pro"
    Tier.SUPPORTER -> "Thanks for supporting AirTone"
    Tier.PATRON -> "Thank you, Patron"
}

private val Access.trialBenefit get() = when (owned) {
    Tier.FREE -> "Full access"
    Tier.PRO -> "8 thank-you themes"
    Tier.SUPPORTER -> "4 Patron themes"
    Tier.PATRON -> null
}

@Composable
fun UpgradeRow() {
    val access = LocalAccess.current
    val upgrade = LocalUpgrade.current
    Group("Support") {
        ActionRow(
            icon = R.drawable.ic_line_heart,
            title = access.owned.thanks,
            description = when {
                access.trialEnd != null -> "${access.trialBenefit} until ${access.trialEnd}"
                access.owned == Tier.FREE && access.trialAvailable -> "Pay once for every speaker · 7-day trial with a second speaker"
                access.owned == Tier.FREE -> "Pay once for every speaker · Thank-you themes"
                access.owned == Tier.PATRON -> "Every speaker · All 12 themes"
                else -> "Give a bit more for thank-you themes"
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
    val offers = Product.entries.filter { it.from == access.owned && it.to >= required }
    val pro = offers.firstOrNull { it.to == Tier.PRO }
    val gifts = offers - setOfNotNull(pro)
    AirToneSheet(onDismiss = dismiss) {
        Welcome(access, required)
        if (pro != null) ProOffer(pro, shop, buy, trialAvailable = access.trialAvailable)
        if (gifts.isNotEmpty()) {
            val heading = when {
                pro != null -> "Or give a bit more"
                access.owned == Tier.FREE -> "Give a bit more"
                else -> "Want to give a bit more?"
            }
            Text(heading, Modifier.padding(top = 24.dp).semantics { heading() }, style = type.titleMedium)
            Text(
                if (access.owned == Tier.FREE) "Everything in Pro, plus themes as a thank-you." else "Themes as a thank-you.",
                Modifier.padding(top = 2.dp, bottom = 10.dp), style = type.bodyMedium, color = colors.onSurfaceVariant,
            )
            Surface(shape = MaterialTheme.shapes.large, color = colors.surfaceContainerLow) {
                Column {
                    for ((index, product) in gifts.withIndex()) {
                        if (index > 0) HorizontalDivider(Modifier.padding(horizontal = 16.dp), color = colors.outlineVariant)
                        GiftRow(product, shop, buy)
                    }
                }
            }
            if (access.owned != Tier.FREE) {
                Text("You only pay the difference.", Modifier.padding(top = 10.dp, start = 4.dp),
                    style = type.bodyMedium, color = colors.onSurfaceVariant)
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
private fun Welcome(access: Access, required: Tier) {
    val colors = MaterialTheme.colorScheme
    val type = MaterialTheme.typography
    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
        Box(Modifier.size(52.dp).background(colors.primaryContainer, CircleShape), contentAlignment = Alignment.Center) {
            Icon(Icons.Rounded.Favorite, null, Modifier.size(28.dp), tint = colors.onPrimaryContainer)
        }
        val title = if (access.owned == Tier.FREE && required == Tier.PRO) "Play on more speakers" else access.owned.thanks
        Text(title, Modifier.padding(top = 14.dp).semantics { heading() }, style = type.headlineSmall, textAlign = TextAlign.Center)
        Text(
            when (access.owned) {
                Tier.FREE -> "AirTone is made by one person. No ads, no tracking, no subscription."
                Tier.PRO -> "Unlimited speakers and saved groups are yours to keep."
                Tier.SUPPORTER -> "Every speaker and 8 themes are yours to keep."
                Tier.PATRON -> "Every speaker and all 12 themes are yours. Your support keeps AirTone going."
            },
            Modifier.padding(top = 6.dp), style = type.bodyLarge, color = colors.onSurfaceVariant, textAlign = TextAlign.Center,
        )
        access.trialEnd?.let { end ->
            Row(Modifier.padding(top = 14.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(painterResource(R.drawable.ic_line_timer), null, Modifier.size(20.dp), tint = colors.primary)
                Text("${access.trialBenefit} until $end", style = type.bodyMedium)
            }
        }
    }
}

@Composable
private fun ProOffer(product: Product, shop: Shop, buy: (Product, String) -> Unit, trialAvailable: Boolean) {
    val colors = MaterialTheme.colorScheme
    val type = MaterialTheme.typography
    Surface(
        Modifier.padding(top = 22.dp),
        shape = MaterialTheme.shapes.large,
        color = colors.surfaceContainerLow,
        border = BorderStroke(1.dp, colors.primary),
    ) {
        Row(Modifier.fillMaxWidth().padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f).padding(end = 8.dp)) {
                Text("Pro", style = type.titleMedium)
                Text("Unlimited speakers · Saved groups", style = type.bodyMedium, color = colors.onSurfaceVariant)
                Text("Pay once, keep it", style = type.bodyMedium, color = colors.onSurfaceVariant)
            }
            shop.prices[product]?.let { price ->
                Button(onClick = { buy(product, price) }, enabled = !shop.busy) { Text(price) }
            }
        }
    }
    if (trialAvailable) {
        Text("Free for 7 days when you play on a second speaker. No charge.",
            Modifier.padding(top = 10.dp, start = 4.dp), style = type.bodyMedium, color = colors.onSurfaceVariant)
    }
}

@Composable
private fun GiftRow(product: Product, shop: Shop, buy: (Product, String) -> Unit) {
    val description = when (product) {
        Product.SUPPORTER, Product.PRO_SUPPORTER -> "4 thank-you themes"
        Product.PATRON, Product.PRO_PATRON -> "All 8 thank-you themes"
        Product.SUPPORTER_PATRON -> "4 more thank-you themes"
        Product.PRO -> error("Pro is offered on its own")
    }
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f).padding(end = 8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(product.to.label, style = MaterialTheme.typography.titleMedium)
            Text(description, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            for (tier in Tier.entries.filter { it > maxOf(product.from, Tier.PRO) && it <= product.to }) Swatches(tier)
        }
        shop.prices[product]?.let { price ->
            val label = if (product.from == Tier.FREE) price else "+$price"
            FilledTonalButton(onClick = { buy(product, price) }, enabled = !shop.busy) { Text(label) }
        }
    }
}

/** Each theme of [tier] as a small card in its own colours. */
@Composable
private fun Swatches(tier: Tier) {
    val dark = LocalLook.current.dark
    val outline = MaterialTheme.colorScheme.outlineVariant
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        for (theme in AppTheme.entries.filter { it.tier == tier }) {
            val look = theme.look(dark)
            val shape = RoundedCornerShape(7.dp)
            Box(
                Modifier.size(40.dp, 30.dp).clip(shape).drawBehind { look.backdrop.forEach { drawRect(it) } }
                    .border(1.dp, outline, shape).padding(4.dp)
                    .background(look.activeFill, RoundedCornerShape(4.dp)).padding(horizontal = 5.dp),
                contentAlignment = Alignment.Center,
            ) {
                Box(Modifier.fillMaxWidth().height(4.dp).background(look.active.primary, CircleShape))
            }
        }
    }
}
