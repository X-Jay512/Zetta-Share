package dev.offlineshare.transport

import dev.offlineshare.protocol.BootstrapCandidate
import dev.offlineshare.protocol.BootstrapCandidateType
import kotlinx.coroutines.CancellationException
import java.io.IOException

data class ConnectionAttemptResult(
    val channel: TlsDuplexChannel?,
    val failureLogs: List<CandidateFailureLog>,
)

/**
 * Evaluates bootstrap transport candidates in priority order with per-candidate timeouts,
 * cancellation safety, and clean redacted failure logs (no tokens, passwords, or filenames).
 */
class ConnectionManager(
    adapters: List<TransportAdapter>,
) {
    private val adaptersByType: Map<BootstrapCandidateType, TransportAdapter> =
        adapters.sortedBy { it.priority }.associateBy { it.type }

    suspend fun connectToCandidates(
        candidates: List<BootstrapCandidate>,
        trustPolicy: TlsTrustPolicy,
        lanTimeoutMs: Long = LanTcpTransport.DEFAULT_CONNECT_TIMEOUT_MS,
        fallbackTimeoutMs: Long = 10_000L,
    ): ConnectionAttemptResult {
        val logs = ArrayList<CandidateFailureLog>()
        val prioritized = candidates.sortedBy { adaptersByType[it.type]?.priority ?: Int.MAX_VALUE }

        for (candidate in prioritized) {
            val adapter = adaptersByType[candidate.type]
            if (adapter == null || !adapter.isSupported()) {
                logs += CandidateFailureLog(
                    transportType = candidate.type,
                    stage = "precheck",
                    reasonCode = "ADAPTER_UNSUPPORTED",
                    elapsedMs = 0L,
                )
                continue
            }

            val missing = adapter.missingRequirements()
            val blocking = missing.filter { it !is TransportRequirement.ActiveVpnConflict }
            if (blocking.isNotEmpty()) {
                logs += CandidateFailureLog(
                    transportType = candidate.type,
                    stage = "requirements",
                    reasonCode = blocking.first()::class.simpleName ?: "MISSING_REQ",
                    elapsedMs = 0L,
                )
                continue
            }

            val timeout = if (candidate.type == BootstrapCandidateType.LAN_IPV4_TCP) {
                lanTimeoutMs
            } else {
                fallbackTimeoutMs
            }

            val startNs = System.nanoTime()
            try {
                val channel = when (adapter) {
                    is LanTcpTransport -> {
                        val lan = candidate as BootstrapCandidate.LanIpv4Tcp
                        val ip = java.net.InetAddress.getByAddress(lan.addressBytes).hostAddress!!
                        adapter.connectWithPolicy(ip, lan.port, timeout, trustPolicy)
                    }
                    else -> adapter.connect(candidate, timeout) as TlsDuplexChannel
                }
                return ConnectionAttemptResult(channel = channel, failureLogs = logs)
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
                val reason = classifyFailure(t)
                logs += CandidateFailureLog(
                    transportType = candidate.type,
                    stage = "connect",
                    reasonCode = reason,
                    elapsedMs = elapsedMs,
                )
            }
        }
        return ConnectionAttemptResult(channel = null, failureLogs = logs)
    }

    private fun classifyFailure(t: Throwable): String {
        val name = t::class.simpleName ?: "Error"
        return when {
            t is java.net.SocketTimeoutException -> "TIMEOUT_ISOLATED_OR_UNREACHABLE"
            t is javax.net.ssl.SSLHandshakeException -> "TLS_HANDSHAKE_FAILED"
            t is IOException -> "IO_$name"
            else -> name
        }
    }
}
