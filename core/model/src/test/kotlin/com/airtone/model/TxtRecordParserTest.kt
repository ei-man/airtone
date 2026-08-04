package com.airtone.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * TXT decoding is the most receiver-specific part of discovery and the easiest
 * to get subtly wrong, so the records below are modelled on what the target
 * hardware actually advertises.
 */
class TxtRecordParserTest {

    @Test
    fun parsesTypicalAirPlay2SpeakerRecord() {
        val caps = TxtRecordParser.parse(
            mapOf(
                "txtvers" to "1",
                "cn" to "0,1,2,3",
                "et" to "0,3,5",
                "sr" to "44100",
                "ss" to "16",
                "ch" to "2",
                "pw" to "false",
                "md" to "0,1,2",
                "tp" to "UDP",
                "vs" to "366.0",
                "am" to "Sonos One",
                "pk" to "b07d0b1e5a...",
            ),
        )

        assertEquals(44100, caps.sampleRate)
        assertEquals(16, caps.sampleSize)
        assertEquals(2, caps.channels)
        assertFalse(caps.requiresPassword)
        assertTrue(caps.metadata.text)
        assertTrue(caps.metadata.artwork)
        assertTrue(caps.metadata.progress)
        assertTrue(caps.isAirPlay2Capable)
        assertEquals("Sonos One", caps.model)
    }

    /** PCM is lossless and costs no CPU, so it must win over ALAC. */
    @Test
    fun prefersUncompressedPcmOverAlac() {
        val caps = TxtRecordParser.parse(mapOf("cn" to "0,1", "et" to "0"))
        assertEquals(AudioCodec.PCM, caps.preferredCodec)
    }

    @Test
    fun fallsBackToAlacWhenPcmUnavailable() {
        val caps = TxtRecordParser.parse(mapOf("cn" to "1,2,3", "et" to "0"))
        assertEquals(AudioCodec.ALAC, caps.preferredCodec)
    }

    /** Lossy codecs must never be selected, even if they are all that is offered. */
    @Test
    fun refusesLossyOnlyReceiver() {
        val caps = TxtRecordParser.parse(mapOf("cn" to "2,3", "et" to "0"))
        assertNull(caps.preferredCodec)
        assertFalse(caps.isSupported)
        assertTrue(caps.unsupportedReason!!.contains("lossless"))
    }

    @Test
    fun prefersNoEncryptionButAcceptsRsa() {
        assertEquals(
            EncryptionType.NONE,
            TxtRecordParser.parse(mapOf("cn" to "1", "et" to "0,1")).preferredEncryption,
        )
        assertEquals(
            EncryptionType.RSA,
            TxtRecordParser.parse(mapOf("cn" to "1", "et" to "1")).preferredEncryption,
        )
    }

    /** FairPlay and MFi cannot be satisfied; say so rather than failing later. */
    @Test
    fun reportsFairPlayOnlyReceiverAsUnsupported() {
        val caps = TxtRecordParser.parse(mapOf("cn" to "1", "et" to "3,5"))
        assertNull(caps.preferredEncryption)
        assertFalse(caps.isSupported)
        assertTrue(caps.unsupportedReason!!.contains("encryption"))
    }

    @Test
    fun detectsPasswordRequirement() {
        assertTrue(TxtRecordParser.parse(mapOf("pw" to "true")).requiresPassword)
        assertTrue(TxtRecordParser.parse(mapOf("pw" to "1")).requiresPassword)
        assertFalse(TxtRecordParser.parse(mapOf("pw" to "false")).requiresPassword)
        assertFalse(TxtRecordParser.parse(emptyMap()).requiresPassword)
    }

    /** Receivers are inconsistent about TXT key case. */
    @Test
    fun treatsKeysCaseInsensitively() {
        val caps = TxtRecordParser.parse(mapOf("CN" to "0,1", "ET" to "0", "PW" to "true"))
        assertEquals(AudioCodec.PCM, caps.preferredCodec)
        assertTrue(caps.requiresPassword)
    }

    /** Absent keys must fall back to the RAOP defaults, not zero. */
    @Test
    fun appliesRaopDefaultsForMissingKeys() {
        val caps = TxtRecordParser.parse(mapOf("cn" to "1"))
        assertEquals(Capabilities.DEFAULT_SAMPLE_RATE, caps.sampleRate)
        assertEquals(Capabilities.DEFAULT_SAMPLE_SIZE, caps.sampleSize)
        assertEquals(Capabilities.DEFAULT_CHANNELS, caps.channels)
        // No `et` at all is treated as "no encryption", which is what
        // receivers omitting the key mean in practice.
        assertEquals(EncryptionType.NONE, caps.preferredEncryption)
    }

    @Test
    fun retainsUnrecognisedKeysForDiagnostics() {
        val caps = TxtRecordParser.parse(mapOf("cn" to "1", "et" to "0", "sf" to "0x4"))
        assertEquals("0x4", caps.unknownKeys["sf"])
    }

    @Test
    fun rejectsReceiverWithoutUdpTransport() {
        val caps = TxtRecordParser.parse(mapOf("cn" to "1", "et" to "0", "tp" to "TCP"))
        assertFalse(caps.isSupported)
        assertTrue(caps.unsupportedReason!!.contains("UDP"))
    }

    @Test
    fun stripsMacPrefixFromServiceName() {
        assertEquals("Sonos One", Receiver.displayNameFrom("B8E937A1B2C3@Sonos One"))
        assertEquals("Denon AVR", Receiver.displayNameFrom("Denon AVR"))
    }
}
