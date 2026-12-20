package com.airtone.streaming

import android.app.AlarmManager
import android.app.NotificationManager
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.media.AudioRecord
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.ConnectivityManager
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.widget.Toast
import androidx.core.content.ContextCompat
import com.airtone.AirToneApplication
import com.airtone.AppContainer
import com.airtone.audio.AudioStreamer
import com.airtone.audio.SinkGroup
import com.airtone.capture.CaptureSession
import com.airtone.capture.CaptureSource
import com.airtone.log.LogCategory
import com.airtone.model.Receiver
import com.airtone.model.ReceiverHungUpException
import com.airtone.model.ReceiverStats
import com.airtone.model.ReceiverStatus.Stage
import com.airtone.model.RtpClock
import com.airtone.model.SessionHealth
import com.airtone.model.SessionState
import com.airtone.model.SessionStats
import com.airtone.protocol.AuthenticationException
import com.airtone.protocol.NtpTime
import com.airtone.protocol.RaopFailure
import com.airtone.protocol.ReceiverBusyException
import com.airtone.settings.AirToneSettings
import com.airtone.volumekeys.VolumeKeyInterception
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Holds a streaming session for as long as it runs: the capture grant, the
 * capture itself, and everything that keeps it alive with the screen off.
 *
 * The `mediaProjection` foreground service keeps capture alive with the screen
 * off; the partial wake lock keeps the CPU up for the audio thread in Doze.
 * The speakers themselves are [SpeakerGroup]'s.
 *
 * Everything here runs on the main thread. A callback from elsewhere (the
 * audio thread, the speaker group) posts here and acts only if its [Session]
 * is still the current one.
 */
class StreamingService : Service() {

    private var projection: MediaProjection? = null
    private var sharing: Waiting? = null
    private var session: Session? = null
    private val notification by lazy { StreamingNotification(this) }
    private val notificationAccess = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (projection != null && !intent.getBooleanExtra(NotificationManager.EXTRA_BLOCKED_STATE, true)) {
                notification.repost()
            }
        }
    }

    private val main = Handler(Looper.getMainLooper())

    private val container: AppContainer
        get() = (application as AirToneApplication).container

    private val controller: StreamingController get() = container.streaming
    private val settings: AirToneSettings get() = container.settings
    private val protocolLog get() = container.protocolLog

    private val vpnRoute by lazy { VpnRoute(getSystemService(ConnectivityManager::class.java)) }

    /** What the speakers show as playing; the name set under Settings > About phone. */
    private val phoneName: String by lazy {
        Settings.Global.getString(contentResolver, Settings.Global.DEVICE_NAME)
            ?.takeIf { it.isNotBlank() } ?: Build.MODEL
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ContextCompat.registerReceiver(
            this, notificationAccess,
            IntentFilter().apply {
                addAction(NotificationManager.ACTION_APP_BLOCK_STATE_CHANGED)
                addAction(NotificationManager.ACTION_NOTIFICATION_CHANNEL_BLOCK_STATE_CHANGED)
            },
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> start()
            ACTION_STOP -> stop(SessionState.Idle)
            else -> if (projection == null) stopSelf()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        unregisterReceiver(notificationAccess)
        if (projection != null) {
            releaseProjection()
            controller.update(SessionState.Idle)
        }
        super.onDestroy()
    }

    private fun start() {
        // The projection is only handed to a foreground service, and stopping a
        // foreground-started service before startForeground() crashes.
        notification.createChannel()
        startForeground(StreamingNotification.NOTIFICATION_ID, notification.build(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)

        val request = controller.takeStart() ?: run {
            Log.w(TAG, "start requested with nothing to start")
            // A duplicate start must not end the session the first one began.
            if (projection == null) stop(SessionState.Idle)
            return
        }
        // A new MediaProjection revokes the old one, whose AudioRecord then
        // fails every read: release the previous session first.
        releaseProjection()
        try {
            val grant = getSystemService(MediaProjectionManager::class.java)
                .getMediaProjection(request.resultCode, request.resultData)
                ?: throw CannotStart("Android declined screen sharing.")
            projection = grant
            grant.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() {
                    if (projection === grant) stop(SessionState.Idle)
                }
            }, main)
            play(grant, request.receivers, request.source)
        } catch (e: Exception) {
            Log.e(TAG, "could not start", e)
            stop(failure(request.receivers.first(), e))
        }
    }

    private fun play(grant: MediaProjection, receivers: List<Receiver>, source: CaptureSource) {
        if (source is CaptureSource.Apps && source.uidsOrNull(this) == null) {
            throw CannotStart("A selected app is no longer installed. Choose another audio source.")
        }
        val capture = CaptureSession(this, grant, source)
        val record = capture.initialRecord() ?: throw CannotStart("Could not start audio capture")
        try {
            session = Session(receivers, record, capture)
        } catch (e: Exception) {
            runCatching { record.release() }
            throw e
        }
    }

    /** Holding a grant owns no recorder, audio thread, media session or wake lock. */
    private inner class Waiting(private val grant: MediaProjection) : StreamingController.Sharing {
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        private val alarms = getSystemService(AlarmManager::class.java)
        private val expire = AlarmManager.OnAlarmListener {
            if (sharing === this && expired()) stop()
        }
        private var deadline: Long? = null

        fun begin() {
            controller.attach(this)
            scope.launch {
                settings.keepSharing.distinctUntilChanged().collect { duration ->
                    if (duration == null) {
                        stop()
                        return@collect
                    }
                    alarms.cancel(expire)
                    deadline = duration.seconds?.let { SystemClock.elapsedRealtime() + it * 1000 }
                    deadline?.let {
                        // An in-process listener needs no exact-alarm permission and does not wake the phone.
                        alarms.setExact(AlarmManager.ELAPSED_REALTIME, it, "AirTone sharing", expire, main)
                    }
                    controller.update(SessionState.Sharing(deadline))
                    notification.sharing(duration.seconds)
                }
            }
        }

        private fun expired() = deadline?.let { SystemClock.elapsedRealtime() >= it } == true

        override fun resume(receivers: List<Receiver>, source: CaptureSource): Boolean {
            if (expired()) {
                stop()
                return false
            }
            release()
            try {
                play(grant, receivers, source)
            } catch (e: Exception) {
                stop(failure(receivers.first(), e))
            }
            return true
        }

        fun release() {
            scope.cancel()
            alarms.cancel(expire)
            controller.detach(this)
            sharing = null
        }

        override fun stop() = stop(SessionState.Idle)
    }

    private fun finishPlayback() {
        val grant = projection
        if (grant == null || settings.currentKeepSharing() == null) {
            stop(SessionState.Idle)
            return
        }
        session?.release()
        session = null
        val waiting = Waiting(grant)
        sharing = waiting
        waiting.begin()
    }

    private fun releaseProjection() {
        sharing?.release()
        session?.release()
        session = null
        val grant = projection
        projection = null
        runCatching { grant?.stop() }
    }

    private fun stop(finalState: SessionState) {
        releaseProjection()
        controller.update(finalState)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    /** Runs [block] on the main thread if [owner] is still the current session. */
    private fun whileCurrent(owner: Session, block: () -> Unit) {
        main.post { if (session === owner) block() }
    }

    /** Everything one session owns. Built and released on the main thread. */
    private inner class Session(
        receivers: List<Receiver>,
        initialRecord: AudioRecord,
        private val capture: CaptureSession,
    ) : StreamingController.LiveSession {

        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        private val startedAtNanos = System.nanoTime()

        private val wakeLock = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKE_LOCK_TAG)
            .apply { setReferenceCounted(false) }

        /** Android 14+ turns this into low latency, honoured only with the screen on and AirTone in front. */
        private val wifiLock = getSystemService(WifiManager::class.java)
            .createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, WIFI_LOCK_TAG)
            .apply { setReferenceCounted(false) }

        // The first speaker sets the sample rate for the whole group.
        private val first = receivers.first()
        private val group: SinkGroup
        private val streamer: AudioStreamer
        private val factory: ReceiverSessionFactory
        private val speakers: SpeakerGroup
        private val health = SessionHealthMonitor(this@StreamingService, protocolLog, ::stats)
        private val volumeSession: RemoteVolumeSession
        private val stolenKeys: StolenVolumeKeyRedirect
        private val screenReceiver: BroadcastReceiver

        private val network: SessionNetworkMonitor

        init {
            val rate = first.preferredSampleRate
            val depth = settings.currentBufferDepth()
            group = SinkGroup(
                sampleRate = rate,
                latencyFrames = RtpClock.alignDown(depth.framesFor(rate)),
                // From the NTP clock, so a timestamp relates to wall time directly.
                startTimestamp = NtpTime.toRtpTimestamp(NtpTime.now(), rate),
                log = protocolLog.sinkFor(LogCategory.AUDIO),
            )
            streamer = AudioStreamer(
                record = initialRecord,
                group = group,
                captureSampleRate = capture.sampleRate,
                onError = { error ->
                    whileCurrent(this) {
                        Log.e(TAG, "capture failed", error)
                        stop(failedState(null, "Audio capture stopped unexpectedly.", error.toString()))
                    }
                },
                log = protocolLog.sinkFor(LogCategory.AUDIO),
            )
            factory = ReceiverSessionFactory(container, scope, vpnRoute, rate, phoneName) { capture.title }
            val discovery = ReconnectDiscovery(container.discovery, protocolLog.sinkFor(LogCategory.MDNS))
            speakers = SpeakerGroup(
                group = group,
                open = factory::open,
                resolve = discovery::resolve,
                explain = ::explain,
                reconnectWindow = { settings.reconnectWindow.first() },
                levelOf = { receiver ->
                    flow {
                        // A cold background start (Quick Settings tile) can race volume loading; wait briefly before handshake.
                        withTimeoutOrNull(VOLUME_SEED_TIMEOUT_MILLIS) { container.volumesSeeded.await() }
                        emitAll(controller.levelOf(receiver))
                    }
                },
                onEmpty = { state ->
                    whileCurrent(this) {
                        if (state == SessionState.Idle) finishPlayback() else stop(state)
                    }
                },
                log = protocolLog.sinkFor(LogCategory.NET),
                now = SystemClock::elapsedRealtime,
            )

            network = SessionNetworkMonitor(getSystemService(ConnectivityManager::class.java), main, speakers, protocolLog)
            volumeSession = RemoteVolumeSession(
                context = this@StreamingService,
                title = capture.title,
                label = "AirTone",
                initialLevel = controller.levelFor(first),
                onStopRequested = { whileCurrent(this) { stop(SessionState.Idle) } },
                onGroupDelta = controller::moveGroup,
            )
            screenReceiver = object : BroadcastReceiver() {
                override fun onReceive(context: Context?, intent: Intent?) = volumeSession.reassert()
            }
            stolenKeys = StolenVolumeKeyRedirect(
                context = this@StreamingService,
                // Read per press, so a grant given mid-session takes over at once.
                screenOnToo = { !VolumeKeyInterception.isEnabled(this@StreamingService) },
                forward = volumeSession::adjustFromKey,
                reassert = volumeSession::reassert,
                log = protocolLog.sinkFor(LogCategory.NET),
            )

            try {
                wakeLock.acquire()
                wifiLock.acquire()
                registerReceiver(
                    screenReceiver,
                    IntentFilter().apply {
                        addAction(Intent.ACTION_SCREEN_OFF)
                        addAction(Intent.ACTION_SCREEN_ON)
                        addAction(Intent.ACTION_USER_PRESENT)
                    },
                )
                streamer.start()
                health.start()
                stolenKeys.start()
                stolenKeys.setSilencing(settings.currentSilenceThisPhone())
                scope.launch { settings.silenceThisPhone.collect(stolenKeys::setSilencing) }
                scope.launch { settings.receiverNicknames.collect(speakers::updateNicknames) }
                receivers.forEach(speakers::add)
                publishWhileRunning()
                scope.launch { discovery.watch(speakers) }
                network.start()
                controller.attach(this)
                Log.i(TAG, "streaming to ${first.displayName} at ${capture.sampleRate}Hz")
            } catch (e: Exception) {
                release()
                throw e
            }
        }

        // -- LiveSession, called on the main thread by the UI ------------------

        override fun add(receiver: Receiver) = speakers.add(receiver)

        override fun remove(id: String, ifFailed: Stage.Failed?) = speakers.remove(id, ifFailed)

        override fun switchProtocol(receiver: Receiver) {
            speakers.switchProtocol(receiver) { switched ->
                scope.launch {
                    if (switched) {
                        settings.setReceiverProtocol(receiver.id, receiver.protocol)
                    } else {
                        Toast.makeText(
                            this@StreamingService, "Couldn’t switch to ${receiver.protocol.label}.", Toast.LENGTH_SHORT,
                        ).show()
                    }
                }
            }
        }

        override fun moveTo(receiver: Receiver) = speakers.moveTo(receiver)

        override fun setDlnaOffset(id: String, millis: Int) = speakers.setDlnaOffset(id, millis)

        override fun adjustFromKey(direction: Int) = volumeSession.adjustFromKey(direction)

        override val prolongedSilence get() = streamer.prolongedSilence

        override fun playClicks() = streamer.playClicks()

        override fun health(): SessionHealth? = health.latest

        override fun disconnect() = finishPlayback()

        override fun stop() = stop(SessionState.Idle)

        /**
         * Captures [source] from now on under the same projection, so the
         * speakers keep playing: a new projection would need consent again. A
         * capture that won't start leaves the old one running.
         */
        override fun changeSource(source: CaptureSource): Boolean {
            val record = capture.startReplacement(source) ?: run {
                protocolLog.log(LogCategory.AUDIO, "could not change capture source")
                return false
            }
            streamer.replaceRecord(record)
            protocolLog.log(LogCategory.AUDIO, "capture source is now ${capture.title}")
            speakers.setSourceName(capture.title)
            volumeSession.updateTitle(capture.title)
            return true
        }

        override fun stats(): SessionStats {
            val drift = streamer.drift
            val target = speakers.latencyFrames
            return SessionStats(
                sampleRate = speakers.sampleRate,
                elapsedMillis = (System.nanoTime() - startedAtNanos) / 1_000_000,
                driftPpm = drift.correctionPpm,
                clockCorrectionMillis = drift.accumulatedCorrectionMillis,
                discontinuities = drift.discontinuities,
                framesCaptured = streamer.framesCaptured,
                capturePeak = streamer.lastPeak,
                targetLatencyFrames = target,
                // The held depth plus the drift controller's error.
                bufferOccupancyFrames = target + drift.errorFrames.toInt(),
                receivers = speakers.members.value.map(::receiverStats),
            )
        }

        // -- wiring --------------------------------------------------------------

        /** Publishes the session from one place: the list, the notification and the volume bar move together. */
        private fun publishWhileRunning() {
            scope.launch {
                speakers.members.collect { members ->
                    if (members.isEmpty()) return@collect
                    controller.update(SessionState.Active(members.map { it.status }, speakers.latencyFrames, speakers.sampleRate))
                    val alive = members.filter { it.stage !is Stage.Failed }
                    volumeSession.updateLabel(groupLabel(alive))
                    notification.update(alive)
                }
            }
            scope.launch {
                combine(controller.state.filterIsInstance<SessionState.Active>(), controller.volumeLevels) { active, levels ->
                    StreamingController.groupLevel(active, levels)
                }.distinctUntilChanged().collect(volumeSession::updateLevel)
            }
        }

        fun release() {
            controller.detach(this)
            scope.cancel()
            runCatching { unregisterReceiver(screenReceiver) }
            network.close()
            // Restores any rail-parked index while muted, then unmutes cleanly.
            stolenKeys.stop()
            volumeSession.release()
            // Before the speakers close, so the summary still has counters.
            health.stop()
            // The DLNA sessions stop their renderers before the stream goes.
            speakers.close(factory::close)
            streamer.stop()
            if (wifiLock.isHeld) runCatching { wifiLock.release() }
            if (wakeLock.isHeld) runCatching { wakeLock.release() }
        }
    }

    private fun explain(receiver: Receiver, cause: Throwable): Stage.Failed {
        val explained = RaopFailure.explain(receiver.displayName, cause, throughVpn = vpnRoute.carries(receiver.host))
        return Stage.Failed(
            message = explained.message,
            technicalDetail = cause.toString(),
            isBusy = cause is ReceiverBusyException || cause is ReceiverHungUpException,
            needsPassword = cause is AuthenticationException,
            fix = explained.fix,
        )
    }

    /** A start that can't go ahead, in words for the user. */
    private class CannotStart(message: String) : Exception(message)

    /** The whole session failed while starting. */
    private fun failure(receiver: Receiver, cause: Throwable): SessionState.Failed =
        if (cause is CannotStart) {
            failedState(receiver, cause.message!!, null)
        } else {
            failedState(receiver, "Could not start streaming.", cause.toString())
        }

    private fun failedState(receiver: Receiver?, message: String, detail: String?): SessionState.Failed {
        protocolLog.log(LogCategory.NET, "session failed: $message" + (detail?.let { " ($it)" } ?: ""))
        return SessionState.Failed(receiver, Stage.Failed(message, detail))
    }

    private fun receiverStats(member: SpeakerGroup.Member): ReceiverStats =
        member.session?.stats(member.receiver, member.reconnects, member.framesMissed) ?: ReceiverStats(
            receiver = member.receiver,
            codec = member.receiver.defaultCodec,
            packetsSent = 0L,
            bytesSent = 0L,
            reconnects = member.reconnects,
            framesDropped = member.framesMissed,
        )

    companion object {
        const val ACTION_START = "com.airtone.action.START"
        const val ACTION_STOP = "com.airtone.action.STOP"

        private const val TAG = "AirTone/service"
        private const val WAKE_LOCK_TAG = "AirTone::streaming"
        private const val WIFI_LOCK_TAG = "AirTone::wifi"
        private const val VOLUME_SEED_TIMEOUT_MILLIS = 1_000L

        /** What the system volume bar calls whatever is playing. */
        internal fun groupLabel(alive: List<SpeakerGroup.Member>): String = when (alive.size) {
            0 -> "AirTone"
            1 -> alive[0].receiver.displayName
            else -> "${alive.size} speakers"
        }
    }
}
