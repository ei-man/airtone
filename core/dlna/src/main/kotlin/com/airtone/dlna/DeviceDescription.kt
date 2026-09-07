package com.airtone.dlna

import com.airtone.model.DlnaEndpoint
import java.io.StringReader
import java.net.URL
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory
import org.w3c.dom.Element
import org.w3c.dom.Node
import org.xml.sax.InputSource

/**
 * A MediaRenderer as its device description presents it. [displayName] is
 * what the user should see; [friendlyName] is the string on the wire.
 */
data class RendererDescription(
    val friendlyName: String,
    val displayName: String,
    val endpoint: DlnaEndpoint,
)

/**
 * Reads UPnP device descriptions. The renderer is usually not the root: a
 * Sonos advertises a `ZonePlayer` and a Denon an `AiosDevice`, each with the
 * `MediaRenderer` as one of several embedded devices, so the whole tree is
 * searched.
 */
object DeviceDescription {

    private const val MEDIA_RENDERER = "urn:schemas-upnp-org:device:MediaRenderer:"
    private const val AV_TRANSPORT = "urn:schemas-upnp-org:service:AVTransport:"
    private const val RENDERING_CONTROL = "urn:schemas-upnp-org:service:RenderingControl:"

    /**
     * The first MediaRenderer in [xml] that has an AVTransport service, or null.
     * Relative control URLs resolve against `URLBase` when present and
     * otherwise against [location], the URL the description came from.
     */
    fun parseRenderer(xml: String, location: String): RendererDescription? {
        val root = runCatching { parse(xml).documentElement }.getOrNull() ?: return null
        val base = root.child("URLBase")?.text()?.takeIf { it.isNotBlank() } ?: location
        val device = devices(root).firstOrNull {
            it.child("deviceType")?.text().orEmpty().startsWith(MEDIA_RENDERER)
        } ?: return null

        val services = device.child("serviceList")?.children("service").orEmpty()
        fun controlUrl(type: String): String? = services
            .firstOrNull { it.child("serviceType")?.text().orEmpty().startsWith(type) }
            ?.child("controlURL")?.text()?.takeIf { it.isNotBlank() }
            ?.let { runCatching { URL(URL(base), it).toString() }.getOrNull() }

        val avTransport = controlUrl(AV_TRANSPORT) ?: return null
        val udn = device.child("UDN")?.text()?.takeIf { it.isNotBlank() } ?: return null
        val friendlyName = device.child("friendlyName")?.text().orEmpty().ifBlank { udn }
        return RendererDescription(
            friendlyName = friendlyName,
            displayName = displayNameFrom(friendlyName),
            endpoint = DlnaEndpoint(
                udn = udn,
                descriptionUrl = location,
                avTransportUrl = avTransport,
                renderingControlUrl = controlUrl(RENDERING_CONTROL),
                model = device.child("modelName")?.text()?.takeIf { it.isNotBlank() },
                manufacturer = device.child("manufacturer")?.text()?.takeIf { it.isNotBlank() },
            ),
        )
    }

    /**
     * A Sonos names its renderer `Gym - Sonos One Media Renderer - RINCON_…`;
     * only the room is worth showing. Anything else is used as it comes.
     */
    fun displayNameFrom(friendlyName: String): String =
        SONOS_NAME.matchEntire(friendlyName)?.groupValues?.get(1)?.trim()
            ?.ifBlank { null } ?: friendlyName.trim()

    private val SONOS_NAME = Regex("""(.*) - .* - RINCON_\w+""")

    /** Every `device` element, root first, then embedded ones depth-first. */
    private fun devices(root: Element): List<Element> {
        val out = ArrayList<Element>()
        fun walk(device: Element) {
            out += device
            device.child("deviceList")?.children("device")?.forEach(::walk)
        }
        root.child("device")?.let(::walk)
        return out
    }

    private fun parse(xml: String): org.w3c.dom.Document {
        val factory = DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = false
            isExpandEntityReferences = false
            // Never fetch anything the description points at.
            runCatching { setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true) }
            runCatching { setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
            runCatching { setFeature("http://xml.org/sax/features/external-general-entities", false) }
            runCatching { setFeature("http://xml.org/sax/features/external-parameter-entities", false) }
        }
        return factory.newDocumentBuilder().parse(InputSource(StringReader(xml)))
    }

    private fun Element.children(name: String): List<Element> {
        val nodes = childNodes
        val out = ArrayList<Element>()
        for (i in 0 until nodes.length) {
            val node = nodes.item(i)
            if (node.nodeType == Node.ELEMENT_NODE && localNameOf(node) == name) out += node as Element
        }
        return out
    }

    private fun Element.child(name: String): Element? = children(name).firstOrNull()

    private fun Element.text(): String = textContent.orEmpty().trim()

    private fun localNameOf(node: Node): String = node.nodeName.substringAfter(':')
}
