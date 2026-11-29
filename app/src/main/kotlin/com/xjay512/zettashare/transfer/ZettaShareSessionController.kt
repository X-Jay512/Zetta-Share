package com.xjay512.zettashare.transfer

import android.content.Context
import android.net.wifi.WifiManager
import android.os.Build
import android.os.PowerManager
import com.xjay512.zettashare.data.HistoryDatabase
import com.xjay512.zettashare.data.TransferHistoryRecord
import com.xjay512.zettashare.data.TransferRecordItem
import com.xjay512.zettashare.data.TrustedDeviceRecord
import com.xjay512.zettashare.media.FilePickerHelper
import com.xjay512.zettashare.media.MediaStoreFileSaver
import com.xjay512.zettashare.media.PickedFile
import com.xjay512.zettashare.media.SavedItemSummary
import com.xjay512.zettashare.service.TransferForegroundService
import dev.offlineshare.protocol.BootstrapCandidate
import dev.offlineshare.protocol.BootstrapCandidateType
import dev.offlineshare.protocol.BootstrapPayload
import dev.offlineshare.protocol.BufferPool
import dev.offlineshare.protocol.OfferItemKind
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
import dev.offlineshare.transport.DuplexChannel
import dev.offlineshare.transport.HostSnapshot
import dev.offlineshare.transport.HostingSession
import dev.offlineshare.transport.IdentityManager
import dev.offlineshare.transport.LanTcpTransport
import dev.offlineshare.transport.LocalHotspotTransport
import dev.offlineshare.transport.MultiTransportHostHandle
import dev.offlineshare.transport.TlsDuplexChannel
import dev.offlineshare.transport.TlsTrustPolicy
import dev.offlineshare.transport.TransportHostUnavailableException
import dev.offlineshare.transport.TransportPreference
import dev.offlineshare.transport.TransportRequirement
import dev.offlineshare.transport.WifiDirectTransport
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
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.InetAddress
import java.security.SecureRandom
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicReference

data class OfferDecision(
    val accepted: Boolean,
    val trustDevice: Boolean = false,
)

data class PendingOfferUi(
    val peerName: String,
    val peerCertFpHex: String?,
    val isTrustedDevice: Boolean,
    val offer: ProtocolMessage.Offer,
    val availableFreeBytes: Long,
)

data class PendingSasUi(
    val peerName: String,
    val sixDigitCode: String,
)

data class PendingManualWifiJoinUi(
    val ssid: String,
    val passphrase: String,
)

data class HostQrState(
    val qrText: String,
    val endpointLabel: String,
    val transportSummary: String,
    val expiresInSec: Int,
    val reverseMode: Boolean,
    val missingRequirements: List<TransportRequirement> = emptyList(),
)

sealed interface SessionUiState {
    data object Idle : SessionUiState
    data class Hosting(val qr: HostQrState?) : SessionUiState
    data class Connecting(val stageLabel: String? = null) : SessionUiState
    data class AwaitingManualWifiJoin(val prompt: PendingManualWifiJoinUi) : SessionUiState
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
        val receivedTexts: List<SavedItemSummary> = emptyList(),
    ) : SessionUiState

    data class Failed(
        val message: String,
        val logs: List<CandidateFailureLog> = emptyList(),
        val missingRequirements: List<TransportRequirement> = emptyList(),
    ) : SessionUiState
}

object ZettaShareAppContainer {
    @Volatile
    private var controller: ZettaShareSessionController? = null

    fun getController(context: Context): ZettaShareSessionController =
        controller ?: synchronized(this) {
            controller ?: ZettaShareSessionController(context.applicationContext).also { controller = it }
        }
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
    val historyDb = HistoryDatabase.getInstance(appContext)
    private val fileSaver = MediaStoreFileSaver(appContext, historyDb = historyDb)

    val lanTransport = LanTcpTransport(appContext) { getOrCreateIdentitySync() }
    val localHotspotTransport = LocalHotspotTransport(appContext) { getOrCreateIdentitySync() }
    val wifiDirectTransport = WifiDirectTransport(
        context = appContext,
        identityProvider = { getOrCreateIdentitySync() },
        hotspotJoinFallback = localHotspotTransport,
    )
    private val connectionManager = ConnectionManager(
        listOf(lanTransport, wifiDirectTransport, localHotspotTransport),
    )

    private val _sessionState = MutableStateFlow<SessionUiState>(SessionUiState.Idle)
    val sessionState: StateFlow<SessionUiState> = _sessionState.asStateFlow()

    private val _discoveredPeers = MutableStateFlow<List<DiscoveredLanPeer>>(emptyList())
    val discoveredPeers: StateFlow<List<DiscoveredLanPeer>> = _discoveredPeers.asStateFlow()

    private val _deviceNickname = MutableStateFlow(Build.MODEL?.takeIf { it.isNotBlank() }?.take(32) ?: "Android")
    val deviceNickname: StateFlow<String> = _deviceNickname.asStateFlow()

    private val _transportPreference = MutableStateFlow(TransportPreference.AUTO)
    val transportPreference: StateFlow<TransportPreference> = _transportPreference.asStateFlow()

    private val _transferHistory = MutableStateFlow<List<TransferHistoryRecord>>(emptyList())
    val transferHistory: StateFlow<List<TransferHistoryRecord>> = _transferHistory.asStateFlow()

    private val _trustedDevices = MutableStateFlow<List<TrustedDeviceRecord>>(emptyList())
    val trustedDevices: StateFlow<List<TrustedDeviceRecord>> = _trustedDevices.asStateFlow()

    private val _sharedPreloadFiles = MutableStateFlow<List<PickedFile>>(emptyList())
    val sharedPreloadFiles: StateFlow<List<PickedFile>> = _sharedPreloadFiles.asStateFlow()

    private var activeJob: Job? = null
    private var discoveryJob: Job? = null
    private var activeHostHandle: MultiTransportHostHandle? = null
    private var activeChannel: DuplexChannel? = null

    private var offerDecision: CompletableDeferred<OfferDecision>? = null
    private var sasDecision: CompletableDeferred<Boolean>? = null
    private var manualWifiDecision: CompletableDeferred<Boolean>? = null

    init {
        scope.launch(Dispatchers.IO) {
            runCatching { historyDb.pruneExpiredResumes() }
            refreshHistorySync()
        }
    }

    fun setNickname(name: String) {
        val cleaned = name.trim().take(ProtocolConstants.MAX_BOOTSTRAP_NICKNAME_BYTES)
        if (cleaned.isNotEmpty()) {
            _deviceNickname.value = cleaned
        }
    }

    fun setTransportPreference(preference: TransportPreference) {
        _transportPreference.value = preference
    }

    fun setSharedPreloadFiles(files: List<PickedFile>) {
        if (files.isNotEmpty()) {
            _sharedPreloadFiles.value = files
        }
    }

    fun consumeSharedPreloadFiles(): List<PickedFile> {
        val current = _sharedPreloadFiles.value
        if (current.isNotEmpty()) {
            _sharedPreloadFiles.value = emptyList()
        }
        return current
    }

    fun refreshHistory() {
        scope.launch(Dispatchers.IO) {
            refreshHistorySync()
        }
    }

    private fun refreshHistorySync() {
        _transferHistory.value = historyDb.listTransfers()
        _trustedDevices.value = historyDb.listTrustedDevices()
    }

    fun clearTransferHistory() {
        scope.launch(Dispatchers.IO) {
            historyDb.clearHistory()
            refreshHistorySync()
        }
    }

    fun toggleTrustedAutoAccept(certFpHex: String, enabled: Boolean) {
        scope.launch(Dispatchers.IO) {
            historyDb.setTrustedAutoAccept(certFpHex, enabled)
            refreshHistorySync()
        }
    }

    fun removeTrustedDevice(certFpHex: String) {
        scope.launch(Dispatchers.IO) {
            historyDb.removeTrustedDevice(certFpHex)
            refreshHistorySync()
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

    fun checkEnvironmentRequirements(): List<TransportRequirement> =
        connectionManager.collectMissingRequirements(_transportPreference.value)

    fun getLocalIpsSummary(): List<String> =
        lanTransport.enumerateLocalIpv4Addresses().mapNotNull { it.hostAddress }

    /**
     * Starts multi-transport Receive host (LAN TCP + Wi-Fi Direct / LocalOnlyHotspot),
     * refreshing QR live as radios bring up candidates.
     */
    fun startReceiveHosting(useAppLinkFormat: Boolean = true) {
        startMultiHostingSession(
            reverseSendFiles = null,
            useAppLinkFormat = useAppLinkFormat,
        )
    }

    /**
     * Reverse QR flow: Sender hosts across available transports and shows live-updating QR;
     * Receiver scans and connects to pull files.
     */
    fun startReverseSendHosting(files: List<PickedFile>, useAppLinkFormat: Boolean = true) {
        if (files.isEmpty()) return
        startMultiHostingSession(
            reverseSendFiles = files,
            useAppLinkFormat = useAppLinkFormat,
        )
    }

    private fun startMultiHostingSession(
        reverseSendFiles: List<PickedFile>?,
        useAppLinkFormat: Boolean,
    ) {
        val isReverse = reverseSendFiles != null
        cancelActiveSession()
        activeJob = scope.launch {
            _sessionState.value = SessionUiState.Hosting(null)
            try {
                val identity = withContext(Dispatchers.IO) { getOrCreateIdentitySync() }
                val issued = tokenStore.issue()
                val pref = _transportPreference.value
                val latestSnapshot = AtomicReference<HostSnapshot?>(null)
                val ttlMs = ProtocolConstants.BOOTSTRAP_TTL_SECONDS * 1000L

                val multi = connectionManager.startMultiTransportHost(
                    session = HostingSession(issued.sessionId, serviceName = _deviceNickname.value),
                    captureClientCert = true,
                    preference = pref,
                    acceptTimeoutMs = ttlMs,
                    onSnapshotChanged = { snap -> latestSnapshot.set(snap) },
                )
                activeHostHandle = multi

                val countdownJob = launch {
                    var cachedSnap: HostSnapshot? = null
                    var cachedQr: HostQrState? = null
                    val flags = if (isReverse) 0x00 else 0x01
                    val linkPrefix = if (useAppLinkFormat) LINK_BASE else null

                    while (isActive) {
                        val rem = (issued.expiryEpochSec - System.currentTimeMillis() / 1000L).toInt()
                        if (rem <= 0) {
                            multi.close()
                            break
                        }
                        val snap = latestSnapshot.get()
                        if (snap != null && snap.candidates.isNotEmpty()) {
                            if (snap !== cachedSnap || cachedQr == null) {
                                cachedSnap = snap
                                val payload = BootstrapPayload(
                                    flags = flags,
                                    sessionId = issued.sessionId,
                                    token = issued.token,
                                    certFingerprintSha256 = identity.fingerprintSha256,
                                    expiryEpochSec = issued.expiryEpochSec,
                                    nickname = _deviceNickname.value,
                                    candidates = snap.candidates,
                                )
                                cachedQr = HostQrState(
                                    qrText = payload.encodeQrText(linkPrefix),
                                    endpointLabel = summarizeCandidatesEndpoint(snap.candidates),
                                    transportSummary = snap.activeTransportLabels.joinToString(" + "),
                                    expiresInSec = rem,
                                    reverseMode = isReverse,
                                    missingRequirements = snap.missingRequirements,
                                )
                            }
                            _sessionState.value = SessionUiState.Hosting(cachedQr.copy(expiresInSec = rem))
                        } else if (snap != null && snap.setupFinished && snap.candidates.isEmpty()) {
                            break
                        }
                        delay(250L)
                    }
                }

                val channel = try {
                    multi.acceptFirstClient(ttlMs)
                } finally {
                    countdownJob.cancel()
                }

                activeChannel = channel
                val peerFpHex = extractPeerFingerprintHex(channel)
                if (reverseSendFiles == null) {
                    runHostReceiveOrSasSession(channel, peerFpHex)
                } else {
                    withTransferLocks {
                        val peerIdentity = withContext(Dispatchers.IO) {
                            ProtocolHandshake.hostWithToken(
                                channel.input,
                                channel.output,
                                _deviceNickname.value,
                                tokenStore,
                            )
                        }
                        sendPickedFilesOverChannel(
                            channel = channel,
                            files = reverseSendFiles,
                            peerName = peerIdentity.deviceName,
                            peerFpHex = peerFpHex,
                        )
                    }
                }
            } catch (_: CancellationException) {
                _sessionState.value = SessionUiState.Idle
            } catch (e: TransportHostUnavailableException) {
                _sessionState.value = SessionUiState.Failed(
                    message = "Could not start hosting on any enabled transport",
                    logs = e.failureLogs,
                    missingRequirements = e.missingRequirements,
                )
            } catch (t: Throwable) {
                _sessionState.value = SessionUiState.Failed(
                    message = t.message ?: if (isReverse) "Reverse send failed" else "Receive host failed",
                )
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
            _sessionState.value = SessionUiState.Connecting()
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
                    preference = _transportPreference.value,
                    onAttemptProgress = { type ->
                        _sessionState.value = SessionUiState.Connecting(displayAttemptLabel(type))
                    },
                    onManualWifiJoinPrompt = { ssid, passphrase ->
                        val d = CompletableDeferred<Boolean>()
                        manualWifiDecision = d
                        _sessionState.value = SessionUiState.AwaitingManualWifiJoin(
                            PendingManualWifiJoinUi(ssid, passphrase),
                        )
                        val proceed = d.await()
                        if (proceed) {
                            _sessionState.value = SessionUiState.Connecting("Local Hotspot (Wi-Fi Join)")
                        }
                        proceed
                    },
                )
                val channel = connResult.channel
                if (channel == null) {
                    _sessionState.value = SessionUiState.Failed(
                        message = "Could not connect over any available transport",
                        logs = connResult.failureLogs,
                        missingRequirements = connResult.missingRequirements,
                    )
                    return@launch
                }
                activeChannel = channel
                val peerFpHex = HistoryDatabase.toHex(payload.certFingerprintSha256)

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
                        sendPickedFilesOverChannel(
                            channel = channel,
                            files = filesToSendIfSender,
                            peerName = payload.nickname,
                            peerFpHex = peerFpHex,
                        )
                    } else {
                        receiveOverChannel(channel, payload.nickname, peerFpHex)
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
            _sessionState.value = SessionUiState.Connecting("LAN Wi-Fi (TLS)")
            try {
                val channel = lanTransport.connectWithPolicy(
                    hostIp = hostIp.trim(),
                    port = port,
                    trustPolicy = TlsTrustPolicy.SasCapture,
                )
                activeChannel = channel
                val peerFp = channel.peerCertFingerprintSha256
                    ?: error("Missing peer cert fingerprint")
                val peerFpHex = HistoryDatabase.toHex(peerFp)

                withTransferLocks {
                    val peerIdentity = withContext(Dispatchers.IO) {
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
                    sendPickedFilesOverChannel(
                        channel = channel,
                        files = files,
                        peerName = peerIdentity.deviceName,
                        peerFpHex = peerFpHex,
                    )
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

    fun respondToManualWifiJoin(accepted: Boolean) {
        manualWifiDecision?.complete(accepted)
        manualWifiDecision = null
    }

    fun respondToSas(accepted: Boolean) {
        sasDecision?.complete(accepted)
        sasDecision = null
    }

    fun respondToOffer(accepted: Boolean, trustDevice: Boolean = false) {
        offerDecision?.complete(OfferDecision(accepted = accepted, trustDevice = trustDevice))
        offerDecision = null
    }

    fun cancelActiveSession() {
        manualWifiDecision?.cancel()
        manualWifiDecision = null
        sasDecision?.cancel()
        sasDecision = null
        offerDecision?.cancel()
        offerDecision = null
        activeJob?.cancel()
        activeJob = null
        cleanupHandles()
        _sessionState.value = SessionUiState.Idle
    }

    private suspend fun runHostReceiveOrSasSession(
        channel: DuplexChannel,
        peerFpHex: String?,
    ) {
        withTransferLocks {
            val peerIdentity = withContext(Dispatchers.IO) {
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
                        val tlsChannel = channel as? TlsDuplexChannel ?: throw ProtocolException(
                            dev.offlineshare.protocol.ProtocolErrorCode.UNAUTHENTICATED,
                            "TLS certificate required for SAS mode",
                        )
                        val peerFp = tlsChannel.peerCertFingerprintSha256 ?: throw ProtocolException(
                            dev.offlineshare.protocol.ProtocolErrorCode.UNAUTHENTICATED,
                            "Client cert required for SAS mode",
                        )
                        if (hello.authMaterial.size != 32) {
                            throw ProtocolException(
                                dev.offlineshare.protocol.ProtocolErrorCode.PROTOCOL_VIOLATION,
                                "Invalid SAS commitment length",
                            )
                        }
                        val nonceB = ByteArray(32).also { SecureRandom().nextBytes(it) }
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
                            responderCertFpSha256 = tlsChannel.localCertFingerprintSha256,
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
            receiveOverChannel(channel, peerIdentity.deviceName, peerFpHex)
        }
    }

    private suspend fun sendPickedFilesOverChannel(
        channel: DuplexChannel,
        files: List<PickedFile>,
        peerName: String,
        peerFpHex: String?,
    ) {
        val sources = FilePickerHelper.toSendSources(files, appContext.contentResolver)
        val label = channel.transportDisplayLabel
        val startMs = System.currentTimeMillis()
        try {
            val result = engine.sendBatch(
                input = channel.input,
                output = channel.output,
                sources = sources,
            ) { progress ->
                val slowHint = isSlowLan(channel, progress.totalBytesTransferred, progress.bytesPerSecond)
                _sessionState.value = SessionUiState.Transferring(
                    progress = progress,
                    transportLabel = label,
                    slowLanHint = slowHint,
                )
            }
            withContext(Dispatchers.IO) {
                historyDb.recordTransfer(
                    batchIdHex = HistoryDatabase.toHex(result.batchId),
                    direction = TransferDirection.SENDING.name,
                    peerName = peerName,
                    peerCertFpHex = peerFpHex,
                    transportLabel = label,
                    totalFiles = result.filesTransferred,
                    totalBytes = result.totalBytes,
                    avgBytesPerSec = result.averageBytesPerSec,
                    status = "COMPLETED",
                    errorMessage = null,
                    items = files.map { f ->
                        TransferRecordItem(
                            relativePath = f.relativePath,
                            kind = f.itemKind.name,
                            sizeBytes = f.sizeBytes,
                            savedLocation = null,
                            textPreview = f.inlineTextPayload,
                            status = "COMPLETED",
                        )
                    },
                    createdUtcMs = startMs,
                )
                refreshHistorySync()
            }
            val slowFinal = isSlowLan(channel, result.totalBytes, result.averageBytesPerSec)
            _sessionState.value = SessionUiState.Completed(
                direction = TransferDirection.SENDING,
                result = result,
                transportLabel = label,
                slowLanHint = slowFinal,
            )
        } catch (t: Throwable) {
            recordFailedTransfer(
                direction = TransferDirection.SENDING,
                peerName = peerName,
                peerFpHex = peerFpHex,
                label = label,
                items = files.map { f ->
                    TransferRecordItem(
                        relativePath = f.relativePath,
                        kind = f.itemKind.name,
                        sizeBytes = f.sizeBytes,
                        savedLocation = null,
                        textPreview = f.inlineTextPayload,
                        status = if (t is CancellationException) "CANCELLED" else "FAILED",
                    )
                },
                status = if (t is CancellationException) "CANCELLED" else "FAILED",
                errorMessage = t.message,
                startMs = startMs,
            )
            throw t
        }
    }

    private suspend fun receiveOverChannel(
        channel: DuplexChannel,
        peerName: String,
        peerFpHex: String?,
    ) {
        val label = channel.transportDisplayLabel
        val startMs = System.currentTimeMillis()
        val savedItems = CopyOnWriteArrayList<SavedItemSummary>()
        var capturedOffer: ProtocolMessage.Offer? = null

        fileSaver.beginSession(peerFpHex.orEmpty()) { summary ->
            savedItems += summary
        }
        try {
            val result = engine.receiveBatch(
                input = channel.input,
                output = channel.output,
                sink = fileSaver,
                peerFingerprintHex = peerFpHex.orEmpty(),
                confirmOffer = { offer ->
                    capturedOffer = offer
                    val existingTrust = withContext(Dispatchers.IO) {
                        peerFpHex?.let { historyDb.getTrustedDevice(it) }
                    }
                    if (existingTrust?.autoAccept == true && peerFpHex != null) {
                        withContext(Dispatchers.IO) {
                            historyDb.upsertTrustedDevice(peerFpHex, peerName, autoAccept = true)
                            refreshHistorySync()
                        }
                        true
                    } else {
                        val d = CompletableDeferred<OfferDecision>()
                        offerDecision = d
                        _sessionState.value = SessionUiState.AwaitingOfferConfirm(
                            PendingOfferUi(
                                peerName = peerName,
                                peerCertFpHex = peerFpHex,
                                isTrustedDevice = existingTrust != null,
                                offer = offer,
                                availableFreeBytes = fileSaver.availableFreeBytes(),
                            ),
                        )
                        val decision = d.await()
                        if (decision.accepted && decision.trustDevice && peerFpHex != null) {
                            withContext(Dispatchers.IO) {
                                historyDb.upsertTrustedDevice(peerFpHex, peerName, autoAccept = true)
                                refreshHistorySync()
                            }
                        } else if (decision.accepted && existingTrust != null && peerFpHex != null) {
                            withContext(Dispatchers.IO) {
                                historyDb.upsertTrustedDevice(peerFpHex, peerName, autoAccept = existingTrust.autoAccept)
                                refreshHistorySync()
                            }
                        }
                        decision.accepted
                    }
                },
            ) { progress ->
                _sessionState.value = SessionUiState.Transferring(
                    progress = progress,
                    transportLabel = label,
                    slowLanHint = isSlowLan(channel, progress.totalBytesTransferred, progress.bytesPerSecond),
                )
            }

            withContext(Dispatchers.IO) {
                historyDb.recordTransfer(
                    batchIdHex = HistoryDatabase.toHex(result.batchId),
                    direction = TransferDirection.RECEIVING.name,
                    peerName = peerName,
                    peerCertFpHex = peerFpHex,
                    transportLabel = label,
                    totalFiles = result.filesTransferred,
                    totalBytes = result.totalBytes,
                    avgBytesPerSec = result.averageBytesPerSec,
                    status = "COMPLETED",
                    errorMessage = null,
                    items = savedItems.map { s ->
                        TransferRecordItem(
                            relativePath = s.relativePath,
                            kind = s.kind.name,
                            sizeBytes = s.sizeBytes,
                            savedLocation = s.savedLocation,
                            textPreview = s.textPreview,
                            status = "COMPLETED",
                        )
                    },
                    createdUtcMs = startMs,
                )
                refreshHistorySync()
            }

            val receivedTexts = savedItems.filter {
                (it.kind == OfferItemKind.TEXT_UTF8 || it.kind == OfferItemKind.VCARD) &&
                    !it.textPreview.isNullOrEmpty()
            }
            _sessionState.value = SessionUiState.Completed(
                direction = TransferDirection.RECEIVING,
                result = result,
                transportLabel = label,
                slowLanHint = isSlowLan(channel, result.totalBytes, result.averageBytesPerSec),
                receivedTexts = receivedTexts,
            )
        } catch (t: Throwable) {
            val offerItems = capturedOffer?.items.orEmpty()
            val status = when {
                savedItems.isNotEmpty() -> "PARTIAL"
                t is CancellationException -> "CANCELLED"
                else -> "FAILED"
            }
            if (offerItems.isNotEmpty()) {
                val savedByPath = savedItems.associateBy { it.relativePath }
                recordFailedTransfer(
                    direction = TransferDirection.RECEIVING,
                    peerName = peerName,
                    peerFpHex = peerFpHex,
                    label = label,
                    items = offerItems.map { oi ->
                        val saved = savedByPath[oi.relativePath]
                        TransferRecordItem(
                            relativePath = oi.relativePath,
                            kind = oi.kind.name,
                            sizeBytes = oi.sizeBytes,
                            savedLocation = saved?.savedLocation,
                            textPreview = saved?.textPreview,
                            status = if (saved != null) "COMPLETED" else status,
                        )
                    },
                    status = status,
                    errorMessage = t.message,
                    startMs = startMs,
                )
            }
            throw t
        } finally {
            fileSaver.endSession()
        }
    }

    private suspend fun recordFailedTransfer(
        direction: TransferDirection,
        peerName: String,
        peerFpHex: String?,
        label: String,
        items: List<TransferRecordItem>,
        status: String,
        errorMessage: String?,
        startMs: Long,
    ) {
        withContext(Dispatchers.IO) {
            runCatching {
                historyDb.recordTransfer(
                    batchIdHex = "00",
                    direction = direction.name,
                    peerName = peerName,
                    peerCertFpHex = peerFpHex,
                    transportLabel = label,
                    totalFiles = items.size,
                    totalBytes = items.sumOf { it.sizeBytes },
                    avgBytesPerSec = 0L,
                    status = status,
                    errorMessage = errorMessage,
                    items = items,
                    createdUtcMs = startMs,
                )
                refreshHistorySync()
            }
        }
    }

    private fun extractPeerFingerprintHex(channel: DuplexChannel): String? =
        (channel as? TlsDuplexChannel)?.peerCertFingerprintSha256?.let(HistoryDatabase::toHex)

    private fun isSlowLan(channel: DuplexChannel, bytesTransferred: Long, bytesPerSec: Long): Boolean =
        channel.transportType == BootstrapCandidateType.LAN_IPV4_TCP &&
            bytesTransferred >= 20L * 1024L * 1024L &&
            bytesPerSec in 1L until (4L * 1024L * 1024L)

    private fun summarizeCandidatesEndpoint(candidates: List<BootstrapCandidate>): String {
        val count = candidates.size
        val lan = candidates.filterIsInstance<BootstrapCandidate.LanIpv4Tcp>().firstOrNull()
        if (lan != null) {
            val ip = runCatching { InetAddress.getByAddress(lan.addressBytes).hostAddress }.getOrNull() ?: "0.0.0.0"
            return "$ip:${lan.port} • $count routes"
        }
        val wfd = candidates.filterIsInstance<BootstrapCandidate.WifiDirect>().firstOrNull()
        if (wfd != null) {
            return "P2P :${wfd.port} • $count routes"
        }
        val hs = candidates.filterIsInstance<BootstrapCandidate.LocalHotspot>().firstOrNull()
        if (hs != null) {
            return "Hotspot :${hs.port}"
        }
        return "$count routes"
    }

    private fun displayAttemptLabel(type: BootstrapCandidateType): String = when (type) {
        BootstrapCandidateType.LAN_IPV4_TCP, BootstrapCandidateType.LAN_IPV6_TCP -> "LAN Wi-Fi (TLS)"
        BootstrapCandidateType.WIFI_DIRECT -> "Wi-Fi Direct"
        BootstrapCandidateType.LOCAL_HOTSPOT -> "Local Hotspot"
        else -> type.name
    }

    private suspend inline fun <T> withTransferLocks(block: () -> T): T {
        TransferForegroundService.start(appContext)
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
            TransferForegroundService.stop(appContext)
        }
    }

    private fun cleanupHandles() {
        runCatching { activeChannel?.close() }
        activeChannel = null
        runCatching { activeHostHandle?.close() }
        activeHostHandle = null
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
