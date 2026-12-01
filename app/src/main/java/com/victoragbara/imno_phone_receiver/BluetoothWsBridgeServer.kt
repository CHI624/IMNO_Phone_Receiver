package com.victoragbara.imno_phone_receiver

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothServerSocket
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Zero-configuration Bluetooth Classic RFCOMM bridge for `IMNO_Phone_Receiver`.
 *
 * When the phone and INMO Air2 smart glasses are on an AP-isolated public Wi-Fi network
 * (`attwifi`, `eduroam`, `PAL3.0`, airports, hotels) where Wi-Fi client-to-client packets
 * are dropped, this server listens on an insecure RFCOMM channel and transparently pipes
 * the glasses' RFC-6455 `/discover` and `/ingest` WebSocket traffic straight into the local
 * `GlassesWebSocketServer` (`127.0.0.1:<wsPort>`).
 *
 * Requires zero external accounts, zero auth keys, and zero Wi-Fi switching.
 */
class BluetoothWsBridgeServer(
    private val context: Context,
    @Volatile private var listener: Listener? = null
) {

    data class BridgeState(
        val listening: Boolean = false,
        val activePeerName: String = "",
        val activeStreams: Int = 0,
        val bytesForwarded: Long = 0L,
        val statusText: String = "BT: Idle"
    )

    interface Listener {
        fun onBluetoothBridgeStateChanged(state: BridgeState)
    }

    private val isRunning = AtomicBoolean(false)
    @Volatile private var localTargetPort: Int = GlassesWebSocketServer.DEFAULT_PORT
    @Volatile private var serverSocket: BluetoothServerSocket? = null
    @Volatile private var acceptThread: Thread? = null
    private val activeStreams = AtomicInteger(0)
    private val bytesForwarded = AtomicLong(0L)
    private val latestStateRef = AtomicReference(BridgeState())

    fun setListener(newListener: Listener?) {
        listener = newListener
        newListener?.onBluetoothBridgeStateChanged(latestStateRef.get())
    }

    fun latestState(): BridgeState = latestStateRef.get()

    fun hasBluetoothPermission(): Boolean {
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
    }

    fun updateLocalTargetPort(port: Int) {
        if (port > 0) localTargetPort = port
    }

    @SuppressLint("MissingPermission")
    fun start(targetWsPort: Int = GlassesWebSocketServer.DEFAULT_PORT) {
        if (targetWsPort > 0) localTargetPort = targetWsPort
        if (!hasBluetoothPermission()) {
            publishState(BridgeState(listening = false, statusText = "BT: Permission needed"))
            return
        }
        val adapter = getBluetoothAdapter()
        if (adapter == null || !adapter.isEnabled) {
            publishState(BridgeState(listening = false, statusText = "BT: Off"))
            return
        }
        if (!isRunning.compareAndSet(false, true)) return

        val thread = Thread({
            while (isRunning.get()) {
                var srv: BluetoothServerSocket? = null
                try {
                    val btAdapter = getBluetoothAdapter()
                    if (btAdapter == null || !btAdapter.isEnabled) {
                        publishState(BridgeState(listening = false, statusText = "BT: Off"))
                        Thread.sleep(3_000L)
                        continue
                    }
                    srv = btAdapter.listenUsingInsecureRfcommWithServiceRecord(SERVICE_NAME, SERVICE_UUID)
                    serverSocket = srv
                    publishState(
                        BridgeState(
                            listening = true,
                            activeStreams = activeStreams.get(),
                            bytesForwarded = bytesForwarded.get(),
                            statusText = "BT: Ready"
                        )
                    )
                    while (isRunning.get()) {
                        val btClient = srv.accept() ?: continue
                        handleBluetoothClientAsync(btClient)
                    }
                } catch (_: Exception) {
                    if (!isRunning.get()) break
                    runCatching { Thread.sleep(1_500L) }
                } finally {
                    runCatching { srv?.close() }
                    if (serverSocket === srv) serverSocket = null
                }
            }
        }, "BluetoothWsBridgeServer-Accept")
        thread.isDaemon = true
        acceptThread = thread
        thread.start()
    }

    @SuppressLint("MissingPermission")
    private fun handleBluetoothClientAsync(btSocket: BluetoothSocket) {
        val peerName = runCatching { btSocket.remoteDevice?.name }.getOrNull().orEmpty()
            .ifBlank { runCatching { btSocket.remoteDevice?.address }.getOrNull().orEmpty() }
            .ifBlank { "Glasses-BT" }

        val worker = Thread({
            var localTcp: Socket? = null
            val streamsNow = activeStreams.incrementAndGet()
            publishState(
                BridgeState(
                    listening = true,
                    activePeerName = peerName,
                    activeStreams = streamsNow,
                    bytesForwarded = bytesForwarded.get(),
                    statusText = "BT: Connected ($peerName)"
                )
            )
            try {
                localTcp = Socket().apply {
                    tcpNoDelay = true
                    connect(InetSocketAddress("127.0.0.1", localTargetPort), 2_500)
                }
                val btIn = btSocket.inputStream
                val btOut = btSocket.outputStream
                val tcpIn = localTcp.getInputStream()
                val tcpOut = localTcp.getOutputStream()

                val t1 = Thread({ pipeStream(btIn, tcpOut, localTcp, btSocket) }, "BT-to-WS")
                val t2 = Thread({ pipeStream(tcpIn, btOut, localTcp, btSocket) }, "WS-to-BT")
                t1.isDaemon = true
                t2.isDaemon = true
                t1.start()
                t2.start()
                t1.join()
                t2.join()
            } catch (_: Exception) {
                // Peer closed or local WS unavailable
            } finally {
                runCatching { localTcp?.close() }
                runCatching { btSocket.close() }
                val rem = activeStreams.decrementAndGet().coerceAtLeast(0)
                publishState(
                    BridgeState(
                        listening = isRunning.get(),
                        activePeerName = if (rem > 0) peerName else "",
                        activeStreams = rem,
                        bytesForwarded = bytesForwarded.get(),
                        statusText = if (rem > 0) "BT: Connected ($peerName)" else "BT: Ready"
                    )
                )
            }
        }, "BluetoothWsBridgeServer-Client-$peerName")
        worker.isDaemon = true
        worker.start()
    }

    private fun pipeStream(
        src: InputStream,
        dst: OutputStream,
        tcpSock: Socket,
        btSock: BluetoothSocket
    ) {
        val buf = ByteArray(16 * 1024)
        try {
            while (isRunning.get()) {
                val n = src.read(buf)
                if (n <= 0) break
                dst.write(buf, 0, n)
                dst.flush()
                bytesForwarded.addAndGet(n.toLong())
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
        acceptThread?.interrupt()
        acceptThread = null
        publishState(BridgeState(listening = false, statusText = "BT: Stopped"))
    }

    private fun getBluetoothAdapter(): BluetoothAdapter? {
        return runCatching {
            val mgr = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
            mgr?.adapter
        }.getOrNull()
    }

    private fun publishState(state: BridgeState) {
        val prev = latestStateRef.getAndSet(state)
        if (prev != state) {
            listener?.onBluetoothBridgeStateChanged(state)
        }
    }

    companion object {
        const val SERVICE_NAME = "IMNO-Phone-Receiver-WS"
        val SERVICE_UUID: UUID = UUID.fromString("7b5c8c10-4b2a-4d3e-9a8f-1c2d3e4f5a60")
    }
}
