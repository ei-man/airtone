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
import com.airtone.AirToneApplication
import com.airtone.AppContainer
import com.airtone.MainActivity
import com.airtone.R
import com.airtone.audio.AudioStreamer
import com.airtone.audio.SystemAudioCapture
import com.airtone.capture.CaptureSource
import com.airtone.capture.InstalledApps
import com.airtone.dlna.DlnaSession
import com.airtone.dlna.LiveWavServer
import com.airtone.log.LogCategory
import com.airtone.model.AirPlayVersion
import com.airtone.model.Protocol
import com.airtone.model.Receiver
import com.airtone.model.ReceiverHungUpException
import com.airtone.model.ReceiverSession
import com.airtone.model.ReceiverStats
import com.airtone.model.ReceiverStatus.Stage
import com.airtone.model.SessionHealth
import com.airtone.model.SessionState
import com.airtone.model.SessionStats
import com.airtone.protocol.AuthenticationException
import com.airtone.protocol.NtpTime
import com.airtone.protocol.RaopFailure
import com.airtone.protocol.RaopSession
import com.airtone.protocol.ReceiverBusyException
import com.airtone.protocol.RtpClock
import com.airtone.protocol.SinkGroup
import com.airtone.settings.AirToneSettings
import com.airtone.ui.switcher.SwitchReceiverActivity
import com.airtone.volumekeys.VolumeKeyInterception
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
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

    private var session: Session? = null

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

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> start()
            ACTION_STOP -> stop(SessionState.Idle)
            else -> if (session == null) stopSelf()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        // Only when destroyed with a session still up, which bypassed stop().
        session?.let {
            it.release()
            session = null
            controller.update(SessionState.Idle)
        }
        super.onDestroy()
    }

    private fun start() {
        // The projection is only handed to a foreground service, and stopping a
        // foreground-started service before startForeground() crashes.
        createNotificationChannel()
        startForeground(NOTIFICATION_ID, buildNotification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)

        val request = controller.takeStart() ?: run {
            Log.w(TAG, "start requested with nothing to start")
            // A duplicate start must not end the session the first one began.
            if (session == null) stop(SessionState.Idle)
            return
        }
        // A new MediaProjection revokes the old one, whose AudioRecord then
        // fails every read: release the previous session first.
        session?.release()
        session = null

        val firstReceiver = request.receivers.firstOrNull() ?: run {
            stop(SessionState.Idle)
            return
        }
        var projection: MediaProjection? = null
        var initialRecord: AudioRecord? = null
        var created: Session? = null
        var projectionStoppedEarly = false
        session = try {
            val app = request.source as? CaptureSource.App
            if (app != null && uidOf(app.packageName) == null) {
                throw CannotStart("The app you chose to stream is no longer installed")
            }
            projection = getSystemService(MediaProjectionManager::class.java)
                .getMediaProjection(request.resultCode, request.resultData)
                ?: throw CannotStart("Not started: Android's recording prompt was declined.")
            // Required before creating AudioRecord, and how a revoke is heard.
            projection.registerCallback(
                object : MediaProjection.Callback() {
                    override fun onStop() {
                        val owner = created
                        if (owner == null) {
                            projectionStoppedEarly = true
                            return
                        }
                        whileCurrent(owner) {
                            Log.i(TAG, "media projection revoked")
                            stop(SessionState.Idle)
                        }
                    }
                },
                main,
            )

            val captureRate = deviceMixSampleRate()
            initialRecord = newRecord(projection, request.source, captureRate)
                ?: throw CannotStart("Could not start audio capture")

            Session(request, projection, initialRecord, captureRate).also { session ->
                created = session
                if (projectionStoppedEarly) {
                    throw CannotStart("Not started: Android stopped screen recording.")
                }
            }
        } catch (e: Exception) {
            created?.release() ?: run {
                initialRecord?.let { runCatching { it.stop() }; runCatching { it.release() } }
                projection?.let { runCatching { it.stop() } }
            }
            Log.e(TAG, "could not start", e)
            stop(failure(firstReceiver, e))
            return
        }
    }

    private fun stop(finalState: SessionState) {
        session?.release()
        session = null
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
        request: StreamingController.StartRequest,
        private val projection: MediaProjection,
        initialRecord: AudioRecord,
        captureRate: Int,
    ) : StreamingController.LiveSession {

        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        private val startedAtNanos = System.nanoTime()

        /** "All audio" or the captured app's name. */
        @Volatile private var captureTitle: String = titleOf(request.source)

        /** One HTTP server for every DLNA renderer in the session; built on the first. */
        private val wavServerOnce = lazy { LiveWavServer(protocolLog.sinkFor(LogCategory.HTTP)) }
        private val wavServer by wavServerOnce

        private val wakeLock = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKE_LOCK_TAG)
            .apply { setReferenceCounted(false) }

        /** Android 14+ turns this into low latency, honoured only with the screen on and AirTone in front. */
        private val wifiLock = getSystemService(WifiManager::class.java)
            .createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, WIFI_LOCK_TAG)
            .apply { setReferenceCounted(false) }

        // The first speaker sets the sample rate for the whole group.
        private val first = request.receivers.first()
        private val group: SinkGroup
        private val streamer: AudioStreamer
        private val speakers: SpeakerGroup
        private val health = SessionHealthMonitor(this@StreamingService, protocolLog, ::stats)
        private val volumeSession: RemoteVolumeSession
        private val stolenKeys: StolenVolumeKeyRedirect
        private val screenReceiver: BroadcastReceiver

        private var networkCallback: ConnectivityManager.NetworkCallback? = null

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
                captureSampleRate = captureRate,
                onError = { error ->
                    whileCurrent(this) {
                        Log.e(TAG, "capture failed", error)
                        stop(failedState(null, "Audio capture stopped unexpectedly.", error.toString()))
                    }
                },
                log = protocolLog.sinkFor(LogCategory.AUDIO),
            )
            speakers = SpeakerGroup(
                group = group,
                open = ::openSession,
                resolve = ::resolveReceiver,
                explain = ::explain,
                reconnectWindow = { settings.reconnectWindow.first() },
                levelOf = { id ->
                    flow {
                        // A cold background start (Quick Settings tile) can race volume loading; wait briefly before handshake.
                        withTimeoutOrNull(VOLUME_SEED_TIMEOUT_MILLIS) { container.volumesSeeded.await() }
                        emitAll(controller.levelOf(id))
                    }
                },
                onEmpty = { state -> whileCurrent(this) { stop(state) } },
                log = protocolLog.sinkFor(LogCategory.NET),
                now = SystemClock::elapsedRealtime,
            )

            volumeSession = RemoteVolumeSession(
                context = this@StreamingService,
                title = captureTitle,
                label = "AirTone",
                initialLevel = controller.levelFor(first.id),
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
                request.receivers.forEach(speakers::add)
                publishWhileRunning()
                keepDiscoveryWarmOnReconnect()
                watchNetwork()
                controller.live = this
                Log.i(TAG, "streaming to ${first.displayName} at ${captureRate}Hz")
            } catch (e: Exception) {
                release()
                throw e
            }
        }

        // -- LiveSession, called on the main thread by the UI ------------------

        override fun add(receiver: Receiver) = speakers.add(receiver)

        override fun remove(id: String) = speakers.remove(id)

        override fun moveTo(receiver: Receiver) = speakers.moveTo(receiver)

        override fun setDlnaOffset(id: String, millis: Int) = speakers.setDlnaOffset(id, millis)

        override fun adjustFromKey(direction: Int) = volumeSession.adjustFromKey(direction)

        override fun health(): SessionHealth? = health.latest

        override fun stop() = whileCurrent(this) { stop(SessionState.Idle) }

        /**
         * Captures [source] from now on under the same projection, so the
         * speakers keep playing: a new projection would need consent again. A
         * capture that won't start leaves the old one running.
         */
        override fun changeSource(source: CaptureSource) {
            val record = newRecord(projection, source, streamer.captureSampleRate) ?: run {
                protocolLog.log(LogCategory.AUDIO, "could not change capture source to $source")
                return
            }
            record.startRecording()
            if (record.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                record.release()
                protocolLog.log(LogCategory.AUDIO, "could not change capture source: would not record")
                return
            }
            streamer.replaceRecord(record)
            captureTitle = titleOf(source)
            protocolLog.log(LogCategory.AUDIO, "capture source is now $captureTitle")
            speakers.setSourceName(captureTitle)
            volumeSession.updateTitle(captureTitle)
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

        private var lastNotification: Pair<String, String>? = null

        /** Publishes the session from one place: the list, the notification and the volume bar move together. */
        private fun publishWhileRunning() {
            scope.launch {
                combine(speakers.members, controller.volumeLevels) { members, levels -> members to levels }
                    .collect { (members, levels) ->
                        if (members.isEmpty()) return@collect
                        val activeState = SessionState.Active(
                            members.map { it.status },
                            speakers.latencyFrames,
                            speakers.sampleRate,
                        )
                        controller.update(activeState)
                        val alive = members.filter { it.stage !is Stage.Failed }
                        volumeSession.updateLabel(groupLabel(alive))
                        volumeSession.updateLevel(StreamingController.groupLevel(activeState, levels))
                        val nextNotification =
                            notificationTitle(alive.map { it.receiver.displayName }) to
                                notificationStatus(alive.map { it.stage })
                        if (nextNotification != lastNotification) {
                            lastNotification = nextNotification
                            notify(buildNotification(nextNotification.first, nextNotification.second))
                        }
                    }
            }
        }

        /** Keeps discovery running with screen-off reconnects so relocated receivers are found. */
        private fun keepDiscoveryWarmOnReconnect() {
            scope.launch {
                speakers.members
                    .map { members -> members.any { it.stage is Stage.Reconnecting } }
                    .distinctUntilChanged()
                    .collect { reconnecting ->
                        if (!reconnecting) return@collect
                        coroutineScope {
                            launch { container.discovery.receivers.collect() }
                            launch {
                                container.discovery.refresh()
                                while (isActive) {
                                    delay(RECONNECT_RESCAN_MILLIS)
                                    container.discovery.refresh()
                                }
                            }
                        }
                    }
            }
        }

        /**
         * Watches the Wi-Fi. Losing it or a changed local address counts as a
         * link failure: neither reliably causes a send error (UDP keeps
         * "sending" from a stale address, and with mobile data packets leave
         * over cellular), so otherwise only the two-minute silence would notice.
         */
        private fun watchNetwork() {
            val addressesByNetwork = LinkedHashMap<Network, Set<String>>()
            var lastAddresses: Set<String>? = null
            val callback = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    protocolLog.log(LogCategory.NET, "network available")
                    speakers.networkAvailable()
                }

                override fun onLost(network: Network) {
                    addressesByNetwork.remove(network)
                    if (addressesByNetwork.isEmpty()) {
                        protocolLog.log(LogCategory.NET, "network lost")
                        speakers.networkLost("Wi-Fi network lost")
                    }
                }

                /**
                 * IPv4 only: IPv6 privacy addresses rotate several times a day,
                 * and each would tear down a healthy session. A speaker reached
                 * over IPv6 still has the keep-alive as a backstop.
                 */
                override fun onLinkPropertiesChanged(network: Network, properties: LinkProperties) {
                    val current = properties.linkAddresses
                        .mapNotNull { (it.address as? java.net.Inet4Address)?.hostAddress }
                        .toSet()
                    if (current.isEmpty()) {
                        addressesByNetwork.remove(network)
                        return
                    }
                    addressesByNetwork[network] = current
                    val union = addressesByNetwork.values.flatten().toSet()
                    val previous = lastAddresses
                    lastAddresses = union
                    if (previous != null && previous != union) {
                        protocolLog.log(LogCategory.NET, "local IPv4 address changed $previous -> $union")
                        speakers.networkLost("local address changed")
                    }
                }
            }
            runCatching {
                // Wi-Fi transport, not INTERNET: a speaker on an isolated LAN is reachable.
                getSystemService(ConnectivityManager::class.java).registerNetworkCallback(
                    NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build(),
                    callback,
                    main,
                )
                networkCallback = callback
            }.onFailure { Log.w(TAG, "could not watch the network", it) }
        }

        /** Builds and opens one session; blocks for the handshake. */
        private fun openSession(target: Receiver, handshake: SpeakerGroup.Handshake): ReceiverSession {
            if (vpnRoute.carries(target.host)) {
                protocolLog.log(LogCategory.NET, "${target.displayName} at ${target.host} is routed through a VPN")
            }
            if (target.protocol == Protocol.DLNA) {
                return DlnaSession(
                    receiver = target,
                    server = wavServer,
                    sampleRate = speakers.sampleRate,
                    log = protocolLog,
                    initialOffsetMillis = settings.currentDlnaOffset(target.id),
                    onLinkFailure = handshake.onLinkLost,
                    title = phoneName,
                    album = captureTitle,
                ).also { it.open(handshake.groupTimestamp(), handshake.groupLatencyFrames, handshake.volumeLevel) }
            }
            val preference = settings.currentAirPlayVersion()
            val version = if (preference == AirPlayVersion.AUTOMATIC && settings.isAirPlay1Only(target.id)) {
                AirPlayVersion.AIRPLAY_1
            } else {
                preference
            }
            return try {
                RaopSession.open(
                    target, version, handshake.groupTimestamp, handshake.groupLatencyFrames, handshake.volumeLevel, protocolLog,
                ) { airPlay2 ->
                    RaopSession(
                        receiver = target,
                        // Read per attempt, so a reconnect uses a password entered since.
                        password = container.passwords.blockingGet(target.id),
                        log = protocolLog,
                        onLinkFailure = handshake.onLinkLost,
                        airPlay2 = airPlay2,
                        senderName = phoneName,
                        sourceName = captureTitle,
                    )
                }.also { session ->
                    session.airPlay2FallbackReason?.let { reason ->
                        scope.launch { settings.setAirPlay1Only(target.id) }
                        protocolLog.log(
                            LogCategory.NET,
                            "${target.displayName} fell back to AirPlay 1 ($reason); " +
                                "staying on AirPlay 1 for it until the AirPlay setting changes",
                        )
                    }
                }
            } catch (e: AuthenticationException) {
                // Only clear stored credentials when the speaker actively rejected them (401);
                // forgetting synchronously on IO ensures a retry never sees the dead password again.
                if (e.rejected) {
                    runBlocking(Dispatchers.IO) { container.passwords.forget(target.id) }
                }
                throw e
            }
        }

        fun release() {
            controller.live = null
            scope.cancel()
            runCatching { unregisterReceiver(screenReceiver) }
            networkCallback?.let { callback ->
                runCatching { getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(callback) }
            }
            // Restores any rail-parked index while muted, then unmutes cleanly.
            stolenKeys.stop()
            volumeSession.release()
            // Before the speakers close, so the summary still has counters.
            health.stop()
            // The DLNA sessions stop their renderers before the stream goes.
            val server = if (wavServerOnce.isInitialized()) wavServer else null
            speakers.close { server?.close() }
            streamer.stop()
            runCatching { projection.stop() }
            if (wifiLock.isHeld) runCatching { wifiLock.release() }
            if (wakeLock.isHeld) runCatching { wakeLock.release() }
        }
    }

    private fun newRecord(projection: MediaProjection, source: CaptureSource, rate: Int): AudioRecord? {
        val uid = (source as? CaptureSource.App)?.let { uidOf(it.packageName) ?: return null }
        val record = runCatching { SystemAudioCapture.create(projection, rate, uid) }.getOrNull() ?: return null
        if (record.state != AudioRecord.STATE_INITIALIZED) {
            record.release()
            return null
        }
        return record
    }

    // -- helpers ----------------------------------------------------------------

    private fun titleOf(source: CaptureSource): String =
        (source as? CaptureSource.App)?.let { InstalledApps.labelOf(this, it.packageName) }
            ?: CaptureSource.ALL_AUDIO_LABEL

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

    /**
     * Looks the receiver up again, since a roam or DHCP renewal can move it.
     * Falls back to the address already known. A listing without the session's
     * protocol is skipped: taking it would quietly reconnect over the other one.
     */
    private suspend fun resolveReceiver(previous: Receiver): Receiver =
        withTimeoutOrNull(RESOLVE_TIMEOUT_MILLIS) {
            val match: (List<Receiver>) -> Receiver? = { list ->
                list.firstOrNull { it.sameSpeakerAs(previous) && previous.protocol in it.protocols }
                    ?.withProtocol(previous.preferredProtocol)
            }
            val flow = container.discovery.receivers
            match(flow.first()) ?: run {
                container.discovery.refresh()
                flow.mapNotNull(match).first()
            }
        } ?: previous.also { protocolLog.log(LogCategory.MDNS, "re-resolve timed out; reusing ${it.host}") }

    private fun receiverStats(member: SpeakerGroup.Member): ReceiverStats =
        member.session?.stats(member.receiver, member.reconnects, member.framesMissed) ?: ReceiverStats(
            receiver = member.receiver,
            codec = member.receiver.defaultCodec,
            packetsSent = 0L,
            bytesSent = 0L,
            reconnects = member.reconnects,
            framesDropped = member.framesMissed,
        )

    /**
     * The mix rate the device actually runs at. Capturing at this rate keeps
     * AudioFlinger's resampler out of the chain, leaving ours as the only one.
     */
    private fun deviceMixSampleRate(): Int =
        getSystemService(AudioManager::class.java)
            .getProperty(AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE)
            ?.toIntOrNull()
            ?: 48_000

    /** The uid to scope capture to, or null if that app has gone. */
    private fun uidOf(packageName: String): Int? = try {
        packageManager.getApplicationInfo(packageName, 0).uid
    } catch (_: PackageManager.NameNotFoundException) {
        null
    }

    // -- notification -------------------------------------------------------------

    private fun createNotificationChannel() {
        val channel = NotificationChannel(CHANNEL_ID, "Streaming", NotificationManager.IMPORTANCE_LOW).apply {
            description = "Shown while audio is being streamed to a receiver"
            setShowBadge(false)
        }
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    private fun notify(notification: Notification) {
        runCatching { getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, notification) }
    }

    /**
     * **Deliberately not `MediaStyle`.** The system ranks media cards behind
     * the app actually playing, the one being streamed from, so ours would sit
     * collapsed beneath it. A `MediaRoute2ProviderService` doesn't help either:
     * its routes never appear in another app's output picker. A plain ongoing
     * notification keeps Speakers and Stop visible.
     */
    private fun buildNotification(
        title: String = "AirTone",
        status: String = notificationStatus(emptyList()),
    ): Notification {
        val open = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE,
        )
        val stop = PendingIntent.getService(
            this, 1,
            Intent(this, StreamingService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE,
        )
        // A notification tap is one of the few ways a background app may open a screen.
        val switch = PendingIntent.getActivity(
            this, 2,
            Intent(this, SwitchReceiverActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK),
            PendingIntent.FLAG_IMMUTABLE,
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setContentTitle(title)
            .setContentText(status)
            .setSmallIcon(R.drawable.ic_mark)
            .setColor(getColor(R.color.notification_accent))
            .setContentIntent(open)
            .addAction(Notification.Action.Builder(null, "Speakers", switch).build())
            .addAction(Notification.Action.Builder(null, "Stop", stop).build())
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()
    }

    companion object {
        const val ACTION_START = "com.airtone.action.START"
        const val ACTION_STOP = "com.airtone.action.STOP"

        private const val TAG = "AirTone/service"
        private const val CHANNEL_ID = "streaming"
        private const val NOTIFICATION_ID = 1
        private const val WAKE_LOCK_TAG = "AirTone::streaming"
        private const val WIFI_LOCK_TAG = "AirTone::wifi"
        private const val RESOLVE_TIMEOUT_MILLIS = 5_000L
        private const val VOLUME_SEED_TIMEOUT_MILLIS = 1_000L
        private const val RECONNECT_RESCAN_MILLIS = 5_000L

        /** What the system volume bar calls whatever is playing. */
        internal fun groupLabel(alive: List<SpeakerGroup.Member>): String = when (alive.size) {
            0 -> "AirTone"
            1 -> alive[0].receiver.displayName
            else -> "${alive.size} speakers"
        }

        /** Who the audio is going to: names while two fit, then a count of the rest. */
        internal fun notificationTitle(names: List<String>): String = when (names.size) {
            0 -> "AirTone"
            1 -> names[0]
            2 -> "${names[0]} and ${names[1]}"
            else -> "${names[0]} and ${names.size - 1} others"
        }

        internal fun notificationStatus(alive: List<Stage>): String {
            val streaming = alive.count { it is Stage.Streaming }
            return when {
                alive.size == 1 && alive[0] is Stage.Reconnecting -> "Reconnecting…"
                streaming == 0 -> "Connecting…"
                alive.size == 1 -> "Streaming"
                streaming == alive.size -> "Streaming to ${alive.size} speakers"
                else -> "Streaming to $streaming of ${alive.size} speakers"
            }
        }
    }
}
