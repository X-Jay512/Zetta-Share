package dev.offlineshare.protocol

import java.nio.charset.StandardCharsets

/**
 * Stateless APDU framing for ISO-DEP NFC HCE + ReaderMode bootstrap exchange.
 * Supports arbitrary-size binary [BootstrapPayload] over short 220-byte APDUs (API 24+ compatible).
 */
object NfcApduProtocol {
    val AID: ByteArray = byteArrayOf(
        0xF0.toByte(),
        0x5A,
        0x45,
        0x54,
        0x54,
        0x41,
        0x53,
        0x48, // "ZETTASH"
    )

    const val MAX_APDU_CHUNK_BYTES: Int = 220
    val SW_OK: ByteArray = byteArrayOf(0x90.toByte(), 0x00)
    val SW_NOT_FOUND: ByteArray = byteArrayOf(0x6A, 0x82.toByte())
    val SW_WRONG_PARAMS: ByteArray = byteArrayOf(0x6B, 0x00)
    val SW_WRONG_INS: ByteArray = byteArrayOf(0x6D, 0x00)

    fun buildSelectCommand(): ByteArray {
        val out = ByteArray(5 + AID.size + 1)
        out[0] = 0x00
        out[1] = 0xA4.toByte()
        out[2] = 0x04
        out[3] = 0x00
        out[4] = AID.size.toByte()
        System.arraycopy(AID, 0, out, 5, AID.size)
        out[out.lastIndex] = 0x00
        return out
    }

    fun buildReadChunkCommand(offset: Int): ByteArray {
        require(offset in 0..0xFFFF) { "Offset out of range: $offset" }
        return byteArrayOf(
            0x80.toByte(),
            0xB0.toByte(),
            ((offset ushr 8) and 0xFF).toByte(),
            (offset and 0xFF).toByte(),
            0x00,
        )
    }

    fun isSelectAidCommand(apdu: ByteArray): Boolean {
        if (apdu.size < 5 + AID.size) return false
        if (apdu[0] != 0x00.toByte() || apdu[1] != 0xA4.toByte() || apdu[2] != 0x04.toByte()) {
            return false
        }
        val lc = apdu[4].toInt() and 0xFF
        if (lc != AID.size || apdu.size < 5 + lc) return false
        for (i in AID.indices) {
            if (apdu[5 + i] != AID[i]) return false
        }
        return true
    }

    fun parseReadChunkOffset(apdu: ByteArray): Int? {
        if (apdu.size < 4) return null
        if (apdu[0] != 0x80.toByte() || apdu[1] != 0xB0.toByte()) return null
        return ((apdu[2].toInt() and 0xFF) shl 8) or (apdu[3].toInt() and 0xFF)
    }

    fun encodeSelectResponse(payloadLength: Int): ByteArray {
        if (payloadLength <= 0 || payloadLength > 0xFFFF) return SW_NOT_FOUND
        return byteArrayOf(
            ((payloadLength ushr 8) and 0xFF).toByte(),
            (payloadLength and 0xFF).toByte(),
            SW_OK[0],
            SW_OK[1],
        )
    }

    fun encodeReadChunkResponse(
        payload: ByteArray,
        offset: Int,
        maxChunkBytes: Int = MAX_APDU_CHUNK_BYTES,
    ): ByteArray {
        if (payload.isEmpty()) return SW_NOT_FOUND
        if (offset < 0 || offset >= payload.size) return SW_WRONG_PARAMS
        val end = minOf(payload.size, offset + maxChunkBytes)
        val len = end - offset
        val out = ByteArray(len + 2)
        System.arraycopy(payload, offset, out, 0, len)
        out[len] = SW_OK[0]
        out[len + 1] = SW_OK[1]
        return out
    }

    fun hasSuccessStatus(response: ByteArray): Boolean =
        response.size >= 2 &&
            response[response.size - 2] == SW_OK[0] &&
            response[response.size - 1] == SW_OK[1]

    fun decodeSelectLength(response: ByteArray): Int? {
        if (!hasSuccessStatus(response) || response.size < 4) return null
        return ((response[0].toInt() and 0xFF) shl 8) or (response[1].toInt() and 0xFF)
    }

    fun stripStatusBytes(response: ByteArray): ByteArray =
        if (hasSuccessStatus(response)) response.copyOf(response.size - 2) else ByteArray(0)
}

data class RadarGattAnnouncement(
    val flags: Int,
    val radarId: ByteArray,
    val nickname: String,
    val candidates: List<BootstrapCandidate>,
) {
    init {
        require(flags in 0..0xFF) { "Invalid flags $flags" }
        require(radarId.size == 8) { "radarId must be 8 bytes" }
        require(candidates.size in 1..ProtocolConstants.MAX_BOOTSTRAP_CANDIDATES) {
            "Candidate count ${candidates.size} out of bounds"
        }
    }

    val receiverHosting: Boolean get() = (flags and 0x01) != 0

    override fun equals(other: Any?): Boolean =
        other is RadarGattAnnouncement &&
            flags == other.flags &&
            radarId.contentEquals(other.radarId) &&
            nickname == other.nickname &&
            candidates == other.candidates

    override fun hashCode(): Int {
        var r = flags
        r = 31 * r + radarId.contentHashCode()
        r = 31 * r + nickname.hashCode()
        r = 31 * r + candidates.hashCode()
        return r
    }
}

/**
 * Compact binary codecs for privacy-preserving BLE Nearby Radar (rotating 8-byte IDs and
 * tokenless GATT candidate announcements that require 6-digit SAS confirmation before transfer).
 */
object RadarProtocolCodec {
    private val RADAR_MAGIC = byteArrayOf(0x5A, 0x52, 0x44, 0x31) // "ZRD1"
    private val BEACON_HEADER = byteArrayOf(0x5A, 0x54, 0x01) // "ZT" v1
    const val MANUFACTURER_ID: Int = 0xF5A1

    fun encodeScanResponseBeacon(modeFlag: Int, radarId: ByteArray): ByteArray {
        require(radarId.size == 8) { "radarId must be 8 bytes" }
        val out = ByteArray(12)
        System.arraycopy(BEACON_HEADER, 0, out, 0, 3)
        out[3] = (modeFlag and 0xFF).toByte()
        System.arraycopy(radarId, 0, out, 4, 8)
        return out
    }

    fun decodeScanResponseBeacon(bytes: ByteArray): Pair<Int, ByteArray>? {
        if (bytes.size != 12) return null
        if (bytes[0] != BEACON_HEADER[0] || bytes[1] != BEACON_HEADER[1] || bytes[2] != BEACON_HEADER[2]) {
            return null
        }
        return (bytes[3].toInt() and 0xFF) to bytes.copyOfRange(4, 12)
    }

    fun encodeGattPayload(announcement: RadarGattAnnouncement): ByteArray {
        val w = ByteWriter(128)
        w.writeBytes(RADAR_MAGIC)
        w.writeU8(announcement.flags)
        w.writeBytes(announcement.radarId)
        w.writeUtf8U8(announcement.nickname, ProtocolConstants.MAX_BOOTSTRAP_NICKNAME_BYTES)
        w.writeU8(announcement.candidates.size)
        for (c in announcement.candidates) {
            val encoded = BootstrapPayload.encodeCandidatePublic(c)
            require(encoded.size <= 255) { "Candidate payload exceeds 255 bytes" }
            w.writeU8(c.type.code)
            w.writeU8(encoded.size)
            w.writeBytes(encoded)
        }
        return w.toByteArray()
    }

    fun decodeGattPayload(bytes: ByteArray): RadarGattAnnouncement {
        if (bytes.size > 2048) {
            throw ProtocolException(ProtocolErrorCode.FRAME_TOO_LARGE, "Radar GATT payload too large")
        }
        val r = ByteReader(bytes)
        val magic = r.readBytes(4)
        if (!magic.contentEquals(RADAR_MAGIC)) {
            throw ProtocolException(ProtocolErrorCode.PROTOCOL_VIOLATION, "Invalid Radar GATT magic")
        }
        val flags = r.readU8()
        val radarId = r.readBytes(8)
        val nickname = r.readUtf8U8(ProtocolConstants.MAX_BOOTSTRAP_NICKNAME_BYTES)
        val count = r.readU8()
        if (count !in 1..ProtocolConstants.MAX_BOOTSTRAP_CANDIDATES) {
            throw ProtocolException(ProtocolErrorCode.PROTOCOL_VIOLATION, "Invalid candidate count $count")
        }
        val candidates = ArrayList<BootstrapCandidate>(count)
        repeat(count) {
            val typeCode = r.readU8()
            val len = r.readU8()
            val raw = r.readBytes(len)
            val type = BootstrapCandidateType.fromCode(typeCode)
                ?: throw ProtocolException(ProtocolErrorCode.PROTOCOL_VIOLATION, "Unknown candidate type $typeCode")
            candidates += BootstrapPayload.decodeCandidatePublic(type, raw)
        }
        r.ensureConsumed()
        return RadarGattAnnouncement(flags, radarId, nickname, candidates)
    }
}

/**
 * Scrubs sensitive data (filenames, full paths, SSIDs, passphrases, tokens, host IPs)
 * before exporting Connection Doctor diagnostics.
 */
object DiagnosticScrubber {
    private val SENSITIVE_KV_REGEX = Regex(
        """(?i)\b(ssid|passphrase|password|psk|token|key|secret|filename|file|path|uri)\s*[:=]\s*([^\s,;]+)""",
    )
    private val IPV4_REGEX = Regex("""\b(\d{1,3})\.(\d{1,3})\.(\d{1,3})\.(\d{1,3})\b""")
    private val URL_FRAG_REGEX = Regex("""https?://[^\s]+""")

    fun scrubLine(raw: String): String {
        var s = URL_FRAG_REGEX.replace(raw, "<redacted-url>")
        s = SENSITIVE_KV_REGEX.replace(s) { m -> "${m.groupValues[1]}=<redacted>" }
        s = IPV4_REGEX.replace(s) { m -> "${m.groupValues[1]}.${m.groupValues[2]}.x.x" }
        return s.replace('\r', ' ').replace('\n', ' ').take(240)
    }

    fun maskIpv4(hostIp: String): String =
        IPV4_REGEX.replace(hostIp.trim()) { m -> "${m.groupValues[1]}.${m.groupValues[2]}.x.x" }

    fun toSafeHex(bytes: ByteArray): String = bytes.joinToString("") {
        val hex = (it.toInt() and 0xFF).toString(16)
        if (hex.length == 1) "0$hex" else hex
    }

    fun utf8PreviewSafe(data: ByteArray): String =
        scrubLine(String(data, StandardCharsets.UTF_8))
}
