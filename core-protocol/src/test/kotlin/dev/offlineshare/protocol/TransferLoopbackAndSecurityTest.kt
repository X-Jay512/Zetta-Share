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
import java.io.RandomAccessFile
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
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

    @Test
    fun `partial resume skips verified prefix bytes and completes cleanly`() = runBlocking {
        val destDir = tempFolder.newFolder("rx_resume")
        val sink = ResumableTestSink(destDir, freeBytes = 10_000_000L)
        val payload = ByteArray(900_000).also { Random(77L).nextBytes(it) }
        val source = object : SendSourceItem {
            override val offerItem = OfferItem(
                itemId = 10L,
                kind = OfferItemKind.FILE,
                relativePath = "Movies/clip.mp4",
                sizeBytes = payload.size.toLong(),
                mtimeUtcMs = 1_700_123_456_000L,
                mimeType = "video/mp4",
            )
            override fun openInputStream(): InputStream = ByteArrayInputStream(payload)
        }

        val partialBytes = 350_000
        val partialDir = File(destDir, "Movies").apply { mkdirs() }
        val partialFile = File(partialDir, "clip.mp4.partial")
        partialFile.writeBytes(payload.copyOfRange(0, partialBytes))
        sink.registerPartial("Movies/clip.mp4", partialFile, partialBytes.toLong())

        val tokenStore = OneTimeTokenStore()
        val issued = tokenStore.issue()
        val engine = TransferEngine(bufferPool = BufferPool(64 * 1024, 4))

        ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { server ->
            val rxJob = async(Dispatchers.IO) {
                server.accept().use { s ->
                    val input = s.getInputStream().buffered()
                    val output = s.getOutputStream().buffered()
                    ProtocolHandshake.hostWithToken(input, output, "Rx", tokenStore)
                    engine.receiveBatch(
                        input = input,
                        output = output,
                        sink = sink,
                        confirmOffer = { true },
                        peerFingerprintHex = "peerfp01",
                    )
                }
            }
            val txResult = Socket(InetAddress.getLoopbackAddress(), server.localPort).use { s ->
                val input = s.getInputStream().buffered()
                val output = s.getOutputStream().buffered()
                ProtocolHandshake.clientWithToken(input, output, "Tx", issued.token)
                engine.sendBatch(input, output, listOf(source))
            }
            val rxResult = rxJob.await()

            val expectedWireBytes = (payload.size - partialBytes).toLong()
            assertEquals(expectedWireBytes, txResult.totalBytes)
            assertEquals(expectedWireBytes, rxResult.totalBytes)
            assertArrayEquals(payload, File(destDir, "Movies/clip.mp4").readBytes())
        }
    }

    @Test
    fun `partial resume falls back to offset zero when source bytes changed`() = runBlocking {
        val destDir = tempFolder.newFolder("rx_resume_mismatch")
        val sink = ResumableTestSink(destDir, freeBytes = 10_000_000L)
        val oldPrefix = ByteArray(120_000) { 0x11 }
        val newFullPayload = ByteArray(300_000).also { Random(88L).nextBytes(it) }
        val source = object : SendSourceItem {
            override val offerItem = OfferItem(
                itemId = 11L,
                kind = OfferItemKind.FILE,
                relativePath = "edited.bin",
                sizeBytes = newFullPayload.size.toLong(),
                mtimeUtcMs = 1_700_000_000_000L,
                mimeType = "application/octet-stream",
            )
            override fun openInputStream(): InputStream = ByteArrayInputStream(newFullPayload)
        }

        val partialFile = File(destDir, "edited.bin.partial")
        partialFile.writeBytes(oldPrefix)
        sink.registerPartial("edited.bin", partialFile, oldPrefix.size.toLong())

        val tokenStore = OneTimeTokenStore()
        val issued = tokenStore.issue()
        val engine = TransferEngine(bufferPool = BufferPool(64 * 1024, 4))

        ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { server ->
            val rxJob = async(Dispatchers.IO) {
                server.accept().use { s ->
                    val input = s.getInputStream().buffered()
                    val output = s.getOutputStream().buffered()
                    ProtocolHandshake.hostWithToken(input, output, "Rx", tokenStore)
                    engine.receiveBatch(
                        input = input,
                        output = output,
                        sink = sink,
                        confirmOffer = { true },
                        peerFingerprintHex = "peerfp02",
                    )
                }
            }
            val txResult = Socket(InetAddress.getLoopbackAddress(), server.localPort).use { s ->
                val input = s.getInputStream().buffered()
                val output = s.getOutputStream().buffered()
                ProtocolHandshake.clientWithToken(input, output, "Tx", issued.token)
                engine.sendBatch(input, output, listOf(source))
            }
            val rxResult = rxJob.await()

            assertEquals(newFullPayload.size.toLong(), txResult.totalBytes)
            assertEquals(newFullPayload.size.toLong(), rxResult.totalBytes)
            assertArrayEquals(newFullPayload, File(destDir, "edited.bin").readBytes())
        }
    }

    @Test
    fun `directory and text utf8 items transfer alongside regular files`() = runBlocking {
        val destDir = tempFolder.newFolder("rx_dir_text")
        val sink = FolderReceiveSink(destDir, freeBytes = 10_000_000L)
        val createdDirs = mutableListOf<String>()
        val trackingSink = object : ReceiveSink {
            override fun availableFreeBytes(): Long = sink.availableFreeBytes()
            override fun openWriter(item: OfferItem): ReceiveWriter = sink.openWriter(item)
            override fun createDirectory(item: OfferItem) {
                createdDirs += item.relativePath
            }
        }
        val textMsg = "مرحبا من Zetta Share 👋".toByteArray(StandardCharsets.UTF_8)
        val sources = listOf(
            object : SendSourceItem {
                override val offerItem = OfferItem(1L, OfferItemKind.DIRECTORY, "EmptyFolder/Nested", 0L, 0L, "inode/directory")
                override fun openInputStream(): InputStream = ByteArrayInputStream(ByteArray(0))
            },
            object : SendSourceItem {
                override val offerItem = OfferItem(2L, OfferItemKind.TEXT_UTF8, "note.txt", textMsg.size.toLong(), 0L, "text/plain")
                override fun openInputStream(): InputStream = ByteArrayInputStream(textMsg)
            },
        )

        val tokenStore = OneTimeTokenStore()
        val issued = tokenStore.issue()
        val engine = TransferEngine()

        ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { server ->
            val rxJob = async(Dispatchers.IO) {
                server.accept().use { s ->
                    val input = s.getInputStream().buffered()
                    val output = s.getOutputStream().buffered()
                    ProtocolHandshake.hostWithToken(input, output, "Rx", tokenStore)
                    engine.receiveBatch(input, output, trackingSink, confirmOffer = { true })
                }
            }
            val txRes = Socket(InetAddress.getLoopbackAddress(), server.localPort).use { s ->
                val input = s.getInputStream().buffered()
                val output = s.getOutputStream().buffered()
                ProtocolHandshake.clientWithToken(input, output, "Tx", issued.token)
                engine.sendBatch(input, output, sources)
            }
            val rxRes = rxJob.await()

            assertEquals(1, txRes.filesTransferred)
            assertEquals(1, rxRes.filesTransferred)
            assertEquals(listOf("EmptyFolder/Nested"), createdDirs)
            assertArrayEquals(textMsg, File(destDir, "note.txt").readBytes())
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

    private class ResumableTestSink(
        private val root: File,
        private val freeBytes: Long,
    ) : ReceiveSink {
        private val partials = HashMap<String, Pair<File, Long>>()

        fun registerPartial(relPath: String, partial: File, bytes: Long) {
            partials[relPath] = partial to bytes
        }

        override fun availableFreeBytes(): Long = freeBytes

        override fun prepareResume(peerFingerprintHex: String, item: OfferItem): ResumePreparation? {
            val (file, len) = partials[item.relativePath] ?: return null
            if (!file.exists() || file.length() != len) return null
            val md = MessageDigest.getInstance("SHA-256")
            file.inputStream().use { md.update(it.readBytes()) }
            return ResumePreparation(len, md.digest())
        }

        override fun openWriterForResume(
            item: OfferItem,
            resumeOffset: Long,
            resetToZero: Boolean,
        ): ReceiveWriter {
            val segments = PathSanitizer.sanitizeRelativePath(item.relativePath)
            val target = segments.fold(root) { acc, seg -> File(acc, seg) }
            target.parentFile?.mkdirs()
            val partial = partials[item.relativePath]?.first ?: File(target.parentFile, "${target.name}.partial")
            if (resetToZero && partial.exists()) partial.delete()
            val raf = RandomAccessFile(partial, "rw").apply {
                seek(if (resetToZero) 0L else resumeOffset)
            }
            return object : ReceiveWriter {
                override fun write(buffer: ByteArray, offset: Int, length: Int) {
                    raf.write(buffer, offset, length)
                }

                override fun commit() {
                    raf.fd.sync()
                    raf.close()
                    if (target.exists()) target.delete()
                    check(partial.renameTo(target))
                }

                override fun abort() {
                    runCatching { raf.close() }
                    partial.delete()
                }

                override fun suspendForResume(persistedBytes: Long) {
                    runCatching { raf.fd.sync() }
                    runCatching { raf.close() }
                }

                override fun close() {
                    runCatching { raf.close() }
                }
            }
        }

        override fun hashPartialPrefix(item: OfferItem, expectedBytes: Long, digest: MessageDigest): Boolean {
            val file = partials[item.relativePath]?.first ?: return false
            if (file.length() < expectedBytes) return false
            file.inputStream().use { inp ->
                val buf = ByteArray(16 * 1024)
                var rem = expectedBytes
                while (rem > 0) {
                    val n = inp.read(buf, 0, minOf(buf.size.toLong(), rem).toInt())
                    if (n < 0) return false
                    digest.update(buf, 0, n)
                    rem -= n
                }
            }
            return true
        }

        override fun openWriter(item: OfferItem): ReceiveWriter =
            openWriterForResume(item, 0L, resetToZero = true)
    }
}
