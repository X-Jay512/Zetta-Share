package dev.offlineshare.protocol

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import java.io.Closeable
import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference

interface SendSourceItem {
    val offerItem: OfferItem
    fun openInputStream(): InputStream
}

data class ResumePreparation(
    val resumeOffset: Long,
    val partialSha256: ByteArray,
) {
    override fun equals(other: Any?): Boolean =
        other is ResumePreparation &&
            resumeOffset == other.resumeOffset &&
            partialSha256.contentEquals(other.partialSha256)

    override fun hashCode(): Int = 31 * resumeOffset.hashCode() + partialSha256.contentHashCode()
}

interface ReceiveWriter : Closeable {
    fun write(buffer: ByteArray, offset: Int, length: Int)
    fun commit()
    fun abort()

    /**
     * Preserves already-written partial bytes (e.g. on link drop or user cancel)
     * so a subsequent session can resume from [persistedBytes].
     */
    fun suspendForResume(persistedBytes: Long) {
        abort()
    }
}

interface ReceiveSink {
    fun availableFreeBytes(): Long
    fun openWriter(item: OfferItem): ReceiveWriter

    fun createDirectory(item: OfferItem) = Unit

    fun prepareResume(peerFingerprintHex: String, item: OfferItem): ResumePreparation? = null

    fun openWriterForResume(
        item: OfferItem,
        resumeOffset: Long,
        resetToZero: Boolean = false,
    ): ReceiveWriter = openWriter(item)

    fun hashPartialPrefix(
        item: OfferItem,
        expectedBytes: Long,
        digest: MessageDigest,
    ): Boolean = false
}

enum class TransferDirection {
    SENDING,
    RECEIVING,
}

data class TransferProgress(
    val direction: TransferDirection,
    val currentFileName: String,
    val currentFileIndex: Int,
    val totalFiles: Int,
    val currentFileBytes: Long,
    val currentFileTotalBytes: Long,
    val totalBytesTransferred: Long,
    val totalBytes: Long,
    val bytesPerSecond: Long,
    val completed: Boolean = false,
)

data class TransferBatchResult(
    val batchId: ByteArray,
    val filesTransferred: Int,
    val totalBytes: Long,
    val durationMs: Long,
    val averageBytesPerSec: Long,
) {
    override fun equals(other: Any?): Boolean =
        other is TransferBatchResult &&
            filesTransferred == other.filesTransferred &&
            totalBytes == other.totalBytes &&
            durationMs == other.durationMs &&
            batchId.contentEquals(other.batchId)

    override fun hashCode(): Int = batchId.contentHashCode()
}

class TransferEngine(
    private val bufferPool: BufferPool = BufferPool(),
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val progressMinIntervalMs: Long = 200L, // Max 5 UI updates/second
    private val random: SecureRandom = SecureRandom(),
) {
    suspend fun sendBatch(
        input: InputStream,
        output: OutputStream,
        sources: List<SendSourceItem>,
        onProgress: (TransferProgress) -> Unit = {},
    ): TransferBatchResult = withContext(ioDispatcher) {
        require(sources.isNotEmpty()) { "Cannot send empty batch" }
        val batchId = ByteArray(16).also(random::nextBytes)
        val offerItems = sources.map { it.offerItem }
        val totalBytes = offerItems.sumOf { it.sizeBytes }
        val offer = ProtocolMessage.Offer(batchId = batchId, totalBytes = totalBytes, items = offerItems)

        FrameCodec.writeMessage(output, offer)

        val responseFrame = FrameCodec.readRawFrame(input)
        if (responseFrame.type == FrameType.ERROR) {
            val err = FrameCodec.decodeMessage(responseFrame) as ProtocolMessage.Error
            throw ProtocolException(ProtocolErrorCode.PROTOCOL_VIOLATION, "Receiver rejected offer: ${err.message}")
        }
        val accept = FrameCodec.decodeMessage(responseFrame) as? ProtocolMessage.Accept
            ?: throw ProtocolException(ProtocolErrorCode.PROTOCOL_VIOLATION, "Expected ACCEPT frame")
        if (!accept.accepted) {
            throw ProtocolException(ProtocolErrorCode.PROTOCOL_VIOLATION, "Receiver declined transfer")
        }

        val acceptedById = accept.items.associateBy { it.itemId }
        val selectedSources = sources.filter { it.offerItem.itemId in acceptedById }
        val selectedTotalBytes = selectedSources.sumOf { it.offerItem.sizeBytes }
        val startNs = System.nanoTime()
        var lastUiEmitNs = 0L
        var totalWireBytesSent = 0L
        var totalProgressBytes = 0L

        val ackResults = ConcurrentHashMap<Long, ProtocolMessage.Ack>()
        val remoteAbortError = AtomicReference<Throwable?>(null)

        coroutineScope {
            val readerDeferred = async {
                readSenderControlResponses(
                    input = input,
                    expectedAcks = selectedSources.count { it.offerItem.kind != OfferItemKind.DIRECTORY },
                    ackResults = ackResults,
                    onAbort = { err -> remoteAbortError.compareAndSet(null, err) },
                )
            }

            try {
                val headerScratch = ByteArray(ProtocolConstants.FRAME_HEADER_BYTES + 12)
                val sha = MessageDigest.getInstance("SHA-256")
                val prefixSha = MessageDigest.getInstance("SHA-256")
                val fileCount = selectedSources.size

                for ((index, source) in selectedSources.withIndex()) {
                    remoteAbortError.get()?.let { throw it }
                    val item = source.offerItem
                    if (item.kind == OfferItemKind.DIRECTORY) {
                        continue
                    }

                    val acc = acceptedById[item.itemId]!!
                    sha.reset()
                    var fileOffset = 0L

                    bufferPool.withBuffer { buffer ->
                        var fileStream = source.openInputStream()
                        try {
                            if (acc.resumeOffset in 1L..item.sizeBytes && acc.partialSha256.size == 32) {
                                prefixSha.reset()
                                var skipped = 0L
                                var prefixOk = true
                                while (skipped < acc.resumeOffset) {
                                    val want = minOf(buffer.size.toLong(), acc.resumeOffset - skipped).toInt()
                                    val n = fileStream.read(buffer, 0, want)
                                    if (n < 0) {
                                        prefixOk = false
                                        break
                                    }
                                    if (n > 0) {
                                        prefixSha.update(buffer, 0, n)
                                        sha.update(buffer, 0, n)
                                        skipped += n
                                    }
                                }
                                if (prefixOk && SecurityPrimitives.constantTimeEquals(prefixSha.digest(), acc.partialSha256)) {
                                    fileOffset = acc.resumeOffset
                                    totalProgressBytes += acc.resumeOffset
                                } else {
                                    runCatching { fileStream.close() }
                                    fileStream = source.openInputStream()
                                    sha.reset()
                                    fileOffset = 0L
                                }
                            }

                            while (true) {
                                remoteAbortError.get()?.let { throw it }
                                val read = fileStream.read(buffer, 0, buffer.size)
                                if (read < 0) break
                                if (read > 0) {
                                    sha.update(buffer, 0, read)
                                    FrameCodec.writeDataChunk(
                                        output = output,
                                        itemId = item.itemId,
                                        offset = fileOffset,
                                        dataBuffer = buffer,
                                        dataLength = read,
                                        headerScratch = headerScratch,
                                    )
                                    fileOffset += read
                                    totalWireBytesSent += read
                                    totalProgressBytes += read

                                    val nowNs = System.nanoTime()
                                    if (nowNs - lastUiEmitNs >= progressMinIntervalMs * 1_000_000L) {
                                        lastUiEmitNs = nowNs
                                        onProgress(
                                            buildProgress(
                                                direction = TransferDirection.SENDING,
                                                item = item,
                                                index = index,
                                                totalFiles = fileCount,
                                                fileBytes = fileOffset,
                                                totalProgressBytes = totalProgressBytes,
                                                wireBytes = totalWireBytesSent,
                                                totalBytes = selectedTotalBytes,
                                                startNs = startNs,
                                                nowNs = nowNs,
                                            ),
                                        )
                                    }
                                }
                            }
                        } finally {
                            runCatching { fileStream.close() }
                        }
                    }

                    // Stream next file immediately without waiting for per-file ACK round-trip.
                    val fileDigest = sha.digest()
                    FrameCodec.writeMessage(
                        output,
                        ProtocolMessage.FileEnd(
                            itemId = item.itemId,
                            totalBytesSent = fileOffset,
                            sha256 = fileDigest,
                        ),
                        flush = index == fileCount - 1,
                    )
                }
                output.flush()
                readerDeferred.await()
            } catch (t: Throwable) {
                readerDeferred.cancel()
                if (t is CancellationException) {
                    runCatching {
                        FrameCodec.writeMessage(
                            output,
                            ProtocolMessage.Cancel(batchId = batchId, reason = PauseCancelReason.USER),
                        )
                    }
                }
                throw t
            }
        }

        val failedAck = ackResults.values.firstOrNull { it.status != AckStatus.OK }
        if (failedAck != null) {
            val code = when (failedAck.status) {
                AckStatus.HASH_MISMATCH -> ProtocolErrorCode.HASH_MISMATCH
                AckStatus.DISK_FULL -> ProtocolErrorCode.DISK_FULL
                else -> ProtocolErrorCode.PROTOCOL_VIOLATION
            }
            throw ProtocolException(code, "Receiver reported ${failedAck.status} for item ${failedAck.itemId}")
        }

        val elapsedMs = maxOf(1L, (System.nanoTime() - startNs) / 1_000_000L)
        val avgBps = (totalWireBytesSent * 1000L) / elapsedMs
        val lastItem = selectedSources.lastOrNull()?.offerItem
        if (lastItem != null) {
            onProgress(
                TransferProgress(
                    direction = TransferDirection.SENDING,
                    currentFileName = lastItem.relativePath,
                    currentFileIndex = selectedSources.size,
                    totalFiles = selectedSources.size,
                    currentFileBytes = lastItem.sizeBytes,
                    currentFileTotalBytes = lastItem.sizeBytes,
                    totalBytesTransferred = totalProgressBytes.coerceAtMost(selectedTotalBytes),
                    totalBytes = selectedTotalBytes,
                    bytesPerSecond = avgBps,
                    completed = true,
                ),
            )
        }
        val transferredCount = selectedSources.count { it.offerItem.kind != OfferItemKind.DIRECTORY }
        TransferBatchResult(
            batchId = batchId,
            filesTransferred = transferredCount,
            totalBytes = totalWireBytesSent,
            durationMs = elapsedMs,
            averageBytesPerSec = avgBps,
        )
    }

    suspend fun receiveBatch(
        input: InputStream,
        output: OutputStream,
        sink: ReceiveSink,
        confirmOffer: suspend (ProtocolMessage.Offer) -> Boolean,
        peerFingerprintHex: String = "",
        onProgress: (TransferProgress) -> Unit = {},
    ): TransferBatchResult = withContext(ioDispatcher) {
        val offerFrame = FrameCodec.readRawFrame(input)
        val offer = FrameCodec.decodeMessage(offerFrame) as? ProtocolMessage.Offer
            ?: throw ProtocolException(ProtocolErrorCode.PROTOCOL_VIOLATION, "Expected OFFER frame")

        val resumePrepById = HashMap<Long, ResumePreparation>()
        if (peerFingerprintHex.isNotEmpty()) {
            for (item in offer.items) {
                if (item.kind == OfferItemKind.FILE) {
                    sink.prepareResume(peerFingerprintHex, item)?.let { prep ->
                        if (prep.resumeOffset in 1L..item.sizeBytes && prep.partialSha256.size == 32) {
                            resumePrepById[item.itemId] = prep
                        }
                    }
                }
            }
        }

        val neededRemainingBytes = offer.items.sumOf { item ->
            val alreadyPersisted = resumePrepById[item.itemId]?.resumeOffset ?: 0L
            (item.sizeBytes - alreadyPersisted).coerceAtLeast(0L)
        }
        val available = sink.availableFreeBytes()
        if (available < neededRemainingBytes) {
            runCatching {
                FrameCodec.writeMessage(
                    output,
                    ProtocolMessage.Error(
                        code = ProtocolErrorCode.DISK_FULL.code,
                        fatal = true,
                        message = "Insufficient storage: need $neededRemainingBytes, free $available",
                    ),
                )
            }
            throw ProtocolException(ProtocolErrorCode.DISK_FULL, "Insufficient storage space")
        }

        val accepted = confirmOffer(offer)
        if (!accepted) {
            FrameCodec.writeMessage(
                output,
                ProtocolMessage.Accept(batchId = offer.batchId, accepted = false, items = emptyList()),
            )
            throw ProtocolException(ProtocolErrorCode.PROTOCOL_VIOLATION, "User declined incoming offer")
        }

        val acceptedItems = offer.items.map { item ->
            val prep = resumePrepById[item.itemId]
            if (item.kind == OfferItemKind.DIRECTORY) {
                runCatching { sink.createDirectory(item) }
            }
            AcceptedItem(
                itemId = item.itemId,
                resumeOffset = prep?.resumeOffset ?: 0L,
                partialSha256 = prep?.partialSha256 ?: ByteArray(0),
            )
        }
        FrameCodec.writeMessage(
            output,
            ProtocolMessage.Accept(batchId = offer.batchId, accepted = true, items = acceptedItems),
        )

        val itemMap = offer.items.associateBy { it.itemId }
        val fileItems = offer.items.filter { it.kind != OfferItemKind.DIRECTORY }
        val expectedFiles = fileItems.size
        var receivedFiles = 0
        var totalWireBytesReceived = 0L
        var totalProgressBytes = 0L
        val startNs = System.nanoTime()
        var lastUiEmitNs = 0L

        val scratchHeader = ByteArray(ProtocolConstants.FRAME_HEADER_BYTES)
        val dataSubHeader = ByteArray(12)
        val sha = MessageDigest.getInstance("SHA-256")

        var activeItemId = -1L
        var activeWriter: ReceiveWriter? = null
        var activeFileBytes = 0L
        var activeItemIndex = 0

        try {
            bufferPool.withBuffer { poolBuffer ->
                while (receivedFiles < expectedFiles) {
                    val header = FrameCodec.readNextFrameHeader(input, scratchHeader)
                    when (header.type) {
                        FrameType.DATA -> {
                            if (header.payloadLength < 12) {
                                throw ProtocolException(ProtocolErrorCode.PROTOCOL_VIOLATION, "Truncated DATA header")
                            }
                            input.readExactInto(dataSubHeader, 0, 12)
                            val itemId = readU32Be(dataSubHeader, 0)
                            val offset = readI64Be(dataSubHeader, 4)
                            val dataLen = header.payloadLength - 12

                            val item = itemMap[itemId] ?: throw ProtocolException(
                                ProtocolErrorCode.PROTOCOL_VIOLATION,
                                "DATA for unknown item $itemId",
                            )
                            if (activeItemId != itemId) {
                                activeWriter?.suspendForResume(activeFileBytes)
                                activeWriter?.close()
                                activeItemId = itemId
                                activeItemIndex = fileItems.indexOfFirst { it.itemId == itemId }.coerceAtLeast(0)
                                val plannedOffset = resumePrepById[itemId]?.resumeOffset ?: 0L
                                sha.reset()
                                if (plannedOffset > 0L && offset == plannedOffset) {
                                    activeWriter = sink.openWriterForResume(item, plannedOffset, resetToZero = false)
                                    val seeded = sink.hashPartialPrefix(item, plannedOffset, sha)
                                    if (!seeded) {
                                        throw ProtocolException(
                                            ProtocolErrorCode.PROTOCOL_VIOLATION,
                                            "Failed to hash resumed partial file for ${item.relativePath}",
                                        )
                                    }
                                    activeFileBytes = plannedOffset
                                    totalProgressBytes += plannedOffset
                                } else if (plannedOffset > 0L && offset == 0L) {
                                    activeWriter = sink.openWriterForResume(item, 0L, resetToZero = true)
                                    activeFileBytes = 0L
                                } else {
                                    activeWriter = sink.openWriter(item)
                                    activeFileBytes = 0L
                                }
                            }
                            if (offset != activeFileBytes) {
                                throw ProtocolException(
                                    ProtocolErrorCode.PROTOCOL_VIOLATION,
                                    "Unexpected offset $offset (expected $activeFileBytes)",
                                )
                            }

                            var remaining = dataLen
                            while (remaining > 0) {
                                val toRead = minOf(remaining, poolBuffer.size)
                                input.readExactInto(poolBuffer, 0, toRead)
                                sha.update(poolBuffer, 0, toRead)
                                activeWriter?.write(poolBuffer, 0, toRead)
                                remaining -= toRead
                                activeFileBytes += toRead
                                totalWireBytesReceived += toRead
                                totalProgressBytes += toRead
                            }

                            val nowNs = System.nanoTime()
                            if (nowNs - lastUiEmitNs >= progressMinIntervalMs * 1_000_000L) {
                                lastUiEmitNs = nowNs
                                onProgress(
                                    buildProgress(
                                        direction = TransferDirection.RECEIVING,
                                        item = item,
                                        index = activeItemIndex,
                                        totalFiles = expectedFiles,
                                        fileBytes = activeFileBytes,
                                        totalProgressBytes = totalProgressBytes,
                                        wireBytes = totalWireBytesReceived,
                                        totalBytes = offer.totalBytes,
                                        startNs = startNs,
                                        nowNs = nowNs,
                                    ),
                                )
                            }
                        }

                        FrameType.FILE_END -> {
                            val payload = input.readExact(header.payloadLength)
                            val fileEnd = FrameCodec.decodeMessage(
                                RawFrame(FrameType.FILE_END, header.flags, header.streamId, payload),
                            ) as ProtocolMessage.FileEnd

                            val item = itemMap[fileEnd.itemId] ?: throw ProtocolException(
                                ProtocolErrorCode.PROTOCOL_VIOLATION,
                                "FILE_END for unknown item ${fileEnd.itemId}",
                            )
                            if (activeItemId != fileEnd.itemId) {
                                val plannedOffset = resumePrepById[fileEnd.itemId]?.resumeOffset ?: 0L
                                if (fileEnd.totalBytesSent == 0L) {
                                    activeWriter?.suspendForResume(activeFileBytes)
                                    activeWriter?.close()
                                    activeItemId = fileEnd.itemId
                                    activeWriter = sink.openWriter(item)
                                    activeFileBytes = 0L
                                    sha.reset()
                                } else if (plannedOffset == fileEnd.totalBytesSent) {
                                    activeWriter?.suspendForResume(activeFileBytes)
                                    activeWriter?.close()
                                    activeItemId = fileEnd.itemId
                                    activeWriter = sink.openWriterForResume(item, plannedOffset, resetToZero = false)
                                    sha.reset()
                                    check(sink.hashPartialPrefix(item, plannedOffset, sha)) {
                                        "Failed to verify partial prefix for completed resume"
                                    }
                                    activeFileBytes = plannedOffset
                                    totalProgressBytes += plannedOffset
                                }
                            }

                            val computedSha = sha.digest()
                            val sizeOk = activeFileBytes == fileEnd.totalBytesSent && activeFileBytes == item.sizeBytes
                            val hashOk = SecurityPrimitives.constantTimeEquals(computedSha, fileEnd.sha256)

                            if (sizeOk && hashOk) {
                                activeWriter?.commit()
                                activeWriter?.close()
                                activeWriter = null
                                activeItemId = -1L
                                receivedFiles++
                                FrameCodec.writeMessage(
                                    output,
                                    ProtocolMessage.Ack(
                                        itemId = fileEnd.itemId,
                                        status = AckStatus.OK,
                                        persistedBytes = activeFileBytes,
                                    ),
                                    flush = receivedFiles == expectedFiles,
                                )
                            } else {
                                activeWriter?.abort()
                                activeWriter?.close()
                                activeWriter = null
                                activeItemId = -1L
                                FrameCodec.writeMessage(
                                    output,
                                    ProtocolMessage.Ack(
                                        itemId = fileEnd.itemId,
                                        status = AckStatus.HASH_MISMATCH,
                                        persistedBytes = 0L,
                                    ),
                                )
                                throw ProtocolException(
                                    ProtocolErrorCode.HASH_MISMATCH,
                                    "Hash/size mismatch on ${item.relativePath}",
                                )
                            }
                        }

                        FrameType.CANCEL -> {
                            val payload = input.readExact(header.payloadLength)
                            FrameCodec.decodeMessage(RawFrame(FrameType.CANCEL, header.flags, header.streamId, payload))
                            throw CancellationException("Peer cancelled transfer")
                        }

                        FrameType.PING -> {
                            val payload = input.readExact(header.payloadLength)
                            val ping = FrameCodec.decodeMessage(
                                RawFrame(FrameType.PING, header.flags, header.streamId, payload),
                            ) as ProtocolMessage.Ping
                            FrameCodec.writeMessage(output, ProtocolMessage.Pong(ping.seq, ping.timestampMs))
                        }

                        else -> {
                            val payload = input.readExact(header.payloadLength)
                            throw ProtocolException(
                                ProtocolErrorCode.PROTOCOL_VIOLATION,
                                "Unexpected frame ${header.type} during receive (${payload.size}B)",
                            )
                        }
                    }
                }
            }
            output.flush()
        } catch (t: Throwable) {
            if (activeFileBytes > 0L) {
                runCatching { activeWriter?.suspendForResume(activeFileBytes) }
            } else {
                runCatching { activeWriter?.abort() }
            }
            runCatching { activeWriter?.close() }
            throw t
        }

        val elapsedMs = maxOf(1L, (System.nanoTime() - startNs) / 1_000_000L)
        val avgBps = (totalWireBytesReceived * 1000L) / elapsedMs
        val lastItem = fileItems.lastOrNull()
        if (lastItem != null) {
            onProgress(
                TransferProgress(
                    direction = TransferDirection.RECEIVING,
                    currentFileName = lastItem.relativePath,
                    currentFileIndex = expectedFiles,
                    totalFiles = expectedFiles,
                    currentFileBytes = lastItem.sizeBytes,
                    currentFileTotalBytes = lastItem.sizeBytes,
                    totalBytesTransferred = totalProgressBytes.coerceAtMost(offer.totalBytes),
                    totalBytes = offer.totalBytes,
                    bytesPerSecond = avgBps,
                    completed = true,
                ),
            )
        }
        TransferBatchResult(
            batchId = offer.batchId,
            filesTransferred = receivedFiles,
            totalBytes = totalWireBytesReceived,
            durationMs = elapsedMs,
            averageBytesPerSec = avgBps,
        )
    }

    private fun readSenderControlResponses(
        input: InputStream,
        expectedAcks: Int,
        ackResults: ConcurrentHashMap<Long, ProtocolMessage.Ack>,
        onAbort: (Throwable) -> Unit,
    ) {
        var receivedAcks = 0
        try {
            while (receivedAcks < expectedAcks) {
                val frame = FrameCodec.readRawFrame(input)
                when (val msg = FrameCodec.decodeMessage(frame)) {
                    is ProtocolMessage.Ack -> {
                        ackResults[msg.itemId] = msg
                        receivedAcks++
                        if (msg.status != AckStatus.OK) {
                            onAbort(
                                ProtocolException(
                                    ProtocolErrorCode.HASH_MISMATCH,
                                    "Receiver NACK ${msg.status} on item ${msg.itemId}",
                                ),
                            )
                            return
                        }
                    }
                    is ProtocolMessage.Cancel -> {
                        onAbort(CancellationException("Receiver cancelled transfer"))
                        return
                    }
                    is ProtocolMessage.Error -> {
                        onAbort(ProtocolException(ProtocolErrorCode.PROTOCOL_VIOLATION, msg.message))
                        return
                    }
                    is ProtocolMessage.Pong -> Unit
                    else -> Unit
                }
            }
        } catch (eof: EOFException) {
            if (receivedAcks < expectedAcks) {
                onAbort(eof)
            }
        } catch (t: Throwable) {
            onAbort(t)
        }
    }

    private fun buildProgress(
        direction: TransferDirection,
        item: OfferItem,
        index: Int,
        totalFiles: Int,
        fileBytes: Long,
        totalProgressBytes: Long,
        wireBytes: Long,
        totalBytes: Long,
        startNs: Long,
        nowNs: Long,
    ): TransferProgress {
        val elapsedNs = maxOf(1L, nowNs - startNs)
        val bps = (wireBytes * 1_000_000_000L) / elapsedNs
        return TransferProgress(
            direction = direction,
            currentFileName = item.relativePath,
            currentFileIndex = index + 1,
            totalFiles = totalFiles,
            currentFileBytes = fileBytes,
            currentFileTotalBytes = item.sizeBytes,
            totalBytesTransferred = totalProgressBytes.coerceAtMost(totalBytes),
            totalBytes = totalBytes,
            bytesPerSecond = bps,
            completed = false,
        )
    }

    private fun readU32Be(b: ByteArray, o: Int): Long =
        ((b[o].toLong() and 0xFFL) shl 24) or
            ((b[o + 1].toLong() and 0xFFL) shl 16) or
            ((b[o + 2].toLong() and 0xFFL) shl 8) or
            (b[o + 3].toLong() and 0xFFL)

    private fun readI64Be(b: ByteArray, o: Int): Long {
        var r = 0L
        for (i in 0..7) {
            r = (r shl 8) or (b[o + i].toLong() and 0xFFL)
        }
        return r
    }
}
