package com.airtone.access

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.airtone.model.SessionState
import com.airtone.ui.settings.ThemeBrowser
import com.airtone.ui.theme.AirToneTheme
import com.airtone.ui.theme.AppTheme
import com.airtone.ui.theme.Appearance
import com.github.takahirom.roborazzi.captureRoboImage
import java.security.MessageDigest
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(AndroidJUnit4::class)
@Config(sdk = [36], qualifiers = "w412dp-h850dp-320dpi")
class UpgradeTest {
    @get:Rule val compose = createComposeRule()

    private class TestPlan(code: String) : Plan(
        ApplicationProvider.getApplicationContext(), MutableStateFlow(SessionState.Idle), "test_access",
        MessageDigest.getInstance("SHA-256").digest(code.toByteArray()).toHexString(),
    ) {
        fun restorePro() = purchases(setOf("airtone_pro"))
    }

    @Test fun `redeeming a code unlocks Patron offline until rotation without using the trial`() {
        val plan = TestPlan("SAMPLE1234")
        compose.setContent {
            CompositionLocalProvider(LocalAccess provides plan.access.collectAsState().value) {
                AirToneTheme {
                    UpgradeSheet(Shop(), Tier.FREE, {}, {}, redeem = plan::redeem) { _, _ -> error("Checkout") }
                }
            }
        }
        compose.onNodeWithText("Redeem code").performScrollTo().performClick()
        val field = compose.onNode(hasSetTextAction())
        field.performTextReplacement("invalid")
        compose.onNodeWithText("Redeem").performClick()
        compose.onNodeWithText("Invalid code. Check it and try again.").assertExists()
        assertEquals(Tier.FREE, plan.access.value.unlocked)
        field.performTextReplacement(" sample-1234 ")
        compose.onNodeWithText("Redeem").performClick()
        compose.onNodeWithText("Complimentary Patron").assertExists()
        compose.onNodeWithText("Patron trial").assertDoesNotExist()
        val reopened = TestPlan("SAMPLE1234").access.value
        assertTrue(reopened.canStartGroup)
        assertEquals(AppTheme.STUDIO, reopened.theme(AppTheme.STUDIO))
        val rotated = TestPlan("NEXTCODE")
        assertFalse(rotated.redeem("SAMPLE1234"))
        assertEquals(Access(Tier.FREE, trialAvailable = true), rotated.access.value)
        assertTrue(rotated.redeem("NEXTCODE"))
    }

    @Test fun `rotating a code keeps the paid tier and the original trial deadline`() {
        val plan = TestPlan("FIRST")
        plan.activateTrial()
        val deadline = requireNotNull(plan.access.value.trialUntil)
        assertTrue(plan.redeem("FIRST"))
        plan.restorePro()
        assertTrue(plan.access.value.complimentary)
        assertEquals(Access(Tier.PRO, trialUntil = deadline), TestPlan("SECOND").access.value)
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun `a Pro owner sees the local upgrade prices and can go straight to Patron`() {
        val catalog = Catalog(setOf("airtone_pro"))
        val prices = mapOf(Product.PRO_SUPPORTER to "€5.00", Product.PRO_PATRON to "€15.00")
        var checkout: String? = null
        compose.setContent {
            CompositionLocalProvider(LocalAccess provides Access(catalog.owned)) {
                AirToneTheme(dark = true) {
                    UpgradeSheet(Shop(prices), Tier.FREE, {}, {}, redeem = { false }) { offer, _ -> checkout = offer.id }
                }
            }
        }
        if (System.getProperty("roborazzi.test.record") == "true") {
            compose.onNode(isRoot() and hasAnyDescendant(hasText("+€5.00"))).captureRoboImage("build/renders/15-upgrades.png")
        }
        compose.onNodeWithText("+€5.00").assertExists()
        compose.onNodeWithText("+€15.00").performScrollTo().performClick()
        assertEquals("pro_to_patron", checkout)
    }

    @Test fun `buying during the trial distinguishes lifetime access from temporary extras`() {
        val plan = mutableStateOf(Access(Tier.FREE, trialUntil = 1_800_000_000_000L))
        compose.setContent {
            CompositionLocalProvider(LocalAccess provides plan.value) {
                AirToneTheme {
                    UpgradeSheet(Shop(mapOf(Product.PRO to "€4.99", Product.PRO_PATRON to "€15.00")),
                        Tier.FREE, {}, {}, redeem = { false }) { offer, _ -> plan.value = plan.value.copy(owned = offer.to) }
                }
            }
        }
        compose.onNodeWithText("€4.99").performScrollTo().performClick()
        compose.onNodeWithText("Thanks for buying Pro").assertExists()
        compose.onNodeWithText("8 extra themes").assertExists()
        compose.onNodeWithText("Active").assertExists()
        compose.onNodeWithText("Ends ", substring = true).assertExists()
        compose.onNodeWithText("+€15.00").performScrollTo().performClick()
        compose.onNodeWithText("Thank you, Patron").assertExists()
        compose.onNodeWithText("Patron trial").assertDoesNotExist()
    }

    @Test fun `retry reloads prices without starting a purchase and disappears on success`() {
        val shop = mutableStateOf(Shop(message = "Google Play unavailable", retryable = true))
        compose.setContent {
            CompositionLocalProvider(LocalAccess provides Access(Tier.FREE)) {
                AirToneTheme {
                    UpgradeSheet(shop.value, Tier.FREE, {}, redeem = { false }, retry = {
                        shop.value = Shop(mapOf(Product.PRO to "€4.99"))
                    }) { _, _ -> error("Retry started checkout") }
                }
            }
        }
        compose.onNodeWithText("Retry").performScrollTo().performClick()
        compose.onNodeWithText("€4.99").assertExists()
        compose.onNodeWithText("Retry").assertDoesNotExist()
    }

    @Test fun `previewing a locked theme offers the right upgrade without applying it`() {
        var required: Tier? = null
        compose.setContent {
            CompositionLocalProvider(LocalAccess provides Access(Tier.FREE), LocalUpgrade provides { required = it }) {
                AirToneTheme {
                    ThemeBrowser(AppTheme.DEFAULT, Appearance.DARK, emptyList(), {}, { error("Applied a locked theme") }, {})
                }
            }
        }
        compose.onNodeWithText("Ember").performClick()
        compose.onNodeWithText("Get by becoming a Supporter").performClick()
        assertEquals(Tier.SUPPORTER, required)
    }
}
