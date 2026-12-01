package com.victoragbara.imno_phone_receiver

import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Embedded userspace Tailscale (`tsnet`) Mesh VPN controller for `IMNO_Phone_Receiver`.
 *
 * Runs the statically compiled `libtsmesh.so` engine (`tailscale.com/tsnet` + `feature/androidbin`)
 * strictly inside the app's own userspace process tree (no Android `VpnService` permission popup
 * or root required). Exposes the receiver's local `GlassesWebSocketServer` onto the private
 * Tailnet (`:8080`) so smart glasses on AP-isolated public Wi-Fi (`PAL3.0`, `attwifi`, hotels)
 * can stream via WireGuard P2P or automatic HTTPS (`TCP :443`) DERP relays.
 */
class MeshVpnManager(private val context: Context) {

    data class MeshConfig(
        val enabled: Boolean = false,
        val authKey: String = "",
        val controlUrl: String = "",
        val nodeName: String = DEFAULT_PHONE_NODE_NAME,
        val peerName: String = DEFAULT_GLASSES_NODE_NAME,
        val ephemeral: Boolean = false
    )

    data class MeshStatus(
        val enabled: Boolean = false,
        val processAlive: Boolean = false,
        val backendState: String = "Stopped",
        val tailscaleIp: String = "",
        val hostname: String = "",
        val resolvedPeer: String = "",
        val peerOnline: Boolean = false,
        val peerRelay: String = "",
        val peerCurAddr: String = "",
        val transportMode: String = "",
        val activeStreams: Long = 0L,
        val totalStreams: Long = 0L,
        val bytesForwarded: Long = 0L,
        val authUrl: String = "",
        val lastError: String = ""
    ) {
        val isOnline: Boolean
            get() = enabled && processAlive && backendState.equals("Running", ignoreCase = true) && tailscaleIp.isNotBlank()

        fun shortBadge(): String {
            if (!enabled) return "Mesh:OFF"
            if (!processAlive) return "Mesh:STARTING"
            return when {
                isOnline && peerOnline && transportMode.startsWith("DERP") -> "🌐 $tailscaleIp [DERP]"
                isOnline && peerOnline -> "🌐 $tailscaleIp [P2P]"
                isOnline -> "🌐 $tailscaleIp"
                backendState == "NeedsLogin" -> "🌐 Mesh:LoginNeeded"
                else -> "🌐 Mesh:$backendState"
            }
        }
    }

    interface Listener {
        fun onMeshStatusChanged(status: MeshStatus)
    }

    @Volatile private var listener: Listener? = null
    @Volatile private var currentProcess: Process? = null
    @Volatile private var boundLocalTargetPort: Int = GlassesWebSocketServer.DEFAULT_PORT
    private val latestStatusRef = AtomicReference(MeshStatus())
    private val isStarted = AtomicBoolean(false)
    private var poller: ScheduledExecutorService? = null
    private val lock = Any()

    fun setListener(newListener: Listener?) {
        listener = newListener
        newListener?.onMeshStatusChanged(latestStatusRef.get())
    }

    fun latestStatus(): MeshStatus = latestStatusRef.get()

    fun loadConfig(): MeshConfig {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return MeshConfig(
            enabled = prefs.getBoolean(KEY_ENABLED, false),
            authKey = prefs.getString(KEY_AUTH_KEY, "") ?: "",
            controlUrl = prefs.getString(KEY_CONTROL_URL, "") ?: "",
            nodeName = (prefs.getString(KEY_NODE_NAME, DEFAULT_PHONE_NODE_NAME) ?: DEFAULT_PHONE_NODE_NAME)
                .ifBlank { DEFAULT_PHONE_NODE_NAME },
            peerName = (prefs.getString(KEY_PEER_NAME, DEFAULT_GLASSES_NODE_NAME) ?: DEFAULT_GLASSES_NODE_NAME)
                .ifBlank { DEFAULT_GLASSES_NODE_NAME },
            ephemeral = prefs.getBoolean(KEY_EPHEMERAL, false)
        )
    }

    fun saveConfig(config: MeshConfig) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_ENABLED, config.enabled)
            .putString(KEY_AUTH_KEY, config.authKey.trim())
            .putString(KEY_CONTROL_URL, config.controlUrl.trim())
            .putString(KEY_NODE_NAME, config.nodeName.trim().ifBlank { DEFAULT_PHONE_NODE_NAME })
            .putString(KEY_PEER_NAME, config.peerName.trim().ifBlank { DEFAULT_GLASSES_NODE_NAME })
            .putBoolean(KEY_EPHEMERAL, config.ephemeral)
            .apply()
    }

    /**
     * Allows automated provisioning or diagnostic scripts to configure Mesh VPN via ADB intent extras:
     * `adb shell am start -n .../.MainActivity --ez mesh_enabled true --es mesh_auth_key <key> --es mesh_control_url <url>`
     */
    fun applyIntentOverrides(intent: Intent?): Boolean {
        if (intent == null) return false
        val hasAny = intent.hasExtra("mesh_enabled") ||
            intent.hasExtra("mesh_auth_key") ||
            intent.hasExtra("mesh_control_url") ||
            intent.hasExtra("mesh_node_name") ||
            intent.hasExtra("mesh_peer_name") ||
            intent.hasExtra("mesh_reset_state")
        if (!hasAny) return false

        if (intent.getBooleanExtra("mesh_reset_state", false)) {
            resetSavedNodeState()
        }
        val prev = loadConfig()
        val updated = MeshConfig(
            enabled = if (intent.hasExtra("mesh_enabled")) intent.getBooleanExtra("mesh_enabled", prev.enabled) else prev.enabled,
            authKey = intent.getStringExtra("mesh_auth_key") ?: prev.authKey,
            controlUrl = intent.getStringExtra("mesh_control_url") ?: prev.controlUrl,
            nodeName = intent.getStringExtra("mesh_node_name") ?: prev.nodeName,
            peerName = intent.getStringExtra("mesh_peer_name") ?: prev.peerName,
            ephemeral = if (intent.hasExtra("mesh_ephemeral")) intent.getBooleanExtra("mesh_ephemeral", prev.ephemeral) else prev.ephemeral
        )
        saveConfig(updated)
        return true
    }

    fun resetSavedNodeState() {
        stop()
        runCatching {
            File(context.filesDir, STATE_DIR_NAME).deleteRecursively()
        }
    }

    fun syncWithConfig(localTargetPort: Int = boundLocalTargetPort) {
        boundLocalTargetPort = if (localTargetPort > 0) localTargetPort else GlassesWebSocketServer.DEFAULT_PORT
        val cfg = loadConfig()
        if (!cfg.enabled) {
            stop()
            return
        }
        restartProcess(cfg, boundLocalTargetPort)
    }

    fun updateLocalTargetPort(newPort: Int) {
        if (newPort <= 0 || newPort == boundLocalTargetPort) return
        boundLocalTargetPort = newPort
        val cfg = loadConfig()
        if (cfg.enabled) {
            restartProcess(cfg, newPort)
        }
    }

    private fun restartProcess(cfg: MeshConfig, localTargetPort: Int) {
        synchronized(lock) {
            stopInternalLocked()
            val binFile = File(context.applicationInfo.nativeLibraryDir, BINARY_NAME)
            if (!binFile.exists()) {
                publishStatus(
                    MeshStatus(
                        enabled = true,
                        processAlive = false,
                        backendState = "BinaryMissing",
                        lastError = "Missing ${binFile.absolutePath}"
                    )
                )
                return
            }
            runCatching { binFile.setExecutable(true) }
            val stateDir = File(context.filesDir, STATE_DIR_NAME).apply { mkdirs() }
            val dnsCsv = querySystemDnsCsv()

            val args = mutableListOf(
                binFile.absolutePath,
                "--role=receiver",
                "--state-dir=${stateDir.absolutePath}",
                "--hostname=${cfg.nodeName}",
                "--peer=${cfg.peerName}",
                "--mesh-port=8080",
                "--local-target-port=$localTargetPort",
                "--status-port=$STATUS_PORT"
            )
            if (cfg.authKey.isNotBlank()) args.add("--auth-key=${cfg.authKey}")
            if (cfg.controlUrl.isNotBlank()) args.add("--control-url=${cfg.controlUrl}")
            if (dnsCsv.isNotBlank()) args.add("--dns=$dnsCsv")
            if (cfg.ephemeral) args.add("--ephemeral")

            try {
                val pb = ProcessBuilder(args)
                    .directory(stateDir)
                    .redirectErrorStream(true)
                pb.environment()["SSL_CERT_DIR"] = "/apex/com.android.conscrypt/cacerts:/system/etc/security/cacerts"
                val proc = pb.start()
                currentProcess = proc
                isStarted.set(true)

                // Drain process stdout/stderr in background so pipe never blocks
                val drainThread = Thread({
                    runCatching {
                        BufferedReader(InputStreamReader(proc.inputStream)).useLines { lines ->
                            lines.forEach { _ -> }
                        }
                    }
                }, "MeshVpnReceiver-LogDrain")
                drainThread.isDaemon = true
                drainThread.start()

                publishStatus(
                    MeshStatus(
                        enabled = true,
                        processAlive = true,
                        backendState = "Starting",
                        hostname = cfg.nodeName
                    )
                )
                val exec = Executors.newSingleThreadScheduledExecutor()
                poller = exec
                exec.scheduleWithFixedDelay({ pollStatusOnce() }, 500L, 1_500L, TimeUnit.MILLISECONDS)
            } catch (e: Exception) {
                publishStatus(
                    MeshStatus(
                        enabled = true,
                        processAlive = false,
                        backendState = "LaunchError",
                        lastError = e.message ?: "Failed to start libtsmesh.so"
                    )
                )
            }
        }
    }

    private fun pollStatusOnce() {
        val cfg = loadConfig()
        if (!cfg.enabled) return
        val proc = currentProcess
        val alive = proc != null && runCatching { proc.exitValue(); false }.getOrElse { true }
        if (!alive) {
            publishStatus(
                MeshStatus(
                    enabled = true,
                    processAlive = false,
                    backendState = "Exited",
                    hostname = cfg.nodeName,
                    lastError = "Mesh daemon exited; restarting…"
                )
            )
            // Self-heal if child process exited unexpectedly
            restartProcess(cfg, boundLocalTargetPort)
            return
        }

        val rawJson = fetchStatusJson(STATUS_PORT) ?: return
        parseStatusJson(rawJson, enabled = true, processAlive = true)?.let { publishStatus(it) }
    }

    private fun publishStatus(status: MeshStatus) {
        val prev = latestStatusRef.getAndSet(status)
        if (prev != status) {
            listener?.onMeshStatusChanged(status)
        }
    }

    fun stop() {
        synchronized(lock) {
            stopInternalLocked()
            publishStatus(MeshStatus(enabled = false, processAlive = false, backendState = "Stopped"))
        }
    }

    private fun stopInternalLocked() {
        isStarted.set(false)
        runCatching { poller?.shutdownNow() }
        poller = null
        val proc = currentProcess
        currentProcess = null
        if (proc != null) {
            runCatching { proc.destroy() }
            runCatching {
                if (!proc.waitFor(400, TimeUnit.MILLISECONDS)) {
                    proc.destroyForcibly()
                }
            }
        }
    }

    private fun querySystemDnsCsv(): String {
        return runCatching {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return@runCatching ""
            val active = cm.activeNetwork ?: return@runCatching ""
            val lp = cm.getLinkProperties(active) ?: return@runCatching ""
            lp.dnsServers.mapNotNull { it.hostAddress }.filter { !it.contains("%") }.joinToString(",")
        }.getOrDefault("")
    }

    companion object {
        private const val PREFS_NAME = "imno_mesh_prefs"
        private const val KEY_ENABLED = "mesh_enabled"
        private const val KEY_AUTH_KEY = "mesh_auth_key"
        private const val KEY_CONTROL_URL = "mesh_control_url"
        private const val KEY_NODE_NAME = "mesh_node_name"
        private const val KEY_PEER_NAME = "mesh_peer_name"
        private const val KEY_EPHEMERAL = "mesh_ephemeral"

        private const val BINARY_NAME = "libtsmesh.so"
        private const val STATE_DIR_NAME = "tsmesh_receiver"
        const val STATUS_PORT = 18091
        const val DEFAULT_PHONE_NODE_NAME = "imno-phone"
        const val DEFAULT_GLASSES_NODE_NAME = "imno-glasses"

        internal fun fetchStatusJson(port: Int): String? {
            return runCatching {
                val conn = (URL("http://127.0.0.1:$port/status").openConnection() as HttpURLConnection).apply {
                    connectTimeout = 800
                    readTimeout = 800
                    requestMethod = "GET"
                }
                try {
                    if (conn.responseCode != 200) return null
                    conn.inputStream.bufferedReader().use { it.readText() }
                } finally {
                    conn.disconnect()
                }
            }.getOrNull()
        }

        internal fun parseStatusJson(rawJson: String, enabled: Boolean, processAlive: Boolean): MeshStatus? {
            val trimmed = rawJson.trim()
            if (!trimmed.startsWith("{")) return null
            fun strField(key: String, defaultVal: String = ""): String =
                Regex(""""$key"\s*:\s*"([^"]*)"""").find(trimmed)?.groupValues?.getOrNull(1) ?: defaultVal
            fun boolField(key: String): Boolean =
                Regex(""""$key"\s*:\s*(true|false)""").find(trimmed)?.groupValues?.getOrNull(1) == "true"
            fun longField(key: String): Long =
                Regex(""""$key"\s*:\s*(-?\d+)""").find(trimmed)?.groupValues?.getOrNull(1)?.toLongOrNull() ?: 0L

            return MeshStatus(
                enabled = enabled,
                processAlive = processAlive,
                backendState = strField("backendState", "Unknown"),
                tailscaleIp = strField("tailscaleIp"),
                hostname = strField("hostname"),
                resolvedPeer = strField("resolvedPeer"),
                peerOnline = boolField("peerOnline"),
                peerRelay = strField("peerRelay"),
                peerCurAddr = strField("peerCurAddr"),
                transportMode = strField("transportMode"),
                activeStreams = longField("activeStreams"),
                totalStreams = longField("totalStreams"),
                bytesForwarded = longField("bytesForwarded"),
                authUrl = strField("authUrl"),
                lastError = strField("lastError")
            )
        }
    }
}
