package com.victoragbara.imno_glasses_streamer

import android.content.Context
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/**
 * Zero-login, end-to-end encrypted Public Wi-Fi Relay loopback proxy for `:glasses`.
 *
 * Binds `127.0.0.1:18096` locally and tunnels `/discover` (rewriting `wsPort` to `18096`) and
 * `/ingest` WebSocket traffic over outbound TLS/WSS to `PublicRelayWsBridgeServer` inside
 * `IMNO_Phone_Receiver` — working cleanly across Purdue `PAL3.0`, `attwifi`, `eduroam`, and
 * Mac Android Emulator NAT (`10.0.2.16`) with ZERO hotspot, ZERO Tailscale login, and ZERO scripts.
 */
class PublicRelayWsBridgeClient(private val context: Context) {

    data class RelayStatus(
        val enabled: Boolean = true,
        val brokerConnected: Boolean = false,
        val peerOnline: Boolean = false,
        val brokerLabel: String = "",
        val roomCode: String = DEFAULT_ROOM_CODE
    )

    interface Listener {
        fun onRelayStatusChanged(status: RelayStatus)
    }

    private data class BrokerEndpoint(
        val host: String,
        val port: Int,
        val wsPath: String?,
        val label: String
    )

    private class ProxyStreamSession(
        val streamId: Int,
        val localTcp: Socket,
        val incomingQueue: LinkedBlockingQueue<ByteArray> = LinkedBlockingQueue(96),
        val closed: AtomicBoolean = AtomicBoolean(false)
    )

    private val appContext = context.applicationContext
    @Volatile private var listener: Listener? = null
    private val isRunning = AtomicBoolean(false)
    @Volatile private var serverSocket: ServerSocket? = null
    @Volatile private var acceptThread: Thread? = null
    @Volatile private var brokerThread: Thread? = null
    @Volatile private var activeBrokerSocket: Socket? = null
    @Volatile private var activeTransport: MqttTransport? = null
    @Volatile private var activeC2sTopic: String = ""
    @Volatile private var activeAesKey: SecretKeySpec? = null
    @Volatile private var boundPort: Int = -1
    @Volatile private var lastPeerPresenceMs: Long = 0L

    private val streamIdGen = AtomicInteger((System.nanoTime() and 0x7FFFFF).toInt() + 1)
    private val activeStreams = ConcurrentHashMap<Int, ProxyStreamSession>()
    private val statusRef = AtomicReference(RelayStatus(enabled = isEnabled(), roomCode = getRoomCode()))
    private val brokerWriteLock = Any()
    private val secureRandom = SecureRandom()

    fun setListener(newListener: Listener?) {
        listener = newListener
        newListener?.onRelayStatusChanged(latestStatus())
    }

    private fun publishStatus(next: RelayStatus) {
        val prev = statusRef.getAndSet(next)
        if (prev != next) {
            listener?.onRelayStatusChanged(next)
        }
    }

    fun latestStatus(): RelayStatus {
        val st = statusRef.get()
        val peerAlive = (System.currentTimeMillis() - lastPeerPresenceMs) <= PEER_PRESENCE_TTL_MS
        return if (st.peerOnline != peerAlive) st.copy(peerOnline = peerAlive) else st
    }

    fun isEnabled(): Boolean =
        appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_ENABLED, true)

    fun setEnabled(enabled: Boolean) {
        appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_ENABLED, enabled)
            .apply()
        if (enabled) start() else stop()
    }

    fun getRoomCode(): String =
        (appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_ROOM_CODE, DEFAULT_ROOM_CODE) ?: DEFAULT_ROOM_CODE)
            .trim()
            .ifBlank { DEFAULT_ROOM_CODE }

    fun setRoomCode(code: String) {
        val cleaned = code.trim().ifBlank { DEFAULT_ROOM_CODE }
        val prev = getRoomCode()
        appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_ROOM_CODE, cleaned)
            .apply()
        if (cleaned != prev && isRunning.get()) {
            stop()
            start()
        }
    }

    /**
     * Returns `18096` whenever the local proxy and outbound broker link are active.
     */
    fun activeProxyPort(): Int? {
        if (!isEnabled() || !isRunning.get() || boundPort <= 0) return null
        if (activeTransport == null || !statusRef.get().brokerConnected) return null
        return boundPort
    }

    /**
     * True when we have received a live presence heartbeat from `IMNO_Phone_Receiver` on the relay.
     */
    fun isPeerReceiverOnline(): Boolean =
        activeProxyPort() != null && (System.currentTimeMillis() - lastPeerPresenceMs) <= PEER_PRESENCE_TTL_MS

    fun start() {
        if (!isEnabled()) {
            statusRef.set(RelayStatus(enabled = false, roomCode = getRoomCode()))
            return
        }
        if (!isRunning.compareAndSet(false, true)) return

        // 1. Local loopback proxy listener (`127.0.0.1:18096`)
        val aThread = Thread({
            var srv: ServerSocket? = null
            try {
                srv = ServerSocket().apply {
                    reuseAddress = true
                    bind(InetSocketAddress("127.0.0.1", LOCAL_PROXY_PORT))
                }
            } catch (_: Exception) {
                runCatching {
                    srv = ServerSocket().apply {
                        reuseAddress = true
                        bind(InetSocketAddress("127.0.0.1", 0))
                    }
                }
            }
            val activeSrv = srv
            if (activeSrv == null) {
                isRunning.set(false)
                return@Thread
            }
            serverSocket = activeSrv
            boundPort = activeSrv.localPort
            try {
                while (isRunning.get() && !activeSrv.isClosed) {
                    val localClient = activeSrv.accept()
                    handleLocalClientAsync(localClient, boundPort)
                }
            } catch (_: Exception) {
                // Stopped
            } finally {
                runCatching { activeSrv.close() }
                if (serverSocket === activeSrv) serverSocket = null
                boundPort = -1
            }
        }, "PublicRelayClient-Accept")
        aThread.isDaemon = true
        acceptThread = aThread
        aThread.start()

        // 2. Persistent outbound encrypted broker connection
        val bThread = Thread({
            var brokerIdx = 0
            while (isRunning.get()) {
                val room = getRoomCode()
                val ep = BROKERS[brokerIdx % BROKERS.size]
                val connectedOnce = runBrokerSession(ep, room)
                closeAllLocalStreams()
                if (!isRunning.get()) break
                if (!connectedOnce) {
                    brokerIdx++
                }
                runCatching { Thread.sleep(if (connectedOnce) 1_000L else 1_600L) }
            }
        }, "PublicRelayClient-Broker")
        bThread.isDaemon = true
        brokerThread = bThread
        bThread.start()
    }

    fun stop() {
        isRunning.set(false)
        runCatching { serverSocket?.close() }
        serverSocket = null
        boundPort = -1
        runCatching { activeBrokerSocket?.close() }
        activeBrokerSocket = null
        activeTransport = null
        acceptThread?.interrupt()
        acceptThread = null
        brokerThread?.interrupt()
        brokerThread = null
        closeAllLocalStreams()
        statusRef.set(RelayStatus(enabled = isEnabled(), roomCode = getRoomCode()))
    }

    private fun runBrokerSession(ep: BrokerEndpoint, roomCode: String): Boolean {
        val aesKey = deriveAesKey(roomCode)
        val channelHash = deriveChannelHash(roomCode)
        val c2sTopic = "imno/v1/$channelHash/c2s"
        val s2cTopic = "imno/v1/$channelHash/s2c"
        val presenceTopic = "imno/v1/$channelHash/presence"
        val clientId = "imno_gl_${channelHash.take(8)}_${System.nanoTime() and 0xFFFF}"

        var sock: SSLSocket? = null
        var keepaliveThread: Thread? = null
        var connectedOnce = false
        mqttReadBytes = ByteArray(0)
        mqttReadOffset = 0
        try {
            sock = openTlsSocketWithDohFallback(ep.host, ep.port, timeoutMs = 6_000)
            activeBrokerSocket = sock
            val rawOut = sock.outputStream
            val rawIn = BufferedInputStream(sock.inputStream, 65536)

            val transport: MqttTransport = if (ep.wsPath != null) {
                performWssHandshake(rawIn, rawOut, ep.host, ep.port, ep.wsPath)
                WssMqttTransport(rawIn, rawOut)
            } else {
                RawMqttTransport(rawIn, rawOut)
            }

            sendMqttPacket(transport, buildMqttConnect(clientId, keepAliveSec = 30))
            val connack = readNextMqttPacket(transport) ?: return false
            if ((connack.first.toInt() and 0xF0) != 0x20 || connack.second.size < 2 || connack.second[1].toInt() != 0) {
                return false
            }

            // Subscribe to both s2c data and receiver presence
            sendMqttPacket(transport, buildMqttSubscribe(packetId = 1, topic = s2cTopic))
            val sub1 = readNextMqttPacket(transport) ?: return false
            if ((sub1.first.toInt() and 0xF0) != 0x90) return false

            sendMqttPacket(transport, buildMqttSubscribe(packetId = 2, topic = presenceTopic))
            val sub2 = readNextMqttPacket(transport) ?: return false
            if ((sub2.first.toInt() and 0xF0) != 0x90) return false

            connectedOnce = true
            activeAesKey = aesKey
            activeC2sTopic = c2sTopic
            activeTransport = transport
            publishStatus(
                RelayStatus(
                    enabled = true,
                    brokerConnected = true,
                    peerOnline = isPeerReceiverOnline(),
                    brokerLabel = ep.label,
                    roomCode = roomCode
                )
            )

            // Ping receiver immediately so presence confirms within ~200ms even between 5s heartbeats
            runCatching {
                val enc = encryptFrame(aesKey, buildControlFrame(TYPE_PING, 0, 0, ByteArray(0)))
                sendMqttPacket(transport, buildMqttPublish(c2sTopic, enc, retain = false))
            }

            val aliveFlag = AtomicBoolean(true)
            keepaliveThread = Thread({
                while (isRunning.get() && aliveFlag.get() && !sock.isClosed) {
                    runCatching { Thread.sleep(12_000L) }
                    if (!isRunning.get() || !aliveFlag.get() || sock.isClosed) break
                    try {
                        sendMqttPacket(transport, byteArrayOf(0xC0.toByte(), 0x00)) // PINGREQ
                    } catch (_: Exception) {
                        runCatching { sock.close() }
                        break
                    }
                }
            }, "PublicRelayClient-Keepalive").apply {
                isDaemon = true
                start()
            }

            while (isRunning.get() && !sock.isClosed) {
                val pkt = readNextMqttPacket(transport) ?: break
                val pktType = pkt.first.toInt() and 0xF0
                if (pktType == 0x30) {
                    val parsed = parseMqttPublish(pkt.first, pkt.second) ?: continue
                    val topic = parsed.first
                    val plain = decryptFrame(aesKey, parsed.second) ?: continue
                    if (plain.size < HEADER_BYTES) continue
                    val frameType = plain[0].toInt() and 0xFF
                    val bb = ByteBuffer.wrap(plain)
                    val streamId = bb.getInt(1)
                    val payload = if (plain.size > HEADER_BYTES) plain.copyOfRange(HEADER_BYTES, plain.size) else ByteArray(0)

                    if (topic == presenceTopic || frameType == TYPE_PRESENCE || frameType == TYPE_PONG) {
                        lastPeerPresenceMs = System.currentTimeMillis()
                        publishStatus(
                            RelayStatus(
                                enabled = true,
                                brokerConnected = true,
                                peerOnline = true,
                                brokerLabel = ep.label,
                                roomCode = roomCode
                            )
                        )
                        continue
                    }

                    if (topic == s2cTopic) {
                        lastPeerPresenceMs = System.currentTimeMillis()
                        when (frameType) {
                            TYPE_DATA -> {
                                val sess = activeStreams[streamId]
                                if (sess != null && !sess.closed.get() && payload.isNotEmpty()) {
                                    if (!sess.incomingQueue.offer(payload, 250, TimeUnit.MILLISECONDS)) {
                                        sess.incomingQueue.poll()
                                        sess.incomingQueue.offer(payload)
                                    }
                                }
                            }
                            TYPE_CLOSE -> {
                                // Enqueue graceful EOF sentinel so writerThread flushes all prior DATA chunks first!
                                activeStreams[streamId]?.incomingQueue?.offer(ByteArray(0))
                            }
                        }
                    }
                }
            }
            aliveFlag.set(false)
        } catch (_: Exception) {
            // Reconnect
        } finally {
            keepaliveThread?.interrupt()
            activeTransport = null
            runCatching { sock?.close() }
            if (activeBrokerSocket === sock) activeBrokerSocket = null
            statusRef.set(
                RelayStatus(
                    enabled = isEnabled(),
                    brokerConnected = false,
                    peerOnline = false,
                    brokerLabel = ep.label,
                    roomCode = roomCode
                )
            )
        }
        return connectedOnce
    }

    private fun handleLocalClientAsync(localTcp: Socket, proxyPort: Int) {
        val worker = Thread({
            val transport = activeTransport
            val aesKey = activeAesKey
            val c2sTopic = activeC2sTopic
            if (transport == null || aesKey == null || c2sTopic.isEmpty()) {
                runCatching { localTcp.close() }
                return@Thread
            }
            val streamId = streamIdGen.incrementAndGet()
            val session = ProxyStreamSession(streamId, localTcp)
            activeStreams[streamId] = session

            var writerThread: Thread? = null
            try {
                localTcp.tcpNoDelay = true
                // Open remote stream on phone receiver
                val openEnc = encryptFrame(aesKey, buildControlFrame(TYPE_OPEN, streamId, 0, ByteArray(0)))
                sendMqttPacket(transport, buildMqttPublish(c2sTopic, openEnc, retain = false))

                val tcpIn = localTcp.getInputStream()
                val tcpOut = localTcp.getOutputStream()

                // Drain remote s2c -> local TCP (rewriting /discover wsPort -> proxyPort)
                writerThread = Thread({
                    var chunksCheckedForDiscover = 0
                    try {
                        while (isRunning.get() && !session.closed.get()) {
                            val chunk = session.incomingQueue.poll(300, TimeUnit.MILLISECONDS) ?: continue
                            if (chunk.isEmpty()) break // Graceful remote EOF after draining all DATA chunks
                            if (chunksCheckedForDiscover < 2) {
                                chunksCheckedForDiscover++
                                val rewritten = BluetoothWsBridgeClient.rewriteDiscoverPortInBytes(chunk, chunk.size, proxyPort)
                                tcpOut.write(rewritten)
                            } else {
                                tcpOut.write(chunk)
                            }
                            tcpOut.flush()
                        }
                    } catch (_: Exception) {
                        // Local TCP closed
                    } finally {
                        closeLocalStream(streamId, notifyRemote = false)
                    }
                }, "PublicRelayClient-MqttToTcp-$streamId").apply {
                    isDaemon = true
                    start()
                }

                // Pipe local TCP -> remote c2s
                val buf = ByteArray(MAX_CHUNK_BYTES)
                var seq = 0
                while (isRunning.get() && !session.closed.get()) {
                    val n = tcpIn.read(buf)
                    if (n <= 0) break
                    val chunk = buf.copyOf(n)
                    val enc = encryptFrame(aesKey, buildControlFrame(TYPE_DATA, streamId, seq++, chunk))
                    sendMqttPacket(transport, buildMqttPublish(c2sTopic, enc, retain = false))
                }
            } catch (_: Exception) {
                // Closed
            } finally {
                closeLocalStream(streamId, notifyRemote = true)
                writerThread?.interrupt()
                runCatching { localTcp.close() }
            }
        }, "PublicRelayClient-Pipe")
        worker.isDaemon = true
        worker.start()
    }

    private fun closeLocalStream(streamId: Int, notifyRemote: Boolean) {
        val removed = activeStreams.remove(streamId) ?: return
        if (!removed.closed.compareAndSet(false, true)) return
        runCatching { removed.localTcp.close() }
        if (notifyRemote) {
            val transport = activeTransport
            val aesKey = activeAesKey
            val c2sTopic = activeC2sTopic
            if (transport != null && aesKey != null && c2sTopic.isNotEmpty()) {
                runCatching {
                    val enc = encryptFrame(aesKey, buildControlFrame(TYPE_CLOSE, streamId, 0, ByteArray(0)))
                    sendMqttPacket(transport, buildMqttPublish(c2sTopic, enc, retain = false))
                }
            }
        }
    }

    private fun closeAllLocalStreams() {
        val keys = activeStreams.keys.toList()
        for (k in keys) {
            activeStreams.remove(k)?.let { sess ->
                sess.closed.set(true)
                runCatching { sess.localTcp.close() }
            }
        }
    }

    private fun sendMqttPacket(transport: MqttTransport, packet: ByteArray) {
        synchronized(brokerWriteLock) {
            transport.writePacket(packet)
        }
    }

    private fun encryptFrame(key: SecretKeySpec, plain: ByteArray): ByteArray {
        val iv = ByteArray(12)
        secureRandom.nextBytes(iv)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, iv))
        val ct = cipher.doFinal(plain)
        return ByteArray(12 + ct.size).also { out ->
            System.arraycopy(iv, 0, out, 0, 12)
            System.arraycopy(ct, 0, out, 12, ct.size)
        }
    }

    private fun decryptFrame(key: SecretKeySpec, encrypted: ByteArray): ByteArray? {
        if (encrypted.size < 12 + 16) return null
        return runCatching {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, encrypted, 0, 12))
            cipher.doFinal(encrypted, 12, encrypted.size - 12)
        }.getOrNull()
    }

    private interface MqttTransport {
        fun writePacket(mqttBytes: ByteArray)
        fun readMoreBytes(): ByteArray?
    }

    private class RawMqttTransport(
        private val input: InputStream,
        private val output: OutputStream
    ) : MqttTransport {
        private val tmp = ByteArray(32768)
        override fun writePacket(mqttBytes: ByteArray) {
            output.write(mqttBytes)
            output.flush()
        }

        override fun readMoreBytes(): ByteArray? {
            val n = input.read(tmp)
            return if (n <= 0) null else tmp.copyOf(n)
        }
    }

    private class WssMqttTransport(
        private val input: BufferedInputStream,
        private val output: OutputStream
    ) : MqttTransport {
        private val rng = SecureRandom()
        private val dataIn = DataInputStream(input)

        override fun writePacket(mqttBytes: ByteArray) {
            val frame = encodeMaskedWsFrame(opcode = 0x02, payload = mqttBytes, rng = rng)
            output.write(frame)
            output.flush()
        }

        override fun readMoreBytes(): ByteArray? {
            while (true) {
                val b0 = dataIn.read()
                if (b0 < 0) return null
                val b1 = dataIn.read()
                if (b1 < 0) return null
                val opcode = b0 and 0x0F
                val masked = (b1 and 0x80) != 0
                var len = (b1 and 0x7F).toLong()
                if (len == 126L) {
                    len = dataIn.readUnsignedShort().toLong()
                } else if (len == 127L) {
                    len = dataIn.readLong()
                }
                if (len < 0 || len > 4 * 1024 * 1024) return null
                val mask = if (masked) ByteArray(4).also { dataIn.readFully(it) } else null
                val payload = ByteArray(len.toInt())
                dataIn.readFully(payload)
                if (mask != null) {
                    for (i in payload.indices) {
                        payload[i] = (payload[i].toInt() xor mask[i and 3].toInt()).toByte()
                    }
                }
                when (opcode) {
                    0x02, 0x00 -> return payload
                    0x09 -> {
                        synchronized(output) {
                            output.write(encodeMaskedWsFrame(0x0A, payload, rng))
                            output.flush()
                        }
                    }
                    0x08 -> return null
                    else -> continue
                }
            }
        }
    }

    private var mqttReadBytes = ByteArray(0)
    private var mqttReadOffset = 0

    private fun readNextMqttPacket(transport: MqttTransport): Pair<Byte, ByteArray>? {
        while (true) {
            val avail = mqttReadBytes.size - mqttReadOffset
            if (avail >= 2) {
                val firstByte = mqttReadBytes[mqttReadOffset]
                var mult = 1
                var remLen = 0
                var pos = mqttReadOffset + 1
                var completeLen = false
                var encodedBytes = 0
                while (pos < mqttReadBytes.size && encodedBytes < 4) {
                    val b = mqttReadBytes[pos].toInt() and 0xFF
                    remLen += (b and 0x7F) * mult
                    pos++
                    encodedBytes++
                    if ((b and 0x80) == 0) {
                        completeLen = true
                        break
                    }
                    mult *= 128
                }
                if (completeLen) {
                    val headerLen = pos - mqttReadOffset
                    val totalLen = headerLen + remLen
                    if (avail >= totalLen) {
                        val body = mqttReadBytes.copyOfRange(pos, mqttReadOffset + totalLen)
                        mqttReadOffset += totalLen
                        if (mqttReadOffset == mqttReadBytes.size) {
                            mqttReadBytes = ByteArray(0)
                            mqttReadOffset = 0
                        } else if (mqttReadOffset > 32768) {
                            mqttReadBytes = mqttReadBytes.copyOfRange(mqttReadOffset, mqttReadBytes.size)
                            mqttReadOffset = 0
                        }
                        return firstByte to body
                    }
                }
            }
            val more = transport.readMoreBytes() ?: return null
            if (more.isEmpty()) continue
            val remaining = mqttReadBytes.size - mqttReadOffset
            val combined = ByteArray(remaining + more.size)
            if (remaining > 0) {
                System.arraycopy(mqttReadBytes, mqttReadOffset, combined, 0, remaining)
            }
            System.arraycopy(more, 0, combined, remaining, more.size)
            mqttReadBytes = combined
            mqttReadOffset = 0
        }
    }

    companion object {
        private const val PREFS_NAME = "imno_glasses_public_relay_prefs"
        private const val KEY_ENABLED = "public_relay_enabled"
        private const val KEY_ROOM_CODE = "public_relay_room_code"

        const val LOCAL_PROXY_PORT = 18096
        const val DEFAULT_ROOM_CODE = "imno-default-2026"
        private const val PEER_PRESENCE_TTL_MS = 18_000L
        private const val HEADER_BYTES = 9
        private const val MAX_CHUNK_BYTES = 20 * 1024

        private const val TYPE_OPEN = 1
        private const val TYPE_DATA = 2
        private const val TYPE_CLOSE = 3
        private const val TYPE_PING = 4
        private const val TYPE_PONG = 5
        private const val TYPE_PRESENCE = 6

        private val BROKERS = listOf(
            BrokerEndpoint("broker.hivemq.com", 8884, "/mqtt", "HiveMQ-WSS"),
            BrokerEndpoint("broker.emqx.io", 8084, "/mqtt", "EMQX-WSS"),
            BrokerEndpoint("broker.emqx.io", 8883, null, "EMQX-TLS"),
            BrokerEndpoint("test.mosquitto.org", 8081, "/mqtt", "Mosquitto-WSS")
        )

        internal fun deriveAesKey(roomCode: String): SecretKeySpec {
            val digest = MessageDigest.getInstance("SHA-256")
                .digest("imno-relay-key-v1:$roomCode".toByteArray(Charsets.UTF_8))
            return SecretKeySpec(digest, "AES")
        }

        internal fun deriveChannelHash(roomCode: String): String {
            val digest = MessageDigest.getInstance("SHA-256")
                .digest("imno-relay-topic-v1:$roomCode".toByteArray(Charsets.UTF_8))
            return digest.take(8).joinToString("") { "%02x".format(it) }
        }

        internal fun buildControlFrame(type: Int, streamId: Int, seq: Int, payload: ByteArray): ByteArray {
            val out = ByteArray(HEADER_BYTES + payload.size)
            out[0] = type.toByte()
            val bb = ByteBuffer.wrap(out)
            bb.putInt(1, streamId)
            bb.putInt(5, seq)
            if (payload.isNotEmpty()) {
                System.arraycopy(payload, 0, out, HEADER_BYTES, payload.size)
            }
            return out
        }

        internal fun buildMqttConnect(clientId: String, keepAliveSec: Int): ByteArray {
            val idBytes = clientId.toByteArray(Charsets.UTF_8)
            val body = ByteArrayOutputStream().apply {
                write(byteArrayOf(0x00, 0x04, 'M'.code.toByte(), 'Q'.code.toByte(), 'T'.code.toByte(), 'T'.code.toByte()))
                write(0x04)
                write(0x02)
                write((keepAliveSec ushr 8) and 0xFF)
                write(keepAliveSec and 0xFF)
                write((idBytes.size ushr 8) and 0xFF)
                write(idBytes.size and 0xFF)
                write(idBytes)
            }.toByteArray()
            return wrapMqttPacket(0x10, body)
        }

        internal fun buildMqttSubscribe(packetId: Int, topic: String): ByteArray {
            val tBytes = topic.toByteArray(Charsets.UTF_8)
            val body = ByteArrayOutputStream().apply {
                write((packetId ushr 8) and 0xFF)
                write(packetId and 0xFF)
                write((tBytes.size ushr 8) and 0xFF)
                write(tBytes.size and 0xFF)
                write(tBytes)
                write(0x00)
            }.toByteArray()
            return wrapMqttPacket(0x82, body)
        }

        internal fun buildMqttPublish(topic: String, payload: ByteArray, retain: Boolean): ByteArray {
            val tBytes = topic.toByteArray(Charsets.UTF_8)
            val body = ByteArray(2 + tBytes.size + payload.size)
            body[0] = ((tBytes.size ushr 8) and 0xFF).toByte()
            body[1] = (tBytes.size and 0xFF).toByte()
            System.arraycopy(tBytes, 0, body, 2, tBytes.size)
            System.arraycopy(payload, 0, body, 2 + tBytes.size, payload.size)
            return wrapMqttPacket(if (retain) 0x31 else 0x30, body)
        }

        internal fun parseMqttPublish(firstByte: Byte, body: ByteArray): Pair<String, ByteArray>? {
            if (body.size < 2) return null
            val topicLen = ((body[0].toInt() and 0xFF) shl 8) or (body[1].toInt() and 0xFF)
            if (2 + topicLen > body.size) return null
            val topic = String(body, 2, topicLen, Charsets.UTF_8)
            val qos = (firstByte.toInt() ushr 1) and 0x03
            val payloadStart = 2 + topicLen + if (qos > 0) 2 else 0
            if (payloadStart > body.size) return null
            return topic to body.copyOfRange(payloadStart, body.size)
        }

        private fun wrapMqttPacket(headerByte: Int, body: ByteArray): ByteArray {
            val out = ByteArrayOutputStream(5 + body.size)
            out.write(headerByte)
            var x = body.size
            do {
                var enc = x % 128
                x /= 128
                if (x > 0) enc = enc or 0x80
                out.write(enc)
            } while (x > 0)
            out.write(body)
            return out.toByteArray()
        }

        private fun encodeMaskedWsFrame(opcode: Int, payload: ByteArray, rng: SecureRandom): ByteArray {
            val len = payload.size
            val out = ByteArrayOutputStream(14 + len)
            out.write(0x80 or (opcode and 0x0F))
            when {
                len <= 125 -> out.write(0x80 or len)
                len <= 65535 -> {
                    out.write(0x80 or 126)
                    out.write((len ushr 8) and 0xFF)
                    out.write(len and 0xFF)
                }
                else -> {
                    out.write(0x80 or 127)
                    val bb = ByteBuffer.allocate(8).putLong(len.toLong())
                    out.write(bb.array())
                }
            }
            val mask = ByteArray(4)
            rng.nextBytes(mask)
            out.write(mask)
            val masked = ByteArray(len)
            for (i in 0 until len) {
                masked[i] = (payload[i].toInt() xor mask[i and 3].toInt()).toByte()
            }
            out.write(masked)
            return out.toByteArray()
        }

        private fun base64Encode(data: ByteArray): String {
            val table = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"
            val sb = StringBuilder(((data.size + 2) / 3) * 4)
            var i = 0
            while (i < data.size) {
                val b0 = data[i].toInt() and 0xFF
                val b1 = if (i + 1 < data.size) data[i + 1].toInt() and 0xFF else 0
                val b2 = if (i + 2 < data.size) data[i + 2].toInt() and 0xFF else 0
                val triple = (b0 shl 16) or (b1 shl 8) or b2
                sb.append(table[(triple ushr 18) and 0x3F])
                sb.append(table[(triple ushr 12) and 0x3F])
                sb.append(if (i + 1 < data.size) table[(triple ushr 6) and 0x3F] else '=')
                sb.append(if (i + 2 < data.size) table[triple and 0x3F] else '=')
                i += 3
            }
            return sb.toString()
        }

        private fun performWssHandshake(
            input: BufferedInputStream,
            output: OutputStream,
            host: String,
            port: Int,
            path: String
        ) {
            val keyBytes = ByteArray(16).also { SecureRandom().nextBytes(it) }
            val wsKey = base64Encode(keyBytes)
            val req = "GET $path HTTP/1.1\r\n" +
                "Host: $host:$port\r\n" +
                "Upgrade: websocket\r\n" +
                "Connection: Upgrade\r\n" +
                "Sec-WebSocket-Key: $wsKey\r\n" +
                "Sec-WebSocket-Version: 13\r\n" +
                "Sec-WebSocket-Protocol: mqtt\r\n\r\n"
            output.write(req.toByteArray(Charsets.US_ASCII))
            output.flush()

            val sb = StringBuilder()
            var prev3 = 0; var prev2 = 0; var prev1 = 0
            while (sb.length < 8192) {
                val c = input.read()
                if (c < 0) throw IllegalStateException("WSS handshake EOF")
                sb.append(c.toChar())
                if (prev3 == '\r'.code && prev2 == '\n'.code && prev1 == '\r'.code && c == '\n'.code) break
                prev3 = prev2; prev2 = prev1; prev1 = c
            }
            val statusLine = sb.toString().substringBefore("\r\n")
            if (!statusLine.contains("101")) {
                throw IllegalStateException("WSS upgrade rejected: $statusLine")
            }
        }

        internal fun openTlsSocketWithDohFallback(host: String, port: Int, timeoutMs: Int): SSLSocket {
            val resolvedIp = resolveHostWithDohFallback(host)
                ?: throw IllegalStateException("Unable to resolve $host")
            val raw = Socket()
            raw.tcpNoDelay = true
            raw.connect(InetSocketAddress(resolvedIp, port), timeoutMs)
            val factory = SSLSocketFactory.getDefault() as SSLSocketFactory
            val ssl = factory.createSocket(raw, host, port, true) as SSLSocket
            ssl.tcpNoDelay = true
            ssl.soTimeout = 45_000
            runCatching {
                val params = ssl.sslParameters
                params.serverNames = listOf(SNIHostName(host))
                ssl.sslParameters = params
            }
            ssl.startHandshake()
            return ssl
        }

        internal fun resolveHostWithDohFallback(host: String): String? {
            runCatching {
                val addrs = InetAddress.getAllByName(host)
                val v4 = addrs.firstOrNull { it.address.size == 4 } ?: addrs.firstOrNull()
                if (v4 != null) return v4.hostAddress
            }
            for ((dohIp, dohHost, path) in listOf(
                Triple("1.1.1.1", "cloudflare-dns.com", "/dns-query?name=$host&type=A"),
                Triple("8.8.8.8", "dns.google", "/resolve?name=$host&type=A")
            )) {
                val ip = queryDohA(dohIp, dohHost, path)
                if (ip != null) return ip
            }
            return null
        }

        private fun queryDohA(dohIp: String, sniHost: String, path: String): String? {
            return runCatching {
                val raw = Socket()
                raw.connect(InetSocketAddress(dohIp, 443), 3_000)
                val ssl = (SSLSocketFactory.getDefault() as SSLSocketFactory)
                    .createSocket(raw, sniHost, 443, true) as SSLSocket
                ssl.soTimeout = 3_000
                try {
                    val req = "GET $path HTTP/1.1\r\n" +
                        "Host: $sniHost\r\n" +
                        "Accept: application/dns-json\r\n" +
                        "Connection: close\r\n\r\n"
                    ssl.outputStream.write(req.toByteArray(Charsets.US_ASCII))
                    ssl.outputStream.flush()
                    val body = ssl.inputStream.bufferedReader().readText()
                    Regex(""""data"\s*:\s*"(\d{1,3}\.\d{1,3}\.\d{1,3}\.\d{1,3})"""")
                        .find(body)?.groupValues?.getOrNull(1)
                } finally {
                    runCatching { ssl.close() }
                }
            }.getOrNull()
        }
    }
}
