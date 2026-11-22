package com.victoragbara.imno_glasses_streamer

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import android.view.WindowManager
import android.widget.Button
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Dynamic Smart-Glasses Camera Streamer & AR HUD Display for INMO Air2.
 *
 * Zero manual IP configuration:
 *  - Automatically locates `IMNO_Phone_Receiver` across Hotspot, PAL3.0, or Home Wi-Fi
 *  - Opens persistent WebSocket `/ingest` stream and transmits 640x480 JPEGs (~15 FPS)
 *  - Responds to RTT PING/PONG probes and displays incoming AI turn-by-turn HUD instructions
 */
class GlassesMainActivity : AppCompatActivity() {

    private lateinit var tvConnStatus: TextView
    private lateinit var tvStreamStats: TextView
    private lateinit var tvHudDirection: TextView
    private lateinit var tvHudDistance: TextView
    private lateinit var btnToggleStream: Button
    private lateinit var btnRescanPhone: Button

    private lateinit var phoneFinder: PhoneReceiverFinder
    private lateinit var wsClient: GlassesWebSocketClient
    private lateinit var cameraStreamer: CameraFrameStreamer

    private val mainHandler = Handler(Looper.getMainLooper())
    private val sendExecutor = Executors.newSingleThreadExecutor()
    private val pendingJpeg = AtomicReference<PendingFrame?>(null)
    private val sendDrainScheduled = AtomicBoolean(false)
    private val isStreamingEnabled = AtomicBoolean(true)
    private val isDestroyedFlag = AtomicBoolean(false)

    private var activeWsUrl: String? = null
    @Volatile private var activeAbrTier: String = "HIGH"
    private var fpsCounter = 0
    private var currentFps = 0
    private var lastFpsTickMs = 0L
    private var lastSentSeq = 0

    private data class PendingFrame(
        val jpeg: ByteArray,
        val captureTimeMs: Long
    )

    private val reconnectRunnable = Runnable {
        if (!isDestroyedFlag.get() && isStreamingEnabled.get() && !wsClient.isConnected()) {
            startDynamicDiscovery()
        }
    }

    private val cameraPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) {
                startStreamingPipeline()
            } else {
                tvConnStatus.text = "Camera permission needed on glasses"
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(R.layout.activity_glasses_main)

        tvConnStatus = findViewById(R.id.tvGlassesConnStatus)
        tvStreamStats = findViewById(R.id.tvGlassesStreamStats)
        tvHudDirection = findViewById(R.id.tvHudDirection)
        tvHudDistance = findViewById(R.id.tvHudDistance)
        btnToggleStream = findViewById(R.id.btnToggleStream)
        btnRescanPhone = findViewById(R.id.btnRescanPhone)

        phoneFinder = PhoneReceiverFinder(this)
        wsClient = GlassesWebSocketClient(object : GlassesWebSocketClient.Listener {
            override fun onConnected(wsUrl: String) {
                runOnUiThread {
                    activeWsUrl = wsUrl
                    tvConnStatus.text = "Connected: $wsUrl"
                    tvHudDirection.text = "● STREAMING"
                }
            }

            override fun onHudTextMessage(text: String) {
                handleIncomingHudJson(text)
            }

            override fun onDisconnected(reason: String) {
                cameraStreamer.resetStreamProfile()
                activeAbrTier = "HIGH"
                runOnUiThread {
                    tvConnStatus.text = "Reconnecting ($reason)…"
                    if (!isDestroyedFlag.get() && isStreamingEnabled.get()) {
                        mainHandler.removeCallbacks(reconnectRunnable)
                        mainHandler.postDelayed(reconnectRunnable, 1_500L)
                    }
                }
            }
        })

        cameraStreamer = CameraFrameStreamer(
            context = this,
            onJpegFrame = { jpeg, _, _, captureTimeMs ->
                if (!isStreamingEnabled.get()) return@CameraFrameStreamer
                pendingJpeg.set(PendingFrame(jpeg, captureTimeMs))
                scheduleFrameSend()
            },
            onError = { err ->
                runOnUiThread { tvConnStatus.text = err }
            }
        )

        btnToggleStream.setOnClickListener {
            val next = !isStreamingEnabled.get()
            isStreamingEnabled.set(next)
            if (next) {
                btnToggleStream.text = "⏸ Pause"
                ensureCameraAndDiscovery()
            } else {
                btnToggleStream.text = "▶ Resume"
                stopAllStreaming()
                tvConnStatus.text = "Paused (tap ▶ Resume to reconnect)"
                tvHudDirection.text = "⏸ PAUSED"
            }
        }

        btnRescanPhone.setOnClickListener {
            isStreamingEnabled.set(true)
            btnToggleStream.text = "⏸ Pause"
            wsClient.disconnect("manual_rescan")
            startDynamicDiscovery()
        }

        ensureCameraAndDiscovery()
    }

    override fun onResume() {
        super.onResume()
        if (isStreamingEnabled.get() && !wsClient.isConnected()) {
            ensureCameraAndDiscovery()
        }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        // Temple touchpad tap or center key toggles pause/resume or reconnect cleanly
        if (keyCode == KeyEvent.KEYCODE_DPAD_CENTER || keyCode == KeyEvent.KEYCODE_ENTER) {
            if (!btnToggleStream.hasFocus() && !btnRescanPhone.hasFocus()) {
                btnRescanPhone.performClick()
                return true
            }
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onDestroy() {
        isDestroyedFlag.set(true)
        mainHandler.removeCallbacks(reconnectRunnable)
        stopAllStreaming()
        sendExecutor.shutdownNow()
        super.onDestroy()
    }

    private fun ensureCameraAndDiscovery() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            startStreamingPipeline()
        } else {
            cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    private fun startStreamingPipeline() {
        cameraStreamer.start()
        if (!wsClient.isConnected()) {
            startDynamicDiscovery()
        }
    }

    private fun stopAllStreaming() {
        mainHandler.removeCallbacks(reconnectRunnable)
        phoneFinder.stopDiscovery()
        cameraStreamer.stop()
        wsClient.disconnect("stopped")
    }

    private fun startDynamicDiscovery() {
        if (!isStreamingEnabled.get() || isDestroyedFlag.get()) return
        val cachedHost = getSharedPreferences("imno_glasses_prefs", Context.MODE_PRIVATE)
            .getString("last_phone_host", null)

        tvConnStatus.text = "Finding IMNO Phone Receiver automatically…"
        phoneFinder.startDiscovery(cachedHost, object : PhoneReceiverFinder.Callback {
            override fun onStatusUpdate(message: String) {
                runOnUiThread { tvConnStatus.text = message }
            }

            override fun onReceiverFound(receiver: PhoneReceiverFinder.DiscoveredPhone) {
                getSharedPreferences("imno_glasses_prefs", Context.MODE_PRIVATE)
                    .edit()
                    .putString("last_phone_host", receiver.host)
                    .apply()
                runOnUiThread {
                    tvConnStatus.text = "Found phone via ${receiver.method}: ${receiver.host} — connecting…"
                }
                wsClient.connectAsync(receiver.wsUrl)
            }

            override fun onDiscoveryFailed(reason: String) {
                runOnUiThread {
                    tvConnStatus.text = "$reason (retrying…)"
                    if (!isDestroyedFlag.get() && isStreamingEnabled.get()) {
                        mainHandler.removeCallbacks(reconnectRunnable)
                        mainHandler.postDelayed(reconnectRunnable, 2_000L)
                    }
                }
            }
        })
    }

    private fun scheduleFrameSend() {
        if (!sendDrainScheduled.compareAndSet(false, true)) return
        runCatching {
            sendExecutor.execute {
                try {
                    val frame = pendingJpeg.getAndSet(null) ?: return@execute
                    if (!wsClient.isConnected()) return@execute
                    val seq = wsClient.nextSeq()
                    val ok = wsClient.sendCameraJpegFrame(seq, frame.captureTimeMs, frame.jpeg)
                    if (ok) {
                        lastSentSeq = seq
                        fpsCounter++
                        val now = System.currentTimeMillis()
                        if (now - lastFpsTickMs >= 1000L) {
                            currentFps = fpsCounter
                            fpsCounter = 0
                            lastFpsTickMs = now
                            runOnUiThread {
                                tvStreamStats.text = String.format(
                                    Locale.US,
                                    "%d FPS • %s • Seq #%d",
                                    currentFps,
                                    activeAbrTier,
                                    lastSentSeq
                                )
                            }
                        }
                    }
                } finally {
                    sendDrainScheduled.set(false)
                    if (pendingJpeg.get() != null && isStreamingEnabled.get()) {
                        scheduleFrameSend()
                    }
                }
            }
        }.onFailure {
            sendDrainScheduled.set(false)
        }
    }

    private fun handleIncomingHudJson(rawText: String) {
        GlassesWebSocketClient.parseStreamControlDirective(rawText)?.let { ctrl ->
            cameraStreamer.updateStreamProfile(ctrl.jpegQuality, ctrl.minIntervalMs)
            activeAbrTier = "${ctrl.tier}(Q${ctrl.jpegQuality})"
            runOnUiThread {
                tvStreamStats.text = String.format(
                    Locale.US,
                    "%d FPS • %s • Seq #%d",
                    currentFps,
                    activeAbrTier,
                    lastSentSeq
                )
            }
            return
        }
        runCatching {
            val obj = JSONObject(rawText)
            when (obj.optString("type")) {
                "msg" -> {
                    val text = obj.optString("text", "")
                    if (text.isNotBlank()) {
                        runOnUiThread { tvHudDirection.text = text }
                    }
                }
                "dist" -> {
                    val meters = obj.optDouble("m", -1.0)
                    if (meters >= 0.0) {
                        runOnUiThread {
                            tvHudDistance.text = String.format(Locale.US, "Dest ~%.1f m", meters)
                        }
                    }
                }
            }
        }
    }
}
