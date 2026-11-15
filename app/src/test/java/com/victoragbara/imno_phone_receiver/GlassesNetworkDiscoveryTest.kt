package com.victoragbara.imno_phone_receiver

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GlassesNetworkDiscoveryTest {

    @Test
    fun prefersOnePlusWlan2HotspotOverClientWifi() {
        val wifi = GlassesNetworkDiscovery.LocalInterfaceInfo(
            name = "wlan0",
            ip = "10.44.63.154",
            prefixLength = 16,
            broadcastIp = "10.44.255.255",
            role = GlassesNetworkDiscovery.classifyInterface("wlan0")
        )
        val hotspot = GlassesNetworkDiscovery.LocalInterfaceInfo(
            name = "wlan2",
            ip = "10.189.83.69",
            prefixLength = 24,
            broadcastIp = "10.189.83.255",
            role = GlassesNetworkDiscovery.classifyInterface("wlan2")
        )

        val snapshot = GlassesNetworkDiscovery.buildSnapshot(listOf(wifi, hotspot))
        assertEquals("10.189.83.69", snapshot.preferredIp)
        assertEquals(GlassesNetworkDiscovery.InterfaceRole.HOTSPOT, snapshot.preferredRole)

        val hosts = GlassesNetworkDiscovery.extractCandidateHosts(snapshot.interfaces, includeLocalhost = false)
        assertTrue("Hotspot hosts should be ordered before Wi-Fi hosts", hosts.first().startsWith("10.189.83."))
        assertFalse("Local hotspot IP must not be scanned as a peer", hosts.contains("10.189.83.69"))
    }

    @Test
    fun choosesMatchingSubnetIpWhenMultipleInterfacesActive() {
        val wifi = GlassesNetworkDiscovery.LocalInterfaceInfo(
            name = "wlan0",
            ip = "192.168.1.25",
            prefixLength = 24,
            broadcastIp = "192.168.1.255",
            role = GlassesNetworkDiscovery.InterfaceRole.WIFI
        )
        val hotspot = GlassesNetworkDiscovery.LocalInterfaceInfo(
            name = "ap0",
            ip = "10.189.83.69",
            prefixLength = 24,
            broadcastIp = "10.189.83.255",
            role = GlassesNetworkDiscovery.InterfaceRole.HOTSPOT
        )

        val snapshot = GlassesNetworkDiscovery.buildSnapshot(listOf(wifi, hotspot))
        assertEquals(
            "10.189.83.69",
            GlassesNetworkDiscovery.chooseBestIpForPeer("10.189.83.124", snapshot.interfaces, snapshot.preferredIp)
        )
        assertEquals(
            "192.168.1.25",
            GlassesNetworkDiscovery.chooseBestIpForPeer("192.168.1.88", snapshot.interfaces, snapshot.preferredIp)
        )
    }

    @Test
    fun parsesDiscoveryProbePacketsAndRtspAnnouncements() {
        assertTrue(GlassesNetworkDiscovery.isDiscoveryProbePacket("IMNO_DISCOVER"))
        assertTrue(GlassesNetworkDiscovery.isDiscoveryProbePacket("SG_DISCOVER"))
        assertTrue(GlassesNetworkDiscovery.isDiscoveryProbePacket("""{"type":"discover"}"""))
        assertFalse(GlassesNetworkDiscovery.isDiscoveryProbePacket("""{"type":"hello"}"""))

        val jsonReply = GlassesNetworkDiscovery.buildDiscoveryPayloadJson("ws://10.189.83.69:8080/ingest", 8080)
        assertTrue(jsonReply.contains("ws://10.189.83.69:8080/ingest"))

        val rtspDirect = GlassesNetworkDiscovery.parseAnnouncedEndpointUrl(
            "rtsp://10.189.83.124:8554/live",
            "10.189.83.124"
        )
        assertNotNull(rtspDirect)
        assertEquals("rtsp://10.189.83.124:8554/live", rtspDirect?.url)

        val rtspJson = GlassesNetworkDiscovery.parseAnnouncedEndpointUrl(
            """{"rtspUrl":"10.189.83.124:8554/stream"}""",
            "10.189.83.124"
        )
        assertEquals("rtsp://10.189.83.124:8554/stream", rtspJson?.url)
        assertNull(GlassesNetworkDiscovery.parseAnnouncedEndpointUrl("garbage", "10.189.83.124"))
    }
}
