package dev.offlineshare.protocol

import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.InputStream
import java.nio.charset.StandardCharsets

internal class ByteWriter(initialCapacity: Int = 128) {
    private val out = ByteArrayOutputStream(initialCapacity)

    fun writeU8(value: Int) {
        require(value in 0..0xFF) { "uint8 out of range: $value" }
        out.write(value)
    }

    fun writeU16(value: Int) {
        require(value in 0..0xFFFF) { "uint16 out of range: $value" }
        out.write((value ushr 8) and 0xFF)
        out.write(value and 0xFF)
    }

    fun writeU32(value: Long) {
        require(value in 0L..0xFFFF_FFFFL) { "uint32 out of range: $value" }
        out.write(((value ushr 24) and 0xFF).toInt())
        out.write(((value ushr 16) and 0xFF).toInt())
        out.write(((value ushr 8) and 0xFF).toInt())
        out.write((value and 0xFF).toInt())
    }

    fun writeI64(value: Long) {
        for (shift in 56 downTo 0 step 8) {
            out.write(((value ushr shift) and 0xFF).toInt())
        }
    }

    fun writeBytes(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size) {
        out.write(bytes, offset, length)
    }

    fun writeUtf8U8(text: String, maxBytes: Int, allowEmpty: Boolean = false) {
        val encoded = text.toByteArray(StandardCharsets.UTF_8)
        val min = if (allowEmpty) 0 else 1
        require(encoded.size in min..maxBytes) { "UTF-8 length ${encoded.size} outside $min..$maxBytes" }
        writeU8(encoded.size)
        if (encoded.isNotEmpty()) writeBytes(encoded)
    }

    fun writeUtf8U16(text: String, maxBytes: Int, allowEmpty: Boolean = false) {
        val encoded = text.toByteArray(StandardCharsets.UTF_8)
        val min = if (allowEmpty) 0 else 1
        require(encoded.size in min..maxBytes) { "UTF-8 length ${encoded.size} outside $min..$maxBytes" }
        writeU16(encoded.size)
        if (encoded.isNotEmpty()) writeBytes(encoded)
    }

    fun toByteArray(): ByteArray = out.toByteArray()
}

internal class ByteReader(private val data: ByteArray) {
    private var offset = 0

    val remaining: Int get() = data.size - offset

    fun readU8(): Int {
        ensureRemaining(1)
        return data[offset++].toInt() and 0xFF
    }

    fun readU16(): Int {
        ensureRemaining(2)
        val b0 = data[offset++].toInt() and 0xFF
        val b1 = data[offset++].toInt() and 0xFF
        return (b0 shl 8) or b1
    }

    fun readU32(): Long {
        ensureRemaining(4)
        var result = 0L
        repeat(4) {
            result = (result shl 8) or (data[offset++].toLong() and 0xFFL)
        }
        return result
    }

    fun readI64(): Long {
        ensureRemaining(8)
        var result = 0L
        repeat(8) {
            result = (result shl 8) or (data[offset++].toLong() and 0xFFL)
        }
        return result
    }

    fun readBytes(length: Int): ByteArray {
        if (length < 0) {
            throw ProtocolException(ProtocolErrorCode.PROTOCOL_VIOLATION, "Negative length: $length")
        }
        ensureRemaining(length)
        val slice = data.copyOfRange(offset, offset + length)
        offset += length
        return slice
    }

    fun readRemainingBytes(): ByteArray = readBytes(remaining)

    fun readUtf8U8(maxBytes: Int, allowEmpty: Boolean = false): String {
        val len = readU8()
        val min = if (allowEmpty) 0 else 1
        if (len < min || len > maxBytes) {
            throw ProtocolException(ProtocolErrorCode.PROTOCOL_VIOLATION, "Invalid UTF-8 length: $len")
        }
        return if (len == 0) "" else String(readBytes(len), StandardCharsets.UTF_8)
    }

    fun readUtf8U16(maxBytes: Int, allowEmpty: Boolean = false): String {
        val len = readU16()
        val min = if (allowEmpty) 0 else 1
        if (len < min || len > maxBytes) {
            throw ProtocolException(ProtocolErrorCode.PROTOCOL_VIOLATION, "Invalid UTF-8 u16 length: $len")
        }
        return if (len == 0) "" else String(readBytes(len), StandardCharsets.UTF_8)
    }

    fun ensureConsumed() {
        if (remaining != 0) {
            throw ProtocolException(
                ProtocolErrorCode.PROTOCOL_VIOLATION,
                "Trailing unread bytes: $remaining",
            )
        }
    }

    private fun ensureRemaining(needed: Int) {
        if (remaining < needed) {
            throw ProtocolException(
                ProtocolErrorCode.PROTOCOL_VIOLATION,
                "Truncated payload: need $needed bytes, have $remaining",
            )
        }
    }
}

internal fun InputStream.readExact(length: Int): ByteArray {
    val buffer = ByteArray(length)
    readExactInto(buffer, 0, length)
    return buffer
}

internal fun InputStream.readExactInto(dest: ByteArray, offset: Int, length: Int) {
    var totalRead = 0
    while (totalRead < length) {
        val read = read(dest, offset + totalRead, length - totalRead)
        if (read < 0) {
            throw EOFException("Stream ended after $totalRead/$length bytes")
        }
        totalRead += read
    }
}
