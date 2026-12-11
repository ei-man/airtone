package com.airtone.dlna

/** The AVTransport service: what plays. Instance 0 is the only one a renderer has. */
class AvTransport(private val soap: SoapClient, private val controlUrl: String) {

    data class TransportInfo(val state: String, val status: String)

    fun setUri(uri: String, metadata: String) {
        call("SetAVTransportURI", "CurrentURI" to uri, "CurrentURIMetaData" to metadata)
    }

    fun play() {
        call("Play", "Speed" to "1")
    }

    fun stop() {
        call("Stop")
    }

    fun transportInfo(): TransportInfo {
        val response = call("GetTransportInfo")
        return TransportInfo(
            state = Xml.tagValue(response, "CurrentTransportState").orEmpty(),
            status = Xml.tagValue(response, "CurrentTransportStatus").orEmpty(),
        )
    }

    fun currentUri(): String? = Xml.tagValue(call("GetMediaInfo"), "CurrentURI")

    private fun call(action: String, vararg arguments: Pair<String, String>): String =
        soap.call(controlUrl, SERVICE, action, listOf("InstanceID" to "0", *arguments))

    companion object {
        const val SERVICE = "urn:schemas-upnp-org:service:AVTransport:1"
    }
}

/** The RenderingControl service: how loud. */
class RenderingControl(private val soap: SoapClient, private val controlUrl: String) {

    fun setVolume(percent: Int) {
        soap.call(
            controlUrl, SERVICE, "SetVolume",
            listOf("InstanceID" to "0", "Channel" to "Master", "DesiredVolume" to percent.coerceIn(0, 100).toString()),
        )
    }

    companion object {
        const val SERVICE = "urn:schemas-upnp-org:service:RenderingControl:1"
    }
}

/**
 * The DIDL-Lite sent alongside the URI; the protocolInfo is where a renderer
 * is told the stream is live and not seekable.
 */
object Didl {
    /** Live, not seekable, no conversion; the DLNA flags a streaming source declares. */
    const val CONTENT_FEATURES =
        "DLNA.ORG_OP=00;DLNA.ORG_CI=0;DLNA.ORG_FLAGS=01700000000000000000000000000000"

    fun audioItem(title: String, url: String, mimeType: String = "audio/wav", album: String? = null): String =
        "<DIDL-Lite xmlns=\"urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/\" " +
            "xmlns:dc=\"http://purl.org/dc/elements/1.1/\" " +
            "xmlns:upnp=\"urn:schemas-upnp-org:metadata-1-0/upnp/\">" +
            "<item id=\"1\" parentID=\"0\" restricted=\"1\">" +
            "<dc:title>${Xml.escape(title)}</dc:title>" +
            (album?.let { "<upnp:album>${Xml.escape(it)}</upnp:album>" } ?: "") +
            "<upnp:class>object.item.audioItem.musicTrack</upnp:class>" +
            "<res protocolInfo=\"http-get:*:$mimeType:$CONTENT_FEATURES\">${Xml.escape(url)}</res>" +
            "</item></DIDL-Lite>"
}
