package com.airtone.protocol

/**
 * HomeKit pair-setup M1-M4 with the transient PIN: a shared secret without a
 * stored pairing. Retried because the two sides' SRP encodings can disagree on
 * a value with a leading zero.
 */
internal fun RtspClient.pairTransient(log: (String) -> Unit): ByteArray {
    var lastError = "no attempt"
    repeat(PAIRING_ATTEMPTS) {
        pairingPost("/pair-pin-start", ByteArray(0))
        val m2 = Tlv8.decode(
            pairingPost(
                "/pair-setup",
                Tlv8.encode(Tlv8.METHOD to byteArrayOf(0), Tlv8.STATE to byteArrayOf(1), Tlv8.FLAGS to byteArrayOf(TRANSIENT_FLAG)),
            ),
        )
        m2[Tlv8.ERROR]?.let { throw RaopProtocolException("pair-setup refused (error ${it.firstOrNull()})") }
        val salt = m2[Tlv8.SALT] ?: throw RaopProtocolException("pair-setup sent no salt")
        val serverKey = m2[Tlv8.PUBLIC_KEY] ?: throw RaopProtocolException("pair-setup sent no public key")

        val srp = SrpClient(TRANSIENT_PIN)
        srp.process(salt, serverKey)
        val m4 = Tlv8.decode(
            pairingPost(
                "/pair-setup",
                Tlv8.encode(Tlv8.STATE to byteArrayOf(3), Tlv8.PUBLIC_KEY to srp.publicKey, Tlv8.PROOF to srp.proof),
            ),
        )
        val error = m4[Tlv8.ERROR]
        val proof = m4[Tlv8.PROOF]
        when {
            error != null -> lastError = "receiver rejected our proof (error ${error.firstOrNull()})"
            // Reject missing M4 server proofs instead of letting an unverified session through.
            proof == null || !srp.verifyServerProof(proof) -> lastError = "receiver's proof did not verify"
            else -> {
                log("paired (transient)")
                return srp.sessionKey
            }
        }
        log("pairing attempt failed: $lastError")
    }
    throw RaopProtocolException("transient pairing failed: $lastError")
}

private const val TRANSIENT_PIN = "3939"
private const val TRANSIENT_FLAG: Byte = 0x10
private const val PAIRING_ATTEMPTS = 3
