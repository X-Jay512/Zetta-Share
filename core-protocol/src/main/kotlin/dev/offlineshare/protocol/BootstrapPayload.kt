package dev.offlineshare.protocol

import java.nio.charset.StandardCharsets
import java.util.Base64

enum class BootstrapCandidateType(val code: Int) {
    LAN_IPV4_TCP(0x01),
    LAN_IPV6_TCP(0x02),
    WIFI_DIRECT(0x03),
    LOCAL_HOTSPOT(0x04),
    WIFI_AWARE(0x05),
    BLUETOOTH(0x06),
    ;

    companion object {
        private val byCode = entries.associateBy { it.code }
        fun fromCode(code: Int): BootstrapCandidateType? = byCode[code]
    }
}

sealed class BootstrapCandidate {
    abstract val type: BootstrapCandidateType

    data class LanIpv4Tcp(val addressBytes: ByteArray, val port: Int) : BootstrapCandidate() {
        init {
            require(addressBytes.size == 4) { "IPv4 requires 4 bytes" }
            require(port in 1..65535) { "Invalid port $port" }
        }

        override val type: BootstrapCandidateType = BootstrapCandidateType.LAN_IPV4_TCP

        override fun equals(other: Any?): Boolean =
            other is LanIpv4Tcp && port == other.port && addressBytes.contentEquals(other.addressBytes)

        override fun hashCode(): Int = 31 * addressBytes.contentHashCode() + port
    }

    data class WifiDirect(
        val bandCode: Int,
        val ssid: String,
        val passphrase: String,
        val port: Int,
    ) : BootstrapCandidate() {
        init {
            require(bandCode in 0..3) { "Invalid band code $bandCode" }
            require(port in 1..65535) { "Invalid port $port" }
        }

        override val type: BootstrapCandidateType = BootstrapCandidateType.WIFI_DIRECT
    }

    data class LocalHotspot(
        val ssid: String,
        val passphrase: String,
        val port: Int,
        val hostIpv4Bytes: ByteArray = ByteArray(4),
    ) : BootstrapCandidate() {
        init {
            require(hostIpv4Bytes.size == 4) { "IPv4 requires 4 bytes" }
            require(port in 1..65535) { "Invalid port $port" }
        }

        override val type: BootstrapCandidateType = BootstrapCandidateType.LOCAL_HOTSPOT

        override fun equals(other: Any?): Boolean =
            other is LocalHotspot &&
                ssid == other.ssid &&
                passphrase == other.passphrase &&
                port == other.port &&
                hostIpv4Bytes.contentEquals(other.hostIpv4Bytes)

        override fun hashCode(): Int {
            var res = ssid.hashCode()
            res = 31 * res + passphrase.hashCode()
            res = 31 * res + port
            res = 31 * res + hostIpv4Bytes.contentHashCode()
            return res
        }
    }

    data class Raw(
        override val type: BootstrapCandidateType,
        val payload: ByteArray,
    ) : BootstrapCandidate() {
        override fun equals(other: Any?): Boolean =
            other is Raw && type == other.type && payload.contentEquals(other.payload)

        override fun hashCode(): Int = 31 * type.hashCode() + payload.contentHashCode()
    }
}

data class BootstrapPayload(
    val flags: Int,
    val sessionId: ByteArray,
    val token: ByteArray,
    val certFingerprintSha256: ByteArray,
    val expiryEpochSec: Long,
    val nickname: String,
    val candidates: List<BootstrapCandidate>,
) {
    init {
        require(flags in 0..0xFF) { "Invalid flags $flags" }
        require(sessionId.size == 16) { "sessionId must be 16 bytes" }
        require(token.size == 16) { "token must be 16 bytes" }
        require(certFingerprintSha256.size == 32) { "certFingerprintSha256 must be 32 bytes" }
        require(candidates.size in 1..ProtocolConstants.MAX_BOOTSTRAP_CANDIDATES) {
            "Candidate count ${candidates.size} out of bounds"
        }
    }

    fun isExpired(nowEpochSec: Long): Boolean = nowEpochSec > expiryEpochSec

    fun encodeBinary(): ByteArray {
        val writer = ByteWriter(128)
        writer.writeBytes(ProtocolConstants.BOOTSTRAP_MAGIC)
        writer.writeU8(ProtocolConstants.BOOTSTRAP_VERSION)
        writer.writeU8(flags)
        writer.writeBytes(sessionId)
        writer.writeBytes(token)
        writer.writeBytes(certFingerprintSha256)
        writer.writeI64(expiryEpochSec)
        writer.writeUtf8U8(nickname, ProtocolConstants.MAX_BOOTSTRAP_NICKNAME_BYTES)
        writer.writeU8(candidates.size)
        for (candidate in candidates) {
            val encodedCandidate = encodeCandidate(candidate)
            require(encodedCandidate.size <= 255) { "Candidate payload exceeds 255 bytes" }
            writer.writeU8(candidate.type.code)
            writer.writeU8(encodedCandidate.size)
            writer.writeBytes(encodedCandidate)
        }
        return writer.toByteArray()
    }

    fun encodeQrText(linkBase: String? = null): String {
        val b64 = Base64.getUrlEncoder().withoutPadding().encodeToString(encodeBinary())
        val cleaned = linkBase?.trim()?.removePrefix("https://")?.removePrefix("http://")?.trim('/')
        return if (cleaned.isNullOrEmpty()) {
            "osp1:$b64"
        } else {
            "https://$cleaned/p#$b64"
        }
    }

    override fun equals(other: Any?): Boolean =
        other is BootstrapPayload &&
            flags == other.flags &&
            expiryEpochSec == other.expiryEpochSec &&
            nickname == other.nickname &&
            sessionId.contentEquals(other.sessionId) &&
            token.contentEquals(other.token) &&
            certFingerprintSha256.contentEquals(other.certFingerprintSha256) &&
            candidates == other.candidates

    override fun hashCode(): Int {
        var res = flags
        res = 31 * res + sessionId.contentHashCode()
        res = 31 * res + token.contentHashCode()
        res = 31 * res + certFingerprintSha256.contentHashCode()
        res = 31 * res + expiryEpochSec.hashCode()
        res = 31 * res + nickname.hashCode()
        res = 31 * res + candidates.hashCode()
        return res
    }

    companion object {
        fun decodeQrText(text: String): BootstrapPayload {
            val trimmed = text.trim()
            val b64 = when {
                trimmed.startsWith("osp1:") -> trimmed.removePrefix("osp1:")
                trimmed.startsWith("https://") && trimmed.contains("#") -> trimmed.substringAfter("#")
                else -> throw ProtocolException(
                    ProtocolErrorCode.PROTOCOL_VIOLATION,
                    "Unsupported QR payload prefix",
                )
            }
            val bytes = try {
                Base64.getUrlDecoder().decode(b64)
            } catch (e: IllegalArgumentException) {
                throw ProtocolException(ProtocolErrorCode.PROTOCOL_VIOLATION, "Invalid Base64url QR payload", e)
            }
            return decodeBinary(bytes)
        }

        fun decodeBinary(bytes: ByteArray): BootstrapPayload {
            if (bytes.size > 2048) {
                throw ProtocolException(ProtocolErrorCode.FRAME_TOO_LARGE, "Bootstrap payload too large")
            }
            val reader = ByteReader(bytes)
            val magic = reader.readBytes(4)
            if (!magic.contentEquals(ProtocolConstants.BOOTSTRAP_MAGIC)) {
                throw ProtocolException(ProtocolErrorCode.PROTOCOL_VIOLATION, "Invalid bootstrap magic")
            }
            val version = reader.readU8()
            if (version != ProtocolConstants.BOOTSTRAP_VERSION) {
                throw ProtocolException(ProtocolErrorCode.PROTOCOL_VIOLATION, "Unsupported bootstrap version $version")
            }
            val flags = reader.readU8()
            val sessionId = reader.readBytes(16)
            val token = reader.readBytes(16)
            val certFp = reader.readBytes(32)
            val expiryEpochSec = reader.readI64()
            val nickname = reader.readUtf8U8(ProtocolConstants.MAX_BOOTSTRAP_NICKNAME_BYTES)
            val candidateCount = reader.readU8()
            if (candidateCount !in 1..ProtocolConstants.MAX_BOOTSTRAP_CANDIDATES) {
                throw ProtocolException(
                    ProtocolErrorCode.PROTOCOL_VIOLATION,
                    "Invalid candidate count $candidateCount",
                )
            }
            val candidates = ArrayList<BootstrapCandidate>(candidateCount)
            repeat(candidateCount) {
                val rawType = reader.readU8()
                val len = reader.readU8()
                val rawData = reader.readBytes(len)
                val type = BootstrapCandidateType.fromCode(rawType) ?: throw ProtocolException(
                    ProtocolErrorCode.PROTOCOL_VIOLATION,
                    "Unknown candidate type $rawType",
                )
                candidates += decodeCandidate(type, rawData)
            }
            reader.ensureConsumed()
            return BootstrapPayload(
                flags = flags,
                sessionId = sessionId,
                token = token,
                certFingerprintSha256 = certFp,
                expiryEpochSec = expiryEpochSec,
                nickname = nickname,
                candidates = candidates,
            )
        }

        fun encodeCandidatePublic(candidate: BootstrapCandidate): ByteArray = encodeCandidate(candidate)

        fun decodeCandidatePublic(type: BootstrapCandidateType, data: ByteArray): BootstrapCandidate =
            decodeCandidate(type, data)

        private fun encodeCandidate(candidate: BootstrapCandidate): ByteArray {
            val w = ByteWriter(64)
            when (candidate) {
                is BootstrapCandidate.LanIpv4Tcp -> {
                    w.writeBytes(candidate.addressBytes)
                    w.writeU16(candidate.port)
                }
                is BootstrapCandidate.WifiDirect -> {
                    w.writeU8(candidate.bandCode)
                    w.writeUtf8U8(candidate.ssid, 64)
                    w.writeUtf8U8(candidate.passphrase, 64)
                    w.writeU16(candidate.port)
                }
                is BootstrapCandidate.LocalHotspot -> {
                    w.writeUtf8U8(candidate.ssid, 64)
                    w.writeUtf8U8(candidate.passphrase, 64)
                    w.writeU16(candidate.port)
                    w.writeBytes(candidate.hostIpv4Bytes)
                }
                is BootstrapCandidate.Raw -> w.writeBytes(candidate.payload)
            }
            return w.toByteArray()
        }

        private fun decodeCandidate(type: BootstrapCandidateType, data: ByteArray): BootstrapCandidate {
            val r = ByteReader(data)
            val candidate = when (type) {
                BootstrapCandidateType.LAN_IPV4_TCP -> {
                    if (data.size != 6) {
                        throw ProtocolException(ProtocolErrorCode.PROTOCOL_VIOLATION, "Invalid IPv4 candidate size")
                    }
                    val ip = r.readBytes(4)
                    val port = r.readU16()
                    if (port == 0) {
                        throw ProtocolException(ProtocolErrorCode.PROTOCOL_VIOLATION, "Port 0 invalid")
                    }
                    BootstrapCandidate.LanIpv4Tcp(ip, port)
                }
                BootstrapCandidateType.WIFI_DIRECT -> {
                    val band = r.readU8()
                    val ssid = r.readUtf8U8(64)
                    val pass = r.readUtf8U8(64)
                    val port = r.readU16()
                    if (band !in 0..3 || port == 0) {
                        throw ProtocolException(ProtocolErrorCode.PROTOCOL_VIOLATION, "Invalid Wi-Fi Direct candidate")
                    }
                    BootstrapCandidate.WifiDirect(band, ssid, pass, port)
                }
                BootstrapCandidateType.LOCAL_HOTSPOT -> {
                    val ssid = r.readUtf8U8(64)
                    val pass = r.readUtf8U8(64)
                    val port = r.readU16()
                    val ip = r.readBytes(4)
                    if (port == 0) {
                        throw ProtocolException(ProtocolErrorCode.PROTOCOL_VIOLATION, "Port 0 invalid")
                    }
                    BootstrapCandidate.LocalHotspot(ssid, pass, port, ip)
                }
                BootstrapCandidateType.LAN_IPV6_TCP,
                BootstrapCandidateType.WIFI_AWARE,
                BootstrapCandidateType.BLUETOOTH,
                -> BootstrapCandidate.Raw(type, r.readBytes(data.size))
            }
            r.ensureConsumed()
            return candidate
        }
    }
}
