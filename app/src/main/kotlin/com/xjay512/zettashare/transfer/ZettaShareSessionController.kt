package com.xjay512.zettashare.transfer

import android.content.Context
import android.net.wifi.WifiManager
import android.os.Build
import android.os.PowerManager
import com.xjay512.zettashare.media.FilePickerHelper
import com.xjay512.zettashare.media.MediaStoreFileSaver
import com.xjay512.zettashare.media.PickedFile
import dev.offlineshare.protocol.BootstrapPayload
import dev.offlineshare.protocol.BufferPool
import dev.offlineshare.protocol.OneTimeTokenStore
import dev.offlineshare.protocol.ProtocolConstants
import dev.offlineshare.protocol.ProtocolException
import dev.offlineshare.protocol.ProtocolHandshake
import dev.offlineshare.protocol.ProtocolMessage
import dev.offlineshare.protocol.TransferBatchResult
import dev.offlineshare.protocol.TransferDirection
import dev.offlineshare.protocol.TransferEngine
import dev.offlineshare.protocol.TransferProgress
import dev.offlineshare.transport.CandidateFailureLog
import dev.offlineshare.transport.ConnectionManager
import dev.offlineshare.transport.DeviceIdentity
import dev.offlineshare.transport.DiscoveredLanPeer
import dev.offlineshare.transport.HostingSession
import dev.offlineshare.transport.IdentityManager
import dev.offlineshare.transport.LanHostHandle
import dev.offlineshare.transport.LanTcpTransport
import dev.offlineshare.transport.TlsDuplexChannel
import dev.offlineshare.transport.TlsTrustPolicy
import dev.offlineshare.transport.TransportRequirement
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.util.concurrent.atomic.AtomicReference

data class PendingOfferUi(
    val peerName: String,
    val offer: ProtocolMessage.Offer,
    val availableFreeBytes: Long,
)

data class PendingSasUi(
    val peerName: String,
    val sixDigitCode: String,
)

data class HostQrState(
    val qrText: String,
    val endpointLabel: String,
    val expiresInSec: Int,
    val reverseMode: Boolean,
    val missingRequirements: List<TransportRequirement> = emptyList(),
)

sealed interface SessionUiState {
    data object Idle : SessionUiState
    data class Hosting(val qr: HostQrState?) : SessionUiState
    data object Connecting : SessionUiState
    data class AwaitingSasConfirm(val sas: PendingSasUi) : SessionUiState
    data class AwaitingOfferConfirm(val pending: PendingOfferUi) : SessionUiState
    data class Transferring(
        val progress: TransferProgress,
        val transportLabel: String,
        val slowLanHint: Boolean = false,
    ) : SessionUiState

    data class Completed(
        val direction: TransferDirection,
        val result: TransferBatchResult,
        val transportLabel: String,
        val slowLanHint: Boolean,
    ) : SessionUiState

    data class Failed(
        val message: String,
        val logs: List<CandidateFailureLog> = emptyList(),
        val missingRequirements: List<TransportRequirement> = emptyList(),
    ) : SessionUiState
}

class ZettaShareSessionController(
    private val context: Context,
) {
    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val identityRef = AtomicReference<DeviceIdentity?>(null)
    private val tokenStore = OneTimeTokenStore()
    private val bufferPool = BufferPool(BufferPool.DEFAULT_BUFFER_BYTES, BufferPool.DEFAULT_POOL_SLOTS)
    private val engine = TransferEngine(bufferPool = bufferPool, progressMinIntervalMs = 200L)
    private val fileSaver = MediaStoreFileSaver(appContext)

    val lanTransport = LanTcpTransport(appContext) { getOrCreateIdentitySync() }
    private val connectionManager = ConnectionManager(listOf(lanTransport))

    private val _sessionState = MutableStateFlow<SessionUiState>(SessionUiState.Idle)
    val sessionState: StateFlow<SessionUiState> = _sessionState.asStateFlow()

    private val _discoveredPeers = MutableStateFlow<List<DiscoveredLanPeer>>(emptyList())
    val discoveredPeers: StateFlow<List<DiscoveredLanPeer>> = _discoveredPeers.asStateFlow()

    private val _deviceNickname = MutableStateFlow(Build.MODEL?.takeIf { it.isNotBlank() }?.take(32) ?: "Android")
    val deviceNickname: StateFlow<String> = _deviceNickname.asStateFlow()

    private var activeJob: Job? = null
    private var discoveryJob: Job? = null
    private var activeHostHandle: LanHostHandle? = null
    private var activeChannel: TlsDuplexChannel? = null

    private var offerDecision: CompletableDeferred<Boolean>? = null
    private var sasDecision: CompletableDeferred<Boolean>? = null

    fun setNickname(name: String) {
        val cleaned = name.trim().take(ProtocolConstants.MAX_BOOTSTRAP_NICKNAME_BYTES)
        if (cleaned.isNotEmpty()) {
            _deviceNickname.value = cleaned
        }
    }

    fun startLanDiscovery() {
        discoveryJob?.cancel()
        discoveryJob = scope.launch {
            if (!lanTransport.missingRequirements().any { it is TransportRequirement.Permission }) {
                lanTransport.discoverPeers().collect { peers ->
                    _discoveredPeers.value = peers
                }
            }
        }
    }

    fun stopLanDiscovery() {
        discoveryJob?.cancel()
        discoveryJob = null
    }

    fun checkLanRequirements(): List<TransportRequirement> = lanTransport.missingRequirements()

    fun getLocalIpsSummary(): List<String> =
        lanTransport.enumerateLocalIpv4Addresses().mapNotNull { it.hostAddress }

    /**
     * Starts Receive host immediately when Receive screen opens, publishes QR payload,
     * and tears down cleanly when cancelled or finished.
     */
    fun startReceiveHosting(useAppLinkFormat: Boolean = true) {
        cancelActiveSession()
        activeJob = scope.launch {
            val missing = lanTransport.missingRequirements()
            val blocking = missing.filter { it !is TransportRequirement.ActiveVpnConflict }
            if (blocking.isNotEmpty()) {
                _sessionState.value = SessionUiState.Failed(
                    message = "Missing requirements to host on local network",
                    missingRequirements = missing,
                )
                return@launch
            }

            try {
                val identity = withContext(Dispatchers.IO) { getOrCreateIdentitySync() }
                val issued = tokenStore.issue()
                val handle = lanTransport.hostWithPolicy(
                    session = HostingSession(issued.sessionId, serviceName = _deviceNickname.value),
                    captureClientCert = true,
                )
                activeHostHandle = handle

                if (handle.candidates.isEmpty()) {
                    _sessionState.value = SessionUiState.Failed(
                        message = "No local Wi-Fi or hotspot IP available",
                        missingRequirements = listOf(TransportRequirement.WifiDisabled),
                    )
                    handle.close()
                    return@launch
                }

                val payload = BootstrapPayload(
                    flags = 0x01,
                    sessionId = issued.sessionId,
                    token = issued.token,
                    certFingerprintSha256 = identity.fingerprintSha256,
                    expiryEpochSec = issued.expiryEpochSec,
                    nickname = _deviceNickname.value,
                    candidates = handle.candidates,
                )
                val qrText = payload.encodeQrText(if (useAppLinkFormat) LINK_BASE else null)
                val ipSummary = getLocalIpsSummary().firstOrNull() ?: "0.0.0.0"
                val endpoint = "$ipSummary:${handle.localPort}"

                val countdownJob = launch {
                    while (isActive) {
                        val rem = (issued.expiryEpochSec - System.currentTimeMillis() / 1000L).toInt()
                        if (rem <= 0) {
                            handle.close()
                            break
                        }
                        _sessionState.value = SessionUiState.Hosting(
                            HostQrState(
                                qrText = qrText,
                                endpointLabel = endpoint,
                                expiresInSec = rem,
                                reverseMode = false,
                                missingRequirements = missing,
                            ),
                        )
                        delay(1_000L)
                    }
                }

                val channel = try {
                    handle.accept(timeoutMs = ProtocolConstants.BOOTSTRAP_TTL_SECONDS * 1000L) as TlsDuplexChannel
                } finally {
                    countdownJob.cancel()
                    handle.close()
                    activeHostHandle = null
                }

                activeChannel = channel
                runHostReceiveOrSasSession(channel)
            } catch (_: CancellationException) {
                _sessionState.value = SessionUiState.Idle
            } catch (t: Throwable) {
                _sessionState.value = SessionUiState.Failed(t.message ?: "Receive host failed")
            } finally {
                cleanupHandles()
            }
        }
    }

    /**
     * Reverse QR flow: Sender hosts and shows QR; Receiver scans and connects to pull files.
     */
    fun startReverseSendHosting(files: List<PickedFile>, useAppLinkFormat: Boolean = true) {
        if (files.isEmpty()) return
        cancelActiveSession()
        activeJob = scope.launch {
            val missing = lanTransport.missingRequirements()
            val blocking = missing.filter { it !is TransportRequirement.ActiveVpnConflict }
            if (blocking.isNotEmpty()) {
                _sessionState.value = SessionUiState.Failed(
                    message = "Missing requirements to host on local network",
                    missingRequirements = missing,
                )
                return@launch
            }

            try {
                val identity = withContext(Dispatchers.IO) { getOrCreateIdentitySync() }
                val issued = tokenStore.issue()
                val handle = lanTransport.hostWithPolicy(
                    session = HostingSession(issued.sessionId, serviceName = _deviceNickname.value),
                    captureClientCert = false,
                )
                activeHostHandle = handle

                if (handle.candidates.isEmpty()) {
                    _sessionState.value = SessionUiState.Failed(
                        message = "No local Wi-Fi or hotspot IP available",
                        missingRequirements = listOf(TransportRequirement.WifiDisabled),
                    )
                    return@launch
                }

                val payload = BootstrapPayload(
                    flags = 0x00, // Sender is hosting (reverse QR)
                    sessionId = issued.sessionId,
                    token = issued.token,
                    certFingerprintSha256 = identity.fingerprintSha256,
                    expiryEpochSec = issued.expiryEpochSec,
                    nickname = _deviceNickname.value,
                    candidates = handle.candidates,
                )
                val qrText = payload.encodeQrText(if (useAppLinkFormat) LINK_BASE else null)
                val endpoint = "${getLocalIpsSummary().firstOrNull() ?: "0.0.0.0"}:${handle.localPort}"

                val countdownJob = launch {
                    while (isActive) {
                        val rem = (issued.expiryEpochSec - System.currentTimeMillis() / 1000L).toInt()
                        if (rem <= 0) {
                            handle.close()
                            break
                        }
                        _sessionState.value = SessionUiState.Hosting(
                            HostQrState(
                                qrText = qrText,
                                endpointLabel = endpoint,
                                expiresInSec = rem,
                                reverseMode = true,
                                missingRequirements = missing,
                            ),
                        )
                        delay(1_000L)
                    }
                }

                val channel = try {
                    handle.accept(timeoutMs = ProtocolConstants.BOOTSTRAP_TTL_SECONDS * 1000L) as TlsDuplexChannel
                } finally {
                    countdownJob.cancel()
                    handle.close()
                    activeHostHandle = null
                }

                activeChannel = channel
                withTransferLocks {
                    withContext(Dispatchers.IO) {
                        ProtocolHandshake.hostWithToken(channel.input, channel.output, _deviceNickname.value, tokenStore)
                    }
                    sendPickedFilesOverChannel(channel, files)
                }
            } catch (_: CancellationException) {
                _sessionState.value = SessionUiState.Idle
            } catch (t: Throwable) {
                _sessionState.value = SessionUiState.Failed(t.message ?: "Reverse send failed")
            } finally {
                cleanupHandles()
            }
        }
    }

    /**
     * Standard QR flow: Sender scans Receiver's QR (or Reverse QR receiver scans Sender's QR).
     */
    fun connectFromScannedQr(qrText: String, filesToSendIfSender: List<PickedFile>) {
        cancelActiveSession()
        activeJob = scope.launch {
            _sessionState.value = SessionUiState.Connecting
            try {
                val payload = BootstrapPayload.decodeQrText(qrText)
                val nowSec = System.currentTimeMillis() / 1000L
                if (payload.isExpired(nowSec)) {
                    _sessionState.value = SessionUiState.Failed("QR code expired — refresh on the other phone")
                    return@launch
                }

                val connResult = connectionManager.connectToCandidates(
                    candidates = payload.candidates,
                    trustPolicy = TlsTrustPolicy.PinnedSha256(payload.certFingerprintSha256),
                )
                val channel = connResult.channel
                if (channel == null) {
                    _sessionState.value = SessionUiState.Failed(
                        message = "Could not reach peer over existing network (possible router isolation)",
                        logs = connResult.failureLogs,
                    )
                    return@launch
                }
                activeChannel = channel

                withTransferLocks {
                    withContext(Dispatchers.IO) {
                        ProtocolHandshake.clientWithToken(
                            input = channel.input,
                            output = channel.output,
                            localDeviceName = _deviceNickname.value,
                            token = payload.token,
                        )
                    }
                    val receiverWasHosting = (payload.flags and 0x01) != 0
                    if (receiverWasHosting) {
                        if (filesToSendIfSender.isEmpty()) {
                            _sessionState.value = SessionUiState.Failed("No files selected to send")
                            return@withTransferLocks
                        }
                        sendPickedFilesOverChannel(channel, filesToSendIfSender)
                    } else {
                        receiveOverChannel(channel, payload.nickname)
                    }
                }
            } catch (_: CancellationException) {
                _sessionState.value = SessionUiState.Idle
            } catch (t: Throwable) {
                _sessionState.value = SessionUiState.Failed(t.message ?: "QR connection failed")
            } finally {
                cleanupHandles()
            }
        }
    }

    /**
     * Manual IP:port or LAN Radar connect with commit-then-reveal 6-digit SAS verification.
     */
    fun connectManualAndSend(hostIp: String, port: Int, files: List<PickedFile>) {
        if (files.isEmpty()) return
        cancelActiveSession()
        activeJob = scope.launch {
            _sessionState.value = SessionUiState.Connecting
            try {
                val channel = lanTransport.connectWithPolicy(
                    hostIp = hostIp.trim(),
                    port = port,
                    trustPolicy = TlsTrustPolicy.SasCapture,
                )
                activeChannel = channel
                val peerFp = channel.peerCertFingerprintSha256
                    ?: error("Missing peer cert fingerprint")

                withTransferLocks {
                    withContext(Dispatchers.IO) {
                        ProtocolHandshake.sasInitiator(
                            input = channel.input,
                            output = channel.output,
                            localDeviceName = _deviceNickname.value,
                            localCertFpSha256 = channel.localCertFingerprintSha256,
                            peerCertFpSha256 = peerFp,
                            confirmSasCode = { peerName, code ->
                                val d = CompletableDeferred<Boolean>()
                                sasDecision = d
                                _sessionState.value = SessionUiState.AwaitingSasConfirm(PendingSasUi(peerName, code))
                                d.await()
                            },
                        )
                    }
                    sendPickedFilesOverChannel(channel, files)
                }
            } catch (_: CancellationException) {
                _sessionState.value = SessionUiState.Idle
            } catch (t: Throwable) {
                _sessionState.value = SessionUiState.Failed(t.message ?: "Manual connection failed")
            } finally {
                cleanupHandles()
            }
        }
    }

    fun respondToSas(accepted: Boolean) {
        sasDecision?.complete(accepted)
        sasDecision = null
    }

    fun respondToOffer(accepted: Boolean) {
        offerDecision?.complete(accepted)
        offerDecision = null
    }

    fun cancelActiveSession() {
        sasDecision?.cancel()
        offerDecision?.cancel()
        activeJob?.cancel()
        activeJob = null
        cleanupHandles()
        _sessionState.value = SessionUiState.Idle
    }

    private suspend fun runHostReceiveOrSasSession(channel: TlsDuplexChannel) {
        withTransferLocks {
            // Inspect first HELLO to decide whether peer came via QR token or Manual SAS!
            // Both modes share TLS transport cleanly.
            val peerIdentity = withContext(Dispatchers.IO) {
                // Peak/read HELLO directly: tokenStore checks 16-byte token vs 32-byte SAS commit.
                val frame = dev.offlineshare.protocol.FrameCodec.readRawFrame(channel.input)
                val hello = dev.offlineshare.protocol.FrameCodec.decodeMessage(frame) as? ProtocolMessage.Hello
                    ?: throw ProtocolException(
                        dev.offlineshare.protocol.ProtocolErrorCode.PROTOCOL_VIOLATION,
                        "Expected HELLO",
                    )
                when (hello.authMode) {
                    dev.offlineshare.protocol.AuthMode.TOKEN -> {
                        if (!tokenStore.verifyAndConsume(hello.authMaterial)) {
                            dev.offlineshare.protocol.FrameCodec.writeMessage(
                                channel.output,
                                ProtocolMessage.Error(
                                    dev.offlineshare.protocol.ProtocolErrorCode.TOKEN_INVALID_OR_EXPIRED.code,
                                    fatal = true,
                                    message = "Invalid or expired QR token",
                                ),
                            )
                            throw ProtocolException(
                                dev.offlineshare.protocol.ProtocolErrorCode.TOKEN_INVALID_OR_EXPIRED,
                                "Invalid or expired QR token",
                            )
                        }
                        dev.offlineshare.protocol.FrameCodec.writeMessage(
                            channel.output,
                            ProtocolMessage.Hello(
                                deviceName = _deviceNickname.value,
                                authMode = dev.offlineshare.protocol.AuthMode.TOKEN,
                                authMaterial = ByteArray(0),
                            ),
                        )
                        dev.offlineshare.protocol.FrameCodec.writeMessage(
                            channel.output,
                            ProtocolMessage.AuthConfirm(true),
                        )
                        dev.offlineshare.protocol.PeerIdentity(
                            hello.deviceName,
                            hello.major,
                            hello.minor,
                            hello.capabilities,
                        )
                    }
                    dev.offlineshare.protocol.AuthMode.SAS_COMMIT -> {
                        val peerFp = channel.peerCertFingerprintSha256 ?: throw ProtocolException(
                            dev.offlineshare.protocol.ProtocolErrorCode.UNAUTHENTICATED,
                            "Client cert required for SAS mode",
                        )
                        if (hello.authMaterial.size != 32) {
                            throw ProtocolException(
                                dev.offlineshare.protocol.ProtocolErrorCode.PROTOCOL_VIOLATION,
                                "Invalid SAS commitment length",
                            )
                        }
                        val nonceB = ByteArray(32).also { java.security.SecureRandom().nextBytes(it) }
                        dev.offlineshare.protocol.FrameCodec.writeMessage(
                            channel.output,
                            ProtocolMessage.Hello(
                                deviceName = _deviceNickname.value,
                                authMode = dev.offlineshare.protocol.AuthMode.SAS_COMMIT,
                                authMaterial = nonceB,
                            ),
                        )
                        val revealFrame = dev.offlineshare.protocol.FrameCodec.readRawFrame(channel.input)
                        val reveal = dev.offlineshare.protocol.FrameCodec.decodeMessage(revealFrame)
                            as? ProtocolMessage.AuthReveal
                            ?: throw ProtocolException(
                                dev.offlineshare.protocol.ProtocolErrorCode.PROTOCOL_VIOLATION,
                                "Expected AUTH_REVEAL",
                            )
                        val expectedCommit = dev.offlineshare.protocol.SecurityPrimitives.computeCommit(reveal.nonceA)
                        if (!dev.offlineshare.protocol.SecurityPrimitives.constantTimeEquals(expectedCommit, hello.authMaterial)) {
                            throw ProtocolException(
                                dev.offlineshare.protocol.ProtocolErrorCode.UNAUTHENTICATED,
                                "SAS commitment mismatch",
                            )
                        }
                        val sasCode = dev.offlineshare.protocol.SecurityPrimitives.deriveSixDigitSas(
                            initiatorNonce = reveal.nonceA,
                            responderNonce = nonceB,
                            initiatorCertFpSha256 = peerFp,
                            responderCertFpSha256 = channel.localCertFingerprintSha256,
                        )
                        val d = CompletableDeferred<Boolean>()
                        sasDecision = d
                        _sessionState.value = SessionUiState.AwaitingSasConfirm(PendingSasUi(hello.deviceName, sasCode))
                        val localOk = d.await()
                        val peerConfirm = dev.offlineshare.protocol.FrameCodec.decodeMessage(
                            dev.offlineshare.protocol.FrameCodec.readRawFrame(channel.input),
                        ) as? ProtocolMessage.AuthConfirm
                        dev.offlineshare.protocol.FrameCodec.writeMessage(
                            channel.output,
                            ProtocolMessage.AuthConfirm(localOk),
                        )
                        if (!localOk || peerConfirm?.accepted != true) {
                            throw ProtocolException(
                                dev.offlineshare.protocol.ProtocolErrorCode.UNAUTHENTICATED,
                                "SAS rejected",
                            )
                        }
                        dev.offlineshare.protocol.PeerIdentity(
                            hello.deviceName,
                            hello.major,
                            hello.minor,
                            hello.capabilities,
                        )
                    }
                }
            }
            receiveOverChannel(channel, peerIdentity.deviceName)
        }
    }

    private suspend fun sendPickedFilesOverChannel(
        channel: TlsDuplexChannel,
        files: List<PickedFile>,
    ) {
        val sources = FilePickerHelper.toSendSources(files, appContext.contentResolver)
        val result = engine.sendBatch(
            input = channel.input,
            output = channel.output,
            sources = sources,
        ) { progress ->
            val slowHint = isSlowLan(progress.totalBytesTransferred, progress.bytesPerSecond)
            _sessionState.value = SessionUiState.Transferring(
                progress = progress,
                transportLabel = "LAN TCP (TLS)",
                slowLanHint = slowHint,
            )
        }
        val slowFinal = isSlowLan(result.totalBytes, result.averageBytesPerSec)
        _sessionState.value = SessionUiState.Completed(
            direction = TransferDirection.SENDING,
            result = result,
            transportLabel = "LAN TCP (TLS)",
            slowLanHint = slowFinal,
        )
    }

    private suspend fun receiveOverChannel(
        channel: TlsDuplexChannel,
        peerName: String,
    ) {
        val result = engine.receiveBatch(
            input = channel.input,
            output = channel.output,
            sink = fileSaver,
            confirmOffer = { offer ->
                val d = CompletableDeferred<Boolean>()
                offerDecision = d
                _sessionState.value = SessionUiState.AwaitingOfferConfirm(
                    PendingOfferUi(
                        peerName = peerName,
                        offer = offer,
                        availableFreeBytes = fileSaver.availableFreeBytes(),
                    ),
                )
                d.await()
            },
        ) { progress ->
            _sessionState.value = SessionUiState.Transferring(
                progress = progress,
                transportLabel = "LAN TCP (TLS)",
                slowLanHint = isSlowLan(progress.totalBytesTransferred, progress.bytesPerSecond),
            )
        }
        _sessionState.value = SessionUiState.Completed(
            direction = TransferDirection.RECEIVING,
            result = result,
            transportLabel = "LAN TCP (TLS)",
            slowLanHint = isSlowLan(result.totalBytes, result.averageBytesPerSec),
        )
    }

    private fun isSlowLan(bytesTransferred: Long, bytesPerSec: Long): Boolean =
        bytesTransferred >= 20L * 1024L * 1024L && bytesPerSec in 1L until (4L * 1024L * 1024L)

    private suspend inline fun <T> withTransferLocks(block: () -> T): T {
        val pm = appContext.getSystemService(Context.POWER_SERVICE) as PowerManager
        val wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ZettaShare:Transfer").apply {
            setReferenceCounted(false)
            acquire(30 * 60 * 1000L)
        }
        val wm = appContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        val lockMode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            WifiManager.WIFI_MODE_FULL_LOW_LATENCY
        } else {
            @Suppress("DEPRECATION")
            WifiManager.WIFI_MODE_FULL_HIGH_PERF
        }
        val wifiLock = wm?.createWifiLock(lockMode, "ZettaShare:TransferWifi")?.apply {
            setReferenceCounted(false)
            runCatching { acquire() }
        }
        return try {
            block()
        } finally {
            runCatching { if (wifiLock?.isHeld == true) wifiLock.release() }
            runCatching { if (wakeLock.isHeld) wakeLock.release() }
        }
    }

    private fun cleanupHandles() {
        runCatching { activeHostHandle?.close() }
        activeHostHandle = null
        runCatching { activeChannel?.close() }
        activeChannel = null
    }

    private fun getOrCreateIdentitySync(): DeviceIdentity {
        identityRef.get()?.let { return it }
        val created = IdentityManager.getOrCreateIdentity(appContext)
        identityRef.compareAndSet(null, created)
        return identityRef.get()!!
    }

    fun release() {
        stopLanDiscovery()
        cancelActiveSession()
    }

    companion object {
        const val LINK_BASE: String = "x-jay512.github.io/X-Jay"
    }
}
