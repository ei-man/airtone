package com.airtone.ui.switcher

import android.app.PendingIntent
import android.app.StatusBarManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.widget.Toast
import com.airtone.AirToneApplication
import com.airtone.R
import com.airtone.model.Receiver
import com.airtone.model.SessionState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/**
 * A Quick Settings tile that opens the speaker picker.
 *
 * The point of it is the case the notification cannot cover: the notification
 * only exists while a session does, so moving audio to a speaker *before*
 * anything is playing would otherwise mean opening the app. The tile is reachable
 * from anywhere, including over another app and from a cold process — the
 * system binds this service on demand, which is what starts us.
 *
 * A tile click is one of the few user actions the platform accepts as
 * permission to launch an activity, so [SwitchReceiverActivity] can be opened
 * from here exactly as it is from the notification. It handles both cases: with
 * a session live the pick retargets it, and without one it runs the full start
 * flow.
 */
class SwitchTileService : TileService() {

    /** Alive only while the shade is open and this tile is on screen. */
    private var scope: CoroutineScope? = null

    /**
     * Reflects the session for as long as the tile is visible.
     *
     * Not an `ACTIVE_TILE`: the alternative is the app pushing an update on
     * every state change, which would mean binding this service from the audio
     * path to redraw something nobody is looking at. Listening while the shade
     * is open costs nothing the rest of the time.
     */
    /**
     * The session and the network as they were when the shade was last drawn.
     *
     * [onClick] needs both to answer "is this phone's whole world one speaker",
     * and it is not a question that can be asked at the moment of the tap:
     * discovery is a flow, and mDNS takes longer to answer than a tile press
     * does. Both are stale by definition and both fail safe — an unexpected
     * value only opens the picker, which is the tile's ordinary action.
     */
    private var session: SessionState = SessionState.Idle
    private var receivers: List<Receiver> = emptyList()

    override fun onStartListening() {
        super.onStartListening()
        val listening = CoroutineScope(Dispatchers.Main.immediate)
        scope = listening
        val container = (application as AirToneApplication).container
        listening.launch {
            container.streaming.state.collectLatest {
                session = it
                render(it)
            }
        }
        // Discovery costs an mDNS listener for as long as the shade is open,
        // which is the same bargain the picker itself makes.
        listening.launch {
            container.discovery.receivers.collectLatest { receivers = it }
        }
    }

    override fun onStopListening() {
        scope?.cancel()
        scope = null
        super.onStopListening()
    }

    private fun render(state: SessionState) {
        val tile = qsTile ?: return
        tile.state = if (state.isActive) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.subtitle = subtitleFor(state)
        tile.updateTile()
    }

    /**
     * Where the audio is going, in the two lines the tile has.
     *
     * The receiver's name is the one thing worth that space: it answers "where
     * is this going" without opening anything. Several names do not fit, so
     * they become a count — and the partial form only once some of them really
     * are playing, since a group that is still connecting is still the
     * destination, exactly as a single receiver is while it connects.
     */
    private fun subtitleFor(state: SessionState): String {
        val alive = state.activeReceivers
        val streaming = state.streamingReceivers.size
        return when {
            alive.isEmpty() -> NOT_STREAMING
            alive.size == 1 -> alive[0].receiver.displayName
            streaming in 1 until alive.size -> "$streaming of ${alive.size} speakers"
            else -> "${alive.size} speakers"
        }
    }

    /**
     * True when the only speaker this phone can see is the only speaker it is
     * playing to — the case where a picker would offer a single row and one
     * switch that is already on.
     */
    private fun playingToTheOnlySpeaker(): Boolean {
        val only = receivers.singleOrNull() ?: return false
        return session.activeReceivers.singleOrNull()?.receiver?.id == only.id
    }

    override fun onClick() {
        // One speaker, and it is playing: the tile is a plain off switch, and
        // opening a panel to flip the one control it would contain is a screen
        // nobody needed. Stopping needs no activity, so this works locked too.
        if (playingToTheOnlySpeaker()) {
            (application as AirToneApplication).container.streaming.stop()
            return
        }

        val open = PendingIntent.getActivity(
            this,
            0,
            Intent(this, SwitchReceiverActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK),
            PendingIntent.FLAG_IMMUTABLE,
        )

        // Nothing here works behind the keyguard — the picker needs to be seen,
        // and a cold start needs consent dialogs the lock screen will not show.
        if (isLocked) {
            unlockAndRun { startActivityAndCollapse(open) }
        } else {
            startActivityAndCollapse(open)
        }
    }

    companion object {
        private const val NOT_STREAMING = "Not streaming"

        /**
         * Asks the system to offer adding the tile, in one prompt.
         *
         * Worth an entry in Settings because the alternative is the user
         * knowing to open the Quick Settings editor and scroll a list of every
         * tile on the device to find this one. Declining is remembered by the
         * platform; asking again from the same place is harmless.
         *
         * A tile that was already there needs no more than the toast. One that
         * has just arrived landed at the end of the shade, where the user did
         * not ask for it and cannot be given it — so [onAdded] raises
         * [TileAddedDialog], which shows the gesture that moves it.
         */
        fun requestAdd(context: Context, onAdded: () -> Unit) {
            context.getSystemService(StatusBarManager::class.java)?.requestAddTileService(
                ComponentName(context, SwitchTileService::class.java),
                context.getString(R.string.tile_label),
                Icon.createWithResource(context, R.drawable.ic_tile_speaker),
                context.mainExecutor,
            ) { result ->
                when (result) {
                    StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ADDED -> onAdded()
                    StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ALREADY_ADDED ->
                        Toast.makeText(context, "Already in Quick Settings.", Toast.LENGTH_SHORT)
                            .show()
                    // Declined, or refused for a reason the user cannot act on.
                    else -> Unit
                }
            }
        }
    }
}
