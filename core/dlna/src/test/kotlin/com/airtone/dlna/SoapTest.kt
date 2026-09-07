package com.airtone.dlna

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SoapTest {

    @Test
    fun `envelope carries the action and escaped arguments`() {
        val body = SoapClient.envelope(
            AvTransport.SERVICE, "SetAVTransportURI",
            listOf("InstanceID" to "0", "CurrentURI" to "http://h/a?b=1&c=2", "CurrentURIMetaData" to "<DIDL-Lite/>"),
        )
        assertEquals(
            "<?xml version=\"1.0\" encoding=\"utf-8\"?>" +
                "<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\" " +
                "s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\">" +
                "<s:Body><u:SetAVTransportURI xmlns:u=\"urn:schemas-upnp-org:service:AVTransport:1\">" +
                "<InstanceID>0</InstanceID>" +
                "<CurrentURI>http://h/a?b=1&amp;c=2</CurrentURI>" +
                "<CurrentURIMetaData>&lt;DIDL-Lite/&gt;</CurrentURIMetaData>" +
                "</u:SetAVTransportURI></s:Body></s:Envelope>",
            body,
        )
    }

    @Test
    fun `response arguments are read and unescaped`() {
        val response = SoapResponse(
            "<s:Envelope><s:Body><u:GetTransportInfoResponse>" +
                "<CurrentTransportState>PLAYING</CurrentTransportState>" +
                "<Track>&lt;x&gt;</Track>" +
                "</u:GetTransportInfoResponse></s:Body></s:Envelope>",
        )
        assertEquals("PLAYING", response.argument("CurrentTransportState"))
        assertEquals("<x>", response.argument("Track"))
        assertNull(response.argument("Missing"))
    }

    @Test
    fun `DIDL item names the stream and its format`() {
        val didl = Didl.audioItem("AirTone", "http://10.0.0.2:5000/stream/ab.wav")
        assertEquals(
            "<DIDL-Lite xmlns=\"urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/\" " +
                "xmlns:dc=\"http://purl.org/dc/elements/1.1/\" " +
                "xmlns:upnp=\"urn:schemas-upnp-org:metadata-1-0/upnp/\">" +
                "<item id=\"1\" parentID=\"0\" restricted=\"1\"><dc:title>AirTone</dc:title>" +
                "<upnp:class>object.item.audioItem.musicTrack</upnp:class>" +
                "<res protocolInfo=\"http-get:*:audio/wav:${Didl.CONTENT_FEATURES}\">" +
                "http://10.0.0.2:5000/stream/ab.wav</res></item></DIDL-Lite>",
            didl,
        )
    }
}
