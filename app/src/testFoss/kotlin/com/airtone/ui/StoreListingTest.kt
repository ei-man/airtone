package com.airtone.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.airtone.R
import com.airtone.ui.preview.ReceiverListSample
import com.airtone.ui.preview.SpeakerListCase
import com.airtone.ui.preview.SwitchPanelSample
import com.airtone.ui.theme.ThemeColor
import com.airtone.ui.theme.ThemeMode
import com.airtone.ui.theme.ThemeStyle
import com.github.takahirom.roborazzi.captureRoboImage
import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.ImageIO
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Draws the store listing's images into `fastlane/metadata/android/en-US/images`,
 * where F-Droid and IzzyOnDroid read them, and from where they go to Play by
 * hand. Skipped unless recording, like [ScreenRenderTest]:
 *
 * ```
 * ./gradlew :app:testFossDebugUnitTest --tests '*StoreListingTest' -Proborazzi.test.record=true
 * ```
 */
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
// A Pixel's width at 9:16, which every store takes: a phone's own taller
// screen is past the 2:1 that Play and IzzyOnDroid allow.
@Config(sdk = [36], qualifiers = "w411dp-h731dp-420dpi")
class StoreListingTest {

    @get:Rule
    val compose = createComposeRule()

    @Before
    fun onlyWhenRecording() = assumeTrue(System.getProperty("roborazzi.test.record") == "true")

    @Test
    fun idle() = screenshot("1", SpeakerListCase.IDLE)

    @Test
    fun playing() = screenshot("2", SpeakerListCase.PLAYING)

    @Test
    fun group() = screenshot("3", SpeakerListCase.GROUP)

    @Test
    fun panel() {
        compose.setContent { SwitchPanelSample(SpeakerListCase.GROUP, COLOUR, MODE, STYLE) }
        save(compose.onRoot(), "phoneScreenshots/4")
    }

    /** 1024 × 500, drawn at twice the size of its dp. */
    @Test
    fun featureGraphic() {
        compose.setContent {
            CompositionLocalProvider(LocalDensity provides Density(2f)) {
                Box(Modifier.size(512.dp, 250.dp).testTag("feature")) { FeatureGraphic(COLOUR.seed!!) }
            }
        }
        save(compose.onNodeWithTag("feature"), "featureGraphic")
    }

    private fun screenshot(name: String, case: SpeakerListCase) {
        compose.setContent { ReceiverListSample(case, COLOUR, MODE, STYLE) }
        save(compose.onRoot(), "phoneScreenshots/$name")
    }

    /** Rewritten without the alpha channel Roborazzi writes, which Play turns down. */
    private fun save(node: SemanticsNodeInteraction, name: String) {
        val file = File(IMAGES, "$name.png")
        node.captureRoboImage(file.path)
        val rgba = ImageIO.read(file)
        val rgb = BufferedImage(rgba.width, rgba.height, BufferedImage.TYPE_INT_RGB)
        rgb.createGraphics().apply { drawImage(rgba, 0, 0, null); dispose() }
        ImageIO.write(rgb, "png", file)
    }

    private companion object {
        val IMAGES = File("../fastlane/metadata/android/en-US/images")
        val COLOUR = ThemeColor.FOREST
        val MODE = ThemeMode.BLACK
        val STYLE = ThemeStyle.AIRTONE_BOLD
    }
}

@Composable
private fun FeatureGraphic(background: Color) {
    Row(
        modifier = Modifier.fillMaxSize().background(background).padding(horizontal = 48.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier.size(120.dp).clip(RoundedCornerShape(28.dp)).background(Color.White),
            contentAlignment = Alignment.Center,
        ) {
            // The adaptive icon's 108 dp canvas, of which 72 dp show.
            Image(
                painterResource(R.drawable.ic_launcher_foreground),
                contentDescription = null,
                modifier = Modifier.requiredSize(180.dp),
                colorFilter = ColorFilter.tint(background),
            )
        }
        Spacer(Modifier.width(36.dp))
        Column {
            Text("AirTone", color = Color.White, fontSize = 56.sp, fontWeight = FontWeight.Medium)
            Text(
                "Your phone's audio on AirPlay and DLNA speakers",
                color = Color.White.copy(alpha = 0.85f),
                fontSize = 20.sp,
                lineHeight = 26.sp,
            )
        }
    }
}
