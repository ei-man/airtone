package com.airtone.protocol

import java.io.IOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.PortUnreachableException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

/**
 * Turns a failure into a sentence for the person holding the phone. The raw
 * exception goes to `ReceiverStatus.Stage.Failed.technicalDetail` and the log.
 */
object RaopFailure {

    /**
     * Names the receiver and, where the cause allows, what to try. [throughVpn]:
     * a VPN carries the traffic, which explains a receiver that never answers.
     */
    fun describe(receiverName: String, cause: Throwable, throughVpn: Boolean = false): String {
        if (throughVpn && unanswered(cause)) {
            return "$receiverName did not answer: $VPN_ADVICE"
        }
        // A subnet router does carry the handshake, but from the tunnel's address,
        // and the speaker turns SETUP down (Tailscale: 400, then 520 over AirPlay 1).
        if (throughVpn && cause is RaopProtocolException) {
            return "$receiverName turned the stream down: $VPN_ADVICE"
        }
        return describeCause(receiverName, cause)
    }

    private fun describeCause(receiverName: String, cause: Throwable): String = when (cause) {
        is ReceiverBusyException ->
            "$receiverName is already playing from another device. Stop it there first."

        is AuthenticationException ->
            "$receiverName needs a password."

        // Port closed: usually a speaker off or booting. Android wraps other
        // connect errnos in this type too.
        is ConnectException -> if (refused(cause)) {
            "$receiverName refused the connection. Check it is switched on."
        } else {
            describeIoFailure(receiverName, cause)
        }

        // Every channel went quiet, not just one request.
        is ControlChannelSilentException ->
            "$receiverName stopped responding. Check it is switched on and on this Wi-Fi."

        is ControlChannelClosedException ->
            "$receiverName closed the connection."

        is SocketTimeoutException ->
            "$receiverName did not answer. Check it is switched on and on this Wi-Fi."

        is UnknownHostException ->
            "Could not find $receiverName on the network."

        is NoRouteToHostException, is PortUnreachableException ->
            "Could not reach $receiverName. It may be on a different network."

        is RaopProtocolException ->
            "$receiverName would not accept the stream."

        // Ordering matters: the specific IOExceptions above are all subclasses.
        is IOException -> describeIoFailure(receiverName, cause)

        else -> "Could not stream to $receiverName."
    }

    private const val VPN_ADVICE =
        "a VPN on this phone is routing AirTone's traffic to it. Exclude AirTone from the VPN, or switch the VPN off."

    /** Nothing came back, which is all a VPN in the way looks like. */
    private fun unanswered(cause: Throwable): Boolean = when (cause) {
        is SocketTimeoutException,
        is ControlChannelSilentException,
        is NoRouteToHostException,
        is PortUnreachableException,
        -> true

        is ConnectException -> !refused(cause)

        is UnknownHostException -> false

        is IOException -> errno(cause).let { it == "EHOSTUNREACH" || it == "EPERM" || it == "EACCES" }

        else -> false
    }

    /** A refusal proper, as opposed to an unreachable host reported through the same type. */
    private fun refused(cause: ConnectException): Boolean =
        errno(cause).let { it == null || it == "ECONNREFUSED" }

    private fun errno(cause: Throwable): String? =
        ERRNO.find(cause.message.orEmpty())?.value

    private val ERRNO = Regex("""\bE[A-Z]{3,}\b""")

    /** Generic socket failures, told apart by the errno in the message. */
    private fun describeIoFailure(receiverName: String, cause: IOException): String {
        val text = cause.message.orEmpty()
        return when {
            "ENETUNREACH" in text || "ENETDOWN" in text ->
                "This phone lost its Wi-Fi connection."

            // Most likely the Android 17 local-network permission.
            "EPERM" in text || "EACCES" in text ->
                "$receiverName could not be reached. AirTone may not have " +
                    "permission to use the local network."

            "ECONNRESET" in text || "EPIPE" in text ->
                "$receiverName closed the connection."

            "EHOSTUNREACH" in text ->
                "Could not reach $receiverName. It may be on a different network."

            else -> "Could not reach $receiverName."
        }
    }
}
