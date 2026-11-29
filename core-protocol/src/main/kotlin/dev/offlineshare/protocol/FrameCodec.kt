package dev.offlineshare.protocol

import java.io.InputStream
import java.io.OutputStream
import java.nio.charset.StandardCharsets

data class RawFrame(
    val type: FrameType,
    val flags: Int,
    val streamId: Int,
    val payload: ByteArray,
) {
    override fun equals(other: Any?): Boolean =
        other is RawFrame &&
            type == other.type &&
            flags == other.flags &&
            streamId == other.streamId &&
            payload.contentEquals(other.payload)

    override fun hashCode(): Int {
        var res = type.hashCode()
        res = 31 * res + flags
        res = 31 * res + streamId
        res = 31 * res + payload.contentHashCode()
        return res
    }
}

sealed interface ProtocolMessage {
    val frameType: FrameType

    data class Hello(
        val major: Int = ProtocolConstants.MAJOR_VERSION,
        val minor: Int = ProtocolConstants.MINOR_VERSION,
        val capabilities: Int = ProtocolConstants.DEFAULT_CAPABILITIES,
        val deviceName: String,
        val authMode: AuthMode,
        val authMaterial: ByteArray,
    ) : ProtocolMessage {
        override val frameType: FrameType = FrameType.HELLO

        override fun equals(other: Any?): Boolean =
            other is Hello &&
                major == other.major &&
                minor == other.minor &&
                capabilities == other.capabilities &&
                deviceName == other.deviceName &&
                authMode == other.authMode &&
                authMaterial.contentEquals(other.authMaterial)

        override fun hashCode(): Int {
            var res = major
            res = 31 * res + minor
            res = 31 * res + capabilities
            res = 31 * res + deviceName.hashCode()
            res = 31 * res + authMode.hashCode()
            res = 31 * res + authMaterial.contentHashCode()
            return res
        }
    }

    data class AuthReveal(val nonceA: ByteArray) : ProtocolMessage {
        init {
            require(nonceA.size == 32) { "nonceA must be 32 bytes" }
        }

        override val frameType: FrameType = FrameType.AUTH_REVEAL

        override fun equals(other: Any?): Boolean = other is AuthReveal && nonceA.contentEquals(other.nonceA)
        override fun hashCode(): Int = nonceA.contentHashCode()
    }

    data class AuthConfirm(val accepted: Boolean) : ProtocolMessage {
        override val frameType: FrameType = FrameType.AUTH_CONFIRM
    }

    data class Offer(
        val batchId: ByteArray,
        val totalBytes: Long,
        val items: List<OfferItem>,
    ) : ProtocolMessage {
        init {
            require(batchId.size == 16) { "batchId must be 16 bytes" }
            require(totalBytes >= 0L) { "Negative totalBytes" }
            require(items.size in 1..ProtocolConstants.MAX_OFFER_ITEMS) {
                "Offer item count ${items.size} out of bounds"
            }
        }

        override val frameType: FrameType = FrameType.OFFER

        override fun equals(other: Any?): Boolean =
            other is Offer &&
                totalBytes == other.totalBytes &&
                batchId.contentEquals(other.batchId) &&
                items == other.items

        override fun hashCode(): Int {
            var res = batchId.contentHashCode()
            res = 31 * res + totalBytes.hashCode()
            res = 31 * res + items.hashCode()
            return res
        }
    }

    data class Accept(
        val batchId: ByteArray,
        val accepted: Boolean,
        val items: List<AcceptedItem>,
    ) : ProtocolMessage {
        init {
            require(batchId.size == 16) { "batchId must be 16 bytes" }
            require(items.size <= ProtocolConstants.MAX_OFFER_ITEMS) { "Accept count out of bounds" }
        }

        override val frameType: FrameType = FrameType.ACCEPT

        override fun equals(other: Any?): Boolean =
            other is Accept &&
                accepted == other.accepted &&
                batchId.contentEquals(other.batchId) &&
                items == other.items

        override fun hashCode(): Int {
            var res = batchId.contentHashCode()
            res = 31 * res + accepted.hashCode()
            res = 31 * res + items.hashCode()
            return res
        }
    }

    data class DataChunk(
        val itemId: Long,
        val offset: Long,
        val bytes: ByteArray,
        val length: Int = bytes.size,
    ) : ProtocolMessage {
        init {
            require(itemId in 0L..0xFFFF_FFFFL) { "itemId out of range" }
            require(offset >= 0L) { "Negative offset" }
            require(length in 0..bytes.size) { "Invalid chunk length" }
        }

        override val frameType: FrameType = FrameType.DATA

        override fun equals(other: Any?): Boolean =
            other is DataChunk &&
                itemId == other.itemId &&
                offset == other.offset &&
                length == other.length &&
                bytes.copyOfRange(0, length).contentEquals(other.bytes.copyOfRange(0, other.length))

        override fun hashCode(): Int {
            var res = itemId.hashCode()
            res = 31 * res + offset.hashCode()
            res = 31 * res + length
            return res
        }
    }

    data class FileEnd(
        val itemId: Long,
        val totalBytesSent: Long,
        val sha256: ByteArray,
    ) : ProtocolMessage {
        init {
            require(itemId in 0L..0xFFFF_FFFFL) { "itemId out of range" }
            require(totalBytesSent >= 0L) { "Negative totalBytesSent" }
            require(sha256.size == 32) { "sha256 must be 32 bytes" }
        }

        override val frameType: FrameType = FrameType.FILE_END

        override fun equals(other: Any?): Boolean =
            other is FileEnd &&
                itemId == other.itemId &&
                totalBytesSent == other.totalBytesSent &&
                sha256.contentEquals(other.sha256)

        override fun hashCode(): Int {
            var res = itemId.hashCode()
            res = 31 * res + totalBytesSent.hashCode()
            res = 31 * res + sha256.contentHashCode()
            return res
        }
    }

    data class Ack(
        val itemId: Long,
        val status: AckStatus,
        val persistedBytes: Long,
    ) : ProtocolMessage {
        init {
            require(itemId in 0L..0xFFFF_FFFFL) { "itemId out of range" }
            require(persistedBytes >= 0L) { "Negative persistedBytes" }
        }

        override val frameType: FrameType = FrameType.ACK
    }

    data class Pause(
        val batchId: ByteArray,
        val reason: PauseCancelReason,
    ) : ProtocolMessage {
        init {
            require(batchId.size == 16) { "batchId must be 16 bytes" }
        }

        override val frameType: FrameType = FrameType.PAUSE

        override fun equals(other: Any?): Boolean =
            other is Pause && reason == other.reason && batchId.contentEquals(other.batchId)

        override fun hashCode(): Int = 31 * batchId.contentHashCode() + reason.hashCode()
    }

    data class Cancel(
        val batchId: ByteArray,
        val itemId: Long = 0xFFFF_FFFFL,
        val reason: PauseCancelReason,
    ) : ProtocolMessage {
        init {
            require(batchId.size == 16) { "batchId must be 16 bytes" }
            require(itemId in 0L..0xFFFF_FFFFL) { "itemId out of range" }
        }

        override val frameType: FrameType = FrameType.CANCEL

        override fun equals(other: Any?): Boolean =
            other is Cancel &&
                itemId == other.itemId &&
                reason == other.reason &&
                batchId.contentEquals(other.batchId)

        override fun hashCode(): Int {
            var res = batchId.contentHashCode()
            res = 31 * res + itemId.hashCode()
            res = 31 * res + reason.hashCode()
            return res
        }
    }

    data class Error(
        val code: Int,
        val fatal: Boolean,
        val message: String,
    ) : ProtocolMessage {
        override val frameType: FrameType = FrameType.ERROR
    }

    data class Ping(val seq: Long, val timestampMs: Long) : ProtocolMessage {
        override val frameType: FrameType = FrameType.PING
    }

    data class Pong(val seq: Long, val timestampMs: Long) : ProtocolMessage {
        override val frameType: FrameType = FrameType.PONG
    }
}

object FrameCodec {
    private const val DATA_SUBHEADER_BYTES = 12 // itemId(4) + offset(8)

    fun encodeRawFrame(frame: RawFrame): ByteArray {
        if (frame.payload.size > frame.type.maxPayloadBytes) {
            throw ProtocolException(
                ProtocolErrorCode.FRAME_TOO_LARGE,
                "Payload size ${frame.payload.size} exceeds max ${frame.type.maxPayloadBytes}",
            )
        }
        val writer = ByteWriter(ProtocolConstants.FRAME_HEADER_BYTES + frame.payload.size)
        writeHeader(writer, frame.type, frame.flags, frame.streamId, frame.payload.size.toLong())
        writer.writeBytes(frame.payload)
        return writer.toByteArray()
    }

    fun writeRawFrame(output: OutputStream, frame: RawFrame) {
        output.write(encodeRawFrame(frame))
        output.flush()
    }

    /**
     * Streams a [FrameType.DATA] frame directly using the caller's pooled buffer without
     * allocating per-chunk payload arrays.
     */
    fun writeDataChunk(
        output: OutputStream,
        itemId: Long,
        offset: Long,
        dataBuffer: ByteArray,
        dataLength: Int,
        streamId: Int = 0,
        headerScratch: ByteArray = ByteArray(ProtocolConstants.FRAME_HEADER_BYTES + DATA_SUBHEADER_BYTES),
    ) {
        val totalPayload = DATA_SUBHEADER_BYTES + dataLength
        if (totalPayload > FrameType.DATA.maxPayloadBytes) {
            throw ProtocolException(
                ProtocolErrorCode.FRAME_TOO_LARGE,
                "DATA chunk length $totalPayload exceeds max",
            )
        }
        headerScratch[0] = FrameType.DATA.code.toByte()
        headerScratch[1] = 0
        headerScratch[2] = ((streamId ushr 8) and 0xFF).toByte()
        headerScratch[3] = (streamId and 0xFF).toByte()
        writeU32Be(headerScratch, 4, totalPayload.toLong())
        writeU32Be(headerScratch, 8, itemId)
        writeI64Be(headerScratch, 12, offset)
        output.write(headerScratch, 0, ProtocolConstants.FRAME_HEADER_BYTES + DATA_SUBHEADER_BYTES)
        if (dataLength > 0) {
            output.write(dataBuffer, 0, dataLength)
        }
    }

    fun readRawFrame(input: InputStream): RawFrame {
        val header = input.readExact(ProtocolConstants.FRAME_HEADER_BYTES)
        val (type, flags, streamId, payloadLength) = parseHeader(header)
        val payload = input.readExact(payloadLength)
        return RawFrame(type = type, flags = flags, streamId = streamId, payload = payload)
    }

    /**
     * Reads the next frame header and streams [FrameType.DATA] payloads into [poolBuffer] (when
     * [payloadLength] fits), returning either a decoded control [ProtocolMessage] or handling DATA zero-alloc.
     */
    fun readNextFrameHeader(input: InputStream, scratchHeader: ByteArray): FrameHeader {
        input.readExactInto(scratchHeader, 0, ProtocolConstants.FRAME_HEADER_BYTES)
        return parseHeader(scratchHeader)
    }

    data class FrameHeader(
        val type: FrameType,
        val flags: Int,
        val streamId: Int,
        val payloadLength: Int,
    )

    private fun parseHeader(header: ByteArray): FrameHeader {
        val typeCode = header[0].toInt() and 0xFF
        val flags = header[1].toInt() and 0xFF
        val streamId = ((header[2].toInt() and 0xFF) shl 8) or (header[3].toInt() and 0xFF)
        val payloadLength =
            ((header[4].toLong() and 0xFFL) shl 24) or
                ((header[5].toLong() and 0xFFL) shl 16) or
                ((header[6].toLong() and 0xFFL) shl 8) or
                (header[7].toLong() and 0xFFL)

        val type = FrameType.fromCode(typeCode)
            ?: throw ProtocolException(ProtocolErrorCode.PROTOCOL_VIOLATION, "Unknown frame type: $typeCode")
        if (payloadLength > type.maxPayloadBytes.toLong()) {
            throw ProtocolException(
                ProtocolErrorCode.FRAME_TOO_LARGE,
                "Frame $type length $payloadLength exceeds limit ${type.maxPayloadBytes}",
            )
        }
        return FrameHeader(type = type, flags = flags, streamId = streamId, payloadLength = payloadLength.toInt())
    }

    fun encodeMessage(message: ProtocolMessage, streamId: Int = 0): ByteArray {
        val w = ByteWriter(128)
        when (message) {
            is ProtocolMessage.Hello -> {
                w.writeU16(message.major)
                w.writeU16(message.minor)
                w.writeU32(message.capabilities.toLong() and 0xFFFF_FFFFL)
                w.writeUtf8U8(message.deviceName, ProtocolConstants.MAX_DEVICE_NAME_BYTES)
                w.writeU8(message.authMode.code)
                w.writeU16(message.authMaterial.size)
                w.writeBytes(message.authMaterial)
            }
            is ProtocolMessage.AuthReveal -> w.writeBytes(message.nonceA)
            is ProtocolMessage.AuthConfirm -> w.writeU8(if (message.accepted) 1 else 0)
            is ProtocolMessage.Offer -> {
                w.writeBytes(message.batchId)
                w.writeU32(message.items.size.toLong())
                w.writeI64(message.totalBytes)
                for (item in message.items) {
                    w.writeU32(item.itemId)
                    w.writeU8(item.kind.code)
                    w.writeUtf8U16(item.relativePath, ProtocolConstants.MAX_RELATIVE_PATH_BYTES)
                    w.writeI64(item.sizeBytes)
                    w.writeI64(item.mtimeUtcMs)
                    w.writeUtf8U8(item.mimeType, 128, allowEmpty = true)
                    w.writeUtf8U8(item.sourceTag, 64, allowEmpty = true)
                }
            }
            is ProtocolMessage.Accept -> {
                w.writeBytes(message.batchId)
                w.writeU8(if (message.accepted) 1 else 0)
                w.writeU32(message.items.size.toLong())
                for (item in message.items) {
                    w.writeU32(item.itemId)
                    w.writeI64(item.resumeOffset)
                    w.writeU8(item.partialSha256.size)
                    if (item.partialSha256.isNotEmpty()) w.writeBytes(item.partialSha256)
                }
            }
            is ProtocolMessage.DataChunk -> {
                w.writeU32(message.itemId)
                w.writeI64(message.offset)
                w.writeBytes(message.bytes, 0, message.length)
            }
            is ProtocolMessage.FileEnd -> {
                w.writeU32(message.itemId)
                w.writeI64(message.totalBytesSent)
                w.writeBytes(message.sha256)
            }
            is ProtocolMessage.Ack -> {
                w.writeU32(message.itemId)
                w.writeU8(message.status.code)
                w.writeI64(message.persistedBytes)
            }
            is ProtocolMessage.Pause -> {
                w.writeBytes(message.batchId)
                w.writeU8(message.reason.code)
            }
            is ProtocolMessage.Cancel -> {
                w.writeBytes(message.batchId)
                w.writeU32(message.itemId)
                w.writeU8(message.reason.code)
            }
            is ProtocolMessage.Error -> {
                w.writeU16(message.code)
                w.writeU8(if (message.fatal) 1 else 0)
                val truncated = truncateUtf8(message.message, ProtocolConstants.MAX_ERROR_MESSAGE_BYTES)
                w.writeU16(truncated.size)
                w.writeBytes(truncated)
            }
            is ProtocolMessage.Ping -> {
                w.writeU32(message.seq)
                w.writeI64(message.timestampMs)
            }
            is ProtocolMessage.Pong -> {
                w.writeU32(message.seq)
                w.writeI64(message.timestampMs)
            }
        }
        return encodeRawFrame(RawFrame(message.frameType, flags = 0, streamId = streamId, payload = w.toByteArray()))
    }

    fun writeMessage(output: OutputStream, message: ProtocolMessage, streamId: Int = 0, flush: Boolean = true) {
        output.write(encodeMessage(message, streamId))
        if (flush) output.flush()
    }

    fun decodeMessage(frame: RawFrame): ProtocolMessage {
        val r = ByteReader(frame.payload)
        val msg = when (frame.type) {
            FrameType.HELLO -> {
                val major = r.readU16()
                val minor = r.readU16()
                val caps = r.readU32().toInt()
                val name = r.readUtf8U8(ProtocolConstants.MAX_DEVICE_NAME_BYTES)
                val authCode = r.readU8()
                val authMode = AuthMode.fromCode(authCode) ?: throw ProtocolException(
                    ProtocolErrorCode.PROTOCOL_VIOLATION,
                    "Unknown auth mode $authCode",
                )
                val authLen = r.readU16()
                if (authLen > 128) {
                    throw ProtocolException(ProtocolErrorCode.PROTOCOL_VIOLATION, "Auth material too large: $authLen")
                }
                val authMaterial = r.readBytes(authLen)
                ProtocolMessage.Hello(
                    major = major,
                    minor = minor,
                    capabilities = caps,
                    deviceName = name,
                    authMode = authMode,
                    authMaterial = authMaterial,
                )
            }
            FrameType.AUTH_REVEAL -> ProtocolMessage.AuthReveal(r.readBytes(32))
            FrameType.AUTH_CONFIRM -> {
                val v = r.readU8()
                if (v != 0 && v != 1) {
                    throw ProtocolException(ProtocolErrorCode.PROTOCOL_VIOLATION, "Invalid boolean byte: $v")
                }
                ProtocolMessage.AuthConfirm(v == 1)
            }
            FrameType.OFFER -> decodeOffer(r)
            FrameType.ACCEPT -> decodeAccept(r)
            FrameType.DATA -> {
                val itemId = r.readU32()
                val offset = r.readI64()
                if (offset < 0L) {
                    throw ProtocolException(ProtocolErrorCode.PROTOCOL_VIOLATION, "Negative DATA offset")
                }
                val bytes = r.readRemainingBytes()
                ProtocolMessage.DataChunk(itemId = itemId, offset = offset, bytes = bytes)
            }
            FrameType.FILE_END -> {
                val itemId = r.readU32()
                val totalSent = r.readI64()
                if (totalSent < 0L) {
                    throw ProtocolException(ProtocolErrorCode.PROTOCOL_VIOLATION, "Negative FILE_END length")
                }
                val sha256 = r.readBytes(32)
                ProtocolMessage.FileEnd(itemId = itemId, totalBytesSent = totalSent, sha256 = sha256)
            }
            FrameType.ACK -> {
                val itemId = r.readU32()
                val statusCode = r.readU8()
                val status = AckStatus.fromCode(statusCode) ?: throw ProtocolException(
                    ProtocolErrorCode.PROTOCOL_VIOLATION,
                    "Unknown ACK status $statusCode",
                )
                val persisted = r.readI64()
                if (persisted < 0L) {
                    throw ProtocolException(ProtocolErrorCode.PROTOCOL_VIOLATION, "Negative persistedBytes")
                }
                ProtocolMessage.Ack(itemId = itemId, status = status, persistedBytes = persisted)
            }
            FrameType.PAUSE -> {
                val batchId = r.readBytes(16)
                val reason = PauseCancelReason.fromCode(r.readU8()) ?: throw ProtocolException(
                    ProtocolErrorCode.PROTOCOL_VIOLATION,
                    "Unknown PAUSE reason",
                )
                ProtocolMessage.Pause(batchId, reason)
            }
            FrameType.CANCEL -> {
                val batchId = r.readBytes(16)
                val itemId = r.readU32()
                val reason = PauseCancelReason.fromCode(r.readU8()) ?: throw ProtocolException(
                    ProtocolErrorCode.PROTOCOL_VIOLATION,
                    "Unknown CANCEL reason",
                )
                ProtocolMessage.Cancel(batchId, itemId, reason)
            }
            FrameType.ERROR -> {
                val code = r.readU16()
                val fatalByte = r.readU8()
                if (fatalByte != 0 && fatalByte != 1) {
                    throw ProtocolException(ProtocolErrorCode.PROTOCOL_VIOLATION, "Invalid fatal flag")
                }
                val message = r.readUtf8U16(ProtocolConstants.MAX_ERROR_MESSAGE_BYTES, allowEmpty = true)
                ProtocolMessage.Error(code = code, fatal = fatalByte == 1, message = message)
            }
            FrameType.PING -> ProtocolMessage.Ping(seq = r.readU32(), timestampMs = r.readI64())
            FrameType.PONG -> ProtocolMessage.Pong(seq = r.readU32(), timestampMs = r.readI64())
        }
        r.ensureConsumed()
        return msg
    }

    private fun decodeOffer(r: ByteReader): ProtocolMessage.Offer {
        val batchId = r.readBytes(16)
        val countLong = r.readU32()
        if (countLong < 1L || countLong > ProtocolConstants.MAX_OFFER_ITEMS.toLong()) {
            throw ProtocolException(ProtocolErrorCode.PROTOCOL_VIOLATION, "Offer itemCount $countLong out of bounds")
        }
        val count = countLong.toInt()
        val totalBytes = r.readI64()
        if (totalBytes < 0L) {
            throw ProtocolException(ProtocolErrorCode.PROTOCOL_VIOLATION, "Negative offer totalBytes")
        }
        val items = ArrayList<OfferItem>(minOf(count, 1024))
        repeat(count) {
            val itemId = r.readU32()
            val kindCode = r.readU8()
            val kind = OfferItemKind.fromCode(kindCode) ?: throw ProtocolException(
                ProtocolErrorCode.PROTOCOL_VIOLATION,
                "Unknown item kind $kindCode",
            )
            val rawPath = r.readUtf8U16(ProtocolConstants.MAX_RELATIVE_PATH_BYTES)
            // Enforce path validation eagerly during OFFER decoding.
            PathSanitizer.sanitizeRelativePath(rawPath)
            val size = r.readI64()
            if (size < 0L) {
                throw ProtocolException(ProtocolErrorCode.PROTOCOL_VIOLATION, "Negative item size")
            }
            val mtime = r.readI64()
            val mime = r.readUtf8U8(128, allowEmpty = true)
            val tag = r.readUtf8U8(64, allowEmpty = true)
            items += OfferItem(itemId, kind, rawPath, size, mtime, mime, tag)
        }
        return ProtocolMessage.Offer(batchId = batchId, totalBytes = totalBytes, items = items)
    }

    private fun decodeAccept(r: ByteReader): ProtocolMessage.Accept {
        val batchId = r.readBytes(16)
        val dec = r.readU8()
        if (dec != 0 && dec != 1) {
            throw ProtocolException(ProtocolErrorCode.PROTOCOL_VIOLATION, "Invalid ACCEPT decision $dec")
        }
        val countLong = r.readU32()
        if (countLong > ProtocolConstants.MAX_OFFER_ITEMS.toLong()) {
            throw ProtocolException(ProtocolErrorCode.PROTOCOL_VIOLATION, "Accept count $countLong out of bounds")
        }
        val count = countLong.toInt()
        val items = ArrayList<AcceptedItem>(minOf(count, 1024))
        repeat(count) {
            val itemId = r.readU32()
            val resumeOffset = r.readI64()
            if (resumeOffset < 0L) {
                throw ProtocolException(ProtocolErrorCode.PROTOCOL_VIOLATION, "Negative resumeOffset")
            }
            val shaLen = r.readU8()
            if ((resumeOffset == 0L && shaLen != 0) || (resumeOffset > 0L && shaLen != 32)) {
                throw ProtocolException(ProtocolErrorCode.PROTOCOL_VIOLATION, "Invalid partialSha256 length $shaLen")
            }
            val sha = if (shaLen == 0) ByteArray(0) else r.readBytes(32)
            items += AcceptedItem(itemId, resumeOffset, sha)
        }
        return ProtocolMessage.Accept(batchId = batchId, accepted = dec == 1, items = items)
    }

    private fun writeHeader(w: ByteWriter, type: FrameType, flags: Int, streamId: Int, payloadLength: Long) {
        w.writeU8(type.code)
        w.writeU8(flags)
        w.writeU16(streamId)
        w.writeU32(payloadLength)
    }

    private fun writeU32Be(dest: ByteArray, offset: Int, value: Long) {
        dest[offset] = ((value ushr 24) and 0xFF).toByte()
        dest[offset + 1] = ((value ushr 16) and 0xFF).toByte()
        dest[offset + 2] = ((value ushr 8) and 0xFF).toByte()
        dest[offset + 3] = (value and 0xFF).toByte()
    }

    private fun writeI64Be(dest: ByteArray, offset: Int, value: Long) {
        for (i in 0..7) {
            dest[offset + i] = ((value ushr ((7 - i) * 8)) and 0xFF).toByte()
        }
    }

    private fun truncateUtf8(text: String, maxBytes: Int): ByteArray {
        val raw = text.toByteArray(StandardCharsets.UTF_8)
        return if (raw.size <= maxBytes) raw else raw.copyOf(maxBytes)
    }
}
