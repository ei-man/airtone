package com.airtone.ui.discovery

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.TouchInjectionScope
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.airtone.model.AudioCodec
import com.airtone.model.Capabilities
import com.airtone.model.EncryptionType
import com.airtone.model.DlnaEndpoint
import com.airtone.model.Protocol
import com.airtone.model.Receiver
import com.airtone.model.ReceiverStatus
import com.airtone.model.SessionState
import com.airtone.ui.capture.CaptureSourceControls
import com.airtone.ui.speakers.SpeakerControls
import com.airtone.ui.speakers.SpeakerList
import com.airtone.ui.theme.AirToneTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The pull reaches [DiscoveryViewModel.refresh]; nothing visible would show if it stopped. */
@RunWith(AndroidJUnit4::class)
// 36 rather than the app's 37 for the reason ScreenRenderTest gives: Espresso,
// which the Compose rule idles on, still calls InputManager.getInstance().
@Config(sdk = [36])
class ReceiverListRefreshTest {

    @get:Rule
    val compose = createComposeRule()

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Config(qualifiers = "w320dp-h640dp-xhdpi")
    fun `speaker names stay readable on narrow screens with large text`() {
        compose.setContent {
            CompositionLocalProvider(LocalDensity provides Density(2f, 1.4f)) {
                AirToneTheme { SpeakerList(listOf(receiver), controlsFor(SessionState.Idle)) }
            }
        }
        val layouts = mutableListOf<TextLayoutResult>()
        compose.onNodeWithText("Kitchen", useUnmergedTree = true)
            .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        val name = layouts.single()
        check((0 until name.lineCount).none { name.isLineEllipsized(it) })
    }

    @Test
    fun `saving after reconnect applies the offset still shown in the sheet`() {
        val speaker = receiver.copy(
            dlna = DlnaEndpoint("uuid:kitchen", "http://kitchen/desc", "http://kitchen/av", null, null, null),
            preferredProtocol = Protocol.DLNA,
        )
        val stage = mutableStateOf<ReceiverStatus.Stage>(ReceiverStatus.Stage.Streaming)
        var heard = 0
        var saved = 0
        compose.setContent {
            val status = ReceiverStatus(speaker, stage.value)
            val session = SessionState.Active(listOf(status), 88_000, 44_100)
            AirToneTheme {
                SpeakerList(emptyList(), controlsFor(session, preview = { heard = it }, save = { saved = it }))
            }
        }
        compose.onNodeWithContentDescription("Settings for Kitchen").performClick()
        compose.onNodeWithText("Sync offset").performClick()
        compose.onNodeWithContentDescription("Sync offset in milliseconds")
            .performSemanticsAction(SemanticsActions.SetProgress) { it(100f) }
        compose.runOnIdle {
            assertEquals(100, heard)
            stage.value = ReceiverStatus.Stage.Reconnecting(1, null)
            heard = 0
        }
        compose.runOnIdle { stage.value = ReceiverStatus.Stage.Streaming }
        compose.onNodeWithText("Save").performClick()
        compose.runOnIdle {
            assertEquals(100, saved)
            assertEquals(saved, heard)
        }
    }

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
        capabilities = Capabilities(codecs = setOf(AudioCodec.ALAC), encryptionTypes = setOf(EncryptionType.NONE)),
    )

    private fun controlsFor(
        session: SessionState,
        preview: (Int) -> Unit = {},
        save: (Int) -> Unit = {},
    ) = SpeakerControls(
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
        onOffsetChange = { _, value -> save(value) },
        onOffsetPreview = { _, value -> preview(value) },
        onNicknameChange = { _, _ -> },
    )

    private val capture = CaptureSourceControls(
        visible = false,
        label = "",
        isApp = false,
        onOpen = {},
    )
}
