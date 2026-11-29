package dev.offlineshare.transport

import dev.offlineshare.protocol.BootstrapCandidate
import dev.offlineshare.protocol.BootstrapCandidateType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import java.io.Closeable
import java.io.IOException
import java.net.ConnectException
import java.net.InetAddress
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLException

data class ConnectionAttemptResult(
    val channel: DuplexChannel?,
    val failureLogs: List<CandidateFailureLog>,
    val missingRequirements: List<TransportRequirement> = emptyList(),
)

data class HostSnapshot(
    val candidates: List<BootstrapCandidate>,
    val activeTransportLabels: List<String>,
    val missingRequirements: List<TransportRequirement>,
    val failureLogs: List<CandidateFailureLog>,
    val setupFinished: Boolean,
)

class TransportHostUnavailableException(
    val failureLogs: List<CandidateFailureLog>,
    val missingRequirements: List<TransportRequirement>,
    message: String = "No transport host could be started",
) : IOException(message)

/**
 * Coordinates transport selection, fast 1.5 s LAN timeout fallback to Wi-Fi Direct /
 * LocalOnlyHotspot, multi-transport concurrent hosting, and redacted failure logs.
 */
class ConnectionManager(
    adapters: List<TransportAdapter>,
) {
    private val sortedAdapters = adapters.sortedBy { it.priority }

    fun adaptersFor(preference: TransportPreference): List<TransportAdapter> =
        when (preference) {
            TransportPreference.AUTO -> sortedAdapters
            TransportPreference.LAN_ONLY -> sortedAdapters.filter {
                it.type == BootstrapCandidateType.LAN_IPV4_TCP ||
                    it.type == BootstrapCandidateType.LAN_IPV6_TCP
            }
            TransportPreference.WIFI_DIRECT_ONLY -> sortedAdapters.filter {
                it.type == BootstrapCandidateType.WIFI_DIRECT
            }
            TransportPreference.LOCAL_HOTSPOT_ONLY -> sortedAdapters.filter {
                it.type == BootstrapCandidateType.LOCAL_HOTSPOT
            }
        }

    fun collectMissingRequirements(
        preference: TransportPreference = TransportPreference.AUTO,
    ): List<TransportRequirement> =
        adaptersFor(preference)
            .flatMap { adapter -> runCatching { adapter.missingRequirements() }.getOrDefault(emptyList()) }
            .distinct()

    suspend fun connectToCandidates(
        candidates: List<BootstrapCandidate>,
        trustPolicy: TlsTrustPolicy,
        lanTimeoutMs: Long = DEFAULT_LAN_TIMEOUT_MS,
        fallbackTimeoutMs: Long = DEFAULT_FALLBACK_TIMEOUT_MS,
        preference: TransportPreference = TransportPreference.AUTO,
        onAttemptProgress: ((BootstrapCandidateType) -> Unit)? = null,
        onManualWifiJoinPrompt: (suspend (ssid: String, passphrase: String) -> Boolean)? = null,
    ): ConnectionAttemptResult {
        val failureLogs = ArrayList<CandidateFailureLog>()
        val missingRequirements = LinkedHashSet<TransportRequirement>()
        val activeAdapters = adaptersFor(preference)

        for (adapter in activeAdapters) {
            val matchingCandidates = candidates.filter { matchesAdapter(adapter.type, it.type) }
            if (matchingCandidates.isEmpty()) continue

            if (adapter !is WifiDirectTransport && !adapter.isSupported()) {
                failureLogs += CandidateFailureLog(
                    transportType = adapter.type,
                    stage = "connect",
                    reasonCode = "UNSUPPORTED",
                    elapsedMs = 0L,
                )
                continue
            }

            if (adapter !is LanTcpTransport && adapter !is WifiDirectTransport && adapter !is LocalHotspotTransport) {
                val missing = runCatching { adapter.missingRequirements() }.getOrDefault(emptyList())
                if (missing.isNotEmpty()) {
                    missingRequirements += missing
                    failureLogs += CandidateFailureLog(
                        transportType = adapter.type,
                        stage = "connect",
                        reasonCode = reasonCodeForRequirement(missing.first()),
                        elapsedMs = 0L,
                    )
                    continue
                }
            }

            for (candidate in matchingCandidates) {
                currentCoroutineContext().ensureActive()
                onAttemptProgress?.invoke(candidate.type)

                val timeout = if (candidate.type == BootstrapCandidateType.LAN_IPV4_TCP ||
                    candidate.type == BootstrapCandidateType.LAN_IPV6_TCP
                ) {
                    lanTimeoutMs
                } else {
                    fallbackTimeoutMs
                }

                val startNs = System.nanoTime()
                try {
                    val channel = withTimeout(timeout) {
                        connectSingle(adapter, candidate, timeout, trustPolicy, onManualWifiJoinPrompt)
                    }
                    return ConnectionAttemptResult(
                        channel = channel,
                        failureLogs = failureLogs,
                        missingRequirements = missingRequirements.toList(),
                    )
                } catch (e: TimeoutCancellationException) {
                    failureLogs += CandidateFailureLog(
                        transportType = candidate.type,
                        stage = "connect",
                        reasonCode = "TIMEOUT",
                        elapsedMs = elapsedSinceNs(startNs),
                    )
                } catch (e: CancellationException) {
                    currentCoroutineContext().ensureActive()
                    throw e
                } catch (e: TransportBlockerException) {
                    missingRequirements += e.requirement
                    failureLogs += CandidateFailureLog(
                        transportType = candidate.type,
                        stage = "connect",
                        reasonCode = reasonCodeForRequirement(e.requirement),
                        elapsedMs = elapsedSinceNs(startNs),
                    )
                } catch (t: Throwable) {
                    failureLogs += CandidateFailureLog(
                        transportType = candidate.type,
                        stage = "connect",
                        reasonCode = redactFailureReason(t),
                        elapsedMs = elapsedSinceNs(startNs),
                    )
                }
            }
        }

        if (missingRequirements.isEmpty()) {
            for (adapter in activeAdapters) {
                if (candidates.none { matchesAdapter(adapter.type, it.type) }) continue
                missingRequirements += runCatching { adapter.missingRequirements() }.getOrDefault(emptyList())
            }
        }

        return ConnectionAttemptResult(
            channel = null,
            failureLogs = failureLogs,
            missingRequirements = missingRequirements.toList(),
        )
    }

    /**
     * Launches all eligible transports concurrently for Receive or Reverse-QR hosting:
     * 1) LAN TCP starts immediately so a fast QR is rendered without waiting for P2P/SoftAP.
     * 2) Wi-Fi Direct group starts in parallel; if unavailable/unsupported/failed in AUTO mode,
     *    falls back automatically to LocalOnlyHotspot.
     * 3) Calls [onSnapshotChanged] as candidates appear so the QR refreshes live.
     * 4) Closes unused handles immediately once any handle accepts a peer.
     */
    fun startMultiTransportHost(
        session: HostingSession,
        captureClientCert: Boolean,
        preference: TransportPreference = TransportPreference.AUTO,
        acceptTimeoutMs: Long = 180_000L,
        onSnapshotChanged: (HostSnapshot) -> Unit = {},
    ): MultiTransportHostHandle {
        val multi = MultiTransportHostHandle(acceptTimeoutMs)
        val activeAdapters = adaptersFor(preference)

        multi.launchSetup {
            val lanAdapter = activeAdapters.firstOrNull {
                it.type == BootstrapCandidateType.LAN_IPV4_TCP ||
                    it.type == BootstrapCandidateType.LAN_IPV6_TCP
            }
            if (lanAdapter != null) {
                startSingleHost(
                    adapter = lanAdapter,
                    session = session,
                    captureClientCert = captureClientCert,
                    requireNonEmptyCandidates = true,
                    multi = multi,
                    acceptTimeoutMs = acceptTimeoutMs,
                )
                onSnapshotChanged(multi.snapshot())
            }

            val directAdapters = activeAdapters
                .filter { it.priority >= 2 }
                .sortedBy { it.priority }

            for (adapter in directAdapters) {
                currentCoroutineContext().ensureActive()
                val started = startSingleHost(
                    adapter = adapter,
                    session = session,
                    captureClientCert = captureClientCert,
                    requireNonEmptyCandidates = true,
                    multi = multi,
                    acceptTimeoutMs = acceptTimeoutMs,
                )
                onSnapshotChanged(multi.snapshot())
                // In AUTO mode, only run one direct radio host (Wi-Fi Direct primary, else Hotspot).
                if (started && preference == TransportPreference.AUTO) {
                    break
                }
            }

            multi.markSetupFinished()
            onSnapshotChanged(multi.snapshot())
        }

        return multi
    }

    private suspend fun startSingleHost(
        adapter: TransportAdapter,
        session: HostingSession,
        captureClientCert: Boolean,
        requireNonEmptyCandidates: Boolean,
        multi: MultiTransportHostHandle,
        acceptTimeoutMs: Long,
    ): Boolean {
        val startNs = System.nanoTime()
        return try {
            if (!adapter.isSupported()) {
                multi.recordFailure(
                    CandidateFailureLog(adapter.type, "host", "UNSUPPORTED", elapsedSinceNs(startNs)),
                    null,
                )
                return false
            }

            val reqs = runCatching { adapter.missingRequirements() }.getOrDefault(emptyList())
            val nonBlockingOnly = adapter is LanTcpTransport
            val fatalReqs = if (nonBlockingOnly) {
                reqs.filter { it !is TransportRequirement.ActiveVpnConflict }
            } else {
                reqs
            }
            if (fatalReqs.isNotEmpty()) {
                reqs.forEach { r ->
                    multi.recordFailure(
                        CandidateFailureLog(adapter.type, "host", reasonCodeForRequirement(r), elapsedSinceNs(startNs)),
                        r,
                    )
                }
                return false
            }
            reqs.forEach { multi.recordRequirementOnly(it) }

            val handle = when (adapter) {
                is LanTcpTransport -> adapter.hostWithPolicy(session, captureClientCert)
                is WifiDirectTransport -> adapter.hostWithPolicy(session, captureClientCert)
                is LocalHotspotTransport -> adapter.hostWithPolicy(session, captureClientCert)
                else -> adapter.host(session)
            }

            if (requireNonEmptyCandidates && handle.candidates.isEmpty()) {
                runCatching { handle.close() }
                multi.recordFailure(
                    CandidateFailureLog(adapter.type, "host", "NO_ADDRESS", elapsedSinceNs(startNs)),
                    null,
                )
                return false
            }

            val label = displayLabelForType(adapter.type, handle.candidates)
            multi.addHandle(label, handle, acceptTimeoutMs)
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: TransportBlockerException) {
            multi.recordFailure(
                CandidateFailureLog(adapter.type, "host", reasonCodeForRequirement(e.requirement), elapsedSinceNs(startNs)),
                e.requirement,
            )
            false
        } catch (t: Throwable) {
            multi.recordFailure(
                CandidateFailureLog(adapter.type, "host", redactFailureReason(t), elapsedSinceNs(startNs)),
                null,
            )
            false
        }
    }

    private suspend fun connectSingle(
        adapter: TransportAdapter,
        candidate: BootstrapCandidate,
        timeoutMs: Long,
        trustPolicy: TlsTrustPolicy,
        onManualWifiJoinPrompt: (suspend (ssid: String, passphrase: String) -> Boolean)?,
    ): DuplexChannel {
        return when {
            adapter is LanTcpTransport && candidate is BootstrapCandidate.LanIpv4Tcp -> {
                val ip = InetAddress.getByAddress(candidate.addressBytes).hostAddress
                    ?: throw IOException("Invalid IPv4 bytes")
                adapter.connectWithPolicy(
                    hostIp = ip,
                    port = candidate.port,
                    timeoutMs = timeoutMs,
                    trustPolicy = trustPolicy,
                )
            }
            adapter is WifiDirectTransport && candidate is BootstrapCandidate.WifiDirect -> {
                adapter.connectWithPolicy(
                    candidate = candidate,
                    timeoutMs = timeoutMs,
                    trustPolicy = trustPolicy,
                    onManualWifiJoinPrompt = onManualWifiJoinPrompt,
                )
            }
            adapter is LocalHotspotTransport && candidate is BootstrapCandidate.LocalHotspot -> {
                adapter.connectWithPolicy(
                    candidate = candidate,
                    timeoutMs = timeoutMs,
                    trustPolicy = trustPolicy,
                    onManualWifiJoinPrompt = onManualWifiJoinPrompt,
                )
            }
            else -> adapter.connect(candidate, timeoutMs)
        }
    }

    private fun matchesAdapter(adapterType: BootstrapCandidateType, candidateType: BootstrapCandidateType): Boolean =
        adapterType == candidateType

    private fun displayLabelForType(
        type: BootstrapCandidateType,
        candidates: List<BootstrapCandidate>,
    ): String = when (type) {
        BootstrapCandidateType.LAN_IPV4_TCP, BootstrapCandidateType.LAN_IPV6_TCP -> "LAN Wi-Fi"
        BootstrapCandidateType.WIFI_DIRECT -> {
            val wfd = candidates.filterIsInstance<BootstrapCandidate.WifiDirect>().firstOrNull()
            if (wfd?.bandCode == WifiDirectTransport.BAND_CODE_5GHZ) "Wi-Fi Direct (5 GHz)" else "Wi-Fi Direct"
        }
        BootstrapCandidateType.LOCAL_HOTSPOT -> "Local Hotspot"
        else -> type.name
    }

    private fun elapsedSinceNs(startNs: Long): Long =
        ((System.nanoTime() - startNs) / 1_000_000L).coerceAtLeast(0L)

    companion object {
        const val DEFAULT_LAN_TIMEOUT_MS: Long = 1_500L
        const val DEFAULT_FALLBACK_TIMEOUT_MS: Long = 15_000L

        internal fun reasonCodeForRequirement(req: TransportRequirement): String = when (req) {
            is TransportRequirement.Permission -> "MISSING_PERMISSION"
            TransportRequirement.WifiDisabled -> "MISSING_WIFI"
            TransportRequirement.LocationToggleDisabled -> "MISSING_LOCATION"
            TransportRequirement.ActiveVpnConflict -> "ACTIVE_VPN"
            TransportRequirement.HotspotConflict -> "HOTSPOT_CONFLICT"
        }

        internal fun redactFailureReason(t: Throwable): String = when (t) {
            is SocketTimeoutException, is TimeoutCancellationException -> "TIMEOUT"
            is ConnectException -> "CONNECTION_REFUSED"
            is NoRouteToHostException -> "NO_ROUTE"
            is SSLException -> "TLS_FAILED"
            is CancellationException -> "CANCELLED"
            is IOException -> "IO_ERROR"
            else -> "FAILED"
        }
    }
}

class MultiTransportHostHandle internal constructor(
    private val defaultAcceptTimeoutMs: Long,
) : Closeable {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Any()
    private val handles = CopyOnWriteArrayList<TransportHostHandle>()
    private val labels = CopyOnWriteArrayList<String>()
    private val failureLogs = CopyOnWriteArrayList<CandidateFailureLog>()
    private val requirements = CopyOnWriteArrayList<TransportRequirement>()
    private val setupFinished = AtomicBoolean(false)
    private val closed = AtomicBoolean(false)
    private val winnerClaimed = AtomicBoolean(false)
    private val activeAcceptCount = AtomicInteger(0)

    @Volatile
    private var winnerHandle: TransportHostHandle? = null

    private val acceptJobs = CopyOnWriteArrayList<Job>()
    private var setupJob: Job? = null
    private val winnerDeferred = CompletableDeferred<DuplexChannel>()

    internal fun launchSetup(block: suspend () -> Unit) {
        setupJob = scope.launch { block() }
    }

    internal fun addHandle(label: String, handle: TransportHostHandle, acceptTimeoutMs: Long) {
        if (closed.get() || winnerClaimed.get()) {
            runCatching { handle.close() }
            return
        }
        synchronized(lock) {
            if (closed.get() || winnerClaimed.get()) {
                runCatching { handle.close() }
                return
            }
            handles += handle
            if (label !in labels) labels += label
        }

        activeAcceptCount.incrementAndGet()
        val job = scope.launch {
            try {
                val ch = handle.accept(acceptTimeoutMs)
                if (winnerClaimed.compareAndSet(false, true)) {
                    winnerHandle = handle
                    // Close server sockets only on winner; onCloseHook owns radio link lifetime.
                    runCatching { handle.closeAcceptingKeepLink() }
                    closeOtherHandles(except = handle)
                    setupJob?.cancel()
                    winnerDeferred.complete(ch)
                } else {
                    runCatching { ch.close() }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                failureLogs += CandidateFailureLog(
                    transportType = handle.candidates.firstOrNull()?.type ?: BootstrapCandidateType.LAN_IPV4_TCP,
                    stage = "accept",
                    reasonCode = ConnectionManager.redactFailureReason(t),
                    elapsedMs = 0L,
                )
            }
        }
        job.invokeOnCompletion {
            activeAcceptCount.decrementAndGet()
            checkIfAllFailed()
        }
        acceptJobs += job
    }

    internal fun recordFailure(log: CandidateFailureLog, requirement: TransportRequirement?) {
        failureLogs += log
        if (requirement != null && requirement !in requirements) {
            requirements += requirement
        }
    }

    internal fun recordRequirementOnly(requirement: TransportRequirement) {
        if (requirement !in requirements) {
            requirements += requirement
        }
    }

    internal fun markSetupFinished() {
        setupFinished.set(true)
        checkIfAllFailed()
    }

    private fun checkIfAllFailed() {
        if (!setupFinished.get() || winnerClaimed.get() || winnerDeferred.isCompleted) return
        val noHandlesStarted = handles.isEmpty()
        val allAcceptsDone = activeAcceptCount.get() <= 0
        if (noHandlesStarted || allAcceptsDone) {
            winnerDeferred.completeExceptionally(
                TransportHostUnavailableException(
                    failureLogs = failureLogs.toList(),
                    missingRequirements = requirements.toList(),
                ),
            )
        }
    }

    fun snapshot(): HostSnapshot {
        val allCandidates = handles.flatMap { it.candidates }
        return HostSnapshot(
            candidates = allCandidates,
            activeTransportLabels = labels.toList(),
            missingRequirements = requirements.toList(),
            failureLogs = failureLogs.toList(),
            setupFinished = setupFinished.get(),
        )
    }

    suspend fun acceptFirstClient(timeoutMs: Long = defaultAcceptTimeoutMs): DuplexChannel {
        checkIfAllFailed()
        return withTimeout(timeoutMs) {
            winnerDeferred.await()
        }
    }

    private fun closeOtherHandles(except: TransportHostHandle?) {
        for (h in handles) {
            if (h !== except) {
                runCatching { h.close() }
            }
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        setupJob?.cancel()
        acceptJobs.forEach { it.cancel() }
        val winner = winnerHandle
        for (h in handles) {
            if (winner != null && h === winner) {
                runCatching { h.closeAcceptingKeepLink() }
            } else {
                runCatching { h.close() }
            }
        }
        if (!winnerDeferred.isCompleted) {
            winnerDeferred.cancel()
        }
        scope.cancel()
    }
}
