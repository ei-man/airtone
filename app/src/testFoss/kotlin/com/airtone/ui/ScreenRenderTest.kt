package com.airtone.ui

import androidx.compose.runtime.Composable
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onRoot
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.airtone.ui.preview.ReceiverListSample
import com.airtone.ui.theme.AppTheme
import com.airtone.ui.preview.SpeakerListCase
import com.airtone.ui.preview.SpeakerSheetSample
import com.airtone.ui.preview.SwitchPanelSample
import com.github.takahirom.roborazzi.RobolectricDeviceQualifiers
import com.github.takahirom.roborazzi.captureRoboImage
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Draws the screens to PNGs on the JVM. **Asserts nothing:** it is the preview
 * pane's loop without the IDE, from the same `ScreenSamples`.
 *
 * ```
 * ./gradlew :app:recordRoborazziFossDebug     # writes into app/build/renders
 * ```
 *
 * No system bars, insets or animation, so take one last look on the device.
 */
@RunWith(AndroidJUnit4::class)
// Robolectric's own renderer rather than the no-op canvas: without NATIVE every
// pixel comes out blank.
@GraphicsMode(GraphicsMode.Mode.NATIVE)
// 36 rather than the app's own 37, which Robolectric can run but Espresso
// cannot: the Compose test rule waits on Espresso's idling, and Espresso still
// reaches for `InputManager.getInstance()`, which API 37 removed. Nothing on
// these screens is version-dependent, so the older platform costs nothing.
@Config(sdk = [36], qualifiers = RobolectricDeviceQualifiers.Pixel7Pro)
class ScreenRenderTest {

    @Before
    fun onlyWhenRecording() = assumeTrue(System.getProperty("roborazzi.test.record") == "true")

    @get:Rule
    val compose = createComposeRule()

    @Test
    fun idle() = render("01-idle", SpeakerListCase.IDLE)

    @Test
    fun eclipse() {
        setScreen { ReceiverListSample(SpeakerListCase.GROUP, AppTheme.EVENT_HORIZON) }
        capture("14-eclipse")
    }

    @Test
    fun playing() = render("02-playing", SpeakerListCase.PLAYING)

    @Test
    fun group() = render("03-group", SpeakerListCase.GROUP)

    @Test
    fun technical() = render("04-technical", SpeakerListCase.TECHNICAL)

    @Test
    fun trouble() = render("05-trouble", SpeakerListCase.TROUBLE)

    /**
     * Nothing found yet, then for long enough that the message changes. The
     * clock is driven by hand, as the spinner never stops animating.
     */
    @Test
    fun searching() {
        compose.mainClock.autoAdvance = false
        setScreen { ReceiverListSample(SpeakerListCase.EMPTY) }
        compose.mainClock.advanceTimeBy(400)
        capture("06-searching")

        // Past SEARCH_PATIENCE_SECONDS, where the spinner stops and the message
        // turns into something to act on.
        compose.mainClock.advanceTimeBy(21_000)
        capture("07-nothing-found")
    }

    @Test
    fun panelIdle() = renderPanel("08-panel-idle", SpeakerListCase.IDLE)

    @Test
    fun panelGroup() = renderPanel("09-panel-group", SpeakerListCase.GROUP)

    @Test
    fun panelTrouble() = renderPanel("10-panel-trouble", SpeakerListCase.TROUBLE)

    @Test
    fun failed() = render("11-failed", SpeakerListCase.FAILED)

    @Test
    fun panelFailed() = renderPanel("12-panel-failed", SpeakerListCase.FAILED)

    @Test
    fun speakerSheet() {
        setScreen { SpeakerSheetSample() }
        capture("13-speaker-sheet")
    }

    private fun render(name: String, case: SpeakerListCase) {
        setScreen { ReceiverListSample(case) }
        capture(name)
    }

    private fun renderPanel(name: String, case: SpeakerListCase) {
        setScreen { SwitchPanelSample(case) }
        capture(name)
    }

    private fun setScreen(content: @Composable () -> Unit) = compose.setContent(content)

    private fun capture(name: String) {
        compose.onRoot().captureRoboImage("build/renders/$name.png")
    }
}
