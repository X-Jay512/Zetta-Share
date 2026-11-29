package com.xjay512.zettashare.benchmark

import android.content.Context
import android.util.Log
import dev.offlineshare.protocol.BufferPool
import dev.offlineshare.protocol.OfferItem
import dev.offlineshare.protocol.OfferItemKind
import dev.offlineshare.protocol.OneTimeTokenStore
import dev.offlineshare.protocol.ProtocolHandshake
import dev.offlineshare.protocol.ReceiveSink
import dev.offlineshare.protocol.ReceiveWriter
import dev.offlineshare.protocol.SendSourceItem
import dev.offlineshare.protocol.TransferEngine
import dev.offlineshare.transport.IdentityManager
import dev.offlineshare.transport.TlsChannelFactory
import dev.offlineshare.transport.TlsTrustPolicy
import dev.offlineshare.protocol.BootstrapCandidateType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.withContext
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.SSLSocket

data class BenchmarkReport(
    val sampleSizeMb: Int,
    val diskWriteMbPerSec: Double,
    val diskReadMbPerSec: Double,
    val rawSocketMbPerSec: Double,
    val fullPipelineMbPerSec: Double,
    val pipelineToRawPercent: Double,
)

/**
 * Isolated micro-benchmarks for disk I/O, raw loopback socket throughput, and full
 * TLS + OSP/1.0 framing + single-pass SHA-256 pipeline throughput.
 */
object BenchmarkRunner {
    private const val SAMPLE_BYTES: Int = 16 * 1024 * 1024 // 16 MiB
    private const val CHUNK_BYTES: Int = 256 * 1024

    suspend fun runAll(context: Context): BenchmarkReport = withContext(Dispatchers.IO) {
        val tempFile = File(context.cacheDir, "zetta_bench_${System.nanoTime()}.bin")
        val chunk = ByteArray(CHUNK_BYTES) { (it and 0xFF).toByte() }
        try {
            // 1. Sequential disk write
            val writeStart = System.nanoTime()
            FileOutputStream(tempFile).use { fos ->
                var rem = SAMPLE_BYTES
                while (rem > 0) {
                    val n = minOf(rem, chunk.size)
                    fos.write(chunk, 0, n)
                    rem -= n
                }
                fos.fd.sync()
            }
            val writeSec = (System.nanoTime() - writeStart) / 1_000_000_000.0

            // 2. Sequential disk read
            val readBuf = ByteArray(CHUNK_BYTES)
            val readStart = System.nanoTime()
            FileInputStream(tempFile).use { fis ->
                while (fis.read(readBuf) >= 0) {
                    // consume
                }
            }
            val readSec = (System.nanoTime() - readStart) / 1_000_000_000.0

            // 3. Raw TCP socket loopback throughput
            val rawSec = measureRawSocketLoopback(chunk)

            // 4. Full TLS + OSP/1.0 + SHA-256 pipeline throughput
            val pipeSec = measureFullPipelineLoopback(context)

            val mb = SAMPLE_BYTES / (1024.0 * 1024.0)
            val rawMbps = mb / rawSec.coerceAtLeast(0.001)
            val pipeMbps = mb / pipeSec.coerceAtLeast(0.001)

            BenchmarkReport(
                sampleSizeMb = 16,
                diskWriteMbPerSec = mb / writeSec.coerceAtLeast(0.001),
                diskReadMbPerSec = mb / readSec.coerceAtLeast(0.001),
                rawSocketMbPerSec = rawMbps,
                fullPipelineMbPerSec = pipeMbps,
                pipelineToRawPercent = (pipeMbps / rawMbps) * 100.0,
            )
        } finally {
            tempFile.delete()
        }
    }

    private suspend fun measureRawSocketLoopback(chunk: ByteArray): Double = withContext(Dispatchers.IO) {
        ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { server ->
            val rx = async {
                server.accept().use { s ->
                    val buf = ByteArray(CHUNK_BYTES)
                    val ins = s.getInputStream()
                    while (ins.read(buf) >= 0) {
                        // drain
                    }
                }
            }
            val start = System.nanoTime()
            Socket(InetAddress.getLoopbackAddress(), server.localPort).use { client ->
                val out = client.getOutputStream()
                var rem = SAMPLE_BYTES
                while (rem > 0) {
                    val n = minOf(rem, chunk.size)
                    out.write(chunk, 0, n)
                    rem -= n
                }
                out.flush()
            }
            rx.await()
            (System.nanoTime() - start) / 1_000_000_000.0
        }
    }

    private suspend fun measureFullPipelineLoopback(context: Context): Double = withContext(Dispatchers.IO) {
        val identity = IdentityManager.getOrCreateIdentity(context)
        val tokenStore = OneTimeTokenStore()
        val issued = tokenStore.issue()
        val pool = BufferPool(CHUNK_BYTES, 4)
        val engine = TransferEngine(bufferPool = pool)
        val payload = ByteArray(SAMPLE_BYTES) { (it * 31).toByte() }
        val capturedFp = AtomicReference<ByteArray?>(null)

        val server = TlsChannelFactory.createServerSocket(
            keyManagers = identity.keyManagerFactory.keyManagers,
            port = 0,
            requireOrCaptureClientCert = false,
            capturedPeerFp = capturedFp,
        )
        server.use { srv ->
            val rxJob = async {
                try {
                    val accepted = srv.accept() as SSLSocket
                    TlsChannelFactory.wrapAcceptedClientSocket(
                        rawServerSocket = srv,
                        accepted = accepted,
                        transportType = BootstrapCandidateType.LAN_IPV4_TCP,
                        localCertFingerprintSha256 = identity.fingerprintSha256,
                        capturedPeerFp = capturedFp,
                    ).use { ch ->
                        ProtocolHandshake.hostWithToken(ch.input, ch.output, "BenchRx", tokenStore)
                        engine.receiveBatch(
                            input = ch.input,
                            output = ch.output,
                            sink = object : ReceiveSink {
                                override fun availableFreeBytes(): Long = Long.MAX_VALUE
                                override fun openWriter(item: OfferItem) = object : ReceiveWriter {
                                    override fun write(buffer: ByteArray, offset: Int, length: Int) = Unit
                                    override fun commit() = Unit
                                    override fun abort() = Unit
                                    override fun close() = Unit
                                }
                            },
                            confirmOffer = { true },
                        )
                    }
                } catch (t: Throwable) {
                    Log.e("ZettaBench", "rxJob failed", t)
                    throw t
                }
            }

            val start = System.nanoTime()
            try {
                TlsChannelFactory.connect(
                    keyManagers = identity.keyManagerFactory.keyManagers,
                    localCertFingerprintSha256 = identity.fingerprintSha256,
                    transportType = BootstrapCandidateType.LAN_IPV4_TCP,
                    host = "127.0.0.1",
                    port = srv.localPort,
                    timeoutMs = 3_000,
                    trustPolicy = TlsTrustPolicy.PinnedSha256(identity.fingerprintSha256),
                ).use { ch ->
                    ProtocolHandshake.clientWithToken(ch.input, ch.output, "BenchTx", issued.token)
                    val src = object : SendSourceItem {
                        override val offerItem = OfferItem(
                            itemId = 0L,
                            kind = OfferItemKind.FILE,
                            relativePath = "bench.bin",
                            sizeBytes = payload.size.toLong(),
                            mtimeUtcMs = 0L,
                            mimeType = "application/octet-stream",
                        )

                        override fun openInputStream(): InputStream = ByteArrayInputStream(payload)
                    }
                    engine.sendBatch(ch.input, ch.output, listOf(src))
                }
            } catch (t: Throwable) {
                Log.e("ZettaBench", "tx failed", t)
                rxJob.await()
                throw t
            }
            rxJob.await()
            (System.nanoTime() - start) / 1_000_000_000.0
        }
    }
}
