package com.airtone.ui.switcher

import android.content.Context
import android.graphics.SurfaceTexture
import android.media.MediaPlayer
import android.view.Surface
import android.view.TextureView
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface as M3Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.airtone.R

/**
 * Shown once the platform reports the tile really was added.
 *
 * Android appends a new tile and offers apps no way to place it, nor any way to
 * open the Quick Settings editor — so the only thing left is to show the
 * gesture. Prose does not carry a drag-and-drop: "tap the pencil, then hold the
 * tile and drag it" names three controls most people have never used.
 *
 * Not an `AlertDialog`. The clip is a whole phone screen, and at an alert's
 * width that is about 730dp tall — taller than the screen it is being shown on.
 */
@Composable
fun TileAddedDialog(onDismiss: () -> Unit) {
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        M3Surface(
            modifier = Modifier
                .fillMaxSize()
                .padding(16.dp),
            shape = RoundedCornerShape(28.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
        ) {
            Column(
                modifier = Modifier.padding(horizontal = 24.dp, vertical = 20.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text("Tile added", style = MaterialTheme.typography.headlineSmall)
                Text(
                    text = "Android puts it at the end of Quick Settings and gives apps " +
                        "no say in where it goes. To bring it to the front, open the " +
                        "shade, tap the pencil, then hold the tile and drag it.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
                    contentAlignment = Alignment.Center,
                ) {
                    MoveTileVideo(
                        Modifier
                            .fillMaxHeight()
                            .aspectRatio(CLIP_ASPECT),
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                ) {
                    TextButton(onClick = onDismiss) { Text("Got it") }
                }
            }
        }
    }
}

/**
 * The recorded gesture, looping silently.
 *
 * Two recordings rather than one: the shade in the clip is the system's, and a
 * dark shade inside a light dialog reads as a screenshot of somebody else's
 * phone. Made by `tools/uidemo.py` from the scripts in `tools/demos`.
 */
@Composable
private fun MoveTileVideo(modifier: Modifier = Modifier) {
    val video = if (isSystemInDarkTheme()) R.raw.move_tile_dark else R.raw.move_tile_light
    AndroidView(
        modifier = modifier
            .clip(RoundedCornerShape(12.dp))
            .background(MaterialTheme.colorScheme.surfaceContainerLow),
        factory = { context -> LoopingVideoView(context) },
        update = { view -> view.play(video) },
        onRelease = { view -> view.release() },
    )
}

/**
 * A raw-resource video on a loop, with no controls and no sound.
 *
 * `TextureView` and not `VideoView`: a `VideoView` is a `SurfaceView`, which
 * punches its own hole through the window and so ignores the rounded corners
 * and the dialog's scrim. A `TextureView` draws in the view hierarchy like
 * anything else, so Compose can clip it.
 */
private class LoopingVideoView(context: Context) :
    TextureView(context), TextureView.SurfaceTextureListener {

    private var player: MediaPlayer? = null
    private var pending = 0

    init {
        surfaceTextureListener = this
    }

    fun play(resId: Int) {
        if (pending == resId && player != null) return
        pending = resId
        start()
    }

    fun release() {
        player?.release()
        player = null
    }

    private fun start() {
        release()
        val texture = surfaceTexture ?: return
        if (pending == 0) return
        player = MediaPlayer().apply {
            context.resources.openRawResourceFd(pending).use {
                setDataSource(it.fileDescriptor, it.startOffset, it.length)
            }
            setSurface(Surface(texture))
            isLooping = true
            setVolume(0f, 0f)
            setOnPreparedListener { it.start() }
            prepareAsync()
        }
    }

    override fun onSurfaceTextureAvailable(texture: SurfaceTexture, width: Int, height: Int) =
        start()

    override fun onSurfaceTextureDestroyed(texture: SurfaceTexture): Boolean {
        release()
        return true
    }

    override fun onSurfaceTextureSizeChanged(texture: SurfaceTexture, width: Int, height: Int) =
        Unit

    override fun onSurfaceTextureUpdated(texture: SurfaceTexture) = Unit
}

/**
 * The clip's own aspect. `TextureView` stretches to whatever box it is given,
 * and a squashed phone is the first thing anyone notices, so the box is shaped
 * to the video rather than the other way round. `tools/uidemo.py` sets this:
 * it is `width` over the height it derives from that script's `frame`, which is
 * the part of the display worth showing rather than all of it.
 */
private const val CLIP_ASPECT = 720f / 1018f
