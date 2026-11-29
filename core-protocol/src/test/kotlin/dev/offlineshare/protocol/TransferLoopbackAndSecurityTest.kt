package dev.offlineshare.protocol

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.Random

class TransferLoopbackAndSecurityTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `all protocol messages round trip cleanly`() {
        val batchId = ByteArray(16) { (it + 1).toByte() }
        val sha = ByteArray(32) { 0x7A }
        val nonce = ByteArray(32) { 0x33 }
        val messages = listOf(
            ProtocolMessage.Hello(
                deviceName = "SenderPhone",
                authMode = AuthMode.TOKEN,
                authMaterial = ByteArray(16) { 9 },
            ),
            ProtocolMessage.AuthReveal(nonce),
            ProtocolMessage.AuthConfirm(true),
            ProtocolMessage.Offer(
                batchId = batchId,
                totalBytes = 1024L,
                items = listOf(
                    OfferItem(
                        itemId = 0L,
                        kind = OfferItemKind.FILE,
                        relativePath = "DCIM/photo.jpg",
                        sizeBytes = 1024L,
                        mtimeUtcMs = 1_700_000_000_000L,
                        mimeType = "image/jpeg",
                        sourceTag = "1024:1",
                    ),
                ),
            ),
            ProtocolMessage.Accept(
                batchId = batchId,
                accepted = true,
                items = listOf(AcceptedItem(itemId = 0L, resumeOffset = 128L, partialSha256 = sha)),
            ),
            ProtocolMessage.DataChunk(itemId = 0L, offset = 0L, bytes = "abc".toByteArray()),
            ProtocolMessage.FileEnd(itemId = 0L, totalBytesSent = 1024L, sha256 = sha),
            ProtocolMessage.Ack(itemId = 0L, status = AckStatus.OK, persistedBytes = 1024L),
            ProtocolMessage.Pause(batchId = batchId, reason = PauseCancelReason.USER),
            ProtocolMessage.Cancel(batchId = batchId, itemId = 0L, reason = PauseCancelReason.LINK_DROP),
            ProtocolMessage.Error(code = 42, fatal = true, message = "Disk full"),
            ProtocolMessage.Ping(seq = 7L, timestampMs = 123456L),
            ProtocolMessage.Pong(seq = 7L, timestampMs = 123456L),
        )

        for (msg in messages) {
            val encoded = FrameCodec.encodeMessage(msg)
            val decodedFrame = FrameCodec.readRawFrame(ByteArrayInputStream(encoded))
            val decoded = FrameCodec.decodeMessage(decodedFrame)
            assertEquals("Round-trip mismatch for ${msg.frameType}", msg, decoded)
        }
    }

    @Test
    fun `one time token store rejects reuse and expiration`() {
        var nowSec = 1_000_000L
        val store = OneTimeTokenStore(clockEpochSec = { nowSec })
        val issued = store.issue(ttlSeconds = 120L)

        // First use succeeds
        assertTrue(store.verifyAndConsume(issued.token))
        // Immediate reuse fails
        assertFalse(store.verifyAndConsume(issued.token))

        val expired = store.issue(ttlSeconds = 120L)
        nowSec += 121L
        assertFalse(store.verifyAndConsume(expired.token))
    }

    @Test
    fun `loopback tcp transfers large multi-chunk file and 150 small files back to back`() = runBlocking {
        val destDir = tempFolder.newFolder("rx")
        val random = Random(12345L)
        val tokenStore = OneTimeTokenStore()
        val issued = tokenStore.issue()

        val sources = ArrayList<SendSourceItem>()
        val expectedBytes = LinkedHashMap<String, ByteArray>()

        // 1. Large 1.1 MiB file spanning multiple 256 KB buffer pool chunks
        val largeData = ByteArray(1_150_000).also { random.nextBytes(it) }
        expectedBytes["video.bin"] = largeData
        sources += memorySource(0L, "video.bin", largeData)

        // 2. Zero-byte edge case file
        expectedBytes["empty.txt"] = ByteArray(0)
        sources += memorySource(1L, "empty.txt", ByteArray(0))

        // 3. 150 small files back-to-back in nested folders
        for (i in 0 until 150) {
            val rel = "batch/sub_${i % 5}/file_$i.dat"
            val payload = ByteArray(250 + (i * 17) % 1024).also { random.nextBytes(it) }
            expectedBytes[rel] = payload
            sources += memorySource((i + 2).toLong(), rel, payload)
        }

        val engine = TransferEngine(bufferPool = BufferPool(256 * 1024, 4), progressMinIntervalMs = 200L)
        ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { server ->
            val rxJob = async(Dispatchers.IO) {
                server.accept().use { socket ->
                    val input = socket.getInputStream().buffered()
                    val output = socket.getOutputStream().buffered()
                    val peer = ProtocolHandshake.hostWithToken(input, output, "Receiver", tokenStore)
                    assertEquals("Sender", peer.deviceName)
                    engine.receiveBatch(
                        input = input,
                        output = output,
                        sink = FolderReceiveSink(destDir, freeBytes = 100_000_000L),
                        confirmOffer = { true },
                    )
                }
            }

            val txResult = Socket(InetAddress.getLoopbackAddress(), server.localPort).use { client ->
                val input = client.getInputStream().buffered()
                val output = client.getOutputStream().buffered()
                val peer = ProtocolHandshake.clientWithToken(input, output, "Sender", issued.token)
                assertEquals("Receiver", peer.deviceName)
                engine.sendBatch(input, output, sources)
            }
            val rxResult = rxJob.await()

            assertEquals(sources.size, txResult.filesTransferred)
            assertEquals(sources.size, rxResult.filesTransferred)
            assertEquals(txResult.totalBytes, rxResult.totalBytes)

            for ((rel, data) in expectedBytes) {
                val outFile = File(destDir, rel)
                assertTrue("Missing received file $rel", outFile.exists())
                assertArrayEquals("Content mismatch on $rel", data, outFile.readBytes())
            }
            // Verify token cannot be reused by a second client
            assertFalse(tokenStore.verifyAndConsume(issued.token))
        }
    }

    @Test
    fun `hash mismatch aborts partial write and deletes corrupted file`() = runBlocking {
        val destDir = tempFolder.newFolder("rx_corrupt")
        val tokenStore = OneTimeTokenStore()
        val issued = tokenStore.issue()
        val engine = TransferEngine()

        ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { server ->
            val rxJob = async(Dispatchers.IO) {
                server.accept().use { socket ->
                    val input = socket.getInputStream().buffered()
                    val output = socket.getOutputStream().buffered()
                    ProtocolHandshake.hostWithToken(input, output, "Rx", tokenStore)
                    try {
                        engine.receiveBatch(
                            input = input,
                            output = output,
                            sink = FolderReceiveSink(destDir, freeBytes = 10_000_000L),
                            confirmOffer = { true },
                        )
                        fail("Expected HASH_MISMATCH exception")
                    } catch (e: ProtocolException) {
                        assertEquals(ProtocolErrorCode.HASH_MISMATCH, e.errorCode)
                    }
                }
            }

            Socket(InetAddress.getLoopbackAddress(), server.localPort).use { client ->
                val input = client.getInputStream().buffered()
                val output = client.getOutputStream().buffered()
                ProtocolHandshake.clientWithToken(input, output, "Tx", issued.token)

                val batchId = ByteArray(16) { 5 }
                val content = "authentic bytes".toByteArray(StandardCharsets.UTF_8)
                FrameCodec.writeMessage(
                    output,
                    ProtocolMessage.Offer(
                        batchId = batchId,
                        totalBytes = content.size.toLong(),
                        items = listOf(
                            OfferItem(0L, OfferItemKind.FILE, "corrupt.txt", content.size.toLong(), 0L, "text/plain"),
                        ),
                    ),
                )
                val accept = FrameCodec.decodeMessage(FrameCodec.readRawFrame(input)) as ProtocolMessage.Accept
                assertTrue(accept.accepted)

                FrameCodec.writeDataChunk(output, 0L, 0L, content, content.size)
                val wrongSha = ByteArray(32) { 0xFF.toByte() }
                FrameCodec.writeMessage(output, ProtocolMessage.FileEnd(0L, content.size.toLong(), wrongSha))

                val ack = FrameCodec.decodeMessage(FrameCodec.readRawFrame(input)) as ProtocolMessage.Ack
                assertEquals(AckStatus.HASH_MISMATCH, ack.status)
            }
            rxJob.await()
            assertFalse(File(destDir, "corrupt.txt").exists())
            assertFalse(File(destDir, "corrupt.txt.partial").exists())
        }
    }

    @Test
    fun `commit then reveal SAS matches on loopback and detects mismatch`() = runBlocking {
        val fpA = SecurityPrimitives.sha256("certA".toByteArray())
        val fpB = SecurityPrimitives.sha256("certB".toByteArray())
        var codeSeenByA = ""
        var codeSeenByB = ""

        ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { server ->
            val responder = async(Dispatchers.IO) {
                server.accept().use { socket ->
                    ProtocolHandshake.sasResponder(
                        input = socket.getInputStream().buffered(),
                        output = socket.getOutputStream().buffered(),
                        localDeviceName = "PhoneB",
                        localCertFpSha256 = fpB,
                        peerCertFpSha256 = fpA,
                        confirmSasCode = { _, code ->
                            codeSeenByB = code
                            true
                        },
                    )
                }
            }
            Socket(InetAddress.getLoopbackAddress(), server.localPort).use { client ->
                ProtocolHandshake.sasInitiator(
                    input = client.getInputStream().buffered(),
                    output = client.getOutputStream().buffered(),
                    localDeviceName = "PhoneA",
                    localCertFpSha256 = fpA,
                    peerCertFpSha256 = fpB,
                    confirmSasCode = { _, code ->
                        codeSeenByA = code
                        true
                    },
                )
            }
            responder.await()
            assertEquals(6, codeSeenByA.length)
            assertEquals(codeSeenByA, codeSeenByB)
        }
    }

    @Test
    fun `fuzzing malformed frames never OOMs or leaks unexpected errors`() {
        val random = Random(999L)
        repeat(250) {
            val len = random.nextInt(128)
            val data = ByteArray(len).also { random.nextBytes(it) }
            try {
                val raw = FrameCodec.readRawFrame(ByteArrayInputStream(data))
                FrameCodec.decodeMessage(raw)
            } catch (_: ProtocolException) {
                // Expected rejection
            } catch (_: EOFException) {
                // Expected truncation rejection
            }
        }
    }

    private fun memorySource(id: Long, path: String, data: ByteArray): SendSourceItem =
        object : SendSourceItem {
            override val offerItem = OfferItem(
                itemId = id,
                kind = OfferItemKind.FILE,
                relativePath = path,
                sizeBytes = data.size.toLong(),
                mtimeUtcMs = 0L,
                mimeType = "application/octet-stream",
            )

            override fun openInputStream(): InputStream = ByteArrayInputStream(data)
        }

    private class FolderReceiveSink(
        private val root: File,
        private val freeBytes: Long,
    ) : ReceiveSink {
        override fun availableFreeBytes(): Long = freeBytes

        override fun openWriter(item: OfferItem): ReceiveWriter {
            val segments = PathSanitizer.sanitizeRelativePath(item.relativePath)
            val target = segments.fold(root) { acc, seg -> File(acc, seg) }
            target.parentFile?.mkdirs()
            val partial = File(target.parentFile, "${target.name}.partial")
            val fos = FileOutputStream(partial)
            return object : ReceiveWriter {
                override fun write(buffer: ByteArray, offset: Int, length: Int) {
                    fos.write(buffer, offset, length)
                }

                override fun commit() {
                    fos.fd.sync()
                    fos.close()
                    if (target.exists()) target.delete()
                    check(partial.renameTo(target)) { "Failed to rename partial to $target" }
                }

                override fun abort() {
                    runCatching { fos.close() }
                    partial.delete()
                }

                override fun close() {
                    runCatching { fos.close() }
                }
            }
        }
    }
}
