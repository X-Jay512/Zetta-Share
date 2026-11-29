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

interface ReceiveWriter : Closeable {
    fun write(buffer: ByteArray, offset: Int, length: Int)
    fun commit()
    fun abort()
}

interface ReceiveSink {
    fun availableFreeBytes(): Long
    fun openWriter(item: OfferItem): ReceiveWriter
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

        val acceptedIds = accept.items.map { it.itemId }.toSet()
        val selectedSources = sources.filter { it.offerItem.itemId in acceptedIds }
        val selectedTotalBytes = selectedSources.sumOf { it.offerItem.sizeBytes }
        val startNs = System.nanoTime()
        var lastUiEmitNs = 0L
        var totalBytesSent = 0L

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
                val fileCount = selectedSources.size

                for ((index, source) in selectedSources.withIndex()) {
                    remoteAbortError.get()?.let { throw it }
                    val item = source.offerItem
                    if (item.kind == OfferItemKind.DIRECTORY) {
                        continue
                    }

                    sha.reset()
                    var fileOffset = 0L
                    bufferPool.withBuffer { buffer ->
                        source.openInputStream().use { fileStream ->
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
                                    totalBytesSent += read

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
                                                totalTransferred = totalBytesSent,
                                                totalBytes = selectedTotalBytes,
                                                startNs = startNs,
                                                nowNs = nowNs,
                                            ),
                                        )
                                    }
                                }
                            }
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
        val avgBps = (totalBytesSent * 1000L) / elapsedMs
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
                    totalBytesTransferred = totalBytesSent,
                    totalBytes = selectedTotalBytes,
                    bytesPerSecond = avgBps,
                    completed = true,
                ),
            )
        }
        TransferBatchResult(
            batchId = batchId,
            filesTransferred = selectedSources.size,
            totalBytes = totalBytesSent,
            durationMs = elapsedMs,
            averageBytesPerSec = avgBps,
        )
    }

    suspend fun receiveBatch(
        input: InputStream,
        output: OutputStream,
        sink: ReceiveSink,
        confirmOffer: suspend (ProtocolMessage.Offer) -> Boolean,
        onProgress: (TransferProgress) -> Unit = {},
    ): TransferBatchResult = withContext(ioDispatcher) {
        val offerFrame = FrameCodec.readRawFrame(input)
        val offer = FrameCodec.decodeMessage(offerFrame) as? ProtocolMessage.Offer
            ?: throw ProtocolException(ProtocolErrorCode.PROTOCOL_VIOLATION, "Expected OFFER frame")

        val available = sink.availableFreeBytes()
        if (available < offer.totalBytes) {
            runCatching {
                FrameCodec.writeMessage(
                    output,
                    ProtocolMessage.Error(
                        code = ProtocolErrorCode.DISK_FULL.code,
                        fatal = true,
                        message = "Insufficient storage: need ${offer.totalBytes}, free $available",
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

        val acceptedItems = offer.items.map { AcceptedItem(itemId = it.itemId, resumeOffset = 0L) }
        FrameCodec.writeMessage(
            output,
            ProtocolMessage.Accept(batchId = offer.batchId, accepted = true, items = acceptedItems),
        )

        val itemMap = offer.items.associateBy { it.itemId }
        val fileItems = offer.items.filter { it.kind != OfferItemKind.DIRECTORY }
        val expectedFiles = fileItems.size
        var receivedFiles = 0
        var totalBytesReceived = 0L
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
                                activeWriter?.abort()
                                activeWriter?.close()
                                activeItemId = itemId
                                activeItemIndex = fileItems.indexOfFirst { it.itemId == itemId }.coerceAtLeast(0)
                                activeWriter = sink.openWriter(item)
                                activeFileBytes = 0L
                                sha.reset()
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
                                totalBytesReceived += toRead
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
                                        totalTransferred = totalBytesReceived,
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
                            if (activeItemId != fileEnd.itemId && fileEnd.totalBytesSent == 0L) {
                                // Handle zero-byte files cleanly without requiring prior DATA frame.
                                activeWriter?.abort()
                                activeWriter?.close()
                                activeItemId = fileEnd.itemId
                                activeWriter = sink.openWriter(item)
                                activeFileBytes = 0L
                                sha.reset()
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
            runCatching { activeWriter?.abort() }
            runCatching { activeWriter?.close() }
            throw t
        }

        val elapsedMs = maxOf(1L, (System.nanoTime() - startNs) / 1_000_000L)
        val avgBps = (totalBytesReceived * 1000L) / elapsedMs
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
                    totalBytesTransferred = totalBytesReceived,
                    totalBytes = offer.totalBytes,
                    bytesPerSecond = avgBps,
                    completed = true,
                ),
            )
        }
        TransferBatchResult(
            batchId = offer.batchId,
            filesTransferred = receivedFiles,
            totalBytes = totalBytesReceived,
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
        totalTransferred: Long,
        totalBytes: Long,
        startNs: Long,
        nowNs: Long,
    ): TransferProgress {
        val elapsedNs = maxOf(1L, nowNs - startNs)
        val bps = (totalTransferred * 1_000_000_000L) / elapsedNs
        return TransferProgress(
            direction = direction,
            currentFileName = item.relativePath,
            currentFileIndex = index + 1,
            totalFiles = totalFiles,
            currentFileBytes = fileBytes,
            currentFileTotalBytes = item.sizeBytes,
            totalBytesTransferred = totalTransferred,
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
