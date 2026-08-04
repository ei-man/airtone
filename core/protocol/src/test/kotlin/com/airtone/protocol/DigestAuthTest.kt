package com.airtone.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DigestAuthTest {

    /**
     * Hashes checked against the worked example in RFC 2617 §3.5, so an
     * ordering or separator mistake in HA1/HA2 cannot pass.
     */
    @Test
    fun matchesRfc2617WorkedExample() {
        assertEquals(
            "939e7578ed9e3c518a452acee763bce9",
            md5Hex("Mufasa:testrealm@host.com:Circle Of Life"),
        )
        assertEquals(
            "39aff3a2bab6126f332b942af96d3366",
            md5Hex("GET:/dir/index.html"),
        )
    }

    @Test
    fun buildsCredentialsFromChallenge() {
        val challenge = """Digest realm="raop", nonce="abc123""""

        val header = buildDigestAuthorization(
            challenge = challenge,
            method = "ANNOUNCE",
            uri = "rtsp://192.168.2.10/1234",
            password = "secret",
        )

        // RAOP receivers expect the iTunes username specifically.
        assertTrue(header.contains("""username="iTunes""""))
        assertTrue(header.contains("""realm="raop""""))
        assertTrue(header.contains("""nonce="abc123""""))
        assertTrue(header.contains("""uri="rtsp://192.168.2.10/1234""""))

        val ha1 = md5Hex("iTunes:raop:secret")
        val ha2 = md5Hex("ANNOUNCE:rtsp://192.168.2.10/1234")
        assertTrue(header.contains("""response="${md5Hex("$ha1:abc123:$ha2")}""""))
    }

    /** Each request signs its own method and URI, so credentials differ per request. */
    @Test
    fun responseDependsOnMethodAndUri() {
        val challenge = """Digest realm="raop", nonce="abc123""""
        val announce = buildDigestAuthorization(challenge, "ANNOUNCE", "/a", "pw")
        val record = buildDigestAuthorization(challenge, "RECORD", "/a", "pw")
        val other = buildDigestAuthorization(challenge, "ANNOUNCE", "/b", "pw")

        assertTrue(announce != record)
        assertTrue(announce != other)
    }

    @Test(expected = AuthenticationException::class)
    fun rejectsChallengeWithoutNonce() {
        buildDigestAuthorization("""Digest realm="raop"""", "OPTIONS", "*", "pw")
    }
}
