package dev.offlineshare.transport

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pDevice
import android.net.wifi.p2p.WifiP2pGroup
import android.net.wifi.p2p.WifiP2pInfo
import android.net.wifi.p2p.WifiP2pManager
import android.os.Build
import android.os.Looper
import androidx.core.content.ContextCompat
import dev.offlineshare.protocol.BootstrapCandidate
import dev.offlineshare.protocol.BootstrapCandidateType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.io.IOException
import java.net.InetAddress
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import javax.net.SocketFactory
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Transport #2: Wi-Fi Direct.
 * - API 29+: Uses WifiP2pConfig.Builder with `DIRECT-xy` name, random passphrase, and 5 GHz
 *   preference with automatic fallback to auto band. Devices without Wi-Fi Direct can join via
 *   WifiNetworkSpecifier using the same SSID/passphrase.
 * - API 24-28: Classic createGroup / discoverPeers / connect flow.
 */
class WifiDirectTransport(
    private val context: Context,
    private val identityProvider: () -> DeviceIdentity,
    private val hotspotJoinFallback: LocalHotspotTransport? = null,
) : TransportAdapter {
    override val type: BootstrapCandidateType = BootstrapCandidateType.WIFI_DIRECT
    override val priority: Int = 2

    private val appContext = context.applicationContext
    private val p2pManager = appContext.getSystemService(Context.WIFI_P2P_SERVICE) as? WifiP2pManager
    private val connectivityManager =
        appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    private val channelLock = Any()
    private var channel: WifiP2pManager.Channel? = null

    @Volatile
    private var activeHostHandle: WifiDirectHostHandle? = null

    override fun isSupported(): Boolean =
        p2pManager != null && appContext.packageManager.hasSystemFeature(PackageManager.FEATURE_WIFI_DIRECT)

    override fun missingRequirements(): List<TransportRequirement> {
        val missing = ArrayList<TransportRequirement>()
        if (!NetworkRequirements.hasNearbyWifiPermission(appContext)) {
            missing += TransportRequirement.Permission(NetworkRequirements.nearbyWifiPermissionName())
        }
        if (!NetworkRequirements.isWifiEnabled(appContext)) {
            missing += TransportRequirement.WifiDisabled
        }
        // Classic P2P discovery & pre-33 P2P APIs require system Location toggle ON.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU && !NetworkRequirements.isLocationEnabled(appContext)) {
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
    ): WifiDirectHostHandle = withContext(Dispatchers.IO) {
        if (!isSupported()) {
            throw TransportBlockerException(TransportRequirement.WifiDisabled, "Wi-Fi Direct not supported")
        }
        val missing = missingRequirements()
        if (missing.isNotEmpty()) {
            throw TransportBlockerException(missing.first(), "Missing Wi-Fi Direct requirement: ${missing.first()}")
        }
        val mgr = p2pManager!!
        val ch = getOrCreateChannel()
        activeHostHandle?.close()

        // Ensure no stale P2P group blocks fresh creation.
        runCatching { removeGroupSuspend(mgr, ch) }
        delay(150L)

        val identity = identityProvider()
        val capturedPeerFp = AtomicReference<ByteArray?>(null)
        val server = TlsChannelFactory.createServerSocket(
            keyManagers = identity.keyManagerFactory.keyManagers,
            port = session.preferredPort,
            requireOrCaptureClientCert = captureClientCert,
            capturedPeerFp = capturedPeerFp,
        )

        var selectedBand = BAND_CODE_AUTO
        var ssid = ""
        var passphrase = ""

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val generatedSsid = "DIRECT-zs-${randomAlphaNum(4)}"
                val generatedPass = randomAlphaNum(12)

                // Try 5 GHz first, then fall back to AUTO band.
                val created5G = runCatching {
                    val cfg5G = WifiP2pConfig.Builder()
                        .setNetworkName(generatedSsid)
                        .setPassphrase(generatedPass)
                        .enablePersistentMode(false)
                        .setGroupOperatingBand(WifiP2pConfig.GROUP_OWNER_BAND_5GHZ)
                        .build()
                    createGroupSuspend(mgr, ch, cfg5G)
                    selectedBand = BAND_CODE_5GHZ
                }.isSuccess

                if (!created5G) {
                    val cfgAuto = WifiP2pConfig.Builder()
                        .setNetworkName(generatedSsid)
                        .setPassphrase(generatedPass)
                        .enablePersistentMode(false)
                        .setGroupOperatingBand(WifiP2pConfig.GROUP_OWNER_BAND_AUTO)
                        .build()
                    createGroupSuspend(mgr, ch, cfgAuto)
                    selectedBand = BAND_CODE_AUTO
                }

                val group = waitForGroupInfo(mgr, ch, timeoutMs = 4_000L)
                ssid = group?.networkName?.takeIf { it.isNotBlank() } ?: generatedSsid
                passphrase = group?.passphrase?.takeIf { it.isNotBlank() } ?: generatedPass
            } else {
                createLegacyGroupSuspend(mgr, ch)
                val group = waitForGroupInfo(mgr, ch, timeoutMs = 5_000L)
                    ?: throw IOException("Wi-Fi Direct group did not form")
                ssid = group.networkName
                passphrase = group.passphrase
                selectedBand = BAND_CODE_AUTO
            }
        } catch (t: Throwable) {
            runCatching { server.close() }
            runCatching { removeGroupSuspend(mgr, ch) }
            if (t is CancellationException) throw t
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                !NetworkRequirements.isLocationEnabled(appContext)
            ) {
                throw TransportBlockerException(
                    TransportRequirement.LocationToggleDisabled,
                    "Location toggle may be required for Wi-Fi Direct on this device",
                    t,
                )
            }
            throw IOException("Wi-Fi Direct group creation failed: ${t.message}", t)
        }

        val candidate = BootstrapCandidate.WifiDirect(
            bandCode = selectedBand,
            ssid = ssid,
            passphrase = passphrase,
            port = server.localPort,
        )
        val handle = WifiDirectHostHandle(
            p2pManager = mgr,
            channel = ch,
            server = server,
            identity = identity,
            candidate = candidate,
            capturedPeerFp = capturedPeerFp,
        )
        activeHostHandle = handle
        handle
    }

    override suspend fun connect(candidate: BootstrapCandidate, timeoutMs: Long): DuplexChannel {
        require(candidate is BootstrapCandidate.WifiDirect) {
            "Expected WifiDirect candidate, got ${candidate.type}"
        }
        return connectWithPolicy(candidate, timeoutMs, TlsTrustPolicy.SasCapture)
    }

    @SuppressLint("MissingPermission")
    suspend fun connectWithPolicy(
        candidate: BootstrapCandidate.WifiDirect,
        timeoutMs: Long = 12_000L,
        trustPolicy: TlsTrustPolicy,
        onManualWifiJoinPrompt: (suspend (ssid: String, passphrase: String) -> Boolean)? = null,
    ): TlsDuplexChannel = withContext(Dispatchers.IO) {
        // Fallback path for devices without Wi-Fi Direct hardware: join the group as a normal Wi-Fi AP.
        if (!isSupported()) {
            val hotspot = hotspotJoinFallback
                ?: throw TransportBlockerException(TransportRequirement.WifiDisabled, "Wi-Fi Direct unsupported")
            val asHotspot = BootstrapCandidate.LocalHotspot(
                ssid = candidate.ssid,
                passphrase = candidate.passphrase,
                port = candidate.port,
                hostIpv4Bytes = byteArrayOf(192.toByte(), 168.toByte(), 49, 1),
            )
            return@withContext hotspot.connectWithPolicy(
                candidate = asHotspot,
                timeoutMs = timeoutMs,
                trustPolicy = trustPolicy,
                onManualWifiJoinPrompt = onManualWifiJoinPrompt,
                displayLabelOverride = "Wi-Fi Direct (Wi-Fi Join)",
            )
        }

        val missing = missingRequirements()
        if (missing.isNotEmpty()) {
            throw TransportBlockerException(missing.first(), "Missing Wi-Fi Direct requirement: ${missing.first()}")
        }

        val mgr = p2pManager!!
        val ch = getOrCreateChannel()
        val identity = identityProvider()

        runCatching { removeGroupSuspend(mgr, ch) }

        val bandLabel = if (candidate.bandCode == BAND_CODE_5GHZ) "Wi-Fi Direct (5 GHz)" else "Wi-Fi Direct"
        val (p2pInfo, p2pGroup) = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            connectApi29(mgr, ch, candidate, timeoutMs)
        } else {
            connectLegacy(mgr, ch, candidate, timeoutMs)
        }

        val goAddr = p2pInfo.groupOwnerAddress?.hostAddress
            ?: throw IOException("Wi-Fi Direct groupOwnerAddress missing")
        val ifaceName = p2pGroup?.`interface`
        val boundNetwork = ifaceName?.let { NetworkRequirements.findNetworkByInterfaceName(connectivityManager, it) }
        val localP2pAddr = if (boundNetwork == null && ifaceName != null) {
            NetworkRequirements.findInterfaceIpv4(ifaceName)
        } else {
            null
        }
        val socketFactory = boundNetwork?.socketFactory ?: SocketFactory.getDefault()

        // Allow brief DHCP/interface settle if P2P just formed.
        delay(200L)

        try {
            TlsChannelFactory.connect(
                keyManagers = identity.keyManagerFactory.keyManagers,
                localCertFingerprintSha256 = identity.fingerprintSha256,
                transportType = BootstrapCandidateType.WIFI_DIRECT,
                host = goAddr,
                port = candidate.port,
                timeoutMs = timeoutMs.toInt().coerceIn(2_000, 10_000),
                trustPolicy = trustPolicy,
                socketFactory = socketFactory,
                localBindAddress = localP2pAddr,
            ).withLifecycle(
                displayLabel = bandLabel,
                closeHook = { runCatching { mgr.removeGroup(ch, null) } },
            )
        } catch (t: Throwable) {
            runCatching { mgr.removeGroup(ch, null) }
            throw t
        }
    }

    @SuppressLint("MissingPermission")
    private suspend fun connectApi29(
        mgr: WifiP2pManager,
        ch: WifiP2pManager.Channel,
        candidate: BootstrapCandidate.WifiDirect,
        timeoutMs: Long,
    ): Pair<WifiP2pInfo, WifiP2pGroup?> {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) error("Unreachable")
        val preferredBand = when (candidate.bandCode) {
            BAND_CODE_5GHZ -> WifiP2pConfig.GROUP_OWNER_BAND_5GHZ
            BAND_CODE_24GHZ -> WifiP2pConfig.GROUP_OWNER_BAND_2GHZ
            else -> WifiP2pConfig.GROUP_OWNER_BAND_AUTO
        }

        val receiverWaiter = registerConnectionWaiter(mgr, ch)
        try {
            val connectedPreferred = runCatching {
                val cfg = WifiP2pConfig.Builder()
                    .setNetworkName(candidate.ssid)
                    .setPassphrase(candidate.passphrase)
                    .enablePersistentMode(false)
                    .setGroupOperatingBand(preferredBand)
                    .build()
                connectSuspend(mgr, ch, cfg)
            }.isSuccess

            if (!connectedPreferred) {
                val cfgAuto = WifiP2pConfig.Builder()
                    .setNetworkName(candidate.ssid)
                    .setPassphrase(candidate.passphrase)
                    .enablePersistentMode(false)
                    .setGroupOperatingBand(WifiP2pConfig.GROUP_OWNER_BAND_AUTO)
                    .build()
                connectSuspend(mgr, ch, cfgAuto)
            }

            return withTimeout(timeoutMs) {
                receiverWaiter.awaitFormed()
            }
        } finally {
            receiverWaiter.unregister()
        }
    }

    @SuppressLint("MissingPermission")
    private suspend fun connectLegacy(
        mgr: WifiP2pManager,
        ch: WifiP2pManager.Channel,
        candidate: BootstrapCandidate.WifiDirect,
        timeoutMs: Long,
    ): Pair<WifiP2pInfo, WifiP2pGroup?> {
        if (!NetworkRequirements.isLocationEnabled(appContext)) {
            throw TransportBlockerException(
                TransportRequirement.LocationToggleDisabled,
                "Location must be enabled on Android 7-12 for Wi-Fi Direct peer discovery",
            )
        }
        val receiverWaiter = registerConnectionWaiter(mgr, ch)
        try {
            val targetPeer = withTimeout(timeoutMs / 2) {
                discoverTargetPeer(mgr, ch, candidate.ssid)
            }
            val cfg = WifiP2pConfig().apply {
                deviceAddress = targetPeer.deviceAddress
            }
            connectSuspend(mgr, ch, cfg)
            return withTimeout(timeoutMs) {
                receiverWaiter.awaitFormed()
            }
        } finally {
            runCatching { mgr.stopPeerDiscovery(ch, null) }
            receiverWaiter.unregister()
        }
    }

    @SuppressLint("MissingPermission")
    private suspend fun discoverTargetPeer(
        mgr: WifiP2pManager,
        ch: WifiP2pManager.Channel,
        expectedSsid: String,
    ): WifiP2pDevice = suspendCancellableCoroutine { cont ->
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                if (intent?.action != WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION) return
                mgr.requestPeers(ch) { list ->
                    val match = list.deviceList.firstOrNull { dev ->
                        dev.deviceName.isNotBlank() &&
                            (expectedSsid.contains(dev.deviceName, ignoreCase = true) ||
                                dev.status == WifiP2pDevice.AVAILABLE)
                    } ?: list.deviceList.firstOrNull()
                    if (match != null && cont.isActive) {
                        runCatching { appContext.unregisterReceiver(this) }
                        cont.resume(match)
                    }
                }
            }
        }
        ContextCompat.registerReceiver(
            appContext,
            receiver,
            IntentFilter(WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION),
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        cont.invokeOnCancellation { runCatching { appContext.unregisterReceiver(receiver) } }
        mgr.discoverPeers(
            ch,
            object : WifiP2pManager.ActionListener {
                override fun onSuccess() = Unit
                override fun onFailure(reason: Int) {
                    if (cont.isActive) {
                        runCatching { appContext.unregisterReceiver(receiver) }
                        cont.resumeWithException(IOException("discoverPeers failed ($reason)"))
                    }
                }
            },
        )
    }

    private fun registerConnectionWaiter(
        mgr: WifiP2pManager,
        ch: WifiP2pManager.Channel,
    ): P2pConnectionWaiter {
        val waiter = P2pConnectionWaiter(appContext, mgr, ch)
        waiter.register()
        return waiter
    }

    override suspend fun close() {
        activeHostHandle?.close()
        activeHostHandle = null
    }

    private fun getOrCreateChannel(): WifiP2pManager.Channel {
        synchronized(channelLock) {
            channel?.let { return it }
            val created = p2pManager?.initialize(appContext, Looper.getMainLooper(), null)
                ?: throw IOException("WifiP2pManager.initialize returned null")
            channel = created
            return created
        }
    }

    @SuppressLint("MissingPermission")
    private suspend fun waitForGroupInfo(
        mgr: WifiP2pManager,
        ch: WifiP2pManager.Channel,
        timeoutMs: Long,
    ): WifiP2pGroup? = withTimeout(timeoutMs) {
        while (true) {
            val group = requestGroupInfoSuspend(mgr, ch)
            if (group != null && !group.networkName.isNullOrBlank()) {
                return@withTimeout group
            }
            delay(150L)
        }
        @Suppress("UNREACHABLE_CODE")
        null
    }

    @SuppressLint("MissingPermission")
    private suspend fun createGroupSuspend(
        mgr: WifiP2pManager,
        ch: WifiP2pManager.Channel,
        config: WifiP2pConfig,
    ) = suspendCancellableCoroutine<Unit> { cont ->
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            cont.resumeWithException(IllegalStateException("Requires API 29+"))
            return@suspendCancellableCoroutine
        }
        mgr.createGroup(
            ch,
            config,
            object : WifiP2pManager.ActionListener {
                override fun onSuccess() {
                    if (cont.isActive) cont.resume(Unit)
                }

                override fun onFailure(reason: Int) {
                    if (cont.isActive) cont.resumeWithException(IOException("createGroup failed ($reason)"))
                }
            },
        )
    }

    @SuppressLint("MissingPermission")
    private suspend fun createLegacyGroupSuspend(
        mgr: WifiP2pManager,
        ch: WifiP2pManager.Channel,
    ) = suspendCancellableCoroutine<Unit> { cont ->
        mgr.createGroup(
            ch,
            object : WifiP2pManager.ActionListener {
                override fun onSuccess() {
                    if (cont.isActive) cont.resume(Unit)
                }

                override fun onFailure(reason: Int) {
                    if (cont.isActive) cont.resumeWithException(IOException("createGroup failed ($reason)"))
                }
            },
        )
    }

    @SuppressLint("MissingPermission")
    private suspend fun connectSuspend(
        mgr: WifiP2pManager,
        ch: WifiP2pManager.Channel,
        config: WifiP2pConfig,
    ) = suspendCancellableCoroutine<Unit> { cont ->
        mgr.connect(
            ch,
            config,
            object : WifiP2pManager.ActionListener {
                override fun onSuccess() {
                    if (cont.isActive) cont.resume(Unit)
                }

                override fun onFailure(reason: Int) {
                    if (cont.isActive) cont.resumeWithException(IOException("p2p connect failed ($reason)"))
                }
            },
        )
    }

    @SuppressLint("MissingPermission")
    private suspend fun removeGroupSuspend(
        mgr: WifiP2pManager,
        ch: WifiP2pManager.Channel,
    ) = suspendCancellableCoroutine<Unit> { cont ->
        mgr.removeGroup(
            ch,
            object : WifiP2pManager.ActionListener {
                override fun onSuccess() {
                    if (cont.isActive) cont.resume(Unit)
                }

                override fun onFailure(reason: Int) {
                    if (cont.isActive) cont.resume(Unit)
                }
            },
        )
    }

    @SuppressLint("MissingPermission")
    private suspend fun requestGroupInfoSuspend(
        mgr: WifiP2pManager,
        ch: WifiP2pManager.Channel,
    ): WifiP2pGroup? = suspendCancellableCoroutine { cont ->
        mgr.requestGroupInfo(ch) { group ->
            if (cont.isActive) cont.resume(group)
        }
    }

    private fun randomAlphaNum(len: Int): String {
        val chars = "ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz23456789"
        val rnd = SecureRandom()
        return buildString(len) {
            repeat(len) { append(chars[rnd.nextInt(chars.length)]) }
        }
    }

    companion object {
        const val BAND_CODE_AUTO: Int = 0
        const val BAND_CODE_24GHZ: Int = 1
        const val BAND_CODE_5GHZ: Int = 2
    }
}

private class P2pConnectionWaiter(
    private val context: Context,
    private val mgr: WifiP2pManager,
    private val channel: WifiP2pManager.Channel,
) {
    private val resultRef = AtomicReference<Pair<WifiP2pInfo, WifiP2pGroup?>?>(null)
    private var receiver: BroadcastReceiver? = null

    fun register() {
        val r = object : BroadcastReceiver() {
            @SuppressLint("MissingPermission")
            override fun onReceive(ctx: Context?, intent: Intent?) {
                if (intent?.action != WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION) return
                // Always query requestConnectionInfo rather than deprecated broadcast extras (API 36+ safe).
                mgr.requestConnectionInfo(channel) { info ->
                    if (info != null && info.groupFormed && info.groupOwnerAddress != null) {
                        mgr.requestGroupInfo(channel) { group ->
                            resultRef.compareAndSet(null, Pair(info, group))
                        }
                    }
                }
            }
        }
        receiver = r
        ContextCompat.registerReceiver(
            context,
            r,
            IntentFilter(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION),
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
    }

    @SuppressLint("MissingPermission")
    suspend fun awaitFormed(): Pair<WifiP2pInfo, WifiP2pGroup?> {
        while (true) {
            resultRef.get()?.let { return it }
            // Also actively poll requestConnectionInfo in case broadcast fired before registration.
            val polled = suspendCancellableCoroutine<Pair<WifiP2pInfo, WifiP2pGroup?>?> { cont ->
                mgr.requestConnectionInfo(channel) { info ->
                    if (info != null && info.groupFormed && info.groupOwnerAddress != null) {
                        mgr.requestGroupInfo(channel) { group ->
                            if (cont.isActive) cont.resume(Pair(info, group))
                        }
                    } else if (cont.isActive) {
                        cont.resume(null)
                    }
                }
            }
            if (polled != null) return polled
            delay(200L)
        }
    }

    fun unregister() {
        receiver?.let { r -> runCatching { context.unregisterReceiver(r) } }
        receiver = null
    }
}

class WifiDirectHostHandle internal constructor(
    private val p2pManager: WifiP2pManager,
    private val channel: WifiP2pManager.Channel,
    private val server: SSLServerSocket,
    private val identity: DeviceIdentity,
    val candidate: BootstrapCandidate.WifiDirect,
    private val capturedPeerFp: AtomicReference<ByteArray?>,
) : TransportHostHandle {
    private val closed = AtomicBoolean(false)
    override val candidates: List<BootstrapCandidate> = listOf(candidate)

    override suspend fun accept(timeoutMs: Long): DuplexChannel = withContext(Dispatchers.IO) {
        server.soTimeout = timeoutMs.toInt().coerceAtLeast(0)
        val accepted = server.accept() as SSLSocket
        val chn = TlsChannelFactory.wrapAcceptedClientSocket(
            rawServerSocket = server,
            accepted = accepted,
            transportType = BootstrapCandidateType.WIFI_DIRECT,
            localCertFingerprintSha256 = identity.fingerprintSha256,
            capturedPeerFp = capturedPeerFp,
        )
        val label = if (candidate.bandCode == WifiDirectTransport.BAND_CODE_5GHZ) {
            "Wi-Fi Direct (5 GHz)"
        } else {
            "Wi-Fi Direct"
        }
        chn.withLifecycle(
            displayLabel = label,
            closeHook = { runCatching { p2pManager.removeGroup(channel, null) } },
        )
    }

    override fun closeAcceptingKeepLink() {
        runCatching { server.close() }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        runCatching { server.close() }
        runCatching { p2pManager.removeGroup(channel, null) }
    }
}
