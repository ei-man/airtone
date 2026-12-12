package com.airtone.ui.switcher

import android.content.Context
import android.graphics.SurfaceTexture
import android.media.MediaPlayer
import android.view.Surface
import android.view.TextureView
import androidx.compose.foundation.background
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
import com.airtone.ui.theme.LocalLook

/**
 * Shown once the tile is added. Apps can't place a tile or open the editor, so
 * this shows the drag gesture. Not an `AlertDialog`: at its width the clip
 * would be taller than the screen.
 */
@Composable
fun TileAddedDialog(added: Boolean, onDismiss: () -> Unit) {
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
                Text(if (added) "Tile added" else "Add the tile", style = MaterialTheme.typography.headlineSmall)
                Text(
                    text = if (added) {
                        "Android puts it at the end of Quick Settings and gives apps " +
                            "no say in where it goes. To bring it to the front, open the " +
                            "shade, tap the pencil, then hold the tile and drag it."
                    } else {
                        "Open the shade, tap the pencil, then hold the Speakers tile and " +
                            "drag it up among your tiles."
                    },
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

/** The gesture, looping; light and dark recordings by `tools/screenshots/uidemo.py`. */
@Composable
private fun MoveTileVideo(modifier: Modifier = Modifier) {
    // Follow AirTone's own appearance setting, which can differ from the phone's system theme.
    val video = if (LocalLook.current.dark) R.raw.move_tile_dark else R.raw.move_tile_light
    AndroidView(
        modifier = modifier
            .clip(RoundedCornerShape(12.dp))
            .background(MaterialTheme.colorScheme.surfaceContainerLow),
        factory = { context -> LoopingVideoView(context) },
        update = { view -> view.play(video) },
        onRelease = { view -> view.release() },
    )
}

/** A silent looping video. `TextureView`, as a `SurfaceView` ignores clipping. */
private class LoopingVideoView(context: Context) :
    TextureView(context), TextureView.SurfaceTextureListener {

    private var player: MediaPlayer? = null
    private var videoSurface: Surface? = null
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
        // Surface(SurfaceTexture) owns a native BufferQueue producer/consumer separate from MediaPlayer.
        videoSurface?.release()
        videoSurface = null
    }

    private fun start() {
        release()
        val texture = surfaceTexture ?: return
        if (pending == 0) return
        val surface = Surface(texture)
        videoSurface = surface
        player = MediaPlayer().apply {
            context.resources.openRawResourceFd(pending).use {
                setDataSource(it.fileDescriptor, it.startOffset, it.length)
            }
            setSurface(surface)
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

/** The clip's aspect, from `tools/screenshots/uidemo.py`: `TextureView` stretches to its box. */
private const val CLIP_ASPECT = 720f / 1018f
