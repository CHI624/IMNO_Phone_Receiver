package com.victoragbara.imno_phone_receiver

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MeshVpnManagerTest {

    @Test
    fun parsesDerpRelayedRunningMeshStatusCorrectly() {
        val raw = """
            {
              "role": "receiver",
              "backendState": "Running",
              "tailscaleIp": "100.64.0.1",
              "hostname": "imno-phone",
              "resolvedPeer": "100.64.0.2",
              "peerOnline": true,
              "peerRelay": "ord",
              "peerCurAddr": "",
              "transportMode": "DERP_HTTPS_RELAY(ord)",
              "activeStreams": 1,
              "totalStreams": 3,
              "bytesForwarded": 245760,
              "authUrl": "",
              "lastError": ""
            }
        """.trimIndent()

        val status = MeshVpnManager.parseStatusJson(raw, enabled = true, processAlive = true)
        assertNotNull(status)
        assertTrue(status!!.isOnline)
        assertEquals("100.64.0.1", status.tailscaleIp)
        assertEquals("100.64.0.2", status.resolvedPeer)
        assertTrue(status.peerOnline)
        assertEquals("DERP_HTTPS_RELAY(ord)", status.transportMode)
        assertEquals("🌐 100.64.0.1 [DERP]", status.shortBadge())
        assertEquals(245760L, status.bytesForwarded)
    }

    @Test
    fun parsesNeedsLoginMeshStatusBadge() {
        val raw = """{"backendState":"NeedsLogin","tailscaleIp":"","authUrl":"https://login.tailscale.com/a/1234"}"""
        val status = MeshVpnManager.parseStatusJson(raw, enabled = true, processAlive = true)
        assertNotNull(status)
        assertFalse(status!!.isOnline)
        assertEquals("https://login.tailscale.com/a/1234", status.authUrl)
        assertEquals("🌐 Mesh:LoginNeeded", status.shortBadge())
    }

    @Test
    fun wifiDirectMeshSsidAndPassphraseMeetAndroidRequirements() {
        assertTrue(WifiDirectMeshServer.isValidAndroidDirectSsid(WifiDirectMeshServer.MESH_SSID))
        assertTrue(WifiDirectMeshServer.MESH_PASSPHRASE.length in 8..63)
        assertFalse(WifiDirectMeshServer.isValidAndroidDirectSsid("IMNO-BadName"))
    }

    @Test
    fun publicRelayDerivesDeterministicChannelHashAndRoundTripsMqttPublish() {
        val hash1 = PublicRelayWsBridgeServer.deriveChannelHash(PublicRelayWsBridgeServer.DEFAULT_ROOM_CODE)
        val hash2 = PublicRelayWsBridgeServer.deriveChannelHash(PublicRelayWsBridgeServer.DEFAULT_ROOM_CODE)
        assertEquals(16, hash1.length)
        assertEquals(hash1, hash2)

        val topic = "imno/v1/$hash1/c2s"
        val payload = PublicRelayWsBridgeServer.buildControlFrame(2, 42, 7, "hello-pal3".toByteArray())
        val pkt = PublicRelayWsBridgeServer.buildMqttPublish(topic, payload, retain = false)
        assertEquals(0x30.toByte(), pkt[0])
        val parsed = PublicRelayWsBridgeServer.parseMqttPublish(pkt[0], pkt.copyOfRange(2, pkt.size))
        assertNotNull(parsed)
        assertEquals(topic, parsed!!.first)
        assertEquals(payload.size, parsed.second.size)
    }
}
