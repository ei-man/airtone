package com.airtone.access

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
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Favorite
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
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
    Tier.FREE -> "All features and 12 themes"
    Tier.PRO -> "8 extra themes"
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
            title = when {
                access.complimentary -> "Complimentary Patron"
                access.owned == Tier.FREE -> "Support AirTone"
                else -> "${access.owned.label} · Lifetime"
            },
            description = when {
                access.complimentary -> "All features and 12 themes"
                access.trialEnd != null -> "Patron trial ends ${access.trialEnd}"
                access.owned == Tier.FREE && access.trialAvailable -> "7-day trial · Patron benefits"
                access.owned == Tier.FREE -> "Pro and supporter themes"
                else -> "Thanks for supporting AirTone"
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
    activateTrial: () -> Unit = {},
    joinWithTrial: (() -> Unit)? = null,
    redeem: (String) -> Boolean,
    buy: (Product, String) -> Unit,
) {
    val access = LocalAccess.current
    val colors = MaterialTheme.colorScheme
    val type = MaterialTheme.typography
    val offers = Product.entries.filter { it.from == access.owned && it.to >= required }
    val pro = offers.firstOrNull { it.to == Tier.PRO }
    val gifts = offers.filter { it.to > Tier.PRO }
    var showGifts by rememberSaveable(required, access.owned) {
        mutableStateOf(required > access.owned || access.owned != Tier.SUPPORTER)
    }
    var enteringCode by remember { mutableStateOf(false) }
    // Keep the status bar outside the sheet so its moving top inset cannot change the measured height.
    AirToneSheet(onDismiss = dismiss, modifier = Modifier.statusBarsPadding()) { close ->
        if (enteringCode && !access.complimentary && access.owned != Tier.PATRON) {
            RedeemCode(redeem, cancel = { enteringCode = false })
            return@AirToneSheet
        }
        Welcome(access)
        if (access.complimentary) return@AirToneSheet
        PatronTrial(
            access = access,
            activateTrial = activateTrial,
            joinWithTrial = joinWithTrial?.let { join -> { close(join) } },
            dismiss = { close(dismiss) },
        )
        if (pro != null) {
            Surface(Modifier.padding(top = 16.dp), shape = MaterialTheme.shapes.large, color = colors.surfaceContainerLow) {
                OfferRow(pro, shop, buy)
            }
        }
        if (gifts.isNotEmpty() && !showGifts) {
            TextButton(onClick = { showGifts = true }, modifier = Modifier.align(Alignment.CenterHorizontally).padding(top = 12.dp)) {
                Text("View Patron upgrade")
            }
        }
        if (gifts.isNotEmpty() && showGifts) {
            val heading = if (required > Tier.PRO && required > access.owned) "Get this theme" else "Help me build AirTone"
            Text(heading, Modifier.padding(top = 24.dp).semantics { heading() }, style = type.titleMedium)
            Text(
                "I build AirTone on my own in my spare time.\nExtra themes as a thank-you",
                Modifier.padding(top = 3.dp, bottom = 12.dp), style = type.bodyMedium, color = colors.onSurfaceVariant,
            )
            Surface(shape = MaterialTheme.shapes.large, color = colors.surfaceContainerLow) {
                Column {
                    for ((index, product) in gifts.withIndex()) {
                        if (index > 0) HorizontalDivider(Modifier.padding(horizontal = 16.dp), color = colors.outlineVariant)
                        OfferRow(product, shop, buy)
                    }
                }
            }
            val terms = if (access.owned == Tier.FREE) "One-time purchases · Yours for life" else "One-time upgrade · Pay only the difference"
            Text(terms, Modifier.align(Alignment.CenterHorizontally).padding(top = 16.dp),
                style = type.bodyMedium, color = colors.onSurfaceVariant, textAlign = TextAlign.Center)
        }
        val notice = if (shop.busy) "Checking Google Play…" else shop.message
        if (notice != null) {
            Text(notice, Modifier.padding(top = 14.dp), style = type.bodyMedium, color = colors.onSurfaceVariant)
        }
        if (shop.retryable) TextButton(onClick = retry) { Text("Retry") }
        if (access.owned != Tier.PATRON) {
            TextButton(onClick = { enteringCode = true }, modifier = Modifier.align(Alignment.CenterHorizontally)) {
                Text("Redeem code")
            }
        }
    }
}

@Composable
private fun RedeemCode(redeem: (String) -> Boolean, cancel: () -> Unit) {
    var code by remember { mutableStateOf("") }
    var invalid by remember { mutableStateOf(false) }
    Text("Redeem code", style = MaterialTheme.typography.headlineSmall)
    OutlinedTextField(
        value = code,
        onValueChange = {
            code = it
            invalid = false
        },
        label = { Text("Complimentary access code") },
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii, autoCorrectEnabled = false),
        isError = invalid,
        supportingText = { if (invalid) Text("Invalid code. Check it and try again.") },
        modifier = Modifier.fillMaxWidth().padding(top = 16.dp),
    )
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
        TextButton(onClick = cancel) { Text("Cancel") }
        Button(enabled = code.isNotBlank(), onClick = { invalid = !redeem(code) }) { Text("Redeem") }
    }
}

@Composable
private fun Welcome(access: Access) {
    val colors = MaterialTheme.colorScheme
    val type = MaterialTheme.typography
    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
            val bars = listOf(8, 18, 12, 26, 36, 20, 10)
            for (height in bars) WaveBar(height)
            Icon(Icons.Rounded.Favorite, null, Modifier.size(44.dp), tint = colors.primary)
            for (height in bars.asReversed()) WaveBar(height)
        }
        if (access.complimentary) {
            Text("Complimentary Patron", Modifier.padding(top = 14.dp).semantics { heading() }, style = type.headlineSmall)
            Text("All features and 12 themes", style = type.bodyMedium, color = colors.onSurfaceVariant)
            return@Column
        }
        Text(access.owned.thanks, Modifier.padding(top = 14.dp).semantics { heading() }, style = type.headlineSmall, textAlign = TextAlign.Center)
        val summary = when (access.owned) {
            Tier.FREE -> null
            Tier.PRO -> "Pro for life · Multi-speaker streaming · Speaker groups"
            Tier.SUPPORTER -> "Supporter for life · Pro and 8 themes"
            Tier.PATRON -> "Patron for life · Pro and all 12 themes"
        }
        if (summary != null) {
            Text(summary, Modifier.padding(top = 6.dp), style = type.bodyMedium, color = colors.onSurfaceVariant, textAlign = TextAlign.Center)
        }
        if (access.owned >= Tier.SUPPORTER) {
            Column(Modifier.padding(top = 20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Swatches(Tier.SUPPORTER)
                if (access.owned == Tier.PATRON) Swatches(Tier.PATRON)
            }
        }
    }
}

@Composable
private fun WaveBar(height: Int) {
    Box(Modifier.size(4.dp, height.dp).background(MaterialTheme.colorScheme.primary.copy(alpha = 0.3f + height / 55f), CircleShape))
}

@Composable
private fun PatronTrial(access: Access, activateTrial: () -> Unit, joinWithTrial: (() -> Unit)?, dismiss: () -> Unit) {
    val benefit = access.trialBenefit ?: return
    val colors = MaterialTheme.colorScheme
    val type = MaterialTheme.typography
    val end = access.trialEnd
    val status = when {
        access.trialAvailable -> "Available"
        end != null -> "Active"
        else -> "Expired"
    }
    Surface(
        Modifier.fillMaxWidth().padding(top = 20.dp),
        shape = MaterialTheme.shapes.large,
        color = colors.primary.copy(alpha = 0.07f),
    ) {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Icon(painterResource(R.drawable.ic_line_timer), null, Modifier.size(20.dp), tint = colors.primary)
                Text("Patron trial", Modifier.weight(1f).semantics { heading() }, style = type.titleMedium)
                Text(status, style = type.labelLarge, color = if (access.unlocked == Tier.PATRON) colors.primary else colors.onSurfaceVariant)
            }
            if (access.trialAvailable || end != null) {
                Text(if (end == null) "$benefit · 7 days free" else benefit, Modifier.padding(top = 6.dp), style = type.bodyMedium)
                when {
                    end != null -> Text("Ends $end · No charge", style = type.bodyMedium, color = colors.onSurfaceVariant)
                    joinWithTrial != null -> {
                        Text("Starts when two speakers play together. No automatic charge.",
                            style = type.bodyMedium, color = colors.onSurfaceVariant)
                        Row(Modifier.fillMaxWidth().padding(top = 8.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                            TextButton(onClick = dismiss) { Text("Not now") }
                            Button(onClick = joinWithTrial) { Text("Activate trial") }
                        }
                    }
                    access.owned != Tier.FREE -> TextButton(onClick = activateTrial) { Text("Activate trial") }
                    else -> Text("Add a second speaker to activate", style = type.bodyMedium, color = colors.onSurfaceVariant)
                }
            }
        }
    }
}

@Composable
private fun OfferRow(product: Product, shop: Shop, buy: (Product, String) -> Unit) {
    val type = MaterialTheme.typography
    val description = when (product.to) {
        Tier.PRO -> "Multi-speaker streaming\nSpeaker groups"
        Tier.SUPPORTER -> "Includes Pro\n4 Supporter themes"
        Tier.PATRON -> "Includes Pro\n4 Supporter themes\n4 Patron themes"
        Tier.FREE -> error("Free is not a purchase")
    }
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(product.to.label, Modifier.weight(1f), style = type.titleMedium)
            shop.prices[product]?.let { price ->
                val label = if (product.from == Tier.FREE) price else "+$price"
                Button(onClick = { buy(product, price) }, enabled = !shop.busy) { Text(label) }
            }
        }
        Text(description, style = type.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (product.to > Tier.PRO) {
            Box(Modifier.padding(top = 8.dp)) { Swatches(product.to) }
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
                Modifier.weight(1f, fill = false).size(48.dp, 32.dp).clip(shape).drawBehind { look.backdrop.forEach { drawRect(it) } }
                    .border(1.dp, outline, shape).padding(4.dp)
                    .background(look.activeFill, RoundedCornerShape(4.dp)).padding(horizontal = 5.dp),
                contentAlignment = Alignment.Center,
            ) {
                Box(Modifier.fillMaxWidth().height(4.dp).background(look.active.primary, CircleShape))
            }
        }
    }
}
