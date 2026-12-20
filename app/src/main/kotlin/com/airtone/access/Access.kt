package com.airtone.access

import androidx.compose.runtime.staticCompositionLocalOf
import com.airtone.ui.theme.AppTheme
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Locale

enum class Tier(val label: String) {
    FREE("Free"), PRO("Pro"), SUPPORTER("Supporter"), PATRON("Patron")
}

val AppTheme.tier: Tier
    get() = when (this) {
        AppTheme.FOREST_GLOW, AppTheme.PHONE, AppTheme.NORDIC, AppTheme.CARBON -> Tier.FREE
        AppTheme.PAPER_HIFI, AppTheme.SWISS_BLUE, AppTheme.EMBER, AppTheme.NEON -> Tier.SUPPORTER
        AppTheme.AURORA_GLASS, AppTheme.STUDIO, AppTheme.SAKURA, AppTheme.EVENT_HORIZON -> Tier.PATRON
    }

data class Access(
    val owned: Tier,
    val trialAvailable: Boolean = false,
    val trialUntil: Long? = null,
    val complimentary: Boolean = false,
) {
    val unlocked = if (complimentary || trialUntil != null) Tier.PATRON else owned
    val trialEnd: String? get() = trialUntil?.takeIf { !complimentary && owned != Tier.PATRON }?.let {
        DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM, FormatStyle.SHORT)
            .withLocale(Locale.getDefault()).withZone(ZoneId.systemDefault()).format(Instant.ofEpochMilli(it))
    }
    val canStartGroup get() = unlocked >= Tier.PRO
    fun theme(choice: AppTheme) = if (choice.tier <= unlocked) choice else AppTheme.DEFAULT
}

val LocalAccess = staticCompositionLocalOf { Access(Tier.PATRON) }
val LocalUpgrade = staticCompositionLocalOf<(Tier) -> Unit> { {} }
