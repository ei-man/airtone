package com.airtone.protocol

import java.io.IOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.PortUnreachableException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

/**
 * Turns a failure into a sentence for the person holding the phone.
 *
 * The exception text is written for whoever is debugging the socket layer, and
 * it used to go straight into the banner:
 *
 * > failed to connect to /192.168.2.124 (port 7000) from /192.168.2.195
 * > (port 38926) after 5000ms: isConnected failed: ECONNREFUSED
 *
 * That says nothing anyone can act on. It is still kept — as
 * `ReceiverStatus.Stage.Failed.technicalDetail`, shown when technical details
 * are switched on, and in the protocol log either way — because it is exactly
 * what is needed when something really is wrong.
 *
 * Pure, so the mapping is unit-tested without a receiver.
 */
object RaopFailure {

    /**
     * A short sentence naming the receiver and, wherever the cause allows it,
     * what to try. Failures the user can do nothing about say so plainly
     * rather than implying an action that will not help.
     *
     * [throughVpn] is whether a VPN on this phone carries the traffic to the
     * receiver. It turns a silence into a diagnosis: a speaker on the local
     * network cannot answer through a tunnel, and "check it is switched on"
     * would send someone to the wrong end of the room.
     */
    fun describe(receiverName: String, cause: Throwable, throughVpn: Boolean = false): String {
        if (throughVpn && unanswered(cause)) {
            return "$receiverName did not answer: a VPN on this phone is routing " +
                "AirTone's traffic to it. Exclude AirTone from the VPN, or switch the VPN off."
        }
        return describeCause(receiverName, cause)
    }

    private fun describeCause(receiverName: String, cause: Throwable): String = when (cause) {
        is ReceiverBusyException ->
            "$receiverName is already playing from another device. Stop it there first."

        is AuthenticationException ->
            "$receiverName needs a password."

        // The receiver's port is closed: it answered, but nothing is listening.
        // Almost always a speaker that is powered down or still booting. Android
        // wraps other connect-time errnos in the same type, so those go by errno.
        is ConnectException -> if (refused(cause)) {
            "$receiverName refused the connection. Check it is switched on."
        } else {
            describeIoFailure(receiverName, cause)
        }

        // Before SocketTimeoutException in spirit though not in type: this one
        // means every channel went quiet, which is a stronger statement than a
        // single request timing out, and deserves its own sentence.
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

    /**
     * Failures that say only that nothing came back -- which is all a VPN in
     * the way ever looks like. A refusal, a password prompt or a protocol
     * error is an answer, and is reported as one whatever the route.
     */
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

    /**
     * Generic socket failures, distinguished by the errno the platform puts in
     * the message. Android surfaces these as plain `IOException` or
     * `ErrnoException` rather than a dedicated type, so the string is the only
     * thing left to go on.
     */
    private fun describeIoFailure(receiverName: String, cause: IOException): String {
        val text = cause.message.orEmpty()
        return when {
            "ENETUNREACH" in text || "ENETDOWN" in text ->
                "This phone lost its Wi-Fi connection."

            // The Android 17 local-network permission presents exactly like
            // this, and is by far the likeliest cause of it.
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
