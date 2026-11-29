package dev.offlineshare.protocol

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.nio.charset.StandardCharsets

class ProtocolVectorTest {
    @Test
    fun `vector A compact bootstrap binary and QR match spec`() {
        val expectedHex =
            "4f5350310101000102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f" +
                "65b403326a5652346ee2b88693df01814cb551be8b56b0b5d5e42e97c51f7ee5" +
                "000000006b49d20005506978656c010106c0a8012abca3"
        val expectedB64Url =
            "T1NQMQEBAAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh9ltAMyalZSNG7iuIaT3wGBTLVRvotWsLXV5C6XxR9-5QAAAABrSdIABVBpeGVsAQEGwKgBKryj"

        val payload = BootstrapPayload(
            flags = 0x01,
            sessionId = ByteArray(16) { it.toByte() },
            token = ByteArray(16) { (it + 16).toByte() },
            certFingerprintSha256 = SecurityPrimitives.sha256("test-host-cert".toByteArray(StandardCharsets.UTF_8)),
            expiryEpochSec = 1_800_000_000L,
            nickname = "Pixel",
            candidates = listOf(
                BootstrapCandidate.LanIpv4Tcp(
                    addressBytes = byteArrayOf(192.toByte(), 168.toByte(), 1, 42),
                    port = 48291,
                ),
            ),
        )

        assertEquals(expectedHex, payload.encodeBinary().toHex())
        assertEquals("osp1:$expectedB64Url", payload.encodeQrText())
        assertEquals("https://example.test/p#$expectedB64Url", payload.encodeQrText("example.test"))
        assertEquals(
            "https://x-jay512.github.io/X-Jay/p#$expectedB64Url",
            payload.encodeQrText("https://x-jay512.github.io/X-Jay/"),
        )

        val decoded = BootstrapPayload.decodeQrText("https://example.test/p#$expectedB64Url")
        assertEquals(payload, decoded)
        assertFalse(decoded.isExpired(1_800_000_000L))
        assertTrue(decoded.isExpired(1_800_000_001L))
    }

    @Test
    fun `vector B HELLO frame matches spec`() {
        val expectedHex =
            "0100000000000021000100000000000d05506978656c010010101112131415161718191a1b1c1d1e1f"
        val hello = ProtocolMessage.Hello(
            major = 1,
            minor = 0,
            capabilities = ProtocolConstants.DEFAULT_CAPABILITIES,
            deviceName = "Pixel",
            authMode = AuthMode.TOKEN,
            authMaterial = ByteArray(16) { (it + 16).toByte() },
        )

        val encoded = FrameCodec.encodeMessage(hello)
        assertEquals(expectedHex, encoded.toHex())

        val frame = FrameCodec.readRawFrame(ByteArrayInputStream(encoded))
        assertEquals(hello, FrameCodec.decodeMessage(frame))
    }

    @Test
    fun `vector C commit then reveal SAS matches spec`() {
        val nonceA = ByteArray(32) { 0xAA.toByte() }
        val nonceB = ByteArray(32) { 0xBB.toByte() }
        val commitA = SecurityPrimitives.computeCommit(nonceA)
        val fpA = SecurityPrimitives.sha256("certA".toByteArray(StandardCharsets.UTF_8))
        val fpB = SecurityPrimitives.sha256("certB".toByteArray(StandardCharsets.UTF_8))

        assertEquals("e0e77a507412b120f6ede61f62295b1a7b2ff19d3dcc8f7253e51663470c888e", commitA.toHex())
        assertEquals("354362", SecurityPrimitives.deriveSixDigitSas(nonceA, nonceB, fpA, fpB))
    }

    @Test
    fun `vector D single pass sha256 matches spec`() {
        val digest = SecurityPrimitives.sha256("hello\n".toByteArray(StandardCharsets.UTF_8))
        assertEquals("5891b5b522d5df086d0ff0b110fbd9d21bb4fc7163af34d08286a2e846f6be03", digest.toHex())
    }

    @Test
    fun `oversized frame header fails before payload read`() {
        // Header claiming type=HELLO (0x01) with payloadLength = 10_000_000 bytes (> 1 MiB limit).
        val hostileHeader = byteArrayOf(0x01, 0x00, 0x00, 0x00, 0x00, 0x98.toByte(), 0x96.toByte(), 0x80.toByte())
        try {
            FrameCodec.readRawFrame(ByteArrayInputStream(hostileHeader))
            fail("Expected ProtocolException for oversized frame")
        } catch (ex: ProtocolException) {
            assertEquals(ProtocolErrorCode.FRAME_TOO_LARGE, ex.errorCode)
        }
    }

    @Test
    fun `path sanitizer rejects traversal and preserves safe nested paths`() {
        assertEquals(listOf("Photos", "Trip_1", "img.jpg"), PathSanitizer.sanitizeRelativePath("Photos/Trip:1/img.jpg"))

        val invalidPaths = listOf(
            "",
            "/etc/passwd",
            "../secret.txt",
            "a/../b.txt",
            "a\\b.txt",
            "C:foo.txt",
            "dir/..",
            "bad\u0000name.txt",
        )
        for (bad in invalidPaths) {
            try {
                PathSanitizer.sanitizeRelativePath(bad)
                fail("Expected INVALID_PATH for '$bad'")
            } catch (ex: ProtocolException) {
                assertEquals(ProtocolErrorCode.INVALID_PATH, ex.errorCode)
            }
        }
    }

    @Test
    fun `constant time equals behaves accurately`() {
        val a = byteArrayOf(1, 2, 3, 4)
        val b = byteArrayOf(1, 2, 3, 4)
        val c = byteArrayOf(1, 2, 3, 5)
        assertTrue(SecurityPrimitives.constantTimeEquals(a, b))
        assertFalse(SecurityPrimitives.constantTimeEquals(a, c))
        assertArrayEquals(a, b)
    }

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }
}
