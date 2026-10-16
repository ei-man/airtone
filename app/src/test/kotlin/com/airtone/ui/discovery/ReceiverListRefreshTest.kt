package com.airtone.ui.discovery

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.TouchInjectionScope
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performTouchInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.airtone.model.Capabilities
import com.airtone.model.Receiver
import com.airtone.model.SessionState
import com.airtone.ui.capture.CaptureSourceControls
import com.airtone.ui.speakers.SpeakerControls
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/**
 * That the pull still reaches [DiscoveryViewModel.refresh] is worth asserting
 * because nothing else on the screen would change if it stopped: discovery
 * carries on by itself either way, and the gesture would just quietly do
 * nothing.
 */
@RunWith(AndroidJUnit4::class)
// 36 rather than the app's 37 for the reason ScreenRenderTest gives: Espresso,
// which the Compose rule idles on, still calls InputManager.getInstance().
@Config(sdk = [36])
class ReceiverListRefreshTest {

    @get:Rule
    val compose = createComposeRule()

    @Test
    fun `pulling the list down asks for a scan`() {
        var refreshes = 0
        show(DiscoveryUiState.Receivers(listOf(receiver))) { refreshes++ }

        compose.onNodeWithTag("receiver_list").pullDown()

        assertEquals(1, refreshes)
    }

    /** Nothing found yet is the state someone is most likely to pull in. */
    @Test
    fun `pulling an empty list down asks for a scan`() {
        var refreshes = 0
        show(DiscoveryUiState.Receivers(emptyList())) { refreshes++ }

        compose.onNodeWithTag("discovery_message").pullDown()

        assertEquals(1, refreshes)
    }

    /**
     * Below the last card, which is most of the screen when one speaker has
     * been found. The gesture reaches pull-to-refresh only through a scroll
     * container, so this fails the moment the list stops filling its box.
     */
    @Test
    fun `pulling the space under the last speaker asks for a scan`() {
        var refreshes = 0
        show(DiscoveryUiState.Receivers(listOf(receiver))) { refreshes++ }

        compose.onRoot().pullDown { Offset(centerX, height * 0.6f) }

        assertEquals(1, refreshes)
    }

    private fun show(state: DiscoveryUiState, onRefresh: () -> Unit) {
        compose.setContent {
            ReceiverListScreen(
                state = state,
                controls = controls,
                capture = capture,
                refreshing = false,
                onRefresh = onRefresh,
                onSettings = {},
                onShowStats = {},
            )
        }
    }

    /**
     * Stepped by hand rather than with `swipeDown`, whose default is one short
     * drag over the node's own height -- too little to cross the threshold on a
     * node the size of a line of text.
     */
    private fun SemanticsNodeInteraction.pullDown(
        from: TouchInjectionScope.() -> Offset = { topCenter + Offset(0f, 20f) },
    ) {
        performTouchInput {
            down(from())
            repeat(8) {
                advanceEventTime(16)
                moveBy(Offset(0f, 120f))
            }
            advanceEventTime(16)
            up()
        }
        compose.waitForIdle()
    }

    private val receiver = Receiver(
        id = "AABBCCDDEEFF@Kitchen",
        displayName = "Kitchen",
        host = "10.0.0.2",
        port = 7000,
        capabilities = Capabilities(),
        lastSeenAtMillis = 0L,
    )

    private val controls = SpeakerControls(
        session = SessionState.Idle,
        volumeLevels = emptyMap(),
        scaleVolume = true,
        showTechnicalDetails = false,
        onVolumeChange = { _, _ -> },
        onGroupVolumeChange = { _, _ -> },
        onScaleVolumeChange = {},
        onPlay = {},
        onAdd = {},
        onRemove = {},
        onStop = {},
        onEnterPassword = {},
        onProtocolChange = { _, _ -> },
        dlnaOffsets = emptyMap(),
        onOffsetChange = { _, _ -> },
    )

    private val capture = CaptureSourceControls(
        visible = false,
        asksConsent = true,
        selected = null,
        lastAppPackage = null,
        lastAppLabel = null,
        locked = false,
        onSelect = {},
        onChooseApp = {},
    )
}
