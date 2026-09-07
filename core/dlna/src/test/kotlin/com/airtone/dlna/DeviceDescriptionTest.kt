package com.airtone.dlna

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class DeviceDescriptionTest {

    private fun fixture(name: String): String =
        checkNotNull(javaClass.getResourceAsStream("/$name")) { "missing $name" }
            .readBytes().toString(Charsets.UTF_8)

    @Test
    fun `finds the renderer embedded in a Sonos ZonePlayer`() {
        val renderer = DeviceDescription.parseRenderer(
            fixture("sonos-description.xml"), "http://192.168.2.191:1400/xml/device_description.xml",
        )
        assertNotNull(renderer)
        renderer!!
        assertEquals("Gym", renderer.displayName)
        assertEquals("Gym - Sonos One Media Renderer - RINCON_000E58A1B2C301400", renderer.friendlyName)
        assertEquals("uuid:RINCON_000E58A1B2C301400_MR", renderer.endpoint.udn)
        assertEquals("http://192.168.2.191:1400/MediaRenderer/AVTransport/Control", renderer.endpoint.avTransportUrl)
        assertEquals(
            "http://192.168.2.191:1400/MediaRenderer/RenderingControl/Control",
            renderer.endpoint.renderingControlUrl,
        )
        assertEquals("Sonos One", renderer.endpoint.model)
        assertEquals("Sonos, Inc.", renderer.endpoint.manufacturer)
        assertEquals(1400, renderer.endpoint.port)
    }

    @Test
    fun `finds the renderer embedded in a Denon AiosDevice`() {
        val renderer = DeviceDescription.parseRenderer(
            fixture("denon-description.xml"), "http://192.168.2.104:60006/upnp/desc/aios_device/aios_device.xml",
        )
        assertNotNull(renderer)
        renderer!!
        assertEquals("Living Room", renderer.displayName)
        assertEquals("uuid:b2aa9911-69c2-102e-0080-0005cda1b2a1", renderer.endpoint.udn)
        assertEquals("http://192.168.2.104:60006/upnp/control/renderer_dvc/AVTransport", renderer.endpoint.avTransportUrl)
        assertEquals("Denon AVC-X3800H", renderer.endpoint.model)
        assertEquals("Denon", renderer.endpoint.manufacturer)
        assertEquals(60006, renderer.endpoint.port)
    }

    @Test
    fun `honours URLBase and absolute control URLs`() {
        val xml = """
            <?xml version="1.0"?>
            <root xmlns="urn:schemas-upnp-org:device-1-0">
              <URLBase>http://10.0.0.5:8080/base/</URLBase>
              <device>
                <deviceType>urn:schemas-upnp-org:device:MediaRenderer:2</deviceType>
                <friendlyName>Desk</friendlyName>
                <UDN>uuid:abc</UDN>
                <serviceList>
                  <service>
                    <serviceType>urn:schemas-upnp-org:service:AVTransport:2</serviceType>
                    <controlURL>av/control</controlURL>
                  </service>
                  <service>
                    <serviceType>urn:schemas-upnp-org:service:RenderingControl:1</serviceType>
                    <controlURL>http://10.0.0.5:9000/rc</controlURL>
                  </service>
                </serviceList>
              </device>
            </root>
        """.trimIndent()
        val renderer = DeviceDescription.parseRenderer(xml, "http://10.0.0.5:8080/desc.xml")!!
        assertEquals("Desk", renderer.displayName)
        assertEquals("http://10.0.0.5:8080/base/av/control", renderer.endpoint.avTransportUrl)
        assertEquals("http://10.0.0.5:9000/rc", renderer.endpoint.renderingControlUrl)
        assertNull(renderer.endpoint.model)
    }

    @Test
    fun `a device without AVTransport is not a renderer`() {
        val xml = """
            <root><device>
              <deviceType>urn:schemas-upnp-org:device:MediaRenderer:1</deviceType>
              <friendlyName>Mute</friendlyName><UDN>uuid:x</UDN>
              <serviceList><service>
                <serviceType>urn:schemas-upnp-org:service:RenderingControl:1</serviceType>
                <controlURL>/rc</controlURL>
              </service></serviceList>
            </device></root>
        """.trimIndent()
        assertNull(DeviceDescription.parseRenderer(xml, "http://h/d.xml"))
        assertNull(DeviceDescription.parseRenderer("not xml at all", "http://h/d.xml"))
        assertNull(DeviceDescription.parseRenderer("<root><device><deviceType>urn:schemas-upnp-org:device:MediaServer:1</deviceType></device></root>", "http://h/d.xml"))
    }

    @Test
    fun `display names`() {
        assertEquals("Gym", DeviceDescription.displayNameFrom("Gym - Sonos One Media Renderer - RINCON_000E58A1B2C301400"))
        assertEquals("Living Room", DeviceDescription.displayNameFrom("Living Room"))
        assertEquals("A - B", DeviceDescription.displayNameFrom("A - B"))
    }
}
