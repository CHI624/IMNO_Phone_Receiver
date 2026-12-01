package com.victoragbara.imno_phone_receiver

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Dynamic local-network & hotspot discovery manager for pairing the phone receiver with
 * INMO Air2 smart glasses across changing Personal Hotspot (`wlan2`/`ap0`/`swlan0`) and Wi-Fi subnets.
 *
 * Capabilities:
 * 1. Watches network / SoftAP hotspot changes and immediately emits updated local ingest IPs.
 * 2. Advertises the phone WebSocket ingest service via Android NSD (mDNS `_imno-glasses._tcp.`)
 *    and browses for glasses RTSP / stream services (`_rtsp._tcp.`, `_imno-glasses._tcp.`).
 * 3. Runs a lightweight UDP discovery responder & broadcast beacon (port 8081) matching each
 *    reply IP to the peer's subnet so glasses on Hotspot or Wi-Fi auto-resolve `ws://<ip>:8080/ingest`.
 */
class GlassesNetworkDiscovery(
    private val context: Context,
    private val listener: Listener
) {

    enum class InterfaceRole { HOTSPOT, WIFI, ETHERNET, OTHER }

    data class LocalInterfaceInfo(
        val name: String,
        val ip: String,
        val prefixLength: Int,
        val broadcastIp: String?,
        val role: InterfaceRole
    )

    data class LocalNetworkSnapshot(
        val interfaces: List<LocalInterfaceInfo>,
        val preferredIp: String?,
        val preferredRole: InterfaceRole?
    ) {
        val signature: String
            get() = interfaces.sortedBy { "${it.name}:${it.ip}" }
                .joinToString("|") { "${it.role.name}:${it.name}:${it.ip}/${it.prefixLength}" }
    }

    data class DiscoveredEndpoint(
        val host: String,
        val url: String,
        val source: String
    )

    interface Listener {
        fun onNetworkSnapshotChanged(snapshot: LocalNetworkSnapshot)
        fun onGlassesEndpointDiscovered(endpoint: DiscoveredEndpoint)
        fun onPeerPingObserved(peerIp: String)
    }

    private val isRunning = AtomicBoolean(false)
    private val currentWsPort = AtomicInteger(GlassesWebSocketServer.DEFAULT_PORT)
    private val lastSnapshotRef = AtomicReference<LocalNetworkSnapshot?>(null)

    private var udpSocket: DatagramSocket? = null
    private var udpThread: Thread? = null
    private var monitorExecutor: ScheduledExecutorService? = null
    private var multicastLock: WifiManager.MulticastLock? = null

    private var connectivityManager: ConnectivityManager? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    private var nsdManager: NsdManager? = null
    private var registrationListener: NsdManager.RegistrationListener? = null
    private val discoveryListeners = mutableListOf<NsdManager.DiscoveryListener>()

    fun start(wsPort: Int = GlassesWebSocketServer.DEFAULT_PORT) {
        currentWsPort.set(wsPort)
        if (!isRunning.compareAndSet(false, true)) {
            refreshAndBroadcast()
            return
        }

        acquireMulticastLock()
        registerNetworkCallback()
        startUdpDiscoveryListener()
        startMonitorLoop()
        refreshAndBroadcast()
    }

    fun stop() {
        if (!isRunning.compareAndSet(true, false)) return
        unregisterNetworkCallback()
        stopNsd()
        runCatching { monitorExecutor?.shutdownNow() }
        monitorExecutor = null
        runCatching { udpSocket?.close() }
        udpSocket = null
        runCatching { udpThread?.interrupt() }
        udpThread = null
        releaseMulticastLock()
    }

    fun updateWsPort(wsPort: Int) {
        if (wsPort <= 0) return
        val prevPort = currentWsPort.getAndSet(wsPort)
        if (!isRunning.get()) return
        if (prevPort != wsPort || registrationListener == null) {
            val snapshot = lastSnapshotRef.get() ?: collectNetworkSnapshot(context)
            lastSnapshotRef.set(snapshot)
            restartNsd(snapshot)
            sendUdpAnnounceAsync(snapshot, targetPeerIp = null)
        }
    }

    fun snapshotNow(): LocalNetworkSnapshot {
        val snapshot = collectNetworkSnapshot(context)
        lastSnapshotRef.set(snapshot)
        return snapshot
    }

    /**
     * Re-evaluates active Hotspot/Wi-Fi interfaces, updates NSD registration if the preferred
     * address changed, and broadcasts a UDP presence invite across all local subnets.
     */
    fun refreshAndBroadcast(targetPeerIp: String? = null) {
        val prevSig = lastSnapshotRef.get()?.signature
        val snapshot = collectNetworkSnapshot(context)
        val changed = prevSig != snapshot.signature
        lastSnapshotRef.set(snapshot)

        if (changed) {
            listener.onNetworkSnapshotChanged(snapshot)
        }

        if (isRunning.get()) {
            if (changed || registrationListener == null) {
                restartNsd(snapshot)
            }
            sendUdpAnnounceAsync(snapshot, targetPeerIp)
        }
    }

    private fun startMonitorLoop() {
        val exec = Executors.newSingleThreadScheduledExecutor()
        monitorExecutor = exec
        exec.scheduleWithFixedDelay(
            {
                if (!isRunning.get()) return@scheduleWithFixedDelay
                val prevSig = lastSnapshotRef.get()?.signature
                val snapshot = collectNetworkSnapshot(context)
                if (snapshot.signature != prevSig) {
                    lastSnapshotRef.set(snapshot)
                    listener.onNetworkSnapshotChanged(snapshot)
                    restartNsd(snapshot)
                    sendUdpAnnounceInternal(snapshot, targetPeerIp = null)
                } else if (snapshot.preferredIp != null) {
                    // Periodic lightweight UDP presence beacon so glasses waking up or roaming
                    // discover the receiver immediately even when router drops inbound probes
                    sendUdpAnnounceInternal(snapshot, targetPeerIp = null)
                }
            },
            2000L,
            2500L,
            TimeUnit.MILLISECONDS
        )
    }

    private fun acquireMulticastLock() {
        runCatching {
            val wifiManager = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            val lock = wifiManager?.createMulticastLock("IMNO-Glasses-Discovery")?.apply {
                setReferenceCounted(false)
                acquire()
            }
            multicastLock = lock
        }
    }

    private fun releaseMulticastLock() {
        runCatching {
            if (multicastLock?.isHeld == true) {
                multicastLock?.release()
            }
        }
        multicastLock = null
    }

    private fun registerNetworkCallback() {
        runCatching {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
            connectivityManager = cm
            val request = NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .addTransportType(NetworkCapabilities.TRANSPORT_ETHERNET)
                .build()
            val cb = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) = refreshAndBroadcast()
                override fun onLinkPropertiesChanged(network: Network, linkProperties: android.net.LinkProperties) =
                    refreshAndBroadcast()

                override fun onLost(network: Network) = refreshAndBroadcast()
            }
            networkCallback = cb
            cm.registerNetworkCallback(request, cb)
        }
    }

    private fun unregisterNetworkCallback() {
        runCatching {
            val cb = networkCallback ?: return
            connectivityManager?.unregisterNetworkCallback(cb)
        }
        networkCallback = null
    }

    private fun restartNsd(snapshot: LocalNetworkSnapshot) {
        stopNsd()
        if (!isRunning.get() || snapshot.preferredIp == null) return

        runCatching {
            val manager = (context.getSystemService(Context.NSD_SERVICE) as? NsdManager) ?: return
            nsdManager = manager

            val wsPort = currentWsPort.get()
            val serviceInfo = NsdServiceInfo().apply {
                serviceName = SERVICE_NAME
                serviceType = NSD_GLASSES_WS_TYPE
                port = wsPort
                setAttribute("wsPath", "/ingest")
                setAttribute("wsPort", wsPort.toString())
                setAttribute("ip", snapshot.preferredIp)
            }
            val regListener = object : NsdManager.RegistrationListener {
                override fun onServiceRegistered(info: NsdServiceInfo) = Unit
                override fun onRegistrationFailed(info: NsdServiceInfo, errorCode: Int) = Unit
                override fun onServiceUnregistered(info: NsdServiceInfo) = Unit
                override fun onUnregistrationFailed(info: NsdServiceInfo, errorCode: Int) = Unit
            }
            registrationListener = regListener
            manager.registerService(serviceInfo, NsdManager.PROTOCOL_DNS_SD, regListener)

            for (browseType in listOf(NSD_RTSP_TYPE, NSD_GLASSES_WS_TYPE)) {
                val discListener = createDiscoveryListener(manager, browseType)
                synchronized(discoveryListeners) {
                    discoveryListeners.add(discListener)
                }
                manager.discoverServices(browseType, NsdManager.PROTOCOL_DNS_SD, discListener)
            }
        }
    }

    private fun createDiscoveryListener(
        manager: NsdManager,
        serviceType: String
    ): NsdManager.DiscoveryListener {
        return object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(regType: String) = Unit
            override fun onDiscoveryStopped(serviceType: String) = Unit
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                runCatching { manager.stopServiceDiscovery(this) }
            }

            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) = Unit

            override fun onServiceLost(serviceInfo: NsdServiceInfo) = Unit

            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                if (!isRunning.get()) return
                // Skip our own receiver advertisement
                if (serviceInfo.serviceName.startsWith(SERVICE_NAME, ignoreCase = true)) return

                @Suppress("DEPRECATION")
                runCatching {
                    manager.resolveService(
                        serviceInfo,
                        object : NsdManager.ResolveListener {
                            override fun onResolveFailed(info: NsdServiceInfo, errorCode: Int) = Unit

                            override fun onServiceResolved(resolved: NsdServiceInfo) {
                                @Suppress("DEPRECATION")
                                val host = resolved.host?.hostAddress ?: return
                                val port = resolved.port
                                if (port <= 0) return
                                val snapshot = lastSnapshotRef.get() ?: collectNetworkSnapshot(context)
                                if (snapshot.interfaces.any { it.ip == host }) return

                                val url = if (serviceType == NSD_RTSP_TYPE) {
                                    "rtsp://$host:$port/live"
                                } else {
                                    "ws://$host:$port/ingest"
                                }
                                listener.onGlassesEndpointDiscovered(
                                    DiscoveredEndpoint(host = host, url = url, source = "mDNS($serviceType)")
                                )
                            }
                        }
                    )
                }
            }
        }
    }

    private fun stopNsd() {
        val manager = nsdManager ?: return
        registrationListener?.let { reg ->
            runCatching { manager.unregisterService(reg) }
        }
        registrationListener = null
        synchronized(discoveryListeners) {
            for (dl in discoveryListeners) {
                runCatching { manager.stopServiceDiscovery(dl) }
            }
            discoveryListeners.clear()
        }
    }

    private fun startUdpDiscoveryListener() {
        val thread = Thread({
            var sock: DatagramSocket? = null
            try {
                sock = DatagramSocket(null).apply {
                    reuseAddress = true
                    broadcast = true
                    soTimeout = 2000
                    bind(InetSocketAddress("0.0.0.0", DISCOVERY_UDP_PORT))
                }
                udpSocket = sock
                val buffer = ByteArray(1024)
                while (isRunning.get() && !sock.isClosed) {
                    try {
                        val packet = DatagramPacket(buffer, buffer.size)
                        sock.receive(packet)
                        val senderIp = packet.address?.hostAddress ?: continue
                        val snapshot = lastSnapshotRef.get() ?: snapshotNow()
                        if (snapshot.interfaces.any { it.ip == senderIp }) continue

                        val msg = String(packet.data, 0, packet.length, Charsets.UTF_8).trim()
                        if (isDiscoveryProbePacket(msg)) {
                            listener.onPeerPingObserved(senderIp)
                            val bestIp = chooseBestIpForPeer(senderIp, snapshot.interfaces, snapshot.preferredIp)
                            if (bestIp != null) {
                                val wsPort = currentWsPort.get()
                                val reply = buildDiscoveryPayloadJson(
                                    wsUrl = "ws://$bestIp:$wsPort/ingest",
                                    wsPort = wsPort
                                ).toByteArray(Charsets.UTF_8)
                                sock.send(DatagramPacket(reply, reply.size, packet.address, packet.port))
                            }
                        } else {
                            parseAnnouncedEndpointUrl(msg, senderIp)?.let { endpoint ->
                                listener.onGlassesEndpointDiscovered(endpoint)
                            }
                        }
                    } catch (_: java.net.SocketTimeoutException) {
                        // Normal wake cycle to check isRunning
                    } catch (_: Exception) {
                        if (!isRunning.get()) break
                    }
                }
            } catch (_: Exception) {
                // UDP port unavailable; NSD & TCP subnet probing still remain active
            } finally {
                runCatching { sock?.close() }
                if (udpSocket === sock) {
                    udpSocket = null
                }
            }
        }, "GlassesDiscovery-UDP")
        thread.isDaemon = true
        udpThread = thread
        thread.start()
    }

    private fun sendUdpAnnounceAsync(snapshot: LocalNetworkSnapshot, targetPeerIp: String?) {
        val exec = monitorExecutor ?: return
        if (exec.isShutdown) return
        runCatching {
            exec.execute { sendUdpAnnounceInternal(snapshot, targetPeerIp) }
        }
    }

    private fun sendUdpAnnounceInternal(snapshot: LocalNetworkSnapshot, targetPeerIp: String?) {
        val preferred = chooseBestIpForPeer(targetPeerIp, snapshot.interfaces, snapshot.preferredIp) ?: return
        val wsPort = currentWsPort.get()
        val payload = buildDiscoveryPayloadJson(
            wsUrl = "ws://$preferred:$wsPort/ingest",
            wsPort = wsPort
        ).toByteArray(Charsets.UTF_8)

        val targets = linkedSetOf<String>()
        if (!targetPeerIp.isNullOrBlank()) {
            targets.add(targetPeerIp)
        }
        for (iface in snapshot.interfaces) {
            if (!iface.broadcastIp.isNullOrBlank()) {
                targets.add(iface.broadcastIp)
            }
        }
        targets.add("255.255.255.255")

        runCatching {
            DatagramSocket().use { sender ->
                sender.broadcast = true
                for (host in targets) {
                    runCatching {
                        val addr = InetAddress.getByName(host)
                        val matchingIp = chooseBestIpForPeer(host, snapshot.interfaces, preferred) ?: preferred
                        val body = buildDiscoveryPayloadJson(
                            wsUrl = "ws://$matchingIp:$wsPort/ingest",
                            wsPort = wsPort
                        ).toByteArray(Charsets.UTF_8)
                        sender.send(DatagramPacket(body, body.size, addr, DISCOVERY_UDP_PORT))
                    }
                }
                if (targets.isEmpty()) {
                    sender.send(
                        DatagramPacket(
                            payload,
                            payload.size,
                            InetAddress.getByName("255.255.255.255"),
                            DISCOVERY_UDP_PORT
                        )
                    )
                }
            }
        }
    }

    companion object {
        const val DISCOVERY_UDP_PORT = 8081
        const val SERVICE_NAME = "IMNO-Phone-Receiver"
        const val NSD_GLASSES_WS_TYPE = "_imno-glasses._tcp."
        const val NSD_RTSP_TYPE = "_rtsp._tcp."

        fun collectNetworkSnapshot(context: Context): LocalNetworkSnapshot {
            val found = linkedMapOf<String, LocalInterfaceInfo>()

            fun recordInterface(name: String, ipv4: Inet4Address, prefixLen: Int, explicitBroadcast: String?) {
                if (ipv4.isLoopbackAddress || ipv4.isLinkLocalAddress) return
                if (shouldIgnoreInterface(name)) return
                val host = ipv4.hostAddress ?: return
                val role = classifyInterface(name)
                val prefix = prefixLen.coerceIn(1, 32)
                val bcast = explicitBroadcast ?: computeBroadcastIp(host, prefix)
                val existing = found[host]
                if (existing == null || role.ordinal < existing.role.ordinal) {
                    found[host] = LocalInterfaceInfo(
                        name = name,
                        ip = host,
                        prefixLength = prefix,
                        broadcastIp = bcast,
                        role = role
                    )
                }
            }

            // 1. Inspect NetworkInterfaces directly first so SoftAP hotspot (ap0/wlan2/swlan0) is captured
            runCatching {
                val interfaces = NetworkInterface.getNetworkInterfaces()
                while (interfaces != null && interfaces.hasMoreElements()) {
                    val nif = interfaces.nextElement()
                    if (!nif.isUp || nif.isLoopback) continue
                    val ifName = nif.name.lowercase(Locale.US)
                    for (ia in nif.interfaceAddresses) {
                        val ipv4 = ia.address as? Inet4Address ?: continue
                        val bcast = (ia.broadcast as? Inet4Address)?.hostAddress
                        recordInterface(ifName, ipv4, ia.networkPrefixLength.toInt(), bcast)
                    }
                }
            }

            // 2. Also query ConnectivityManager for Wi-Fi / Ethernet client LinkProperties
            runCatching {
                val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
                for (network in cm.allNetworks) {
                    val caps = cm.getNetworkCapabilities(network) ?: continue
                    val lp: LinkProperties = cm.getLinkProperties(network) ?: continue
                    val fallbackName = lp.interfaceName?.lowercase(Locale.US) ?: when {
                        caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wlan0"
                        caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "eth0"
                        else -> continue
                    }
                    if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
                        !caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
                    ) {
                        continue
                    }
                    for (la in lp.linkAddresses) {
                        val ipv4 = la.address as? Inet4Address ?: continue
                        recordInterface(fallbackName, ipv4, la.prefixLength, null)
                    }
                }
            }

            return buildSnapshot(found.values.toList())
        }

        internal fun shouldIgnoreInterface(interfaceName: String): Boolean {
            val lower = interfaceName.lowercase(Locale.US)
            return lower.startsWith("rmnet") ||
                lower.startsWith("ccmni") ||
                lower.startsWith("pdp") ||
                lower.startsWith("v4-rmnet") ||
                lower.startsWith("dummy") ||
                lower.startsWith("tun") ||
                lower == "lo"
        }

        internal fun classifyInterface(interfaceName: String): InterfaceRole {
            val lower = interfaceName.lowercase(Locale.US)
            return when {
                lower.startsWith("ap") ||
                    lower.startsWith("swlan") ||
                    lower.startsWith("softap") ||
                    lower.startsWith("wifi-ap") ||
                    lower.startsWith("wlan1") ||
                    lower.startsWith("wlan2") ||
                    lower.startsWith("p2p") ||
                    lower.startsWith("rndis") ||
                    lower.startsWith("usb") ||
                    lower.startsWith("bt-pan") -> InterfaceRole.HOTSPOT
                lower.startsWith("wlan") ||
                    lower.startsWith("wl") ||
                    lower.startsWith("wifi") -> InterfaceRole.WIFI
                lower.startsWith("eth") || lower.startsWith("en") -> InterfaceRole.ETHERNET
                else -> InterfaceRole.OTHER
            }
        }

        internal fun buildSnapshot(interfaces: List<LocalInterfaceInfo>): LocalNetworkSnapshot {
            val ordered = interfaces.sortedWith(compareBy<LocalInterfaceInfo> { it.role.ordinal }.thenBy { it.name })
            val preferred = ordered.firstOrNull()
            return LocalNetworkSnapshot(
                interfaces = ordered,
                preferredIp = preferred?.ip,
                preferredRole = preferred?.role
            )
        }

        internal fun chooseBestIpForPeer(
            peerIp: String?,
            interfaces: List<LocalInterfaceInfo>,
            fallbackPreferredIp: String?
        ): String? {
            val peerInt = parseIpv4ToInt(peerIp)
            if (peerInt != null) {
                var sameSubnetMatch: LocalInterfaceInfo? = null
                for (iface in interfaces) {
                    val localInt = parseIpv4ToInt(iface.ip) ?: continue
                    val mask = prefixToMask(iface.prefixLength)
                    if ((localInt and mask) == (peerInt and mask)) {
                        if (sameSubnetMatch == null || iface.role.ordinal < sameSubnetMatch.role.ordinal) {
                            sameSubnetMatch = iface
                        }
                    }
                }
                if (sameSubnetMatch != null) return sameSubnetMatch.ip
            }
            return fallbackPreferredIp ?: interfaces.firstOrNull()?.ip
        }

        internal fun extractCandidateHosts(
            interfaces: List<LocalInterfaceInfo>,
            includeLocalhost: Boolean = true
        ): List<String> {
            val hosts = linkedSetOf<String>()
            if (includeLocalhost) {
                hosts.add("127.0.0.1")
            }
            val ordered = interfaces.sortedBy { it.role.ordinal }
            for (iface in ordered) {
                val ipInt = parseIpv4ToInt(iface.ip) ?: continue
                val scanPrefix = iface.prefixLength.coerceIn(1, 32).coerceAtLeast(24)
                if (scanPrefix >= 31) continue
                val mask = prefixToMask(scanPrefix)
                val networkStart = ipInt and mask
                val broadcast = networkStart or mask.inv()
                var hostInt = networkStart + 1
                while (hostInt < broadcast) {
                    if (hostInt != ipInt) {
                        hosts.add(intToIpv4(hostInt))
                    }
                    hostInt++
                }
            }
            return hosts.toList()
        }

        internal fun computeBroadcastIp(ip: String, prefixLength: Int): String? {
            val ipInt = parseIpv4ToInt(ip) ?: return null
            val prefix = prefixLength.coerceIn(1, 30)
            val mask = prefixToMask(prefix)
            return intToIpv4(ipInt or mask.inv())
        }

        internal fun isDiscoveryProbePacket(payload: String): Boolean {
            val trimmed = payload.trim()
            if (trimmed.isEmpty()) return false
            val upper = trimmed.uppercase(Locale.US)
            if (upper == "IMNO_DISCOVER" || upper == "SG_DISCOVER" || upper == "GLASSES_DISCOVER") {
                return true
            }
            return trimmed.startsWith("{") &&
                (upper.contains("\"DISCOVER\"") || upper.contains("\"QUERY\""))
        }

        internal fun buildDiscoveryPayloadJson(wsUrl: String, wsPort: Int): String {
            return """{"service":"imno-glasses-receiver","protocol":"ws-ingest-v1","wsPort":$wsPort,"wsPath":"/ingest","wsUrl":"$wsUrl"}"""
        }

        private val RTSP_JSON_REGEX = Regex(""""(?:rtspUrl|rtsp)"\s*:\s*"([^"]+)"""")

        internal fun parseAnnouncedEndpointUrl(payload: String, senderIp: String?): DiscoveredEndpoint? {
            val trimmed = payload.trim()
            if (trimmed.isEmpty() || senderIp.isNullOrBlank()) return null
            if (trimmed.startsWith("rtsp://", ignoreCase = true)) {
                val rtspDirect = RtspAddress.normalize(trimmed)
                if (rtspDirect != null) {
                    return DiscoveredEndpoint(host = senderIp, url = rtspDirect, source = "UDP")
                }
            }
            if (trimmed.startsWith("{")) {
                val rawUrl = RTSP_JSON_REGEX.find(trimmed)?.groupValues?.getOrNull(1) ?: return null
                val norm = RtspAddress.normalize(rawUrl) ?: return null
                return DiscoveredEndpoint(host = senderIp, url = norm, source = "UDP")
            }
            return null
        }

        internal fun parseIpv4ToInt(ip: String?): Int? {
            if (ip.isNullOrBlank()) return null
            val parts = ip.trim().split('.')
            if (parts.size != 4) return null
            var result = 0
            for (part in parts) {
                val octet = part.toIntOrNull() ?: return null
                if (octet !in 0..255) return null
                result = (result shl 8) or octet
            }
            return result
        }

        internal fun intToIpv4(value: Int): String =
            "${value ushr 24 and 0xff}.${value ushr 16 and 0xff}.${value ushr 8 and 0xff}.${value and 0xff}"

        private fun prefixToMask(prefixLength: Int): Int {
            val clamped = prefixLength.coerceIn(0, 32)
            return if (clamped == 0) 0 else (-1 shl (32 - clamped))
        }
    }
}
