package com.airtone.ui.preview

import android.content.res.Configuration
import androidx.compose.runtime.Composable
import androidx.compose.ui.tooling.preview.Preview
import com.airtone.model.AudioCodec
import com.airtone.model.Capabilities
import com.airtone.model.EncryptionType
import com.airtone.model.Receiver
import com.airtone.model.ReceiverStatus
import com.airtone.model.SessionState
import com.airtone.ui.discovery.DiscoveryUiState
import com.airtone.ui.discovery.ReceiverListScreen
import com.airtone.ui.theme.AirToneTheme
import com.airtone.ui.theme.ThemeColor

/**
 * The main screen in each of the states worth looking at, with fixtures instead
 * of a network.
 *
 * Two things read this, and that is the point of it being here rather than in
 * either of them:
 *
 * - **Android Studio's preview pane**, off the `@Preview` functions at the
 *   bottom. Nothing is built, installed or launched, and Live Edit re-renders
 *   as the code is typed — the fastest loop there is for anyone with the IDE
 *   open.
 * - **`ScreenRenderTest`**, which draws these same composables to PNGs on the
 *   JVM for anyone who cannot see that pane.
 *
 * One set of fixtures for both, so a state that has been looked at in the IDE is
 * the state that comes out of the render, and neither drifts into describing a
 * screen the other does not have.
 *
 * Half of these are states a real network will not produce on demand: a speaker
 * that refuses because something else is already streaming to it, one
 * advertising a rate the running group cannot take, one that wants a password.
 * They are two lines of fixture here and an afternoon of setup on real hardware,
 * which is why they used to go unlooked-at.
 *
 * **Debug source set**, so none of it reaches a release build. It costs the
 * debug APK a few kilobytes and buys the whole loop.
 */
enum class ReceiverListCase {
    /** Nothing playing: the list as a first-time user meets it. */
    IDLE,

    /** One speaker playing. */
    PLAYING,

    /** Two speakers playing, which is what the `+` on a row leads to. */
    GROUP,

    /** The same, with the diagnostic surfaces switched on in settings. */
    TECHNICAL,

    /**
     * Every unhappy row at once: one reconnecting, one that failed out of the
     * group, one that cannot join at this rate, one that wants a password and
     * one that offers nothing lossless.
     */
    TROUBLE,

    /** Discovery running with nothing found yet. */
    EMPTY,
}

/**
 * Draws [case], themed as the phone it is developed on is: dark, and taking its
 * colours from the wallpaper. Both are one argument each — change them here to
 * look at the light scheme or one of the fixed palettes.
 */
@Composable
fun ReceiverListSample(case: ReceiverListCase) {
    AirToneTheme(themeColor = ThemeColor.MATCH_WALLPAPER, darkTheme = true) {
        ReceiverListScreen(
            state = when (case) {
                ReceiverListCase.EMPTY -> DiscoveryUiState.Receivers(emptyList())
                ReceiverListCase.TROUBLE -> DiscoveryUiState.Receivers(EVERYTHING + TROUBLE)
                else -> DiscoveryUiState.Receivers(EVERYTHING)
            },
            sessionState = when (case) {
                ReceiverListCase.IDLE, ReceiverListCase.EMPTY -> SessionState.Idle
                ReceiverListCase.PLAYING -> active(streaming(KITCHEN))
                ReceiverListCase.GROUP, ReceiverListCase.TECHNICAL ->
                    active(streaming(KITCHEN), streaming(GYM))

                ReceiverListCase.TROUBLE -> active(
                    streaming(KITCHEN),
                    ReceiverStatus(
                        receiver = GYM,
                        stage = ReceiverStatus.Stage.Reconnecting(attempt = 2),
                        codec = AudioCodec.ALAC,
                    ),
                    ReceiverStatus(
                        receiver = LIVING_ROOM,
                        stage = ReceiverStatus.Stage.Failed(
                            message = "Already playing to another device",
                            isBusy = true,
                        ),
                        codec = null,
                    ),
                )
            },
            // Living Room is deliberately absent: a speaker nobody has ever
            // connected to has no level to show, and that is a state the row
            // has to draw.
            volumeLevels = mapOf(KITCHEN.id to 34, GYM.id to 21, STUDY_MAC.id to 72),
            showTechnicalDetails = case == ReceiverListCase.TECHNICAL,
            // Nothing here does anything. These samples are for looking at.
            onVolumeChange = { _, _ -> },
            onGroupVolumeChange = { _, _ -> },
            scaleVolume = true,
            onScaleVolumeChange = {},
            onReceiverClick = {},
            onPlay = {},
            onAdd = {},
            onRemove = {},
            onStop = {},
            onEnterPassword = {},
            onSettings = {},
            onShowStats = {},
        )
    }
}

private fun receiver(
    name: String,
    model: String? = null,
    sampleRate: Int = 44100,
    codecs: Set<AudioCodec> = setOf(AudioCodec.ALAC, AudioCodec.PCM),
    requiresPassword: Boolean = false,
) = Receiver(
    // The real id is `<MAC>@<name>`, worth keeping honest since the list is
    // keyed on it and displayName is derived from it.
    id = "%012X@%s".format(name.hashCode().toLong() and 0xFFFFFFFFL, name),
    displayName = name,
    host = "192.168.2.%d".format(20 + name.length),
    port = 7000,
    capabilities = Capabilities(
        codecs = codecs,
        encryptionTypes = setOf(EncryptionType.NONE),
        sampleRate = sampleRate,
        requiresPassword = requiresPassword,
        model = model,
    ),
    lastSeenAtMillis = 0L,
)

private fun streaming(receiver: Receiver) =
    ReceiverStatus(receiver, ReceiverStatus.Stage.Streaming, AudioCodec.ALAC)

private fun active(vararg statuses: ReceiverStatus) = SessionState.Active(
    receivers = statuses.toList(),
    bufferFrames = 88000,
    sampleRate = 44100,
)

private val GYM = receiver("Gym", model = "One")
private val KITCHEN = receiver("Kitchen", model = "One")
private val LIVING_ROOM = receiver("Living Room", model = "AVR-X3800H")
private val STUDY_MAC = receiver("Study Mac", model = "MacBookPro18,3")

/** What a working network shows, in the order discovery sorts them. */
private val EVERYTHING = listOf(GYM, KITCHEN, LIVING_ROOM, STUDY_MAC)

private val TROUBLE = listOf(
    // A television at 48 kHz: perfectly playable alone, and unable to join a
    // group already running at 44.1.
    receiver("Bedroom TV", model = "AppleTV5,3", sampleRate = 48000),
    receiver("Office", requiresPassword = true),
    receiver("Old Airport", codecs = setOf(AudioCodec.AAC)),
)

private const val PHONE = "spec:width=411dp,height=914dp,dpi=420"

@Preview(name = "Idle", device = PHONE, uiMode = Configuration.UI_MODE_NIGHT_YES)
@Composable
private fun IdlePreview() = ReceiverListSample(ReceiverListCase.IDLE)

@Preview(name = "Playing", device = PHONE, uiMode = Configuration.UI_MODE_NIGHT_YES)
@Composable
private fun PlayingPreview() = ReceiverListSample(ReceiverListCase.PLAYING)

@Preview(name = "Group", device = PHONE, uiMode = Configuration.UI_MODE_NIGHT_YES)
@Composable
private fun GroupPreview() = ReceiverListSample(ReceiverListCase.GROUP)

@Preview(name = "Technical", device = PHONE, uiMode = Configuration.UI_MODE_NIGHT_YES)
@Composable
private fun TechnicalPreview() = ReceiverListSample(ReceiverListCase.TECHNICAL)

@Preview(name = "Trouble", device = PHONE, uiMode = Configuration.UI_MODE_NIGHT_YES)
@Composable
private fun TroublePreview() = ReceiverListSample(ReceiverListCase.TROUBLE)

@Preview(name = "Empty", device = PHONE, uiMode = Configuration.UI_MODE_NIGHT_YES)
@Composable
private fun EmptyPreview() = ReceiverListSample(ReceiverListCase.EMPTY)
