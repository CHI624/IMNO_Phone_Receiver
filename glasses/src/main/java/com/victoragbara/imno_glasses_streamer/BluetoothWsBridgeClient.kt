package com.victoragbara.imno_glasses_streamer

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothClass
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Zero-configuration Bluetooth Classic RFCOMM loopback proxy for `:glasses`.
 *
 * Listens locally on `127.0.0.1:18095`. Whenever `PhoneReceiverFinder` or `GlassesWebSocketClient`
 * connects to `127.0.0.1:18095` (automatically triggered when public Wi-Fi AP isolation blocks
 * direct LAN discovery), this proxy dials the paired phone's `BluetoothWsBridgeServer` over
 * insecure RFCOMM and pipes `/discover` (rewriting `wsPort` to `18095`) and `/ingest` WebSocket
 * camera/HUD frames transparently.
 */
class BluetoothWsBridgeClient(private val context: Context) {

    private val isRunning = AtomicBoolean(false)
    @Volatile private var serverSocket: ServerSocket? = null
    @Volatile private var acceptThread: Thread? = null
    @Volatile private var boundPort: Int = -1
    private val lastWorkingPhoneMac = AtomicReference<String?>(null)
    private val lastConnectedPhoneName = AtomicReference<String>("")
    private val dialLock = Any()

    fun activeProxyPort(): Int? {
        if (!isRunning.get() || boundPort <= 0) return null
        if (!hasBluetoothPermission()) return null
        val adapter = getBluetoothAdapter() ?: return null
        if (!adapter.isEnabled) return null
        return boundPort
    }

    fun connectedPhoneName(): String = lastConnectedPhoneName.get()

    fun hasBluetoothPermission(): Boolean {
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
    }

    fun start() {
        if (!isRunning.compareAndSet(false, true)) return
        val thread = Thread({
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
        }, "BluetoothWsBridgeClient-Accept")
        thread.isDaemon = true
        acceptThread = thread
        thread.start()
    }

    private fun handleLocalClientAsync(localTcp: Socket, proxyPort: Int) {
        val worker = Thread({
            var btSocket: BluetoothSocket? = null
            try {
                localTcp.tcpNoDelay = true
                btSocket = dialPairedPhoneReceiver()
                if (btSocket == null) {
                    runCatching { localTcp.close() }
                    return@Thread
                }
                val tcpIn = localTcp.getInputStream()
                val tcpOut = localTcp.getOutputStream()
                val btIn = btSocket.inputStream
                val btOut = btSocket.outputStream

                val t1 = Thread({ pipeStream(tcpIn, btOut, rewriteDiscoverPort = 0, localTcp, btSocket) }, "WS-to-BT")
                val t2 = Thread({ pipeStream(btIn, tcpOut, rewriteDiscoverPort = proxyPort, localTcp, btSocket) }, "BT-to-WS")
                t1.isDaemon = true
                t2.isDaemon = true
                t1.start()
                t2.start()
                t1.join()
                t2.join()
            } catch (_: Exception) {
                // Closed
            } finally {
                runCatching { localTcp.close() }
                runCatching { btSocket?.close() }
            }
        }, "BluetoothWsBridgeClient-Pipe")
        worker.isDaemon = true
        worker.start()
    }

    @SuppressLint("MissingPermission")
    private fun dialPairedPhoneReceiver(): BluetoothSocket? {
        if (!hasBluetoothPermission()) return null
        val adapter = getBluetoothAdapter() ?: return null
        if (!adapter.isEnabled) return null
        val bonded = runCatching { adapter.bondedDevices }.getOrNull()?.toList().orEmpty()
        if (bonded.isEmpty()) return null

        val preferredMac = lastWorkingPhoneMac.get()
        val ordered = bonded.sortedWith(
            compareByDescending<BluetoothDevice> { it.address == preferredMac }
                .thenByDescending {
                    runCatching { it.bluetoothClass?.majorDeviceClass == BluetoothClass.Device.Major.PHONE }.getOrDefault(false)
                }
        )

        synchronized(dialLock) {
            runCatching { adapter.cancelDiscovery() }
            for (device in ordered) {
                // Retry up to 3x for the preferred/last-working phone to absorb back-to-back /discover -> /ingest RFCOMM teardown
                val attempts = if (device.address == preferredMac || ordered.size == 1) 3 else 1
                repeat(attempts) { attemptIdx ->
                    if (!isRunning.get()) return null
                    var sock: BluetoothSocket? = null
                    try {
                        sock = device.createInsecureRfcommSocketToServiceRecord(SERVICE_UUID)
                        sock.connect()
                        lastWorkingPhoneMac.set(device.address)
                        lastConnectedPhoneName.set(device.name ?: device.address)
                        return sock
                    } catch (_: Exception) {
                        runCatching { sock?.close() }
                        if (attemptIdx + 1 < attempts) {
                            runCatching { Thread.sleep(250L) }
                        }
                    }
                }
            }
        }
        return null
    }

    private fun pipeStream(
        src: InputStream,
        dst: OutputStream,
        rewriteDiscoverPort: Int,
        tcpSock: Socket,
        btSock: BluetoothSocket
    ) {
        val buf = ByteArray(16 * 1024)
        var first = true
        try {
            while (isRunning.get()) {
                val n = src.read(buf)
                if (n <= 0) break
                if (first && rewriteDiscoverPort > 0) {
                    first = false
                    val rewritten = rewriteDiscoverPortInBytes(buf, n, rewriteDiscoverPort)
                    dst.write(rewritten)
                } else {
                    dst.write(buf, 0, n)
                }
                dst.flush()
            }
        } catch (_: Exception) {
            // Stream closed
        } finally {
            runCatching { tcpSock.close() }
            runCatching { btSock.close() }
        }
    }

    fun stop() {
        isRunning.set(false)
        runCatching { serverSocket?.close() }
        serverSocket = null
        boundPort = -1
        acceptThread?.interrupt()
        acceptThread = null
    }

    private fun getBluetoothAdapter(): BluetoothAdapter? {
        return runCatching {
            val mgr = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
            mgr?.adapter
        }.getOrNull()
    }

    companion object {
        const val LOCAL_PROXY_PORT = 18095
        val SERVICE_UUID: UUID = UUID.fromString("7b5c8c10-4b2a-4d3e-9a8f-1c2d3e4f5a60")

        private val WS_PORT_REGEX = Regex(""""wsPort"\s*:\s*\d+""")
        private val CONTENT_LENGTH_REGEX = Regex("""(?i)Content-Length:\s*\d+""")

        internal fun rewriteDiscoverPortInBytes(buf: ByteArray, len: Int, proxyPort: Int): ByteArray {
            val raw = String(buf, 0, len, Charsets.ISO_8859_1)
            if (!raw.contains("imno-glasses-receiver") || !raw.contains("\"wsPort\"")) {
                return buf.copyOf(len)
            }
            var updated = WS_PORT_REGEX.replace(raw, "\"wsPort\":$proxyPort")
            val sep = updated.indexOf("\r\n\r\n")
            if (sep >= 0) {
                val headers = updated.substring(0, sep)
                val body = updated.substring(sep + 4)
                val fixedHeaders = CONTENT_LENGTH_REGEX.replace(headers, "Content-Length: ${body.length}")
                updated = "$fixedHeaders\r\n\r\n$body"
            }
            return updated.toByteArray(Charsets.ISO_8859_1)
        }
    }
}
