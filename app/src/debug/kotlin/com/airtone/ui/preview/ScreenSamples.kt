package com.airtone.ui.preview

import android.content.res.Configuration
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.tooling.preview.Preview
import com.airtone.capture.CaptureSource
import com.airtone.model.AudioCodec
import com.airtone.model.Capabilities
import com.airtone.model.DlnaEndpoint
import com.airtone.model.EncryptionType
import com.airtone.model.Protocol
import com.airtone.model.Receiver
import com.airtone.model.ReceiverStatus
import com.airtone.model.SessionState
import com.airtone.ui.capture.CaptureSourceControls
import com.airtone.ui.discovery.DiscoveryUiState
import com.airtone.ui.discovery.ReceiverListScreen
import com.airtone.ui.speakers.SpeakerControls
import com.airtone.ui.switcher.SwitchPanelContent
import com.airtone.ui.theme.AirToneTheme
import com.airtone.ui.theme.ThemeColor

/**
 * The two screens that show the speaker list — the app's own and the Quick
 * Settings panel — in each of the states worth looking at, with fixtures
 * instead of a network.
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
enum class SpeakerListCase {
    /** Nothing playing: the list as a first-time user meets it. */
    IDLE,

    /** One speaker playing. */
    PLAYING,

    /** Two speakers playing, which is what a second switch leads to. */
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
fun ReceiverListSample(case: SpeakerListCase) {
    AirToneTheme(themeColor = ThemeColor.MATCH_WALLPAPER, darkTheme = true) {
        ReceiverListScreen(
            state = DiscoveryUiState.Receivers(receiversFor(case)),
            controls = sampleControls(case),
            capture = sampleCaptureSource(case),
            refreshing = false,
            onRefresh = {},
            onSettings = {},
            onShowStats = {},
        )
    }
}

/**
 * The same list as the Quick Settings tile opens it, over a scrim standing in
 * for the shade behind it.
 */
@Composable
fun SwitchPanelSample(case: SpeakerListCase) {
    AirToneTheme(themeColor = ThemeColor.MATCH_WALLPAPER, darkTheme = true) {
        Box(
            modifier = Modifier.fillMaxSize().background(Color(0xCC000000)),
            contentAlignment = Alignment.Center,
        ) {
            SwitchPanelContent(
                receivers = receiversFor(case),
                controls = sampleControls(case),
                onDismiss = {},
            )
        }
    }
}

/** Nothing here does anything. These samples are for looking at. */
private fun sampleControls(case: SpeakerListCase) = SpeakerControls(
    session = sessionFor(case),
    // Living Room is deliberately absent: a speaker nobody has ever connected
    // to has no level to show, and that is a state the row has to draw.
    volumeLevels = mapOf(KITCHEN.id to 34, GYM.id to 21, STUDY_MAC.id to 72),
    scaleVolume = true,
    showTechnicalDetails = case == SpeakerListCase.TECHNICAL,
    onVolumeChange = { _, _ -> },
    onGroupVolumeChange = { _, _ -> },
    onScaleVolumeChange = {},
    onPlay = {},
    onAdd = {},
    onRemove = {},
    onStop = {},
    onEnterPassword = {},
    onProtocolChange = { _, _ -> },
    dlnaOffsets = mapOf(HALLWAY.id to -60),
    onOffsetChange = { _, _ -> },
    onInspect = {},
)

/** Drawn as the consent-shortcut build shows it; EMPTY stands in for a first run. */
private fun sampleCaptureSource(case: SpeakerListCase) = CaptureSourceControls(
    visible = true,
    selected = if (case == SpeakerListCase.EMPTY) null else CaptureSource.App(MUSIC_APP),
    lastAppPackage = if (case == SpeakerListCase.EMPTY) null else MUSIC_APP,
    lastAppLabel = if (case == SpeakerListCase.EMPTY) null else "Music",
    locked = sessionFor(case).isActive,
    onSelect = {},
    onChooseApp = {},
)

private fun receiversFor(case: SpeakerListCase) = when (case) {
    SpeakerListCase.EMPTY -> emptyList()
    SpeakerListCase.TROUBLE -> EVERYTHING + TROUBLE
    else -> EVERYTHING
}

private fun sessionFor(case: SpeakerListCase) = when (case) {
    SpeakerListCase.IDLE, SpeakerListCase.EMPTY -> SessionState.Idle
    SpeakerListCase.PLAYING -> active(streaming(KITCHEN))
    SpeakerListCase.GROUP, SpeakerListCase.TECHNICAL ->
        active(streaming(KITCHEN), streaming(GYM))

    SpeakerListCase.TROUBLE -> active(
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
}

private fun receiver(
    name: String,
    model: String? = null,
    sampleRate: Int = 44100,
    codecs: Set<AudioCodec> = setOf(AudioCodec.ALAC, AudioCodec.PCM),
    requiresPassword: Boolean = false,
    dlna: Boolean = false,
    preferredProtocol: Protocol = Protocol.AIRPLAY,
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
    dlna = if (dlna) renderer(name, model) else null,
    preferredProtocol = preferredProtocol,
)

/** A speaker found by SSDP alone, as a DLNA-only renderer is. */
private fun dlnaReceiver(name: String, model: String? = null) = Receiver(
    id = "uuid:%08x-0000-1000-8000-000000000000".format(name.hashCode()),
    displayName = name,
    host = "192.168.2.%d".format(40 + name.length),
    port = 0,
    capabilities = Capabilities(),
    lastSeenAtMillis = 0L,
    dlna = renderer(name, model),
    preferredProtocol = Protocol.DLNA,
)

private fun renderer(name: String, model: String?) = DlnaEndpoint(
    udn = "uuid:%08x-0000-1000-8000-000000000000".format(name.hashCode()),
    descriptionUrl = "http://192.168.2.%d:1400/xml/device_description.xml".format(40 + name.length),
    avTransportUrl = "http://192.168.2.%d:1400/MediaRenderer/AVTransport/Control".format(40 + name.length),
    renderingControlUrl = "http://192.168.2.%d:1400/MediaRenderer/RenderingControl/Control".format(40 + name.length),
    model = model,
    manufacturer = null,
)

private fun streaming(receiver: Receiver) =
    ReceiverStatus(receiver, ReceiverStatus.Stage.Streaming, AudioCodec.ALAC)

private fun active(vararg statuses: ReceiverStatus) = SessionState.Active(
    receivers = statuses.toList(),
    bufferFrames = 88000,
    sampleRate = 44100,
)

private const val MUSIC_APP = "com.example.music"

private val GYM = receiver("Gym", model = "One", dlna = true)
private val HALLWAY = dlnaReceiver("Hallway", model = "WiiM Mini")
private val KITCHEN = receiver("Kitchen", model = "One")
private val LIVING_ROOM = receiver("Living Room", model = "AVR-X3800H", dlna = true, preferredProtocol = Protocol.DLNA)
private val STUDY_MAC = receiver("Study Mac", model = "MacBookPro18,3")

/** What a working network shows, in the order discovery sorts them. */
private val EVERYTHING = listOf(GYM, HALLWAY, KITCHEN, LIVING_ROOM, STUDY_MAC)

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
private fun IdlePreview() = ReceiverListSample(SpeakerListCase.IDLE)

@Preview(name = "Playing", device = PHONE, uiMode = Configuration.UI_MODE_NIGHT_YES)
@Composable
private fun PlayingPreview() = ReceiverListSample(SpeakerListCase.PLAYING)

@Preview(name = "Group", device = PHONE, uiMode = Configuration.UI_MODE_NIGHT_YES)
@Composable
private fun GroupPreview() = ReceiverListSample(SpeakerListCase.GROUP)

@Preview(name = "Technical", device = PHONE, uiMode = Configuration.UI_MODE_NIGHT_YES)
@Composable
private fun TechnicalPreview() = ReceiverListSample(SpeakerListCase.TECHNICAL)

@Preview(name = "Trouble", device = PHONE, uiMode = Configuration.UI_MODE_NIGHT_YES)
@Composable
private fun TroublePreview() = ReceiverListSample(SpeakerListCase.TROUBLE)

@Preview(name = "Empty", device = PHONE, uiMode = Configuration.UI_MODE_NIGHT_YES)
@Composable
private fun EmptyPreview() = ReceiverListSample(SpeakerListCase.EMPTY)

@Preview(name = "Panel idle", device = PHONE, uiMode = Configuration.UI_MODE_NIGHT_YES)
@Composable
private fun PanelIdlePreview() = SwitchPanelSample(SpeakerListCase.IDLE)

@Preview(name = "Panel group", device = PHONE, uiMode = Configuration.UI_MODE_NIGHT_YES)
@Composable
private fun PanelGroupPreview() = SwitchPanelSample(SpeakerListCase.GROUP)
