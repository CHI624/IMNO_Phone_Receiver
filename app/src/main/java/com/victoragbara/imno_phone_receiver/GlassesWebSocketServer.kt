package com.victoragbara.imno_phone_receiver

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Log
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.EOFException
import java.io.IOException
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Embedded RFC-6455 WebSocket Ingest Server tailored for INMO Air2 / CS536 Smart Glasses.
 *
 * Protocol details observed from the smart glasses sender app (edu.purdue.cs536.ak.glasses):
 * 1. Glasses connect as WebSocket client to `ws://<phone_ip>:8080/ingest`.
 * 2. Binary messages contain a 12-byte Big-Endian header:
 *      - 4 bytes: seq (Int)
 *      - 8 bytes: timestamp (Long, nanoseconds)
 *      - Remaining bytes: raw JPEG payload
 * 3. Text responses sent back to the glasses HUD:
 *      - {"type":"dist", "m": <meters>, "cap": <timestampMs>, "seq": <seq>} -> updates HUD distance
 *      - {"type":"msg", "text": <label>, "hold_s": <seconds>}                -> updates HUD prompt
 */
class GlassesWebSocketServer(
    val port: Int = DEFAULT_PORT,
    @Volatile private var listener: Listener
) {

    fun setListener(newListener: Listener) {
        listener = newListener
    }

    interface Listener {
        fun onServerStarted(port: Int)
        fun onClientConnected(clientAddress: String)
        fun onClientDisconnected(clientAddress: String)
        fun onFrameReceived(seq: Int, timestampNs: Long, bitmap: Bitmap)
        fun onTextReceived(text: String)
        fun onServerError(error: Throwable)
        fun onFramePacketStats(seq: Int, senderTimestampRaw: Long, payloadBytes: Int, decodeLatencyMs: Double) {}
        fun onDecodeFailure(payloadBytes: Int, headerHex: String) {}
        fun onNetworkRttMeasured(rttMs: Double) {}
        fun onTxBytesSent(bytes: Int) {}
    }

    private enum class HandshakeOutcome {
        WEBSOCKET_UPGRADED,
        HTTP_PROBE_HANDLED,
        INVALID
    }

    private val isRunning = AtomicBoolean(false)
    private var serverSocket: ServerSocket? = null
    @Volatile private var boundPort: Int = port
    private var acceptThread: Thread? = null

    private val activeSocketRef = AtomicReference<Socket?>()
    private val activeOutputRef = AtomicReference<OutputStream?>()
    private val sendExecutorRef = AtomicReference<ExecutorService?>(null)

    val connectedClientAddress = AtomicReference<String?>(null)
    val frameCount = AtomicInteger(0)
    val binaryFrameCount = AtomicInteger(0)
    val continuationFrameCount = AtomicInteger(0)
    val decodeFailureCount = AtomicInteger(0)
    val lastPayloadSize = AtomicInteger(0)
    val lastOpcode = AtomicInteger(-1)
    val lastHeaderHex = AtomicReference("")

    fun isListening(): Boolean = isRunning.get() && serverSocket?.isClosed == false

    fun localPort(): Int = serverSocket?.localPort ?: boundPort

    fun start() {
        if (isRunning.getAndSet(true)) return
        if (sendExecutorRef.get() == null) {
            sendExecutorRef.set(Executors.newSingleThreadExecutor())
        }

        val bindLatch = CountDownLatch(1)
        val thread = Thread({
            try {
                val server = bindServerSocket(port)
                serverSocket = server
                bindLatch.countDown()
                runCatching { Log.i(TAG, "WebSocket server bound on 0.0.0.0:${server.localPort}") }
                listener.onServerStarted(server.localPort)

                while (isRunning.get() && !server.isClosed) {
                    try {
                        val client = server.accept()
                        handleIncomingConnection(client)
                    } catch (_: SocketException) {
                        if (!isRunning.get()) break
                    } catch (e: Exception) {
                        if (isRunning.get()) listener.onServerError(e)
                    }
                }
            } catch (e: Exception) {
                runCatching { Log.e(TAG, "WebSocket server bind/accept failed on port $port: ${e.message}", e) }
                if (isRunning.get()) listener.onServerError(e)
            } finally {
                bindLatch.countDown()
                isRunning.set(false)
            }
        }, "GlassesWebSocketServer-Accept")

        acceptThread = thread
        thread.isDaemon = true
        thread.start()
        runCatching { bindLatch.await(1_500, TimeUnit.MILLISECONDS) }
    }

    private fun handleIncomingConnection(socket: Socket) {
        val clientAddress = socket.inetAddress?.hostAddress ?: "unknown"
        runCatching {
            socket.tcpNoDelay = true
            socket.keepAlive = true
            socket.soTimeout = HANDSHAKE_TIMEOUT_MS
        }

        val clientThread = Thread({
            var upgradedSession = false
            try {
                val bufferedIn = BufferedInputStream(socket.getInputStream())
                val bufferedOut = BufferedOutputStream(socket.getOutputStream())

                // 1. Complete handshake/probe BEFORE disturbing any existing live stream session
                if (performHandshake(bufferedIn, bufferedOut) != HandshakeOutcome.WEBSOCKET_UPGRADED) {
                    return@Thread
                }
                upgradedSession = true
                socket.soTimeout = READ_KEEPALIVE_MS

                // Atomically swap in this session and close any superseded client socket cleanly
                val previous = activeSocketRef.getAndSet(socket)
                if (previous !== socket) {
                    closeClientQuietly(previous)
                }
                activeOutputRef.set(bufferedOut)
                connectedClientAddress.set(clientAddress)
                listener.onClientConnected(clientAddress)

                // 2. Continuous frame reading loop with periodic RTT probe pings & idle keepalive
                val dataIn = DataInputStream(bufferedIn)
                val fragmentState = FragmentAccumulator()
                var awaitKeepalivePong = false
                var lastRttProbeSentAtMs = 0L
                while (isRunning.get() && !socket.isClosed && activeSocketRef.get() === socket) {
                    try {
                        readNextWebSocketFrame(dataIn, fragmentState)
                        awaitKeepalivePong = false
                        val nowMs = System.currentTimeMillis()
                        if (nowMs - lastRttProbeSentAtMs >= RTT_PROBE_INTERVAL_MS) {
                            lastRttProbeSentAtMs = nowMs
                            sendRawFrame(OPCODE_PING, buildRttPingPayload(System.nanoTime()))
                        }
                    } catch (_: SocketTimeoutException) {
                        if (awaitKeepalivePong) {
                            throw EOFException("Keepalive ping timed out")
                        }
                        awaitKeepalivePong = true
                        lastRttProbeSentAtMs = System.currentTimeMillis()
                        sendRawFrame(OPCODE_PING, buildRttPingPayload(System.nanoTime()))
                    }
                }
            } catch (_: EOFException) {
                // Client closed socket normally or keepalive timed out
            } catch (e: Exception) {
                if (isRunning.get()) {
                    runCatching { Log.d(TAG, "Client $clientAddress session ended: ${e.message}") }
                }
            } finally {
                closeClientQuietly(socket)
                if (upgradedSession && activeSocketRef.compareAndSet(socket, null)) {
                    activeOutputRef.set(null)
                    connectedClientAddress.set(null)
                    listener.onClientDisconnected(clientAddress)
                }
            }
        }, "GlassesWebSocketServer-Client-$clientAddress")

        clientThread.isDaemon = true
        clientThread.start()
    }

    /**
     * Handshake compliant with RFC 6455, plus non-destructive HTTP /health and /discover probes.
     */
    private fun performHandshake(
        input: BufferedInputStream,
        output: BufferedOutputStream
    ): HandshakeOutcome {
        val requestLines = mutableListOf<String>()
        var lineBuffer = StringBuilder()

        // Read HTTP request line and headers until double CRLF
        while (true) {
            val b = input.read()
            if (b == -1) return HandshakeOutcome.INVALID
            val c = b.toChar()
            if (c == '\n') {
                val line = lineBuffer.toString().trim()
                if (line.isEmpty()) {
                    break // end of headers
                }
                if (requestLines.size < 64) {
                    requestLines.add(line)
                }
                lineBuffer = StringBuilder()
            } else if (c != '\r' && lineBuffer.length < 2048) {
                lineBuffer.append(c)
            }
        }

        if (requestLines.isEmpty()) return HandshakeOutcome.INVALID

        val requestLine = requestLines[0]
        val requestPath = requestLine.split(' ').getOrNull(1)?.substringBefore('?') ?: ""
        var wsKey: String? = null
        for (line in requestLines) {
            val lower = line.lowercase()
            if (lower.startsWith("sec-websocket-key:")) {
                wsKey = line.substringAfter(':').trim()
                break
            }
        }

        if (wsKey == null) {
            if (requestLine.startsWith("GET ", ignoreCase = true) &&
                (requestPath == "/health" || requestPath == "/discover" || requestPath == "/")
            ) {
                val connected = connectedClientAddress.get() != null
                val body = """{"service":"imno-glasses-receiver","wsPort":${localPort()},"wsPath":"/ingest","connected":$connected,"framesDecoded":${frameCount.get()},"binaryFrames":${binaryFrameCount.get()},"continuationFrames":${continuationFrameCount.get()},"decodeFailures":${decodeFailureCount.get()},"lastPayloadBytes":${lastPayloadSize.get()},"lastOpcode":${lastOpcode.get()},"lastHeaderHex":"${lastHeaderHex.get()}"}"""
                val probeResponse = "HTTP/1.1 200 OK\r\n" +
                    "Content-Type: application/json\r\n" +
                    "Connection: close\r\n" +
                    "Content-Length: ${body.length}\r\n\r\n$body"
                output.write(probeResponse.toByteArray(Charsets.US_ASCII))
                output.flush()
                return HandshakeOutcome.HTTP_PROBE_HANDLED
            }
            val badResponse = "HTTP/1.1 400 Bad Request\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
            output.write(badResponse.toByteArray(Charsets.US_ASCII))
            output.flush()
            return HandshakeOutcome.INVALID
        }

        val acceptKey = computeAcceptKey(wsKey)
        val response = "HTTP/1.1 101 Switching Protocols\r\n" +
            "Upgrade: websocket\r\n" +
            "Connection: Upgrade\r\n" +
            "Sec-WebSocket-Accept: $acceptKey\r\n\r\n"

        output.write(response.toByteArray(Charsets.US_ASCII))
        output.flush()
        return HandshakeOutcome.WEBSOCKET_UPGRADED
    }

    internal fun computeAcceptKey(clientKey: String): String {
        val combined = clientKey.trim() + RFC_WEBSOCKET_GUID
        val sha1 = MessageDigest.getInstance("SHA-1").digest(combined.toByteArray(Charsets.US_ASCII))
        return encodeBase64(sha1)
    }

    private class FragmentAccumulator {
        var opcode: Int = -1
        var buffer: ByteArrayOutputStream? = null

        fun start(initialOpcode: Int, initialChunk: ByteArray) {
            opcode = initialOpcode
            buffer = ByteArrayOutputStream(initialChunk.size.coerceAtLeast(16 * 1024)).apply {
                write(initialChunk)
            }
        }

        fun appendAndMaybeFinish(chunk: ByteArray, fin: Boolean): Pair<Int, ByteArray>? {
            val acc = buffer ?: return null
            if (acc.size() + chunk.size > MAX_PAYLOAD_BYTES) {
                reset()
                throw IOException("Oversized fragmented WebSocket message")
            }
            acc.write(chunk)
            if (!fin) return null
            val doneOpcode = opcode
            val fullPayload = acc.toByteArray()
            reset()
            return doneOpcode to fullPayload
        }

        fun reset() {
            opcode = -1
            buffer = null
        }
    }

    /**
     * Parses RFC-6455 binary, text, continuation, and control frames.
     */
    private fun readNextWebSocketFrame(input: DataInputStream, fragmentState: FragmentAccumulator) {
        val b0 = input.read()
        if (b0 == -1) throw EOFException("End of WebSocket stream")

        val fin = (b0 and 0x80) != 0
        val opcode = b0 and 0x0F

        val b1 = input.read()
        if (b1 == -1) throw EOFException("End of WebSocket stream")

        val masked = (b1 and 0x80) != 0
        var payloadLen = (b1 and 0x7F).toLong()

        if (payloadLen == 126L) {
            payloadLen = input.readUnsignedShort().toLong()
        } else if (payloadLen == 127L) {
            payloadLen = input.readLong()
        }

        if (payloadLen < 0 || payloadLen > MAX_PAYLOAD_BYTES) {
            throw IOException("Oversized WebSocket frame payload: $payloadLen bytes")
        }

        val maskKey = if (masked) {
            val mask = ByteArray(4)
            input.readFully(mask)
            mask
        } else null

        val payload = ByteArray(payloadLen.toInt())
        input.readFully(payload)

        if (maskKey != null) {
            for (i in payload.indices) {
                payload[i] = (payload[i].toInt() xor maskKey[i % 4].toInt()).toByte()
            }
        }

        lastOpcode.set(opcode)
        lastPayloadSize.set(payload.size)

        when (opcode) {
            OPCODE_PING -> {
                sendRawFrame(OPCODE_PONG, payload)
            }
            OPCODE_CLOSE -> {
                sendRawFrame(OPCODE_CLOSE, payload)
                throw EOFException("WebSocket close received")
            }
            OPCODE_PONG -> {
                val rttNs = parseRttPingSentNs(payload)
                if (rttNs != null) {
                    val rttMs = (System.nanoTime() - rttNs) / 1_000_000.0
                    if (rttMs in 0.0..60_000.0) {
                        listener.onNetworkRttMeasured(rttMs)
                    }
                }
            }
            OPCODE_CONTINUATION -> {
                continuationFrameCount.incrementAndGet()
                val completed = fragmentState.appendAndMaybeFinish(payload, fin) ?: return
                dispatchCompleteMessage(completed.first, completed.second)
            }
            OPCODE_BINARY, OPCODE_TEXT -> {
                if (!fin) {
                    fragmentState.start(opcode, payload)
                } else {
                    fragmentState.reset()
                    dispatchCompleteMessage(opcode, payload)
                }
            }
            else -> {
                runCatching { Log.w(TAG, "Ignoring unknown WebSocket opcode=$opcode len=${payload.size}") }
            }
        }
    }

    private fun dispatchCompleteMessage(opcode: Int, payload: ByteArray) {
        when (opcode) {
            OPCODE_BINARY -> {
                binaryFrameCount.incrementAndGet()
                if (payload.isEmpty()) return

                if (lastHeaderHex.get().isEmpty() || decodeFailureCount.get() < 3) {
                    lastHeaderHex.set(formatHexPrefix(payload, 16))
                }

                // Glasses binary packet: 4-byte Int seq + 8-byte Long timestampNs + raw JPEG bytes.
                // Also probe JPEG SOI (0xFF 0xD8) in case header length/offset differs.
                var seq = frameCount.get() + 1
                var timestampNs = System.nanoTime()
                var jpegOffset = 0

                if (payload.size > HEADER_SIZE) {
                    val buf = ByteBuffer.wrap(payload).order(ByteOrder.BIG_ENDIAN)
                    seq = buf.int
                    timestampNs = buf.long
                    jpegOffset = HEADER_SIZE
                }

                val decodeStartNs = System.nanoTime()
                var bmp = BitmapFactory.decodeByteArray(payload, jpegOffset, payload.size - jpegOffset)
                if (bmp == null) {
                    val soiOffset = findJpegSoiOffset(payload, maxSearch = 32)
                    if (soiOffset >= 0 && soiOffset != jpegOffset) {
                        bmp = BitmapFactory.decodeByteArray(payload, soiOffset, payload.size - soiOffset)
                    }
                }
                val decodeLatencyMs = (System.nanoTime() - decodeStartNs) / 1_000_000.0

                if (bmp != null) {
                    val total = frameCount.incrementAndGet()
                    if (total == 1 || total % 60 == 0) {
                        runCatching {
                            Log.i(TAG, "Decoded glasses frame #$total: ${bmp.width}x${bmp.height} bytes=${payload.size} seq=$seq")
                        }
                    }
                    listener.onFramePacketStats(seq, timestampNs, payload.size, decodeLatencyMs)
                    listener.onFrameReceived(seq, timestampNs, bmp)
                } else {
                    val fails = decodeFailureCount.incrementAndGet()
                    val prefixHex = formatHexPrefix(payload, 20)
                    listener.onDecodeFailure(payload.size, prefixHex)
                    if (fails <= 5 || fails % 30 == 0) {
                        runCatching {
                            Log.w(TAG, "Bitmap decode returned null (#$fails) bytes=${payload.size} prefix=$prefixHex")
                        }
                    }
                }
            }
            OPCODE_TEXT -> {
                listener.onTextReceived(String(payload, Charsets.UTF_8))
            }
        }
    }

    private fun findJpegSoiOffset(data: ByteArray, maxSearch: Int): Int {
        val limit = minOf(maxSearch, data.size - 1)
        for (i in 0 until limit) {
            if ((data[i].toInt() and 0xFF) == 0xFF && (data[i + 1].toInt() and 0xFF) == 0xD8) {
                return i
            }
        }
        return -1
    }

    private fun formatHexPrefix(data: ByteArray, maxBytes: Int): String {
        val count = minOf(maxBytes, data.size)
        val sb = StringBuilder(count * 3)
        for (i in 0 until count) {
            if (i > 0) sb.append(' ')
            val b = data[i].toInt() and 0xFF
            sb.append(HEX_DIGITS[b ushr 4]).append(HEX_DIGITS[b and 0x0F])
        }
        return sb.toString()
    }

    /**
     * Sends a text message or JSON payload to the connected smart glasses.
     */
    fun sendText(text: String) {
        val payload = text.toByteArray(Charsets.UTF_8)
        sendRawFrame(OPCODE_TEXT, payload)
    }

    /**
     * Sends both HUD distance and turn direction prompts to the glasses.
     * The glasses' onResult handler processes:
     * - {"type":"dist", "m":..., "cap":..., "seq":...}
     * - {"type":"msg", "text":..., "dir":..., "next":..., "conf":..., "wp":..., "lowConf":..., "hold_s":...}
     */
    fun sendNavigationUpdate(
        directionText: String,
        distanceMeters: Double,
        captureTimeMs: Long,
        seq: Int,
        durationSeconds: Double = 2.0,
        directionCode: String? = null,
        nextDirectionText: String? = null,
        confidencePct: Int? = null,
        waypointProgress: String? = null,
        lowConfidence: Boolean = false
    ) {
        // 1. Distance update for glasses HUD distanceView
        val distObj = JSONObject().apply {
            put("type", "dist")
            put("m", distanceMeters)
            put("cap", captureTimeMs)
            put("seq", seq)
        }
        sendText(distObj.toString())

        // 2. Direction prompt update for glasses HUD promptView
        if (directionText.isNotBlank()) {
            val msgObj = JSONObject().apply {
                put("type", "msg")
                put("text", directionText)
                put("hold_s", durationSeconds)
                put("duration", durationSeconds)
                if (!directionCode.isNullOrBlank()) put("dir", directionCode)
                if (!nextDirectionText.isNullOrBlank()) put("next", nextDirectionText)
                if (confidencePct != null) put("conf", confidencePct)
                if (!waypointProgress.isNullOrBlank()) put("wp", waypointProgress)
                put("lowConf", lowConfidence)
            }
            sendText(msgObj.toString())
        }
    }

    /**
     * Part D: Pushes a closed-loop adaptive bitrate control directive to `:glasses`
     * so JPEG quality and capture pacing adapt dynamically to measured RTT/jitter/stalls.
     */
    fun sendStreamControl(profile: AdaptiveBitrateController.StreamProfile) {
        sendText(buildStreamControlJson(profile))
    }

    private fun sendRawFrame(opcode: Int, payload: ByteArray) {
        if (!isRunning.get()) return
        val out = activeOutputRef.get() ?: return
        val executor = sendExecutorRef.get() ?: return
        if (executor.isShutdown) return

        runCatching {
            executor.execute {
                try {
                    var totalWireBytes = 0
                    synchronized(out) {
                        // RFC 6455: Server-to-client frames are unmasked (MASK bit = 0)
                        out.write(0x80 or (opcode and 0x0F)) // FIN + opcode

                        val len = payload.size
                        val headerBytes = when {
                            len <= 125 -> {
                                out.write(len)
                                2
                            }
                            len <= 65535 -> {
                                out.write(126)
                                out.write((len ushr 8) and 0xFF)
                                out.write(len and 0xFF)
                                4
                            }
                            else -> {
                                out.write(127)
                                for (i in 7 downTo 0) {
                                    out.write(((len.toLong() ushr (i * 8)) and 0xFF).toInt())
                                }
                                10
                            }
                        }
                        if (len > 0) {
                            out.write(payload)
                        }
                        out.flush()
                        totalWireBytes = headerBytes + len
                    }
                    if (totalWireBytes > 0) {
                        listener.onTxBytesSent(totalWireBytes)
                    }
                } catch (_: Exception) {
                    // Promptly close broken active socket so read loop exits instead of hanging until keepalive timeout
                    if (activeOutputRef.get() === out) {
                        closeClientQuietly(activeSocketRef.get())
                    }
                }
            }
        }
    }

    private fun closeActiveClient() {
        val prev = activeSocketRef.getAndSet(null)
        activeOutputRef.set(null)
        connectedClientAddress.set(null)
        closeClientQuietly(prev)
    }

    private fun closeClientQuietly(socket: Socket?) {
        try {
            socket?.close()
        } catch (_: Exception) {}
    }

    fun stop() {
        isRunning.set(false)
        closeActiveClient()
        try {
            serverSocket?.close()
        } catch (_: Exception) {}
        serverSocket = null
        val thread = acceptThread
        acceptThread = null
        if (thread != null) {
            try {
                thread.interrupt()
                if (Thread.currentThread() !== thread) {
                    thread.join(1_000)
                }
            } catch (_: Exception) {}
        }
        runCatching { sendExecutorRef.getAndSet(null)?.shutdownNow() }
    }

    private fun bindServerSocket(preferredPort: Int): ServerSocket {
        val candidates = if (preferredPort <= 0) {
            listOf(0)
        } else {
            (listOf(preferredPort) + FALLBACK_PORTS + 0).distinct()
        }
        var lastError: Exception? = null
        for (candidate in candidates) {
            val server = ServerSocket()
            try {
                server.reuseAddress = true
                server.bind(InetSocketAddress("0.0.0.0", candidate))
                boundPort = server.localPort
                if (preferredPort > 0 && candidate != preferredPort) {
                    runCatching {
                        Log.w(TAG, "Primary port $preferredPort busy; bound fallback WebSocket port ${server.localPort}")
                    }
                }
                return server
            } catch (e: Exception) {
                lastError = e
                runCatching { server.close() }
            }
        }
        throw lastError ?: IOException("Unable to bind WebSocket server")
    }

    companion object {
        const val DEFAULT_PORT = 8080
        private val FALLBACK_PORTS = listOf(8082, 8083, 8084, 8085)
        private const val HANDSHAKE_TIMEOUT_MS = 5_000
        private const val READ_KEEPALIVE_MS = 10_000
        private const val HEADER_SIZE = 12
        private const val MAX_PAYLOAD_BYTES = 10 * 1024 * 1024 // 10 MB max frame limit
        private const val RFC_WEBSOCKET_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
        private const val BASE64_ALPHABET =
            "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"

        private const val OPCODE_CONTINUATION = 0x00
        private const val OPCODE_TEXT = 0x01
        private const val OPCODE_BINARY = 0x02
        private const val OPCODE_CLOSE = 0x08
        private const val OPCODE_PING = 0x09
        private const val OPCODE_PONG = 0x0A
        private const val HEX_DIGITS = "0123456789ABCDEF"

        private const val RTT_PROBE_INTERVAL_MS = 1_000L
        private const val RTT_PING_MAGIC = 0x52545450 // "RTTP"
        private const val TAG = "GlassesWebSocketServer"

        internal fun buildStreamControlJson(profile: AdaptiveBitrateController.StreamProfile): String {
            val safeReason = profile.reason.replace("\\", "\\\\").replace("\"", "'")
            return """{"type":"ctrl","tier":"${profile.tier.label}","jpegQuality":${profile.jpegQuality},"minIntervalMs":${profile.minIntervalMs},"reason":"$safeReason"}"""
        }

        /**
         * Parses client IMU heading telemetry frames (`{"type":"imu","yawDeg":123.4,"ts":...}`).
         * Returns `(yawDeg, timestampMs)` or `null` if not a valid IMU frame.
         */
        internal fun parseImuTelemetryJson(rawText: String): Pair<Float, Long>? {
            if (!rawText.contains("\"imu\"")) return null
            return runCatching {
                val obj = JSONObject(rawText)
                if (!obj.optString("type").equals("imu", ignoreCase = true)) return null
                val yaw = obj.optDouble("yawDeg", Double.NaN)
                if (yaw.isNaN() || !yaw.isFinite()) return null
                val ts = obj.optLong("ts", System.currentTimeMillis())
                yaw.toFloat() to ts
            }.getOrNull()
        }

        internal fun buildRttPingPayload(sentNs: Long): ByteArray {
            return ByteBuffer.allocate(12)
                .order(ByteOrder.BIG_ENDIAN)
                .putInt(RTT_PING_MAGIC)
                .putLong(sentNs)
                .array()
        }

        internal fun parseRttPingSentNs(payload: ByteArray): Long? {
            if (payload.size != 12) return null
            val buf = ByteBuffer.wrap(payload).order(ByteOrder.BIG_ENDIAN)
            if (buf.int != RTT_PING_MAGIC) return null
            return buf.long
        }

        internal fun encodeBase64(data: ByteArray): String {
            val out = StringBuilder(((data.size + 2) / 3) * 4)
            var i = 0
            while (i < data.size) {
                val b0 = data[i].toInt() and 0xFF
                val has1 = i + 1 < data.size
                val has2 = i + 2 < data.size
                val b1 = if (has1) data[i + 1].toInt() and 0xFF else 0
                val b2 = if (has2) data[i + 2].toInt() and 0xFF else 0
                val triple = (b0 shl 16) or (b1 shl 8) or b2
                out.append(BASE64_ALPHABET[(triple ushr 18) and 0x3F])
                out.append(BASE64_ALPHABET[(triple ushr 12) and 0x3F])
                out.append(if (has1) BASE64_ALPHABET[(triple ushr 6) and 0x3F] else '=')
                out.append(if (has2) BASE64_ALPHABET[triple and 0x3F] else '=')
                i += 3
            }
            return out.toString()
        }
    }
}
