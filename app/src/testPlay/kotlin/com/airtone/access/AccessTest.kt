package com.airtone.access

import com.airtone.ui.theme.AppTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Duration

class AccessTest {
    @Test fun `every checkout offers only the difference from the owned plan`() {
        fun offers(vararg products: String) = Catalog(products.toSet()).offers.map { it.id }.toSet()
        assertEquals(setOf("airtone_pro", "airtone_supporter", "airtone_patron"), offers())
        assertEquals(setOf("pro_to_supporter", "pro_to_patron"), offers("airtone_pro"))
        assertEquals(setOf("supporter_to_patron"), offers("airtone_supporter"))
        assertEquals(setOf("supporter_to_patron"), offers("pro_to_supporter", "airtone_pro"))
        assertTrue(offers("airtone_patron").isEmpty())
        assertTrue(offers("airtone_pro", "pro_to_patron").isEmpty())
    }

    @Test fun `restoring upgrades works in any order and a refund keeps only paid benefits`() {
        val receipts = setOf("supporter_to_patron", "pro_to_supporter", "airtone_pro")
        assertEquals(Tier.PATRON, Catalog(receipts).owned)
        assertEquals(Tier.SUPPORTER, Catalog(receipts - "supporter_to_patron").owned)
        assertEquals(Tier.PRO, Catalog(receipts - "pro_to_supporter").owned)
        assertEquals(Tier.FREE, Catalog(receipts - "airtone_pro").owned)
        assertEquals(listOf("airtone_pro"), Catalog(receipts - "airtone_pro").offers.map { it.id })
        assertEquals(listOf("pro_to_supporter"), Catalog(receipts - "pro_to_supporter").offers.map { it.id })
    }

    @Test fun `at seven days the selected theme and groups fall back to purchased access`() {
        val start = 1_800_000_000_000L
        val end = start + Duration.ofDays(7).toMillis()
        val free = Catalog(emptySet())
        assertFalse(free.access(null, start).canStartGroup)
        assertEquals(Tier.FREE, free.access(null, start).unlocked)
        val trial = free.access(start, end - 1)
        assertTrue(trial.canStartGroup)
        assertEquals(AppTheme.EVENT_HORIZON, trial.theme(AppTheme.EVENT_HORIZON))
        val expired = free.access(start, end)
        assertFalse(expired.canStartGroup)
        assertEquals(AppTheme.DEFAULT, expired.theme(AppTheme.EVENT_HORIZON))
        val pro = Catalog(setOf("airtone_pro")).access(start, end)
        assertTrue(pro.canStartGroup)
        assertEquals(AppTheme.DEFAULT, pro.theme(AppTheme.STUDIO))
        val supporter = Catalog(setOf("airtone_supporter")).access(start, end)
        assertEquals(AppTheme.NEON, supporter.theme(AppTheme.NEON))
        assertEquals(AppTheme.DEFAULT, supporter.theme(AppTheme.STUDIO))
        assertEquals(AppTheme.DEFAULT, supporter.theme(AppTheme.EVENT_HORIZON))
        assertEquals(AppTheme.CARBON, expired.theme(AppTheme.CARBON))
    }
}
