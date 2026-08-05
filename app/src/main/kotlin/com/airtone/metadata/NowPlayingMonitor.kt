package com.airtone.metadata

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Handler
import android.os.Looper
import android.util.Log
import java.io.ByteArrayOutputStream

/** What the device is currently playing, as far as we can see it. */
data class NowPlaying(
    val title: String?,
    val artist: String?,
    val album: String?,
    val artworkJpeg: ByteArray? = null,
    val positionMillis: Long = 0L,
    val durationMillis: Long = 0L,
) {
    val hasText: Boolean get() = !title.isNullOrBlank() || !artist.isNullOrBlank()

    // Identity for a data class holding a ByteArray has to be written out, or
    // equality compares array references and every poll looks like a change.
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is NowPlaying) return false
        return title == other.title &&
            artist == other.artist &&
            album == other.album &&
            durationMillis == other.durationMillis &&
            artworkJpeg?.size == other.artworkJpeg?.size
    }

    override fun hashCode(): Int {
        var result = title?.hashCode() ?: 0
        result = 31 * result + (artist?.hashCode() ?: 0)
        result = 31 * result + (album?.hashCode() ?: 0)
        result = 31 * result + durationMillis.hashCode()
        result = 31 * result + (artworkJpeg?.size ?: 0)
        return result
    }
}

/**
 * Watches the device's active media session and reports what is playing.
 *
 * Requires notification access; see [NotificationAccess]. Without it this
 * simply reports nothing rather than failing, because metadata is a nicety and
 * must never stop audio from streaming.
 */
class NowPlayingMonitor(private val context: Context) {

    private val handler = Handler(Looper.getMainLooper())
    private val sessionManager =
        context.getSystemService(MediaSessionManager::class.java)

    private var controller: MediaController? = null
    private var onChange: ((NowPlaying?) -> Unit)? = null

    private val controllerCallback = object : MediaController.Callback() {
        override fun onMetadataChanged(metadata: MediaMetadata?) = publish()
        override fun onPlaybackStateChanged(state: PlaybackState?) = publish()
        override fun onSessionDestroyed() {
            controller = null
            publish()
        }
    }

    private val sessionsListener =
        MediaSessionManager.OnActiveSessionsChangedListener { controllers ->
            attachTo(controllers.orEmpty())
        }

    fun start(onChange: (NowPlaying?) -> Unit) {
        this.onChange = onChange
        if (!NotificationAccess.isGranted(context)) {
            Log.i(TAG, "notification access not granted; metadata unavailable")
            onChange(null)
            return
        }
        val component = NotificationAccess.componentName(context)
        runCatching {
            sessionManager.addOnActiveSessionsChangedListener(sessionsListener, component, handler)
            attachTo(sessionManager.getActiveSessions(component))
        }.onFailure { Log.w(TAG, "could not observe media sessions", it) }
    }

    fun stop() {
        runCatching { sessionManager.removeOnActiveSessionsChangedListener(sessionsListener) }
        controller?.unregisterCallback(controllerCallback)
        controller = null
        onChange = null
    }

    /**
     * Follows whichever session is actually playing, ignoring our own: the
     * remote-volume session carries placeholder metadata and would otherwise
     * be echoed straight back to the receiver.
     */
    private fun attachTo(controllers: List<MediaController>) {
        val candidate = controllers
            .filter { it.packageName != context.packageName }
            .firstOrNull { it.playbackState?.state == PlaybackState.STATE_PLAYING }
            ?: controllers.firstOrNull { it.packageName != context.packageName }

        if (candidate?.sessionToken == controller?.sessionToken) {
            publish()
            return
        }

        controller?.unregisterCallback(controllerCallback)
        controller = candidate
        candidate?.registerCallback(controllerCallback, handler)
        publish()
    }

    private fun publish() {
        val active = controller
        if (active == null) {
            onChange?.invoke(null)
            return
        }
        val metadata = active.metadata
        val state = active.playbackState

        onChange?.invoke(
            NowPlaying(
                title = metadata?.getString(MediaMetadata.METADATA_KEY_TITLE),
                artist = metadata?.getString(MediaMetadata.METADATA_KEY_ARTIST)
                    ?: metadata?.getString(MediaMetadata.METADATA_KEY_ALBUM_ARTIST),
                album = metadata?.getString(MediaMetadata.METADATA_KEY_ALBUM),
                artworkJpeg = metadata?.artworkAsJpeg(),
                positionMillis = state?.position ?: 0L,
                durationMillis = metadata?.getLong(MediaMetadata.METADATA_KEY_DURATION) ?: 0L,
            ),
        )
    }

    private fun MediaMetadata.artworkAsJpeg(): ByteArray? {
        val bitmap = getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART)
            ?: getBitmap(MediaMetadata.METADATA_KEY_ART)
            ?: return null

        // Receivers show artwork on small displays and the image travels over
        // RTSP on the same link as the audio, so a multi-megabyte bitmap would
        // compete with the stream for airtime.
        val scale = MAX_ARTWORK_PX.toFloat() / maxOf(bitmap.width, bitmap.height)
        val scaled = if (scale < 1f) {
            bitmap.scale((bitmap.width * scale).toInt(), (bitmap.height * scale).toInt())
        } else {
            bitmap
        }

        return ByteArrayOutputStream().use { out ->
            scaled.compress(Bitmap.CompressFormat.JPEG, ARTWORK_QUALITY, out)
            out.toByteArray()
        }
    }

    private fun Bitmap.scale(width: Int, height: Int): Bitmap =
        Bitmap.createScaledBitmap(this, maxOf(width, 1), maxOf(height, 1), true)

    private companion object {
        const val TAG = "AirTone/metadata"
        const val MAX_ARTWORK_PX = 600
        const val ARTWORK_QUALITY = 85
    }
}
