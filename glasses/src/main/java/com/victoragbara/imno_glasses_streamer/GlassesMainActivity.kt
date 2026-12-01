package com.victoragbara.imno_glasses_streamer

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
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
    private lateinit var btnGlassesMesh: Button

    private lateinit var phoneFinder: PhoneReceiverFinder
    private lateinit var wsClient: GlassesWebSocketClient
    private lateinit var cameraStreamer: CameraFrameStreamer
    private lateinit var imuTracker: GlassesImuTracker
    private lateinit var meshManager: GlassesMeshManager
    private lateinit var bluetoothBridge: BluetoothWsBridgeClient
    private lateinit var wifiDirectClient: WifiDirectMeshClient
    private lateinit var publicRelayBridge: PublicRelayWsBridgeClient
    @Volatile private var activeConnectionMethod: String = ""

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
        if (!isDestroyedFlag.get() && isStreamingEnabled.get() && !wsClient.isConnectingOrConnected()) {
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

    private val meshPermissionsLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { _ ->
            if (isStreamingEnabled.get() && !wsClient.isConnectingOrConnected()) {
                startDynamicDiscovery()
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
        btnGlassesMesh = findViewById(R.id.btnGlassesMesh)

        phoneFinder = PhoneReceiverFinder(this)
        wifiDirectClient = WifiDirectMeshClient(this)
        wifiDirectClient.applyIntentOverrides(intent)
        bluetoothBridge = BluetoothWsBridgeClient(this)
        bluetoothBridge.start()
        publicRelayBridge = PublicRelayWsBridgeClient(this)
        publicRelayBridge.setListener(object : PublicRelayWsBridgeClient.Listener {
            override fun onRelayStatusChanged(status: PublicRelayWsBridgeClient.RelayStatus) {
                runOnUiThread {
                    if (::meshManager.isInitialized) {
                        updateMeshButtonBadge(meshManager.latestStatus())
                    }
                    if (status.peerOnline &&
                        isStreamingEnabled.get() &&
                        ::wsClient.isInitialized &&
                        !wsClient.isConnectingOrConnected()
                    ) {
                        startDynamicDiscovery()
                    }
                }
            }
        })
        publicRelayBridge.start()
        requestMeshPermissionsIfNeeded()
        meshManager = GlassesMeshManager(this)
        meshManager.applyIntentOverrides(intent)
        meshManager.setListener(object : GlassesMeshManager.Listener {
            override fun onMeshStatusChanged(status: GlassesMeshManager.MeshStatus) {
                runOnUiThread {
                    updateMeshButtonBadge(status)
                    if (status.isOnline && isStreamingEnabled.get() && !wsClient.isConnectingOrConnected()) {
                        startDynamicDiscovery()
                    }
                }
            }
        })
        meshManager.syncWithConfig()
        updateMeshButtonBadge(meshManager.latestStatus())
        wsClient = GlassesWebSocketClient(object : GlassesWebSocketClient.Listener {
            override fun onConnected(wsUrl: String) {
                runOnUiThread {
                    activeWsUrl = wsUrl
                    tvConnStatus.text = when (activeConnectionMethod) {
                        "PublicRelay" -> {
                            val label = publicRelayBridge.latestStatus().brokerLabel.ifBlank { "WSS" }
                            "Connected via ☁️ Zero-Login Relay ($label)"
                        }
                        "WiFiDirect" -> "Connected via 📡 Wi-Fi Direct Mesh (${WifiDirectMeshClient.MESH_SSID})"
                        "Bluetooth" -> {
                            val peer = bluetoothBridge.connectedPhoneName().ifBlank { "Phone" }
                            "Connected via 🔵 Bluetooth ($peer)"
                        }
                        "MeshVPN" -> {
                            val peer = meshManager.latestStatus().resolvedPeer.ifBlank { "tailnet" }
                            "Connected via 🌐 Cloud Mesh ($peer)"
                        }
                        else -> "Connected: $wsUrl"
                    }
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

        imuTracker = GlassesImuTracker(this) { yawDeg, tsMs ->
            if (!isStreamingEnabled.get() || !wsClient.isConnected()) return@GlassesImuTracker
            val payload = String.format(Locale.US, """{"type":"imu","yawDeg":%.2f,"ts":%d}""", yawDeg, tsMs)
            runCatching {
                sendExecutor.execute {
                    wsClient.sendTextMessage(payload)
                }
            }
        }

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

        btnGlassesMesh.setOnClickListener {
            showGlassesMeshDialog()
        }

        ensureCameraAndDiscovery()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        val p2pChanged = wifiDirectClient.applyIntentOverrides(intent)
        val meshChanged = meshManager.applyIntentOverrides(intent)
        if (meshChanged) {
            meshManager.syncWithConfig()
        }
        if (p2pChanged || meshChanged) {
            updateMeshButtonBadge(meshManager.latestStatus())
            wsClient.disconnect("mesh_reconfigured")
            startDynamicDiscovery()
        }
    }

    override fun onResume() {
        super.onResume()
        if (isStreamingEnabled.get() && !wsClient.isConnectingOrConnected()) {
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
        if (isFinishing) {
            wifiDirectClient.releaseMeshNetwork()
            bluetoothBridge.stop()
            publicRelayBridge.stop()
            meshManager.stop()
        }
        sendExecutor.shutdownNow()
        super.onDestroy()
    }

    private fun requestMeshPermissionsIfNeeded() {
        val needed = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && !bluetoothBridge.hasBluetoothPermission()) {
            needed.add(Manifest.permission.BLUETOOTH_CONNECT)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.NEARBY_WIFI_DEVICES) != PackageManager.PERMISSION_GRANTED) {
                needed.add(Manifest.permission.NEARBY_WIFI_DEVICES)
            }
        } else {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
                needed.add(Manifest.permission.ACCESS_FINE_LOCATION)
            }
        }
        if (needed.isNotEmpty()) {
            runCatching { meshPermissionsLauncher.launch(needed.toTypedArray()) }
        }
    }

    private fun updateMeshButtonBadge(status: GlassesMeshManager.MeshStatus) {
        val relay = if (::publicRelayBridge.isInitialized) publicRelayBridge.latestStatus() else null
        btnGlassesMesh.text = when {
            status.enabled -> status.shortBadge()
            relay?.peerOnline == true -> "☁️ Relay:ON"
            relay?.brokerConnected == true -> "☁️ Relay"
            wifiDirectClient.isEnabled() -> "📡 Mesh:ON"
            else -> "🌐 Mesh"
        }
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
        imuTracker.start()
        if (!wsClient.isConnectingOrConnected()) {
            startDynamicDiscovery()
        }
    }

    private fun stopAllStreaming() {
        mainHandler.removeCallbacks(reconnectRunnable)
        phoneFinder.stopDiscovery()
        cameraStreamer.stop()
        imuTracker.stop()
        wsClient.disconnect("stopped")
    }

    private fun startDynamicDiscovery() {
        if (!isStreamingEnabled.get() || isDestroyedFlag.get()) return
        val prefs = getSharedPreferences("imno_glasses_prefs", Context.MODE_PRIVATE)
        val cachedHost = prefs.getString("last_phone_host", null)
        val cachedPort = prefs.getInt("last_phone_port", -1).takeIf { it > 0 }

        tvConnStatus.text = "Finding IMNO Phone Receiver automatically…"
        phoneFinder.startDiscovery(
            cachedHost = cachedHost,
            cachedPort = cachedPort,
            meshProxyPortProvider = { meshManager.activeLocalProxyPort() },
            bluetoothProxyPortProvider = { bluetoothBridge.activeProxyPort() },
            wifiDirectJoiner = { ports, isCancelled, onStatus ->
                wifiDirectClient.tryConnectToPhoneMesh(ports, isCancelled, onStatus)
            },
            publicRelayProxyPortProvider = { publicRelayBridge.activeProxyPort() },
            publicRelayPeerOnlineProvider = { publicRelayBridge.isPeerReceiverOnline() },
            callback = object : PhoneReceiverFinder.Callback {
                override fun onStatusUpdate(message: String) {
                    runOnUiThread { tvConnStatus.text = message }
                }

                override fun onReceiverFound(receiver: PhoneReceiverFinder.DiscoveredPhone) {
                    activeConnectionMethod = receiver.method
                    if (receiver.method != "MeshVPN" &&
                        receiver.method != "PublicRelay" &&
                        receiver.method != "Bluetooth" &&
                        receiver.method != "WiFiDirect" &&
                        receiver.host != "127.0.0.1"
                    ) {
                        getSharedPreferences("imno_glasses_prefs", Context.MODE_PRIVATE)
                            .edit()
                            .putString("last_phone_host", receiver.host)
                            .putInt("last_phone_port", receiver.port)
                            .apply()
                    }
                    runOnUiThread {
                        val endpointLabel = when (receiver.method) {
                            "PublicRelay" -> {
                                val label = publicRelayBridge.latestStatus().brokerLabel.ifBlank { "WSS" }
                                "☁️ Zero-Login Relay ($label)"
                            }
                            "WiFiDirect" -> "📡 Wi-Fi Direct (${WifiDirectMeshClient.MESH_SSID})"
                            "MeshVPN" -> {
                                val peer = meshManager.latestStatus().resolvedPeer.ifBlank { "tailnet" }
                                "🌐 Cloud Mesh ($peer)"
                            }
                            "Bluetooth" -> {
                                val peer = bluetoothBridge.connectedPhoneName().ifBlank { "paired phone" }
                                "🔵 Bluetooth ($peer)"
                            }
                            else -> "${receiver.host}:${receiver.port}"
                        }
                        tvConnStatus.text = "Found phone via ${receiver.method}: $endpointLabel — connecting…"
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
            }
        )
    }

    private fun showGlassesMeshDialog() {
        val cfg = meshManager.loadConfig()
        val st = meshManager.latestStatus()
        val p2pEnabled = wifiDirectClient.isEnabled()

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(40, 24, 40, 12)
        }
        container.addView(TextView(this).apply {
            textSize = 12f
            text = buildString {
                appendLine("📡 Zero-Config Wi-Fi Direct Mesh: ${if (p2pEnabled) "ON (${WifiDirectMeshClient.MESH_SSID})" else "OFF"}")
                appendLine("   Works automatically on public Wi-Fi (attwifi / PAL3.0 / eduroam) with NO auth key & NO account.")
                if (st.enabled) {
                    append("🌐 Cloud Relay: ${st.backendState} • IP: ${st.tailscaleIp.ifBlank { "—" }} • Mode: ${st.transportMode.ifBlank { "idle" }}")
                }
            }.trim()
        })

        val cbWifiDirect = CheckBox(this).apply {
            text = "Enable Zero-Config Wi-Fi Direct Mesh (Recommended — No Key)"
            isChecked = p2pEnabled
        }
        val cbCloudRelay = CheckBox(this).apply {
            text = "Enable Optional Tailscale Cloud Relay (Browser Sign-In)"
            isChecked = cfg.enabled
        }

        // Hidden by default so auth keys & custom control URLs are never required
        val advancedContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(16, 8, 0, 0)
        }
        val etPeer = EditText(this).apply {
            hint = "Phone Node Name (default: imno-phone)"
            setText(cfg.peerName)
            setSingleLine(true)
        }
        val etAuthKey = EditText(this).apply {
            hint = "Optional Pre-Auth Key (leave blank for Browser Sign-In)"
            setText(cfg.authKey)
            setSingleLine(true)
        }
        val etControl = EditText(this).apply {
            hint = "Optional Custom Control Server (leave blank for default)"
            setText(cfg.controlUrl)
            setSingleLine(true)
        }
        advancedContainer.addView(etPeer)
        advancedContainer.addView(etAuthKey)
        advancedContainer.addView(etControl)

        val cbShowAdvanced = CheckBox(this).apply {
            text = "Advanced: Custom Auth Key / Control URL (Optional)"
            isChecked = false
            setOnCheckedChangeListener { _, checked ->
                advancedContainer.visibility = if (checked) View.VISIBLE else View.GONE
            }
        }

        container.addView(cbWifiDirect)
        container.addView(cbCloudRelay)
        container.addView(cbShowAdvanced)
        container.addView(advancedContainer)

        val builder = AlertDialog.Builder(this)
            .setTitle("📡 Public Wi-Fi Mesh (Zero-Config)")
            .setView(ScrollView(this).apply { addView(container) })
            .setPositiveButton("Save & Connect") { _, _ ->
                wifiDirectClient.setEnabled(cbWifiDirect.isChecked)
                meshManager.saveConfig(
                    GlassesMeshManager.MeshConfig(
                        enabled = cbCloudRelay.isChecked,
                        authKey = etAuthKey.text.toString(),
                        controlUrl = etControl.text.toString(),
                        nodeName = cfg.nodeName,
                        peerName = etPeer.text.toString()
                    )
                )
                meshManager.syncWithConfig()
                updateMeshButtonBadge(meshManager.latestStatus())
                wsClient.disconnect("mesh_updated")
                startDynamicDiscovery()
            }
            .setNegativeButton("Cancel", null)

        if (st.authUrl.isNotBlank()) {
            builder.setNeutralButton("Sign in via Browser") { _, _ ->
                runCatching {
                    startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(st.authUrl)))
                }
            }
        } else if (cfg.enabled) {
            builder.setNeutralButton("Reset Cloud Node") { _, _ ->
                meshManager.resetSavedNodeState()
                meshManager.syncWithConfig()
            }
        }
        builder.show()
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
