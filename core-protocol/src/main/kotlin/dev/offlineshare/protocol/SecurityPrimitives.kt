package dev.offlineshare.protocol

import java.nio.charset.StandardCharsets
import java.security.MessageDigest

object SecurityPrimitives {
    private val SAS_DOMAIN = "OSPv1-SAS".toByteArray(StandardCharsets.US_ASCII)

    fun sha256(data: ByteArray): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(data)

    fun constantTimeEquals(a: ByteArray, b: ByteArray): Boolean =
        MessageDigest.isEqual(a, b)

    fun computeCommit(nonce: ByteArray): ByteArray {
        require(nonce.size == 32) { "Nonce must be 32 bytes" }
        return sha256(nonce)
    }

    /**
     * Derives the 6-digit Short Authentication String after commit-then-reveal.
     * Both peers pass the same ordered inputs: (initiatorNonce, responderNonce, initiatorFp, responderFp).
     */
    fun deriveSixDigitSas(
        initiatorNonce: ByteArray,
        responderNonce: ByteArray,
        initiatorCertFpSha256: ByteArray,
        responderCertFpSha256: ByteArray,
    ): String {
        require(initiatorNonce.size == 32 && responderNonce.size == 32) { "Nonces must be 32 bytes" }
        require(initiatorCertFpSha256.size == 32 && responderCertFpSha256.size == 32) {
            "Cert fingerprints must be 32 bytes"
        }
        val digest = MessageDigest.getInstance("SHA-256").apply {
            update(SAS_DOMAIN)
            update(initiatorNonce)
            update(responderNonce)
            update(initiatorCertFpSha256)
            update(responderCertFpSha256)
        }.digest()

        val u32 =
            ((digest[0].toLong() and 0xFFL) shl 24) or
                ((digest[1].toLong() and 0xFFL) shl 16) or
                ((digest[2].toLong() and 0xFFL) shl 8) or
                (digest[3].toLong() and 0xFFL)
        return (u32 % 1_000_000L).toString().padStart(6, '0')
    }
}

object PathSanitizer {
    private val RESERVED_CHARS = setOf('<', '>', ':', '"', '|', '?', '*')

    /**
     * Validates and sanitizes an untrusted peer relative path (e.g. `Photos/Trip/img.jpg`).
     * Throws [ProtocolException] with [ProtocolErrorCode.INVALID_PATH] on traversal or malformed input.
     */
    fun sanitizeRelativePath(rawPath: String): List<String> {
        val utf8Bytes = rawPath.toByteArray(StandardCharsets.UTF_8)
        if (rawPath.isEmpty() || utf8Bytes.size > ProtocolConstants.MAX_RELATIVE_PATH_BYTES) {
            throw ProtocolException(ProtocolErrorCode.INVALID_PATH, "Empty or oversized path")
        }
        if (rawPath.startsWith("/") || rawPath.contains('\\') || rawPath.any { it.code < 0x20 }) {
            throw ProtocolException(ProtocolErrorCode.INVALID_PATH, "Control char, backslash, or absolute path")
        }
        if (rawPath.length >= 2 && rawPath[1] == ':') {
            throw ProtocolException(ProtocolErrorCode.INVALID_PATH, "Drive prefix not allowed")
        }
        val rawSegments = rawPath.split('/')
        val cleanSegments = ArrayList<String>(rawSegments.size)
        for (segment in rawSegments) {
            if (segment.isEmpty() || segment == "." || segment == "..") {
                throw ProtocolException(ProtocolErrorCode.INVALID_PATH, "Traversal or empty segment")
            }
            val cleaned = buildString(segment.length) {
                for (ch in segment) {
                    append(if (ch in RESERVED_CHARS) '_' else ch)
                }
            }.trimEnd('.', ' ')
            if (cleaned.isEmpty() || cleaned == "." || cleaned == "..") {
                throw ProtocolException(ProtocolErrorCode.INVALID_PATH, "Segment collapses to invalid name")
            }
            cleanSegments += cleaned
        }
        return cleanSegments
    }
}
