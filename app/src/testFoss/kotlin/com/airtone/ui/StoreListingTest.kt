package com.airtone.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.wrapContentSize
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.airtone.ui.preview.ReceiverListSample
import com.airtone.ui.preview.SpeakerListCase
import com.airtone.ui.preview.SwitchPanelSample
import com.airtone.ui.settings.ThemeBrowser
import com.airtone.ui.theme.AirToneTheme
import com.airtone.ui.theme.AppTheme
import com.airtone.ui.theme.Appearance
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
 * hand. Skipped unless recording, like [ScreenRenderTest]. `tools/release.sh`
 * runs it, and the release workflow runs it again to check the images match:
 *
 * ```
 * ./gradlew :app:testFossDebugUnitTest --tests '*StoreListingTest' -Proborazzi.test.record=true --rerun
 * ```
 */
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
// Exact 9:16 at 3x avoids fractional pixels dropping the image below Play’s 1080 × 1920 target.
@Config(sdk = [36], qualifiers = "w450dp-h800dp-480dpi")
class StoreListingTest {

    @get:Rule
    val compose = createComposeRule()

    @Before
    fun onlyWhenRecording() = assumeTrue(System.getProperty("roborazzi.test.record") == "true")

    @Test
    fun group() = screenshot("1") { ReceiverListSample(SpeakerListCase.GROUP, THEME, savedGroup = true) }

    @Test
    fun savedGroup() = screenshot("2") { ReceiverListSample(SpeakerListCase.IDLE, THEME, savedGroup = true) }

    @Test
    fun playing() = screenshot("3") { ReceiverListSample(SpeakerListCase.PLAYING, AppTheme.AURORA_GLASS, dark = false) }

    @Test
    fun panel() = screenshot("4") { SwitchPanelSample(SpeakerListCase.GROUP, THEME) }

    @Test
    fun themes() = screenshot("5") {
        AirToneTheme(THEME, dark = true) {
            ThemeBrowser(THEME, Appearance.DARK, emptyList(), {}, {}, {})
        }
    }

    @Test
    // Fit the Save group action and all four speakers at the same 1350 × 2400 output size.
    @Config(qualifiers = "w540dp-h960dp-400dpi")
    fun eventHorizon() = screenshot("6") { ReceiverListSample(SpeakerListCase.GROUP, AppTheme.EVENT_HORIZON) }

    /** 1024 × 500, drawn at twice the size of its dp. */
    @Test
    fun featureGraphic() {
        compose.setContent {
            CompositionLocalProvider(LocalDensity provides Density(2f)) {
                Box(Modifier.size(512.dp, 250.dp).testTag("feature")) { FeatureGraphic() }
            }
        }
        save(compose.onNodeWithTag("feature"), "featureGraphic")
    }

    private fun screenshot(name: String, screen: @Composable () -> Unit) {
        compose.setContent(screen)
        save(compose.onRoot(), "phoneScreenshots/$name")
    }

    /**
     * Without the alpha channel Roborazzi writes, which Play turns down. Matching
     * pixels leave the file alone: PNG bytes can differ between machines, and the
     * release workflow asks git whether anything changed.
     */
    private fun save(node: SemanticsNodeInteraction, name: String) {
        val file = File(IMAGES, "$name.png")
        val drawn = File.createTempFile("store-listing", ".png")
        node.captureRoboImage(drawn.path)
        val rgba = ImageIO.read(drawn)
        drawn.delete()
        if (name.startsWith("phoneScreenshots/")) {
            check(rgba.width >= 1080 && rgba.height >= 1920 && rgba.width * 16 == rgba.height * 9) {
                "$name rendered at ${rgba.width} × ${rgba.height}. Expected a 9:16 portrait at least 1080 × 1920."
            }
        }
        val rgb = BufferedImage(rgba.width, rgba.height, BufferedImage.TYPE_INT_RGB)
        rgb.createGraphics().apply { drawImage(rgba, 0, 0, null); dispose() }
        if (!file.exists() || !rgb.samePixelsAs(ImageIO.read(file))) ImageIO.write(rgb, "png", file)
    }

    private fun BufferedImage.samePixelsAs(other: BufferedImage): Boolean =
        width == other.width && height == other.height &&
            getRGB(0, 0, width, height, null, 0, width)
                .contentEquals(other.getRGB(0, 0, width, height, null, 0, width))

    private companion object {
        val IMAGES = File("../fastlane/metadata/android/en-US/images")
        val THEME = AppTheme.FOREST_GLOW
    }
}

/** The name beside the speaker list, playing to a group, on a tilted phone. */
@Composable
private fun FeatureGraphic() {
    Box(
        Modifier
            .fillMaxSize()
            .background(
                Brush.radialGradient(
                    0f to Color(0xFF0F4A26),
                    0.4f to Color(0xFF05170C),
                    1f to Color.Black,
                    center = Offset(740f, 300f),
                    radius = 760f,
                ),
            ),
    ) {
        Column(Modifier.align(Alignment.CenterStart).padding(start = 36.dp, bottom = 20.dp)) {
            Text(
                "AirTone",
                color = Color(0xFFEEF5F0),
                fontSize = 38.sp,
                fontWeight = FontWeight.Bold,
                letterSpacing = (-0.75).sp,
            )
            Text(
                "Your phone's audio on AirPlay\nand DLNA speakers, in sync.",
                color = Color(0xFFA9B8AE),
                fontSize = 12.5.sp,
                lineHeight = 17.sp,
            )
        }
        Phone(Modifier.offset(x = 320.dp, y = 35.dp).rotate(8f))
    }
}

/** A phone's width of the list, shrunk into a frame with a green glow. */
@Composable
private fun Phone(modifier: Modifier) {
    val frame = RoundedCornerShape(22.dp)
    val screen = PHONE_WIDTH - 10.dp
    val scale = screen / 411.dp
    Box(
        modifier
            .size(PHONE_WIDTH, PHONE_WIDTH * 1.87f)
            .drawBehind {
                for (ring in 1..12) {
                    val grow = ring * 3.dp.toPx()
                    drawRoundRect(
                        color = Color(0xFF22D464).copy(alpha = 0.05f * (1 - ring / 13f)),
                        topLeft = Offset(-grow, -grow),
                        size = Size(size.width + 2 * grow, size.height + 2 * grow),
                        cornerRadius = CornerRadius(22.dp.toPx() + grow),
                    )
                }
            }
            .clip(frame)
            .background(Color(0xFF111111))
            .border(1.dp, Color(0xFF2A2F2B), frame)
            .padding(5.dp)
            .clip(RoundedCornerShape(18.dp)),
    ) {
        Box(
            Modifier
                .wrapContentSize(Alignment.TopStart, unbounded = true)
                .requiredSize(411.dp, (PHONE_WIDTH * 1.87f - 10.dp) / scale)
                .graphicsLayer {
                    scaleX = scale
                    scaleY = scale
                    transformOrigin = TransformOrigin(0f, 0f)
                },
        ) { ReceiverListSample(SpeakerListCase.GROUP, AppTheme.FOREST_GLOW, savedGroup = true) }
    }
}

private val PHONE_WIDTH = 150.dp
