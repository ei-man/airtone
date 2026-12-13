package com.airtone.access

import java.time.Duration

/** Each step is a separate lifetime purchase. An upgrade requires its base even after a restore. */
internal enum class Product(val id: String, val from: Tier, val to: Tier) {
    PRO("airtone_pro", Tier.FREE, Tier.PRO),
    SUPPORTER("airtone_supporter", Tier.FREE, Tier.SUPPORTER),
    PATRON("airtone_patron", Tier.FREE, Tier.PATRON),
    PRO_SUPPORTER("pro_to_supporter", Tier.PRO, Tier.SUPPORTER),
    PRO_PATRON("pro_to_patron", Tier.PRO, Tier.PATRON),
    SUPPORTER_PATRON("supporter_to_patron", Tier.SUPPORTER, Tier.PATRON),
}

internal class Catalog(ids: Set<String>) {
    private val paid = Product.entries.filter { it.id in ids }

    // Follow every valid chain, independent of the order returned by Play.
    private val unlocked = Tier.entries.fold(setOf(Tier.FREE)) { tiers, tier ->
        if (paid.any { it.to == tier && it.from in tiers }) tiers + tier else tiers
    }
    val owned = unlocked.max()
    // If a base purchase was refunded, only offer the missing step, never a second full bundle.
    val missingBase = paid.filter { it.from !in unlocked }.minOfOrNull { it.from }
    val offers = Product.entries.filter { it.from == owned && (missingBase == null || it.to == missingBase) }
}

internal fun Catalog.access(start: Long?, now: Long): Access {
    val end = start?.plus(Duration.ofDays(7).toMillis())
    return Access(owned, trialAvailable = start == null, trialUntil = end?.takeIf { now < it })
}
