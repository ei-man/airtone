package com.airtone.streaming

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.media.AudioManager
import android.media.AudioRecord
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import com.airtone.AirToneApplication
import com.airtone.AppContainer
import com.airtone.MainActivity
import com.airtone.R
import com.airtone.audio.AudioStreamer
import com.airtone.audio.SystemAudioCapture
import com.airtone.log.LogCategory
import com.airtone.log.ProtocolLog
import com.airtone.metadata.NowPlaying
import com.airtone.metadata.NowPlayingMonitor
import com.airtone.model.Receiver
import com.airtone.model.SessionStats
import com.airtone.model.SessionState
import com.airtone.protocol.AuthenticationException
import com.airtone.protocol.RaopSession
import com.airtone.protocol.ReceiverBusyException
import com.airtone.ui.switcher.SwitchReceiverActivity
import com.airtone.settings.AirToneSettings
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/**
 * Owns a streaming session for as long as it runs.
 *
 * A foreground service of type `mediaProjection` is what keeps capture alive
 * with the screen off and the device idle; without it the system would suspend
 * the process within minutes. A partial wake lock is held alongside it so the
 * CPU stays available for the audio thread during Doze.
 */
class StreamingService : Service() {

    private var session: RaopSession? = null
    private var streamer: AudioStreamer? = null
    private var projection: MediaProjection? = null
    private var projectionCallback: MediaProjection.Callback? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var volumeSession: RemoteVolumeSession? = null
    private var nowPlaying: NowPlayingMonitor? = null

    /** See [submitVolume]. Outlives a session; there is one per service. */
    private val volumeWorker: ExecutorService =
        Executors.newSingleThreadExecutor { runnable -> Thread(runnable, "airtone-volume") }
    private val pendingVolume = AtomicInteger(NO_VOLUME)

    /**
     * Session priority follows recent activity, so unlocking the phone lets the
     * app being captured reclaim the volume keys. Re-asserting when the screen
     * comes back puts us in front again.
     */
    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            volumeSession?.reassert()
        }
    }
    private var screenReceiverRegistered = false

    /**
     * Incremented on every start request. A handshake runs on its own thread
     * and can finish after the user has already switched to another receiver;
     * comparing generations lets that late result be discarded instead of
     * resurrecting a session the user abandoned.
     */
    private var generation = 0

    /** True while this service is the reason the phone's music stream is muted. */
    private var silencedLocalPlayback = false

    private val container: AppContainer
        get() = (application as AirToneApplication).container

    private val controller: StreamingController
        get() = container.streaming

    private val settings: AirToneSettings
        get() = container.settings

    private val protocolLog: ProtocolLog
        get() = container.protocolLog

    private val silencer: LocalPlaybackSilencer
        get() = container.silencer

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> handleStart(intent)
            ACTION_STOP -> stopStreaming(SessionState.Idle)
            ACTION_SWITCH -> handleSwitch()
            ACTION_SET_VOLUME -> applyVolume(intent.getIntExtra(EXTRA_VOLUME_LEVEL, -1))
            else -> stopSelf()
        }
        return START_NOT_STICKY
    }

    @Synchronized
    private fun handleStart(intent: Intent) {
        val receiver = controller.pendingReceiver ?: run {
            Log.w(TAG, "start requested with no receiver selected")
            stopSelf()
            return
        }

        // Switching receivers must fully release the previous session first.
        // Acquiring a new MediaProjection revokes the old one, and the
        // AudioRecord attached to it then fails every read forever.
        releaseSession()
        val thisGeneration = ++generation

        // Must be in the foreground before the projection is obtained, or the
        // platform refuses to hand it over.
        createNotificationChannel()
        startForeground(
            NOTIFICATION_ID,
            buildNotification(receiver, "Connecting…"),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION,
        )

        val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, 0)
        val resultData: Intent? = intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
        if (resultData == null) {
            fail(receiver, "Screen capture permission was not granted")
            return
        }

        acquireWakeLock()

        // Networking and the RTSP handshake must not touch the main thread.
        thread(name = "airtone-connect") {
            connect(receiver, resultCode, resultData, thisGeneration)
        }
    }

    /**
     * Moves an existing session to another receiver, reusing the capture grant.
     *
     * Only valid while streaming; with no live projection there is nothing to
     * retarget and the caller has to go through consent instead.
     */
    @Synchronized
    private fun handleSwitch() {
        val receiver = controller.pendingReceiver ?: return
        val existing = projection
        if (existing == null) {
            Log.w(TAG, "switch requested with no capture grant")
            return
        }

        releaseSession(keepProjection = true)
        val thisGeneration = ++generation
        controller.update(SessionState.Connecting(receiver))
        updateNotification(receiver, "Connecting…")

        thread(name = "airtone-connect") {
            connect(receiver, resultCode = 0, resultData = null, thisGeneration, reuse = existing)
        }
    }

    private fun connect(
        receiver: Receiver,
        resultCode: Int,
        resultData: Intent?,
        thisGeneration: Int,
        reuse: MediaProjection? = null,
    ) {
        var openedSession: RaopSession? = null
        try {
            val mediaProjection = reuse ?: run {
                val manager = getSystemService(MediaProjectionManager::class.java)
                val fresh = manager.getMediaProjection(resultCode, resultData!!)
                    ?: throw IllegalStateException("Screen capture permission was refused")

                // Registering is mandatory before the projection may be used,
                // and it is also how we learn the user revoked it mid-session.
                // The callback is per-projection and checks the generation, so
                // a revocation of a superseded projection cannot stop a newer
                // one. A reused projection keeps its original callback.
                val callback = object : MediaProjection.Callback() {
                    override fun onStop() {
                        if (generation != thisGeneration) return
                        Log.i(TAG, "media projection revoked")
                        stopStreaming(SessionState.Idle)
                    }
                }
                fresh.registerCallback(callback, Handler(Looper.getMainLooper()))
                projectionCallback = callback
                fresh
            }
            projection = mediaProjection

            val newSession = RaopSession(
                receiver = receiver,
                password = null,
                log = protocolLog,
                codecOverride = settings.blockingRead(settings.codecOverride),
            )
            openedSession = newSession
            newSession.open()
            session = newSession

            val captureRate = deviceMixSampleRate()
            val record = SystemAudioCapture.create(mediaProjection, captureRate)
            if (record.state != AudioRecord.STATE_INITIALIZED) {
                throw IllegalStateException("Could not initialise audio capture")
            }

            val newStreamer = AudioStreamer(
                record = record,
                session = newSession,
                captureSampleRate = captureRate,
                outputSampleRate = receiver.capabilities.sampleRate,
                onError = { error ->
                    // Ignore failures from a session the user already replaced.
                    if (generation == thisGeneration) {
                        Log.e(TAG, "streaming failed", error)
                        fail(receiver, error.message ?: "Streaming stopped unexpectedly")
                    }
                },
                log = protocolLog.sinkFor(LogCategory.AUDIO),
            )
            // The user may have switched receivers while this was connecting.
            if (generation != thisGeneration) {
                Log.i(TAG, "discarding superseded session to ${receiver.displayName}")
                newStreamer.stop()
                newSession.close()
                return
            }

            newStreamer.start()
            streamer = newStreamer

            // Polled by the stats view rather than pushed on a timer, so a
            // closed screen costs nothing at all.
            val startedAtNanos = System.nanoTime()
            controller.statsSource = {
                SessionStats(
                    codec = newSession.codec,
                    sampleRate = receiver.capabilities.sampleRate,
                    elapsedMillis = (System.nanoTime() - startedAtNanos) / 1_000_000,
                    packetsSent = newSession.packetsSent,
                    bytesSent = newSession.bytesSent,
                    syncsSent = newSession.syncsSent,
                    timingRequests = newSession.timingRequests,
                    resendRequests = newSession.resendRequests,
                    advertisedLatencyFrames = newSession.latencyFrames,
                    framesCaptured = newStreamer.framesCaptured,
                    capturePeak = newStreamer.lastPeak,
                )
            }

            // Read on this thread rather than the main one: the first DataStore
            // read touches disk.
            if (settings.blockingRead(settings.silenceThisPhone)) {
                silencer.silence()
                silencedLocalPlayback = true
            }

            // Volume keys route here only while this session exists. Created on
            // the main thread: MediaSession needs a Looper, and the connect
            // thread has none.
            val level = newSession.volumeLevel
            Handler(Looper.getMainLooper()).post {
                if (generation != thisGeneration) return@post
                volumeSession = RemoteVolumeSession(
                    context = this,
                    receiverName = receiver.displayName,
                    initialLevel = level,
                    onStopRequested = { stopStreaming(SessionState.Idle) },
                ) { requested ->
                    submitVolume(requested)
                    controller.reportVolume(requested)
                }
                // Lets the key filter in the side-loaded build drive the same
                // session the media buttons drive.
                controller.volumeKeyAdjust = { direction -> volumeSession?.adjustFromKey(direction) }
                registerScreenReceiver()
                // The first notification went out before the session existed,
                // so it is a plain one. Replace it now that it can carry the
                // token and become a media card.
                updateNotification(receiver, "Streaming · ${newSession.codec.displayName}")
            }
            controller.reportVolume(level)

            // Real track information, if the user granted notification access.
            // Metadata is a nicety: it must never interfere with audio, so all
            // of this is best-effort and runs off the audio path.
            Handler(Looper.getMainLooper()).post {
                if (generation != thisGeneration) return@post
                val monitor = NowPlayingMonitor(this)
                nowPlaying = monitor
                monitor.start { playing -> publishMetadata(newSession, playing, thisGeneration) }
            }

            controller.update(
                SessionState.Streaming(
                    receiver = receiver,
                    codec = newSession.codec,
                    latencyFrames = newSession.latencyFrames,
                    sampleRate = receiver.capabilities.sampleRate,
                ),
            )
            updateNotification(receiver, "Streaming · ${newSession.codec.displayName}")
            Log.i(TAG, "streaming to ${receiver.displayName} at ${captureRate}Hz")
        } catch (e: ReceiverBusyException) {
            openedSession?.close()
            fail(receiver, "${receiver.displayName} is already streaming from another device", busy = true)
        } catch (e: AuthenticationException) {
            openedSession?.close()
            fail(receiver, e.message ?: "This receiver needs a password", needsPassword = true)
        } catch (e: Exception) {
            openedSession?.close()
            Log.e(TAG, "could not start session", e)
            fail(receiver, e.message ?: "Could not connect")
        }
    }

    private fun fail(
        receiver: Receiver?,
        message: String,
        busy: Boolean = false,
        needsPassword: Boolean = false,
    ) {
        stopStreaming(
            SessionState.Failed(
                receiver = receiver,
                message = message,
                isBusy = busy,
                needsPassword = needsPassword,
            ),
        )
    }

    /** Applies a volume change requested from the UI. */
    private fun applyVolume(level: Int) {
        if (level < 0) return
        volumeSession?.updateLevel(level)
        submitVolume(level)
    }

    /**
     * Sends a level to the receiver, newest request wins.
     *
     * Each change is a blocking RTSP round trip, and a held volume key or a
     * dragged slider produces them faster than the receiver answers. One worker
     * keeps them ordered — separate threads racing for `rtspLock` could apply an
     * older level last — and collapsing the backlog to the latest value stops a
     * long press from leaving a queue of stale writes to work through after the
     * key is released.
     */
    private fun submitVolume(level: Int) {
        val active = session ?: return
        pendingVolume.set(level)
        runCatching {
            volumeWorker.execute {
                val next = pendingVolume.getAndSet(NO_VOLUME)
                if (next != NO_VOLUME) active.setVolumeLevel(next)
            }
        }.onFailure { Log.w(TAG, "dropped volume change", it) }
    }

    /**
     * Pushes track information to the receiver. Sent from a worker thread
     * because each item is a blocking RTSP round trip, and artwork can be
     * hundreds of kilobytes.
     */
    private fun publishMetadata(
        target: RaopSession,
        playing: NowPlaying?,
        thisGeneration: Int,
    ) {
        if (playing == null || generation != thisGeneration) return
        thread(name = "airtone-metadata") {
            if (generation != thisGeneration) return@thread
            if (playing.hasText) {
                target.sendMetadata(playing.title, playing.artist, playing.album)
            }
            playing.artworkJpeg?.let { target.sendArtwork(it) }
            target.sendProgress(playing.positionMillis, playing.durationMillis)
        }
    }

    private fun registerScreenReceiver() {
        if (screenReceiverRegistered) return
        registerReceiver(
            screenReceiver,
            IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_USER_PRESENT)
            },
        )
        screenReceiverRegistered = true
    }

    private fun unregisterScreenReceiver() {
        if (!screenReceiverRegistered) return
        runCatching { unregisterReceiver(screenReceiver) }
        screenReceiverRegistered = false
    }

    /**
     * Releases session resources but leaves the service running.
     *
     * [keepProjection] retains the capture grant so an active session can be
     * pointed at a different receiver. Android 14+ will not issue a second
     * consent for the same session, and re-asking for one is exactly what the
     * output switcher cannot do — a service may not launch an activity from the
     * background. Reusing the grant we already hold sidesteps the whole problem,
     * and makes switching in-app stop re-prompting too.
     */
    private fun releaseSession(keepProjection: Boolean = false) {
        unregisterScreenReceiver()
        // Not on a switch: unmuting here and re-muting a moment later is
        // audible as the phone briefly playing the audio itself.
        if (silencedLocalPlayback && !keepProjection) {
            silencer.restore()
            silencedLocalPlayback = false
        }
        controller.volumeKeyAdjust = null
        controller.statsSource = null
        pendingVolume.set(NO_VOLUME)
        nowPlaying?.stop()
        nowPlaying = null
        volumeSession?.release()
        volumeSession = null
        streamer?.stop()
        streamer = null
        session?.close()
        session = null
        if (keepProjection) return
        projection?.let { active ->
            projectionCallback?.let { runCatching { active.unregisterCallback(it) } }
            runCatching { active.stop() }
        }
        projection = null
        projectionCallback = null
    }

    private fun stopStreaming(finalState: SessionState) {
        // Nothing in flight should be able to revive the session afterwards.
        generation++
        releaseSession()
        releaseWakeLock()

        controller.update(finalState)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        releaseSession()
        releaseWakeLock()
        volumeWorker.shutdown()
        super.onDestroy()
    }

    // -- platform plumbing ---------------------------------------------------

    /**
     * The mix rate the device actually runs at. Capturing at this rate keeps
     * AudioFlinger's resampler out of the chain, leaving ours as the only one.
     */
    private fun deviceMixSampleRate(): Int {
        val audioManager = getSystemService(AudioManager::class.java)
        return audioManager
            .getProperty(AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE)
            ?.toIntOrNull()
            ?: 48_000
    }

    private fun acquireWakeLock() {
        val power = getSystemService(PowerManager::class.java)
        wakeLock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKE_LOCK_TAG).apply {
            setReferenceCounted(false)
            acquire()
        }
    }

    private fun releaseWakeLock() {
        wakeLock?.let { if (it.isHeld) runCatching { it.release() } }
        wakeLock = null
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Streaming",
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "Shown while audio is being streamed to a receiver"
            setShowBadge(false)
        }
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    private fun buildNotification(receiver: Receiver, status: String): Notification {
        val open = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE,
        )

        val stop = PendingIntent.getService(
            this,
            1,
            Intent(this, StreamingService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE,
        )

        // A notification tap is one of the few ways a background app is allowed
        // to open a screen at all, which is what makes this picker reachable
        // where the output switcher was not.
        val switch = PendingIntent.getActivity(
            this,
            2,
            Intent(this, SwitchReceiverActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK),
            PendingIntent.FLAG_IMMUTABLE,
        )

        val builder = Notification.Builder(this, CHANNEL_ID)
            .setContentTitle(receiver.displayName)
            .setContentText(status)
            .setSmallIcon(R.drawable.ic_stat_stream)
            .setContentIntent(open)
            .addAction(
                Notification.Action.Builder(null, "Switch", switch).build(),
            )
            .addAction(
                Notification.Action.Builder(null, "Stop", stop).build(),
            )
            .setOngoing(true)
            .setOnlyAlertOnce(true)

        return builder.build()
    }

    private fun updateNotification(receiver: Receiver, status: String) {
        getSystemService(NotificationManager::class.java)
            .notify(NOTIFICATION_ID, buildNotification(receiver, status))
    }

    companion object {
        const val ACTION_START = "com.airtone.action.START"
        const val ACTION_STOP = "com.airtone.action.STOP"
        const val ACTION_SWITCH = "com.airtone.action.SWITCH"
        const val ACTION_SET_VOLUME = "com.airtone.action.SET_VOLUME"
        const val EXTRA_VOLUME_LEVEL = "volume_level"
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_RESULT_DATA = "result_data"

        private const val TAG = "AirTone/service"
        private const val CHANNEL_ID = "streaming"
        private const val NOTIFICATION_ID = 1
        private const val WAKE_LOCK_TAG = "AirTone::streaming"

        /** "Nothing queued" — outside the 0-100 level range. */
        private const val NO_VOLUME = -1
    }
}
