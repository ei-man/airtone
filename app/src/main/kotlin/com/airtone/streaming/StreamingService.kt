package com.airtone.streaming

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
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
import com.airtone.MainActivity
import com.airtone.R
import com.airtone.audio.AudioStreamer
import com.airtone.audio.SystemAudioCapture
import com.airtone.model.Receiver
import com.airtone.model.SessionState
import com.airtone.protocol.AuthenticationException
import com.airtone.protocol.RaopSession
import com.airtone.protocol.ReceiverBusyException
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

    /**
     * Incremented on every start request. A handshake runs on its own thread
     * and can finish after the user has already switched to another receiver;
     * comparing generations lets that late result be discarded instead of
     * resurrecting a session the user abandoned.
     */
    private var generation = 0

    private val controller: StreamingController
        get() = (application as AirToneApplication).container.streaming

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> handleStart(intent)
            ACTION_STOP -> stopStreaming(SessionState.Idle)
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

    private fun connect(
        receiver: Receiver,
        resultCode: Int,
        resultData: Intent,
        thisGeneration: Int,
    ) {
        var openedSession: RaopSession? = null
        try {
            val manager = getSystemService(MediaProjectionManager::class.java)
            val mediaProjection = manager.getMediaProjection(resultCode, resultData)
                ?: throw IllegalStateException("Screen capture permission was refused")

            // Registering is mandatory before the projection may be used, and
            // it is also how we learn the user revoked it mid-session. The
            // callback is per-projection and checks the generation, so a
            // revocation of a superseded projection cannot stop a newer one.
            val callback = object : MediaProjection.Callback() {
                override fun onStop() {
                    if (generation != thisGeneration) return
                    Log.i(TAG, "media projection revoked")
                    stopStreaming(SessionState.Idle)
                }
            }
            mediaProjection.registerCallback(callback, Handler(Looper.getMainLooper()))
            projection = mediaProjection
            projectionCallback = callback

            val newSession = RaopSession(receiver, password = null) { Log.i(TAG, it) }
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
                log = { Log.i(TAG, it) },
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

    /** Releases session resources but leaves the service running. */
    private fun releaseSession() {
        streamer?.stop()
        streamer = null
        session?.close()
        session = null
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

        return Notification.Builder(this, CHANNEL_ID)
            .setContentTitle(receiver.displayName)
            .setContentText(status)
            .setSmallIcon(R.drawable.ic_stat_stream)
            .setContentIntent(open)
            .addAction(
                Notification.Action.Builder(null, "Stop", stop).build(),
            )
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()
    }

    private fun updateNotification(receiver: Receiver, status: String) {
        getSystemService(NotificationManager::class.java)
            .notify(NOTIFICATION_ID, buildNotification(receiver, status))
    }

    companion object {
        const val ACTION_START = "com.airtone.action.START"
        const val ACTION_STOP = "com.airtone.action.STOP"
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_RESULT_DATA = "result_data"

        private const val TAG = "AirTone/service"
        private const val CHANNEL_ID = "streaming"
        private const val NOTIFICATION_ID = 1
        private const val WAKE_LOCK_TAG = "AirTone::streaming"
    }
}
