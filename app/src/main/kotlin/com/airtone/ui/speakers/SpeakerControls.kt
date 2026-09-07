package com.airtone.ui.speakers

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.airtone.AirToneApplication
import com.airtone.model.Protocol
import com.airtone.model.Receiver
import com.airtone.model.SessionState
import com.airtone.ui.session.StreamingLaunch
import kotlinx.coroutines.launch

/**
 * What a speaker list draws, and what touching it does.
 *
 * One object rather than a dozen parameters because two screens now show the
 * same list — the app's main screen and the Quick Settings panel — and a
 * callback either of them wired differently would be a difference the user can
 * feel.
 *
 * [onInspect] is null where there is nowhere to inspect from, which is what
 * keeps the details button off the Quick Settings panel.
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
    val onProtocolChange: (String, Protocol) -> Unit,
    val dlnaOffsets: Map<String, Int>,
    val onOffsetChange: (String, Int) -> Unit,
    val onInspect: ((Receiver) -> Unit)? = null,
)

/**
 * Binds a [SpeakerControls] to the process-wide controller and settings.
 *
 * [onPlay] is overridable only because the Quick Settings panel has to hide
 * itself as a cold start begins; everything else is identical in both hosts by
 * construction.
 *
 * Not remembered, for the same reason [StreamingLaunch] is not: it closes over
 * state that changes every recomposition, and rebuilding it is cheaper than
 * reasoning about whether a stale copy could still be correct.
 */
@Composable
fun speakerControls(
    launch: StreamingLaunch,
    onInspect: ((Receiver) -> Unit)? = null,
    onPlay: (Receiver) -> Unit = launch::play,
): SpeakerControls {
    val context = LocalContext.current
    val container = (context.applicationContext as AirToneApplication).container
    val controller = container.streaming
    val settings = container.settings
    val scope = rememberCoroutineScope()

    val session by controller.state.collectAsStateWithLifecycle()
    val volumeLevels by controller.volumeLevels.collectAsStateWithLifecycle()
    val scaleVolume by settings.scaleGroupVolume.collectAsStateWithLifecycle(initialValue = true)
    val showTechnicalDetails by settings.showTechnicalDetails
        .collectAsStateWithLifecycle(initialValue = false)
    val dlnaOffsets by settings.dlnaOffsets.collectAsStateWithLifecycle(initialValue = emptyMap())

    return SpeakerControls(
        session = session,
        volumeLevels = volumeLevels,
        scaleVolume = scaleVolume,
        showTechnicalDetails = showTechnicalDetails,
        onVolumeChange = { id, level ->
            controller.setVolume(id, level)
            // Moving one of several playing speakers off the others is what
            // Different means, so the mode follows the gesture. Only the setting
            // is written, never setGroupVolumeSpread: that would restore the
            // offsets Same replaced and undo the drag that got here.
            val playing = session.activeReceivers
            if (!scaleVolume && playing.size > 1 && playing.any { it.receiver.id == id }) {
                scope.launch { settings.setScaleGroupVolume(true) }
            }
        },
        onGroupVolumeChange = controller::setGroupVolume,
        onScaleVolumeChange = {
            controller.setGroupVolumeSpread(it)
            scope.launch { settings.setScaleGroupVolume(it) }
        },
        onPlay = onPlay,
        onAdd = launch::add,
        onRemove = controller::remove,
        onStop = controller::stop,
        // A password asked for while something is playing belongs to a receiver
        // joining that session; one asked for from a whole-session failure has
        // no session left to join.
        onEnterPassword = { receiver ->
            launch.promptForPassword(receiver, join = session.isActive)
        },
        onProtocolChange = { id, protocol -> scope.launch { settings.setReceiverProtocol(id, protocol) } },
        dlnaOffsets = dlnaOffsets,
        onOffsetChange = { id, millis -> scope.launch { settings.setDlnaOffset(id, millis) } },
        onInspect = onInspect,
    )
}
