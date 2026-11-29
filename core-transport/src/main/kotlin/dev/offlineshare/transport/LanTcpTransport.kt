package dev.offlineshare.transport

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import androidx.core.content.ContextCompat
import dev.offlineshare.protocol.BootstrapCandidate
import dev.offlineshare.protocol.BootstrapCandidateType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.NetworkInterface
import java.net.SocketTimeoutException
import java.nio.charset.StandardCharsets
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import javax.net.SocketFactory
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket

data class DiscoveredLanPeer(
    val displayName: String,
    val hostIp: String,
    val port: Int,
    val source: String, // "mDNS" or "UDP"
)

/**
 * Transport #1: Existing IP network (same Wi-Fi, hotspot, Ethernet, or USB tethering).
 * Uses TCP with TLS 1.3/1.2, NsdManager mDNS discovery, UDP multicast fallback, and
 * fast 1.5 s connect timeout to detect router client isolation cleanly.
 */
class LanTcpTransport(
    private val context: Context,
    private val identityProvider: () -> DeviceIdentity,
) : TransportAdapter {
    override val type: BootstrapCandidateType = BootstrapCandidateType.LAN_IPV4_TCP
    override val priority: Int = 1

    private val connectivityManager =
        context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    private val wifiManager =
        context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
    private val nsdManager =
        context.getSystemService(Context.NSD_SERVICE) as? NsdManager

    @Volatile
    private var activeHostHandle: LanHostHandle? = null

    override fun isSupported(): Boolean = true

    override fun missingRequirements(): List<TransportRequirement> {
        val missing = ArrayList<TransportRequirement>()
        if (Build.VERSION.SDK_INT >= 37) {
            val granted = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.ACCESS_LOCAL_NETWORK,
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                missing += TransportRequirement.Permission(Manifest.permission.ACCESS_LOCAL_NETWORK)
            }
        }
        if (findActiveVpnNetwork() != null) {
            missing += TransportRequirement.ActiveVpnConflict
        }
        if (enumerateLocalIpv4Addresses().isEmpty() && !NetworkRequirements.isWifiEnabled(context)) {
            missing += TransportRequirement.WifiDisabled
        }
        return missing
    }

    override suspend fun host(session: HostingSession): TransportHostHandle = withContext(Dispatchers.IO) {
        activeHostHandle?.close()
        val identity = identityProvider()
        val capturedPeerFp = AtomicReference<ByteArray?>(null)
        val server = TlsChannelFactory.createServerSocket(
            keyManagers = identity.keyManagerFactory.keyManagers,
            port = session.preferredPort,
            requireOrCaptureClientCert = true,
            capturedPeerFp = capturedPeerFp,
        )
        val port = server.localPort
        val addresses = enumerateLocalIpv4Addresses()
        val candidates = addresses.map { addr ->
            BootstrapCandidate.LanIpv4Tcp(addr.address, port)
        }
        val handle = LanHostHandle(
            context = context,
            nsdManager = nsdManager,
            wifiManager = wifiManager,
            server = server,
            identity = identity,
            candidates = candidates,
            serviceName = session.serviceName,
            capturedPeerFp = capturedPeerFp,
        )
        handle.startDiscoveryResponders()
        activeHostHandle = handle
        handle
    }

    suspend fun hostWithPolicy(
        session: HostingSession,
        captureClientCert: Boolean,
    ): LanHostHandle = withContext(Dispatchers.IO) {
        activeHostHandle?.close()
        val identity = identityProvider()
        val capturedPeerFp = AtomicReference<ByteArray?>(null)
        val server = TlsChannelFactory.createServerSocket(
            keyManagers = identity.keyManagerFactory.keyManagers,
            port = session.preferredPort,
            requireOrCaptureClientCert = captureClientCert,
            capturedPeerFp = capturedPeerFp,
        )
        val port = server.localPort
        val candidates = enumerateLocalIpv4Addresses().map { addr ->
            BootstrapCandidate.LanIpv4Tcp(addr.address, port)
        }
        val handle = LanHostHandle(
            context = context,
            nsdManager = nsdManager,
            wifiManager = wifiManager,
            server = server,
            identity = identity,
            candidates = candidates,
            serviceName = session.serviceName,
            capturedPeerFp = capturedPeerFp,
        )
        handle.startDiscoveryResponders()
        activeHostHandle = handle
        handle
    }

    override suspend fun connect(candidate: BootstrapCandidate, timeoutMs: Long): DuplexChannel {
        require(candidate is BootstrapCandidate.LanIpv4Tcp) {
            "Expected LanIpv4Tcp candidate, got ${candidate.type}"
        }
        return connectWithPolicy(
            hostIp = InetAddress.getByAddress(candidate.addressBytes).hostAddress
                ?: error("Invalid IPv4 address"),
            port = candidate.port,
            timeoutMs = timeoutMs,
            trustPolicy = TlsTrustPolicy.SasCapture,
        )
    }

    suspend fun connectWithPolicy(
        hostIp: String,
        port: Int,
        timeoutMs: Long = DEFAULT_CONNECT_TIMEOUT_MS,
        trustPolicy: TlsTrustPolicy,
    ): TlsDuplexChannel = withContext(Dispatchers.IO) {
        val identity = identityProvider()
        val socketFactory = findLocalWifiOrEthernetNetwork()?.socketFactory ?: SocketFactory.getDefault()
        TlsChannelFactory.connect(
            keyManagers = identity.keyManagerFactory.keyManagers,
            localCertFingerprintSha256 = identity.fingerprintSha256,
            transportType = BootstrapCandidateType.LAN_IPV4_TCP,
            host = hostIp,
            port = port,
            timeoutMs = timeoutMs.toInt().coerceAtLeast(500),
            trustPolicy = trustPolicy,
            socketFactory = socketFactory,
        ).withLifecycle("LAN Wi-Fi (TLS)")
    }

    /**
     * Discovers peers on the local IP network via NsdManager (mDNS) and UDP multicast fallback.
     * Automatically releases MulticastLock when flow collection stops.
     */
    fun discoverPeers(): Flow<List<DiscoveredLanPeer>> = callbackFlow {
        val discovered = LinkedHashMap<String, DiscoveredLanPeer>()
        val lock = Any()
        fun emitSnapshot() {
            val snap = synchronized(lock) { discovered.values.toList() }
            trySend(snap)
        }

        val multicastLock = wifiManager?.createMulticastLock("zetta_lan_scan")?.apply {
            setReferenceCounted(false)
            runCatching { acquire() }
        }
        val executor = Executors.newSingleThreadExecutor()
        val activeCallbacks = ArrayList<NsdManager.ServiceInfoCallback>()

        val discoveryListener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(regType: String) = Unit
            override fun onDiscoveryStopped(serviceType: String) = Unit
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) = Unit
            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) = Unit

            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                if (!serviceInfo.serviceType.contains("_zettashare")) return
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    val cb = object : NsdManager.ServiceInfoCallback {
                        override fun onServiceInfoCallbackRegistrationFailed(errorCode: Int) = Unit
                        override fun onServiceInfoCallbackUnregistered() = Unit
                        override fun onServiceLost() = Unit

                        override fun onServiceUpdated(info: NsdServiceInfo) {
                            val hostIp = info.hostAddresses
                                .firstOrNull { it is Inet4Address && !it.isLoopbackAddress }
                                ?.hostAddress ?: return
                            val peer = DiscoveredLanPeer(
                                displayName = info.serviceName,
                                hostIp = hostIp,
                                port = info.port,
                                source = "mDNS",
                            )
                            synchronized(lock) {
                                discovered["$hostIp:${info.port}"] = peer
                            }
                            emitSnapshot()
                        }
                    }
                    synchronized(activeCallbacks) { activeCallbacks += cb }
                    runCatching { nsdManager?.registerServiceInfoCallback(serviceInfo, executor, cb) }
                } else {
                    @Suppress("DEPRECATION")
                    nsdManager?.resolveService(
                        serviceInfo,
                        object : NsdManager.ResolveListener {
                            override fun onResolveFailed(info: NsdServiceInfo, errorCode: Int) = Unit
                            override fun onServiceResolved(info: NsdServiceInfo) {
                                val hostIp = info.host?.hostAddress ?: return
                                val peer = DiscoveredLanPeer(
                                    displayName = info.serviceName,
                                    hostIp = hostIp,
                                    port = info.port,
                                    source = "mDNS",
                                )
                                synchronized(lock) {
                                    discovered["$hostIp:${info.port}"] = peer
                                }
                                emitSnapshot()
                            }
                        },
                    )
                }
            }

            override fun onServiceLost(serviceInfo: NsdServiceInfo) {
                synchronized(lock) {
                    val keys = discovered.entries
                        .filter { it.value.displayName == serviceInfo.serviceName }
                        .map { it.key }
                    keys.forEach { discovered.remove(it) }
                }
                emitSnapshot()
            }
        }

        runCatching {
            nsdManager?.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, discoveryListener)
        }

        val udpJob = launch(Dispatchers.IO) {
            runUdpMulticastProbe { peer ->
                synchronized(lock) {
                    discovered.putIfAbsent("${peer.hostIp}:${peer.port}", peer)
                }
                emitSnapshot()
            }
        }

        awaitClose {
            udpJob.cancel()
            runCatching { nsdManager?.stopServiceDiscovery(discoveryListener) }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                synchronized(activeCallbacks) {
                    activeCallbacks.forEach { cb ->
                        runCatching { nsdManager?.unregisterServiceInfoCallback(cb) }
                    }
                    activeCallbacks.clear()
                }
            }
            executor.shutdownNow()
            runCatching {
                if (multicastLock?.isHeld == true) multicastLock.release()
            }
        }
    }

    override suspend fun close() {
        activeHostHandle?.close()
        activeHostHandle = null
    }

    fun enumerateLocalIpv4Addresses(): List<Inet4Address> {
        val results = LinkedHashSet<Inet4Address>()
        val localNet = findLocalWifiOrEthernetNetwork()
        if (localNet != null) {
            val lp = connectivityManager.getLinkProperties(localNet)
            lp?.linkAddresses?.forEach { la ->
                val addr = la.address
                if (addr is Inet4Address && !addr.isLoopbackAddress && !addr.isLinkLocalAddress) {
                    results += addr
                }
            }
        }
        runCatching {
            val interfaces = NetworkInterface.getNetworkInterfaces()
            while (interfaces.hasMoreElements()) {
                val iface = interfaces.nextElement()
                if (!iface.isUp || iface.isLoopback) continue
                val name = iface.name.lowercase()
                if (name.startsWith("rmnet") || name.startsWith("ccmni") || name.startsWith("tun")) {
                    continue
                }
                val addrs = iface.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (addr is Inet4Address && !addr.isLoopbackAddress && !addr.isLinkLocalAddress) {
                        results += addr
                    }
                }
            }
        }
        return results.toList()
    }

    fun hasActiveVpn(): Boolean = findActiveVpnNetwork() != null

    private fun findLocalWifiOrEthernetNetwork(): Network? {
        @Suppress("DEPRECATION")
        val nets = connectivityManager.allNetworks
        return nets.firstOrNull { net ->
            val caps = connectivityManager.getNetworkCapabilities(net) ?: return@firstOrNull false
            (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) &&
                !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
        }
    }

    private fun findActiveVpnNetwork(): Network? {
        @Suppress("DEPRECATION")
        val nets = connectivityManager.allNetworks
        return nets.firstOrNull { net ->
            connectivityManager.getNetworkCapabilities(net)
                ?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
        }
    }

    private fun runUdpMulticastProbe(onFound: (DiscoveredLanPeer) -> Unit) {
        val localIps = enumerateLocalIpv4Addresses().map { it.hostAddress }.toSet()
        DatagramSocket().use { socket ->
            socket.soTimeout = 700
            val group = InetAddress.getByName(MULTICAST_GROUP)
            val probeBytes = UDP_PROBE_MAGIC.toByteArray(StandardCharsets.UTF_8)
            val buf = ByteArray(512)
            val deadline = System.currentTimeMillis() + 6_000L
            while (System.currentTimeMillis() < deadline) {
                runCatching {
                    socket.send(DatagramPacket(probeBytes, probeBytes.size, group, MULTICAST_PORT))
                }
                val windowEnd = System.currentTimeMillis() + 1_200L
                while (System.currentTimeMillis() < windowEnd) {
                    val resp = DatagramPacket(buf, buf.size)
                    try {
                        socket.receive(resp)
                        val text = String(resp.data, 0, resp.length, StandardCharsets.UTF_8)
                        val senderIp = resp.address?.hostAddress ?: continue
                        if (senderIp in localIps) continue
                        if (text.startsWith(UDP_REPLY_PREFIX)) {
                            val parts = text.removePrefix(UDP_REPLY_PREFIX).split('|', limit = 2)
                            if (parts.size == 2) {
                                val port = parts[0].toIntOrNull() ?: continue
                                if (port in 1..65535) {
                                    onFound(
                                        DiscoveredLanPeer(
                                            displayName = parts[1].ifBlank { senderIp },
                                            hostIp = senderIp,
                                            port = port,
                                            source = "UDP",
                                        ),
                                    )
                                }
                            }
                        }
                    } catch (_: SocketTimeoutException) {
                        break
                    }
                }
            }
        }
    }

    companion object {
        const val SERVICE_TYPE: String = "_zettashare._tcp."
        const val MULTICAST_GROUP: String = "239.255.77.77"
        const val MULTICAST_PORT: Int = 48292
        const val DEFAULT_CONNECT_TIMEOUT_MS: Long = 1_500L
        internal const val UDP_PROBE_MAGIC: String = "ZETTA_PROBE_V1"
        internal const val UDP_REPLY_PREFIX: String = "ZETTA_HERE_V1|"
    }
}

class LanHostHandle internal constructor(
    private val context: Context,
    private val nsdManager: NsdManager?,
    private val wifiManager: WifiManager?,
    private val server: SSLServerSocket,
    private val identity: DeviceIdentity,
    override val candidates: List<BootstrapCandidate>,
    private val serviceName: String,
    private val capturedPeerFp: AtomicReference<ByteArray?>,
) : TransportHostHandle {
    private val closed = AtomicBoolean(false)
    private var registrationListener: NsdManager.RegistrationListener? = null
    private var multicastLock: WifiManager.MulticastLock? = null
    private var udpThread: Thread? = null
    private var udpSocket: MulticastSocket? = null

    val localPort: Int get() = server.localPort

    internal fun startDiscoveryResponders() {
        registerMdns()
        startUdpResponder()
    }

    private fun registerMdns() {
        val mgr = nsdManager ?: return
        val info = NsdServiceInfo().apply {
            serviceName = this@LanHostHandle.serviceName.take(32)
            serviceType = LanTcpTransport.SERVICE_TYPE
            port = server.localPort
        }
        val listener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(nsdServiceInfo: NsdServiceInfo) = Unit
            override fun onRegistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) = Unit
            override fun onServiceUnregistered(arg0: NsdServiceInfo) = Unit
            override fun onUnregistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) = Unit
        }
        registrationListener = listener
        runCatching { mgr.registerService(info, NsdManager.PROTOCOL_DNS_SD, listener) }
    }

    private fun startUdpResponder() {
        multicastLock = wifiManager?.createMulticastLock("zetta_lan_host")?.apply {
            setReferenceCounted(false)
            runCatching { acquire() }
        }
        val t = Thread({
            try {
                val ms = MulticastSocket(LanTcpTransport.MULTICAST_PORT).apply {
                    reuseAddress = true
                    soTimeout = 1000
                }
                val group = InetAddress.getByName(LanTcpTransport.MULTICAST_GROUP)
                @Suppress("DEPRECATION")
                runCatching { ms.joinGroup(group) }
                udpSocket = ms
                val buf = ByteArray(256)
                val reply = "${LanTcpTransport.UDP_REPLY_PREFIX}${server.localPort}|${serviceName.take(32)}"
                    .toByteArray(StandardCharsets.UTF_8)
                while (!closed.get()) {
                    try {
                        val packet = DatagramPacket(buf, buf.size)
                        ms.receive(packet)
                        val msg = String(packet.data, 0, packet.length, StandardCharsets.UTF_8)
                        if (msg == LanTcpTransport.UDP_PROBE_MAGIC) {
                            ms.send(DatagramPacket(reply, reply.size, packet.address, packet.port))
                        }
                    } catch (_: SocketTimeoutException) {
                        // loop checks closed flag
                    }
                }
            } catch (_: Throwable) {
                // UDP multicast fallback is best-effort; NsdManager & QR remain primary.
            }
        }, "zetta-udp-responder").apply {
            isDaemon = true
            start()
        }
        udpThread = t
    }

    override suspend fun accept(timeoutMs: Long): DuplexChannel = withContext(Dispatchers.IO) {
        server.soTimeout = timeoutMs.toInt().coerceAtLeast(0)
        val accepted = server.accept() as SSLSocket
        TlsChannelFactory.wrapAcceptedClientSocket(
            rawServerSocket = server,
            accepted = accepted,
            transportType = BootstrapCandidateType.LAN_IPV4_TCP,
            localCertFingerprintSha256 = identity.fingerprintSha256,
            capturedPeerFp = capturedPeerFp,
        ).withLifecycle("LAN Wi-Fi (TLS)")
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        registrationListener?.let { l -> runCatching { nsdManager?.unregisterService(l) } }
        registrationListener = null
        runCatching { udpSocket?.close() }
        udpThread?.interrupt()
        runCatching {
            if (multicastLock?.isHeld == true) multicastLock?.release()
        }
        runCatching { server.close() }
    }
}
