package com.victoragbara.imno_phone_receiver

import android.Manifest
import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Zero-configuration Wi-Fi Direct (P2P) Mesh Group Owner for `IMNO_Phone_Receiver`.
 *
 * Creates an autonomous Wi-Fi Direct group (`DIRECT-IM-IMNO`, IP `192.168.49.1`) that runs
 * concurrently alongside the phone's existing public Wi-Fi (`attwifi`, `PAL3.0`, `eduroam`)
 * or cellular connection—requiring ZERO Tailscale accounts, ZERO auth keys, and ZERO control URLs.
 *
 * Smart glasses blocked by public Wi-Fi AP isolation automatically discover and join this
 * peer-to-peer Wi-Fi link and stream full-speed video straight to `ws://192.168.49.1:8080/ingest`.
 */
class WifiDirectMeshServer(private val context: Context) {

    data class DirectMeshState(
        val enabled: Boolean = true,
        val active: Boolean = false,
        val ssid: String = "",
        val ownerIp: String = "",
        val clientCount: Int = 0,
        val statusText: String = "P2P: Idle"
    ) {
        fun shortBadge(): String = when {
            !enabled -> "P2P:OFF"
            active && clientCount > 0 -> "📡 P2P($clientCount)"
            active -> "📡 P2P Ready"
            statusText.contains("Permission", ignoreCase = true) -> "📡 P2P Perm?"
            else -> "📡 $statusText"
        }
    }

    interface Listener {
        fun onDirectMeshStateChanged(state: DirectMeshState)
    }

    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    @Volatile private var listener: Listener? = null
    private val latestStateRef = AtomicReference(DirectMeshState(enabled = isEnabled()))
    private val isStarted = AtomicBoolean(false)

    private var p2pManager: WifiP2pManager? = null
    private var p2pChannel: WifiP2pManager.Channel? = null
    private var p2pReceiver: BroadcastReceiver? = null
    private var retryRunnable: Runnable? = null

    fun setListener(newListener: Listener?) {
        listener = newListener
        newListener?.onDirectMeshStateChanged(latestStateRef.get())
    }

    fun latestState(): DirectMeshState = latestStateRef.get()

    fun isEnabled(): Boolean {
        return appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_ENABLED, true)
    }

    fun setEnabled(enabled: Boolean) {
        appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_ENABLED, enabled)
            .apply()
        if (enabled) {
            start()
        } else {
            stop()
        }
    }

    fun applyIntentOverrides(intent: Intent?): Boolean {
        if (intent == null || !intent.hasExtra("wifi_direct_mesh_enabled")) return false
        setEnabled(intent.getBooleanExtra("wifi_direct_mesh_enabled", true))
        return true
    }

    fun hasRequiredPermission(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(appContext, Manifest.permission.NEARBY_WIFI_DEVICES) == PackageManager.PERMISSION_GRANTED
        } else {
            ContextCompat.checkSelfPermission(appContext, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        }
    }

    fun requiredPermissionName(): String {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            Manifest.permission.NEARBY_WIFI_DEVICES
        } else {
            Manifest.permission.ACCESS_FINE_LOCATION
        }
    }

    @SuppressLint("MissingPermission")
    fun start() {
        if (!isEnabled()) {
            publishState(DirectMeshState(enabled = false, active = false, statusText = "P2P: Off"))
            return
        }
        if (!hasRequiredPermission()) {
            publishState(DirectMeshState(enabled = true, active = false, statusText = "Permission needed"))
            return
        }
        val mgr = appContext.getSystemService(Context.WIFI_P2P_SERVICE) as? WifiP2pManager
        if (mgr == null) {
            publishState(DirectMeshState(enabled = true, active = false, statusText = "Unsupported"))
            return
        }

        if (!isStarted.compareAndSet(false, true)) {
            refreshGroupInfo()
            return
        }

        p2pManager = mgr
        val channel = mgr.initialize(appContext, Looper.getMainLooper()) {
            if (isStarted.get()) {
                publishState(DirectMeshState(enabled = true, active = false, statusText = "Reconnecting…"))
                scheduleRetryCreate(2_000L)
            }
        }
        p2pChannel = channel
        registerBroadcastReceiver()

        publishState(DirectMeshState(enabled = true, active = false, statusText = "Starting…"))
        ensureAutonomousGroup(mgr, channel)
    }

    @SuppressLint("MissingPermission")
    private fun ensureAutonomousGroup(mgr: WifiP2pManager, channel: WifiP2pManager.Channel) {
        if (!isStarted.get() || !hasRequiredPermission()) return
        runCatching {
            mgr.requestGroupInfo(channel) { existingGroup ->
                if (!isStarted.get()) return@requestGroupInfo
                if (existingGroup != null && existingGroup.isGroupOwner && existingGroup.networkName == MESH_SSID) {
                    refreshGroupInfo()
                    return@requestGroupInfo
                }
                if (existingGroup != null) {
                    mgr.removeGroup(channel, object : WifiP2pManager.ActionListener {
                        override fun onSuccess() {
                            mainHandler.postDelayed({ createDeterministicGroup(mgr, channel) }, 400L)
                        }
                        override fun onFailure(reason: Int) {
                            mainHandler.postDelayed({ createDeterministicGroup(mgr, channel) }, 400L)
                        }
                    })
                } else {
                    createDeterministicGroup(mgr, channel)
                }
            }
        }.onFailure {
            publishState(DirectMeshState(enabled = true, active = false, statusText = "Init error"))
        }
    }

    @SuppressLint("MissingPermission")
    private fun createDeterministicGroup(mgr: WifiP2pManager, channel: WifiP2pManager.Channel) {
        if (!isStarted.get() || !hasRequiredPermission()) return
        val listener = object : WifiP2pManager.ActionListener {
            override fun onSuccess() {
                mainHandler.postDelayed({ refreshGroupInfo() }, 500L)
            }

            override fun onFailure(reason: Int) {
                if (!isStarted.get()) return
                val label = when (reason) {
                    WifiP2pManager.BUSY -> "Busy (retrying)"
                    WifiP2pManager.P2P_UNSUPPORTED -> "Unsupported"
                    else -> "Retry ($reason)"
                }
                publishState(DirectMeshState(enabled = true, active = false, statusText = label))
                if (reason != WifiP2pManager.P2P_UNSUPPORTED) {
                    scheduleRetryCreate(3_500L)
                }
            }
        }
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val cfg = WifiP2pConfig.Builder()
                    .setNetworkName(MESH_SSID)
                    .setPassphrase(MESH_PASSPHRASE)
                    .enablePersistentMode(false)
                    .build()
                mgr.createGroup(channel, cfg, listener)
            } else {
                mgr.createGroup(channel, listener)
            }
        }.onFailure {
            publishState(DirectMeshState(enabled = true, active = false, statusText = "Start failed"))
        }
    }

    @SuppressLint("MissingPermission")
    fun refreshGroupInfo() {
        val mgr = p2pManager ?: return
        val ch = p2pChannel ?: return
        if (!isStarted.get() || !hasRequiredPermission()) return
        runCatching {
            mgr.requestConnectionInfo(ch) { connInfo ->
                val ownerIp = connInfo?.groupOwnerAddress?.hostAddress ?: GROUP_OWNER_IP
                mgr.requestGroupInfo(ch) { group ->
                    if (!isStarted.get()) return@requestGroupInfo
                    if (group != null && group.isGroupOwner) {
                        val clients = group.clientList?.size ?: 0
                        val ssid = group.networkName.orEmpty().ifBlank { MESH_SSID }
                        publishState(
                            DirectMeshState(
                                enabled = true,
                                active = true,
                                ssid = ssid,
                                ownerIp = ownerIp,
                                clientCount = clients,
                                statusText = if (clients > 0) "Active ($clients connected)" else "Active ($ssid)"
                            )
                        )
                    } else if (connInfo?.groupFormed == true) {
                        publishState(
                            DirectMeshState(
                                enabled = true,
                                active = true,
                                ssid = MESH_SSID,
                                ownerIp = ownerIp,
                                clientCount = 0,
                                statusText = "Active ($ownerIp)"
                            )
                        )
                    }
                }
            }
        }
    }

    private fun scheduleRetryCreate(delayMs: Long) {
        retryRunnable?.let { mainHandler.removeCallbacks(it) }
        val r = Runnable {
            val mgr = p2pManager ?: return@Runnable
            val ch = p2pChannel ?: return@Runnable
            if (isStarted.get()) {
                ensureAutonomousGroup(mgr, ch)
            }
        }
        retryRunnable = r
        mainHandler.postDelayed(r, delayMs)
    }

    private fun registerBroadcastReceiver() {
        if (p2pReceiver != null) return
        val filter = IntentFilter().apply {
            addAction(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION)
            addAction(WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION)
        }
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                if (!isStarted.get()) return
                when (intent?.action) {
                    WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION -> refreshGroupInfo()
                    WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION -> {
                        val state = intent.getIntExtra(WifiP2pManager.EXTRA_WIFI_STATE, -1)
                        if (state == WifiP2pManager.WIFI_P2P_STATE_ENABLED) {
                            val mgr = p2pManager
                            val ch = p2pChannel
                            if (mgr != null && ch != null && !latestStateRef.get().active) {
                                ensureAutonomousGroup(mgr, ch)
                            }
                        }
                    }
                }
            }
        }
        p2pReceiver = receiver
        runCatching {
            ContextCompat.registerReceiver(appContext, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        }
    }

    fun stop() {
        isStarted.set(false)
        retryRunnable?.let { mainHandler.removeCallbacks(it) }
        retryRunnable = null
        p2pReceiver?.let { r -> runCatching { appContext.unregisterReceiver(r) } }
        p2pReceiver = null
        val mgr = p2pManager
        val ch = p2pChannel
        p2pManager = null
        p2pChannel = null
        if (mgr != null && ch != null) {
            runCatching { mgr.removeGroup(ch, null) }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                runCatching { ch.close() }
            }
        }
        publishState(
            DirectMeshState(
                enabled = isEnabled(),
                active = false,
                statusText = if (isEnabled()) "P2P: Stopped" else "P2P: Off"
            )
        )
    }

    private fun publishState(state: DirectMeshState) {
        val prev = latestStateRef.getAndSet(state)
        if (prev != state) {
            listener?.onDirectMeshStateChanged(state)
        }
    }

    companion object {
        private const val PREFS_NAME = "imno_wifi_direct_prefs"
        private const val KEY_ENABLED = "wifi_direct_mesh_enabled"

        /** Strictly conforms to Android WifiP2pConfig `^DIRECT-[a-zA-Z0-9]{2}-.*$` requirement. */
        const val MESH_SSID = "DIRECT-IM-IMNO"
        const val MESH_PASSPHRASE = "imnomesh2026"
        const val GROUP_OWNER_IP = "192.168.49.1"

        internal fun isValidAndroidDirectSsid(ssid: String): Boolean =
            Regex("^DIRECT-[A-Za-z0-9]{2}-.{1,22}$").matches(ssid)
    }
}
