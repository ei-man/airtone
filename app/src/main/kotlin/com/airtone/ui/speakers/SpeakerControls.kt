package com.airtone.ui.speakers

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.airtone.AirToneApplication
import com.airtone.access.LocalUpgrade
import com.airtone.access.Tier
import com.airtone.model.Protocol
import com.airtone.model.Receiver
import com.airtone.model.ReceiverStatus.Stage
import com.airtone.model.SessionState
import com.airtone.settings.AirToneSettings.GroupMember
import com.airtone.ui.session.StreamingLaunch
import kotlinx.coroutines.launch

/**
 * What a speaker list draws and what touching it does, so the main screen and
 * the Quick Settings panel can't wire it differently. [onInspect] is null on
 * the panel.
 */
class SpeakerControls(
    val session: SessionState,
    val volumeLevels: Map<String, Int>,
    val scaleVolume: Boolean,
    val showTechnicalDetails: Boolean,
    val onVolumeChange: (String, Int) -> Unit,
    val onGroupVolumeChange: (Int, Boolean) -> Unit,
    val onScaleVolumeChange: (Boolean) -> Unit,
    val onPlay: (Receiver) -> Unit,
    val onAdd: (Receiver) -> Unit,
    val onRemove: (String) -> Unit,
    val onStop: () -> Unit,
    val onEnterPassword: (Receiver) -> Unit,
    val onProtocolChange: (Receiver, Protocol) -> Unit,
    val dlnaOffsets: Map<String, Int>,
    val onOffsetChange: (String, Int) -> Unit,
    /** Heard at once on a playing speaker, not saved. */
    val onOffsetPreview: (String, Int) -> Unit,
    val onNicknameChange: (String, String) -> Unit,
    val prolongedSilence: Boolean = false,
    val playClicks: () -> AutoCloseable? = { null },
    val hidden: Map<String, String> = emptyMap(),
    val onHide: (Receiver) -> Unit = {},
    val onUnhide: (String) -> Unit = {},
    val hasPlayed: Boolean = false,
    val groups: Map<String, List<GroupMember>> = emptyMap(),
    val onPlayGroup: (List<Receiver>) -> Unit = {},
    val onRenameGroup: (String, String) -> Unit = { _, _ -> },
    val onSaveGroup: (String, List<Receiver>) -> Unit = { _, _ -> },
    val onDeleteGroup: (String) -> Unit = {},
    val onDismissFailure: (String, Stage.Failed) -> Unit = { _, _ -> },
    val onDismissError: () -> Unit = {},
    val onInspect: ((Receiver) -> Unit)? = null,
    val overlayOpen: Boolean = false,
    val latestReceiver: (Receiver) -> Receiver = { it },
)

@Composable
fun speakerControls(
    launch: StreamingLaunch,
    receivers: List<Receiver> = emptyList(),
    onInspect: ((Receiver) -> Unit)? = null,
): SpeakerControls {
    val context = LocalContext.current
    val container = (context.applicationContext as AirToneApplication).container
    val upgrade = LocalUpgrade.current
    val controller = container.streaming
    val settings = container.settings
    val scope = rememberCoroutineScope()

    val session by controller.state.collectAsStateWithLifecycle()
    val groups by settings.groups.collectAsStateWithLifecycle(initialValue = emptyMap())
    val volumeLevels by controller.volumeLevels.collectAsStateWithLifecycle()
    val scaleVolume by settings.scaleGroupVolume
        .collectAsStateWithLifecycle(initialValue = settings.currentScaleGroupVolume())
    val showTechnicalDetails by settings.showTechnicalDetails
        .collectAsStateWithLifecycle(initialValue = settings.currentShowTechnicalDetails())
    val dlnaOffsets by settings.dlnaOffsets
        .collectAsStateWithLifecycle(initialValue = settings.currentDlnaOffsets())

    return SpeakerControls(
        session = session,
        prolongedSilence = session.streamingReceivers.isNotEmpty() &&
            controller.prolongedSilence.collectAsStateWithLifecycle(initialValue = false).value,
        playClicks = controller::playClicks,
        volumeLevels = volumeLevels,
        scaleVolume = scaleVolume,
        showTechnicalDetails = showTechnicalDetails,
        onVolumeChange = { id, level ->
            if (controller.setVolumeFromSlider(id, level, scaleVolume)) {
                scope.launch { settings.setScaleGroupVolume(true) }
            }
        },
        onGroupVolumeChange = controller::setGroupVolume,
        onScaleVolumeChange = {
            controller.setGroupVolumeSpread(it)
            scope.launch { settings.setScaleGroupVolume(it) }
        },
        hasPlayed = settings.hasPlayed.collectAsStateWithLifecycle(initialValue = true).value,
        hidden = if (onInspect == null) emptyMap() else settings.hiddenSpeakers
            .collectAsStateWithLifecycle(initialValue = emptyMap()).value.mapValues { it.value.name },
        onHide = { receiver -> scope.launch { settings.hideSpeaker(receiver) } },
        onUnhide = { id -> scope.launch { settings.unhideSpeaker(id) } },
        groups = groups,
        onRenameGroup = { old, name -> scope.launch { settings.renameGroup(old, name) } },
        onPlayGroup = launch::playGroup,
        onSaveGroup = { name, speakers ->
            if (container.accessStore.access.value.unlocked >= Tier.PRO) {
                scope.launch { settings.saveGroup(name, speakers) }
            } else upgrade(Tier.PRO)
        },
        onDeleteGroup = { name -> scope.launch { settings.deleteGroup(name) } },
        onPlay = launch::play,
        onAdd = launch::add,
        onRemove = controller::remove,
        onStop = controller::disconnect,
        // While playing, the receiver is joining; after a session failure, starting.
        onEnterPassword = { receiver ->
            launch.promptForPassword(receiver, join = session.isActive)
        },
        onProtocolChange = { receiver, protocol ->
            if (session.statusFor(receiver)?.isLive == true) {
                controller.switchProtocol(receiver.withProtocol(protocol))
            } else {
                scope.launch { settings.setReceiverProtocol(receiver.id, protocol) }
            }
        },
        dlnaOffsets = dlnaOffsets,
        onOffsetChange = { id, millis -> scope.launch { settings.setDlnaOffset(id, millis) } },
        onOffsetPreview = controller::previewDlnaOffset,
        onNicknameChange = { id, nickname -> scope.launch { settings.setReceiverNickname(id, nickname) } },
        onDismissFailure = controller::dismissFailure,
        onDismissError = controller::dismissError,
        onInspect = onInspect,
        overlayOpen = launch.overlayOpen,
        latestReceiver = { target -> receivers.firstOrNull { it.sameSpeakerAs(target) } ?: target },
    )
}
