package com.airtone.ui.discovery

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.airtone.model.ReceiverStatus
import com.airtone.ui.speakers.SpeakerList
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
import com.airtone.ui.theme.AirToneTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/** The pull reaches [DiscoveryViewModel.refresh]; nothing visible would show if it stopped. */
@RunWith(AndroidJUnit4::class)
// 36 rather than the app's 37 for the reason ScreenRenderTest gives: Espresso,
// which the Compose rule idles on, still calls InputManager.getInstance().
@Config(sdk = [36])
class ReceiverListRefreshTest {

    @get:Rule
    val compose = createComposeRule()

    @Test
    fun `speaker settings close when that speaker leaves the group`() {
        val room = receiver.copy(id = "room", name = "Room")
        val playing = mutableStateOf(listOf(receiver, room))
        compose.setContent {
            val members = playing.value.map { ReceiverStatus(it, ReceiverStatus.Stage.Streaming) }
            AirToneTheme {
                SpeakerList(emptyList(), controlsFor(SessionState.Active(members, 88_000, 44_100)))
            }
        }
        compose.onNodeWithContentDescription("Settings for Kitchen").performClick()
        compose.onNodeWithText("Rename").assertExists()
        compose.runOnIdle { playing.value = listOf(room) }
        compose.onNodeWithText("Rename").assertDoesNotExist()
    }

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

    /** Below the last card: fails if the list stops filling its box. */
    @Test
    fun `pulling the space under the last speaker asks for a scan`() {
        var refreshes = 0
        show(DiscoveryUiState.Receivers(listOf(receiver))) { refreshes++ }

        compose.onRoot().pullDown { Offset(centerX, height * 0.6f) }

        assertEquals(1, refreshes)
    }

    private fun show(state: DiscoveryUiState, onRefresh: () -> Unit) {
        compose.setContent {
            AirToneTheme {
                ReceiverListScreen(
                    state = state,
                    controls = controlsFor(SessionState.Idle),
                    capture = capture,
                    refreshing = false,
                    onRefresh = onRefresh,
                    onSettings = {},
                    onShowStats = {},
                )
            }
        }
    }

    /** By hand: `swipeDown` drags only the node's height, too little on a small node. */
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
        name = "Kitchen",
        host = "10.0.0.2",
        port = 7000,
        capabilities = Capabilities(),
    )

    private fun controlsFor(session: SessionState) = SpeakerControls(
        session = session,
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
        onOffsetPreview = { _, _ -> },
        onNicknameChange = { _, _ -> },
    )

    private val capture = CaptureSourceControls(
        visible = false,
        label = "",
        isApp = false,
        onOpen = {},
    )
}
