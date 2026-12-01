package com.victoragbara.imno_glasses_streamer

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiConfiguration
import android.net.wifi.WifiManager
import android.net.wifi.WifiNetworkSpecifier
import android.os.Build
import androidx.core.content.ContextCompat
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Zero-configuration Wi-Fi Direct (P2P) Mesh Client for INMO Air2 Smart Glasses.
 *
 * When AP-isolated public Wi-Fi (`attwifi`, `PAL3.0`, `eduroam`) blocks direct LAN traffic
 * between the glasses and the phone, this client automatically detects and joins the phone's
 * Wi-Fi Direct autonomous group (`DIRECT-IM-IMNO`, IP `192.168.49.1`)—requiring ZERO Tailscale
 * accounts, ZERO auth keys, and ZERO control URLs while delivering full Wi-Fi video throughput.
 */
class WifiDirectMeshClient(private val context: Context) {

    private val appContext = context.applicationContext
    private val addedLegacyNetId = AtomicInteger(-1)
    private val boundNetworkCallback = AtomicReference<ConnectivityManager.NetworkCallback?>(null)
    @Volatile private var lastScanTimeMs: Long = 0L

    fun isEnabled(): Boolean {
        return appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_ENABLED, true)
    }

    fun setEnabled(enabled: Boolean) {
        appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_ENABLED, enabled)
            .apply()
        if (!enabled) {
            releaseMeshNetwork()
        }
    }

    fun applyIntentOverrides(intent: Intent?): Boolean {
        if (intent == null || !intent.hasExtra("wifi_direct_mesh_enabled")) return false
        setEnabled(intent.getBooleanExtra("wifi_direct_mesh_enabled", true))
        return true
    }

    /**
     * Attempts to connect to the phone's zero-config Wi-Fi Direct Mesh group (`DIRECT-IM-IMNO`)
     * and verify the receiver's `/discover` endpoint on `192.168.49.1`.
     *
     * Returns `(wsUrl, port)` if the phone receiver is reached over Wi-Fi Direct Mesh, or `null`
     * if the group is not broadcasting or cannot be reached (restoring normal Wi-Fi cleanly).
     */
    fun tryConnectToPhoneMesh(
        candidatePorts: List<Int>,
        isCancelled: () -> Boolean,
        onStatus: (String) -> Unit
    ): Pair<String, Int>? {
        if (!isEnabled() || isCancelled()) return null
        val ports = candidatePorts.ifEmpty { listOf(PhoneReceiverFinder.DEFAULT_WS_PORT) }

        // 1. Fast check: already joined to DIRECT-IM-IMNO or 192.168.49.1 is already reachable
        probeGroupOwner(ports, timeoutMs = 600)?.let { return it }
        if (isCancelled()) return null

        val wifiManager = appContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return null
        if (!wifiManager.isWifiEnabled) return null

        // 2. Check if already associated with DIRECT-IM-IMNO
        val currentSsid = getCurrentSsid(wifiManager)
        if (currentSsid == MESH_SSID) {
            return waitForGroupOwner(ports, maxWaitMs = 4_000L, isCancelled = isCancelled)
        }

        // 3. Scan to verify DIRECT-IM-IMNO is actively broadcasting before switching Wi-Fi
        onStatus("Public Wi-Fi isolated — scanning for phone Wi-Fi Direct Mesh ($MESH_SSID)…")
        val foundInScan = scanForMeshSsid(wifiManager, isCancelled)
        if (!foundInScan) {
            return null
        }
        if (isCancelled()) return null

        onStatus("Joining phone Wi-Fi Direct Mesh ($MESH_SSID)…")
        return if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            joinLegacyAndroidWifiDirect(wifiManager, ports, isCancelled)
        } else {
            joinModernAndroidWifiDirect(ports, isCancelled)
        }
    }

    @Suppress("DEPRECATION")
    @SuppressLint("MissingPermission")
    private fun scanForMeshSsid(wifiManager: WifiManager, isCancelled: () -> Boolean): Boolean {
        val hasLocPerm = ContextCompat.checkSelfPermission(appContext, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
            ContextCompat.checkSelfPermission(appContext, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        if (!hasLocPerm && Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            // Without location permission on Android 9, scanResults may be empty; still allow joining
            // if the user hasn't denied mesh so zero-config works out of the box.
            return true
        }

        val now = System.currentTimeMillis()
        if (now - lastScanTimeMs > 3_000L) {
            lastScanTimeMs = now
            runCatching { wifiManager.startScan() }
        }

        val deadline = System.currentTimeMillis() + 2_600L
        var sawAnyScanResults = false
        while (!isCancelled() && System.currentTimeMillis() < deadline) {
            val results = runCatching { wifiManager.scanResults }.getOrNull().orEmpty()
            if (results.isNotEmpty()) {
                sawAnyScanResults = true
                if (results.any { normalizeSsid(it.SSID) == MESH_SSID }) {
                    return true
                }
            }
            runCatching { Thread.sleep(320L) }
        }
        // If the OS returned scan results and DIRECT-IM-IMNO was NOT among them, don't disturb current Wi-Fi.
        return !sawAnyScanResults
    }

    @Suppress("DEPRECATION")
    @SuppressLint("MissingPermission")
    private fun joinLegacyAndroidWifiDirect(
        wifiManager: WifiManager,
        ports: List<Int>,
        isCancelled: () -> Boolean
    ): Pair<String, Int>? {
        val quotedSsid = "\"$MESH_SSID\""
        val existingId = runCatching {
            wifiManager.configuredNetworks?.firstOrNull { it.SSID == quotedSsid }?.networkId
        }.getOrNull()

        val netId = if (existingId != null && existingId >= 0) {
            existingId
        } else {
            val wc = WifiConfiguration().apply {
                SSID = quotedSsid
                preSharedKey = "\"$MESH_PASSPHRASE\""
                allowedKeyManagement.set(WifiConfiguration.KeyMgmt.WPA_PSK)
                priority = 999
            }
            runCatching { wifiManager.addNetwork(wc) }.getOrDefault(-1)
        }
        if (netId < 0) return null
        addedLegacyNetId.set(netId)

        runCatching {
            wifiManager.disconnect()
            wifiManager.enableNetwork(netId, true)
            wifiManager.reconnect()
        }

        val found = waitForGroupOwner(ports, maxWaitMs = 11_000L, isCancelled = isCancelled)
        if (found == null && !isCancelled()) {
            // Only restore original Wi-Fi if we genuinely timed out (NOT if parallel UDP/mDNS already found 192.168.49.1!)
            runCatching {
                wifiManager.disableNetwork(netId)
                wifiManager.reconnect()
            }
        }
        return found
    }

    @SuppressLint("MissingPermission")
    private fun joinModernAndroidWifiDirect(
        ports: List<Int>,
        isCancelled: () -> Boolean
    ): Pair<String, Int>? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
        val cm = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return null
        releaseModernCallback(cm)

        val specifier = WifiNetworkSpecifier.Builder()
            .setSsid(MESH_SSID)
            .setWpa2Passphrase(MESH_PASSPHRASE)
            .build()
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .setNetworkSpecifier(specifier)
            .build()

        val readyLatch = CountDownLatch(1)
        val connectedNet = AtomicReference<Network?>(null)
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                connectedNet.set(network)
                runCatching { cm.bindProcessToNetwork(network) }
                readyLatch.countDown()
            }

            override fun onUnavailable() {
                readyLatch.countDown()
            }

            override fun onLost(network: Network) {
                if (connectedNet.get() === network) {
                    runCatching { cm.bindProcessToNetwork(null) }
                }
            }
        }
        boundNetworkCallback.set(cb)
        runCatching { cm.requestNetwork(request, cb, 10_000) }.onFailure { return null }

        runCatching { readyLatch.await(10_500L, TimeUnit.MILLISECONDS) }
        if (connectedNet.get() == null) {
            releaseModernCallback(cm)
            return null
        }
        if (isCancelled()) return null

        val found = waitForGroupOwner(ports, maxWaitMs = 5_000L, isCancelled = isCancelled)
        if (found == null && !isCancelled()) {
            releaseModernCallback(cm)
        }
        return found
    }

    private fun waitForGroupOwner(
        ports: List<Int>,
        maxWaitMs: Long,
        isCancelled: () -> Boolean
    ): Pair<String, Int>? {
        val fastPorts = ports.take(2).ifEmpty { listOf(PhoneReceiverFinder.DEFAULT_WS_PORT) }
        val deadline = System.currentTimeMillis() + maxWaitMs
        while (!isCancelled() && System.currentTimeMillis() < deadline) {
            probeGroupOwner(fastPorts, timeoutMs = 450)?.let { return it }
            runCatching { Thread.sleep(250L) }
        }
        return null
    }

    private fun probeGroupOwner(ports: List<Int>, timeoutMs: Int): Pair<String, Int>? {
        for (port in ports) {
            val url = PhoneReceiverFinder.verifyHttpDiscover(GROUP_OWNER_IP, port, timeoutMs = timeoutMs)
            if (url != null) {
                return url to port
            }
        }
        return null
    }

    @Suppress("DEPRECATION")
    @SuppressLint("MissingPermission")
    private fun getCurrentSsid(wifiManager: WifiManager): String {
        return runCatching {
            normalizeSsid(wifiManager.connectionInfo?.ssid)
        }.getOrDefault("")
    }

    @Suppress("DEPRECATION")
    @SuppressLint("MissingPermission")
    fun releaseMeshNetwork() {
        val cm = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        if (cm != null) {
            releaseModernCallback(cm)
        }
        val netId = addedLegacyNetId.getAndSet(-1)
        if (netId >= 0 && Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            val wm = appContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return
            runCatching {
                wm.disableNetwork(netId)
                wm.removeNetwork(netId)
                wm.reconnect()
            }
        }
    }

    private fun releaseModernCallback(cm: ConnectivityManager) {
        val prev = boundNetworkCallback.getAndSet(null)
        if (prev != null) {
            runCatching { cm.bindProcessToNetwork(null) }
            runCatching { cm.unregisterNetworkCallback(prev) }
        }
    }

    companion object {
        private const val PREFS_NAME = "imno_glasses_wifi_direct_prefs"
        private const val KEY_ENABLED = "wifi_direct_mesh_enabled"

        const val MESH_SSID = "DIRECT-IM-IMNO"
        const val MESH_PASSPHRASE = "imnomesh2026"
        const val GROUP_OWNER_IP = "192.168.49.1"

        internal fun normalizeSsid(raw: String?): String =
            raw.orEmpty().trim().removePrefix("\"").removeSuffix("\"")
    }
}
