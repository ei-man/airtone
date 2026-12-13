package com.airtone.access

import androidx.compose.runtime.staticCompositionLocalOf
import com.airtone.ui.theme.AppTheme

enum class Tier(val label: String) {
    FREE("Free"), PRO("Pro"), SUPPORTER("Supporter"), PATRON("Patron")
}

val AppTheme.tier: Tier
    get() = when (this) {
        AppTheme.FOREST_GLOW, AppTheme.PHONE, AppTheme.NORDIC, AppTheme.CARBON -> Tier.FREE
        AppTheme.PAPER_HIFI, AppTheme.SWISS_BLUE, AppTheme.EMBER, AppTheme.STUDIO -> Tier.SUPPORTER
        AppTheme.AURORA_GLASS, AppTheme.NEON, AppTheme.SAKURA, AppTheme.EVENT_HORIZON -> Tier.PATRON
    }

data class Access(
    val owned: Tier,
    val trialAvailable: Boolean = false,
    val trialUntil: Long? = null,
) {
    val unlocked = if (trialUntil != null) Tier.PATRON else owned
    val canStartGroup get() = unlocked >= Tier.PRO || trialAvailable
    fun theme(choice: AppTheme) = if (choice.tier <= unlocked) choice else AppTheme.DEFAULT
}

val LocalAccess = staticCompositionLocalOf { Access(Tier.PATRON) }
val LocalUpgrade = staticCompositionLocalOf<(Tier) -> Unit> { {} }
