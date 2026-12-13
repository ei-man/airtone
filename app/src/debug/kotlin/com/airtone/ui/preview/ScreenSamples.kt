package com.airtone.ui.preview

import android.os.SystemClock
import android.content.res.Configuration
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.airtone.model.Fix
import com.airtone.model.AudioCodec
import com.airtone.model.Capabilities
import com.airtone.model.DlnaEndpoint
import com.airtone.model.EncryptionType
import com.airtone.model.Protocol
import com.airtone.model.Receiver
import com.airtone.model.ReceiverStatus
import com.airtone.model.SessionState
import com.airtone.settings.AirToneSettings.GroupMember
import com.airtone.ui.capture.CaptureSourceControls
import com.airtone.ui.discovery.DiscoveryUiState
import com.airtone.ui.discovery.ReceiverListScreen
import com.airtone.ui.speakers.SpeakerSheetMain
import com.airtone.ui.speakers.SpeakerControls
import com.airtone.ui.switcher.SwitchPanelContent
import com.airtone.ui.theme.AirToneTheme
import com.airtone.ui.theme.AppTheme
import com.airtone.ui.theme.Backdrop

/**
 * The speaker list on the main screen and the Quick Settings panel, in the
 * states worth looking at, from fixtures. Read by Android Studio's preview pane
 * (the `@Preview` functions below) and by `ScreenRenderTest`, so both show the
 * same states, including ones a real network won't produce on demand. Debug
 * source set only.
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

    /** The last start failed, with a message long enough to wrap. */
    FAILED,
}

/** Draws [case], dark and in the phone's colours unless told otherwise. */
@Composable
fun ReceiverListSample(
    case: SpeakerListCase,
    theme: AppTheme = AppTheme.DEFAULT,
    dark: Boolean = true,
    savedGroup: Boolean = false,
) {
    AirToneTheme(theme, dark) {
        Backdrop {
            ReceiverListScreen(
                state = DiscoveryUiState.Receivers(receiversFor(case)),
                controls = sampleControls(case, savedGroup),
                capture = sampleCaptureSource(case),
                refreshing = false,
                onRefresh = {},
                onSettings = {},
                onShowStats = {},
            )
        }
    }
}

/**
 * The same list as the Quick Settings tile opens it, over a scrim standing in
 * for the shade behind it.
 */
@Composable
fun SwitchPanelSample(
    case: SpeakerListCase,
    theme: AppTheme = AppTheme.DEFAULT,
    dark: Boolean = true,
) {
    AirToneTheme(theme, dark) {
        Box(
            modifier = Modifier.fillMaxSize().background(Color(0xCC000000)),
            contentAlignment = Alignment.Center,
        ) {
            SwitchPanelContent(
                receivers = receiversFor(case),
                controls = sampleControls(case),
                capture = sampleCaptureSource(case),
                onDismiss = {},
            )
        }
    }
}

/** Nothing here does anything. These samples are for looking at. */
/** The TV's settings, as the sheet opens over the list: it offers AirPlay and DLNA. */
@Composable
fun SpeakerSheetSample(theme: AppTheme = AppTheme.DEFAULT, dark: Boolean = true) {
    ReceiverListSample(SpeakerListCase.IDLE, theme, dark)
    AirToneTheme(theme, dark) {
        Box(Modifier.fillMaxSize().background(Color(0x99000000)), contentAlignment = Alignment.BottomCenter) {
            Surface(
                shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
            ) {
                Column(Modifier.padding(start = 22.dp, end = 22.dp, top = 24.dp, bottom = 16.dp)) {
                    SpeakerSheetMain(
                        receiver = LIVING_ROOM,
                        controls = sampleControls(SpeakerListCase.IDLE),
                        inSession = false,
                        offset = -60,
                        onRename = {},
                        onOffset = {},
                        onInspect = {},
                        onDone = {},
                    )
                }
            }
        }
    }
}

private fun sampleControls(case: SpeakerListCase, savedGroup: Boolean = false) = SpeakerControls(
    hasPlayed = savedGroup,
    groups = if (savedGroup) {
        mapOf("Downstairs" to listOf(KITCHEN, GYM).map { GroupMember(it.id, it.displayName) })
    } else {
        emptyMap()
    },
    session = sessionFor(case),
    // Living Room is deliberately absent: a speaker nobody has ever connected
    // to has no level to show, and that is a state the row has to draw.
    volumeLevels = mapOf(KITCHEN.id to 34, GYM.id to 21),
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
    dlnaOffsets = mapOf(TV.id to -60),
    onOffsetChange = { _, _ -> },
    onOffsetPreview = { _, _ -> },
    onNicknameChange = { _, _ -> },
    onInspect = {},
)

/** EMPTY stands in for a first run, which captures all audio. */
private fun sampleCaptureSource(case: SpeakerListCase) = CaptureSourceControls(
    visible = true,
    label = if (case == SpeakerListCase.EMPTY) "All audio" else "Music app",
    isApp = case != SpeakerListCase.EMPTY,
    onOpen = {},
)

private fun receiversFor(case: SpeakerListCase) = when (case) {
    SpeakerListCase.EMPTY -> emptyList()
    SpeakerListCase.TROUBLE -> EVERYTHING + TROUBLE
    else -> EVERYTHING
}

private fun sessionFor(case: SpeakerListCase) = when (case) {
    SpeakerListCase.IDLE, SpeakerListCase.EMPTY -> SessionState.Idle
    SpeakerListCase.FAILED -> SessionState.Failed(
        receiver = KITCHEN,
        failure = ReceiverStatus.Stage.Failed("A VPN is blocking Kitchen. Exclude AirTone from it or turn it off.", fix = Fix.VPN),
    )
    SpeakerListCase.PLAYING -> active(streaming(KITCHEN))
    SpeakerListCase.GROUP, SpeakerListCase.TECHNICAL ->
        active(streaming(KITCHEN), streaming(GYM))

    SpeakerListCase.TROUBLE -> active(
        streaming(KITCHEN),
        ReceiverStatus(
            receiver = GYM,
            stage = ReceiverStatus.Stage.Reconnecting(attempt = 2, givesUpAt = SystemClock.elapsedRealtime() + 84_000),
        ),
        ReceiverStatus(
            receiver = LIVING_ROOM,
            stage = ReceiverStatus.Stage.Failed(
                message = "Already playing to another device",
                isBusy = true,
            ),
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
    name = name,
    host = "192.168.2.%d".format(20 + name.length),
    port = 7000,
    capabilities = Capabilities(
        codecs = codecs,
        encryptionTypes = setOf(EncryptionType.NONE),
        sampleRate = sampleRate,
        requiresPassword = requiresPassword,
        model = model,
    ),
    dlna = if (dlna) renderer(name, model) else null,
    preferredProtocol = preferredProtocol,
)

/** A speaker found by SSDP alone, as a DLNA-only renderer is. */
private fun dlnaReceiver(name: String, model: String? = null) = Receiver(
    id = "uuid:%08x-0000-1000-8000-000000000000".format(name.hashCode()),
    name = name,
    host = "192.168.2.%d".format(40 + name.length),
    port = 0,
    capabilities = Capabilities(),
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
    ReceiverStatus(receiver, ReceiverStatus.Stage.Streaming)

private fun active(vararg statuses: ReceiverStatus) = SessionState.Active(
    receivers = statuses.toList(),
    bufferFrames = 88000,
    sampleRate = 44100,
)


private val GYM = receiver("Gym", model = "One", dlna = true)
private val TV = dlnaReceiver("TV")
private val KITCHEN = receiver("Kitchen", model = "One")
private val LIVING_ROOM = receiver("Living Room", model = "AVR-X3800H", dlna = true, preferredProtocol = Protocol.DLNA)

/** What a working network shows, in the order discovery sorts them. */
private val EVERYTHING = listOf(GYM, KITCHEN, LIVING_ROOM, TV)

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

@Preview(name = "Speaker settings", device = PHONE, uiMode = Configuration.UI_MODE_NIGHT_YES)
@Composable
private fun SpeakerSheetPreview() = SpeakerSheetSample()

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
