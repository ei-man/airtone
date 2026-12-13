package com.airtone.ui.switcher

import android.app.PendingIntent
import android.app.StatusBarManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.widget.Toast
import com.airtone.AirToneApplication
import com.airtone.R
import com.airtone.model.Receiver
import com.airtone.model.SessionState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * A Quick Settings tile that opens the speaker picker, including before anything
 * plays, when there is no notification. A tile click may launch an activity.
 */
class SwitchTileService : TileService() {

    /** Alive only while the shade is open and this tile is on screen. */
    private var scope: CoroutineScope? = null

    /**
     * The session and network when the shade was drawn, for [onClick]: mDNS is
     * slower than a tap. Stale values only ever open the picker.
     *
     * Listened to while the tile is visible rather than an `ACTIVE_TILE`, which
     * the audio path would have to push to.
     */
    private var session: SessionState = SessionState.Idle
    private var receivers: List<Receiver> = emptyList()

    // Listening counts too: a tile added before this was tracked never reports adding.
    override fun onTileAdded() = (application as AirToneApplication).container.reportTile(true)

    override fun onTileRemoved() = (application as AirToneApplication).container.reportTile(false)

    override fun onStartListening() {
        super.onStartListening()
        scope?.cancel()
        val listening = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        scope = listening
        val container = (application as AirToneApplication).container
        container.reportTile(true)
        listening.launch {
            container.streaming.state.collectLatest {
                session = it
                render(it)
            }
        }
        // Only discover while one speaker is playing: multi-speaker or idle taps always open the picker.
        @OptIn(ExperimentalCoroutinesApi::class)
        listening.launch {
            container.streaming.state
                .map { it.activeReceivers.size == 1 }
                .distinctUntilChanged()
                .flatMapLatest { singleActive ->
                    if (singleActive) container.discovery.receivers else flowOf(emptyList())
                }
                .collectLatest { receivers = it }
        }
    }

    override fun onStopListening() {
        scope?.cancel()
        scope = null
        receivers = emptyList()
        super.onStopListening()
    }

    private fun render(state: SessionState) {
        val tile = qsTile ?: return
        tile.state = if (state.isActive) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.subtitle = subtitleFor(state)
        tile.updateTile()
    }

    /** Where the audio is going: a name, or a count when several don't fit. */
    private fun subtitleFor(state: SessionState): String {
        val alive = state.activeReceivers
        val streaming = state.streamingReceivers.size
        return when {
            state is SessionState.Sharing -> "Screen sharing active"
            alive.isEmpty() -> NOT_STREAMING
            alive.size == 1 -> alive[0].receiver.displayName
            streaming in 1 until alive.size -> "$streaming of ${alive.size} speakers"
            else -> "${alive.size} speakers"
        }
    }

    /** The only speaker in sight is the one playing. */
    private fun playingToTheOnlySpeaker(): Boolean {
        val only = receivers.singleOrNull() ?: return false
        return session.activeReceivers.singleOrNull()?.receiver?.sameSpeakerAs(only) == true
    }

    override fun onClick() {
        // Then the tile is a plain off switch; stopping works locked too.
        if (playingToTheOnlySpeaker()) {
            (application as AirToneApplication).container.streaming.stop()
            return
        }

        // The picker and consent dialogs don't show over the keyguard.
        if (isLocked) unlockAndRun { openPanel() } else openPanel()
    }

    private fun openPanel() {
        val panel = Intent(this, SwitchReceiverActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        if (Build.VERSION.SDK_INT >= 34) {
            startActivityAndCollapse(PendingIntent.getActivity(this, 0, panel, PendingIntent.FLAG_IMMUTABLE))
        } else {
            @Suppress("DEPRECATION", "StartActivityAndCollapseDeprecated")
            startActivityAndCollapse(panel)
        }
    }

    companion object {
        private const val NOT_STREAMING = "Not streaming"

        /**
         * Asks the system to offer adding the tile. A new tile lands at the end
         * of the shade, so [onAdded] shows [TileAddedDialog] with how to move it.
         */
        fun requestAdd(context: Context, onAdded: () -> Unit, onByHand: () -> Unit) {
            // Android 12 and older have no prompt for this.
            if (Build.VERSION.SDK_INT < 33) {
                onByHand()
                return
            }
            context.getSystemService(StatusBarManager::class.java)?.requestAddTileService(
                ComponentName(context, SwitchTileService::class.java),
                context.getString(R.string.tile_label),
                Icon.createWithResource(context, R.drawable.ic_mark),
                context.mainExecutor,
            ) { result ->
                when (result) {
                    StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ADDED -> onAdded()
                    StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ALREADY_ADDED -> {
                        (context.applicationContext as AirToneApplication).container.reportTile(true)
                        Toast.makeText(context, "Already in Quick Settings.", Toast.LENGTH_SHORT)
                            .show()
                    }
                    // Declined, or refused for a reason the user cannot act on.
                    else -> Unit
                }
            }
        }
    }
}
