package com.airtone.protocol

import com.airtone.model.Fix
import com.airtone.model.ReceiverHungUpException
import java.io.EOFException
import java.io.IOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.PortUnreachableException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

/**
 * Turns a failure into a sentence for the person holding the phone, and the
 * phone setting that would clear it where there is one. The raw exception goes
 * to `ReceiverStatus.Stage.Failed.technicalDetail` and the log.
 */
object RaopFailure {

    data class Explanation(val message: String, val fix: Fix? = null)

    fun describe(receiverName: String, cause: Throwable, throughVpn: Boolean = false): String =
        explain(receiverName, cause, throughVpn).message

    /**
     * Names the receiver and, where the cause allows, what to try. [throughVpn]:
     * a VPN carries the traffic, which explains a receiver that never answers.
     */
    fun explain(receiverName: String, failure: Throwable, throughVpn: Boolean = false): Explanation {
        // Only a marker that the connect itself failed; the reason is inside.
        val cause = (failure as? ReceiverUnreachableException)?.cause ?: failure
        // Silence, or a subnet router that carries the handshake from the
        // tunnel's address, which the speaker turns down (Tailscale: 400, then
        // 520 over AirPlay 1).
        if (throughVpn && (unanswered(cause) || cause is RaopProtocolException)) {
            return Explanation("A VPN is blocking $receiverName. Exclude AirTone from it or turn it off.", Fix.VPN)
        }
        return explainCause(receiverName, cause)
    }

    private fun explainCause(receiverName: String, cause: Throwable): Explanation = when (cause) {
        is ReceiverBusyException ->
            Explanation("$receiverName is already playing from another device. Stop it there first.")

        is AuthenticationException -> if (cause.rejected) {
            Explanation("Wrong password for $receiverName.")
        } else {
            Explanation("$receiverName needs a password.")
        }

        // Port closed: usually a speaker off or booting. Android wraps other
        // connect errnos in this type too.
        is ConnectException -> if (refused(cause)) {
            Explanation("$receiverName refused the connection. Check it is switched on.")
        } else {
            explainIoFailure(receiverName, cause)
        }

        // Several requests in a row went unanswered, not just one.
        is ControlChannelSilentException ->
            Explanation("$receiverName stopped responding. Check it is switched on and on this Wi-Fi.")

        is ReceiverHungUpException ->
            Explanation("Another device took over $receiverName, or it was stopped there.")

        is SocketTimeoutException ->
            Explanation("$receiverName did not answer. Check it is switched on and on this Wi-Fi.")

        is UnknownHostException ->
            Explanation("Could not find $receiverName on the network.")

        is NoRouteToHostException, is PortUnreachableException ->
            Explanation("Could not reach $receiverName. It may be on a different network.")

        is RaopProtocolException ->
            Explanation("$receiverName would not accept the stream.")

        is EOFException ->
            Explanation("$receiverName closed the connection.")

        // Ordering matters: the specific IOExceptions above are all subclasses.
        is IOException -> explainIoFailure(receiverName, cause)

        else -> Explanation("Could not stream to $receiverName.")
    }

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
    private fun explainIoFailure(receiverName: String, cause: IOException): Explanation {
        val text = cause.message.orEmpty()
        return when {
            "ENETUNREACH" in text || "ENETDOWN" in text ->
                Explanation("This phone lost its Wi-Fi connection.", Fix.WIFI)

            // Most likely the Android 17 local-network permission.
            "EPERM" in text || "EACCES" in text ->
                Explanation("Can't reach $receiverName. Allow AirTone to use the local network.", Fix.LOCAL_NETWORK)

            "ECONNRESET" in text || "EPIPE" in text ->
                Explanation("$receiverName closed the connection.")

            "EHOSTUNREACH" in text ->
                Explanation("Could not reach $receiverName. It may be on a different network.")

            else -> Explanation("Could not reach $receiverName.")
        }
    }
}
