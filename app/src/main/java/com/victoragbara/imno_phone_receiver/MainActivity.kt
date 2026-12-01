package com.victoragbara.imno_phone_receiver

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.WindowManager
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.OptIn
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.rtsp.RtspMediaSource
import androidx.media3.ui.PlayerView
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import java.nio.charset.StandardCharsets
import java.util.Collections
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs

@OptIn(UnstableApi::class)
class MainActivity : AppCompatActivity() {

    private lateinit var playerView: PlayerView
    private lateinit var cameraTextureView: TextureView
    private lateinit var navigationHudView: NavigationHudView
    private lateinit var tvStatus: TextView
    private lateinit var progressBar: ProgressBar
    private lateinit var etRtspUrl: EditText
    private lateinit var btnConnect: Button
    private lateinit var btnScan: Button
    private lateinit var overlayContainer: View
    private lateinit var rtspControlsRow: View
    private lateinit var btnToggleOverlay: Button
    private lateinit var btnShowOverlay: Button

    // Video Source selection buttons
    private lateinit var btnSourceGlassesWs: Button
    private lateinit var btnSourceRtsp: Button
    private lateinit var btnSourceCamera: Button
    private lateinit var btnSourceDemo: Button
    private lateinit var glassesWsControlsRow: View
    private lateinit var tvGlassesWsUrl: TextView
    private lateinit var etGlassesTarget: EditText
    private lateinit var btnFindGlasses: Button
    private lateinit var btnConnectGlasses: Button
    private lateinit var btnCopyGlassesUrl: Button
    private lateinit var btnMeshVpn: Button

    // Embedded WebSocket Ingest Server & Dynamic Network Discovery for Smart Glasses
    private var glassesWsServer: GlassesWebSocketServer? = null
    private var meshVpnManager: MeshVpnManager? = null
    private var bluetoothBridgeServer: BluetoothWsBridgeServer? = null
    private var wifiDirectMeshServer: WifiDirectMeshServer? = null
    private var publicRelayServer: PublicRelayWsBridgeServer? = null
    private var nearbyPermRequestedThisSession: Boolean = false
    private lateinit var networkDiscovery: GlassesNetworkDiscovery
    private val abrController = AdaptiveBitrateController()
    @Volatile private var lastThumbWaypointId: String? = null
    @Volatile private var lastDetectedPeerIp: String? = null
    private var autoDiscoveryPending: Boolean = true
    private val latestGlassesBitmap = AtomicReference<Bitmap?>()
    private var latestGlassesSeq: Int = 0
    private var latestGlassesTimestampNs: Long = 0L
    private var glassesFpsCounter: Int = 0
    private var glassesFpsLastTimeMs: Long = 0L
    private var glassesCurrentFps: Int = 0

    // Part B UI Controls
    private lateinit var btnModeStream: Button
    private lateinit var btnModeRecord: Button
    private lateinit var btnModeNavigate: Button
    private lateinit var aiRuntimeControlsRow: View
    private lateinit var btnAiStart: Button
    private lateinit var btnAiPause: Button
    private lateinit var btnAiStop: Button
    private lateinit var btnAiSettings: Button
    private lateinit var btnAiEval: Button
    private lateinit var recordControlsContainer: View
    private lateinit var btnDirLeft: Button
    private lateinit var btnDirStraight: Button
    private lateinit var btnDirRight: Button
    private lateinit var btnDirStairs: Button
    private lateinit var btnDirDest: Button
    private lateinit var btnCaptureWaypoint: Button
    private lateinit var btnNewRoute: Button
    private lateinit var btnSelectRoute: Button

    private var player: ExoPlayer? = null
    private var activeRtspUrl: String? = null
    private var scanExecutor: ExecutorService? = null
    private val aiExecutor: ExecutorService = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val isScanning = AtomicBoolean(false)
    private val scanGeneration = AtomicInteger(0)
    private var permissionPendingAction: (() -> Unit)? = null

    // Camera2 state for device / glasses camera feed
    private var cameraDevice: CameraDevice? = null
    private var cameraCaptureSession: CameraCaptureSession? = null
    private var isCameraActive: Boolean = false

    // Part B: Indoor Visual Navigation components & state
    private lateinit var routeRepository: RouteRepository
    private lateinit var evaluator: NavigationEvaluator
    private val localizer = VisualPlaceLocalizer()

    private var navConfig = NavigationConfig()
    private var appMode: NavigationAppMode = NavigationAppMode.STREAM_ONLY
    private var runtimeState: AiRuntimeState = AiRuntimeState.STOPPED
    private var videoSourceMode: VideoSourceMode = VideoSourceMode.RTSP_STREAM
    private var activeRoute: NavigationRoute? = null
    private var selectedRecordDirection: NavigationDirection = NavigationDirection.FORWARD
    private var manualDirectionOverrideRemaining: Int = 0
    private var hasRecordedInCurrentSession: Boolean = false
    private val isProcessingFrame = AtomicBoolean(false)
    private var lastAutoCaptureTimeMs: Long = 0L

    // Demo corridor feed step counter
    private var demoStepCounter: Int = 0

    // Streaming telemetry for Part C co-evaluation
    private var streamStallCount: Int = 0
    private var lastFrameTickTimeMs: Long = 0L
    private var smoothedStreamJitterMs: Double = 0.0

    // Part C Field Trial Telemetry Bar & Raw Trace Logger
    private lateinit var tvPartCTrialStatus: TextView
    private lateinit var btnTrialToggleRun: Button
    private lateinit var btnTrialSetup: Button
    private lateinit var partCLogger: PartCTraceLogger
    @Volatile private var lastGlassesFrameArrivalNs: Long = 0L
    @Volatile private var latestGlassesYawDeg: Float? = null
    @Volatile private var latestGlassesYawTimeMs: Long = 0L

    private fun currentFreshGlassesYawDeg(): Float? {
        if (videoSourceMode != VideoSourceMode.GLASSES_WEBSOCKET) return null
        val yaw = latestGlassesYawDeg ?: return null
        val ageMs = System.currentTimeMillis() - latestGlassesYawTimeMs
        return if (ageMs in 0L..2_500L) yaw else null
    }

    private val trialTickerRunnable = object : Runnable {
        override fun run() {
            updatePartCTrialUi()
            if (::partCLogger.isInitialized && partCLogger.isRunActive()) {
                mainHandler.postDelayed(this, 1_000L)
            }
        }
    }

    // Common RTSP ports used by smart-glass & Android RTSP streaming apps
    private val rtspPorts = intArrayOf(8554, 554, 1935, 54673, 8555, 7070, 8080, 5000)
    private val streamPaths = listOf("/live", "/stream", "/stream1", "/video", "/h264", "/live.sdp", "/cam", "/")

    private data class RtspResponse(val statusCode: Int, val contentType: String?, val hasSdpBody: Boolean)
    private data class ProbeResult(
        val url: String,
        val streamConfirmed: Boolean,
        val authenticationRequired: Boolean = false
    )

    private val aiLoopRunnable = object : Runnable {
        override fun run() {
            if (runtimeState != AiRuntimeState.RUNNING) return
            processCurrentVideoFrameAsync()
            mainHandler.postDelayed(this, navConfig.inferenceIntervalMs)
        }
    }

    private val localNetworkPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            val action = permissionPendingAction
            permissionPendingAction = null
            if (granted) {
                action?.invoke()
            } else {
                setStatus("Local network permission is required to find or connect to the glasses.")
                progressBar.isVisible = false
            }
        }

    private val cameraPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) {
                startLocalCamera()
            } else {
                setStatus("Camera permission denied. Allow Camera in Settings or use '📡 RTSP'.")
            }
        }

    private val nearbyMeshPermissionsLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { _ ->
            if (bluetoothBridgeServer?.hasBluetoothPermission() == true) {
                bluetoothBridgeServer?.start(activeWsPort())
            }
            if (wifiDirectMeshServer?.hasRequiredPermission() == true) {
                wifiDirectMeshServer?.start()
            }
            updateGlassesUrlDisplay(networkDiscovery.snapshotNow())
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        routeRepository = RouteRepository(this)
        evaluator = NavigationEvaluator(this)
        partCLogger = PartCTraceLogger(this)
        loadPartCPrefs()

        bindViews()
        initializeDefaultRoute()
        initNetworkDiscovery()
        initGlassesWebSocketServer()
        initMeshVpnManager(intent)
        initZeroConfigMeshTransports(intent)
        setupClickListeners()

        // Start in live Glasses WebSocket ingest mode (listening on ws://<ip>:8080/ingest)
        switchVideoSource(VideoSourceMode.GLASSES_WEBSOCKET)
        updateUiForModeAndState()
        updatePartCTrialUi()
    }

    private fun bindViews() {
        playerView = findViewById(R.id.playerView)
        cameraTextureView = findViewById(R.id.cameraTextureView)
        navigationHudView = findViewById(R.id.navigationHudView)
        tvStatus = findViewById(R.id.tvStatus)
        tvPartCTrialStatus = findViewById(R.id.tvPartCTrialStatus)
        btnTrialToggleRun = findViewById(R.id.btnTrialToggleRun)
        btnTrialSetup = findViewById(R.id.btnTrialSetup)
        progressBar = findViewById(R.id.progressBar)
        etRtspUrl = findViewById(R.id.etRtspUrl)
        btnConnect = findViewById(R.id.btnConnect)
        btnScan = findViewById(R.id.btnScan)
        overlayContainer = findViewById(R.id.overlayContainer)
        rtspControlsRow = findViewById(R.id.rtspControlsRow)
        btnToggleOverlay = findViewById(R.id.btnToggleOverlay)
        btnShowOverlay = findViewById(R.id.btnShowOverlay)

        btnSourceGlassesWs = findViewById(R.id.btnSourceGlassesWs)
        btnSourceRtsp = findViewById(R.id.btnSourceRtsp)
        btnSourceCamera = findViewById(R.id.btnSourceCamera)
        btnSourceDemo = findViewById(R.id.btnSourceDemo)
        glassesWsControlsRow = findViewById(R.id.glassesWsControlsRow)
        tvGlassesWsUrl = findViewById(R.id.tvGlassesWsUrl)
        etGlassesTarget = findViewById(R.id.etGlassesTarget)
        btnFindGlasses = findViewById(R.id.btnFindGlasses)
        btnConnectGlasses = findViewById(R.id.btnConnectGlasses)
        btnCopyGlassesUrl = findViewById(R.id.btnCopyGlassesUrl)
        btnMeshVpn = findViewById(R.id.btnMeshVpn)

        btnModeStream = findViewById(R.id.btnModeStream)
        btnModeRecord = findViewById(R.id.btnModeRecord)
        btnModeNavigate = findViewById(R.id.btnModeNavigate)

        aiRuntimeControlsRow = findViewById(R.id.aiRuntimeControlsRow)
        btnAiStart = findViewById(R.id.btnAiStart)
        btnAiPause = findViewById(R.id.btnAiPause)
        btnAiStop = findViewById(R.id.btnAiStop)
        btnAiSettings = findViewById(R.id.btnAiSettings)
        btnAiEval = findViewById(R.id.btnAiEval)

        recordControlsContainer = findViewById(R.id.recordControlsContainer)
        btnDirLeft = findViewById(R.id.btnDirLeft)
        btnDirStraight = findViewById(R.id.btnDirStraight)
        btnDirRight = findViewById(R.id.btnDirRight)
        btnDirStairs = findViewById(R.id.btnDirStairs)
        btnDirDest = findViewById(R.id.btnDirDest)
        btnCaptureWaypoint = findViewById(R.id.btnCaptureWaypoint)
        btnNewRoute = findViewById(R.id.btnNewRoute)
        btnSelectRoute = findViewById(R.id.btnSelectRoute)
    }

    private fun initializeDefaultRoute() {
        val saved = routeRepository.listSavedRoutes()
        // Prefer user-recorded live routes over the synthetic demo route if any exist
        val customRoute = saved.firstOrNull { it.id != RouteRepository.DEMO_ROUTE_ID && it.waypoints.isNotEmpty() }
        activeRoute = customRoute ?: saved.firstOrNull() ?: routeRepository.ensureDemoRouteExists(navConfig.embeddingMode)
        navigationHudView.activeRoute = activeRoute
        activeRoute?.waypoints?.firstOrNull()?.imagePath?.let { path ->
            navigationHudView.matchedReferenceBitmap = routeRepository.loadWaypointThumbnail(path)
        }
    }

    private fun setupClickListeners() {
        btnConnect.setOnClickListener {
            val url = RtspAddress.normalize(etRtspUrl.text.toString())
            if (url == null) {
                Toast.makeText(
                    this,
                    "Enter a valid RTSP address, e.g. rtsp://192.168.1.50:8554/live",
                    Toast.LENGTH_LONG
                ).show()
                return@setOnClickListener
            }
            if (videoSourceMode != VideoSourceMode.RTSP_STREAM) {
                switchVideoSource(VideoSourceMode.RTSP_STREAM)
            }
            withLocalNetworkPermission { startStream(url) }
        }

        btnScan.setOnClickListener {
            if (videoSourceMode != VideoSourceMode.RTSP_STREAM) {
                switchVideoSource(VideoSourceMode.RTSP_STREAM)
            }
            withLocalNetworkPermission { discoverRtspStream() }
        }

        btnToggleOverlay.setOnClickListener {
            overlayContainer.isVisible = false
            btnShowOverlay.isVisible = true
        }
        btnShowOverlay.setOnClickListener {
            overlayContainer.isVisible = true
            btnShowOverlay.isVisible = false
        }

        // Video Source Switching
        btnSourceGlassesWs.setOnClickListener {
            switchVideoSource(VideoSourceMode.GLASSES_WEBSOCKET)
            withLocalNetworkPermission { discoverGlassesOnNetwork() }
        }
        btnSourceRtsp.setOnClickListener { switchVideoSource(VideoSourceMode.RTSP_STREAM) }
        btnSourceCamera.setOnClickListener { switchVideoSource(VideoSourceMode.LOCAL_CAMERA) }
        btnSourceDemo.setOnClickListener { switchVideoSource(VideoSourceMode.DEMO_FEED) }

        btnFindGlasses.setOnClickListener {
            if (videoSourceMode != VideoSourceMode.GLASSES_WEBSOCKET) {
                switchVideoSource(VideoSourceMode.GLASSES_WEBSOCKET)
            }
            withLocalNetworkPermission { discoverGlassesOnNetwork(forceSlotRefresh = true) }
        }

        btnConnectGlasses.setOnClickListener {
            if (videoSourceMode != VideoSourceMode.GLASSES_WEBSOCKET) {
                switchVideoSource(VideoSourceMode.GLASSES_WEBSOCKET)
            }
            withLocalNetworkPermission { connectFromGlassesTargetSlot() }
        }

        btnCopyGlassesUrl.setOnClickListener {
            val rawUrl = tvGlassesWsUrl.text.toString().substringBefore(' ').trim()
            if (!rawUrl.startsWith("ws://", ignoreCase = true)) {
                Toast.makeText(this, "Turn on Hotspot or Wi-Fi first to get a stream URL.", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText("Glasses Ingest URL", rawUrl))
            Toast.makeText(this, "Copied $rawUrl to clipboard", Toast.LENGTH_SHORT).show()
        }

        btnMeshVpn.setOnClickListener {
            showMeshVpnDialog()
        }

        // Mode Switching
        btnModeStream.setOnClickListener {
            if (videoSourceMode == VideoSourceMode.DEMO_FEED) {
                switchVideoSource(VideoSourceMode.GLASSES_WEBSOCKET)
            }
            switchAppMode(NavigationAppMode.STREAM_ONLY)
        }
        btnModeRecord.setOnClickListener {
            // If user was on Demo Feed and taps Rec Route, automatically switch to live feed (Glasses, RTSP, or Camera)
            if (videoSourceMode == VideoSourceMode.DEMO_FEED) {
                if (glassesWsServer?.connectedClientAddress?.get() != null || latestGlassesBitmap.get() != null) {
                    switchVideoSource(VideoSourceMode.GLASSES_WEBSOCKET)
                } else if (player != null) {
                    switchVideoSource(VideoSourceMode.RTSP_STREAM)
                } else {
                    switchVideoSource(VideoSourceMode.LOCAL_CAMERA)
                }
            }
            ensureLiveRouteForRecording()
            switchAppMode(NavigationAppMode.RECORD_ROUTE)
        }
        btnModeNavigate.setOnClickListener {
            switchAppMode(NavigationAppMode.NAVIGATE_ROUTE)
        }

        // Part B Runtime Controls: Start, Pause, Stop
        btnAiStart.setOnClickListener { startAiRuntime() }
        btnAiPause.setOnClickListener { pauseAiRuntime() }
        btnAiStop.setOnClickListener { stopAiRuntime() }

        // Settings & Evaluation
        btnAiSettings.setOnClickListener { showNavigationSettingsDialog() }
        btnAiEval.setOnClickListener { runAndShowEvaluationDialog() }
        btnTrialToggleRun.setOnClickListener {
            if (partCLogger.isRunActive()) {
                stopPartCRun("user_stopped")
            } else {
                startManualPartCRun()
            }
        }
        btnTrialSetup.setOnClickListener { showPartCTrialDialog() }

        // Route Recording Direction Tagging
        btnDirLeft.setOnClickListener { selectRecordingDirection(NavigationDirection.LEFT) }
        btnDirStraight.setOnClickListener { selectRecordingDirection(NavigationDirection.FORWARD) }
        btnDirRight.setOnClickListener { selectRecordingDirection(NavigationDirection.RIGHT) }
        btnDirStairs.setOnClickListener { selectRecordingDirection(NavigationDirection.STAIRS_UP) }
        btnDirDest.setOnClickListener { selectRecordingDirection(NavigationDirection.DESTINATION) }

        btnCaptureWaypoint.setOnClickListener { captureWaypointManually() }
        btnNewRoute.setOnClickListener { promptCreateNewRoute() }
        btnSelectRoute.setOnClickListener { showRouteSelectionDialog() }
    }

    /**
     * When starting route recording on a live stream, automatically creates a clean user route
     * if the currently selected route is the synthetic Demo Route or a completed route from a
     * previous session (preserving the previous route in storage).
     */
    private fun ensureLiveRouteForRecording() {
        val current = activeRoute
        if (videoSourceMode != VideoSourceMode.DEMO_FEED &&
            (current == null ||
                current.id == RouteRepository.DEMO_ROUTE_ID ||
                (!hasRecordedInCurrentSession && current.waypoints.isNotEmpty()))
        ) {
            val routeNum = routeRepository.listSavedRoutes()
                .count { it.id != RouteRepository.DEMO_ROUTE_ID } + 1
            val liveRoute = NavigationRoute(
                id = "live_route_${System.currentTimeMillis()}",
                name = "Live Glasses Route $routeNum",
                createdAtMs = System.currentTimeMillis(),
                embeddingMode = navConfig.embeddingMode,
                waypoints = mutableListOf()
            )
            routeRepository.saveRoute(liveRoute)
            activeRoute = liveRoute
            localizer.reset()
            hasRecordedInCurrentSession = true
            selectedRecordDirection = NavigationDirection.FORWARD
            manualDirectionOverrideRemaining = 0
            navigationHudView.activeRoute = liveRoute
            navigationHudView.recordingSelectedDirection = NavigationDirection.FORWARD
            navigationHudView.matchedReferenceBitmap = null
        } else {
            hasRecordedInCurrentSession = true
        }
    }

    private fun switchVideoSource(newSource: VideoSourceMode) {
        videoSourceMode = newSource
        when (newSource) {
            VideoSourceMode.GLASSES_WEBSOCKET -> {
                stopDiscovery()
                stopLocalCamera()
                releasePlayer()
                cameraTextureView.isVisible = false
                playerView.isVisible = false
                rtspControlsRow.isVisible = false
                glassesWsControlsRow.isVisible = true

                ensureGlassesWebSocketServerRunning()
                latestGlassesBitmap.get()?.let { cached ->
                    if (!cached.isRecycled) {
                        navigationHudView.simulatedFeedBitmap = cached
                        navigationHudView.postInvalidate()
                    }
                }
                val snapshot = networkDiscovery.snapshotNow()
                clearStaleGlassesTargetIfNeeded(snapshot)
                updateGlassesUrlDisplay(snapshot)
                networkDiscovery.updateWsPort(activeWsPort())
                networkDiscovery.refreshAndBroadcast(lastDetectedPeerIp)

                val activeClient = glassesWsServer?.connectedClientAddress?.get()
                val wsUrl = formatIngestUrl(snapshot)
                if (activeClient != null) {
                    updateGlassesTargetSlot(activeClient)
                    setStatus("Source: 👓 Glasses Active ($activeClient). Tap 'Rec Route' or 'Navigate'.")
                } else if (wsUrl != null) {
                    setStatus("Source: 👓 Glasses Stream ($wsUrl) — Tap 'Find' or START on glasses.")
                } else {
                    setStatus("Source: 👓 Glasses Stream. Turn on Hotspot or Wi-Fi, then tap '👓 Glasses'.")
                }
            }
            VideoSourceMode.RTSP_STREAM -> {
                stopLocalCamera()
                navigationHudView.simulatedFeedBitmap = null
                cameraTextureView.isVisible = false
                playerView.isVisible = true
                rtspControlsRow.isVisible = true
                glassesWsControlsRow.isVisible = false
                if (player == null && !activeRtspUrl.isNullOrBlank()) {
                    startStream(activeRtspUrl!!)
                } else if (player == null) {
                    setStatus("Source: 📡 RTSP. Tap 'Scan' to find glasses or enter RTSP URL & tap 'Connect'.")
                }
            }
            VideoSourceMode.LOCAL_CAMERA -> {
                stopDiscovery()
                releasePlayer()
                navigationHudView.simulatedFeedBitmap = null
                rtspControlsRow.isVisible = false
                glassesWsControlsRow.isVisible = false
                playerView.isVisible = false
                cameraTextureView.isVisible = true
                startLocalCamera()
            }
            VideoSourceMode.DEMO_FEED -> {
                stopDiscovery()
                stopLocalCamera()
                releasePlayer()
                cameraTextureView.isVisible = false
                playerView.isVisible = false
                rtspControlsRow.isVisible = false
                glassesWsControlsRow.isVisible = false
                if (activeRoute == null || activeRoute?.waypoints.isNullOrEmpty()) {
                    activeRoute = routeRepository.ensureDemoRouteExists(navConfig.embeddingMode)
                    navigationHudView.activeRoute = activeRoute
                }
                renderCurrentDemoFrame()
                setStatus("Source: 🧪 Demo Corridor Feed. Tap '👓 Glasses' or '📷 Camera' for live feed.")
            }
        }
        updateUiForModeAndState()
    }

    private fun startLocalCamera() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
            return
        }

        val cameraManager = getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val cameraId = try {
            val ids = cameraManager.cameraIdList
            ids.firstOrNull { id ->
                val facing = cameraManager.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING)
                facing == CameraCharacteristics.LENS_FACING_BACK || facing == CameraCharacteristics.LENS_FACING_EXTERNAL
            } ?: ids.firstOrNull()
        } catch (_: Exception) {
            null
        }

        if (cameraId == null) {
            setStatus("No hardware camera detected on this device. Use '📡 RTSP' for glasses stream.")
            return
        }

        if (cameraTextureView.isAvailable) {
            openCameraDevice(cameraManager, cameraId)
        } else {
            cameraTextureView.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
                    openCameraDevice(cameraManager, cameraId)
                }
                override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) {}
                override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean = true
                override fun onSurfaceTextureUpdated(surface: SurfaceTexture) {}
            }
        }
    }

    private fun openCameraDevice(cameraManager: CameraManager, cameraId: String) {
        stopLocalCamera()
        try {
            val chars = cameraManager.getCameraCharacteristics(cameraId)
            val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            val sizes = map?.getOutputSizes(SurfaceTexture::class.java)
            val chosenSize = sizes?.firstOrNull { it.width in 320..1280 && it.height in 240..720 }
                ?: sizes?.firstOrNull()

            cameraManager.openCamera(cameraId, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    cameraDevice = camera
                    startCameraPreview(
                        camera = camera,
                        previewW = chosenSize?.width ?: 640,
                        previewH = chosenSize?.height ?: 480
                    )
                }
                override fun onDisconnected(camera: CameraDevice) {
                    camera.close()
                    cameraDevice = null
                    isCameraActive = false
                }
                override fun onError(camera: CameraDevice, error: Int) {
                    camera.close()
                    cameraDevice = null
                    isCameraActive = false
                    runOnUiThread {
                        setStatus("Camera error ($error). Try '📡 RTSP' or '📷 Camera' again.")
                    }
                }
            }, mainHandler)
        } catch (_: SecurityException) {
            setStatus("Camera permission required.")
        } catch (e: Exception) {
            setStatus("Failed to open camera: ${e.message}")
        }
    }

    private fun startCameraPreview(camera: CameraDevice, previewW: Int, previewH: Int) {
        val texture = cameraTextureView.surfaceTexture ?: return
        texture.setDefaultBufferSize(previewW, previewH)
        val surface = Surface(texture)
        try {
            val requestBuilder = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
            requestBuilder.addTarget(surface)

            camera.createCaptureSession(listOf(surface), object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(session: CameraCaptureSession) {
                    cameraCaptureSession = session
                    requestBuilder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                    try {
                        session.setRepeatingRequest(requestBuilder.build(), null, mainHandler)
                        isCameraActive = true
                        runOnUiThread {
                            setStatus("📷 Live Camera Feed Active (${previewW}x${previewH}). Tap 'Rec Route' or 'Navigate'!")
                        }
                    } catch (_: Exception) {}
                }
                override fun onConfigureFailed(session: CameraCaptureSession) {
                    isCameraActive = false
                    runOnUiThread {
                        setStatus("Camera preview configuration failed.")
                    }
                }
            }, mainHandler)
        } catch (_: Exception) {}
    }

    private fun stopLocalCamera() {
        isCameraActive = false
        try {
            cameraCaptureSession?.close()
        } catch (_: Exception) {}
        cameraCaptureSession = null
        try {
            cameraDevice?.close()
        } catch (_: Exception) {}
        cameraDevice = null
    }

    private fun switchAppMode(newMode: NavigationAppMode) {
        if (appMode != newMode) {
            stopAiRuntime()
            if (newMode != NavigationAppMode.RECORD_ROUTE) {
                hasRecordedInCurrentSession = false
                selectedRecordDirection = NavigationDirection.FORWARD
                manualDirectionOverrideRemaining = 0
            }
            appMode = newMode
            if (::partCLogger.isInitialized) {
                partCLogger.updateActiveContext(appMode = newMode, routeId = activeRoute?.id ?: "none")
            }
            navigationHudView.appMode = newMode
            updateUiForModeAndState()
            val modeDesc = when (newMode) {
                NavigationAppMode.STREAM_ONLY -> "Stream Mode Active (Source: $videoSourceMode)"
                NavigationAppMode.RECORD_ROUTE -> "Rec Route Mode (${activeRoute?.name ?: "Route"}) — Walk path (AI auto-detects turns) or tap direction"
                NavigationAppMode.NAVIGATE_ROUTE -> "Navigate Mode — Tap '▶ Start' to localize along '${activeRoute?.name ?: "Route"}' (${activeRoute?.waypoints?.size ?: 0} WPs)"
            }
            setStatus(modeDesc)
        }
    }

    private fun selectRecordingDirection(direction: NavigationDirection) {
        selectedRecordDirection = direction
        manualDirectionOverrideRemaining = if (direction == NavigationDirection.FORWARD) 0 else 2
        navigationHudView.recordingSelectedDirection = direction
        setStatus("Direction set to: ${direction.symbol} ${direction.displayLabel}. Tap '📸 +Save Waypoint' or keep walking.")
    }

    private fun startAiRuntime() {
        if (appMode == NavigationAppMode.STREAM_ONLY) {
            appMode = NavigationAppMode.NAVIGATE_ROUTE
            navigationHudView.appMode = appMode
        }
        if (appMode == NavigationAppMode.RECORD_ROUTE) {
            ensureLiveRouteForRecording()
        }
        if (appMode == NavigationAppMode.NAVIGATE_ROUTE) {
            val route = activeRoute
            if (route == null || route.waypoints.isEmpty()) {
                Toast.makeText(
                    this,
                    "No waypoints in '${route?.name ?: "Route"}' yet! Record waypoints in 'Rec Route' first.",
                    Toast.LENGTH_LONG
                ).show()
                return
            }
        }
        if (runtimeState == AiRuntimeState.STOPPED) {
            localizer.reset()
            lastFrameTickTimeMs = 0L
        }
        runtimeState = AiRuntimeState.RUNNING
        partCLogger.updateActiveContext(appMode = appMode, routeId = activeRoute?.id ?: "none")
        navigationHudView.runtimeState = runtimeState
        updateUiForModeAndState()

        mainHandler.removeCallbacks(aiLoopRunnable)
        mainHandler.post(aiLoopRunnable)
        val actionLabel = if (appMode == NavigationAppMode.RECORD_ROUTE) "Route Recording" else "Visual Place Navigation"
        setStatus("▶ $actionLabel RUNNING on $videoSourceMode")
    }

    private fun pauseAiRuntime() {
        if (runtimeState == AiRuntimeState.RUNNING) {
            runtimeState = AiRuntimeState.PAUSED
            navigationHudView.runtimeState = runtimeState
            mainHandler.removeCallbacks(aiLoopRunnable)
            updateUiForModeAndState()
            setStatus("⏸ AI task PAUSED. Tap ▶ Start to resume.")
        }
    }

    private fun stopAiRuntime() {
        runtimeState = AiRuntimeState.STOPPED
        navigationHudView.runtimeState = runtimeState
        mainHandler.removeCallbacks(aiLoopRunnable)
        localizer.reset()
        updateUiForModeAndState()
        setStatus("⏹ AI task STOPPED.")
    }

    private fun updateUiForModeAndState() {
        navigationHudView.appMode = appMode
        navigationHudView.runtimeState = runtimeState
        navigationHudView.activeRoute = activeRoute
        navigationHudView.recordingSelectedDirection = selectedRecordDirection

        glassesWsControlsRow.isVisible = (videoSourceMode == VideoSourceMode.GLASSES_WEBSOCKET)
        rtspControlsRow.isVisible = (videoSourceMode == VideoSourceMode.RTSP_STREAM)
        recordControlsContainer.isVisible = (appMode == NavigationAppMode.RECORD_ROUTE)
        aiRuntimeControlsRow.isVisible = (appMode != NavigationAppMode.STREAM_ONLY)

        btnSourceGlassesWs.alpha = if (videoSourceMode == VideoSourceMode.GLASSES_WEBSOCKET) 1.0f else 0.55f
        btnSourceRtsp.alpha = if (videoSourceMode == VideoSourceMode.RTSP_STREAM) 1.0f else 0.55f
        btnSourceCamera.alpha = if (videoSourceMode == VideoSourceMode.LOCAL_CAMERA) 1.0f else 0.55f
        btnSourceDemo.alpha = if (videoSourceMode == VideoSourceMode.DEMO_FEED) 1.0f else 0.55f

        btnModeStream.alpha = if (appMode == NavigationAppMode.STREAM_ONLY) 1.0f else 0.65f
        btnModeRecord.alpha = if (appMode == NavigationAppMode.RECORD_ROUTE) 1.0f else 0.65f
        btnModeNavigate.alpha = if (appMode == NavigationAppMode.NAVIGATE_ROUTE) 1.0f else 0.65f

        btnAiStart.isEnabled = (runtimeState != AiRuntimeState.RUNNING)
        btnAiPause.isEnabled = (runtimeState == AiRuntimeState.RUNNING)
        btnAiStop.isEnabled = (runtimeState != AiRuntimeState.STOPPED)
    }

    /**
     * Captures the current video frame on the UI thread from RTSP TextureView, Local Camera TextureView,
     * or Demo Corridor.
     */
    private fun captureCurrentVideoFrameBitmap(): Pair<Bitmap?, Int> {
        when (videoSourceMode) {
            VideoSourceMode.GLASSES_WEBSOCKET -> {
                val bmp = latestGlassesBitmap.get()
                if (bmp != null) return bmp to -1
            }
            VideoSourceMode.LOCAL_CAMERA -> {
                if (cameraTextureView.isAvailable) {
                    val bmp = runCatching { cameraTextureView.getBitmap(160, 120) }.getOrNull()
                    if (bmp != null) return bmp to -1
                }
            }
            VideoSourceMode.RTSP_STREAM -> {
                val textureView = playerView.videoSurfaceView as? TextureView
                if (textureView != null && textureView.isAvailable) {
                    val bmp = runCatching { textureView.getBitmap(160, 120) }.getOrNull()
                    if (bmp != null) return bmp to -1
                }
                // Fallback: if WebSocket frames from glasses are actively streaming, use them
                val wsBmp = latestGlassesBitmap.get()
                if (wsBmp != null) return wsBmp to -1

                // Fallback if surface view is used or texture bitmap was unavailable
                if (player != null && playerView.width > 0 && playerView.height > 0) {
                    val fallbackBmp = runCatching {
                        val b = Bitmap.createBitmap(160, 120, Bitmap.Config.ARGB_8888)
                        val c = Canvas(b)
                        c.scale(160f / playerView.width, 120f / playerView.height)
                        playerView.draw(c)
                        b
                    }.getOrNull()
                    if (fallbackBmp != null) return fallbackBmp to -1
                }
            }
            VideoSourceMode.DEMO_FEED -> {
                val routeSize = (activeRoute?.waypoints?.size ?: 10).coerceAtLeast(1)
                val wpIndex = (demoStepCounter / 2) % routeSize
                val basePixels = RouteRepository.generateCorridorWaypointPixels(wpIndex, 128, 96)
                val displayPixels = if (navConfig.simulatedEnvPerturbation ||
                    navConfig.lightingCondition != LightingCondition.NORMAL ||
                    navConfig.crowdCondition != CrowdCondition.EMPTY ||
                    navConfig.streamQualityCondition != StreamQualityCondition.HIGH
                ) {
                    VisualPlaceEmbeddingExtractor.applyEnvironmentalPerturbations(
                        sourcePixels = basePixels,
                        width = 128,
                        height = 96,
                        lighting = navConfig.lightingCondition,
                        crowd = navConfig.crowdCondition,
                        streamQuality = navConfig.streamQualityCondition,
                        seed = demoStepCounter * 37
                    )
                } else {
                    basePixels
                }
                val bmp = Bitmap.createBitmap(displayPixels, 128, 96, Bitmap.Config.ARGB_8888)
                navigationHudView.simulatedFeedBitmap = bmp
                return bmp to wpIndex
            }
        }
        return null to -1
    }

    private fun renderCurrentDemoFrame() {
        val routeSize = (activeRoute?.waypoints?.size ?: 10).coerceAtLeast(1)
        val wpIndex = (demoStepCounter / 2) % routeSize
        val basePixels = RouteRepository.generateCorridorWaypointPixels(wpIndex, 128, 96)
        val bmp = Bitmap.createBitmap(basePixels, 128, 96, Bitmap.Config.ARGB_8888)
        navigationHudView.simulatedFeedBitmap = bmp
    }

    private fun processCurrentVideoFrameAsync() {
        if (!isProcessingFrame.compareAndSet(false, true)) return

        val captureStartNs = System.nanoTime()
        val nowMs = System.currentTimeMillis()
        if (lastFrameTickTimeMs > 0L) {
            val actualDelta = (nowMs - lastFrameTickTimeMs).toDouble()
            val jitter = abs(actualDelta - navConfig.inferenceIntervalMs.toDouble())
            smoothedStreamJitterMs = 0.8 * smoothedStreamJitterMs + 0.2 * jitter
        }
        lastFrameTickTimeMs = nowMs

        val (frameBitmap, simulatedGtIndex) = captureCurrentVideoFrameBitmap()
        if (frameBitmap == null) {
            isProcessingFrame.set(false)
            val hint = if (videoSourceMode == VideoSourceMode.RTSP_STREAM) {
                "Waiting for RTSP video stream (connect glasses stream or tap '📷 Camera')…"
            } else {
                "Waiting for camera frames…"
            }
            setStatus(hint)
            return
        }

        val captureFinishNs = System.nanoTime()
        val wsArrivalNs = lastGlassesFrameArrivalNs
        val e2eOriginNs = if (
            videoSourceMode == VideoSourceMode.GLASSES_WEBSOCKET &&
            wsArrivalNs > 0L &&
            (captureStartNs - wsArrivalNs) in 0L..2_000_000_000L
        ) {
            wsArrivalNs
        } else {
            captureStartNs
        }

        if ((videoSourceMode == VideoSourceMode.LOCAL_CAMERA && isCameraActive) ||
            (videoSourceMode == VideoSourceMode.RTSP_STREAM && latestGlassesBitmap.get() == null)
        ) {
            partCLogger.recordStreamFrame(
                source = videoSourceMode,
                mode = appMode,
                seq = -1,
                senderTimestampRaw = nowMs,
                payloadBytes = 0,
                decodeLatencyMs = (captureFinishNs - captureStartNs) / 1_000_000.0
            )
        }

        if (videoSourceMode == VideoSourceMode.DEMO_FEED && runtimeState == AiRuntimeState.RUNNING) {
            demoStepCounter++
        }

        val currentRoute = activeRoute
        val currentMode = appMode
        val currentConfig = navConfig
        val currentDirection = selectedRecordDirection

        aiExecutor.execute {
            try {
                val extraction = VisualPlaceEmbeddingExtractor.extract(
                    bitmap = frameBitmap,
                    mode = currentRoute?.embeddingMode ?: currentConfig.embeddingMode,
                    illuminationNormalization = currentConfig.illuminationNormalization
                )

                when (currentMode) {
                    NavigationAppMode.RECORD_ROUTE -> {
                        if (currentConfig.autoRecordWaypoints && currentRoute != null) {
                            val elapsedSinceLast = System.currentTimeMillis() - lastAutoCaptureTimeMs
                            val lastWp = currentRoute.waypoints.lastOrNull()
                            val simToLast = if (lastWp != null) {
                                VisualPlaceEmbeddingExtractor.cosineSimilarity(extraction.embedding, lastWp.embedding)
                            } else {
                                0f
                            }
                            val isFeaturelessWall =
                                extraction.metrics.edgeSharpness < VisualPlaceLocalizer.BLANK_WALL_MAX_SHARPNESS &&
                                    extraction.metrics.contrastStd < VisualPlaceLocalizer.BLANK_WALL_MAX_CONTRAST
                            if (lastWp == null ||
                                (elapsedSinceLast >= currentConfig.autoCaptureRecordIntervalMs &&
                                    simToLast < currentConfig.autoCaptureMaxSimilarity &&
                                    (!isFeaturelessWall || elapsedSinceLast >= 4_000L))
                            ) {
                                lastAutoCaptureTimeMs = System.currentTimeMillis()
                                val liveYaw = currentFreshGlassesYawDeg()
                                val inferredDir = if (lastWp != null && liveYaw != null && lastWp.headingYawDeg != null) {
                                    val deltaYaw = VisualPlaceLocalizer.normalizeAngleDeg(liveYaw - lastWp.headingYawDeg)
                                    VisualPlaceLocalizer.directionFromTurnAngleDeg(deltaYaw, prevDirection = null)
                                } else if (lastWp != null) {
                                    val inferredTurnOffset = VisualPlaceEmbeddingExtractor.estimateHorizontalTurnOffset(
                                        fromEmb = lastWp.embedding,
                                        toEmb = extraction.embedding
                                    )
                                    VisualPlaceEmbeddingExtractor.inferDirectionFromOffset(inferredTurnOffset)
                                } else {
                                    NavigationDirection.FORWARD
                                }

                                val effectiveDir = if (manualDirectionOverrideRemaining > 0) {
                                    manualDirectionOverrideRemaining--
                                    if (manualDirectionOverrideRemaining == 0 &&
                                        selectedRecordDirection != NavigationDirection.DESTINATION
                                    ) {
                                        selectedRecordDirection = NavigationDirection.FORWARD
                                    }
                                    currentDirection
                                } else {
                                    // If camera rotated into a turn between lastWp and this frame,
                                    // tag lastWp (the corner entry point) with the turn direction,
                                    // while this post-turn frame defaults to FORWARD along the new hall.
                                    if (inferredDir != NavigationDirection.FORWARD &&
                                        lastWp != null &&
                                        lastWp.direction == NavigationDirection.FORWARD &&
                                        currentRoute.waypoints.isNotEmpty()
                                    ) {
                                        val lastIdx = currentRoute.waypoints.lastIndex
                                        currentRoute.waypoints[lastIdx] = lastWp.copy(
                                            direction = inferredDir,
                                            label = "WP ${lastIdx + 1}: ${inferredDir.shortLabel}"
                                        )
                                    }
                                    NavigationDirection.FORWARD
                                }

                                val newWp = appendWaypointToRoute(
                                    route = currentRoute,
                                    bitmap = frameBitmap,
                                    extraction = extraction,
                                    direction = effectiveDir,
                                    headingYawDeg = liveYaw
                                )
                                val thumbBmp = routeRepository.loadWaypointThumbnail(newWp.imagePath)
                                runOnUiThread {
                                    navigationHudView.activeRoute = currentRoute
                                    navigationHudView.recordingSelectedDirection = selectedRecordDirection
                                    navigationHudView.matchedReferenceBitmap = thumbBmp
                                    setStatus(
                                        "Auto-saved WP #${currentRoute.waypoints.size}: " +
                                            "${newWp.direction.symbol} ${newWp.direction.displayLabel}"
                                    )
                                }
                            }
                        }
                    }

                    NavigationAppMode.NAVIGATE_ROUTE -> {
                        if (currentRoute != null && currentRoute.waypoints.isNotEmpty()) {
                            val liveYaw = currentFreshGlassesYawDeg()
                            val locResult = localizer.localize(
                                route = currentRoute,
                                extraction = extraction,
                                config = currentConfig,
                                liveYawDeg = liveYaw
                            )
                            val e2eLatencyMs = (System.nanoTime() - e2eOriginNs) / 1_000_000.0
                            evaluator.recordLiveStep(
                                routeId = currentRoute.id,
                                result = locResult,
                                groundTruthIndex = simulatedGtIndex,
                                config = currentConfig,
                                streamStallCount = streamStallCount,
                                streamJitterMs = smoothedStreamJitterMs
                            )
                            partCLogger.recordAiNavigationStep(
                                mode = currentMode,
                                routeId = currentRoute.id,
                                waypointCount = currentRoute.waypoints.size,
                                result = locResult,
                                e2ePipelineMs = e2eLatencyMs
                            )
                            val matchedWpId = locResult.matchedWaypoint?.id
                            val matchedThumb = if (matchedWpId != null && matchedWpId != lastThumbWaypointId) {
                                lastThumbWaypointId = matchedWpId
                                routeRepository.loadWaypointThumbnail(locResult.matchedWaypoint?.imagePath)
                            } else {
                                null
                            }
                            runOnUiThread {
                                navigationHudView.latestLocalization = locResult
                                if (matchedThumb != null) {
                                    navigationHudView.matchedReferenceBitmap = matchedThumb
                                }
                                val confPct = (locResult.smoothedSimilarity * 100f).toInt()
                                val remainingWps = (currentRoute.waypoints.size - 1 - locResult.matchedIndex).coerceAtLeast(0)
                                val approxDistanceMeters = remainingWps * 2.5
                                val capMs = if (latestGlassesTimestampNs in 1_000_000_000_000L..9_999_999_999_999L) {
                                    latestGlassesTimestampNs
                                } else {
                                    System.currentTimeMillis()
                                }
                                val wpProgress = "${locResult.matchedIndex + 1}/${currentRoute.waypoints.size}"
                                val nextLabel = locResult.nextDirection?.let { "${it.symbol} ${it.shortLabel}" }
                                val statusMsg = if (locResult.isConfident) {
                                    glassesWsServer?.sendNavigationUpdate(
                                        directionText = "${locResult.recommendedDirection.symbol} ${locResult.recommendedDirection.displayLabel}",
                                        distanceMeters = approxDistanceMeters,
                                        captureTimeMs = capMs,
                                        seq = latestGlassesSeq,
                                        directionCode = locResult.recommendedDirection.name,
                                        nextDirectionText = nextLabel,
                                        confidencePct = confPct,
                                        waypointProgress = wpProgress,
                                        lowConfidence = false
                                    )
                                    "Navigating: ${locResult.recommendedDirection.symbol} ${locResult.recommendedDirection.displayLabel} " +
                                        "• WP $wpProgress ($confPct%, ${String.format(Locale.US, "%.1fms", locResult.inferenceLatencyMs)})"
                                } else {
                                    glassesWsServer?.sendNavigationUpdate(
                                        directionText = "⚠️ Align Camera",
                                        distanceMeters = approxDistanceMeters,
                                        captureTimeMs = capMs,
                                        seq = latestGlassesSeq,
                                        directionCode = locResult.recommendedDirection.name,
                                        nextDirectionText = nextLabel,
                                        confidencePct = confPct,
                                        waypointProgress = wpProgress,
                                        lowConfidence = true
                                    )
                                    "Low Confidence ($confPct% < ${(currentConfig.similarityThreshold * 100).toInt()}%) — Align with route"
                                }
                                setStatus(statusMsg)
                            }
                        }
                    }

                    NavigationAppMode.STREAM_ONLY -> Unit
                }
            } finally {
                isProcessingFrame.set(false)
            }
        }
    }

    private fun captureWaypointManually() {
        ensureLiveRouteForRecording()
        val route = activeRoute ?: return
        val (bmp, _) = captureCurrentVideoFrameBitmap()
        if (bmp == null) {
            Toast.makeText(
                this,
                "No video frame available yet. Connect glasses RTSP stream or tap '📷 Camera'.",
                Toast.LENGTH_LONG
            ).show()
            return
        }
        val direction = selectedRecordDirection
        if (direction != NavigationDirection.DESTINATION && direction != NavigationDirection.FORWARD) {
            selectedRecordDirection = NavigationDirection.FORWARD
            manualDirectionOverrideRemaining = 0
            navigationHudView.recordingSelectedDirection = NavigationDirection.FORWARD
        }
        val config = navConfig
        aiExecutor.execute {
            val extraction = VisualPlaceEmbeddingExtractor.extract(
                bitmap = bmp,
                mode = route.embeddingMode,
                illuminationNormalization = config.illuminationNormalization
            )
            val wp = appendWaypointToRoute(route, bmp, extraction, direction, currentFreshGlassesYawDeg())
            val thumbBmp = routeRepository.loadWaypointThumbnail(wp.imagePath)
            runOnUiThread {
                navigationHudView.activeRoute = route
                navigationHudView.matchedReferenceBitmap = thumbBmp
                setStatus("Saved Waypoint #${route.waypoints.size} (${wp.direction.symbol} ${wp.direction.displayLabel})")
                Toast.makeText(
                    this,
                    "Saved WP #${route.waypoints.size}: ${wp.direction.symbol} ${wp.direction.shortLabel}",
                    Toast.LENGTH_SHORT
                ).show()
                if (videoSourceMode == VideoSourceMode.DEMO_FEED) {
                    demoStepCounter += 2
                    renderCurrentDemoFrame()
                }
            }
        }
    }

    private fun appendWaypointToRoute(
        route: NavigationRoute,
        bitmap: Bitmap,
        extraction: VisualPlaceEmbeddingExtractor.ExtractionOutput,
        direction: NavigationDirection,
        headingYawDeg: Float? = null
    ): RouteWaypoint {
        val newIdx = route.waypoints.size
        val thumbPath = routeRepository.saveWaypointThumbnail(route.id, newIdx, bitmap)
        val wp = RouteWaypoint(
            index = newIdx,
            id = "${route.id}_wp_$newIdx",
            timestampMs = System.currentTimeMillis(),
            direction = direction,
            label = "WP ${newIdx + 1}: ${direction.shortLabel}",
            embedding = extraction.embedding,
            imagePath = thumbPath,
            referenceBrightness = extraction.metrics.meanBrightness,
            referenceEdgeDensity = extraction.metrics.edgeSharpness,
            headingYawDeg = headingYawDeg
        )
        route.waypoints.add(wp)
        routeRepository.saveRoute(route)
        return wp
    }

    private fun promptCreateNewRoute() {
        stopAiRuntime()
        val input = EditText(this).apply {
            hint = "e.g., Entrance to Room 302"
            setText("Glasses Route ${routeRepository.listSavedRoutes().size + 1}")
        }
        AlertDialog.Builder(this)
            .setTitle("Create New Indoor Route")
            .setMessage("Enter a name for the route you are about to record:")
            .setView(input)
            .setPositiveButton("Create & Record") { _, _ ->
                val name = input.text.toString().trim().ifBlank { "Custom Indoor Route" }
                val newRoute = NavigationRoute(
                    id = "route_${System.currentTimeMillis()}",
                    name = name,
                    createdAtMs = System.currentTimeMillis(),
                    embeddingMode = navConfig.embeddingMode,
                    waypoints = mutableListOf()
                )
                routeRepository.saveRoute(newRoute)
                activeRoute = newRoute
                localizer.reset()
                hasRecordedInCurrentSession = true
                selectedRecordDirection = NavigationDirection.FORWARD
                manualDirectionOverrideRemaining = 0
                navigationHudView.activeRoute = newRoute
                navigationHudView.recordingSelectedDirection = NavigationDirection.FORWARD
                navigationHudView.matchedReferenceBitmap = null
                switchAppMode(NavigationAppMode.RECORD_ROUTE)
                setStatus("Created '$name'. Select direction arrows and tap 📸 +Save Waypoint or ▶ Start.")
            }
            .setNeutralButton("Load Demo Route") { _, _ ->
                routeRepository.deleteRoute(RouteRepository.DEMO_ROUTE_ID)
                val demo = routeRepository.ensureDemoRouteExists(navConfig.embeddingMode)
                activeRoute = demo
                localizer.reset()
                navigationHudView.activeRoute = demo
                setStatus("Loaded 10-waypoint '${demo.name}'.")
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showRouteSelectionDialog() {
        val routes = routeRepository.listSavedRoutes()
        if (routes.isEmpty()) {
            Toast.makeText(this, "No saved routes found.", Toast.LENGTH_SHORT).show()
            return
        }
        val labels = routes.map { "${it.name} (${it.waypoints.size} waypoints • ${it.embeddingMode.title})" }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Select Saved Route")
            .setItems(labels) { _, which ->
                val chosen = routes[which]
                activeRoute = chosen
                localizer.reset()
                navigationHudView.activeRoute = chosen
                chosen.waypoints.firstOrNull()?.imagePath?.let { path ->
                    navigationHudView.matchedReferenceBitmap = routeRepository.loadWaypointThumbnail(path)
                }
                setStatus("Loaded route '${chosen.name}' (${chosen.waypoints.size} waypoints).")
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun showNavigationSettingsDialog() {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 28, 48, 16)
        }

        container.addView(TextView(this).apply { text = "VPR Image Embedding Extractor:" })
        val embeddingSpinner = Spinner(this).apply {
            adapter = ArrayAdapter(
                this@MainActivity,
                android.R.layout.simple_spinner_dropdown_item,
                EmbeddingMode.values().map { it.title }
            )
            setSelection(navConfig.embeddingMode.ordinal)
        }
        container.addView(embeddingSpinner)

        val intervals = listOf(250L, 400L, 650L, 1000L)
        container.addView(TextView(this).apply {
            text = "Inference Interval (ms):"
            setPadding(0, 16, 0, 0)
        })
        val intervalSpinner = Spinner(this).apply {
            adapter = ArrayAdapter(
                this@MainActivity,
                android.R.layout.simple_spinner_dropdown_item,
                intervals.map { "${it} ms (${1000 / it} FPS)" }
            )
            setSelection(intervals.indexOf(navConfig.inferenceIntervalMs).coerceAtLeast(0))
        }
        container.addView(intervalSpinner)

        val thresholds = listOf(0.50f, 0.55f, 0.60f, 0.65f, 0.70f, 0.75f)
        container.addView(TextView(this).apply {
            text = "Cosine Similarity Match Threshold:"
            setPadding(0, 16, 0, 0)
        })
        val thresholdSpinner = Spinner(this).apply {
            adapter = ArrayAdapter(
                this@MainActivity,
                android.R.layout.simple_spinner_dropdown_item,
                thresholds.map { "${(it * 100).toInt()}% (${String.format(Locale.US, "%.2f", it)})" }
            )
            val idx = thresholds.indexOfFirst { abs(it - navConfig.similarityThreshold) < 0.03f }.coerceAtLeast(2)
            setSelection(idx)
        }
        container.addView(thresholdSpinner)

        container.addView(TextView(this).apply {
            text = "Evaluation Lighting Condition:"
            setPadding(0, 16, 0, 0)
        })
        val lightingSpinner = Spinner(this).apply {
            adapter = ArrayAdapter(
                this@MainActivity,
                android.R.layout.simple_spinner_dropdown_item,
                LightingCondition.values().map { it.label }
            )
            setSelection(navConfig.lightingCondition.ordinal)
        }
        container.addView(lightingSpinner)

        container.addView(TextView(this).apply {
            text = "Evaluation Crowd / Occlusion Level:"
            setPadding(0, 16, 0, 0)
        })
        val crowdSpinner = Spinner(this).apply {
            adapter = ArrayAdapter(
                this@MainActivity,
                android.R.layout.simple_spinner_dropdown_item,
                CrowdCondition.values().map { it.label }
            )
            setSelection(navConfig.crowdCondition.ordinal)
        }
        container.addView(crowdSpinner)

        container.addView(TextView(this).apply {
            text = "Evaluation Stream Quality:"
            setPadding(0, 16, 0, 0)
        })
        val qualitySpinner = Spinner(this).apply {
            adapter = ArrayAdapter(
                this@MainActivity,
                android.R.layout.simple_spinner_dropdown_item,
                StreamQualityCondition.values().map { it.label }
            )
            setSelection(navConfig.streamQualityCondition.ordinal)
        }
        container.addView(qualitySpinner)

        val cbTopological = CheckBox(this).apply {
            text = "Topological Route Continuity Prior"
            isChecked = navConfig.useTopologicalPrior
        }
        val cbIllumNorm = CheckBox(this).apply {
            text = "Adaptive Block Illumination Normalization"
            isChecked = navConfig.illuminationNormalization
        }
        val cbAutoRecord = CheckBox(this).apply {
            text = "Auto-capture keyframes while walking"
            isChecked = navConfig.autoRecordWaypoints
        }
        val cbAdaptiveBitrate = CheckBox(this).apply {
            text = "Part D: Closed-Loop Adaptive Bitrate (ABR)"
            isChecked = navConfig.adaptiveBitrateEnabled
        }
        container.addView(cbTopological)
        container.addView(cbIllumNorm)
        container.addView(cbAutoRecord)
        container.addView(cbAdaptiveBitrate)

        val scrollView = ScrollView(this).apply { addView(container) }

        AlertDialog.Builder(this)
            .setTitle("⚙ Indoor Visual Navigation Settings")
            .setView(scrollView)
            .setPositiveButton("Apply") { _, _ ->
                val newEmbMode = EmbeddingMode.values()[embeddingSpinner.selectedItemPosition]
                val newAbrEnabled = cbAdaptiveBitrate.isChecked
                navConfig = navConfig.copy(
                    embeddingMode = newEmbMode,
                    inferenceIntervalMs = intervals[intervalSpinner.selectedItemPosition],
                    similarityThreshold = thresholds[thresholdSpinner.selectedItemPosition],
                    lightingCondition = LightingCondition.values()[lightingSpinner.selectedItemPosition],
                    crowdCondition = CrowdCondition.values()[crowdSpinner.selectedItemPosition],
                    streamQualityCondition = StreamQualityCondition.values()[qualitySpinner.selectedItemPosition],
                    useTopologicalPrior = cbTopological.isChecked,
                    illuminationNormalization = cbIllumNorm.isChecked,
                    autoRecordWaypoints = cbAutoRecord.isChecked,
                    adaptiveBitrateEnabled = newAbrEnabled
                )
                abrController.setEnabled(newAbrEnabled)?.let { applyAbrProfileUpdate(it) }
                if (activeRoute?.id == RouteRepository.DEMO_ROUTE_ID && activeRoute?.embeddingMode != newEmbMode) {
                    routeRepository.deleteRoute(RouteRepository.DEMO_ROUTE_ID)
                    activeRoute = routeRepository.ensureDemoRouteExists(newEmbMode)
                    navigationHudView.activeRoute = activeRoute
                }
                if (videoSourceMode == VideoSourceMode.DEMO_FEED) {
                    renderCurrentDemoFrame()
                }
                setStatus(
                    "Settings updated: ${navConfig.embeddingMode.title}, " +
                        "Thresh=${(navConfig.similarityThreshold * 100).toInt()}%"
                )
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun runAndShowEvaluationDialog() {
        val route = activeRoute ?: routeRepository.ensureDemoRouteExists(navConfig.embeddingMode)
        if (route.waypoints.isEmpty()) {
            Toast.makeText(this, "Route has no waypoints to evaluate.", Toast.LENGTH_SHORT).show()
            return
        }

        progressBar.isVisible = true
        setStatus("Running VPR Localization Accuracy evaluation across Lighting, Crowds, and Stream Quality…")

        aiExecutor.execute {
            val report = evaluator.runConditionBenchmark(
                route = route,
                baseConfig = navConfig,
                trialsPerWaypoint = 3
            )
            runOnUiThread {
                progressBar.isVisible = false
                setStatus("Evaluation complete. CSV trace saved: ${report.savedCsvFile?.name ?: "N/A"}")

                val tvReport = TextView(this).apply {
                    text = report.formattedSummaryText
                    textSize = 12f
                    setPadding(40, 24, 40, 24)
                    typeface = android.graphics.Typeface.MONOSPACE
                }
                val scroll = ScrollView(this).apply { addView(tvReport) }

                AlertDialog.Builder(this)
                    .setTitle("📊 VPR Localization Accuracy Evaluation")
                    .setView(scroll)
                    .setPositiveButton("Share CSV Trace") { _, _ ->
                        shareTextReport(report.formattedSummaryText)
                    }
                    .setNeutralButton("Clear Live Logs") { _, _ ->
                        evaluator.clearTraces()
                        Toast.makeText(this, "Cleared live session traces.", Toast.LENGTH_SHORT).show()
                    }
                    .setNegativeButton("Close", null)
                    .show()
            }
        }
    }

    private fun shareTextReport(reportText: String) {
        val sendIntent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, "Indoor Visual Navigation VPR Evaluation Report")
            putExtra(Intent.EXTRA_TEXT, reportText)
        }
        startActivity(Intent.createChooser(sendIntent, "Export VPR Evaluation Report"))
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        val p2pChanged = wifiDirectMeshServer?.applyIntentOverrides(intent) == true
        val mgr = meshVpnManager
        if (mgr != null && mgr.applyIntentOverrides(intent)) {
            mgr.syncWithConfig(activeWsPort())
            updateGlassesUrlDisplay(networkDiscovery.snapshotNow())
        } else if (p2pChanged) {
            updateGlassesUrlDisplay(networkDiscovery.snapshotNow())
        }
    }

    override fun onResume() {
        super.onResume()
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        ensureGlassesWebSocketServerRunning()
        val wsPort = glassesWsServer?.localPort() ?: GlassesWebSocketServer.DEFAULT_PORT
        networkDiscovery.start(wsPort)
        bluetoothBridgeServer?.let { bt ->
            bt.updateLocalTargetPort(wsPort)
            if (bt.hasBluetoothPermission()) {
                bt.start(wsPort)
            }
        }
        wifiDirectMeshServer?.let { p2p ->
            if (p2p.isEnabled() && p2p.hasRequiredPermission()) {
                p2p.start()
            }
        }
        val snapshot = networkDiscovery.snapshotNow()
        clearStaleGlassesTargetIfNeeded(snapshot)
        updateGlassesUrlDisplay(snapshot)
        if (partCLogger.isRunActive()) {
            mainHandler.removeCallbacks(trialTickerRunnable)
            mainHandler.post(trialTickerRunnable)
        } else {
            updatePartCTrialUi()
        }
        if (videoSourceMode == VideoSourceMode.GLASSES_WEBSOCKET &&
            glassesWsServer?.connectedClientAddress?.get() == null &&
            hasLocalNetworkPermission()
        ) {
            if (autoDiscoveryPending) {
                autoDiscoveryPending = false
                discoverGlassesOnNetwork(quietIfEmpty = true)
            } else {
                networkDiscovery.refreshAndBroadcast(lastDetectedPeerIp)
            }
        }
    }

    override fun onStop() {
        mainHandler.removeCallbacks(trialTickerRunnable)
        partCLogger.flush()
        stopAiRuntime()
        stopLocalCamera()
        stopDiscovery()
        networkDiscovery.stop()
        releasePlayer()
        super.onStop()
    }

    override fun onDestroy() {
        mainHandler.removeCallbacks(trialTickerRunnable)
        if (::partCLogger.isInitialized) {
            if (isFinishing) {
                partCLogger.endRun("activity_finish")
            } else {
                partCLogger.flush()
            }
        }
        stopAiRuntime()
        stopLocalCamera()
        stopDiscovery()
        networkDiscovery.stop()
        releasePlayer()
        val server = glassesWsServer
        if (isFinishing) {
            server?.stop()
            if (sharedWsServer === server) {
                sharedWsServer = null
            }
            meshVpnManager?.stop()
            sharedMeshManager = null
            bluetoothBridgeServer?.stop()
            sharedBtBridge = null
            wifiDirectMeshServer?.stop()
            sharedWifiDirectServer = null
            publicRelayServer?.stop()
            sharedPublicRelayServer = null
        } else {
            server?.setListener(NOOP_WS_LISTENER)
            meshVpnManager?.setListener(null)
            bluetoothBridgeServer?.setListener(null)
            wifiDirectMeshServer?.setListener(null)
            publicRelayServer?.setListener(null)
        }
        glassesWsServer = null
        meshVpnManager = null
        bluetoothBridgeServer = null
        wifiDirectMeshServer = null
        publicRelayServer = null
        aiExecutor.shutdownNow()
        super.onDestroy()
    }

    private fun loadPartCPrefs() {
        val prefs = getSharedPreferences("part_c_prefs", Context.MODE_PRIVATE)
        val scName = prefs.getString("scenario", null)
        val netName = prefs.getString("network", null)
        val scenario = TrialScenario.values().firstOrNull { it.name == scName } ?: navConfig.trialScenario
        val network = TrialNetworkType.values().firstOrNull { it.name == netName } ?: navConfig.trialNetworkType
        navConfig = navConfig.copy(trialScenario = scenario, trialNetworkType = network)
    }

    private fun savePartCPrefs(scenario: TrialScenario, networkType: TrialNetworkType) {
        getSharedPreferences("part_c_prefs", Context.MODE_PRIVATE)
            .edit()
            .putString("scenario", scenario.name)
            .putString("network", networkType.name)
            .apply()
    }

    private fun startManualPartCRun() {
        val activePeer = glassesWsServer?.connectedClientAddress?.get() ?: lastDetectedPeerIp ?: ""
        partCLogger.startRun(
            scenario = navConfig.trialScenario,
            networkType = navConfig.trialNetworkType,
            videoSource = videoSourceMode,
            appMode = appMode,
            routeId = activeRoute?.id ?: "none",
            peerIp = activePeer
        )
        mainHandler.removeCallbacks(trialTickerRunnable)
        mainHandler.post(trialTickerRunnable)
        updatePartCTrialUi()
        Toast.makeText(
            this,
            "Part C trace started: ${navConfig.trialScenario.shortLabel} • ${navConfig.trialNetworkType.shortLabel}",
            Toast.LENGTH_SHORT
        ).show()
    }

    private fun stopPartCRun(reason: String = "user_stopped") {
        mainHandler.removeCallbacks(trialTickerRunnable)
        val snap = partCLogger.endRun(reason)
        updatePartCTrialUi()
        if (snap != null) {
            val durSec = snap.elapsedMs / 1000.0
            val qualTag = if (snap.meetsMinimumDuration) "✓ >=30s" else "<30s short"
            Toast.makeText(
                this,
                "Saved Part C run ($qualTag • ${String.format(Locale.US, "%.1fs", durSec)}, ${snap.frameCount} frames)",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    private fun updatePartCTrialUi() {
        if (!::partCLogger.isInitialized || !::tvPartCTrialStatus.isInitialized) return
        val snap = partCLogger.getCurrentSnapshot()
        if (snap != null) {
            val totalSec = (snap.elapsedMs / 1000L).toInt()
            val mm = totalSec / 60
            val ss = totalSec % 60
            val qualTag = if (snap.meetsMinimumDuration) "✓30s" else "<30s"
            val rttPart = if (snap.lastRttMs >= 0.0) " • RTT ${snap.lastRttMs.toInt()}ms" else ""
            val dlPart = if (snap.rxBytes > 0L) " • ${snap.meanDlKbps.toInt()}kbps" else ""
            tvPartCTrialStatus.text = String.format(
                Locale.US,
                "● %s • %s • %02d:%02d (%s)%s%s",
                snap.scenario.shortLabel,
                snap.networkType.shortLabel,
                mm,
                ss,
                qualTag,
                rttPart,
                dlPart
            )
            tvPartCTrialStatus.setTextColor(
                if (snap.meetsMinimumDuration) Color.parseColor("#80E27E") else Color.parseColor("#FFD54F")
            )
            btnTrialToggleRun.text = "⏹ End"
        } else {
            val scProgress = partCLogger.scanCorpusProgress().byScenario[navConfig.trialScenario]
            val qCount = scProgress?.qualifyingRuns ?: 0
            tvPartCTrialStatus.text = String.format(
                Locale.US,
                "Part C: %s • %s • IDLE (%d/%d runs)",
                navConfig.trialScenario.shortLabel,
                navConfig.trialNetworkType.shortLabel,
                qCount,
                PartCTraceLogger.MIN_RUNS_PER_SCENARIO
            )
            tvPartCTrialStatus.setTextColor(Color.parseColor("#90CAF9"))
            btnTrialToggleRun.text = "● Run"
        }
    }

    private fun showPartCTrialDialog() {
        val scroll = ScrollView(this)
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 28, 48, 16)
        }
        scroll.addView(container)

        container.addView(TextView(this).apply {
            text = "CS536 Part C Field Scenario:"
            textSize = 13f
        })
        val scenarioSpinner = Spinner(this).apply {
            adapter = ArrayAdapter(
                this@MainActivity,
                android.R.layout.simple_spinner_dropdown_item,
                TrialScenario.values().map { "${it.shortLabel} (${it.displayName})" }
            )
            setSelection(navConfig.trialScenario.ordinal)
        }
        container.addView(scenarioSpinner)

        container.addView(TextView(this).apply {
            text = "Wireless Network Under Test:"
            textSize = 13f
            setPadding(0, 16, 0, 0)
        })
        val networkSpinner = Spinner(this).apply {
            adapter = ArrayAdapter(
                this@MainActivity,
                android.R.layout.simple_spinner_dropdown_item,
                TrialNetworkType.values().map { "${it.shortLabel} (${it.displayName})" }
            )
            setSelection(navConfig.trialNetworkType.ordinal)
        }
        container.addView(networkSpinner)

        val liveSnap = partCLogger.getCurrentSnapshot()
        if (liveSnap != null) {
            container.addView(TextView(this).apply {
                setPadding(0, 20, 0, 0)
                textSize = 12f
                text = buildString {
                    appendLine("Active Run: ${liveSnap.runId}")
                    appendLine("  Elapsed: ${String.format(Locale.US, "%.1f", liveSnap.elapsedMs / 1000.0)}s (${if (liveSnap.meetsMinimumDuration) "PASS >=30s" else "Keep going to >=30s"})")
                    appendLine("  Part A Stream: ${liveSnap.frameCount} frames • DL ${String.format(Locale.US, "%.1f", liveSnap.meanDlKbps)} kbps • UL ${String.format(Locale.US, "%.1f", liveSnap.meanUlKbps)} kbps")
                    appendLine("  Latency / Loss: RTT ${String.format(Locale.US, "%.1f", liveSnap.meanRttMs)} ms • Jitter ${String.format(Locale.US, "%.1f", liveSnap.meanJitterMs)} ms • Stalls ${liveSnap.stallCount} • SeqGaps ${liveSnap.seqGapCount}")
                    append("  Part B AI UX: ${liveSnap.aiStepCount} steps • Conf ${String.format(Locale.US, "%.1f%%", liveSnap.confidenceRatePct)} • AI ${String.format(Locale.US, "%.1f", liveSnap.meanAiLatencyMs)} ms • E2E ${String.format(Locale.US, "%.1f", liveSnap.meanE2ELatencyMs)} ms • FlipFlop ${liveSnap.flipFlopCount}")
                }
            })
        }

        val corpus = partCLogger.scanCorpusProgress()
        val totalMin = corpus.totalDurationMs / 60_000.0
        container.addView(TextView(this).apply {
            setPadding(0, 20, 0, 0)
            textSize = 12f
            text = buildString {
                appendLine("=== Saved Field Corpus Progress ===")
                appendLine("Qualifying runs (>=30s): ${corpus.qualifyingRuns} / ${corpus.totalRuns} total")
                appendLine("Total time: ${String.format(Locale.US, "%.1f / 60.0 min", totalMin)}")
                TrialScenario.values().forEach { sc ->
                    val sp = corpus.byScenario[sc]
                    val scMin = (sp?.totalDurationMs ?: 0L) / 60_000.0
                    val nets = sp?.networksSeen?.joinToString(", ")?.ifBlank { "none" } ?: "none"
                    appendLine(" • ${sc.shortLabel}: ${sp?.qualifyingRuns ?: 0}/${PartCTraceLogger.MIN_RUNS_PER_SCENARIO} (>=30s) [${String.format(Locale.US, "%.1f min", scMin)}] • Nets: $nets")
                }
                append("Dir: ${corpus.traceRootPath}")
            }
        })

        AlertDialog.Builder(this)
            .setTitle("Part C Field Trial Logger")
            .setView(scroll)
            .setPositiveButton("Apply & Start New Run") { _, _ ->
                val newSc = TrialScenario.values()[scenarioSpinner.selectedItemPosition]
                val newNet = TrialNetworkType.values()[networkSpinner.selectedItemPosition]
                navConfig = navConfig.copy(trialScenario = newSc, trialNetworkType = newNet)
                savePartCPrefs(newSc, newNet)
                startManualPartCRun()
            }
            .setNeutralButton(if (liveSnap != null) "End Current Run" else "Save Labels Only") { _, _ ->
                val newSc = TrialScenario.values()[scenarioSpinner.selectedItemPosition]
                val newNet = TrialNetworkType.values()[networkSpinner.selectedItemPosition]
                navConfig = navConfig.copy(trialScenario = newSc, trialNetworkType = newNet)
                savePartCPrefs(newSc, newNet)
                if (liveSnap != null) {
                    stopPartCRun("dialog_stopped")
                } else {
                    updatePartCTrialUi()
                }
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun initNetworkDiscovery() {
        networkDiscovery = GlassesNetworkDiscovery(
            context = this,
            listener = object : GlassesNetworkDiscovery.Listener {
                override fun onNetworkSnapshotChanged(snapshot: GlassesNetworkDiscovery.LocalNetworkSnapshot) {
                    runOnUiThread {
                        ensureGlassesWebSocketServerRunning()
                        clearStaleGlassesTargetIfNeeded(snapshot)
                        updateGlassesUrlDisplay(snapshot)
                        networkDiscovery.updateWsPort(activeWsPort())
                        if (videoSourceMode == VideoSourceMode.GLASSES_WEBSOCKET &&
                            glassesWsServer?.connectedClientAddress?.get() == null &&
                            hasLocalNetworkPermission()
                        ) {
                            discoverGlassesOnNetwork(quietIfEmpty = true)
                        }
                    }
                }

                override fun onGlassesEndpointDiscovered(endpoint: GlassesNetworkDiscovery.DiscoveredEndpoint) {
                    lastDetectedPeerIp = endpoint.host
                    runOnUiThread {
                        if (endpoint.url.startsWith("rtsp://", ignoreCase = true) &&
                            glassesWsServer?.connectedClientAddress?.get() == null &&
                            player == null
                        ) {
                            updateGlassesTargetSlot(endpoint.host, fullUrl = endpoint.url)
                            etRtspUrl.setText(endpoint.url)
                            setStatus("Discovered glasses stream (${endpoint.source}) at ${endpoint.url} — connecting…")
                            startStream(endpoint.url)
                        } else if (videoSourceMode == VideoSourceMode.GLASSES_WEBSOCKET &&
                            glassesWsServer?.connectedClientAddress?.get() == null
                        ) {
                            updateGlassesTargetSlot(endpoint.host)
                            val wsUrl = formatIngestUrl(networkDiscovery.snapshotNow())
                            setStatus("Glasses seen at ${endpoint.host} (${endpoint.source}) • Connecting to ${wsUrl ?: "local IP"}…")
                        }
                    }
                }

                override fun onPeerPingObserved(peerIp: String) {
                    lastDetectedPeerIp = peerIp
                    runOnUiThread {
                        updateGlassesTargetSlot(peerIp)
                        if (videoSourceMode == VideoSourceMode.GLASSES_WEBSOCKET &&
                            glassesWsServer?.connectedClientAddress?.get() == null
                        ) {
                            val wsUrl = formatIngestUrl(networkDiscovery.snapshotNow())
                            setStatus("Glasses probe from $peerIp! Replying with ${wsUrl ?: "ingest URL"}…")
                        }
                    }
                }
            }
        )
    }

    private fun ensureGlassesWebSocketServerRunning() {
        val current = glassesWsServer
        if (current == null || !current.isListening()) {
            initGlassesWebSocketServer()
        }
    }

    private fun initGlassesWebSocketServer() {
        val listener = object : GlassesWebSocketServer.Listener {
            override fun onServerStarted(port: Int) {
                networkDiscovery.updateWsPort(port)
                meshVpnManager?.updateLocalTargetPort(port)
                bluetoothBridgeServer?.updateLocalTargetPort(port)
                publicRelayServer?.updateLocalTargetPort(port)
                runOnUiThread {
                    updateGlassesUrlDisplay(networkDiscovery.snapshotNow())
                }
            }

            override fun onClientConnected(clientAddress: String) {
                val btState = bluetoothBridgeServer?.latestState()
                val meshState = meshVpnManager?.latestStatus()
                val relayState = publicRelayServer?.latestState()
                val displayPeer = when {
                    clientAddress == "127.0.0.1" && (relayState?.activeStreams ?: 0) > 0 ->
                        "PublicRelay (${relayState?.brokerLabel?.ifBlank { "WSS" } ?: "WSS"})"
                    clientAddress == "127.0.0.1" && (btState?.activeStreams ?: 0) > 0 ->
                        "Bluetooth (${btState?.activePeerName?.ifBlank { "Glasses" } ?: "Glasses"})"
                    clientAddress == "127.0.0.1" && (meshState?.isOnline == true) ->
                        "MeshVPN (${meshState.resolvedPeer.ifBlank { "tailnet" }})"
                    else -> clientAddress
                }
                if (clientAddress != "127.0.0.1") {
                    lastDetectedPeerIp = clientAddress
                }
                partCLogger.updateActiveContext(peerIp = displayPeer)
                partCLogger.recordStreamEvent("WS_CONNECTED", displayPeer)
                abrController.reset()
                abrController.setEnabled(navConfig.adaptiveBitrateEnabled)
                glassesWsServer?.sendStreamControl(abrController.currentProfile())
                runOnUiThread {
                    stopDiscovery()
                    progressBar.isVisible = false
                    if (clientAddress != "127.0.0.1") {
                        updateGlassesTargetSlot(clientAddress, forceOverwrite = true)
                    }
                    setStatus("Glasses connected via $displayPeer! Receiving camera stream…")
                    Toast.makeText(this@MainActivity, "Glasses connected via $displayPeer", Toast.LENGTH_SHORT).show()
                    if (videoSourceMode != VideoSourceMode.GLASSES_WEBSOCKET &&
                        videoSourceMode != VideoSourceMode.LOCAL_CAMERA &&
                        videoSourceMode != VideoSourceMode.DEMO_FEED
                    ) {
                        switchVideoSource(VideoSourceMode.GLASSES_WEBSOCKET)
                    }
                    updatePartCTrialUi()
                }
            }

            override fun onClientDisconnected(clientAddress: String) {
                partCLogger.recordStreamEvent("WS_DISCONNECTED", clientAddress)
                partCLogger.flush()
                runOnUiThread {
                    if (videoSourceMode == VideoSourceMode.GLASSES_WEBSOCKET) {
                        networkDiscovery.refreshAndBroadcast(lastDetectedPeerIp)
                        setStatus("Glasses disconnected ($clientAddress). Auto-advertising for reconnect…")
                    }
                }
            }

            override fun onFramePacketStats(
                seq: Int,
                senderTimestampRaw: Long,
                payloadBytes: Int,
                decodeLatencyMs: Double
            ) {
                lastGlassesFrameArrivalNs = System.nanoTime()
                abrController.onFrameArrival()?.let { applyAbrProfileUpdate(it) }
                partCLogger.recordStreamFrame(
                    source = VideoSourceMode.GLASSES_WEBSOCKET,
                    mode = appMode,
                    seq = seq,
                    senderTimestampRaw = senderTimestampRaw,
                    payloadBytes = payloadBytes,
                    decodeLatencyMs = decodeLatencyMs
                )
            }

            override fun onDecodeFailure(payloadBytes: Int, headerHex: String) {
                partCLogger.recordDecodeFailure(payloadBytes, headerHex)
            }

            override fun onNetworkRttMeasured(rttMs: Double) {
                partCLogger.recordNetworkRtt(rttMs)
                abrController.onRttSample(rttMs)?.let { applyAbrProfileUpdate(it) }
            }

            override fun onTxBytesSent(bytes: Int) {
                partCLogger.recordTxBytes(bytes)
            }

            override fun onFrameReceived(seq: Int, timestampNs: Long, bitmap: Bitmap) {
                latestGlassesBitmap.set(bitmap)
                latestGlassesSeq = seq
                latestGlassesTimestampNs = timestampNs

                glassesFpsCounter++
                val now = System.currentTimeMillis()
                if (now - glassesFpsLastTimeMs >= 1000L) {
                    glassesCurrentFps = glassesFpsCounter
                    glassesFpsCounter = 0
                    glassesFpsLastTimeMs = now
                }

                runOnUiThread {
                    if (videoSourceMode == VideoSourceMode.GLASSES_WEBSOCKET ||
                        (videoSourceMode == VideoSourceMode.RTSP_STREAM && player == null)
                    ) {
                        navigationHudView.simulatedFeedBitmap = bitmap
                        navigationHudView.postInvalidate()
                        if (appMode == NavigationAppMode.STREAM_ONLY) {
                            val abrTag = if (abrController.isEnabled()) {
                                "ABR:${abrController.currentProfile().tier.label}"
                            } else {
                                "ABR:OFF"
                            }
                            setStatus("Glasses Live Stream: ${bitmap.width}x${bitmap.height} • $glassesCurrentFps FPS • $abrTag • Seq #$seq")
                        }
                    }
                }
            }

            override fun onTextReceived(text: String) {
                GlassesWebSocketServer.parseImuTelemetryJson(text)?.let { (yawDeg, _) ->
                    latestGlassesYawDeg = yawDeg
                    latestGlassesYawTimeMs = System.currentTimeMillis()
                }
            }

            override fun onServerError(error: Throwable) {
                partCLogger.recordStreamEvent("WS_ERROR", error.message ?: "error")
                runOnUiThread {
                    setStatus("WebSocket ingest notice: ${error.message}")
                }
            }
        }

        val existing = sharedWsServer
        if (existing != null && existing.isListening()) {
            existing.setListener(listener)
            glassesWsServer = existing
            updateGlassesUrlDisplay(networkDiscovery.snapshotNow())
            existing.connectedClientAddress.get()?.let { activeClient ->
                lastDetectedPeerIp = activeClient
                setStatus("Glasses connected from $activeClient! Receiving camera stream…")
            }
            return
        }

        glassesWsServer?.stop()
        existing?.stop()
        val server = GlassesWebSocketServer(
            port = GlassesWebSocketServer.DEFAULT_PORT,
            listener = listener
        )
        glassesWsServer = server
        sharedWsServer = server
        server.start()
    }

    private fun applyAbrProfileUpdate(profile: AdaptiveBitrateController.StreamProfile) {
        glassesWsServer?.sendStreamControl(profile)
        partCLogger.recordStreamEvent(
            "ABR_PROFILE",
            "${profile.tier.label}:q=${profile.jpegQuality},ms=${profile.minIntervalMs},${profile.reason}"
        )
    }

    private fun formatIngestUrl(snapshot: GlassesNetworkDiscovery.LocalNetworkSnapshot): String? {
        val ip = snapshot.preferredIp ?: return null
        val port = glassesWsServer?.localPort() ?: GlassesWebSocketServer.DEFAULT_PORT
        return "ws://$ip:$port/ingest"
    }

    private fun updateGlassesUrlDisplay(snapshot: GlassesNetworkDiscovery.LocalNetworkSnapshot) {
        if (!::btnMeshVpn.isInitialized || !::tvGlassesWsUrl.isInitialized) return
        val wsUrl = formatIngestUrl(snapshot)
        val meshStatus = meshVpnManager?.latestStatus()
        val btState = bluetoothBridgeServer?.latestState()
        val p2pState = wifiDirectMeshServer?.latestState()
        val relayState = publicRelayServer?.latestState()
        val meshSuffix = if (meshStatus != null && meshStatus.enabled) {
            " • ${meshStatus.shortBadge()}"
        } else {
            ""
        }
        val relaySuffix = when {
            relayState == null || !relayState.enabled -> ""
            relayState.activeStreams > 0 -> " • ☁️ Relay(Live)"
            relayState.connectedToBroker -> " • ☁️ Relay"
            else -> ""
        }
        val p2pSuffix = if (p2pState != null && p2pState.enabled) {
            " • ${p2pState.shortBadge()}"
        } else {
            ""
        }
        val btSuffix = when {
            btState == null -> ""
            btState.activeStreams > 0 -> " • 🔵 BT(${btState.activePeerName.ifBlank { "Live" }})"
            btState.listening -> " • 🔵 BT"
            else -> ""
        }
        btnMeshVpn.text = when {
            relayState?.activeStreams ?: 0 > 0 -> "☁️ Live"
            meshStatus?.isOnline == true -> "🌐 ON"
            relayState?.connectedToBroker == true -> "☁️ Relay"
            p2pState?.active == true -> "📡 P2P"
            btState?.activeStreams ?: 0 > 0 -> "🔵 BT"
            else -> "🌐 Mesh"
        }
        tvGlassesWsUrl.text = if (wsUrl != null) {
            val tag = if (snapshot.preferredRole == GlassesNetworkDiscovery.InterfaceRole.HOTSPOT) {
                " [Hotspot/P2P]"
            } else {
                ""
            }
            "$wsUrl$tag$relaySuffix$p2pSuffix$btSuffix$meshSuffix"
        } else if (meshStatus?.isOnline == true) {
            "ws://${meshStatus.tailscaleIp}:8080/ingest [CloudMesh]$relaySuffix$p2pSuffix"
        } else if (relayState?.connectedToBroker == true) {
            "☁️ Zero-Login Public Wi-Fi Relay Ready (${relayState.brokerLabel})$p2pSuffix$btSuffix"
        } else if (p2pState?.active == true) {
            "ws://${p2pState.ownerIp.ifBlank { WifiDirectMeshServer.GROUP_OWNER_IP }}:${activeWsPort()}/ingest [Wi-Fi Direct]$btSuffix"
        } else if (btState?.listening == true) {
            "🔵 Bluetooth Public-Wi-Fi Bridge Ready$meshSuffix"
        } else {
            "Turn on Wi-Fi, Hotspot, or Bluetooth…$relaySuffix$p2pSuffix$btSuffix$meshSuffix"
        }
    }

    private fun initZeroConfigMeshTransports(startIntent: Intent?) {
        val p2p = sharedWifiDirectServer ?: WifiDirectMeshServer(applicationContext).also {
            sharedWifiDirectServer = it
        }
        wifiDirectMeshServer = p2p
        p2p.applyIntentOverrides(startIntent)
        p2p.setListener(object : WifiDirectMeshServer.Listener {
            override fun onDirectMeshStateChanged(state: WifiDirectMeshServer.DirectMeshState) {
                if (state.active) {
                    networkDiscovery.refreshAndBroadcast(lastDetectedPeerIp)
                }
                runOnUiThread {
                    updateGlassesUrlDisplay(networkDiscovery.snapshotNow())
                }
            }
        })

        val bridge = sharedBtBridge ?: BluetoothWsBridgeServer(applicationContext).also {
            sharedBtBridge = it
        }
        bluetoothBridgeServer = bridge
        bridge.setListener(object : BluetoothWsBridgeServer.Listener {
            override fun onBluetoothBridgeStateChanged(state: BluetoothWsBridgeServer.BridgeState) {
                runOnUiThread {
                    updateGlassesUrlDisplay(networkDiscovery.snapshotNow())
                }
            }
        })

        if (p2p.isEnabled() && p2p.hasRequiredPermission()) {
            p2p.start()
        }
        if (bridge.hasBluetoothPermission()) {
            bridge.start(activeWsPort())
        }

        val relay = sharedPublicRelayServer ?: PublicRelayWsBridgeServer(applicationContext).also {
            sharedPublicRelayServer = it
        }
        publicRelayServer = relay
        relay.setListener(object : PublicRelayWsBridgeServer.Listener {
            override fun onPublicRelayStateChanged(state: PublicRelayWsBridgeServer.RelayState) {
                runOnUiThread {
                    updateGlassesUrlDisplay(networkDiscovery.snapshotNow())
                }
            }
        })
        if (relay.isEnabled()) {
            relay.start(activeWsPort())
        }

        if (!nearbyPermRequestedThisSession) {
            nearbyPermRequestedThisSession = true
            requestNearbyMeshPermissionsIfNeeded()
        }
    }

    private fun requestNearbyMeshPermissionsIfNeeded(): Boolean {
        val needed = mutableListOf<String>()
        val p2p = wifiDirectMeshServer
        if (p2p != null && p2p.isEnabled() && !p2p.hasRequiredPermission()) {
            needed.add(p2p.requiredPermissionName())
        }
        val bt = bluetoothBridgeServer
        if (bt != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && !bt.hasBluetoothPermission()) {
            needed.add(Manifest.permission.BLUETOOTH_CONNECT)
        }
        if (needed.isEmpty()) return false
        runCatching {
            nearbyMeshPermissionsLauncher.launch(needed.distinct().toTypedArray())
        }
        return true
    }

    private fun initMeshVpnManager(startIntent: Intent?) {
        val mgr = sharedMeshManager ?: MeshVpnManager(applicationContext).also {
            sharedMeshManager = it
        }
        meshVpnManager = mgr
        val overridden = mgr.applyIntentOverrides(startIntent)
        mgr.setListener(object : MeshVpnManager.Listener {
            override fun onMeshStatusChanged(status: MeshVpnManager.MeshStatus) {
                runOnUiThread {
                    updateGlassesUrlDisplay(networkDiscovery.snapshotNow())
                }
            }
        })
        if (overridden || !mgr.latestStatus().processAlive) {
            mgr.syncWithConfig(activeWsPort())
        }
    }

    private fun showMeshVpnDialog() {
        val mgr = meshVpnManager ?: return
        val cfg = mgr.loadConfig()
        val st = mgr.latestStatus()
        val p2p = wifiDirectMeshServer
        val p2pSt = p2p?.latestState()
        val btSt = bluetoothBridgeServer?.latestState()

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(44, 28, 44, 16)
        }
        val statusView = TextView(this).apply {
            textSize = 12f
            setTextColor(Color.rgb(180, 235, 255))
            text = buildString {
                appendLine("📡 Zero-Config Wi-Fi Direct Mesh: ${p2pSt?.statusText ?: "Idle"}")
                if (p2pSt?.active == true) {
                    appendLine("   Group: ${p2pSt.ssid} • IP: ${p2pSt.ownerIp} • Clients: ${p2pSt.clientCount}")
                }
                appendLine("   Works on public Wi-Fi (attwifi / PAL3.0 / eduroam) with NO account, NO auth key, and NO control URL.")
                appendLine("🔵 Bluetooth Backup Bridge: ${btSt?.statusText ?: "Idle"} (${(btSt?.bytesForwarded ?: 0L) / 1024} KB)")
                if (st.enabled) {
                    appendLine()
                    appendLine("🌐 Optional Cloud Relay (Tailscale): ${st.backendState}")
                    if (st.tailscaleIp.isNotBlank()) {
                        appendLine("   Mesh IP: ${st.tailscaleIp} • Peer: ${st.resolvedPeer.ifBlank { "waiting…" }} (${st.transportMode.ifBlank { "ready" }})")
                    }
                    if (st.authUrl.isNotBlank()) {
                        appendLine("   Ready for 1-tap Browser Sign-In (no auth key needed).")
                    }
                    if (st.lastError.isNotBlank()) append("Notice: ${st.lastError}")
                }
            }.trim()
        }

        val cbWifiDirect = CheckBox(this).apply {
            text = "Enable Zero-Config Wi-Fi Direct Mesh (Recommended — No Key)"
            isChecked = p2p?.isEnabled() ?: true
        }
        val cbCloudRelay = CheckBox(this).apply {
            text = "Enable Optional Tailscale Cloud Relay (Browser Sign-In)"
            isChecked = cfg.enabled
        }

        // Keep auth key & custom control URL collapsed so users are NEVER required to enter them
        val advancedContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(16, 8, 0, 0)
        }
        val etNodeName = EditText(this).apply {
            hint = "Phone Node Name (default: imno-phone)"
            setText(cfg.nodeName)
            setSingleLine(true)
        }
        val etAuthKey = EditText(this).apply {
            hint = "Optional Pre-Auth Key (leave blank for Browser Sign-In)"
            setText(cfg.authKey)
            setSingleLine(true)
        }
        val etControlUrl = EditText(this).apply {
            hint = "Optional Custom Control Server (leave blank for default)"
            setText(cfg.controlUrl)
            setSingleLine(true)
        }
        advancedContainer.addView(etNodeName)
        advancedContainer.addView(etAuthKey)
        advancedContainer.addView(etControlUrl)

        val cbShowAdvanced = CheckBox(this).apply {
            text = "Advanced: Custom Auth Key / Control URL (Optional)"
            isChecked = false
            setOnCheckedChangeListener { _, checked ->
                advancedContainer.visibility = if (checked) View.VISIBLE else View.GONE
            }
        }

        container.addView(statusView)
        container.addView(cbWifiDirect)
        container.addView(cbCloudRelay)
        container.addView(cbShowAdvanced)
        container.addView(advancedContainer)

        val needsNearbyPerm = (p2p != null && !p2p.hasRequiredPermission()) ||
            (bluetoothBridgeServer != null && !bluetoothBridgeServer!!.hasBluetoothPermission())

        val builder = AlertDialog.Builder(this)
            .setTitle("📡 Public Wi-Fi Mesh (Zero-Config)")
            .setView(ScrollView(this).apply { addView(container) })
            .setPositiveButton("Save & Apply") { _, _ ->
                p2p?.setEnabled(cbWifiDirect.isChecked)
                if (cbWifiDirect.isChecked) {
                    requestNearbyMeshPermissionsIfNeeded()
                }
                mgr.saveConfig(
                    MeshVpnManager.MeshConfig(
                        enabled = cbCloudRelay.isChecked,
                        authKey = etAuthKey.text.toString(),
                        controlUrl = etControlUrl.text.toString(),
                        nodeName = etNodeName.text.toString(),
                        peerName = cfg.peerName
                    )
                )
                mgr.syncWithConfig(activeWsPort())
                updateGlassesUrlDisplay(networkDiscovery.snapshotNow())
            }
            .setNegativeButton("Close", null)

        when {
            st.authUrl.isNotBlank() -> {
                builder.setNeutralButton("🔑 Sign in via Browser") { _, _ ->
                    runCatching {
                        startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(st.authUrl)))
                    }.onFailure {
                        val cb = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        cb.setPrimaryClip(ClipData.newPlainText("Tailscale Login URL", st.authUrl))
                        Toast.makeText(this, "Copied Tailscale Login URL", Toast.LENGTH_SHORT).show()
                    }
                }
            }
            needsNearbyPerm -> {
                builder.setNeutralButton("Allow Nearby Devices") { _, _ ->
                    requestNearbyMeshPermissionsIfNeeded()
                }
            }
            cfg.enabled -> {
                builder.setNeutralButton("Reset Cloud Node") { _, _ ->
                    mgr.resetSavedNodeState()
                    mgr.syncWithConfig(activeWsPort())
                    updateGlassesUrlDisplay(networkDiscovery.snapshotNow())
                }
            }
        }
        builder.create().show()
    }

    private fun hasLocalNetworkPermission(): Boolean {
        return Build.VERSION.SDK_INT < 37 ||
            ContextCompat.checkSelfPermission(this, LOCAL_NETWORK_PERMISSION) == PackageManager.PERMISSION_GRANTED
    }

    private fun withLocalNetworkPermission(action: () -> Unit) {
        if (hasLocalNetworkPermission()) {
            action()
            return
        }

        try {
            permissionPendingAction = action
            localNetworkPermissionLauncher.launch(LOCAL_NETWORK_PERMISSION)
        } catch (_: Exception) {
            permissionPendingAction = null
            action()
        }
    }

    private fun activeWsPort(): Int =
        glassesWsServer?.localPort() ?: GlassesWebSocketServer.DEFAULT_PORT

    private fun parseHostFromGlassesSlot(raw: String): String? {
        val trimmed = raw.trim()
        if (trimmed.isBlank()) return null
        if (trimmed.contains("://")) {
            return runCatching { URI(trimmed).host }.getOrNull()?.takeIf { it.isNotBlank() }
        }
        return trimmed.substringBefore('/').substringBefore(':').takeIf { it.isNotBlank() }
    }

    private fun isIpInSnapshotSubnets(ip: String?, snapshot: GlassesNetworkDiscovery.LocalNetworkSnapshot): Boolean {
        if (ip.isNullOrBlank()) return false
        val ipPrefix = ip.substringBeforeLast('.', "")
        if (ipPrefix.isBlank()) return false
        return snapshot.interfaces.any { it.ip.substringBeforeLast('.', "") == ipPrefix }
    }

    private fun clearStaleGlassesTargetIfNeeded(snapshot: GlassesNetworkDiscovery.LocalNetworkSnapshot) {
        if (glassesWsServer?.connectedClientAddress?.get() != null) return
        if (!isIpInSnapshotSubnets(lastDetectedPeerIp, snapshot)) {
            lastDetectedPeerIp = null
        }
        val slotHost = parseHostFromGlassesSlot(etGlassesTarget.text.toString())
        if (!etGlassesTarget.hasFocus() && slotHost != null && !isIpInSnapshotSubnets(slotHost, snapshot)) {
            etGlassesTarget.setText("")
        }
    }

    private fun updateGlassesTargetSlot(peerIp: String, fullUrl: String? = null, forceOverwrite: Boolean = false) {
        if (peerIp.isBlank() || peerIp == "unknown") return
        if (!forceOverwrite && etGlassesTarget.hasFocus()) return
        val formatted = fullUrl ?: "$peerIp:${activeWsPort()}"
        if (etGlassesTarget.text.toString() != formatted) {
            etGlassesTarget.setText(formatted)
        }
    }

    private fun connectFromGlassesTargetSlot() {
        ensureGlassesWebSocketServerRunning()
        val snapshot = networkDiscovery.snapshotNow()
        networkDiscovery.updateWsPort(activeWsPort())

        val raw = etGlassesTarget.text.toString().trim()
        if (raw.isBlank()) {
            discoverGlassesOnNetwork(forceSlotRefresh = true)
            return
        }
        if (raw.startsWith("rtsp://", ignoreCase = true)) {
            val normalized = RtspAddress.normalize(raw)
            if (normalized != null) {
                etRtspUrl.setText(normalized)
                startStream(normalized)
                return
            }
        }
        val targetHost = parseHostFromGlassesSlot(raw)
        if (targetHost == null) {
            Toast.makeText(this, "Enter glasses IP (e.g. 192.168.175.141) or tap Find.", Toast.LENGTH_SHORT).show()
            return
        }

        lastDetectedPeerIp = targetHost
        updateGlassesTargetSlot(targetHost, forceOverwrite = true)
        networkDiscovery.refreshAndBroadcast(targetPeerIp = targetHost)

        val wsUrl = formatIngestUrl(snapshot)
        setStatus("Inviting glasses at $targetHost to stream on ${wsUrl ?: "port ${activeWsPort()}"}…")
        progressBar.isVisible = true

        // Also check if this peer hosts a confirmed RTSP server (only switch if SDP 200 OK responds and WS didn't connect)
        Thread {
            val probe = probeHost(targetHost, scanGeneration.get())
            runOnUiThread {
                progressBar.isVisible = false
                if (glassesWsServer?.connectedClientAddress?.get() != null) return@runOnUiThread
                if (probe != null && probe.streamConfirmed) {
                    etRtspUrl.setText(probe.url)
                    setStatus("Starting confirmed RTSP stream from ${probe.url}…")
                    startStream(probe.url)
                } else {
                    networkDiscovery.refreshAndBroadcast(targetPeerIp = targetHost)
                    setStatus("Ready for $targetHost at ${wsUrl ?: snapshot.preferredIp} — auto-connecting stream…")
                }
            }
        }.start()
    }

    private fun discoverGlassesOnNetwork(
        quietIfEmpty: Boolean = false,
        forceSlotRefresh: Boolean = false
    ) {
        ensureGlassesWebSocketServerRunning()
        val snapshot = networkDiscovery.snapshotNow()
        clearStaleGlassesTargetIfNeeded(snapshot)
        updateGlassesUrlDisplay(snapshot)
        networkDiscovery.updateWsPort(activeWsPort())
        val slotHost = parseHostFromGlassesSlot(etGlassesTarget.text.toString())
        val probeTarget = lastDetectedPeerIp ?: slotHost
        networkDiscovery.refreshAndBroadcast(probeTarget)

        val activeClient = glassesWsServer?.connectedClientAddress?.get()
        val wsUrl = formatIngestUrl(snapshot)
        if (activeClient != null) {
            progressBar.isVisible = false
            updateGlassesTargetSlot(activeClient, forceOverwrite = true)
            setStatus("Glasses connected from $activeClient! Streaming at ${wsUrl ?: "local ingest"}.")
            return
        }

        if (snapshot.preferredIp == null) {
            progressBar.isVisible = false
            setStatus("No Wi-Fi or Hotspot IP active. Turn on Personal Hotspot and tap '👓 Glasses'.")
            return
        }

        val hosts = GlassesNetworkDiscovery.extractCandidateHosts(snapshot.interfaces, includeLocalhost = true)
        if (hosts.isEmpty()) return

        stopDiscovery()
        isScanning.set(true)
        val generation = scanGeneration.get()
        progressBar.isVisible = true
        setStatus("Scanning ${snapshot.preferredIp} subnet for glasses…")

        runHostScan(
            hosts = hosts,
            generation = generation,
            probeRtspDirect = false,
            checkReachablePeers = true,
            statusPrefix = "Finding glasses",
            onFinished = { confirmedStream, _, reachablePeers ->
                if (glassesWsServer?.connectedClientAddress?.get() != null) return@runHostScan
                if (confirmedStream != null) {
                    updateGlassesTargetSlot(
                        parseHostFromGlassesSlot(confirmedStream.url) ?: "",
                        fullUrl = confirmedStream.url,
                        forceOverwrite = true
                    )
                    etRtspUrl.setText(confirmedStream.url)
                    setStatus("Found confirmed RTSP stream at ${confirmedStream.url} — connecting…")
                    startStream(confirmedStream.url)
                } else if (reachablePeers.isNotEmpty()) {
                    val primaryPeer = reachablePeers.first()
                    lastDetectedPeerIp = primaryPeer
                    updateGlassesTargetSlot(primaryPeer, forceOverwrite = forceSlotRefresh)
                    networkDiscovery.refreshAndBroadcast(primaryPeer)
                    val peerSummary = reachablePeers.take(3).joinToString(", ")
                    setStatus("Found glasses ($peerSummary)! Added $primaryPeer:${activeWsPort()} & inviting ${wsUrl ?: snapshot.preferredIp}…")
                } else if (!quietIfEmpty) {
                    setStatus("Ready at ${wsUrl ?: snapshot.preferredIp}. No glasses found yet — ensure glasses are on same network.")
                } else {
                    setStatus("Source: 👓 Glasses Stream (${wsUrl ?: snapshot.preferredIp}) — Open IMNO Glasses Streamer.")
                }
            }
        )
    }

    private fun discoverRtspStream() {
        stopDiscovery()
        releasePlayer()
        val snapshot = networkDiscovery.snapshotNow()
        val hosts = GlassesNetworkDiscovery.extractCandidateHosts(snapshot.interfaces, includeLocalhost = true)
        if (hosts.isEmpty()) {
            progressBar.isVisible = false
            setStatus("No Wi-Fi/Hotspot subnet found. Connect both devices to the same Wi-Fi/Hotspot or enter RTSP URL.")
            return
        }

        isScanning.set(true)
        val generation = scanGeneration.get()
        progressBar.isVisible = true
        setStatus("Scanning Wi-Fi & Hotspot subnet(s) for glasses RTSP stream…")

        runHostScan(
            hosts = hosts,
            generation = generation,
            probeRtspDirect = true,
            checkReachablePeers = false,
            statusPrefix = "Scanning network",
            onFinished = { _, fallbackServer, _ ->
                if (fallbackServer != null) {
                    etRtspUrl.setText(fallbackServer.url)
                    setStatus("Found RTSP endpoint at ${fallbackServer.url} — connecting…")
                    startStream(fallbackServer.url)
                } else {
                    setStatus("No RTSP stream found. Start the RTSP sender on the glasses or enter URL manually.")
                }
            }
        )
    }

    private fun runHostScan(
        hosts: List<String>,
        generation: Int,
        probeRtspDirect: Boolean,
        checkReachablePeers: Boolean,
        statusPrefix: String,
        onFinished: (ProbeResult?, ProbeResult?, List<String>) -> Unit
    ) {
        Thread {
            if (generation != scanGeneration.get() || !isScanning.get()) return@Thread
            val poolSize = if (probeRtspDirect) 24 else 48
            val executor = Executors.newFixedThreadPool(minOf(poolSize, hosts.size).coerceAtLeast(1))
            scanExecutor = executor

            val completed = AtomicInteger(0)
            val confirmedStream = AtomicReference<ProbeResult?>(null)
            val discoveredServer = AtomicReference<ProbeResult?>(null)
            val reachablePeers = Collections.synchronizedList(mutableListOf<String>())

            for (host in hosts) {
                if (generation != scanGeneration.get() || !isScanning.get() || executor.isShutdown) break
                try {
                    executor.execute {
                        try {
                            if (generation != scanGeneration.get() || !isScanning.get()) return@execute
                            if (checkReachablePeers && glassesWsServer?.connectedClientAddress?.get() != null) return@execute

                            val isPeerAlive = if (checkReachablePeers && host != "127.0.0.1") {
                                runCatching { InetAddress.getByName(host).isReachable(120) }.getOrDefault(false)
                            } else {
                                false
                            }
                            if (isPeerAlive) {
                                reachablePeers.add(host)
                                if (lastDetectedPeerIp == null) {
                                    lastDetectedPeerIp = host
                                    runOnUiThread { updateGlassesTargetSlot(host) }
                                }
                                networkDiscovery.refreshAndBroadcast(targetPeerIp = host)
                            }

                            val shouldProbePorts = probeRtspDirect || isPeerAlive || host == "127.0.0.1"
                            val result = if (shouldProbePorts) probeHost(host, generation) else null
                            if (result != null) {
                                if (result.streamConfirmed) {
                                    if (confirmedStream.compareAndSet(null, result)) {
                                        isScanning.set(false)
                                        runOnUiThread {
                                            if (generation != scanGeneration.get()) return@runOnUiThread
                                            stopDiscovery()
                                            etRtspUrl.setText(result.url)
                                            startStream(result.url)
                                        }
                                    }
                                } else {
                                    discoveredServer.compareAndSet(null, result)
                                }
                            }
                        } catch (_: Throwable) {
                            // Guard worker thread against unexpected network/socket exceptions
                        } finally {
                            val done = completed.incrementAndGet()
                            if (generation == scanGeneration.get() && isScanning.get()) {
                                val progressStep = if (probeRtspDirect) 12 else 32
                                if (done % progressStep == 0 || done == hosts.size) {
                                    runOnUiThread {
                                        if (generation == scanGeneration.get() && isScanning.get()) {
                                            setStatus("$statusPrefix: $done / ${hosts.size} addresses checked…")
                                        }
                                    }
                                }
                                if (done == hosts.size) {
                                    val peersCopy = synchronized(reachablePeers) { reachablePeers.toList() }
                                    runOnUiThread {
                                        if (generation != scanGeneration.get() || !isScanning.get()) return@runOnUiThread
                                        stopDiscovery()
                                        progressBar.isVisible = false
                                        onFinished(confirmedStream.get(), discoveredServer.get(), peersCopy)
                                    }
                                }
                            }
                        }
                    }
                } catch (_: Exception) {
                    break
                }
            }
        }.start()
    }

    private fun stopDiscovery() {
        isScanning.set(false)
        scanGeneration.incrementAndGet()
        runCatching { scanExecutor?.shutdownNow() }
        scanExecutor = null
    }

    private fun probeHost(host: String, generation: Int): ProbeResult? {
        val localWsPort = glassesWsServer?.localPort() ?: GlassesWebSocketServer.DEFAULT_PORT
        for (port in rtspPorts) {
            if (generation != scanGeneration.get() || !isScanning.get()) return null
            // Skip our own embedded WebSocket ingest port on localhost
            if (host == "127.0.0.1" && port == localWsPort) continue
            // Fast TCP connect check first so closed ports fail in one step
            val portOpen = try {
                Socket().use { s ->
                    s.connect(InetSocketAddress(host, port), 240)
                    true
                }
            } catch (_: Exception) {
                false
            }
            if (!portOpen) continue

            var anyRtspResponse = false
            var authRequired = false

            for (path in streamPaths) {
                if (generation != scanGeneration.get() || !isScanning.get()) return null
                val streamUrl = "rtsp://$host:$port$path"
                val describe = sendRtspRequest(streamUrl, "DESCRIBE")
                if (describe != null && describe.statusCode in 200..499) {
                    anyRtspResponse = true
                    if (describe.statusCode == 401) authRequired = true
                    if (describe.statusCode == 200 &&
                        (describe.contentType?.contains("sdp", ignoreCase = true) == true || describe.hasSdpBody)
                    ) {
                        return ProbeResult(streamUrl, streamConfirmed = true)
                    }
                }
            }

            if (!anyRtspResponse) {
                val baseOptions = sendRtspRequest("rtsp://$host:$port/live", "OPTIONS")
                    ?: sendRtspRequest("rtsp://$host:$port/", "OPTIONS")
                if (baseOptions != null && baseOptions.statusCode in 200..499) {
                    anyRtspResponse = true
                    if (baseOptions.statusCode == 401) authRequired = true
                }
            }

            if (anyRtspResponse || port == 8554 || port == 554 || port == 54673) {
                return ProbeResult(
                    url = "rtsp://$host:$port/live",
                    streamConfirmed = anyRtspResponse && !authRequired,
                    authenticationRequired = authRequired
                )
            }
        }
        return null
    }

    private fun sendRtspRequest(url: String, method: String): RtspResponse? {
        val uri = try {
            URI(url)
        } catch (_: Exception) {
            return null
        }
        val host = uri.host ?: return null
        val port = if (uri.port > 0) uri.port else 554
        return try {
            Socket().use { socket ->
                socket.tcpNoDelay = true
                socket.connect(InetSocketAddress(host, port), 300)
                socket.soTimeout = 450
                val writer = OutputStreamWriter(socket.getOutputStream(), StandardCharsets.UTF_8)
                writer.write("$method $url RTSP/1.0\r\n")
                writer.write("CSeq: 1\r\n")
                writer.write("User-Agent: INMO-Phone-Receiver/2.0\r\n")
                if (method == "DESCRIBE") writer.write("Accept: application/sdp\r\n")
                writer.write("\r\n")
                writer.flush()

                val reader = BufferedReader(InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8))
                val statusLine = reader.readLine() ?: return null
                val statusMatch = Regex("^RTSP/1\\.0\\s+(\\d{3})").find(statusLine) ?: return null
                val statusCode = statusMatch.groupValues[1].toIntOrNull() ?: return null
                var contentType: String? = null
                var hasSdpBody = false
                var headerCount = 0
                while (headerCount++ < 40) {
                    val line = reader.readLine() ?: break
                    if (line.isEmpty()) {
                        val firstBodyLine = runCatching { reader.readLine() }.getOrNull()
                        if (firstBodyLine?.startsWith("v=0") == true) {
                            hasSdpBody = true
                        }
                        break
                    }
                    if (line.startsWith("Content-Type:", ignoreCase = true)) {
                        contentType = line.substringAfter(':').trim()
                    }
                }
                RtspResponse(statusCode, contentType, hasSdpBody)
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun startStream(url: String, useTcp: Boolean = true) {
        stopDiscovery()
        stopLocalCamera()
        releasePlayer()
        activeRtspUrl = url
        videoSourceMode = VideoSourceMode.RTSP_STREAM
        navigationHudView.simulatedFeedBitmap = null
        cameraTextureView.isVisible = false
        playerView.isVisible = true
        updateUiForModeAndState()

        progressBar.isVisible = true
        setStatus("Connecting to $url (${if (useTcp) "TCP" else "UDP"})…")

        try {
            val loadControl = DefaultLoadControl.Builder()
                .setBufferDurationsMs(
                    2_500, // minBufferMs (must be >= bufferForPlaybackAfterRebufferMs)
                    5_000, // maxBufferMs (must be >= minBufferMs)
                    500,   // bufferForPlaybackMs
                    1_000  // bufferForPlaybackAfterRebufferMs
                )
                .build()

            val exoPlayer = ExoPlayer.Builder(this)
                .setLoadControl(loadControl)
                .build()
            player = exoPlayer
            playerView.player = exoPlayer

            val mediaSource = RtspMediaSource.Factory()
                .setForceUseRtpTcp(useTcp)
                .setTimeoutMs(8_000)
                .createMediaSource(MediaItem.fromUri(url))

            exoPlayer.addListener(object : Player.Listener {
                override fun onPlaybackStateChanged(playbackState: Int) {
                    when (playbackState) {
                        Player.STATE_BUFFERING -> runOnUiThread {
                            if (player === exoPlayer) {
                                streamStallCount++
                                partCLogger.recordStreamEvent("RTSP_BUFFERING_START", url)
                                progressBar.isVisible = true
                                setStatus("Buffering live stream from $url…")
                            }
                        }
                        Player.STATE_READY -> runOnUiThread {
                            if (player === exoPlayer) {
                                partCLogger.recordStreamEvent("RTSP_BUFFERING_END", url)
                                progressBar.isVisible = false
                                setStatus("Streaming live from $url — Tap 'Rec Route' or 'Navigate'!")
                            }
                        }
                        Player.STATE_ENDED -> runOnUiThread {
                            if (player === exoPlayer) {
                                progressBar.isVisible = false
                                setStatus("Stream ended.")
                            }
                        }
                        Player.STATE_IDLE -> Unit
                    }
                }

                override fun onPlayerError(error: PlaybackException) {
                    runOnUiThread {
                        if (player !== exoPlayer) return@runOnUiThread
                        val cause = error.cause?.message ?: error.message ?: "Unknown error"
                        partCLogger.recordStreamEvent("RTSP_ERROR", cause)
                        if (useTcp) {
                            setStatus("RTSP/TCP failed. Retrying $url over UDP…")
                            startStream(url, useTcp = false)
                        } else {
                            progressBar.isVisible = false
                            setStatus("Playback failed ($cause). Verify glasses RTSP server is active at $url.")
                        }
                    }
                }
            })

            exoPlayer.setMediaSource(mediaSource)
            exoPlayer.playWhenReady = true
            exoPlayer.prepare()
        } catch (e: Exception) {
            progressBar.isVisible = false
            setStatus("Failed to start RTSP stream ($url): ${e.message}")
        }
    }

    private fun releasePlayer() {
        playerView.player = null
        player?.release()
        player = null
    }

    private fun setStatus(message: String) {
        tvStatus.text = message
    }

    companion object {
        private const val LOCAL_NETWORK_PERMISSION = "android.permission.ACCESS_LOCAL_NETWORK"

        @Volatile
        private var sharedWsServer: GlassesWebSocketServer? = null

        @Volatile
        private var sharedMeshManager: MeshVpnManager? = null

        @Volatile
        private var sharedBtBridge: BluetoothWsBridgeServer? = null

        @Volatile
        private var sharedWifiDirectServer: WifiDirectMeshServer? = null

        @Volatile
        private var sharedPublicRelayServer: PublicRelayWsBridgeServer? = null

        private val NOOP_WS_LISTENER = object : GlassesWebSocketServer.Listener {
            override fun onServerStarted(port: Int) = Unit
            override fun onClientConnected(clientAddress: String) = Unit
            override fun onClientDisconnected(clientAddress: String) = Unit
            override fun onFrameReceived(seq: Int, timestampNs: Long, bitmap: Bitmap) = Unit
            override fun onTextReceived(text: String) = Unit
            override fun onServerError(error: Throwable) = Unit
        }
    }
}
