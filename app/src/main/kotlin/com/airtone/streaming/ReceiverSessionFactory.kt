package com.airtone.streaming

import com.airtone.AppContainer
import com.airtone.dlna.DlnaSession
import com.airtone.dlna.LiveWavServer
import com.airtone.log.LogCategory
import com.airtone.model.AirPlayVersion
import com.airtone.model.Protocol
import com.airtone.model.Receiver
import com.airtone.model.ReceiverSession
import com.airtone.protocol.AuthenticationException
import com.airtone.protocol.RaopSession
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking

internal class ReceiverSessionFactory(
    private val container: AppContainer,
    private val scope: CoroutineScope,
    private val vpnRoute: VpnRoute,
    private val sampleRate: Int,
    private val phoneName: String,
    private val captureTitle: () -> String,
) : AutoCloseable {
    private val protocolLog get() = container.protocolLog
    private val settings get() = container.settings

    /** One HTTP server for every DLNA renderer in the session; built on the first. */
    private val wavServerOnce = lazy { LiveWavServer(protocolLog.sinkFor(LogCategory.HTTP)) }
    private val wavServer by wavServerOnce

    /** Builds and opens one session; blocks for the handshake. */
    fun open(target: Receiver, handshake: SpeakerGroup.Handshake): ReceiverSession {
        if (vpnRoute.carries(target.host)) {
            protocolLog.log(LogCategory.NET, "${target.displayName} at ${target.host} is routed through a VPN")
        }
        if (target.protocol == Protocol.DLNA) {
            return DlnaSession(
                receiver = target,
                server = wavServer,
                sampleRate = sampleRate,
                log = protocolLog,
                initialOffsetMillis = settings.currentDlnaOffset(target),
                onLinkFailure = handshake.onLinkLost,
                title = phoneName,
                album = captureTitle(),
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
                    encoderFactory = { rate -> AlacPayloadEncoder(sampleRate = rate) },
                    // Read per attempt, so a reconnect uses a password entered since.
                    password = container.passwords.blockingGet(target.id),
                    log = protocolLog,
                    onLinkFailure = handshake.onLinkLost,
                    airPlay2 = airPlay2,
                    senderName = phoneName,
                    sourceName = captureTitle(),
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

    override fun close() {
        if (wavServerOnce.isInitialized()) wavServer.close()
    }
}
