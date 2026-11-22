package com.victoragbara.imno_phone_receiver

import android.graphics.Bitmap
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class GlassesWebSocketServerTest {

    @Test
    fun rfc6455HandshakeAcceptKeyComputationMatchesStandard() {
        val clientKey = "dGhlIHNhbXBsZSBub25jZQ=="
        val guid = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
        val sha1 = MessageDigest.getInstance("SHA-1").digest((clientKey + guid).toByteArray(Charsets.US_ASCII))
        val expected = Base64.getEncoder().encodeToString(sha1)

        // RFC 6455 Section 1.3 test vector
        assertEquals("s3pPLMBiTxaQ9kYGzzhZRbK+xOo=", expected)

        val server = GlassesWebSocketServer(port = 0, listener = noopListener())
        assertEquals(expected, server.computeAcceptKey(clientKey))
    }

    @Test
    fun httpDiscoveryProbeDoesNotDropActiveWebSocketClient() {
        val startedLatch = CountDownLatch(1)
        val connectedLatch = CountDownLatch(1)
        val disconnectedCount = AtomicInteger(0)

        val server = GlassesWebSocketServer(
            port = 0,
            listener = object : GlassesWebSocketServer.Listener by noopListener() {
                override fun onServerStarted(port: Int) = startedLatch.countDown()
                override fun onClientConnected(clientAddress: String) = connectedLatch.countDown()
                override fun onClientDisconnected(clientAddress: String) {
                    disconnectedCount.incrementAndGet()
                }
            }
        )

        try {
            server.start()
            assertTrue(startedLatch.await(3, TimeUnit.SECONDS))
            val port = server.localPort()
            assertTrue(port > 0)

            openWebSocketClient(port).use { wsClient ->
                assertTrue(connectedLatch.await(3, TimeUnit.SECONDS))
                assertNotNull(server.connectedClientAddress.get())

                // Run an HTTP /discover probe while wsClient is streaming
                Socket("127.0.0.1", port).use { probe ->
                    val out = probe.getOutputStream()
                    out.write("GET /discover HTTP/1.1\r\nHost: localhost\r\n\r\n".toByteArray(Charsets.US_ASCII))
                    out.flush()
                    val reader = BufferedReader(InputStreamReader(probe.getInputStream()))
                    val status = reader.readLine()
                    assertTrue("Expected 200 OK for /discover, got $status", status?.contains("200 OK") == true)
                }

                Thread.sleep(100)
                assertEquals(0, disconnectedCount.get())
                assertNotNull(server.connectedClientAddress.get())
                assertFalse(wsClient.isClosed)
            }
        } finally {
            server.stop()
        }
    }

    @Test
    fun reconnectRaceDoesNotClearNewActiveClientSession() {
        val startedLatch = CountDownLatch(1)
        val connectCount = AtomicInteger(0)
        val disconnectCount = AtomicInteger(0)

        val server = GlassesWebSocketServer(
            port = 0,
            listener = object : GlassesWebSocketServer.Listener by noopListener() {
                override fun onServerStarted(port: Int) = startedLatch.countDown()
                override fun onClientConnected(clientAddress: String) {
                    connectCount.incrementAndGet()
                }

                override fun onClientDisconnected(clientAddress: String) {
                    disconnectCount.incrementAndGet()
                }
            }
        )

        try {
            server.start()
            assertTrue(startedLatch.await(3, TimeUnit.SECONDS))
            val port = server.localPort()

            val firstClient = openWebSocketClient(port)
            waitUntil(2000) { connectCount.get() >= 1 }

            val secondClient = openWebSocketClient(port)
            try {
                waitUntil(2000) { connectCount.get() >= 2 }
                firstClient.close()
                Thread.sleep(150)

                assertNotNull(
                    "Closing superseded first client must not clear active second client",
                    server.connectedClientAddress.get()
                )
                assertEquals(0, disconnectCount.get())
                assertTrue(server.isListening())
            } finally {
                runCatching { firstClient.close() }
                runCatching { secondClient.close() }
            }
        } finally {
            server.stop()
        }
    }

    private fun openWebSocketClient(port: Int): Socket {
        val socket = Socket("127.0.0.1", port)
        socket.soTimeout = 3000
        val req = "GET /ingest HTTP/1.1\r\n" +
            "Host: 127.0.0.1:$port\r\n" +
            "Upgrade: websocket\r\n" +
            "Connection: Upgrade\r\n" +
            "Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\n" +
            "Sec-WebSocket-Version: 13\r\n\r\n"
        socket.getOutputStream().write(req.toByteArray(Charsets.US_ASCII))
        socket.getOutputStream().flush()
        val reader = BufferedReader(InputStreamReader(socket.getInputStream()))
        val status = reader.readLine()
        assertTrue("Expected 101 Switching Protocols, got $status", status?.contains("101") == true)
        while (true) {
            val line = reader.readLine() ?: break
            if (line.isEmpty()) break
        }
        return socket
    }

    private fun waitUntil(timeoutMs: Long, predicate: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (predicate()) return
            Thread.sleep(15)
        }
        assertTrue("Condition timed out", predicate())
    }

    private fun noopListener() = object : GlassesWebSocketServer.Listener {
        override fun onServerStarted(port: Int) = Unit
        override fun onClientConnected(clientAddress: String) = Unit
        override fun onClientDisconnected(clientAddress: String) = Unit
        override fun onFrameReceived(seq: Int, timestampNs: Long, bitmap: Bitmap) = Unit
        override fun onTextReceived(text: String) = Unit
        override fun onServerError(error: Throwable) = Unit
    }

    @Test
    fun glassesFrameHeaderParsesSequenceAndTimestampCorrectly() {
        val testSeq = 42
        val testTimestampNs = 1715000000123456789L
        val fakeJpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte())

        val buffer = ByteBuffer.allocate(12 + fakeJpeg.size).order(ByteOrder.BIG_ENDIAN)
        buffer.putInt(testSeq)
        buffer.putLong(testTimestampNs)
        buffer.put(fakeJpeg)

        val packed = buffer.array()
        assertEquals(16, packed.size)

        val readBuffer = ByteBuffer.wrap(packed).order(ByteOrder.BIG_ENDIAN)
        val readSeq = readBuffer.int
        val readTimestampNs = readBuffer.long

        assertEquals(testSeq, readSeq)
        assertEquals(testTimestampNs, readTimestampNs)
        assertEquals(fakeJpeg.size, packed.size - 12)
    }

    @Test
    fun startIsImmediatelyListeningAndStopReleasesPortCleanly() {
        val server1 = GlassesWebSocketServer(port = 0, listener = noopListener())
        server1.start()
        try {
            assertTrue("Expected server to be bound right after start()", server1.isListening())
            val port = server1.localPort()
            assertTrue(port > 0)
            server1.stop()
            assertFalse(server1.isListening())

            val server2 = GlassesWebSocketServer(port = port, listener = noopListener())
            server2.start()
            try {
                assertTrue("Expected rapid rebind after stop() to succeed", server2.isListening())
                assertEquals(port, server2.localPort())
            } finally {
                server2.stop()
            }
        } finally {
            server1.stop()
        }
    }

    @Test
    fun fragmentedFramesReassembleAcrossContinuationAndHotSwappedListener() {
        val firstConnected = CountDownLatch(1)
        val receivedTexts = AtomicReference<String?>(null)
        val textLatch = CountDownLatch(1)

        val server = GlassesWebSocketServer(
            port = 0,
            listener = object : GlassesWebSocketServer.Listener {
                override fun onServerStarted(port: Int) = Unit
                override fun onClientConnected(clientAddress: String) {
                    firstConnected.countDown()
                }
                override fun onClientDisconnected(clientAddress: String) = Unit
                override fun onFrameReceived(seq: Int, timestampNs: Long, bitmap: Bitmap) = Unit
                override fun onTextReceived(text: String) = Unit
                override fun onServerError(error: Throwable) = Unit
            }
        )
        server.start()
        try {
            val client = openWebSocketClient(server.localPort())
            client.use { sock ->
                assertTrue(firstConnected.await(2, TimeUnit.SECONDS))

                // Hot-swap listener without dropping active WebSocket session
                server.setListener(object : GlassesWebSocketServer.Listener {
                    override fun onServerStarted(port: Int) = Unit
                    override fun onClientConnected(clientAddress: String) = Unit
                    override fun onClientDisconnected(clientAddress: String) = Unit
                    override fun onFrameReceived(seq: Int, timestampNs: Long, bitmap: Bitmap) = Unit
                    override fun onTextReceived(text: String) {
                        receivedTexts.set(text)
                        textLatch.countDown()
                    }
                    override fun onServerError(error: Throwable) = Unit
                })

                val out = sock.getOutputStream()
                // Fragment 1: FIN=0, OPCODE_TEXT (0x01)
                writeMaskedClientFrame(out, fin = false, opcode = 0x01, payload = "hello ".toByteArray(Charsets.UTF_8))
                // Interleaved control PING: FIN=1, OPCODE_PING (0x09)
                writeMaskedClientFrame(out, fin = true, opcode = 0x09, payload = byteArrayOf(7, 8))
                // Fragment 2: FIN=1, OPCODE_CONTINUATION (0x00)
                writeMaskedClientFrame(out, fin = true, opcode = 0x00, payload = "glasses".toByteArray(Charsets.UTF_8))
                out.flush()

                assertTrue(textLatch.await(2, TimeUnit.SECONDS))
                assertEquals("hello glasses", receivedTexts.get())
                assertEquals(1, server.continuationFrameCount.get())
            }
        } finally {
            server.stop()
        }
    }

    @Test
    fun rttPingPongAndTxWireBytesReportingWork() {
        val startedLatch = CountDownLatch(1)
        val connectedLatch = CountDownLatch(1)
        val rttLatch = CountDownLatch(1)
        val measuredRttMs = AtomicReference(-1.0)
        val txBytesTotal = AtomicInteger(0)

        val server = GlassesWebSocketServer(
            port = 0,
            listener = object : GlassesWebSocketServer.Listener by noopListener() {
                override fun onServerStarted(port: Int) = startedLatch.countDown()
                override fun onClientConnected(clientAddress: String) = connectedLatch.countDown()
                override fun onNetworkRttMeasured(rttMs: Double) {
                    measuredRttMs.set(rttMs)
                    rttLatch.countDown()
                }
                override fun onTxBytesSent(bytes: Int) {
                    txBytesTotal.addAndGet(bytes)
                }
            }
        )

        try {
            server.start()
            assertTrue(startedLatch.await(3, TimeUnit.SECONDS))
            val port = server.localPort()
            openWebSocketClient(port).use { sock ->
                assertTrue(connectedLatch.await(3, TimeUnit.SECONDS))

                // Trigger outbound TX frame (text HUD message) and check wire byte callback
                server.sendText("{\"type\":\"msg\",\"text\":\"GO\"}")
                waitUntil(2000) { txBytesTotal.get() >= 28 }
                assertTrue("Expected >= 28 TX wire bytes, got ${txBytesTotal.get()}", txBytesTotal.get() >= 28)

                // Send a matching RTT PONG payload 10 ms older than nowNs
                val pingPayload = GlassesWebSocketServer.buildRttPingPayload(System.nanoTime() - 10_000_000L)
                val out = sock.getOutputStream()
                writeMaskedClientFrame(out, fin = true, opcode = 0x0A, payload = pingPayload)
                out.flush()

                assertTrue("Expected onNetworkRttMeasured to fire", rttLatch.await(2, TimeUnit.SECONDS))
                val rtt = measuredRttMs.get()
                assertTrue("Expected RTT >= 9.0 ms, got $rtt", rtt >= 9.0 && rtt < 5000.0)
            }
        } finally {
            server.stop()
        }
    }

    @Test
    fun fallsBackToAvailablePortWhenPreferredPortIsBusy() {
        val blocker = java.net.ServerSocket(0)
        val busyPort = blocker.localPort
        val startedLatch = CountDownLatch(1)
        val boundPortRef = AtomicInteger(-1)

        val server = GlassesWebSocketServer(
            port = busyPort,
            listener = object : GlassesWebSocketServer.Listener by noopListener() {
                override fun onServerStarted(port: Int) {
                    boundPortRef.set(port)
                    startedLatch.countDown()
                }
            }
        )

        try {
            server.start()
            assertTrue("Server should bind a fallback port cleanly", startedLatch.await(3, TimeUnit.SECONDS))
            val boundPort = boundPortRef.get()
            assertTrue("Expected bound port > 0, got $boundPort", boundPort > 0)
            assertTrue("Fallback port must differ from occupied port $busyPort", boundPort != busyPort)
            assertEquals(boundPort, server.localPort())
        } finally {
            server.stop()
            blocker.close()
        }
    }

    @Test
    fun sendsAdaptiveBitrateControlDirectiveOverWebSocket() {
        val startedLatch = CountDownLatch(1)
        val connectedLatch = CountDownLatch(1)
        val txBytesTotal = AtomicInteger(0)

        val server = GlassesWebSocketServer(
            port = 0,
            listener = object : GlassesWebSocketServer.Listener by noopListener() {
                override fun onServerStarted(port: Int) = startedLatch.countDown()
                override fun onClientConnected(clientAddress: String) = connectedLatch.countDown()
                override fun onTxBytesSent(bytes: Int) {
                    txBytesTotal.addAndGet(bytes)
                }
            }
        )

        try {
            server.start()
            assertTrue(startedLatch.await(3, TimeUnit.SECONDS))
            val port = server.localPort()
            openWebSocketClient(port).use { sock ->
                assertTrue(connectedLatch.await(3, TimeUnit.SECONDS))
                val profile = AdaptiveBitrateController.StreamProfile(
                    tier = AdaptiveBitrateController.Tier.LOW,
                    reason = "rtt=220ms"
                )
                val expectedJson = GlassesWebSocketServer.buildStreamControlJson(profile)
                assertTrue(expectedJson.contains("\"type\":\"ctrl\""))
                assertTrue(expectedJson.contains("\"jpegQuality\":35"))
                assertTrue(expectedJson.contains("\"minIntervalMs\":135"))

                server.sendStreamControl(profile)
                sock.soTimeout = 2_000
                val dataIn = java.io.DataInputStream(sock.getInputStream())
                val b0 = dataIn.readUnsignedByte()
                val b1 = dataIn.readUnsignedByte()
                assertEquals(0x81, b0) // FIN + TEXT frame
                val len = b1 and 0x7F
                val payload = ByteArray(len)
                dataIn.readFully(payload)
                assertEquals(expectedJson, String(payload, Charsets.UTF_8))
                waitUntil(1000) { txBytesTotal.get() >= len + 2 }
            }
        } finally {
            server.stop()
        }
    }

    private fun writeMaskedClientFrame(out: OutputStream, fin: Boolean, opcode: Int, payload: ByteArray) {
        val b0 = (if (fin) 0x80 else 0x00) or (opcode and 0x0F)
        out.write(b0)
        val maskKey = byteArrayOf(0x12, 0x34, 0x56, 0x78)
        when {
            payload.size <= 125 -> out.write(0x80 or payload.size)
            payload.size <= 65535 -> {
                out.write(0x80 or 126)
                out.write((payload.size ushr 8) and 0xFF)
                out.write(payload.size and 0xFF)
            }
            else -> throw IllegalArgumentException("Payload too large for test helper")
        }
        out.write(maskKey)
        for (i in payload.indices) {
            out.write((payload[i].toInt() xor maskKey[i % 4].toInt()) and 0xFF)
        }
    }
}
