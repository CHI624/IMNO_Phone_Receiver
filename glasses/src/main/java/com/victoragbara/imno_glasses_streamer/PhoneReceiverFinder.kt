package com.victoragbara.imno_glasses_streamer

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import java.io.BufferedInputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.util.ArrayDeque
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Dynamically discovers the active phone `IMNO_Phone_Receiver` ingest endpoint (`ws://<ip>:8080/ingest`)
 * with zero hardcoded IPs, working across Phone Personal Hotspot, Purdue PAL3.0, and Home Wi-Fi.
 *
 * Uses four parallel discovery channels:
 *  1. Fast probe of cached host & Wi-Fi DHCP gateway/server address on TCP port 8080 (`GET /discover`)
 *  2. UDP `IMNO_DISCOVER` probe + beacon listen on port 8081
 *  3. Android NSD (mDNS) browsing `_imno-glasses._tcp.`
 *  4. Parallel `/24` subnet TCP `GET /discover` fallback sweep (covers campus Wi-Fi with multicast isolation)
 */
class PhoneReceiverFinder(private val context: Context) {

    data class DiscoveredPhone(
        val wsUrl: String,
        val host: String,
        val port: Int,
        val method: String
    )

    interface Callback {
        fun onStatusUpdate(message: String)
        fun onReceiverFound(receiver: DiscoveredPhone)
        fun onDiscoveryFailed(reason: String)
    }

    private val isSearching = AtomicBoolean(false)
    private var scanWorkerThread: Thread? = null
    private var udpWorkerThread: Thread? = null
    @Volatile private var activeUdpSocket: DatagramSocket? = null
    private var nsdManager: NsdManager? = null
    private var nsdListener: NsdManager.DiscoveryListener? = null
    private val nsdResolveLock = Any()
    private val nsdPendingResolves = ArrayDeque<NsdServiceInfo>()
    private var nsdResolveInFlight = false
    private val nsdVerifyExecutor = Executors.newCachedThreadPool()
    private var multicastLock: WifiManager.MulticastLock? = null

    fun startDiscovery(cachedHost: String?, callback: Callback) {
        startDiscovery(cachedHost, null, null, null, callback)
    }

    fun startDiscovery(cachedHost: String?, cachedPort: Int?, callback: Callback) {
        startDiscovery(cachedHost, cachedPort, null, null, callback)
    }

    fun startDiscovery(
        cachedHost: String?,
        cachedPort: Int?,
        meshProxyPortProvider: (() -> Int?)?,
        callback: Callback
    ) {
        startDiscovery(cachedHost, cachedPort, meshProxyPortProvider, null, callback)
    }

    fun startDiscovery(
        cachedHost: String?,
        cachedPort: Int?,
        meshProxyPortProvider: (() -> Int?)?,
        bluetoothProxyPortProvider: (() -> Int?)?,
        callback: Callback
    ) {
        startDiscovery(cachedHost, cachedPort, meshProxyPortProvider, bluetoothProxyPortProvider, null, callback)
    }

    fun startDiscovery(
        cachedHost: String?,
        cachedPort: Int?,
        meshProxyPortProvider: (() -> Int?)?,
        bluetoothProxyPortProvider: (() -> Int?)?,
        wifiDirectJoiner: ((List<Int>, () -> Boolean, (String) -> Unit) -> Pair<String, Int>?)?,
        callback: Callback
    ) {
        startDiscovery(
            cachedHost = cachedHost,
            cachedPort = cachedPort,
            meshProxyPortProvider = meshProxyPortProvider,
            bluetoothProxyPortProvider = bluetoothProxyPortProvider,
            wifiDirectJoiner = wifiDirectJoiner,
            publicRelayProxyPortProvider = null,
            publicRelayPeerOnlineProvider = null,
            callback = callback
        )
    }

    fun startDiscovery(
        cachedHost: String?,
        cachedPort: Int?,
        meshProxyPortProvider: (() -> Int?)?,
        bluetoothProxyPortProvider: (() -> Int?)?,
        wifiDirectJoiner: ((List<Int>, () -> Boolean, (String) -> Unit) -> Pair<String, Int>?)?,
        publicRelayProxyPortProvider: (() -> Int?)?,
        publicRelayPeerOnlineProvider: (() -> Boolean)?,
        callback: Callback
    ) {
        stopDiscovery()
        if (!isSearching.compareAndSet(false, true)) return

        val foundOnce = AtomicBoolean(false)
        fun deliverFound(result: DiscoveredPhone) {
            if (!isSearching.get()) return
            if (foundOnce.compareAndSet(false, true)) {
                isSearching.set(false)
                runCatching { activeUdpSocket?.close() }
                stopNsdAndMulticast()
                callback.onReceiverFound(result)
            }
        }

        fun probeMeshLoopbackProxy(): DiscoveredPhone? {
            val meshPort = meshProxyPortProvider?.invoke() ?: return null
            if (meshPort !in 1..65535) return null
            val url = verifyHttpDiscover("127.0.0.1", meshPort, timeoutMs = MESH_PROXY_VERIFY_TIMEOUT_MS)
                ?: return null
            return DiscoveredPhone(url, "127.0.0.1", meshPort, "MeshVPN")
        }

        fun probeBluetoothLoopbackProxy(): DiscoveredPhone? {
            val btPort = bluetoothProxyPortProvider?.invoke() ?: return null
            if (btPort !in 1..65535) return null
            val url = verifyHttpDiscover("127.0.0.1", btPort, timeoutMs = BLUETOOTH_PROXY_VERIFY_TIMEOUT_MS)
                ?: return null
            return DiscoveredPhone(url, "127.0.0.1", btPort, "Bluetooth")
        }

        fun probePublicRelayLoopbackProxy(): DiscoveredPhone? {
            val relayPort = publicRelayProxyPortProvider?.invoke() ?: return null
            if (relayPort !in 1..65535) return null
            val url = verifyHttpDiscover("127.0.0.1", relayPort, timeoutMs = PUBLIC_RELAY_VERIFY_TIMEOUT_MS)
                ?: return null
            return DiscoveredPhone(url, "127.0.0.1", relayPort, "PublicRelay")
        }

        fun probeWifiDirectMesh(ports: List<Int>): DiscoveredPhone? {
            val joiner = wifiDirectJoiner ?: return null
            val result = joiner(ports, { !isSearching.get() || foundOnce.get() }) { statusMsg ->
                callback.onStatusUpdate(statusMsg)
            } ?: return null
            return DiscoveredPhone(result.first, WifiDirectMeshClient.GROUP_OWNER_IP, result.second, "WiFiDirect")
        }

        acquireMulticastLock()
        startNsdBrowse(foundOnce, ::deliverFound)

        val thread = Thread({
            try {
                val ifaces = collectLocalIpv4Interfaces()
                val defaultPorts = CANDIDATE_WS_PORTS.toList()
                if (ifaces.isEmpty()) {
                    probeMeshLoopbackProxy()?.let { meshFound ->
                        deliverFound(meshFound)
                        return@Thread
                    }
                    probePublicRelayLoopbackProxy()?.let { relayFound ->
                        deliverFound(relayFound)
                        return@Thread
                    }
                    probeWifiDirectMesh(defaultPorts)?.let { p2pFound ->
                        deliverFound(p2pFound)
                        return@Thread
                    }
                    callback.onStatusUpdate("No Wi-Fi LAN — checking Bluetooth bridge to paired phone…")
                    probeBluetoothLoopbackProxy()?.let { btFound ->
                        deliverFound(btFound)
                        return@Thread
                    }
                    if (isSearching.get()) {
                        isSearching.set(false)
                        stopNsdAndMulticast()
                        callback.onDiscoveryFailed("No active Wi-Fi/Hotspot, Wi-Fi Direct, or Bluetooth phone bridge found.")
                    }
                    return@Thread
                }

                // Launch continuous UDP probe + beacon listener IN PARALLEL for the entire search window
                // so UDP replies or receiver beacons short-circuit immediately even during subnet sweep.
                startParallelUdpProbe(ifaces, foundOnce, ::deliverFound)

                // 1. Instant check: same-subnet cached phone host (prioritizing cachedPort) + Wi-Fi DHCP gateway
                val quickHosts = linkedSetOf<String>()
                val trimmedCache = cachedHost?.trim()?.takeIf { it.isNotEmpty() && it != "127.0.0.1" }
                if (trimmedCache != null && isHostInLocalSubnets(trimmedCache, ifaces)) {
                    quickHosts.add(trimmedCache)
                }
                quickHosts.addAll(getDhcpCandidateHosts())
                val portsToCheck = buildList {
                    if (cachedPort != null &&
                        cachedPort in 1..65535 &&
                        cachedPort != GlassesMeshManager.LOCAL_PROXY_PORT &&
                        cachedPort != BluetoothWsBridgeClient.LOCAL_PROXY_PORT &&
                        cachedPort != PublicRelayWsBridgeClient.LOCAL_PROXY_PORT
                    ) {
                        add(cachedPort)
                    }
                    for (p in CANDIDATE_WS_PORTS) {
                        if (p !in this) add(p)
                    }
                }
                for (host in quickHosts) {
                    for (port in portsToCheck) {
                        if (!isSearching.get() || foundOnce.get()) return@Thread
                        verifyHttpDiscover(host, port, timeoutMs = FAST_PROBE_TIMEOUT_MS)?.let { url ->
                            val method = if (host == WifiDirectMeshClient.GROUP_OWNER_IP) "WiFiDirect" else "FastProbe"
                            deliverFound(DiscoveredPhone(url, host, port, method))
                            return@Thread
                        }
                    }
                }

                callback.onStatusUpdate("Searching Hotspot/Wi-Fi for phone receiver…")

                // Give parallel UDP + mDNS a brief dedicated head start before falling back
                val udpHeadStartEnd = System.currentTimeMillis() + 1_100L
                while (isSearching.get() && !foundOnce.get() && System.currentTimeMillis() < udpHeadStartEnd) {
                    Thread.sleep(60)
                }
                if (!isSearching.get() || foundOnce.get()) return@Thread

                // 2. Public Wi-Fi AP-Isolation Fallback #1: Embedded Cloud Mesh (tsnet), if online
                probeMeshLoopbackProxy()?.let { meshFound ->
                    deliverFound(meshFound)
                    return@Thread
                }
                if (!isSearching.get() || foundOnce.get()) return@Thread

                // 2b. Zero-Login Encrypted Public Wi-Fi Relay (PAL3.0 / attwifi / eduroam / Emulator NAT):
                // Try immediately when the phone receiver is already active on the relay (zero Wi-Fi switch or popups!)
                if (publicRelayPeerOnlineProvider?.invoke() == true || publicRelayProxyPortProvider?.invoke() != null) {
                    callback.onStatusUpdate("Public Wi-Fi isolated — connecting via zero-login encrypted relay…")
                    probePublicRelayLoopbackProxy()?.let { relayFound ->
                        deliverFound(relayFound)
                        return@Thread
                    }
                }
                if (!isSearching.get() || foundOnce.get()) return@Thread

                // 3. Public Wi-Fi AP-Isolation Fallback #2 (Zero-Config, High-Speed Wi-Fi):
                // Auto-join phone's Wi-Fi Direct Mesh group (DIRECT-IM-IMNO -> 192.168.49.1) — NO auth key needed!
                probeWifiDirectMesh(portsToCheck)?.let { p2pFound ->
                    deliverFound(p2pFound)
                    return@Thread
                }
                if (!isSearching.get() || foundOnce.get()) return@Thread

                // 4. Public Wi-Fi AP-Isolation Fallback #3 (Zero-Config): Bluetooth Classic RFCOMM bridge
                if (bluetoothProxyPortProvider?.invoke() != null) {
                    callback.onStatusUpdate("Trying Bluetooth bridge to paired phone…")
                    probeBluetoothLoopbackProxy()?.let { btFound ->
                        deliverFound(btFound)
                        return@Thread
                    }
                }
                if (!isSearching.get() || foundOnce.get()) return@Thread

                // 5. Parallel TCP /discover sweep across active /24 subnet(s) (while UDP + mDNS keep listening!)
                callback.onStatusUpdate("Scanning local subnet on ports 8080/8082…")
                val tcpResult = scanSubnetsForDiscover(ifaces, foundOnce, portsToCheck)
                if (tcpResult != null) {
                    deliverFound(tcpResult)
                    return@Thread
                }

                // Final fallback checks in case peer came online during the subnet sweep
                probePublicRelayLoopbackProxy()?.let { relayFound ->
                    deliverFound(relayFound)
                    return@Thread
                }
                probeMeshLoopbackProxy()?.let { meshFound ->
                    deliverFound(meshFound)
                    return@Thread
                }
                probeBluetoothLoopbackProxy()?.let { btFound ->
                    deliverFound(btFound)
                    return@Thread
                }

                if (isSearching.get() && !foundOnce.get()) {
                    isSearching.set(false)
                    runCatching { activeUdpSocket?.close() }
                    stopNsdAndMulticast()
                    callback.onDiscoveryFailed("Phone receiver not found yet. Open IMNO_Phone_Receiver on phone (Wi-Fi Direct Mesh or same Wi-Fi/Hotspot).")
                }
            } catch (e: Exception) {
                if (isSearching.get() && !foundOnce.get()) {
                    isSearching.set(false)
                    runCatching { activeUdpSocket?.close() }
                    stopNsdAndMulticast()
                    callback.onDiscoveryFailed("Discovery error: ${e.message}")
                }
            }
        }, "PhoneReceiverFinder")
        thread.isDaemon = true
        scanWorkerThread = thread
        thread.start()
    }

    fun stopDiscovery() {
        isSearching.set(false)
        runCatching { activeUdpSocket?.close() }
        activeUdpSocket = null
        udpWorkerThread?.interrupt()
        udpWorkerThread = null
        scanWorkerThread?.interrupt()
        scanWorkerThread = null
        stopNsdAndMulticast()
    }

    private fun startParallelUdpProbe(
        ifaces: List<LocalIface>,
        foundOnce: AtomicBoolean,
        deliverFound: (DiscoveredPhone) -> Unit
    ) {
        val thread = Thread({
            var sock: DatagramSocket? = null
            try {
                sock = try {
                    DatagramSocket(null).apply {
                        reuseAddress = true
                        broadcast = true
                        soTimeout = 350
                        bind(InetSocketAddress("0.0.0.0", DISCOVERY_UDP_PORT))
                    }
                } catch (_: Exception) {
                    DatagramSocket().apply {
                        broadcast = true
                        soTimeout = 350
                    }
                }
                activeUdpSocket = sock

                val targets = linkedSetOf("255.255.255.255")
                ifaces.mapNotNull { it.broadcastIp }.forEach { targets.add(it) }
                val probeBytes = "IMNO_DISCOVER".toByteArray(Charsets.UTF_8)
                val buf = ByteArray(1024)
                var lastProbeSentMs = 0L

                while (isSearching.get() && !foundOnce.get() && !sock.isClosed) {
                    val now = System.currentTimeMillis()
                    if (now - lastProbeSentMs >= 900L) {
                        lastProbeSentMs = now
                        for (addr in targets) {
                            runCatching {
                                val dest = InetAddress.getByName(addr)
                                sock.send(DatagramPacket(probeBytes, probeBytes.size, dest, DISCOVERY_UDP_PORT))
                            }
                        }
                    }

                    try {
                        val pkt = DatagramPacket(buf, buf.size)
                        sock.receive(pkt)
                        if (!isSearching.get() || foundOnce.get()) break
                        val senderIp = pkt.address?.hostAddress ?: continue
                        if (ifaces.any { it.ip == senderIp }) continue
                        val payload = String(pkt.data, 0, pkt.length, Charsets.UTF_8)
                        extractDiscoveredPhoneFromUdpJson(payload, senderIp)?.let { found ->
                            // Verify off-loop or directly with generous Wi-Fi/emulator wake timeout
                            val verifiedUrl = verifyHttpDiscover(found.host, found.port, timeoutMs = CANDIDATE_VERIFY_TIMEOUT_MS)
                            if (verifiedUrl != null) {
                                deliverFound(found.copy(wsUrl = verifiedUrl))
                                return@Thread
                            }
                            for (altPort in CANDIDATE_WS_PORTS) {
                                if (!isSearching.get() || foundOnce.get()) return@Thread
                                if (altPort == found.port) continue
                                verifyHttpDiscover(found.host, altPort, timeoutMs = 450)?.let { url ->
                                    deliverFound(DiscoveredPhone(url, found.host, altPort, "UDP"))
                                    return@Thread
                                }
                            }
                        }
                    } catch (_: java.net.SocketTimeoutException) {
                        // Normal wake cycle to re-send probe & check isSearching
                    }
                }
            } catch (_: Exception) {
                // Socket closed on stopDiscovery or UDP unavailable
            } finally {
                runCatching { sock?.close() }
                if (activeUdpSocket === sock) activeUdpSocket = null
            }
        }, "PhoneReceiverFinder-UDP")
        thread.isDaemon = true
        udpWorkerThread = thread
        thread.start()
    }

    private fun startNsdBrowse(
        foundOnce: AtomicBoolean,
        deliverFound: (DiscoveredPhone) -> Unit
    ) {
        synchronized(nsdResolveLock) {
            nsdPendingResolves.clear()
            nsdResolveInFlight = false
        }
        runCatching {
            val mgr = (context.getSystemService(Context.NSD_SERVICE) as? NsdManager) ?: return
            nsdManager = mgr

            fun drainNextNsdResolve() {
                if (!isSearching.get() || foundOnce.get()) return
                val nextInfo = synchronized(nsdResolveLock) {
                    if (nsdResolveInFlight || nsdPendingResolves.isEmpty()) return
                    nsdResolveInFlight = true
                    nsdPendingResolves.removeFirst()
                }
                @Suppress("DEPRECATION")
                val started = runCatching {
                    mgr.resolveService(
                        nextInfo,
                        object : NsdManager.ResolveListener {
                            override fun onResolveFailed(info: NsdServiceInfo, errorCode: Int) {
                                synchronized(nsdResolveLock) { nsdResolveInFlight = false }
                                drainNextNsdResolve()
                            }

                            override fun onServiceResolved(resolved: NsdServiceInfo) {
                                synchronized(nsdResolveLock) { nsdResolveInFlight = false }
                                drainNextNsdResolve()
                                if (!isSearching.get() || foundOnce.get()) return
                                @Suppress("DEPRECATION")
                                val host = resolved.host?.hostAddress ?: return
                                val port = if (resolved.port > 0) resolved.port else DEFAULT_WS_PORT
                                // Offload HTTP verification so NSD binder thread never blocks
                                runCatching {
                                    nsdVerifyExecutor.execute {
                                        if (!isSearching.get() || foundOnce.get()) return@execute
                                        val url = verifyHttpDiscover(host, port, timeoutMs = CANDIDATE_VERIFY_TIMEOUT_MS)
                                            ?: return@execute
                                        deliverFound(DiscoveredPhone(url, host, port, "mDNS"))
                                    }
                                }
                            }
                        }
                    )
                }.isSuccess
                if (!started) {
                    synchronized(nsdResolveLock) { nsdResolveInFlight = false }
                }
            }

            val dl = object : NsdManager.DiscoveryListener {
                override fun onDiscoveryStarted(regType: String) = Unit
                override fun onDiscoveryStopped(serviceType: String) = Unit
                override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                    runCatching { mgr.stopServiceDiscovery(this) }
                }
                override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) = Unit
                override fun onServiceLost(serviceInfo: NsdServiceInfo) = Unit

                override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                    if (!isSearching.get() || foundOnce.get()) return
                    synchronized(nsdResolveLock) {
                        if (nsdPendingResolves.size < 16) {
                            nsdPendingResolves.addLast(serviceInfo)
                        }
                    }
                    drainNextNsdResolve()
                }
            }
            nsdListener = dl
            mgr.discoverServices(NSD_SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, dl)
        }
    }

    private fun scanSubnetsForDiscover(
        ifaces: List<LocalIface>,
        foundOnce: AtomicBoolean,
        portsToCheck: List<Int>
    ): DiscoveredPhone? {
        val myIps = ifaces.map { it.ip }.toSet()
        val candidates = linkedSetOf<String>()
        for (iface in ifaces) {
            val ipInt = parseIpv4ToInt(iface.ip) ?: continue
            val prefix = iface.prefixLength.coerceIn(24, 30)
            val mask = if (prefix == 0) 0 else (-1 shl (32 - prefix))
            val start = ipInt and mask
            val bcast = start or mask.inv()
            var h = start + 1
            while (h < bcast) {
                val hostStr = intToIpv4(h)
                if (hostStr !in myIps) candidates.add(hostStr)
                h++
            }
        }
        if (candidates.isEmpty()) return null

        val pool = Executors.newFixedThreadPool(32)
        var discovered: DiscoveredPhone? = null
        try {
            // Sweep primary ports first (8080, 8082) across the subnet before secondary fallbacks
            val primaryPorts = portsToCheck.filter { it == 8080 || it == 8082 }.ifEmpty { listOf(DEFAULT_WS_PORT) }
            val secondaryPorts = portsToCheck.filter { it !in primaryPorts }
            for (portBatch in listOf(primaryPorts, secondaryPorts)) {
                if (portBatch.isEmpty() || !isSearching.get() || foundOnce.get() || discovered != null) break
                val futures = candidates.map { host ->
                    pool.submit {
                        for (port in portBatch) {
                            if (!isSearching.get() || foundOnce.get() || discovered != null) return@submit
                            val url = verifyHttpDiscover(host, port, timeoutMs = SUBNET_SWEEP_TIMEOUT_MS)
                            if (url != null) {
                                synchronized(this) {
                                    if (discovered == null) {
                                        discovered = DiscoveredPhone(url, host, port, "SubnetScan")
                                    }
                                }
                                return@submit
                            }
                        }
                    }
                }
                for (f in futures) {
                    if (!isSearching.get() || foundOnce.get() || discovered != null) break
                    runCatching { f.get() }
                }
            }
        } finally {
            pool.shutdownNow()
        }
        return discovered
    }

    @Suppress("DEPRECATION")
    private fun getDhcpCandidateHosts(): List<String> {
        val hosts = mutableListOf<String>()
        runCatching {
            val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return@runCatching
            val dhcp = wm.dhcpInfo ?: return@runCatching
            for (intIp in listOf(dhcp.gateway, dhcp.serverAddress)) {
                if (intIp != 0) {
                    val b0 = intIp and 0xFF
                    val b1 = (intIp ushr 8) and 0xFF
                    val b2 = (intIp ushr 16) and 0xFF
                    val b3 = (intIp ushr 24) and 0xFF
                    hosts.add("$b0.$b1.$b2.$b3")
                }
            }
        }
        return hosts
    }

    private fun acquireMulticastLock() {
        runCatching {
            val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return
            if (multicastLock == null) {
                multicastLock = wm.createMulticastLock("ImnoGlassesFinder").apply {
                    setReferenceCounted(false)
                }
            }
            if (multicastLock?.isHeld == false) {
                multicastLock?.acquire()
            }
        }
    }

    private fun stopNsdAndMulticast() {
        synchronized(nsdResolveLock) {
            nsdPendingResolves.clear()
            nsdResolveInFlight = false
        }
        runCatching {
            val mgr = nsdManager
            val dl = nsdListener
            if (mgr != null && dl != null) {
                mgr.stopServiceDiscovery(dl)
            }
        }
        nsdListener = null
        runCatching {
            if (multicastLock?.isHeld == true) {
                multicastLock?.release()
            }
        }
    }

    internal data class LocalIface(
        val name: String,
        val ip: String,
        val prefixLength: Int,
        val broadcastIp: String?
    )

    private fun collectLocalIpv4Interfaces(): List<LocalIface> {
        val list = mutableListOf<LocalIface>()
        runCatching {
            val netIfs = NetworkInterface.getNetworkInterfaces() ?: return@runCatching
            while (netIfs.hasMoreElements()) {
                val nif = netIfs.nextElement()
                if (!nif.isUp || nif.isLoopback || nif.isVirtual) continue
                for (ia in nif.interfaceAddresses) {
                    val addr = ia.address
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        val ip = addr.hostAddress ?: continue
                        val prefix = ia.networkPrefixLength.toInt().coerceIn(8, 30)
                        val bcast = ia.broadcast?.hostAddress ?: computeBroadcastIp(ip, prefix)
                        list.add(LocalIface(nif.name, ip, prefix, bcast))
                    }
                }
            }
        }
        return list
    }

    companion object {
        const val DEFAULT_WS_PORT = 8080
        val CANDIDATE_WS_PORTS = intArrayOf(8080, 8082, 8083, 8084, 8085)
        const val DISCOVERY_UDP_PORT = 8081
        const val NSD_SERVICE_TYPE = "_imno-glasses._tcp."
        private const val FAST_PROBE_TIMEOUT_MS = 650
        private const val CANDIDATE_VERIFY_TIMEOUT_MS = 1_200
        private const val MESH_PROXY_VERIFY_TIMEOUT_MS = 2_500
        private const val PUBLIC_RELAY_VERIFY_TIMEOUT_MS = 3_500
        private const val BLUETOOTH_PROXY_VERIFY_TIMEOUT_MS = 4_000
        private const val SUBNET_SWEEP_TIMEOUT_MS = 280

        private val WS_URL_REGEX = Regex(""""wsUrl"\s*:\s*"([^"]+)"""")
        private val WS_PORT_REGEX = Regex(""""wsPort"\s*:\s*(\d+)""")

        internal fun isHostInLocalSubnets(host: String, ifaces: List<LocalIface>): Boolean {
            val hostInt = parseIpv4ToInt(host) ?: return true
            for (iface in ifaces) {
                val localInt = parseIpv4ToInt(iface.ip) ?: continue
                val mask = -1 shl (32 - iface.prefixLength.coerceIn(8, 30))
                if ((hostInt and mask) == (localInt and mask)) return true
            }
            return false
        }

        fun verifyHttpDiscover(host: String, port: Int, timeoutMs: Int): String? {
            return Socket().use { sock ->
                try {
                    sock.tcpNoDelay = true
                    sock.connect(InetSocketAddress(host, port), timeoutMs)
                    sock.soTimeout = timeoutMs
                    val out = sock.getOutputStream()
                    out.write("GET /discover HTTP/1.1\r\nHost: $host:$port\r\nConnection: close\r\n\r\n".toByteArray(Charsets.US_ASCII))
                    out.flush()
                    val input = BufferedInputStream(sock.getInputStream())
                    val status = readAsciiLine(input) ?: return null
                    if (!status.contains("200")) return null
                    var contentLength = -1
                    while (true) {
                        val header = readAsciiLine(input) ?: break
                        if (header.isEmpty()) break
                        if (header.lowercase().startsWith("content-length:")) {
                            contentLength = header.substringAfter(':').trim().toIntOrNull() ?: -1
                        }
                    }
                    val body = if (contentLength in 1..65_536) {
                        val buf = ByteArray(contentLength)
                        var offset = 0
                        while (offset < contentLength) {
                            val read = input.read(buf, offset, contentLength - offset)
                            if (read <= 0) break
                            offset += read
                        }
                        String(buf, 0, offset, Charsets.UTF_8)
                    } else {
                        val sb = StringBuilder()
                        val chunk = ByteArray(1024)
                        while (sb.length < 16_384) {
                            val n = try {
                                input.read(chunk)
                            } catch (_: java.net.SocketTimeoutException) {
                                if (sb.isNotEmpty()) break else throw java.net.SocketTimeoutException()
                            }
                            if (n <= 0) break
                            sb.append(String(chunk, 0, n, Charsets.UTF_8))
                            if (sb.indexOf("}") >= 0 && sb.contains("imno-glasses-receiver", ignoreCase = true)) break
                        }
                        sb.toString()
                    }
                    parseHttpDiscoverResponse(body, host, port)
                } catch (_: Exception) {
                    null
                }
            }
        }

        private fun readAsciiLine(input: BufferedInputStream): String? {
            val sb = StringBuilder()
            while (true) {
                val b = input.read()
                if (b == -1) return if (sb.isEmpty()) null else sb.toString()
                val c = b.toChar()
                if (c == '\n') return sb.toString().trimEnd('\r')
                if (sb.length < 4096) sb.append(c)
            }
        }

        internal fun parseHttpDiscoverResponse(body: String, host: String, defaultPort: Int): String? {
            if (!body.contains("imno-glasses-receiver", ignoreCase = true)) return null
            val port = WS_PORT_REGEX.find(body)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: defaultPort
            return "ws://$host:$port/ingest"
        }

        internal fun extractDiscoveredPhoneFromUdpJson(payload: String, senderIp: String): DiscoveredPhone? {
            val trimmed = payload.trim()
            if (!trimmed.startsWith("{") || !trimmed.contains("imno-glasses-receiver", ignoreCase = true)) {
                return null
            }
            val wsUrl = WS_URL_REGEX.find(trimmed)?.groupValues?.getOrNull(1)
            val port = WS_PORT_REGEX.find(trimmed)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: DEFAULT_WS_PORT
            val resolvedUrl = wsUrl?.takeIf { it.startsWith("ws://", ignoreCase = true) }
                ?: "ws://$senderIp:$port/ingest"
            val host = runCatching { java.net.URI(resolvedUrl).host }.getOrNull() ?: senderIp
            return DiscoveredPhone(wsUrl = resolvedUrl, host = host, port = port, method = "UDP")
        }

        internal fun computeBroadcastIp(ip: String, prefixLength: Int): String? {
            val ipInt = parseIpv4ToInt(ip) ?: return null
            val mask = -1 shl (32 - prefixLength.coerceIn(1, 30))
            return intToIpv4(ipInt or mask.inv())
        }

        internal fun parseIpv4ToInt(ip: String?): Int? {
            if (ip.isNullOrBlank()) return null
            val parts = ip.trim().split('.')
            if (parts.size != 4) return null
            var result = 0
            for (p in parts) {
                val v = p.toIntOrNull() ?: return null
                if (v !in 0..255) return null
                result = (result shl 8) or v
            }
            return result
        }

        internal fun intToIpv4(value: Int): String =
            "${value ushr 24 and 0xFF}.${value ushr 16 and 0xFF}.${value ushr 8 and 0xFF}.${value and 0xFF}"
    }
}
