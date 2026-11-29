package dev.offlineshare.transport

import dev.offlineshare.protocol.BootstrapCandidateType
import dev.offlineshare.protocol.OfferItem
import dev.offlineshare.protocol.OfferItemKind
import dev.offlineshare.protocol.OneTimeTokenStore
import dev.offlineshare.protocol.ProtocolHandshake
import dev.offlineshare.protocol.ReceiveSink
import dev.offlineshare.protocol.ReceiveWriter
import dev.offlineshare.protocol.SecurityPrimitives
import dev.offlineshare.protocol.SendSourceItem
import dev.offlineshare.protocol.TransferEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.math.BigInteger
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.util.Date
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLSocket

class TlsChannelLoopbackTest {
    private data class LoadedId(
        val kmf: KeyManagerFactory,
        val fp: ByteArray,
    )

    @Test
    fun `generated self-signed X509 v3 cert validates and runs TLS end to end`() = runBlocking {
        val kpg = KeyPairGenerator.getInstance("EC").apply {
            initialize(ECGenParameterSpec("secp256r1"), SecureRandom())
        }
        val kp = kpg.generateKeyPair()
        val now = System.currentTimeMillis()
        val cert = X509SelfSignedGenerator.generate(
            keyPair = kp,
            commonName = "ZettaShareTest",
            serialNumber = BigInteger.valueOf(42L),
            notBefore = Date(now - 60_000L),
            notAfter = Date(now + 3600_000L),
        )
        cert.checkValidity()
        cert.verify(kp.public)
        val fp = SecurityPrimitives.sha256(cert.encoded)
        val ks = KeyStore.getInstance("PKCS12").apply {
            load(null, null)
            setKeyEntry("id", kp.private, "p".toCharArray(), arrayOf(cert))
        }
        val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply {
            init(ks, "p".toCharArray())
        }
        val server = TlsChannelFactory.createServerSocket(keyManagers = kmf.keyManagers, port = 0)
        server.use { srv ->
            val rxJob = async(Dispatchers.IO) {
                val s = srv.accept() as SSLSocket
                TlsChannelFactory.wrapAcceptedClientSocket(srv, s, BootstrapCandidateType.LAN_IPV4_TCP, fp).use { ch ->
                    assertEquals(77, ch.input.read())
                    ch.output.write(88)
                    ch.output.flush()
                }
            }
            val txJob = async(Dispatchers.IO) {
                TlsChannelFactory.connect(
                    keyManagers = kmf.keyManagers,
                    localCertFingerprintSha256 = fp,
                    transportType = BootstrapCandidateType.LAN_IPV4_TCP,
                    host = "127.0.0.1",
                    port = srv.localPort,
                    timeoutMs = 2_000,
                    trustPolicy = TlsTrustPolicy.PinnedSha256(fp),
                ).use { ch ->
                    ch.output.write(77)
                    ch.output.flush()
                    assertEquals(88, ch.input.read())
                }
            }
            txJob.await()
            rxJob.await()
        }
    }

    private fun loadTestId(resourceName: String): LoadedId {
        val ks = KeyStore.getInstance("PKCS12")
        val stream = checkNotNull(javaClass.classLoader?.getResourceAsStream(resourceName)) {
            "Missing test resource $resourceName"
        }
        stream.use { ks.load(it, "testpass".toCharArray()) }
        val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply {
            init(ks, "testpass".toCharArray())
        }
        val cert = ks.getCertificate("id") as X509Certificate
        return LoadedId(kmf, SecurityPrimitives.sha256(cert.encoded))
    }

    @Test
    fun `pinned TLS accepts matching cert and transfers payload end to end`() = runBlocking {
        val hostId = loadTestId("test-a.p12")
        val clientId = loadTestId("test-b.p12")
        val tokenStore = OneTimeTokenStore()
        val issued = tokenStore.issue()
        val payload = ByteArray(400_000) { (it % 251).toByte() }
        val receivedBytes = ByteArrayOutputStream()

        val capturedPeerFp = AtomicReference<ByteArray?>(null)
        val server = TlsChannelFactory.createServerSocket(
            keyManagers = hostId.kmf.keyManagers,
            port = 0,
            requireOrCaptureClientCert = true,
            capturedPeerFp = capturedPeerFp,
        )
        server.use { srv ->
            val engine = TransferEngine()
            val rxJob = async(Dispatchers.IO) {
                val accepted = srv.accept() as SSLSocket
                TlsChannelFactory.wrapAcceptedClientSocket(
                    rawServerSocket = srv,
                    accepted = accepted,
                    transportType = BootstrapCandidateType.LAN_IPV4_TCP,
                    localCertFingerprintSha256 = hostId.fp,
                    capturedPeerFp = capturedPeerFp,
                ).use { channel ->
                    ProtocolHandshake.hostWithToken(channel.input, channel.output, "Host", tokenStore)
                    engine.receiveBatch(
                        input = channel.input,
                        output = channel.output,
                        sink = object : ReceiveSink {
                            override fun availableFreeBytes(): Long = 10_000_000L
                            override fun openWriter(item: OfferItem) = object : ReceiveWriter {
                                override fun write(buffer: ByteArray, offset: Int, length: Int) {
                                    receivedBytes.write(buffer, offset, length)
                                }
                                override fun commit() = Unit
                                override fun abort() = receivedBytes.reset()
                                override fun close() = Unit
                            }
                        },
                        confirmOffer = { true },
                    )
                }
            }

            val txJob = async(Dispatchers.IO) {
                TlsChannelFactory.connect(
                    keyManagers = clientId.kmf.keyManagers,
                    localCertFingerprintSha256 = clientId.fp,
                    transportType = BootstrapCandidateType.LAN_IPV4_TCP,
                    host = "127.0.0.1",
                    port = srv.localPort,
                    timeoutMs = 2_000,
                    trustPolicy = TlsTrustPolicy.PinnedSha256(hostId.fp),
                ).use { clientChannel ->
                    ProtocolHandshake.clientWithToken(clientChannel.input, clientChannel.output, "Client", issued.token)
                    val source = object : SendSourceItem {
                        override val offerItem = OfferItem(
                            itemId = 0L,
                            kind = OfferItemKind.FILE,
                            relativePath = "sample.bin",
                            sizeBytes = payload.size.toLong(),
                            mtimeUtcMs = 0L,
                            mimeType = "application/octet-stream",
                        )

                        override fun openInputStream(): InputStream = ByteArrayInputStream(payload)
                    }
                    val res = engine.sendBatch(clientChannel.input, clientChannel.output, listOf(source))
                    assertEquals(payload.size.toLong(), res.totalBytes)
                }
            }
            txJob.await()
            rxJob.await()
            assertArrayEquals(payload, receivedBytes.toByteArray())
        }
    }

    @Test
    fun `pinned TLS rejects mismatched certificate fingerprint`() {
        val hostId = loadTestId("test-a.p12")
        val clientId = loadTestId("test-b.p12")
        val server = TlsChannelFactory.createServerSocket(
            keyManagers = hostId.kmf.keyManagers,
            port = 0,
        )
        server.use { srv ->
            val acceptThread = Thread {
                runCatching {
                    val s = srv.accept() as SSLSocket
                    s.startHandshake()
                }
            }.apply { start() }

            val wrongFp = ByteArray(32) { 0x11 }
            try {
                TlsChannelFactory.connect(
                    keyManagers = clientId.kmf.keyManagers,
                    localCertFingerprintSha256 = clientId.fp,
                    transportType = BootstrapCandidateType.LAN_IPV4_TCP,
                    host = "127.0.0.1",
                    port = srv.localPort,
                    timeoutMs = 2_000,
                    trustPolicy = TlsTrustPolicy.PinnedSha256(wrongFp),
                ).close()
                fail("Expected SSLHandshakeException for mismatched pinned fingerprint")
            } catch (_: SSLHandshakeException) {
                // Expected rejection
            } finally {
                acceptThread.join(1_000)
            }
        }
    }
}
