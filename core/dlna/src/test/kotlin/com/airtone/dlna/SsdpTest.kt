package com.airtone.dlna

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SsdpTest {

    @Test
    fun `search request is a well-formed M-SEARCH`() {
        val text = Ssdp.searchRequest().toString(Charsets.US_ASCII)
        assertTrue(text.startsWith("M-SEARCH * HTTP/1.1\r\n"))
        assertTrue(text.contains("HOST: 239.255.255.250:1900\r\n"))
        assertTrue(text.contains("MAN: \"ssdp:discover\"\r\n"))
        assertTrue(text.contains("ST: ${Ssdp.MEDIA_RENDERER}\r\n"))
        assertTrue(text.endsWith("\r\n\r\n"))
    }

    @Test
    fun `parses a Sonos reply`() {
        val reply = Ssdp.parseReply(
            ("HTTP/1.1 200 OK\r\n" +
                "CACHE-CONTROL: max-age = 1800\r\n" +
                "EXT:\r\n" +
                "LOCATION: http://192.168.2.191:1400/xml/device_description.xml\r\n" +
                "SERVER: Linux UPnP/1.0 Sonos/83.1-61220 (ZPS18)\r\n" +
                "ST: urn:schemas-upnp-org:device:MediaRenderer:1\r\n" +
                "USN: uuid:RINCON_000E58A1B2C301400_MR::urn:schemas-upnp-org:device:MediaRenderer:1\r\n" +
                "\r\n").toByteArray(),
        )!!
        assertEquals("http://192.168.2.191:1400/xml/device_description.xml", reply.location)
        assertEquals("uuid:RINCON_000E58A1B2C301400_MR::urn:schemas-upnp-org:device:MediaRenderer:1", reply.usn)
        assertEquals("Linux UPnP/1.0 Sonos/83.1-61220 (ZPS18)", reply.server)
    }

    @Test
    fun `ignores what is not a reply`() {
        assertNull(Ssdp.parseReply("NOTIFY * HTTP/1.1\r\nLOCATION: http://x\r\nUSN: u\r\n\r\n".toByteArray()))
        assertNull(Ssdp.parseReply("HTTP/1.1 200 OK\r\nUSN: u\r\n\r\n".toByteArray()))
        assertNull(Ssdp.parseReply("HTTP/1.1 200 OK\r\nLOCATION: ftp://x\r\nUSN: u\r\n\r\n".toByteArray()))
        assertNull(Ssdp.parseReply(ByteArray(0)))
    }
}
