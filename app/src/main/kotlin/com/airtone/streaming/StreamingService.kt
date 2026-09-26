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
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import com.airtone.AirToneApplication
import com.airtone.AppContainer
import com.airtone.MainActivity
import com.airtone.R
import com.airtone.audio.AudioStreamer
import com.airtone.audio.SystemAudioCapture
import com.airtone.dlna.DlnaSession
import com.airtone.dlna.LiveWavServer
import com.airtone.log.LogCategory
import com.airtone.log.ProtocolLog
import com.airtone.model.AirPlayVersion
import com.airtone.model.AudioCodec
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
 * A foreground service of type `mediaProjection` is what keeps capture alive
 * with the screen off and the device idle; without it the system would suspend
 * the process within minutes. A partial wake lock is held alongside it so the
 * CPU stays available for the audio thread during Doze.
 *
 * One session, several receivers. Capture, the resampler, the drift lock and
 * the group clock are the session's and exist once; everything that can differ
 * between speakers lives on a [ReceiverLink]. Receivers join and leave
 * underneath a capture that never stops, for the reason spelled out on
 * [beginReconnect]: the grant that capture runs on cannot be asked for twice.
 *
 * ### Locking
 *
 * The service monitor guards [links], [projection], [streamer],
 * [groupSampleRate], [sessionEpoch] and [pendingAdds]. It is **never held
 * across a handshake, a socket send, `RaopSession.close()` or
 * `AudioStreamer.addSink`** — each of those can block for seconds, and holding
 * it would stall every other receiver behind the slowest one.
 *
 * Lock order is service monitor → `AudioStreamer.sinkLock`, never the reverse.
 * [linkExecutor] is what keeps it that way: every callback that can arrive on
 * an audio thread does nothing but queue onto it. `RaopSession` already
 * dispatches link failures on a thread of its own, and this is deliberately
 * redundant with that — the executor also serialises link transitions against
 * each other, which the per-failure thread does not.
 */
class StreamingService : Service() {

    /**
     * The receivers in the session, in the order they were added — a
     * `LinkedHashMap` so the list on screen does not reshuffle when one of them
     * blips. Guarded by the service monitor.
     */
    private val links = LinkedHashMap<String, ReceiverLink>()

    /**
     * Receivers asked for before there was a group to add them to. The group's
     * clock and depth do not exist until the first link is up, and the launch
     * host can quite reasonably ask for a second speaker while the first is
     * still connecting. Drained by [drainPendingAdds].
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
    private var wifiPolicy: WifiLockPolicy? = null
    private var health: SessionHealthMonitor? = null

    /**
     * The rate the whole group streams at, fixed by the first receiver to join.
     * A receiver that wants another rate is refused rather than accommodated:
     * there is one resampler and one packet.
     */
    private var groupSampleRate = 0

    @Volatile
    private var bufferDepth: BufferDepth = BufferDepth.AUTOMATIC

    /** Wall time the session began, so elapsed survives a reconnect. */
    private var sessionStartedAtNanos = 0L

    /**
     * Serialises link transitions and keeps them off the audio thread.
     *
     * Single-threaded on purpose: two receivers failing in the same instant
     * would otherwise reconnect against each other's view of the group.
     */
    private val linkExecutor: ExecutorService =
        Executors.newSingleThreadExecutor { runnable -> Thread(runnable, "airtone-link") }

    private val mainHandler = Handler(Looper.getMainLooper())

    /**
     * Keeps our media session in front for the volume keys; see
     * [RemoteVolumeSession.reassert]. Screen off matters most: from then on the
     * keys go by session priority alone, with no key filter in front of it.
     */
    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            volumeSession?.reassert()
        }
    }
    private var screenReceiverRegistered = false

    /**
     * Incremented on every start and every stop, and on nothing else.
     *
     * It answers exactly one question: *is this capture session still mine?* A
     * handshake, a projection callback or a network watch installed by an
     * earlier session can outlive it, and comparing epochs is what lets those
     * late results be discarded instead of resurrecting something the user
     * abandoned.
     *
     * **Adding or removing a receiver must not touch it.** Those do not end the
     * capture session — that is the whole point of them — and bumping it there
     * would cancel the projection callback and the network watch that the
     * *surviving* receivers still depend on. Whether a particular handshake is
     * still wanted is a different question, answered by [isCurrent].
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
            else -> stopSelf()
        }
        // An action for a session that has already gone leaves the service
        // running with no notification and nothing to do, which the platform
        // will eventually kill anyway. Say so now instead.
        if (intent?.action != ACTION_START && !sessionExists()) stopSelf()
        return START_NOT_STICKY
    }

    @Synchronized
    private fun sessionExists(): Boolean = projection != null || links.isNotEmpty()

    /**
     * Whether a handshake in flight is still wanted for this receiver.
     *
     * Reference identity, not a counter. Removing a receiver and adding it
     * again makes a *new* [ReceiverLink], so a handshake that finishes late for
     * the old one fails both halves of this test and touches nothing. A
     * per-link counter could not tell those two apart, and a session-wide one
     * would cancel receivers that had nothing to do with it.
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
            // Started as a foreground service, and stopping without having
            // gone into the foreground is a crash.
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

        // Starting over must fully release the previous session first.
        // Acquiring a new MediaProjection revokes the old one, and the
        // AudioRecord attached to it then fails every read forever.
        releaseSession()
        val epoch = ++sessionEpoch

        val link = ReceiverLink(receiver).also { links[receiver.id] = it }

        // Must be in the foreground before the projection is obtained, or the
        // platform refuses to hand it over.
        createNotificationChannel()
        startForeground(
            NOTIFICATION_ID,
            buildNotification(),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION,
        )

        val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, 0)
        val resultData: Intent? = intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
        if (resultData == null) {
            failSession(receiver, "Screen capture permission was not granted")
            return
        }

        val capturePackage = intent.getStringExtra(EXTRA_CAPTURE_PACKAGE)
        val captureUid = capturePackage?.let { name ->
            uidOf(name) ?: run {
                failSession(receiver, "The app you chose to stream is no longer installed")
                return
            }
        }

        acquireWakeLock()

        // Networking and the RTSP handshake must not touch the main thread.
        thread(name = connectThreadName(link)) {
            startSession(link, resultCode, resultData, epoch, captureUid)
        }
    }

    /**
     * Adds a receiver to what is already playing, reusing the capture grant.
     *
     * Non-blocking and on the main thread: everything that can take time is a
     * thread's problem, not the caller's.
     */
    @Synchronized
    private fun handleAdd(id: String?) {
        val receiver = id?.let { controller.claim(it) } ?: return
        addNow(receiver)
    }

    @Synchronized
    private fun addNow(receiver: Receiver) {
        // Nothing to join. `links` rather than `projection` alone because the
        // grant is acquired on the connect thread: for the first second of a
        // session there is a receiver on its way up and no projection yet, and
        // an add arriving in that window belongs in the queue below, not in the
        // bin.
        if (projection == null && links.isEmpty()) {
            Log.w(TAG, "add requested with no session to join")
            return
        }

        val existing = links[receiver.id]
        // A failed row is replaced, which is the whole of what "Try again"
        // needs. A live one is left alone: asking twice for a receiver that is
        // already playing is a no-op, not a reconnect.
        if (existing != null && existing.isAlive) return

        // The group's clock and depth do not exist until the first link is up,
        // and a joiner is defined against them.
        if (streamer == null) {
            pendingAdds += receiver
            return
        }

        // The cheap half of the rate check, before a handshake is paid for; the
        // `require` in AudioStreamer.addSink is the half that cannot be
        // bypassed. Refused as a failed row rather than silently, because from
        // the outside "I tapped + and nothing happened" is a bug.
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
        val link = ReceiverLink(receiver).also { links[receiver.id] = it }
        thread(name = connectThreadName(link)) { connectLink(link) }
        publish()
        updateNotification()
    }

    /** Lists a receiver that cannot join, so the row can say why. */
    @Synchronized
    private fun addAsFailed(receiver: Receiver, message: String, technicalDetail: String?) {
        val link = ReceiverLink(receiver).also { links[receiver.id] = it }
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
     * **Adds first, then drops the old set**, and the order is the point.
     * Removing first would leave no link alive for an instant, which ends the
     * session, which releases the capture grant — and since Android 14 a
     * background service cannot obtain another, because consent needs an
     * activity. The session would be over rather than moved.
     *
     * Reusing the grant on every path is also what removed the parameter from
     * [releaseSession]. The mute of local playback used to be held across a
     * switch specifically so it would not be audibly toggled off and on again;
     * with nothing left that tears a session down while keeping the projection,
     * that glitch is not guarded against any more, it is unreachable.
     */
    private fun handleSwitch(id: String?) {
        synchronized(this) {
            // Everything except the destination, so moving to a receiver that
            // is already in the group keeps it playing instead of dropping the
            // one speaker the user asked for.
            val doomed = links.values.filter { it.id != id }
            // Before the group exists, earlier picks are only queued, and the
            // first of the queue becomes the first receiver: a switch replaces
            // those too.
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
        // Out of the fan-out before the session closes. A removed sink can be
        // handed at most the one packet already in flight and ignores it,
        // whereas a closed session left in the array takes a send error per
        // packet.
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
     * The ordering here is load-bearing. The first receiver's `open()` anchors
     * the RTP counter from the NTP clock and primes itself to `anchor + depth`
     * **before** the streamer exists, because the streamer adopts both of those
     * as the group's — every later receiver is defined against them.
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

            // Registering is mandatory before the projection may be used, and
            // it is also how we learn the user revoked it mid-session. The
            // callback is per-projection and checks the epoch, so a revocation
            // of a superseded projection cannot stop a newer one.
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
                // Stopped while the grant was being redeemed, so the release
                // has already run and nothing else will stop this projection.
                runCatching { mediaProjection.unregisterCallback(callback) }
                runCatching { mediaProjection.stop() }
                return
            }

            // Read on this thread rather than the main one: DataStore touches
            // disk on the first read.
            bufferDepth = settings.blockingRead(settings.bufferDepth)
            val codecOverride = settings.blockingRead(settings.codecOverride)
            val adaptiveWifi = settings.blockingRead(settings.adaptiveWifiLock)
            val silenceThisPhone = settings.blockingRead(settings.silenceThisPhone)

            var captureRate = 0
            var phoneMediaIndex = 0
            // No group arguments: this is the session that defines them.
            //
            // A switch while this receiver is still connecting detaches it and
            // queues its replacement, which cannot join a group that does not
            // exist yet. The replacement becomes the first receiver instead,
            // whether the switch lands during the handshake or just after it.
            connecting@ while (true) {
                var first: ReceiverSession
                while (true) {
                    val attempt = runCatching { openSession(link, link.receiver, codecOverride) }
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
                        // Capture dying takes the whole session with it: there is
                        // nothing left to send to any receiver. Queued rather than
                        // handled inline because it arrives on the audio thread.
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

                // The user may have started over, or dropped this receiver, while
                // the handshake was running. Everything the session owns is taken
                // in the same step as the check: a stop landing after it would
                // find none of it to release, and would leave the phone muted and
                // the locks held.
                var adopted = false
                synchronized(this) {
                    if (sessionEpoch == epoch && isCurrent(link)) {
                        adoptLocked(link, first)
                        streamer = newStreamer
                        groupSampleRate = rate
                        newStreamer.start()

                        // Polled by the stats view rather than pushed on a timer, so
                        // a closed screen costs nothing at all. Everything is read
                        // through the service's own fields, not captured, so the
                        // figures follow the session across a reconnect instead of
                        // freezing on the dead one.
                        controller.statsSource = { currentStats() }

                        installNetworkWatch(epoch)

                        wifiPolicy = WifiLockPolicy(this, protocolLog, adaptiveWifi).also { it.acquire() }
                        health = SessionHealthMonitor(
                            context = this,
                            log = protocolLog,
                            stats = { controller.stats() },
                            wifiPolicy = wifiPolicy,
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
                    // Removed while connecting, with nothing queued to take its
                    // place: the session has nothing to play to.
                    synchronized(this) { if (sessionEpoch == epoch) stopStreaming(SessionState.Idle) }
                    return
                }
                link = next
                publish()
                updateNotification()
            }

            // Volume keys route here only while this session exists. Created on
            // the main thread: MediaSession needs a Looper, and the connect
            // thread has none.
            val label = groupLabel()
            val level = groupMeanLevel()
            mainHandler.post {
                // Under the monitor, like the release that undoes it, so a stop
                // cannot run between the check and the registrations.
                synchronized(this) {
                    if (sessionEpoch != epoch) return@post
                    volumeSession = RemoteVolumeSession(
                        context = this,
                        label = label,
                        initialLevel = level,
                        onStopRequested = { stopStreaming(SessionState.Idle) },
                        onGroupDelta = { delta -> applyGroupDelta(delta) },
                    )
                    // Lets the key filter in the side-loaded build drive the same
                    // session the media buttons drive.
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
        return ReceiverLink(receiver).also { links[receiver.id] = it }
    }

    /**
     * Ends the session over its first receiver failing, unless the user has
     * already left it: a late failure must not put up a banner for a session
     * they stopped, or end the one they started since.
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
     * One additional receiver joining a session that is already running.
     *
     * Everything session-scoped — the projection, the capture, the network
     * watch, the wifi lock, the health monitor — belongs to [startSession] and
     * is deliberately absent here. Doing it per receiver would register N
     * network callbacks and N health monitors for one session.
     */
    private fun connectLink(link: ReceiverLink) {
        var opened: ReceiverSession? = null
        try {
            // This receiver's own last known format if it has one, so a
            // re-added speaker does not walk the fallback chain again.
            val codecOverride = link.negotiatedCodec
                ?: settings.blockingRead(settings.codecOverride)

            val fresh = openSession(link, link.receiver, codecOverride)
            opened = fresh

            val active = synchronized(this) { if (isCurrent(link)) streamer else null }
                ?: throw IllegalStateException("the session ended while connecting")

            // Never under the monitor: addSink pads this receiver up to the
            // group clock, and the gap it is closing is the whole handshake.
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
                "${link.receiver.displayName} joined the session as ${link.negotiatedCodec?.displayName}" +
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
        link.negotiatedCodec = (session as? RaopSession)?.codec ?: AudioCodec.PCM
        link.airPlayVersion = (session as? RaopSession)?.protocolVersion
        link.adoptVolume(session)
        link.linkEstablishedAtNanos = System.nanoTime()
        link.reconnecting = false
        link.stage = ReceiverStatus.Stage.Streaming
        link.failureBeforeAdoption?.let { (reporter, cause) ->
            link.failureBeforeAdoption = null
            if (reporter === session) linkExecutor.execute { beginReconnect(link, cause, reporter) }
        }
    }

    /**
     * Builds and opens one RTSP session, wired to report a dead link.
     *
     * The group's clock and depth are passed together or not at all: a receiver
     * that negotiated its own depth would be told to play the same frame at a
     * different instant, which is an echo. `streamer == null` is exactly the
     * case of the first link, which has no group to join and defines one.
     */
    private fun openSession(
        link: ReceiverLink,
        target: Receiver,
        codecOverride: AudioCodec?,
    ): ReceiverSession {
        if (vpnRoute.carries(target.host)) {
            protocolLog.log(LogCategory.NET, "${target.displayName} at ${target.host} is routed through a VPN")
        }
        // Read under the monitor and then used unlocked: open() below is a full
        // handshake, up to a ten-second read timeout against a receiver that
        // never answers.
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
                offsetMillis = settings.blockingRead(settings.dlnaOffsetFor(target.id)),
                onLinkFailure = { cause -> linkExecutor.execute { beginReconnect(link, cause, reporter) } },
            ).also {
                reporter = it
                it.open(
                    groupTimestamp = group?.groupTimestamp,
                    groupLatencyFrames = group?.groupLatencyFrames,
                    initialVolumeLevel = controller.levelFor(target.id),
                )
            }
        }
        // Off the main thread, like the password read below.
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
            // Read here rather than passed in, so a reconnect picks up a
            // password the user entered after the first attempt failed. Off the
            // main thread by construction: this only runs on the connect and
            // reconnect threads.
            password = container.passwords.blockingGet(target.id),
            log = protocolLog,
            codecOverride = codecOverride,
            bufferDepth = bufferDepth,
            onLinkFailure = { cause -> linkExecutor.execute { beginReconnect(link, cause, reporter) } },
            airPlayVersion = airPlayVersion,
        ).also {
            reporter = it
            // Seed from what this receiver has taught us before. A receiver
            // known to close its control channel after RECORD tolerates the
            // silence from the first packet, so it never drops -- the learning
            // cost is paid once, then persisted (see beginReconnect).
            if (!link.tolerateControlSilence &&
                settings.blockingRead(settings.controlSilenceToleratedFor(target.id))
            ) {
                link.tolerateControlSilence = true
            }
            it.tolerateControlSilence = link.tolerateControlSilence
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
     * Rebuilds one receiver's link after it died, without disturbing capture.
     *
     * Capture must not stop, and not only because a gap is unpleasant: since
     * Android 14 every `MediaProjection` needs fresh user consent, consent needs
     * an activity, and a background service may not start one. Releasing the
     * capture to reacquire it would end the session permanently. So the
     * `AudioRecord` runs throughout and the session underneath it is replaced —
     * which now holds a fortiori, because the other receivers are still playing
     * from that same capture and have done nothing wrong.
     *
     * The receiver is re-resolved through mDNS first, because the reason the
     * link died may well be that its address changed.
     */
    private fun beginReconnect(link: ReceiverLink, cause: Throwable, reporter: ReceiverSession? = null) {
        var tolerating = false
        synchronized(this) {
            if (!isCurrent(link)) return
            val session = link.session
            if (link.reconnecting || session == null) {
                // A link still in its handshake has nothing to rebuild yet:
                // starting a loop here would race the connect thread to adopt
                // a session. But a session already open and on its way to
                // being adopted reports once and never again, so its report is
                // kept for adoption to act on.
                if (reporter != null && reporter !== session) link.failureBeforeAdoption = reporter to cause
                return
            }
            // A session this link has already replaced.
            if (reporter != null && reporter !== session) return
            val active = streamer ?: return

            tolerating = link.noteControlSilenceFailure(cause)
            link.reconnecting = true
            // Only this receiver's sink comes out. Frames it misses from here
            // until it rejoins are counted against it and dropped; buffering
            // them to replay later would only put it permanently out of step
            // with the phone and with the speakers that stayed up.
            link.noteDetached(active.removeSink(session))
            link.stage = ReceiverStatus.Stage.Reconnecting(attempt = link.reconnects + 1)
            link.reconnectThread = thread(name = "airtone-reconnect-${link.id.takeLast(8)}") {
                reconnectLoop(link)
            }
        }

        if (tolerating) {
            // Remember it, so future sessions to this receiver -- and sessions
            // after a restart -- start tolerant and never pay the reconnect
            // cost again. On the linkExecutor thread, so blocking is fine.
            runBlocking { settings.setControlSilenceTolerated(link.receiver.id, true) }
            protocolLog.log(
                LogCategory.NET,
                "${link.receiver.displayName} goes quiet on RTSP soon after every " +
                    "handshake and reconnecting does not help; keeping the stream up " +
                    "through it from now on and remembering it for next time",
            )
        }
        protocolLog.log(
            LogCategory.NET,
            "reconnecting to ${link.receiver.displayName}: ${cause.message}",
        )
        publish()
        updateNotification()
    }

    private fun reconnectLoop(link: ReceiverLink) {
        // Measured from the moment the link died, not from the first attempt:
        // closing the dead session below can take a TEARDOWN timeout.
        val window = settings.blockingRead(settings.reconnectWindow)
        val deadline = window.seconds?.let { SystemClock.elapsedRealtime() + it * 1_000L }

        // The dead session's sockets and keep-alive thread have to go before a
        // new one binds; its TEARDOWN will fail and that is expected.
        runCatching { link.session?.close() }
        link.session = null

        // Reconnecting to the same receiver, so the format that worked a moment
        // ago will work again. Without this every attempt walks the whole
        // fallback chain -- ALAC, then PCM -- and each failure costs a full
        // connect timeout, so a receiver that is simply not back yet takes
        // twice as long to reach. That time is audio the listener loses.
        val codecOverride = link.negotiatedCodec ?: settings.blockingRead(settings.codecOverride)
        var backoffMillis = RECONNECT_BACKOFF_START_MILLIS
        var attempt = 0

        while (isCurrent(link) && (deadline == null || SystemClock.elapsedRealtime() < deadline)) {
            attempt++
            var target = link.receiver
            var fresh: ReceiverSession? = null
            try {
                target = resolveReceiver(link.receiver)
                fresh = openSession(link, target, codecOverride)
                val active = synchronized(this) { if (isCurrent(link)) streamer else null }
                    ?: throw IllegalStateException("the session ended while reconnecting")
                // Outside the monitor, and the return value is exact: it is the
                // group timestamp read under the same lock that appended the
                // sink, so what this receiver missed is that minus where it
                // detached and nothing else.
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

            // A park, not a sleep cut short by interrupt(): an interrupt that
            // lands while this thread is inside runBlocking -- re-resolving, or
            // reading a setting -- comes out of it as InterruptedException,
            // which uncaught on this thread takes the process down. An unpark
            // wakes the wait and poisons nothing; one that arrives mid-attempt
            // is kept and makes the next wait return at once, which is wanted.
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
     * Looks the receiver up again, since an access-point roam or a DHCP renewal
     * can move it. The mDNS service name is the stable identity; the address is
     * not. Falls back to the address we already have, which is usually still
     * right and is better than not trying.
     */
    private fun resolveReceiver(previous: Receiver): Receiver = runBlocking {
        withTimeoutOrNull(RESOLVE_TIMEOUT_MILLIS) {
            container.discovery.receivers
                .mapNotNull { list -> list.firstOrNull { it.id == previous.id } }
                .first()
                .withProtocol(previous.preferredProtocol)
        } ?: previous.also {
            protocolLog.log(LogCategory.MDNS, "re-resolve timed out; reusing ${it.host}")
        }
    }

    /**
     * Watches the network so a reconnect starts when there is something to
     * reconnect over, rather than burning the backoff against a dead radio.
     *
     * Losing the Wi-Fi network, or a changed local address, is treated as a
     * link failure in its own right. Neither reliably produces a send error:
     * after a roam onto a different subnet our sockets are bound to an address
     * that no longer exists, and UDP will happily keep "sending" from it; and
     * a phone with mobile data routes the packets out over cellular once Wi-Fi
     * is gone, where they vanish without a word. Left to itself the session
     * would notice only through the two-minute silence timeout.
     */
    private fun installNetworkWatch(epoch: Int) {
        val manager = getSystemService(ConnectivityManager::class.java)
        var addresses: Set<String>? = null

        // Every attached link, not just one: the network went out from under
        // every socket in the session, so they are all equally dead.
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
             * IPv4 only, deliberately.
             *
             * IPv6 privacy addresses rotate on their own timer, so the full
             * address set changes several times a day on an untouched
             * connection — measured, during the very first roam test. Treating
             * that as a link failure would tear down a healthy session every
             * few hours, which is precisely the fault this milestone exists to
             * remove. Our sockets reach these receivers over IPv4; if one is
             * ever reached over IPv6 instead, the keep-alive is the backstop
             * and notices within half a minute.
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
            // Transport only, deliberately: NET_CAPABILITY_INTERNET would mean
            // never hearing about a Wi-Fi network with no route to the outside,
            // and a receiver on an isolated LAN is perfectly reachable. What
            // matters here is having an interface again, not having internet.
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
    ) = failLink(
        link = link,
        message = RaopFailure.describe(
            link.receiver.displayName,
            cause,
            throughVpn = vpnRoute.carries(link.receiver.host),
        ),
        technicalDetail = cause.toString(),
        busy = busy,
        needsPassword = needsPassword,
    )

    /**
     * Marks one receiver as failed and leaves the rest of the session alone.
     *
     * The row stays in the list rather than disappearing: a speaker that
     * refused has to be able to say why, and the same `×` that stops a playing
     * receiver dismisses it. The session only ends if this was the last one
     * still alive.
     */
    private fun failLink(
        link: ReceiverLink,
        message: String,
        technicalDetail: String? = null,
        busy: Boolean = false,
        needsPassword: Boolean = false,
    ) {
        var failed = false
        synchronized(this) {
            if (links[link.id] === link) {
                link.stage = ReceiverStatus.Stage.Failed(message, technicalDetail, busy, needsPassword)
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
        // Blocking, so queued: this is reached from the main thread by way of
        // the projection callback as readily as from a connect thread.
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
     * Ends the whole session with a sentence the user can act on.
     *
     * The exception text goes to [SessionState.Failed.technicalDetail] rather
     * than into the banner: raw socket errors told nobody anything, and they
     * are still one switch away and always in the protocol log.
     *
     * Reserved for the failures that really are the session's — the capture
     * grant refused or revoked, and the *first* receiver failing to open, which
     * leaves no group for anything to join. A later receiver refusing is
     * [failLink].
     */
    private fun failSession(
        receiver: Receiver?,
        cause: Throwable,
        busy: Boolean = false,
        needsPassword: Boolean = false,
    ) = failSession(
        receiver = receiver,
        message = RaopFailure.describe(
            receiver?.displayName ?: "the receiver",
            cause,
            throughVpn = receiver?.let { vpnRoute.carries(it.host) } ?: false,
        ),
        technicalDetail = cause.toString(),
        busy = busy,
        needsPassword = needsPassword,
    )

    private fun failSession(
        receiver: Receiver?,
        message: String,
        technicalDetail: String? = null,
        busy: Boolean = false,
        needsPassword: Boolean = false,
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
            ),
        )
    }

    /**
     * Ends the session once there is nothing left to play to.
     *
     * "Alive" is anything but failed: connecting and reconnecting both count,
     * because both are receivers the user is still expecting to hear from, and
     * ending the session under them would throw away a capture grant that
     * cannot be asked for again from the background. Called at the *end* of
     * every link transition and never in the middle of one, so it never sees a
     * half-applied change.
     */
    private fun endSessionIfNoLinkAlive() {
        val terminal: SessionState = synchronized(this) {
            if (links.values.any { it.isAlive }) return
            // A switch before the group exists: the queued receiver takes over
            // as the first one once the handshake in flight comes back.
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
     * The failure to put in front of the user when every receiver has failed.
     *
     * Prefers the one they can do something about — a password over "busy" over
     * whatever happened last — because the retry paths key off exactly those
     * flags, and with three receivers there is no reason to surface the least
     * useful of three failures. Requires the monitor.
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
        )
    }

    // -- publishing ----------------------------------------------------------

    /**
     * Pushes the whole session's state out, from one place.
     *
     * This replaces the several `controller.update` calls that each described
     * the session from wherever they happened to be. With more than one
     * receiver there is no such thing as a partial update: one link changing
     * stage changes the banner, the volume map and the label on the system
     * volume bar together, and a call site that knew about only its own link
     * would publish a state that was true of nothing.
     */
    private fun publish() {
        val statuses = ArrayList<ReceiverStatus>()
        val levels = LinkedHashMap<String, Int>()
        var depth: Int? = null
        var rate = 0
        synchronized(this) {
            links.values.forEach {
                statuses += ReceiverStatus(it.receiver, it.stage, it.negotiatedCodec)
                if (it.isAlive) levels[it.id] = it.volumeLevel
            }
            depth = streamer?.groupLatencyFrames
            rate = groupSampleRate
        }
        // An empty session is not an empty Active state, it is a terminal one,
        // and whoever emptied it publishes that itself.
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
        // Under the monitor, which adoption also holds, so a level set as a
        // handshake finishes is either seen by it or sent to the new session.
        synchronized(this) { links[id]?.submitVolume(level) } ?: return
        publish()
    }

    /**
     * Moves every receiver by [delta], from the volume keys.
     *
     * Each receiver clamps at its own rail, so a group whose loudest member is
     * already at 100 still gets quieter when the key goes down rather than the
     * key doing nothing at all. The balance between receivers is preserved
     * everywhere except at the rails, where it is not and cannot be: the only
     * way to hold it there would be to freeze the whole group behind whichever
     * speaker topped out first.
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
            // Occupancy is the depth we hold plus however far the drift
            // controller has been allowed to wander from it.
            bufferOccupancyFrames = target + (drift?.errorFrames ?: 0.0).toInt(),
            receivers = members.map { receiverStats(it) },
        )
    }

    private fun receiverStats(link: ReceiverLink): ReceiverStats {
        val any = link.session
        val session = any as? RaopSession
        return ReceiverStats(
            receiver = link.receiver,
            codec = link.negotiatedCodec ?: link.receiver.defaultCodec,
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
            // Differenced from the group clock across every absence, so it is
            // what this speaker missed and not what the session did.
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
     *
     * There is no "keep the projection" variant any more. Adding, removing and
     * switching all reuse the grant already held — Android 14+ will not issue a
     * second consent for the same session, and asking for one is exactly what a
     * background service cannot do — so every path that reaches here is one
     * that is genuinely finished with capture. The local-playback mute
     * therefore comes off exactly once, at the end: it used to be held across a
     * switch because unmuting and re-muting a moment later was audible as the
     * phone briefly playing the audio itself, and that glitch is now not
     * guarded against but unreachable.
     */
    private fun releaseSession() {
        unregisterScreenReceiver()
        // Puts back the media index it may have moved; after the unmute below or
        // before it, the index it restores is the same.
        stolenKeys?.let { redirect -> mainHandler.post { redirect.stop() } }
        stolenKeys = null
        removeNetworkWatch()
        // Written before the sessions close, so the summary still has counters
        // to report.
        health?.stop()
        health = null
        wifiPolicy?.release()
        wifiPolicy = null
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
        // **Never inline.** RaopSession.close() sends TEARDOWN under rtspLock,
        // which a wedged keep-alive can hold for a full ten-second read, and
        // this runs on the main thread from onStartCommand: a handful of wedged
        // receivers closed here would be tens of seconds of ANR.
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

    /** The uid to scope capture to, or null if that app has gone. */
    private fun uidOf(packageName: String): Int? = try {
        packageManager.getApplicationInfo(packageName, 0).uid
    } catch (_: PackageManager.NameNotFoundException) {
        null
    }

    private fun acquireWakeLock() {
        // Not reference counted, so a second lock would be a second hold that
        // nothing releases: starting over reaches here with the old one held.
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

    /**
     * Who the notification says the audio is going to.
     *
     * Names while there are few enough to read — two fit, three do not — rather
     * than a count, because a count is the one thing the person glancing at the
     * shade already knows.
     */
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

    /**
     * What it says they are doing. With a single receiver this is word for word
     * what it has always been, including the codec, which is worth the space
     * only while there is one of it — with several the codec is per row and
     * belongs on the screen that has rows.
     */
    private fun notificationStatus(): String {
        val alive = synchronized(this) {
            links.values.filter { it.isAlive }.map { it.stage to it.negotiatedCodec }
        }
        if (alive.isEmpty()) return "Connecting…"
        if (alive.size == 1) {
            val (stage, codec) = alive[0]
            return when (stage) {
                is ReceiverStatus.Stage.Streaming ->
                    codec?.let { "Streaming · ${it.displayName}" } ?: "Streaming"
                is ReceiverStatus.Stage.Reconnecting -> "Reconnecting…"
                else -> "Connecting…"
            }
        }
        val streaming = alive.count { it.first is ReceiverStatus.Stage.Streaming }
        return when (streaming) {
            // "0 of 3" would be a stranger thing to read than the truth.
            0 -> "Connecting…"
            alive.size -> "Streaming to ${alive.size} speakers"
            else -> "Streaming to $streaming of ${alive.size} speakers"
        }
    }

    /**
     * The ongoing notification.
     *
     * **Deliberately not `MediaStyle`.** A media card is placed by the system
     * among the other media cards, behind whatever app is actually playing the
     * audio — YT Music, say — which is precisely the app the user is streaming
     * *from*. Ours would sit underneath it, collapsed, and be hard to find at
     * the moment it is wanted, which is when the audio needs stopping or
     * moving. The same reasoning killed the `MediaRoute2ProviderService` that
     * once backed the system output switcher: its only entry point was a media
     * card, and third-party routes are scoped to the app's own media session
     * anyway, so they can never appear in another app's output picker. It was
     * built, measured and deleted; the git history has it.
     *
     * A plain ongoing notification with Switch and Stop keeps both actions
     * visible and keeps AirTone out of a queue it would lose.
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
            .setContentTitle(notificationTitle())
            .setContentText(notificationStatus())
            .setSmallIcon(R.drawable.ic_stat_stream)
            .setContentIntent(open)
            .addAction(
                // Still "Switch" and not "Speakers": from the shade the thing
                // being asked for is the picker, whatever it can now do there.
                Notification.Action.Builder(null, "Switch", switch).build(),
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
        const val ACTION_START = "com.airtone.action.START"
        const val ACTION_ADD = "com.airtone.action.ADD"
        const val ACTION_REMOVE = "com.airtone.action.REMOVE"
        const val ACTION_STOP = "com.airtone.action.STOP"
        const val ACTION_SWITCH = "com.airtone.action.SWITCH"
        const val ACTION_SET_VOLUME = "com.airtone.action.SET_VOLUME"
        const val EXTRA_RECEIVER_ID = "receiver_id"
        const val EXTRA_VOLUME_LEVEL = "volume_level"
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_RESULT_DATA = "result_data"

        /** The app to capture, or absent for the whole mix. */
        const val EXTRA_CAPTURE_PACKAGE = "capture_package"

        private const val TAG = "AirTone/service"
        private const val CHANNEL_ID = "streaming"
        private const val NOTIFICATION_ID = 1
        private const val WAKE_LOCK_TAG = "AirTone::streaming"

        private const val RECONNECT_BACKOFF_START_MILLIS = 250L
        private const val RECONNECT_BACKOFF_MAX_MILLIS = 8_000L
        private const val RESOLVE_TIMEOUT_MILLIS = 5_000L
    }
}
