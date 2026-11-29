package dev.offlineshare.transport

import android.annotation.SuppressLint
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import android.net.wifi.WifiNetworkSpecifier
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.annotation.RequiresApi
import dev.offlineshare.protocol.BootstrapCandidate
import dev.offlineshare.protocol.BootstrapCandidateType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Transport #3: LocalOnlyHotspot.
 * - Host (API 26+): Starts system-generated LocalOnlyHotspot, reads SSID/passphrase from
 *   SoftApConfiguration (API 30+) or WifiConfiguration (API 26-29), and binds TLS ServerSocket.
 * - Joiner: Connects via WifiNetworkSpecifier (API 29+) explicitly scoped without INTERNET
 *   capability and binds sockets to the returned Network, or guides manual Wi-Fi join on API 24-28.
 */
class LocalHotspotTransport(
    private val context: Context,
    private val identityProvider: () -> DeviceIdentity,
) : TransportAdapter {
    override val type: BootstrapCandidateType = BootstrapCandidateType.LOCAL_HOTSPOT
    override val priority: Int = 3

    private val appContext = context.applicationContext
    private val wifiManager = appContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
    private val connectivityManager =
        appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager

    @Volatile
    private var activeHostHandle: LocalHotspotHostHandle? = null

    override fun isSupported(): Boolean = wifiManager != null

    fun isHostingSupported(): Boolean =
        wifiManager != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O

    override fun missingRequirements(): List<TransportRequirement> {
        val missing = ArrayList<TransportRequirement>()
        if (!NetworkRequirements.isWifiEnabled(appContext)) {
            missing += TransportRequirement.WifiDisabled
        }
        if (isHostingSupported() && !NetworkRequirements.hasNearbyWifiPermission(appContext)) {
            missing += TransportRequirement.Permission(NetworkRequirements.nearbyWifiPermissionName())
        }
        if (Build.VERSION.SDK_INT in Build.VERSION_CODES.O..Build.VERSION_CODES.S_V2 &&
            !NetworkRequirements.isLocationEnabled(appContext)
        ) {
            missing += TransportRequirement.LocationToggleDisabled
        }
        return missing
    }

    override suspend fun host(session: HostingSession): TransportHostHandle =
        hostWithPolicy(session, captureClientCert = false)

    @SuppressLint("MissingPermission")
    suspend fun hostWithPolicy(
        session: HostingSession,
        captureClientCert: Boolean,
    ): LocalHotspotHostHandle = withContext(Dispatchers.IO) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O || wifiManager == null) {
            throw TransportBlockerException(
                TransportRequirement.WifiDisabled,
                "LocalOnlyHotspot requires Android 8.0 (API 26)+",
            )
        }
        val missing = missingRequirements()
        if (missing.isNotEmpty()) {
            throw TransportBlockerException(missing.first(), "Missing hotspot requirement: ${missing.first()}")
        }
        activeHostHandle?.close()

        val reservation = startLocalOnlyHotspotSuspend(wifiManager)
        val identity = identityProvider()
        val capturedPeerFp = AtomicReference<ByteArray?>(null)
        val server = TlsChannelFactory.createServerSocket(
            keyManagers = identity.keyManagerFactory.keyManagers,
            port = session.preferredPort,
            requireOrCaptureClientCert = captureClientCert,
            capturedPeerFp = capturedPeerFp,
        )

        val (ssid, passphrase) = extractCredentials(reservation)
        if (ssid.isBlank() || passphrase.isBlank()) {
            runCatching { server.close() }
            runCatching { reservation.close() }
            throw IOException("System returned empty LocalOnlyHotspot credentials")
        }

        // Brief pause for SoftAP interface IP assignment before advertising candidate.
        delay(250L)
        val hostIpBytes = findHotspotInterfaceIpv4()?.address ?: ByteArray(4)

        val candidate = BootstrapCandidate.LocalHotspot(
            ssid = ssid,
            passphrase = passphrase,
            port = server.localPort,
            hostIpv4Bytes = hostIpBytes,
        )
        val handle = LocalHotspotHostHandle(
            reservation = reservation,
            server = server,
            identity = identity,
            candidate = candidate,
            capturedPeerFp = capturedPeerFp,
        )
        activeHostHandle = handle
        handle
    }

    override suspend fun connect(candidate: BootstrapCandidate, timeoutMs: Long): DuplexChannel {
        require(candidate is BootstrapCandidate.LocalHotspot) {
            "Expected LocalHotspot candidate, got ${candidate.type}"
        }
        return connectWithPolicy(candidate, timeoutMs, TlsTrustPolicy.SasCapture)
    }

    suspend fun connectWithPolicy(
        candidate: BootstrapCandidate.LocalHotspot,
        timeoutMs: Long = 15_000L,
        trustPolicy: TlsTrustPolicy,
        onManualWifiJoinPrompt: (suspend (ssid: String, passphrase: String) -> Boolean)? = null,
        displayLabelOverride: String? = null,
    ): TlsDuplexChannel = withContext(Dispatchers.IO) {
        if (!NetworkRequirements.isWifiEnabled(appContext)) {
            throw TransportBlockerException(TransportRequirement.WifiDisabled, "Wi-Fi is disabled")
        }

        val identity = identityProvider()
        val label = displayLabelOverride ?: "Local Hotspot (TLS)"

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val (network, callback) = requestSpecifierNetwork(candidate.ssid, candidate.passphrase, timeoutMs)
            try {
                val hostIp = resolveHostIpFromNetwork(network, candidate.hostIpv4Bytes)
                val channel = TlsChannelFactory.connect(
                    keyManagers = identity.keyManagerFactory.keyManagers,
                    localCertFingerprintSha256 = identity.fingerprintSha256,
                    transportType = BootstrapCandidateType.LOCAL_HOTSPOT,
                    host = hostIp,
                    port = candidate.port,
                    timeoutMs = timeoutMs.toInt().coerceIn(3_000, 12_000),
                    trustPolicy = trustPolicy,
                    socketFactory = network.socketFactory,
                )
                return@withContext wrapWithCleanup(channel, label) {
                    runCatching { connectivityManager.unregisterNetworkCallback(callback) }
                }
            } catch (t: Throwable) {
                runCatching { connectivityManager.unregisterNetworkCallback(callback) }
                throw t
            }
        } else {
            // API 24-28 joiner: ask user to join Wi-Fi manually with SSID/passphrase and poll Wi-Fi link.
            val prompt = onManualWifiJoinPrompt
                ?: throw TransportBlockerException(
                    TransportRequirement.HotspotConflict,
                    "Join Wi-Fi '${candidate.ssid}' manually on Android 7-9",
                )
            val confirmed = prompt(candidate.ssid, candidate.passphrase)
            if (!confirmed) {
                throw IOException("User cancelled manual hotspot join")
            }
            val network = awaitManualWifiJoin(candidate.ssid, timeoutMs)
            val hostIp = resolveHostIpFromNetwork(network, candidate.hostIpv4Bytes)
            val channel = TlsChannelFactory.connect(
                keyManagers = identity.keyManagerFactory.keyManagers,
                localCertFingerprintSha256 = identity.fingerprintSha256,
                transportType = BootstrapCandidateType.LOCAL_HOTSPOT,
                host = hostIp,
                port = candidate.port,
                timeoutMs = timeoutMs.toInt().coerceIn(3_000, 12_000),
                trustPolicy = trustPolicy,
                socketFactory = network.socketFactory,
            )
            return@withContext wrapWithCleanup(channel, label, null)
        }
    }

    @RequiresApi(Build.VERSION_CODES.O)
    @SuppressLint("MissingPermission")
    private suspend fun startLocalOnlyHotspotSuspend(
        wm: WifiManager,
    ): WifiManager.LocalOnlyHotspotReservation = suspendCancellableCoroutine { cont ->
        val cb = object : WifiManager.LocalOnlyHotspotCallback() {
            override fun onStarted(reservation: WifiManager.LocalOnlyHotspotReservation) {
                if (cont.isActive) {
                    cont.resume(reservation)
                } else {
                    runCatching { reservation.close() }
                }
            }

            override fun onFailed(reason: Int) {
                if (!cont.isActive) return
                val ex = when (reason) {
                    ERROR_INCOMPATIBLE_MODE, ERROR_TETHERING_DISALLOWED -> TransportBlockerException(
                        TransportRequirement.HotspotConflict,
                        "Hotspot conflict (turn off personal hotspot/tethering, code $reason)",
                    )
                    else -> IOException("LocalOnlyHotspot failed with code $reason")
                }
                cont.resumeWithException(ex)
            }
        }
        wm.startLocalOnlyHotspot(cb, Handler(Looper.getMainLooper()))
    }

    @RequiresApi(Build.VERSION_CODES.O)
    private fun extractCredentials(res: WifiManager.LocalOnlyHotspotReservation): Pair<String, String> {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val cfg = res.softApConfiguration
            val ssid = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                cfg.wifiSsid?.bytes?.toString(StandardCharsets.UTF_8)
                    ?: @Suppress("DEPRECATION") cfg.ssid.orEmpty()
            } else {
                @Suppress("DEPRECATION")
                cfg.ssid.orEmpty()
            }.removeSurrounding("\"")
            val pass = cfg.passphrase.orEmpty()
            ssid to pass
        } else {
            @Suppress("DEPRECATION")
            val cfg = res.wifiConfiguration
            val ssid = cfg?.SSID.orEmpty().removeSurrounding("\"")
            val pass = cfg?.preSharedKey.orEmpty().removeSurrounding("\"")
            ssid to pass
        }
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private suspend fun requestSpecifierNetwork(
        ssid: String,
        passphrase: String,
        timeoutMs: Long,
    ): Pair<Network, ConnectivityManager.NetworkCallback> = withTimeout(timeoutMs) {
        suspendCancellableCoroutine { cont ->
            val specifier = WifiNetworkSpecifier.Builder()
                .setSsid(ssid)
                .setWpa2Passphrase(passphrase)
                .build()
            val request = NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .setNetworkSpecifier(specifier)
                .build()

            val callback = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    if (cont.isActive) {
                        cont.resume(network to this)
                    }
                }

                override fun onUnavailable() {
                    if (cont.isActive) {
                        cont.resumeWithException(IOException("WifiNetworkSpecifier connection unavailable or declined"))
                    }
                }
            }
            cont.invokeOnCancellation {
                runCatching { connectivityManager.unregisterNetworkCallback(callback) }
            }
            connectivityManager.requestNetwork(request, callback, timeoutMs.toInt().coerceAtLeast(5_000))
        }
    }

    private suspend fun awaitManualWifiJoin(targetSsid: String, timeoutMs: Long): Network =
        withTimeout(timeoutMs) {
            while (true) {
                val net = NetworkRequirements.findLocalWifiOrEthernetNetwork(connectivityManager)
                @Suppress("DEPRECATION")
                val currentSsid = wifiManager?.connectionInfo?.ssid?.removeSurrounding("\"").orEmpty()
                if (net != null && (currentSsid == targetSsid || currentSsid.isBlank())) {
                    return@withTimeout net
                }
                delay(400L)
            }
            @Suppress("UNREACHABLE_CODE")
            error("Unreachable")
        }

    private fun resolveHostIpFromNetwork(network: Network, advertisedBytes: ByteArray): String {
        val lp = connectivityManager.getLinkProperties(network)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            lp?.dhcpServerAddress?.hostAddress?.let { return it }
        }
        lp?.routes?.firstOrNull { it.isDefaultRoute && it.gateway is Inet4Address }
            ?.gateway?.hostAddress?.let { return it }

        if (advertisedBytes.size == 4 && advertisedBytes.any { it != 0.toByte() }) {
            InetAddress.getByAddress(advertisedBytes).hostAddress?.let { return it }
        }
        @Suppress("DEPRECATION")
        val gwInt = wifiManager?.dhcpInfo?.gateway ?: 0
        if (gwInt != 0) {
            val b = byteArrayOf(
                (gwInt and 0xFF).toByte(),
                ((gwInt ushr 8) and 0xFF).toByte(),
                ((gwInt ushr 16) and 0xFF).toByte(),
                ((gwInt ushr 24) and 0xFF).toByte(),
            )
            InetAddress.getByAddress(b).hostAddress?.let { return it }
        }
        return "192.168.43.1"
    }

    private fun findHotspotInterfaceIpv4(): Inet4Address? {
        return runCatching {
            val nifs = NetworkInterface.getNetworkInterfaces()
            while (nifs.hasMoreElements()) {
                val nif = nifs.nextElement()
                if (!nif.isUp || nif.isLoopback) continue
                val n = nif.name.lowercase()
                if (n.contains("ap") || n.contains("wlan")) {
                    val addrs = nif.inetAddresses
                    while (addrs.hasMoreElements()) {
                        val addr = addrs.nextElement()
                        if (addr is Inet4Address && !addr.isLoopbackAddress && !addr.isLinkLocalAddress) {
                            return addr
                        }
                    }
                }
            }
            null
        }.getOrNull()
    }

    private fun wrapWithCleanup(
        inner: TlsDuplexChannel,
        label: String,
        onCloseHook: (() -> Unit)?,
    ): TlsDuplexChannel = inner.withLifecycle(displayLabel = label, closeHook = onCloseHook)

    override suspend fun close() {
        activeHostHandle?.close()
        activeHostHandle = null
    }
}

class LocalHotspotHostHandle internal constructor(
    private val reservation: WifiManager.LocalOnlyHotspotReservation,
    private val server: SSLServerSocket,
    private val identity: DeviceIdentity,
    val candidate: BootstrapCandidate.LocalHotspot,
    private val capturedPeerFp: AtomicReference<ByteArray?>,
) : TransportHostHandle {
    private val closed = AtomicBoolean(false)
    override val candidates: List<BootstrapCandidate> = listOf(candidate)

    @RequiresApi(Build.VERSION_CODES.O)
    override suspend fun accept(timeoutMs: Long): DuplexChannel = withContext(Dispatchers.IO) {
        server.soTimeout = timeoutMs.toInt().coerceAtLeast(0)
        val accepted = server.accept() as SSLSocket
        val chn = TlsChannelFactory.wrapAcceptedClientSocket(
            rawServerSocket = server,
            accepted = accepted,
            transportType = BootstrapCandidateType.LOCAL_HOTSPOT,
            localCertFingerprintSha256 = identity.fingerprintSha256,
            capturedPeerFp = capturedPeerFp,
        )
        chn.withLifecycle(
            displayLabel = "Local Hotspot (TLS)",
            closeHook = { runCatching { reservation.close() } },
        )
    }

    override fun closeAcceptingKeepLink() {
        runCatching { server.close() }
    }

    @RequiresApi(Build.VERSION_CODES.O)
    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        runCatching { server.close() }
        runCatching { reservation.close() }
    }
}
