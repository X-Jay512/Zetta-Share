package dev.offlineshare.protocol

/**
 * Wire and bootstrap constants for OfflineShare Protocol (`OSP/1.0`).
 */
object ProtocolConstants {
    const val MAJOR_VERSION: Int = 1
    const val MINOR_VERSION: Int = 0

    val BOOTSTRAP_MAGIC: ByteArray = byteArrayOf(0x4F, 0x53, 0x50, 0x31) // "OSP1"
    const val BOOTSTRAP_VERSION: Int = 0x01
    const val BOOTSTRAP_TTL_SECONDS: Long = 120L

    const val FRAME_HEADER_BYTES: Int = 8
    const val MAX_CONTROL_FRAME_BYTES: Int = 1_048_576 // 1 MiB
    const val MAX_DATA_FRAME_BYTES: Int = 4_194_304 // 4 MiB

    const val MAX_OFFER_ITEMS: Int = 100_000
    const val MAX_RELATIVE_PATH_BYTES: Int = 1024
    const val MAX_DEVICE_NAME_BYTES: Int = 64
    const val MAX_BOOTSTRAP_NICKNAME_BYTES: Int = 48
    const val MAX_BOOTSTRAP_CANDIDATES: Int = 8
    const val MAX_ERROR_MESSAGE_BYTES: Int = 512

    const val CAP_RESUME: Int = 1 shl 0
    const val CAP_MULTI_STREAM: Int = 1 shl 1
    const val CAP_BIDIRECTIONAL: Int = 1 shl 2
    const val CAP_STREAM_SHA256: Int = 1 shl 3

    const val DEFAULT_CAPABILITIES: Int =
        CAP_RESUME or CAP_BIDIRECTIONAL or CAP_STREAM_SHA256
}

enum class FrameType(val code: Int) {
    HELLO(0x01),
    AUTH_REVEAL(0x02),
    AUTH_CONFIRM(0x03),
    OFFER(0x04),
    ACCEPT(0x05),
    DATA(0x06),
    FILE_END(0x07),
    ACK(0x08),
    PAUSE(0x09),
    CANCEL(0x0A),
    ERROR(0x0B),
    PING(0x0C),
    PONG(0x0D),
    ;

    val maxPayloadBytes: Int
        get() = if (this == DATA) {
            ProtocolConstants.MAX_DATA_FRAME_BYTES
        } else {
            ProtocolConstants.MAX_CONTROL_FRAME_BYTES
        }

    companion object {
        private val byCode = entries.associateBy { it.code }
        fun fromCode(code: Int): FrameType? = byCode[code]
    }
}

enum class AuthMode(val code: Int) {
    TOKEN(0x01),
    SAS_COMMIT(0x02),
    ;

    companion object {
        private val byCode = entries.associateBy { it.code }
        fun fromCode(code: Int): AuthMode? = byCode[code]
    }
}

enum class ProtocolErrorCode(val code: Int) {
    PROTOCOL_VIOLATION(0x0001),
    FRAME_TOO_LARGE(0x0002),
    UNAUTHENTICATED(0x0003),
    TOKEN_INVALID_OR_EXPIRED(0x0004),
    INVALID_PATH(0x0005),
    DISK_FULL(0x0006),
    HASH_MISMATCH(0x0007),
}

class ProtocolException(
    val errorCode: ProtocolErrorCode,
    message: String,
    cause: Throwable? = null,
) : Exception(message, cause)
