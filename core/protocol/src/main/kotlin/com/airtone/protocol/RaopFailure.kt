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
     */
    fun describe(receiverName: String, cause: Throwable): String = when (cause) {
        is ReceiverBusyException ->
            "$receiverName is already playing from another device. Stop it there first."

        is AuthenticationException ->
            "$receiverName needs a password."

        // The receiver's port is closed: it answered, but nothing is listening.
        // Almost always a speaker that is powered down or still booting.
        is ConnectException ->
            "$receiverName refused the connection. Check it is switched on."

        // Before SocketTimeoutException in spirit though not in type: this one
        // means every channel went quiet, which is a stronger statement than a
        // single request timing out, and deserves its own sentence.
        is ControlChannelSilentException ->
            "$receiverName stopped responding. Check it is switched on and on this Wi-Fi."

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
