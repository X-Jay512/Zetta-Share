package dev.offlineshare.protocol

import java.nio.charset.StandardCharsets

enum class OfferItemKind(val code: Int) {
    FILE(1),
    DIRECTORY(2),
    TEXT_UTF8(3),
    VCARD(4),
    ;

    companion object {
        private val byCode = entries.associateBy { it.code }
        fun fromCode(code: Int): OfferItemKind? = byCode[code]
    }
}

enum class AckStatus(val code: Int) {
    OK(0),
    HASH_MISMATCH(1),
    DISK_FULL(2),
    IO_ERROR(3),
    ;

    companion object {
        private val byCode = entries.associateBy { it.code }
        fun fromCode(code: Int): AckStatus? = byCode[code]
    }
}

enum class PauseCancelReason(val code: Int) {
    USER(1),
    SYSTEM(2),
    LINK_DROP(3),
    ;

    companion object {
        private val byCode = entries.associateBy { it.code }
        fun fromCode(code: Int): PauseCancelReason? = byCode[code]
    }
}

data class OfferItem(
    val itemId: Long,
    val kind: OfferItemKind,
    val relativePath: String,
    val sizeBytes: Long,
    val mtimeUtcMs: Long,
    val mimeType: String,
    val sourceTag: String = "",
) {
    init {
        require(itemId in 0L..0xFFFF_FFFFL) { "itemId out of range: $itemId" }
        require(sizeBytes >= 0L) { "Negative sizeBytes: $sizeBytes" }
    }
}

data class AcceptedItem(
    val itemId: Long,
    val resumeOffset: Long = 0L,
    val partialSha256: ByteArray = ByteArray(0),
) {
    init {
        require(itemId in 0L..0xFFFF_FFFFL) { "itemId out of range: $itemId" }
        require(resumeOffset >= 0L) { "Negative resumeOffset: $resumeOffset" }
        require(partialSha256.isEmpty() || partialSha256.size == 32) {
            "partialSha256 must be empty or 32 bytes"
        }
    }

    override fun equals(other: Any?): Boolean =
        other is AcceptedItem &&
            itemId == other.itemId &&
            resumeOffset == other.resumeOffset &&
            partialSha256.contentEquals(other.partialSha256)

    override fun hashCode(): Int {
        var res = itemId.hashCode()
        res = 31 * res + resumeOffset.hashCode()
        res = 31 * res + partialSha256.contentHashCode()
        return res
    }
}
