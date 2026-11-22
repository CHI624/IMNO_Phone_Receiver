package com.victoragbara.imno_glasses_streamer

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.net.ServerSocket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class GlassesStreamerProtocolTest {

    @Test
    fun discoveryResponseParsersResolveDynamicWsUrl() {
        val udpJson = """{"service":"imno-glasses-receiver","protocol":"ws-ingest-v1","wsPort":8080,"wsPath":"/ingest","wsUrl":"ws://10.80.144.141:8080/ingest"}"""
        val udpFound = PhoneReceiverFinder.extractDiscoveredPhoneFromUdpJson(udpJson, "10.80.144.141")
        assertNotNull(udpFound)
        assertEquals("ws://10.80.144.141:8080/ingest", udpFound!!.wsUrl)
        assertEquals("10.80.144.141", udpFound.host)
        assertEquals(8080, udpFound.port)

        val httpJson = """{"service":"imno-glasses-receiver","wsPort":8080,"wsPath":"/ingest","connected":false}"""
        val httpUrl = PhoneReceiverFinder.parseHttpDiscoverResponse(httpJson, "10.189.83.69", 8080)
        assertEquals("ws://10.189.83.69:8080/ingest", httpUrl)

        assertNull(PhoneReceiverFinder.extractDiscoveredPhoneFromUdpJson("{\"service\":\"other\"}", "10.0.0.1"))
    }

    @Test
    fun parsesAndClampsAbrStreamControlDirectives() {
        val ctrl = GlassesWebSocketClient.parseStreamControlDirective(
            """{"type":"ctrl","tier":"LOW","jpegQuality":35,"minIntervalMs":135,"reason":"rtt=240ms"}"""
        )
        assertNotNull(ctrl)
        assertEquals("LOW", ctrl!!.tier)
        assertEquals(35, ctrl.jpegQuality)
        assertEquals(135L, ctrl.minIntervalMs)

        // Out-of-range directives are clamped safely
        val clamped = GlassesWebSocketClient.parseStreamControlDirective(
            """{"type":"ctrl","tier":"EXTREME","jpegQuality":5,"minIntervalMs":999}"""
        )
        assertNotNull(clamped)
        assertEquals(CameraFrameStreamer.MIN_JPEG_QUALITY, clamped!!.jpegQuality)
        assertEquals(CameraFrameStreamer.MAX_FRAME_INTERVAL_MS, clamped.minIntervalMs)

        // Non-control HUD messages are ignored
        assertNull(GlassesWebSocketClient.parseStreamControlDirective("""{"type":"msg","text":"LEFT"}"""))
    }

    @Test
    fun videoPacketEncodingMatchesPhoneReceiverHeaderLayout() {
        val fakeJpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0x11, 0x22, 0xFF.toByte(), 0xD9.toByte())
        val packet = GlassesWebSocketClient.encodeVideoFramePacket(seq = 42, timestampMs = 1_794_537_120_000L, jpegBytes = fakeJpeg)

        assertEquals(12 + fakeJpeg.size, packet.size)
        val buf = ByteBuffer.wrap(packet).order(ByteOrder.BIG_ENDIAN)
        assertEquals(42, buf.int)
        assertEquals(1_794_537_120_000L, buf.long)
        val trailing = ByteArray(fakeJpeg.size)
        buf.get(trailing)
        assertArrayEquals(fakeJpeg, trailing)
    }

    @Test
    fun webSocketClientConnectsStreamsEchoesPingAndReceivesHudMessage() {
        val connectedLatch = CountDownLatch(1)
        val pongLatch = CountDownLatch(1)
        val frameLatch = CountDownLatch(1)
        val hudLatch = CountDownLatch(1)
        val receivedHud = AtomicReference("")
        val receivedFrameBytes = AtomicReference(ByteArray(0))

        val serverSocket = ServerSocket(0)
        val port = serverSocket.localPort
        val pingPayload = byteArrayOf(0x52, 0x54, 0x54, 0x50, 1, 2, 3, 4, 5, 6, 7, 8)
        val serverThread = Thread {
            serverSocket.accept().use { sock ->
                val binIn = BufferedInputStream(sock.getInputStream())
                val out = BufferedOutputStream(sock.getOutputStream())
                var wsKey = ""
                val line = StringBuilder()
                while (true) {
                    val b = binIn.read()
                    if (b == -1) break
                    val c = b.toChar()
                    if (c == '\n') {
                        val s = line.toString().trim()
                        line.clear()
                        if (s.isEmpty()) break
                        if (s.lowercase().startsWith("sec-websocket-key:")) {
                            wsKey = s.substringAfter(':').trim()
                        }
                    } else if (c != '\r') {
                        line.append(c)
                    }
                }
                val accept = Base64.getEncoder().encodeToString(
                    MessageDigest.getInstance("SHA-1").digest((wsKey + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").toByteArray())
                )
                out.write(
                    ("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: $accept\r\n\r\n")
                        .toByteArray(Charsets.US_ASCII)
                )
                out.flush()

                // Send unmasked PING and unmasked TEXT HUD message to client
                fun sendServerFrame(opcode: Int, data: ByteArray) {
                    out.write(0x80 or opcode)
                    out.write(data.size)
                    out.write(data)
                    out.flush()
                }
                sendServerFrame(0x09, pingPayload)
                sendServerFrame(0x01, """{"type":"msg","text":"⬅️ Left"}""".toByteArray(Charsets.UTF_8))

                // Read masked client frames (expect BINARY frame + PONG frame)
                val dIn = DataInputStream(binIn)
                repeat(2) {
                    val f0 = dIn.read()
                    val opcode = f0 and 0x0F
                    val f1 = dIn.read()
                    val len = (f1 and 0x7F)
                    val mask = ByteArray(4).also { dIn.readFully(it) }
                    val payload = ByteArray(len).also { dIn.readFully(it) }
                    for (i in payload.indices) {
                        payload[i] = (payload[i].toInt() xor mask[i % 4].toInt()).toByte()
                    }
                    if (opcode == 0x0A && payload.contentEquals(pingPayload)) pongLatch.countDown()
                    if (opcode == 0x02) {
                        receivedFrameBytes.set(payload)
                        frameLatch.countDown()
                    }
                }
            }
        }
        serverThread.isDaemon = true
        serverThread.start()

        val client = GlassesWebSocketClient(object : GlassesWebSocketClient.Listener {
            override fun onConnected(wsUrl: String) = connectedLatch.countDown()
            override fun onHudTextMessage(text: String) {
                receivedHud.set(text)
                hudLatch.countDown()
            }
            override fun onDisconnected(reason: String) = Unit
        })

        try {
            client.connectAsync("ws://127.0.0.1:$port/ingest")
            assertTrue("Client failed to connect", connectedLatch.await(3, TimeUnit.SECONDS))
            assertTrue("Client failed to receive HUD JSON", hudLatch.await(3, TimeUnit.SECONDS))
            assertTrue(receivedHud.get().contains("Left"))

            val fakeJpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xAA.toByte(), 0xFF.toByte(), 0xD9.toByte())
            assertTrue(client.sendCameraJpegFrame(seq = 7, timestampMs = 123456789L, jpegBytes = fakeJpeg))
            assertTrue("Server did not receive binary frame", frameLatch.await(3, TimeUnit.SECONDS))
            assertTrue("Client did not echo PING -> PONG", pongLatch.await(3, TimeUnit.SECONDS))
            assertEquals(12 + fakeJpeg.size, receivedFrameBytes.get().size)
        } finally {
            client.disconnect()
            serverSocket.close()
        }
    }
}
