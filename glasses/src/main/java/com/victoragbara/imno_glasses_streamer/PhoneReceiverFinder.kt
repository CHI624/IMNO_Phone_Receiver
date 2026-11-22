package com.victoragbara.imno_glasses_streamer

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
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
    private var nsdManager: NsdManager? = null
    private var nsdListener: NsdManager.DiscoveryListener? = null
    private var multicastLock: WifiManager.MulticastLock? = null

    fun startDiscovery(cachedHost: String?, callback: Callback) {
        stopDiscovery()
        if (!isSearching.compareAndSet(false, true)) return

        val foundOnce = AtomicBoolean(false)
        fun deliverFound(result: DiscoveredPhone) {
            if (!isSearching.get()) return
            if (foundOnce.compareAndSet(false, true)) {
                isSearching.set(false)
                stopNsdAndMulticast()
                callback.onReceiverFound(result)
            }
        }

        acquireMulticastLock()
        startNsdBrowse(foundOnce, ::deliverFound)

        val thread = Thread({
            try {
                val ifaces = collectLocalIpv4Interfaces()
                if (ifaces.isEmpty()) {
                    if (isSearching.get()) {
                        isSearching.set(false)
                        callback.onDiscoveryFailed("No active Wi-Fi/Hotspot connection on glasses.")
                    }
                    return@Thread
                }

                // 1. Instant check: cached phone host + Wi-Fi DHCP server/gateway across supported receiver ports
                val quickHosts = linkedSetOf<String>()
                if (!cachedHost.isNullOrBlank()) quickHosts.add(cachedHost.trim())
                quickHosts.addAll(getDhcpCandidateHosts())
                for (host in quickHosts) {
                    for (port in CANDIDATE_WS_PORTS) {
                        if (!isSearching.get() || foundOnce.get()) return@Thread
                        verifyHttpDiscover(host, port, timeoutMs = 300)?.let { url ->
                            deliverFound(DiscoveredPhone(url, host, port, "FastProbe"))
                            return@Thread
                        }
                    }
                }

                callback.onStatusUpdate("Searching Hotspot/Wi-Fi for phone receiver…")

                // 2. Active UDP IMNO_DISCOVER broadcast + reply wait
                val udpResult = probeViaUdp(ifaces, timeoutMs = 1500)
                if (udpResult != null) {
                    deliverFound(udpResult)
                    return@Thread
                }

                if (!isSearching.get() || foundOnce.get()) return@Thread

                // 3. Parallel TCP /discover sweep across active /24 subnet(s)
                callback.onStatusUpdate("Scanning local subnet on port $DEFAULT_WS_PORT…")
                val tcpResult = scanSubnetsForDiscover(ifaces, foundOnce)
                if (tcpResult != null) {
                    deliverFound(tcpResult)
                    return@Thread
                }

                if (isSearching.get() && !foundOnce.get()) {
                    isSearching.set(false)
                    stopNsdAndMulticast()
                    callback.onDiscoveryFailed("Phone receiver not found yet. Ensure IMNO_Phone_Receiver is open on same Wi-Fi/Hotspot.")
                }
            } catch (e: Exception) {
                if (isSearching.get() && !foundOnce.get()) {
                    isSearching.set(false)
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
        scanWorkerThread?.interrupt()
        scanWorkerThread = null
        stopNsdAndMulticast()
    }

    private fun startNsdBrowse(
        foundOnce: AtomicBoolean,
        deliverFound: (DiscoveredPhone) -> Unit
    ) {
        runCatching {
            val mgr = (context.getSystemService(Context.NSD_SERVICE) as? NsdManager) ?: return
            nsdManager = mgr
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
                    @Suppress("DEPRECATION")
                    runCatching {
                        mgr.resolveService(
                            serviceInfo,
                            object : NsdManager.ResolveListener {
                                override fun onResolveFailed(info: NsdServiceInfo, errorCode: Int) = Unit
                                override fun onServiceResolved(resolved: NsdServiceInfo) {
                                    @Suppress("DEPRECATION")
                                    val host = resolved.host?.hostAddress ?: return
                                    val port = if (resolved.port > 0) resolved.port else DEFAULT_WS_PORT
                                    val url = verifyHttpDiscover(host, port, timeoutMs = 500)
                                        ?: "ws://$host:$port/ingest"
                                    deliverFound(DiscoveredPhone(url, host, port, "mDNS"))
                                }
                            }
                        )
                    }
                }
            }
            nsdListener = dl
            mgr.discoverServices(NSD_SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, dl)
        }
    }

    private fun probeViaUdp(
        ifaces: List<LocalIface>,
        timeoutMs: Int
    ): DiscoveredPhone? {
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

            val targets = linkedSetOf("255.255.255.255")
            ifaces.mapNotNull { it.broadcastIp }.forEach { targets.add(it) }
            val probeBytes = "IMNO_DISCOVER".toByteArray(Charsets.UTF_8)

            repeat(2) {
                for (addr in targets) {
                    runCatching {
                        val dest = InetAddress.getByName(addr)
                        sock.send(DatagramPacket(probeBytes, probeBytes.size, dest, DISCOVERY_UDP_PORT))
                    }
                }

                val deadline = System.currentTimeMillis() + (timeoutMs / 2)
                val buf = ByteArray(1024)
                while (isSearching.get() && System.currentTimeMillis() < deadline) {
                    try {
                        val pkt = DatagramPacket(buf, buf.size)
                        sock.receive(pkt)
                        val senderIp = pkt.address?.hostAddress ?: continue
                        if (ifaces.any { it.ip == senderIp }) continue
                        val payload = String(pkt.data, 0, pkt.length, Charsets.UTF_8)
                        extractDiscoveredPhoneFromUdpJson(payload, senderIp)?.let { found ->
                            val verifiedUrl = verifyHttpDiscover(found.host, found.port, timeoutMs = 350)
                            if (verifiedUrl != null) {
                                return found.copy(wsUrl = verifiedUrl)
                            }
                            // Only accept unverified UDP endpoint if fallback ports aren't active
                            for (altPort in CANDIDATE_WS_PORTS) {
                                if (altPort == found.port) continue
                                verifyHttpDiscover(found.host, altPort, timeoutMs = 220)?.let { url ->
                                    return DiscoveredPhone(url, found.host, altPort, "UDP")
                                }
                            }
                        }
                    } catch (_: java.net.SocketTimeoutException) {
                        // loop
                    }
                }
            }
        } catch (_: Exception) {
            // Fall through to subnet sweep
        } finally {
            runCatching { sock?.close() }
        }
        return null
    }

    private fun scanSubnetsForDiscover(
        ifaces: List<LocalIface>,
        foundOnce: AtomicBoolean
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

        val pool = Executors.newFixedThreadPool(24)
        var discovered: DiscoveredPhone? = null
        try {
            val futures = candidates.map { host ->
                pool.submit {
                    for (port in CANDIDATE_WS_PORTS) {
                        if (!isSearching.get() || foundOnce.get() || discovered != null) return@submit
                        val url = verifyHttpDiscover(host, port, timeoutMs = 220)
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

        private val WS_URL_REGEX = Regex(""""wsUrl"\s*:\s*"([^"]+)"""")
        private val WS_PORT_REGEX = Regex(""""wsPort"\s*:\s*(\d+)""")

        fun verifyHttpDiscover(host: String, port: Int, timeoutMs: Int): String? {
            return Socket().use { sock ->
                try {
                    sock.connect(InetSocketAddress(host, port), timeoutMs)
                    sock.soTimeout = timeoutMs
                    val out = sock.getOutputStream()
                    out.write("GET /discover HTTP/1.1\r\nHost: $host:$port\r\nConnection: close\r\n\r\n".toByteArray(Charsets.US_ASCII))
                    out.flush()
                    val reader = BufferedReader(InputStreamReader(sock.getInputStream()))
                    val status = reader.readLine() ?: return null
                    if (!status.contains("200")) return null
                    val body = reader.readText()
                    parseHttpDiscoverResponse(body, host, port)
                } catch (_: Exception) {
                    null
                }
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
