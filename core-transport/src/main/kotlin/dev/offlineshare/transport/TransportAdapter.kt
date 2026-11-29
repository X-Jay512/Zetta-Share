package dev.offlineshare.transport

import dev.offlineshare.protocol.BootstrapCandidate
import dev.offlineshare.protocol.BootstrapCandidateType
import java.io.Closeable
import java.io.InputStream
import java.io.OutputStream

/**
 * Abstract bidirectional byte channel produced by any [TransportAdapter].
 * In Phase 1, channels are wrapped in TLS (1.3 / 1.2 fallback) before passing to protocol handlers.
 */
interface DuplexChannel : Closeable {
    val transportType: BootstrapCandidateType
    val input: InputStream
    val output: OutputStream
    val peerDescription: String
}

sealed interface TransportRequirement {
    data class Permission(val androidPermission: String) : TransportRequirement
    data object WifiDisabled : TransportRequirement
    data object LocationToggleDisabled : TransportRequirement
    data object ActiveVpnConflict : TransportRequirement
    data object HotspotConflict : TransportRequirement
}

data class HostingSession(
    val sessionId: ByteArray,
    val preferredPort: Int = 0,
    val serviceName: String,
) {
    override fun equals(other: Any?): Boolean =
        other is HostingSession &&
            preferredPort == other.preferredPort &&
            serviceName == other.serviceName &&
            sessionId.contentEquals(other.sessionId)

    override fun hashCode(): Int {
        var res = sessionId.contentHashCode()
        res = 31 * res + preferredPort
        res = 31 * res + serviceName.hashCode()
        return res
    }
}

interface TransportHostHandle : Closeable {
    val candidates: List<BootstrapCandidate>
    suspend fun accept(timeoutMs: Long): DuplexChannel
}

data class CandidateFailureLog(
    val transportType: BootstrapCandidateType,
    val stage: String,
    val reasonCode: String,
    val elapsedMs: Long,
)

/**
 * Contract implemented by every physical/link transport (LAN TCP, Wi-Fi Direct, LocalOnlyHotspot, etc.).
 */
interface TransportAdapter {
    val type: BootstrapCandidateType
    val priority: Int

    fun isSupported(): Boolean
    fun missingRequirements(): List<TransportRequirement>
    suspend fun host(session: HostingSession): TransportHostHandle
    suspend fun connect(candidate: BootstrapCandidate, timeoutMs: Long): DuplexChannel
    suspend fun close()
}
