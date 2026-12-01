package com.victoragbara.imno_glasses_streamer

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.EOFException
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Pure-Kotlin RFC-6455 WebSocket client matching `GlassesWebSocketServer`:
 *  - Performs HTTP/1.1 Upgrade to `ws://<host>:8080/ingest`
 *  - Sends binary video frames formatted as `[4B Int seq][8B Long timestampMs][JPEG payload]` (client-masked)
 *  - Responds immediately to server `OPCODE_PING` (including 12B `"RTTP"` probes) with `OPCODE_PONG`
 *  - Delivers incoming server `OPCODE_TEXT` navigation JSON (`dist` / `msg`) to HUD listener
 */
class GlassesWebSocketClient(
    private val listener: Listener
) {
    interface Listener {
        fun onConnected(wsUrl: String)
        fun onHudTextMessage(text: String)
        fun onDisconnected(reason: String)
    }

    private val isConnected = AtomicBoolean(false)
    private val isConnecting = AtomicBoolean(false)
    private val activeSessionId = AtomicLong(0L)
    private val sendSeq = AtomicInteger(0)
    private val rng = SecureRandom()

    @Volatile private var socket: Socket? = null
    @Volatile private var output: BufferedOutputStream? = null
    @Volatile private var readerThread: Thread? = null
    private val writeLock = Any()

    fun isConnected(): Boolean = isConnected.get()

    fun isConnectingOrConnected(): Boolean = isConnected.get() || isConnecting.get()

    fun connectAsync(wsUrl: String) {
        val mySessionId = activeSessionId.incrementAndGet()
        isConnected.set(false)
        isConnecting.set(true)
        output = null
        runCatching { socket?.close() }
        socket = null
        readerThread?.interrupt()

        val thread = Thread({
            var sock: Socket? = null
            try {
                val uri = URI(wsUrl)
                val host = uri.host ?: throw IOException("Missing host in $wsUrl")
                val port = if (uri.port > 0) uri.port else 8080
                val path = (uri.rawPath?.takeIf { it.isNotBlank() } ?: "/ingest")

                sock = Socket().apply {
                    tcpNoDelay = true
                    keepAlive = true
                    soTimeout = 10_000
                    connect(InetSocketAddress(host, port), 4_000)
                }
                if (activeSessionId.get() != mySessionId) {
                    runCatching { sock.close() }
                    return@Thread
                }
                socket = sock
                val bufferedIn = BufferedInputStream(sock.getInputStream())
                val bufferedOut = BufferedOutputStream(sock.getOutputStream())
                performClientHandshake(bufferedIn, bufferedOut, host, port, path)
                if (activeSessionId.get() != mySessionId) {
                    runCatching { sock.close() }
                    return@Thread
                }
                // Keep socket alive cleanly while streaming; server sends RTT pings every 1s
                sock.soTimeout = 15_000

                output = bufferedOut
                isConnecting.set(false)
                isConnected.set(true)
                listener.onConnected(wsUrl)

                val dataIn = DataInputStream(bufferedIn)
                while (activeSessionId.get() == mySessionId && !sock.isClosed) {
                    readServerFrame(dataIn)
                }
                if (activeSessionId.get() == mySessionId) {
                    listener.onDisconnected("Server closed connection")
                }
            } catch (e: Exception) {
                if (activeSessionId.get() == mySessionId) {
                    listener.onDisconnected(e.message ?: "Connection lost")
                }
            } finally {
                runCatching { sock?.close() }
                if (activeSessionId.get() == mySessionId) {
                    isConnected.set(false)
                    isConnecting.set(false)
                    output = null
                    if (socket === sock) socket = null
                }
            }
        }, "GlassesWsClient-$mySessionId-$wsUrl")
        thread.isDaemon = true
        readerThread = thread
        thread.start()
    }

    fun sendCameraJpegFrame(seq: Int, timestampMs: Long, jpegBytes: ByteArray): Boolean {
        if (!isConnected.get() || jpegBytes.isEmpty()) return false
        val payload = encodeVideoFramePacket(seq, timestampMs, jpegBytes)
        return sendMaskedFrame(OPCODE_BINARY, payload)
    }

    fun sendTextMessage(text: String): Boolean {
        if (!isConnected.get() || text.isEmpty()) return false
        return sendMaskedFrame(OPCODE_TEXT, text.toByteArray(Charsets.UTF_8))
    }

    fun nextSeq(): Int = sendSeq.incrementAndGet()

    fun disconnect(reason: String = "stopped") {
        activeSessionId.incrementAndGet()
        isConnected.set(false)
        isConnecting.set(false)
        output = null
        runCatching { socket?.close() }
        socket = null
        readerThread?.interrupt()
        readerThread = null
    }

    private fun performClientHandshake(
        input: BufferedInputStream,
        output: BufferedOutputStream,
        host: String,
        port: Int,
        path: String
    ) {
        val keyBytes = ByteArray(16).also { rng.nextBytes(it) }
        val wsKey = encodeBase64(keyBytes)
        val req = buildString {
            append("GET ").append(path).append(" HTTP/1.1\r\n")
            append("Host: ").append(host).append(':').append(port).append("\r\n")
            append("Upgrade: websocket\r\n")
            append("Connection: Upgrade\r\n")
            append("Sec-WebSocket-Key: ").append(wsKey).append("\r\n")
            append("Sec-WebSocket-Version: 13\r\n\r\n")
        }
        output.write(req.toByteArray(Charsets.US_ASCII))
        output.flush()

        val statusLine = readHttpLine(input) ?: throw IOException("Empty handshake response")
        if (!statusLine.contains("101")) {
            throw IOException("WebSocket upgrade rejected: $statusLine")
        }
        var acceptHeader: String? = null
        while (true) {
            val line = readHttpLine(input) ?: break
            if (line.isEmpty()) break
            if (line.lowercase().startsWith("sec-websocket-accept:")) {
                acceptHeader = line.substringAfter(':').trim()
            }
        }
        val expectedAccept = computeAcceptKey(wsKey)
        if (acceptHeader != null && acceptHeader != expectedAccept) {
            throw IOException("Sec-WebSocket-Accept mismatch")
        }
    }

    private fun readHttpLine(input: BufferedInputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val b = input.read()
            if (b == -1) return if (sb.isEmpty()) null else sb.toString()
            val c = b.toChar()
            if (c == '\n') return sb.toString().trimEnd('\r')
            if (sb.length < 4096) sb.append(c)
        }
    }

    private fun readServerFrame(input: DataInputStream) {
        val b0 = input.read()
        if (b0 == -1) throw EOFException("End of server stream")
        val opcode = b0 and 0x0F

        val b1 = input.read()
        if (b1 == -1) throw EOFException("End of server stream")
        val masked = (b1 and 0x80) != 0
        var len = (b1 and 0x7F).toLong()
        if (len == 126L) {
            len = input.readUnsignedShort().toLong()
        } else if (len == 127L) {
            len = input.readLong()
        }
        if (len < 0 || len > MAX_SERVER_PAYLOAD) {
            throw IOException("Invalid server frame length: $len")
        }

        val maskKey = if (masked) ByteArray(4).also { input.readFully(it) } else null
        val payload = ByteArray(len.toInt())
        input.readFully(payload)
        if (maskKey != null) {
            for (i in payload.indices) {
                payload[i] = (payload[i].toInt() xor maskKey[i % 4].toInt()).toByte()
            }
        }

        when (opcode) {
            OPCODE_PING -> {
                // Immediately echo exact payload (including 12B RTTP ping timestamp) as OPCODE_PONG
                sendMaskedFrame(OPCODE_PONG, payload)
            }
            OPCODE_CLOSE -> {
                sendMaskedFrame(OPCODE_CLOSE, payload)
                throw EOFException("Server requested close")
            }
            OPCODE_TEXT -> {
                listener.onHudTextMessage(String(payload, Charsets.UTF_8))
            }
            OPCODE_PONG, OPCODE_BINARY -> Unit
        }
    }

    private fun sendMaskedFrame(opcode: Int, payload: ByteArray): Boolean {
        val out = output ?: return false
        val maskKey = ByteArray(4).also { rng.nextBytes(it) }
        return try {
            synchronized(writeLock) {
                out.write(0x80 or (opcode and 0x0F))
                val len = payload.size
                when {
                    len <= 125 -> out.write(0x80 or len)
                    len <= 65535 -> {
                        out.write(0x80 or 126)
                        out.write((len ushr 8) and 0xFF)
                        out.write(len and 0xFF)
                    }
                    else -> {
                        out.write(0x80 or 127)
                        for (i in 7 downTo 0) {
                            out.write(((len.toLong() ushr (i * 8)) and 0xFF).toInt())
                        }
                    }
                }
                out.write(maskKey)
                if (len > 0) {
                    val masked = ByteArray(len)
                    for (i in 0 until len) {
                        masked[i] = (payload[i].toInt() xor maskKey[i % 4].toInt()).toByte()
                    }
                    out.write(masked)
                }
                out.flush()
            }
            true
        } catch (_: Exception) {
            // Broken pipe / reset: close socket promptly so readerThread unblocks and triggers reconnect
            val broken = socket
            if (broken != null && output === out) {
                runCatching { broken.close() }
            }
            false
        }
    }

    companion object {
        data class StreamControlDirective(
            val tier: String,
            val jpegQuality: Int,
            val minIntervalMs: Long
        )

        private const val OPCODE_TEXT = 0x01
        private const val OPCODE_BINARY = 0x02
        private const val OPCODE_CLOSE = 0x08
        private const val OPCODE_PING = 0x09
        private const val OPCODE_PONG = 0x0A
        private const val MAX_SERVER_PAYLOAD = 1024 * 1024L
        private const val RFC_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
        private const val BASE64 = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"

        private val CTRL_TYPE_REGEX = Regex(""""type"\s*:\s*"ctrl"""")
        private val CTRL_TIER_REGEX = Regex(""""tier"\s*:\s*"([^"]+)"""")
        private val CTRL_QUALITY_REGEX = Regex(""""jpegQuality"\s*:\s*(\d+)""")
        private val CTRL_INTERVAL_REGEX = Regex(""""minIntervalMs"\s*:\s*(\d+)""")

        /**
         * Parses a Part D closed-loop ABR control directive JSON message (`{"type":"ctrl",...}`).
         */
        fun parseStreamControlDirective(rawJson: String): StreamControlDirective? {
            if (!CTRL_TYPE_REGEX.containsMatchIn(rawJson)) return null
            val quality = CTRL_QUALITY_REGEX.find(rawJson)?.groupValues?.getOrNull(1)?.toIntOrNull()
                ?: return null
            val interval = CTRL_INTERVAL_REGEX.find(rawJson)?.groupValues?.getOrNull(1)?.toLongOrNull()
                ?: return null
            val tier = CTRL_TIER_REGEX.find(rawJson)?.groupValues?.getOrNull(1)?.takeIf { it.isNotBlank() }
                ?: "ABR"
            return StreamControlDirective(
                tier = tier,
                jpegQuality = quality.coerceIn(CameraFrameStreamer.MIN_JPEG_QUALITY, CameraFrameStreamer.MAX_JPEG_QUALITY),
                minIntervalMs = interval.coerceIn(CameraFrameStreamer.MIN_FRAME_INTERVAL_MS, CameraFrameStreamer.MAX_FRAME_INTERVAL_MS)
            )
        }

        fun encodeVideoFramePacket(seq: Int, timestampMs: Long, jpegBytes: ByteArray): ByteArray {
            return ByteBuffer.allocate(12 + jpegBytes.size)
                .order(ByteOrder.BIG_ENDIAN)
                .putInt(seq)
                .putLong(timestampMs)
                .put(jpegBytes)
                .array()
        }

        internal fun computeAcceptKey(clientKey: String): String {
            val sha1 = MessageDigest.getInstance("SHA-1")
                .digest((clientKey.trim() + RFC_GUID).toByteArray(Charsets.US_ASCII))
            return encodeBase64(sha1)
        }

        internal fun encodeBase64(data: ByteArray): String {
            val sb = StringBuilder(((data.size + 2) / 3) * 4)
            var i = 0
            while (i < data.size) {
                val b0 = data[i].toInt() and 0xFF
                val has1 = i + 1 < data.size
                val has2 = i + 2 < data.size
                val b1 = if (has1) data[i + 1].toInt() and 0xFF else 0
                val b2 = if (has2) data[i + 2].toInt() and 0xFF else 0
                val triple = (b0 shl 16) or (b1 shl 8) or b2
                sb.append(BASE64[(triple ushr 18) and 0x3F])
                sb.append(BASE64[(triple ushr 12) and 0x3F])
                sb.append(if (has1) BASE64[(triple ushr 6) and 0x3F] else '=')
                sb.append(if (has2) BASE64[triple and 0x3F] else '=')
                i += 3
            }
            return sb.toString()
        }
    }
}
