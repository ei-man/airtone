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
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioManager
import android.media.AudioRecord
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import androidx.core.content.IntentCompat
import com.airtone.AirToneApplication
import com.airtone.AppContainer
import com.airtone.MainActivity
import com.airtone.R
import com.airtone.audio.AudioStreamer
import com.airtone.capture.InstalledApps
import com.airtone.audio.SystemAudioCapture
import com.airtone.dlna.DlnaSession
import com.airtone.dlna.LiveWavServer
import com.airtone.log.LogCategory
import com.airtone.log.ProtocolLog
import com.airtone.model.Fix
import com.airtone.model.AirPlayVersion
import com.airtone.model.BufferDepth
import com.airtone.model.Protocol
import com.airtone.model.Receiver
import com.airtone.model.ReceiverSession
import com.airtone.model.ReceiverStats
import com.airtone.model.ReceiverStatus
import com.airtone.model.SessionState
import com.airtone.model.SessionStats
import com.airtone.protocol.AuthenticationException
import com.airtone.protocol.RaopFailure
import com.airtone.protocol.RaopSession
import com.airtone.protocol.ReceiverBusyException
import com.airtone.settings.AirToneSettings
import com.airtone.ui.switcher.SwitchReceiverActivity
import com.airtone.volumekeys.VolumeKeyInterception
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.locks.LockSupport
import kotlin.concurrent.thread
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Owns a streaming session for as long as it runs.
 *
 * The `mediaProjection` foreground service keeps capture alive with the screen
 * off; the partial wake lock keeps the CPU up for the audio thread in Doze.
 *
 * One session, several receivers: capture, resampler, drift lock and group
 * clock exist once, and per-speaker state lives on [ReceiverLink]. Receivers
 * join and leave under a capture that never stops (see [beginReconnect]).
 *
 * ### Locking
 *
 * The service monitor guards [links], [projection], [streamer],
 * [groupSampleRate], [sessionEpoch] and [pendingAdds]. **Never hold it across
 * a handshake, a socket send, `RaopSession.close()` or
 * `AudioStreamer.addSink`**: each can block for seconds and would stall every
 * other receiver.
 *
 * Lock order is service monitor → `AudioStreamer.sinkLock`. Callbacks from
 * audio threads only queue onto [linkExecutor], which also serialises link
 * transitions against each other.
 */
class StreamingService : Service() {

    /** In the order added, so the list on screen doesn't reshuffle when one blips. */
    private val links = LinkedHashMap<String, ReceiverLink>()

    /**
     * Receivers asked for before the first link is up, when the group's clock
     * and depth don't exist yet. Drained by [drainPendingAdds].
     */
    private val pendingAdds = ArrayList<Receiver>()

    private var streamer: AudioStreamer? = null
    /** One HTTP server for every DLNA renderer in the session; built on the first. */
    private var wavServer: LiveWavServer? = null
    private var projection: MediaProjection? = null
    private var projectionCallback: MediaProjection.Callback? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var volumeSession: RemoteVolumeSession? = null
    private var stolenKeys: StolenVolumeKeyRedirect? = null
    /** Android 14+ turns HIGH_PERF into low latency, honoured only with the screen on and AirTone in front. */
    private var wifiLock: WifiManager.WifiLock? = null

    /** Shown in the media notification: "All audio" or the captured app's name. */
    @Volatile
    private var captureTitle: String = ALL_AUDIO

    /** What the speakers show as playing; the name set under Settings > About phone. */
    private val phoneName: String by lazy {
        Settings.Global.getString(contentResolver, Settings.Global.DEVICE_NAME)
            ?.takeIf { it.isNotBlank() } ?: Build.MODEL
    }
    private var health: SessionHealthMonitor? = null

    /** Fixed by the first receiver. One resampler, so another rate is refused. */
    private var groupSampleRate = 0

    @Volatile
    private var bufferDepth: BufferDepth = BufferDepth.DEFAULT

    /** Wall time the session began, so elapsed survives a reconnect. */
    private var sessionStartedAtNanos = 0L

    /**
     * Serialises link transitions off the audio thread, so two receivers failing
     * at once don't reconnect against each other's view of the group.
     */
    private val linkExecutor: ExecutorService =
        Executors.newSingleThreadExecutor { runnable -> Thread(runnable, "airtone-link") }

    private val mainHandler = Handler(Looper.getMainLooper())

    /**
     * Keeps our media session in front for the volume keys
     * ([RemoteVolumeSession.reassert]). With the screen off, keys go by session
     * priority alone.
     */
    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            volumeSession?.reassert()
        }
    }
    private var screenReceiverRegistered = false

    /**
     * Bumped on every start and stop, and nothing else, so late results from an
     * earlier session (a handshake, projection callback or network watch) are
     * discarded.
     *
     * **Adding or removing a receiver must not bump it:** that would cancel the
     * projection callback and network watch the other receivers rely on. Whether
     * one handshake is still wanted is [isCurrent].
     */
    private var sessionEpoch = 0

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

    private val vpnRoute by lazy { VpnRoute(getSystemService(ConnectivityManager::class.java)) }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val receiverId = intent?.getStringExtra(EXTRA_RECEIVER_ID)
        when (intent?.action) {
            ACTION_START -> handleStart(intent)
            ACTION_ADD -> handleAdd(receiverId)
            ACTION_REMOVE -> handleRemove(receiverId)
            ACTION_SWITCH -> handleSwitch(receiverId)
            ACTION_STOP -> stopStreaming(SessionState.Idle)
            ACTION_SET_VOLUME -> applyVolume(receiverId, intent.getIntExtra(EXTRA_VOLUME_LEVEL, -1))
            ACTION_SET_DLNA_OFFSET -> applyDlnaOffset(receiverId, intent.getIntExtra(EXTRA_OFFSET_MILLIS, 0))
            ACTION_SET_SOURCE -> intent.getStringExtra(EXTRA_CAPTURE_PACKAGE).let { linkExecutor.execute { changeSource(it) } }
            else -> stopSelf()
        }
        // An action for a session that has gone: nothing to do, so don't linger.
        if (intent?.action != ACTION_START && !sessionExists()) stopSelf()
        return START_NOT_STICKY
    }

    @Synchronized
    private fun sessionExists(): Boolean = projection != null || links.isNotEmpty()

    /**
     * Whether a handshake in flight is still wanted. By reference: removing and
     * re-adding a receiver makes a new [ReceiverLink], so a late handshake for
     * the old one touches nothing.
     */
    @Synchronized
    private fun isCurrent(link: ReceiverLink): Boolean = !link.closed && links[link.id] === link

    // -- commands ------------------------------------------------------------

    @Synchronized
    private fun handleStart(intent: Intent) {
        val receiver = intent.getStringExtra(EXTRA_RECEIVER_ID)?.let { controller.claim(it) } ?: run {
            Log.w(TAG, "start requested with no receiver selected")
            // A duplicate start must not end the session the first one began.
            if (sessionExists()) return
            // Stopping a foreground-started service before startForeground() crashes.
            createNotificationChannel()
            runCatching {
                startForeground(
                    NOTIFICATION_ID,
                    buildNotification(),
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION,
                )
            }.onFailure { Log.w(TAG, "could not enter the foreground to stop", it) }
            stopStreaming(SessionState.Idle)
            return
        }

        // A new MediaProjection revokes the old one, whose AudioRecord then
        // fails every read: release the previous session first.
        releaseSession()
        val epoch = ++sessionEpoch

        val link = ReceiverLink(receiver, controller.levelFor(receiver.id)).also { links[receiver.id] = it }

        // The projection is only handed to a foreground service.
        createNotificationChannel()
        startForeground(
            NOTIFICATION_ID,
            buildNotification(),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION,
        )

        val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, 0)
        val resultData: Intent? = IntentCompat.getParcelableExtra(intent, EXTRA_RESULT_DATA, Intent::class.java)
        if (resultData == null) {
            failSession(receiver, "Not started: Android's recording prompt was declined.")
            return
        }

        val capturePackage = intent.getStringExtra(EXTRA_CAPTURE_PACKAGE)
        val captureUid = capturePackage?.let { name ->
            uidOf(name) ?: run {
                failSession(receiver, "The app you chose to stream is no longer installed")
                return
            }
        }
        captureTitle = capturePackage?.let { InstalledApps.labelOf(this, it) } ?: ALL_AUDIO

        acquireWakeLock()

        thread(name = connectThreadName(link)) {
            startSession(link, resultCode, resultData, epoch, captureUid)
        }
    }

    /** Adds a receiver to what is already playing, reusing the capture grant. */
    @Synchronized
    private fun handleAdd(id: String?) {
        val receiver = id?.let { controller.claim(it) } ?: return
        addNow(receiver)
    }

    @Synchronized
    private fun addNow(receiver: Receiver) {
        // `links` too: the grant arrives on the connect thread, and an add
        // during the first handshake belongs in the queue below.
        if (projection == null && links.isEmpty()) {
            Log.w(TAG, "add requested with no session to join")
            return
        }

        val existing = links[receiver.id]
        // A failed row is replaced ("Try again"); a live one is left alone.
        if (existing != null && existing.isAlive) return

        // A joiner needs the group's clock and depth, set by the first link.
        if (streamer == null) {
            pendingAdds += receiver
            return
        }

        // Checked before paying for a handshake (addSink enforces it too), and
        // shown as a failed row so the tap visibly does something.
        if (!receiver.canStreamAt(groupSampleRate)) {
            addAsFailed(
                receiver,
                "Cannot play at the same time as the others",
                "receiver wants ${receiver.preferredSampleRate}Hz; " +
                    "the group streams at ${groupSampleRate}Hz",
            )
            return
        }

        existing?.let { stale ->
            stale.closed = true
            linkExecutor.execute { stale.release() }
        }
        val link = ReceiverLink(receiver, controller.levelFor(receiver.id)).also { links[receiver.id] = it }
        thread(name = connectThreadName(link)) { connectLink(link) }
        publish()
        updateNotification()
    }

    /** Lists a receiver that cannot join, so the row can say why. */
    @Synchronized
    private fun addAsFailed(receiver: Receiver, message: String, technicalDetail: String?) {
        val link = ReceiverLink(receiver, controller.levelFor(receiver.id)).also { links[receiver.id] = it }
        link.stage = ReceiverStatus.Stage.Failed(message, technicalDetail)
        protocolLog.log(
            LogCategory.NET,
            "${receiver.displayName} cannot join: $message" +
                (technicalDetail?.let { " ($it)" } ?: ""),
        )
        publish()
        updateNotification()
    }

    private fun handleRemove(id: String?) {
        if (id == null) return
        var removed = false
        synchronized(this) {
            links[id]?.let { link ->
                detachLocked(link)
                removed = true
            }
        }
        if (!removed) return
        publish()
        updateNotification()
        endSessionIfNoLinkAlive()
    }

    /**
     * Moves the whole session to one receiver, reusing the capture grant.
     *
     * **Adds first, then drops the rest.** Removing first leaves no link alive,
     * which ends the session and releases the grant, and since Android 14 a
     * background service can't get another: consent needs an activity.
     */
    private fun handleSwitch(id: String?) {
        synchronized(this) {
            // Keeps the destination playing if it is already in the group.
            val doomed = links.values.filter { it.id != id }
            // Before the group exists, a switch replaces queued picks too.
            pendingAdds.removeAll { it.id != id }
            handleAdd(id)
            doomed.forEach { detachLocked(it) }
        }
        publish()
        updateNotification()
        endSessionIfNoLinkAlive()
    }

    /**
     * Takes one link out of the session. Requires the service monitor, and
     * closes nothing itself: the actual teardown blocks and is queued.
     */
    private fun detachLocked(link: ReceiverLink) {
        links.remove(link.id)
        link.closed = true
        link.reconnecting = false
        link.wakeReconnect()
        // Out of the fan-out before closing: a closed session left in it takes
        // a send error per packet.
        link.session?.let { session -> streamer?.let { runCatching { it.removeSink(session) } } }
        linkExecutor.execute { link.release() }
    }

    /**
     * Connects the receivers that were asked for before there was a group to
     * add them to. Runs once the first link is up and the group clock exists.
     */
    private fun drainPendingAdds() {
        val queued = synchronized(this) {
            if (pendingAdds.isEmpty()) return
            pendingAdds.toList().also { pendingAdds.clear() }
        }
        queued.forEach { addNow(it) }
    }

    // -- connecting ----------------------------------------------------------

    /**
     * Everything a session owns, plus its first link.
     *
     * Order matters: the first receiver's `open()` anchors the RTP clock and
     * primes to `anchor + depth` **before** the streamer exists, because the
     * streamer adopts both as the group's.
     */
    private fun startSession(
        requested: ReceiverLink,
        resultCode: Int,
        resultData: Intent,
        epoch: Int,
        captureUid: Int?,
    ) {
        var link = requested
        var opened: ReceiverSession? = null
        try {
            val manager = getSystemService(MediaProjectionManager::class.java)
            val mediaProjection = manager.getMediaProjection(resultCode, resultData)
                ?: throw IllegalStateException("Screen capture permission was refused")

            // Required before use, and how a revoke is heard. Checks the epoch,
            // so revoking a superseded projection can't stop a newer one.
            val callback = object : MediaProjection.Callback() {
                override fun onStop() {
                    if (sessionEpoch != epoch) return
                    Log.i(TAG, "media projection revoked")
                    stopStreaming(SessionState.Idle)
                }
            }
            mediaProjection.registerCallback(callback, mainHandler)
            val wanted = synchronized(this) {
                (sessionEpoch == epoch).also { current ->
                    if (current) {
                        projection = mediaProjection
                        projectionCallback = callback
                    }
                }
            }
            if (!wanted) {
                // Stopped while redeeming the grant: the release already ran.
                runCatching { mediaProjection.unregisterCallback(callback) }
                runCatching { mediaProjection.stop() }
                return
            }

            // Off the main thread: DataStore's first read touches disk.
            bufferDepth = settings.blockingRead(settings.bufferDepth)
            val silenceThisPhone = settings.blockingRead(settings.silenceThisPhone)

            var captureRate = 0
            var phoneMediaIndex = 0
            // No group arguments: this session defines them. A switch during the
            // handshake queues a replacement, which becomes the first receiver.
            connecting@ while (true) {
                var first: ReceiverSession
                while (true) {
                    val attempt = runCatching { openSession(link, link.receiver) }
                    val next = replacementFor(link, epoch)
                    if (next == null) {
                        first = attempt.getOrThrow()
                        break
                    }
                    attempt.getOrNull()?.let { superseded -> linkExecutor.execute { superseded.close() } }
                    protocolLog.log(
                        LogCategory.NET,
                        "${link.receiver.displayName} was replaced while connecting; " +
                            "starting with ${next.receiver.displayName}",
                    )
                    link = next
                    publish()
                    updateNotification()
                }
                opened = first
                sessionStartedAtNanos = System.nanoTime()

                captureRate = deviceMixSampleRate()
                val record = SystemAudioCapture.create(mediaProjection, captureRate, captureUid)
                if (record.state != AudioRecord.STATE_INITIALIZED) {
                    record.release()
                    throw IllegalStateException("Could not initialise audio capture")
                }

                val rate = first.sampleRate
                val newStreamer = AudioStreamer(
                    record = record,
                    firstSink = first,
                    captureSampleRate = captureRate,
                    outputSampleRate = rate,
                    onError = { error ->
                        // Capture dying ends the session. Queued: this is the audio thread.
                        linkExecutor.execute {
                            if (sessionEpoch == epoch) {
                                Log.e(TAG, "streaming failed", error)
                                failSession(error)
                            }
                        }
                    },
                    log = protocolLog.sinkFor(LogCategory.AUDIO),
                )

                // Read before muting: a muted stream reports its volume as 0.
                phoneMediaIndex = getSystemService(AudioManager::class.java)
                    .getStreamVolume(AudioManager.STREAM_MUSIC)

                // The user may have stopped or dropped this receiver during the
                // handshake. Adopt everything under the check's lock, or a stop in
                // between would leave the phone muted and the locks held.
                var adopted = false
                synchronized(this) {
                    if (sessionEpoch == epoch && isCurrent(link)) {
                        adoptLocked(link, first)
                        streamer = newStreamer
                        groupSampleRate = rate
                        newStreamer.start()

                        // Polled, so a closed stats screen costs nothing. Reads the
                        // service's fields, so it follows the session across reconnects.
                        controller.statsSource = { currentStats() }

                        installNetworkWatch(epoch)

                        wifiLock = getSystemService(WifiManager::class.java)
                            .createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, WIFI_LOCK_TAG)
                            .apply { setReferenceCounted(false); acquire() }
                        health = SessionHealthMonitor(
                            context = this,
                            log = protocolLog,
                            stats = { controller.stats() },
                        ).also {
                            it.start()
                            controller.healthSource = { it.latest }
                        }

                        if (silenceThisPhone) {
                            silencer.silence()
                            silencedLocalPlayback = true
                        }
                        adopted = true
                    }
                }
                if (adopted) break@connecting

                Log.i(TAG, "discarding superseded session to ${link.receiver.displayName}")
                newStreamer.stop()
                opened = null
                first.close()
                val next = replacementFor(link, epoch)
                if (next == null) {
                    // Removed while connecting, with nothing queued in its place.
                    synchronized(this) { if (sessionEpoch == epoch) stopStreaming(SessionState.Idle) }
                    return
                }
                link = next
                publish()
                updateNotification()
            }

            // On the main thread: MediaSession needs a Looper.
            val label = groupLabel()
            val level = groupMeanLevel()
            mainHandler.post {
                // Under the monitor, like the release, so a stop can't land in between.
                synchronized(this) {
                    if (sessionEpoch != epoch) return@post
                    volumeSession = RemoteVolumeSession(
                        context = this,
                        title = captureTitle,
                        label = label,
                        initialLevel = level,
                        onStopRequested = { stopStreaming(SessionState.Idle) },
                        onGroupDelta = { delta -> applyGroupDelta(delta) },
                    )
                    // The foss key filter drives the same session as the media buttons.
                    controller.volumeKeyAdjust = { direction -> volumeSession?.adjustFromKey(direction) }
                    registerScreenReceiver()
                    stolenKeys = StolenVolumeKeyRedirect(
                        context = this,
                        silencing = { silencedLocalPlayback },
                        indexBeforeMuting = phoneMediaIndex,
                        // Read per press, so a grant given mid-session takes over at once.
                        screenOnToo = { !VolumeKeyInterception.isEnabled(this) },
                        forward = { direction -> volumeSession?.adjustFromKey(direction) },
                        reassert = { volumeSession?.reassert() },
                        log = protocolLog.sinkFor(LogCategory.NET),
                    ).also { it.start() }
                }
            }

            publish()
            updateNotification()
            Log.i(TAG, "streaming to ${link.receiver.displayName} at ${captureRate}Hz")

            drainPendingAdds()
        } catch (e: ReceiverBusyException) {
            opened?.close()
            failFirstLink(link, epoch, e, busy = true)
        } catch (e: AuthenticationException) {
            opened?.close()
            failFirstLink(link, epoch, e, needsPassword = true)
        } catch (e: Exception) {
            opened?.close()
            Log.e(TAG, "could not start session", e)
            failFirstLink(link, epoch, e)
        }
    }

    /**
     * The receiver to open instead of [link] when a switch replaced it before
     * there was a group, or null to carry on with it.
     */
    @Synchronized
    private fun replacementFor(link: ReceiverLink, epoch: Int): ReceiverLink? {
        if (sessionEpoch != epoch || isCurrent(link)) return null
        val receiver = pendingAdds.removeFirstOrNull() ?: return null
        return ReceiverLink(receiver, controller.levelFor(receiver.id)).also { links[receiver.id] = it }
    }

    /**
     * Ends the session over its first receiver failing, unless the user has
     * already left it.
     */
    @Synchronized
    private fun failFirstLink(
        link: ReceiverLink,
        epoch: Int,
        cause: Exception,
        busy: Boolean = false,
        needsPassword: Boolean = false,
    ) {
        when {
            sessionEpoch != epoch -> protocolLog.log(
                LogCategory.NET,
                "${link.receiver.displayName} failed after its session ended: ${cause.message}",
            )
            // Removed while connecting, with nothing queued in its place.
            !isCurrent(link) -> stopStreaming(SessionState.Idle)
            else -> failSession(link.receiver, cause, busy = busy, needsPassword = needsPassword)
        }
    }

    /**
     * One more receiver joining a running session. Session-scoped things
     * (capture, network watch, Wi-Fi lock, health monitor) are [startSession]'s.
     */
    private fun connectLink(link: ReceiverLink) {
        var opened: ReceiverSession? = null
        try {
            val fresh = openSession(link, link.receiver)
            opened = fresh

            val active = synchronized(this) { if (isCurrent(link)) streamer else null }
                ?: throw IllegalStateException("the session ended while connecting")

            // Never under the monitor: addSink can block.
            active.addSink(fresh)

            var adopted = false
            synchronized(this) {
                if (isCurrent(link)) {
                    adoptLocked(link, fresh)
                    adopted = true
                }
            }
            if (!adopted) {
                runCatching { active.removeSink(fresh) }
                fresh.close()
                return
            }

            protocolLog.log(
                LogCategory.NET,
                "${link.receiver.displayName} joined the session as ${link.receiver.defaultCodec.displayName}" +
                    (link.airPlayVersion?.let { " over AirPlay $it" } ?: ""),
            )
            publish()
            updateNotification()
        } catch (e: ReceiverBusyException) {
            opened?.close()
            failLink(link, e, busy = true)
        } catch (e: AuthenticationException) {
            opened?.close()
            failLink(link, e, needsPassword = true)
        } catch (e: Exception) {
            opened?.close()
            Log.w(TAG, "could not add ${link.receiver.displayName}", e)
            failLink(link, e)
        }
    }

    /** Records a freshly opened session on its link. Requires the monitor. */
    private fun adoptLocked(link: ReceiverLink, session: ReceiverSession) {
        link.session = session
        link.airPlayVersion = (session as? RaopSession)?.protocolVersion
        link.adoptVolume(session)
        link.reconnecting = false
        link.stage = ReceiverStatus.Stage.Streaming
        link.failureBeforeAdoption?.let { (reporter, cause) ->
            link.failureBeforeAdoption = null
            if (reporter === session) linkExecutor.execute { beginReconnect(link, cause, reporter) }
        }
    }

    /**
     * Builds and opens one session, wired to report a dead link.
     *
     * The group's clock and depth go together or not at all: a receiver with
     * its own depth would play the same frame at a different instant, an echo.
     * No streamer means this is the first link, which defines the group.
     */
    private fun openSession(
        link: ReceiverLink,
        target: Receiver,
    ): ReceiverSession {
        if (vpnRoute.carries(target.host)) {
            protocolLog.log(LogCategory.NET, "${target.displayName} at ${target.host} is routed through a VPN")
        }
        // Read under the monitor, used unlocked: open() is a full handshake.
        val group = synchronized(this) { streamer }
        // Set as soon as the session exists; it can only report once open.
        var reporter: ReceiverSession? = null
        if (target.protocol == Protocol.DLNA) {
            val server = synchronized(this) {
                wavServer ?: LiveWavServer(protocolLog.sinkFor(LogCategory.HTTP)).also { wavServer = it }
            }
            return DlnaSession(
                receiver = target,
                server = server,
                sampleRate = group?.outputSampleRate ?: target.preferredSampleRate,
                log = protocolLog,
                bufferDepth = bufferDepth,
                initialOffsetMillis = settings.blockingRead(settings.dlnaOffsetFor(target.id)),
                onLinkFailure = { cause -> linkExecutor.execute { beginReconnect(link, cause, reporter) } },
                title = phoneName,
                album = captureTitle,
            ).also {
                reporter = it
                it.open(
                    groupTimestamp = group?.groupTimestamp,
                    groupLatencyFrames = group?.groupLatencyFrames,
                    initialVolumeLevel = controller.levelFor(target.id),
                )
            }
        }
        val preference = settings.blockingRead(settings.airPlayVersion)
        val airPlayVersion = if (preference == AirPlayVersion.AUTOMATIC &&
            settings.blockingRead(settings.airPlay1OnlyFor(target.id))
        ) {
            AirPlayVersion.AIRPLAY_1
        } else {
            preference
        }
        return RaopSession(
            receiver = target,
            // Read per attempt, so a reconnect uses a password entered since.
            password = container.passwords.blockingGet(target.id),
            log = protocolLog,
            bufferDepth = bufferDepth,
            onLinkFailure = { cause -> linkExecutor.execute { beginReconnect(link, cause, reporter) } },
            airPlayVersion = airPlayVersion,
            senderName = phoneName,
            sourceName = captureTitle,
        ).also {
            reporter = it
            it.open(
                groupTimestamp = group?.groupTimestamp,
                groupLatencyFrames = group?.groupLatencyFrames,
                initialVolumeLevel = controller.levelFor(target.id),
            )
            it.airPlay2FallbackReason?.let { reason ->
                runBlocking { settings.setAirPlay1Only(target.id) }
                protocolLog.log(
                    LogCategory.NET,
                    "${target.displayName} fell back to AirPlay 1 ($reason); " +
                        "staying on AirPlay 1 for it until the AirPlay setting changes",
                )
            }
        }
    }

    // -- reconnection --------------------------------------------------------

    /**
     * Rebuilds one receiver's link without stopping capture.
     *
     * Capture can't stop: since Android 14 every `MediaProjection` needs fresh
     * consent from an activity, which a background service can't start. So the
     * `AudioRecord` runs on, this receiver's session is replaced, and the others
     * keep playing. The receiver is re-resolved first, as its address may have
     * changed.
     */
    private fun beginReconnect(link: ReceiverLink, cause: Throwable, reporter: ReceiverSession? = null) {
        synchronized(this) {
            if (!isCurrent(link)) return
            val session = link.session
            if (link.reconnecting || session == null) {
                // Still in its handshake: nothing to rebuild, and a loop would
                // race the connect thread. An opened, not yet adopted session
                // reports only once, so adoption acts on the kept report.
                if (reporter != null && reporter !== session) link.failureBeforeAdoption = reporter to cause
                return
            }
            // A session this link has already replaced.
            if (reporter != null && reporter !== session) return
            val active = streamer ?: return

            link.reconnecting = true
            // Frames it misses are counted and dropped: replaying them would
            // leave it permanently behind the others.
            link.noteDetached(active.removeSink(session))
            link.stage = ReceiverStatus.Stage.Reconnecting(attempt = link.reconnects + 1)
            link.reconnectThread = thread(name = "airtone-reconnect-${link.id.takeLast(8)}") {
                reconnectLoop(link)
            }
        }

        protocolLog.log(
            LogCategory.NET,
            "reconnecting to ${link.receiver.displayName}: ${cause.message}",
        )
        publish()
        updateNotification()
    }

    private fun reconnectLoop(link: ReceiverLink) {
        // From when the link died: closing the dead session can take a TEARDOWN timeout.
        val window = settings.blockingRead(settings.reconnectWindow)
        val deadline = window.seconds?.let { SystemClock.elapsedRealtime() + it * 1_000L }
        if (deadline != null) {
            val shown = synchronized(this) {
                val stage = link.stage as? ReceiverStatus.Stage.Reconnecting
                if (isCurrent(link) && stage != null) link.stage = stage.copy(givesUpAt = deadline)
                stage != null
            }
            if (shown) publish()
        }

        // Free the dead session's sockets first; its TEARDOWN failing is expected.
        runCatching { link.session?.close() }
        link.session = null

        var backoffMillis = RECONNECT_BACKOFF_START_MILLIS
        var attempt = 0

        while (isCurrent(link) && (deadline == null || SystemClock.elapsedRealtime() < deadline)) {
            attempt++
            var target = link.receiver
            var fresh: ReceiverSession? = null
            try {
                target = resolveReceiver(link.receiver)
                fresh = openSession(link, target)
                val active = synchronized(this) { if (isCurrent(link)) streamer else null }
                    ?: throw IllegalStateException("the session ended while reconnecting")
                // Outside the monitor. Returns the timestamp it joined at, so
                // the gap counted is exact.
                link.noteRejoined(active.addSink(fresh))
            } catch (e: Exception) {
                fresh?.let { runCatching { it.close() } }
                fresh = null
                protocolLog.log(
                    LogCategory.NET,
                    "reconnect attempt $attempt failed: ${e.message}; " +
                        "retrying in ${backoffMillis}ms",
                )
            }

            if (fresh != null) {
                var adopted = false
                synchronized(this) {
                    if (isCurrent(link)) {
                        link.receiver = target
                        link.reconnects++
                        adoptLocked(link, fresh)
                        adopted = true
                    }
                }
                if (!adopted) {
                    synchronized(this) { streamer }?.let { runCatching { it.removeSink(fresh) } }
                    fresh.close()
                    return
                }
                protocolLog.log(
                    LogCategory.NET,
                    "reconnected to ${target.displayName} at ${target.host} " +
                        "after $attempt attempt(s); reconnect #${link.reconnects}",
                )
                publish()
                updateNotification()
                return
            }

            // Park, not sleep + interrupt(): an interrupt inside runBlocking
            // surfaces as an uncaught InterruptedException and kills the process.
            // An unpark mid-attempt makes the next wait return at once.
            LockSupport.parkNanos(link, backoffMillis * 1_000_000L)
            backoffMillis = (backoffMillis * 2).coerceAtMost(RECONNECT_BACKOFF_MAX_MILLIS)
        }

        if (!isCurrent(link)) return
        link.reconnecting = false
        protocolLog.log(
            LogCategory.NET,
            "giving up on ${link.receiver.displayName} after ${window.label}",
        )
        // This receiver alone. Whatever else is playing carries on.
        failLink(
            link,
            "Lost the connection to ${link.receiver.displayName}.",
            "gave up after ${window.label.lowercase()} and $attempt attempt(s)",
        )
    }

    /**
     * Looks the receiver up again, since a roam or DHCP renewal can move it.
     * Falls back to the address already known. A listing without the session's
     * protocol is skipped: taking it would quietly reconnect over the other one.
     */
    private fun resolveReceiver(previous: Receiver): Receiver = runBlocking {
        withTimeoutOrNull(RESOLVE_TIMEOUT_MILLIS) {
            container.discovery.receivers
                .mapNotNull { list ->
                    list.firstOrNull { it.id == previous.id && previous.protocol in it.protocols }
                }
                .first()
                .withProtocol(previous.preferredProtocol)
        } ?: previous.also {
            protocolLog.log(LogCategory.MDNS, "re-resolve timed out; reusing ${it.host}")
        }
    }

    /**
     * Starts reconnects once there is a network to reconnect over.
     *
     * Losing Wi-Fi or a changed local address counts as a link failure. Neither
     * reliably causes a send error (UDP keeps "sending" from a stale address,
     * and with mobile data packets leave over cellular), so otherwise only the
     * two-minute silence timeout would notice.
     */
    private fun installNetworkWatch(epoch: Int) {
        val manager = getSystemService(ConnectivityManager::class.java)
        var addresses: Set<String>? = null

        // Every link: the network went from under all of them.
        fun reconnectAttached(reason: String) {
            val attached = synchronized(this) {
                links.values.filter { it.isAlive && !it.reconnecting }
            }
            attached.forEach { link ->
                linkExecutor.execute { beginReconnect(link, IllegalStateException(reason)) }
            }
        }

        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                if (sessionEpoch != epoch) return
                protocolLog.log(LogCategory.NET, "network available")
                // Cuts short whatever is left of every current backoff.
                synchronized(this@StreamingService) {
                    links.values.forEach { if (it.reconnecting) it.wakeReconnect() }
                }
            }

            override fun onLost(network: Network) {
                if (sessionEpoch != epoch) return
                protocolLog.log(LogCategory.NET, "network lost")
                reconnectAttached("Wi-Fi network lost")
            }

            /**
             * IPv4 only: IPv6 privacy addresses rotate several times a day, and
             * each rotation would tear down a healthy session. A receiver reached
             * over IPv6 still has the keep-alive as a backstop.
             */
            override fun onLinkPropertiesChanged(network: Network, properties: LinkProperties) {
                if (sessionEpoch != epoch) return
                val current = properties.linkAddresses
                    .mapNotNull { it.address as? java.net.Inet4Address }
                    .mapNotNull { it.hostAddress }
                    .toSet()
                val previous = addresses
                addresses = current
                if (previous != null && previous != current) {
                    protocolLog.log(
                        LogCategory.NET,
                        "local IPv4 address changed $previous -> $current",
                    )
                    reconnectAttached("local address changed")
                }
            }
        }

        runCatching {
            // Wi-Fi transport, not INTERNET: a receiver on an isolated LAN is reachable.
            manager.registerNetworkCallback(
                NetworkRequest.Builder()
                    .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                    .build(),
                callback,
            )
            networkCallback = callback
        }.onFailure { Log.w(TAG, "could not watch the network", it) }
    }

    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    private fun removeNetworkWatch() {
        networkCallback?.let { callback ->
            runCatching {
                getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(callback)
            }
        }
        networkCallback = null
    }

    // -- failure -------------------------------------------------------------

    private fun failLink(
        link: ReceiverLink,
        cause: Throwable,
        busy: Boolean = false,
        needsPassword: Boolean = false,
    ) {
        val explained = RaopFailure.explain(
            link.receiver.displayName,
            cause,
            throughVpn = vpnRoute.carries(link.receiver.host),
        )
        failLink(
            link = link,
            message = explained.message,
            technicalDetail = cause.toString(),
            busy = busy,
            needsPassword = needsPassword,
            fix = explained.fix,
        )
    }

    /**
     * Marks one receiver failed and leaves the rest alone. The row stays so it
     * can say why; the session ends only if this was the last one alive.
     */
    private fun failLink(
        link: ReceiverLink,
        message: String,
        technicalDetail: String? = null,
        busy: Boolean = false,
        needsPassword: Boolean = false,
        fix: Fix? = null,
    ) {
        var failed = false
        synchronized(this) {
            if (links[link.id] === link) {
                link.stage = ReceiverStatus.Stage.Failed(message, technicalDetail, busy, needsPassword, fix)
                link.reconnecting = false
                link.session?.let { session ->
                    streamer?.let { runCatching { it.removeSink(session) } }
                }
                failed = true
            }
        }
        if (!failed) return

        protocolLog.log(
            LogCategory.NET,
            "${link.receiver.displayName} failed: $message" +
                (technicalDetail?.let { " ($it)" } ?: ""),
        )
        // Queued: release blocks, and this can run on the main thread.
        linkExecutor.execute { link.release() }
        publish()
        updateNotification()
        endSessionIfNoLinkAlive()
    }

    /**
     * Ends the whole session: capture itself died, so there is nothing left to
     * send to any receiver.
     */
    private fun failSession(cause: Throwable) {
        val receiver = synchronized(this) { links.values.firstOrNull()?.receiver }
        failSession(receiver, "Audio capture stopped unexpectedly.", cause.toString())
    }

    /**
     * Ends the whole session with a sentence the user can act on; the exception
     * goes to [SessionState.Failed.technicalDetail] and the log.
     *
     * Only for the session's own failures: the capture grant refused or revoked,
     * or the first receiver failing. A later receiver failing is [failLink].
     */
    private fun failSession(
        receiver: Receiver?,
        cause: Throwable,
        busy: Boolean = false,
        needsPassword: Boolean = false,
    ) {
        val explained = RaopFailure.explain(
            receiver?.displayName ?: "the receiver",
            cause,
            throughVpn = receiver?.let { vpnRoute.carries(it.host) } ?: false,
        )
        failSession(
            receiver = receiver,
            message = explained.message,
            technicalDetail = cause.toString(),
            busy = busy,
            needsPassword = needsPassword,
            fix = explained.fix,
        )
    }

    private fun failSession(
        receiver: Receiver?,
        message: String,
        technicalDetail: String? = null,
        busy: Boolean = false,
        needsPassword: Boolean = false,
        fix: Fix? = null,
    ) {
        protocolLog.log(
            LogCategory.NET,
            "session failed: $message" + (technicalDetail?.let { " ($it)" } ?: ""),
        )
        stopStreaming(
            SessionState.Failed(
                receiver = receiver,
                message = message,
                technicalDetail = technicalDetail,
                isBusy = busy,
                needsPassword = needsPassword,
                fix = fix,
            ),
        )
    }

    /**
     * Ends the session once no receiver is alive. Connecting and reconnecting
     * count as alive: ending under them would throw away a grant the background
     * can't get back. Called only at the end of a link transition.
     */
    private fun endSessionIfNoLinkAlive() {
        val terminal: SessionState = synchronized(this) {
            if (links.values.any { it.isAlive }) return
            // A switch before the group exists: the queued receiver takes over.
            if (streamer == null && pendingAdds.isNotEmpty()) return
            if (links.isEmpty()) {
                // Nothing was ever started, or it has already been torn down.
                if (streamer == null && projection == null) return
                SessionState.Idle
            } else {
                mostActionableFailure()
            }
        }
        stopStreaming(terminal)
    }

    /**
     * The failure to show when every receiver failed: password over busy over
     * the latest, as the retry paths key off those flags. Requires the monitor.
     */
    private fun mostActionableFailure(): SessionState.Failed {
        val failures = links.values.mapNotNull { link ->
            (link.stage as? ReceiverStatus.Stage.Failed)?.let { link.receiver to it }
        }
        val (receiver, failure) = failures.firstOrNull { it.second.needsPassword }
            ?: failures.firstOrNull { it.second.isBusy }
            ?: failures.last()
        return SessionState.Failed(
            receiver = receiver,
            message = failure.message,
            technicalDetail = failure.technicalDetail,
            isBusy = failure.isBusy,
            needsPassword = failure.needsPassword,
            fix = failure.fix,
        )
    }

    // -- publishing ----------------------------------------------------------

    /**
     * Publishes the whole session's state from one place: one link changing
     * moves the banner, volume map and volume bar label together.
     */
    private fun publish() {
        val statuses = ArrayList<ReceiverStatus>()
        val levels = LinkedHashMap<String, Int>()
        var depth: Int? = null
        var rate = 0
        synchronized(this) {
            links.values.forEach {
                statuses += ReceiverStatus(it.receiver, it.stage)
                if (it.isAlive) levels[it.id] = it.volumeLevel
            }
            depth = streamer?.groupLatencyFrames
            rate = groupSampleRate
        }
        // An empty session is terminal, and whoever emptied it publishes that.
        if (statuses.isEmpty()) return

        controller.update(SessionState.Active(statuses, depth, rate))
        controller.reportVolumes(levels)

        val label = groupLabel()
        val mean = if (levels.isEmpty()) 0 else levels.values.sum() / levels.size
        mainHandler.post {
            volumeSession?.updateLabel(label)
            volumeSession?.updateLevel(mean)
        }
    }

    /** What the system volume bar calls whatever is playing. */
    private fun groupLabel(): String {
        val names = synchronized(this) { links.values.filter { it.isAlive }.map { it.receiver.displayName } }
        return when (names.size) {
            0 -> "AirTone"
            1 -> names[0]
            else -> "${names.size} speakers"
        }
    }

    // -- volume --------------------------------------------------------------

    /** An absolute level for one receiver, from the in-app slider. */
    private fun applyVolume(id: String?, level: Int) {
        if (level < 0 || id == null) return
        // Under the monitor, like adoption, so a level set mid-handshake isn't lost.
        synchronized(this) { links[id]?.submitVolume(level) } ?: return
        publish()
    }

    /** Not saved: a reconnect goes back to the setting. */
    private fun applyDlnaOffset(id: String?, millis: Int) {
        synchronized(this) { (links[id]?.session as? DlnaSession)?.offsetMillis = millis }
    }

    /**
     * Moves every receiver by [delta], from the volume keys. Each clamps at its
     * own limit, so the balance holds everywhere except at the limits.
     */
    private fun applyGroupDelta(delta: Int) {
        if (delta == 0) return
        synchronized(this) {
            links.values.filter { it.isAlive }.forEach { it.submitVolume(it.volumeLevel + delta) }
        }
        publish()
    }

    /** The level the system volume bar shows for the group. */
    private fun groupMeanLevel(): Int {
        val levels = synchronized(this) { links.values.filter { it.isAlive }.map { it.volumeLevel } }
        return if (levels.isEmpty()) 0 else levels.sum() / levels.size
    }

    // -- stats ---------------------------------------------------------------

    private fun currentStats(): SessionStats {
        var capture: AudioStreamer? = null
        var rate = 0
        var members: List<ReceiverLink> = emptyList()
        synchronized(this) {
            capture = streamer
            rate = groupSampleRate
            members = links.values.toList()
        }
        val drift = capture?.drift
        val target = capture?.groupLatencyFrames ?: 0
        return SessionStats(
            sampleRate = rate,
            elapsedMillis = (System.nanoTime() - sessionStartedAtNanos) / 1_000_000,
            driftPpm = drift?.correctionPpm ?: 0.0,
            clockCorrectionMillis = drift?.accumulatedCorrectionMillis ?: 0.0,
            discontinuities = drift?.discontinuities ?: 0,
            framesCaptured = capture?.framesCaptured ?: 0L,
            capturePeak = capture?.lastPeak ?: 0f,
            targetLatencyFrames = target,
            // The held depth plus the drift controller's error.
            bufferOccupancyFrames = target + (drift?.errorFrames ?: 0.0).toInt(),
            receivers = members.map { receiverStats(it) },
        )
    }

    private fun receiverStats(link: ReceiverLink): ReceiverStats {
        val any = link.session
        val session = any as? RaopSession
        return ReceiverStats(
            receiver = link.receiver,
            codec = link.receiver.defaultCodec,
            airPlayVersion = link.airPlayVersion,
            packetsSent = any?.packetsSent ?: 0L,
            bytesSent = any?.bytesSent ?: 0L,
            syncsSent = session?.syncsSent ?: 0L,
            timingRequests = session?.timingRequests ?: 0L,
            resendRequests = session?.resendRequests ?: 0L,
            packetsResent = session?.packetsResent ?: 0L,
            resendMisses = session?.resendMisses ?: 0L,
            advertisedLatencyFrames = session?.advertisedLatencyFrames,
            reconnects = link.reconnects,
            // What this speaker missed, from the group clock.
            framesDropped = link.framesDropped,
            roundTripMillis = session?.roundTripMillis,
            controlChannelDegraded = session?.controlChannelDegraded ?: false,
        )
    }

    // -- lifecycle -----------------------------------------------------------

    private fun registerScreenReceiver() {
        if (screenReceiverRegistered) return
        registerReceiver(
            screenReceiver,
            IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_OFF)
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
     * Releases everything the session owns but leaves the service running.
     * Add, remove and switch reuse the grant, so anything reaching here is done
     * with capture.
     */
    private fun releaseSession() {
        unregisterScreenReceiver()
        // Restores the media index it may have moved; order against the unmute doesn't matter.
        stolenKeys?.let { redirect -> mainHandler.post { redirect.stop() } }
        stolenKeys = null
        removeNetworkWatch()
        // Before the sessions close, so the summary still has counters.
        health?.stop()
        health = null
        wifiLock?.let { if (it.isHeld) runCatching { it.release() } }
        wifiLock = null
        if (silencedLocalPlayback) {
            silencer.restore()
            silencedLocalPlayback = false
        }
        controller.volumeKeyAdjust = null
        controller.statsSource = null
        controller.healthSource = null
        // Released on the thread it was created on; MediaSession wants a Looper.
        volumeSession?.let { session -> mainHandler.post { session.release() } }
        volumeSession = null
        streamer?.stop()
        streamer = null
        groupSampleRate = 0
        pendingAdds.clear()
        val server = wavServer
        wavServer = null

        val doomed = links.values.toList()
        links.clear()
        doomed.forEach {
            it.closed = true
            it.reconnecting = false
            it.wakeReconnect()
        }
        // **Never inline.** close() sends TEARDOWN under rtspLock, which a wedged
        // keep-alive can hold for 10 s, and this runs on the main thread.
        if (doomed.isNotEmpty() || server != null) {
            linkExecutor.execute {
                doomed.forEach { it.release() }
                server?.close()
            }
        }

        projection?.let { active ->
            projectionCallback?.let { runCatching { active.unregisterCallback(it) } }
            runCatching { active.stop() }
        }
        projection = null
        projectionCallback = null
    }

    @Synchronized
    private fun stopStreaming(finalState: SessionState) {
        // Nothing in flight should be able to revive the session afterwards.
        sessionEpoch++
        releaseSession()
        releaseWakeLock()

        controller.update(finalState)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        synchronized(this) {
            // Only when destroyed with a session still up, which bypassed
            // stopStreaming and so never told the UI it ended.
            if (sessionExists()) controller.update(SessionState.Idle)
            releaseSession()
        }
        releaseWakeLock()
        // shutdown(), not shutdownNow(): the queue holds the releases just
        // enqueued above, and they are the last chance to send TEARDOWN.
        linkExecutor.shutdown()
        super.onDestroy()
    }

    // -- platform plumbing ---------------------------------------------------

    private fun connectThreadName(link: ReceiverLink) = "airtone-connect-${link.id.takeLast(8)}"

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

    /**
     * Captures [capturePackage] (null: the whole mix) from now on, under the
     * same projection, so the receivers keep playing. A new capture that won't
     * start leaves the old one running.
     */
    private fun changeSource(capturePackage: String?) {
        val (mediaProjection, active) = synchronized(this) { projection to streamer }
        if (mediaProjection == null || active == null) return
        val uid = capturePackage?.let { uidOf(it) ?: return }
        val record = try {
            SystemAudioCapture.create(mediaProjection, active.captureSampleRate, uid)
        } catch (e: RuntimeException) {
            protocolLog.log(LogCategory.AUDIO, "could not change capture source: $e")
            return
        }
        if (record.state != AudioRecord.STATE_INITIALIZED) {
            record.release()
            protocolLog.log(LogCategory.AUDIO, "could not change capture source: not initialised")
            return
        }
        record.startRecording()
        if (record.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
            record.release()
            protocolLog.log(LogCategory.AUDIO, "could not change capture source: would not record")
            return
        }
        val title = capturePackage?.let { InstalledApps.labelOf(this, it) } ?: ALL_AUDIO
        val sessions = synchronized(this) {
            if (streamer !== active) {
                record.release()
                return
            }
            captureTitle = title
            active.replaceRecord(record)
            links.values.mapNotNull { it.session }
        }
        protocolLog.log(LogCategory.AUDIO, "capture source is now ${capturePackage ?: "all audio"}")
        // Outside the monitor: each is a request to the receiver.
        sessions.forEach { runCatching { it.setSourceName(title) } }
        mainHandler.post { synchronized(this) { volumeSession }?.updateTitle(title) }
        publish()
        updateNotification()
    }

    /** The uid to scope capture to, or null if that app has gone. */
    private fun uidOf(packageName: String): Int? = try {
        packageManager.getApplicationInfo(packageName, 0).uid
    } catch (_: PackageManager.NameNotFoundException) {
        null
    }

    private fun acquireWakeLock() {
        // Starting over reaches here with the old lock held.
        releaseWakeLock()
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

    /** Who the audio is going to: names while two fit, then a count of the rest. */
    private fun notificationTitle(): String {
        val names = synchronized(this) {
            links.values.filter { it.isAlive }.map { it.receiver.displayName }
        }
        return when (names.size) {
            0 -> "AirTone"
            1 -> names[0]
            2 -> "${names[0]} and ${names[1]}"
            else -> "${names[0]} and ${names.size - 1} others"
        }
    }

    private fun notificationStatus(): String {
        val alive = synchronized(this) {
            links.values.filter { it.isAlive }.map { it.stage }
        }
        if (alive.isEmpty()) return "Connecting…"
        if (alive.size == 1) {
            return when (alive[0]) {
                is ReceiverStatus.Stage.Streaming -> "Streaming"
                is ReceiverStatus.Stage.Reconnecting -> "Reconnecting…"
                else -> "Connecting…"
            }
        }
        val streaming = alive.count { it is ReceiverStatus.Stage.Streaming }
        return when (streaming) {
            0 -> "Connecting…"
            alive.size -> "Streaming to ${alive.size} speakers"
            else -> "Streaming to $streaming of ${alive.size} speakers"
        }
    }

    /**
     * **Deliberately not `MediaStyle`.** The system ranks media cards behind
     * the app actually playing, the one being streamed from, so ours would sit
     * collapsed beneath it. A `MediaRoute2ProviderService` doesn't help either:
     * its routes never appear in another app's output picker. A plain ongoing
     * notification keeps Speakers and Stop visible.
     */
    private fun buildNotification(): Notification {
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

        // A notification tap is one of the few ways a background app may open a screen.
        val switch = PendingIntent.getActivity(
            this,
            2,
            Intent(this, SwitchReceiverActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK),
            PendingIntent.FLAG_IMMUTABLE,
        )

        val builder = Notification.Builder(this, CHANNEL_ID)
            .setContentTitle(notificationTitle())
            .setContentText(notificationStatus())
            .setSmallIcon(R.drawable.ic_mark)
            .setColor(getColor(R.color.notification_accent))
            .setContentIntent(open)
            .addAction(
                Notification.Action.Builder(null, "Speakers", switch).build(),
            )
            .addAction(
                Notification.Action.Builder(null, "Stop", stop).build(),
            )
            .setOngoing(true)
            .setOnlyAlertOnce(true)

        return builder.build()
    }

    private fun updateNotification() {
        if (!sessionExists()) return
        runCatching {
            getSystemService(NotificationManager::class.java)
                .notify(NOTIFICATION_ID, buildNotification())
        }
    }

    companion object {
        private const val ALL_AUDIO = "All phone audio"

        const val ACTION_START = "com.airtone.action.START"
        const val ACTION_ADD = "com.airtone.action.ADD"
        const val ACTION_REMOVE = "com.airtone.action.REMOVE"
        const val ACTION_STOP = "com.airtone.action.STOP"
        const val ACTION_SWITCH = "com.airtone.action.SWITCH"
        const val ACTION_SET_VOLUME = "com.airtone.action.SET_VOLUME"
        const val ACTION_SET_SOURCE = "com.airtone.action.SET_SOURCE"
        const val EXTRA_RECEIVER_ID = "receiver_id"
        const val EXTRA_VOLUME_LEVEL = "volume_level"
        const val ACTION_SET_DLNA_OFFSET = "com.airtone.action.SET_DLNA_OFFSET"
        const val EXTRA_OFFSET_MILLIS = "offset_millis"
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_RESULT_DATA = "result_data"

        /** The app to capture, or absent for the whole mix. */
        const val EXTRA_CAPTURE_PACKAGE = "capture_package"

        private const val TAG = "AirTone/service"
        private const val CHANNEL_ID = "streaming"
        private const val NOTIFICATION_ID = 1
        private const val WAKE_LOCK_TAG = "AirTone::streaming"
        private const val WIFI_LOCK_TAG = "AirTone::wifi"

        private const val RECONNECT_BACKOFF_START_MILLIS = 250L
        private const val RECONNECT_BACKOFF_MAX_MILLIS = 8_000L
        private const val RESOLVE_TIMEOUT_MILLIS = 5_000L
    }
}
