package dev.offlineshare.transport

import android.os.Build
import dev.offlineshare.protocol.BootstrapCandidateType
import dev.offlineshare.protocol.SecurityPrimitives
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.concurrent.atomic.AtomicReference
import javax.net.SocketFactory
import javax.net.ssl.KeyManager
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

class TlsDuplexChannel(
    override val transportType: BootstrapCandidateType,
    private val socket: SSLSocket,
    override val peerDescription: String,
    val localCertFingerprintSha256: ByteArray,
    val peerCertFingerprintSha256: ByteArray?,
    override val transportDisplayLabel: String = "TLS",
    private val onCloseHook: (() -> Unit)? = null,
) : DuplexChannel {
    override val input: InputStream = socket.inputStream.buffered(64 * 1024)
    override val output: OutputStream = socket.outputStream.buffered(64 * 1024)

    override fun close() {
        runCatching { output.flush() }
        runCatching { socket.close() }
        runCatching { onCloseHook?.invoke() }
    }

    internal fun withLifecycle(
        displayLabel: String = transportDisplayLabel,
        closeHook: (() -> Unit)? = null,
    ): TlsDuplexChannel {
        val combinedHook: (() -> Unit)? = when {
            onCloseHook == null -> closeHook
            closeHook == null -> onCloseHook
            else -> {
                {
                    runCatching { closeHook.invoke() }
                    runCatching { onCloseHook?.invoke() }
                }
            }
        }
        return TlsDuplexChannel(
            transportType = transportType,
            socket = socket,
            peerDescription = peerDescription,
            localCertFingerprintSha256 = localCertFingerprintSha256,
            peerCertFingerprintSha256 = peerCertFingerprintSha256,
            transportDisplayLabel = displayLabel,
            onCloseHook = combinedHook,
        )
    }
}

sealed interface TlsTrustPolicy {
    /** Pins exact SHA-256 of the peer's DER X.509 leaf certificate (QR / NFC bootstrap). */
    data class PinnedSha256(val expectedFingerprint: ByteArray) : TlsTrustPolicy {
        init {
            require(expectedFingerprint.size == 32) { "Expected 32-byte SHA-256 fingerprint" }
        }

        override fun equals(other: Any?): Boolean =
            other is PinnedSha256 && expectedFingerprint.contentEquals(other.expectedFingerprint)

        override fun hashCode(): Int = expectedFingerprint.contentHashCode()
    }

    /**
     * Validates self-signed leaf certificate structure/signature and records its SHA-256
     * fingerprint so commit-then-reveal SAS binds both identities cleanly.
     */
    data object SasCapture : TlsTrustPolicy
}

object TlsChannelFactory {
    private val PREFERRED_PROTOCOLS: Array<String>
        get() = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            arrayOf("TLSv1.3", "TLSv1.2")
        } else {
            arrayOf("TLSv1.2")
        }

    private val ALLOWED_AEAD_CIPHERS = setOf(
        "TLS_AES_256_GCM_SHA384",
        "TLS_AES_128_GCM_SHA256",
        "TLS_CHACHA20_POLY1305_SHA256",
        "TLS_ECDHE_ECDSA_WITH_AES_256_GCM_SHA384",
        "TLS_ECDHE_ECDSA_WITH_AES_128_GCM_SHA256",
        "TLS_ECDHE_ECDSA_WITH_CHACHA20_POLY1305_SHA256",
        "TLS_ECDHE_RSA_WITH_AES_256_GCM_SHA384",
        "TLS_ECDHE_RSA_WITH_AES_128_GCM_SHA256",
    )

    fun createServerSocket(
        keyManagers: Array<KeyManager>,
        port: Int = 0,
        requireOrCaptureClientCert: Boolean = false,
        capturedPeerFp: AtomicReference<ByteArray?>? = null,
    ): SSLServerSocket {
        val tm: Array<TrustManager>? = if (requireOrCaptureClientCert) {
            arrayOf(SasSelfSignedTrustManager { fp -> capturedPeerFp?.set(fp) })
        } else {
            null
        }
        val ctx = createSslContext(keyManagers, tm)
        val server = ctx.serverSocketFactory.createServerSocket(port) as SSLServerSocket
        configureProtocolsAndCiphers(
            supportedProtocols = server.supportedProtocols,
            supportedCiphers = server.supportedCipherSuites,
            setProtocols = { server.enabledProtocols = it },
            setCiphers = { server.enabledCipherSuites = it },
        )
        if (requireOrCaptureClientCert) {
            server.wantClientAuth = true
        }
        return server
    }

    fun wrapAcceptedClientSocket(
        rawServerSocket: SSLServerSocket,
        accepted: SSLSocket,
        transportType: BootstrapCandidateType,
        localCertFingerprintSha256: ByteArray,
        capturedPeerFp: AtomicReference<ByteArray?>? = null,
    ): TlsDuplexChannel {
        configureSocketTuning(accepted)
        accepted.startHandshake()
        val peerFp = capturedPeerFp?.get() ?: runCatching {
            accepted.session.peerCertificates.firstOrNull()?.encoded?.let(SecurityPrimitives::sha256)
        }.getOrNull()
        val remoteAddr = accepted.inetAddress?.hostAddress ?: "peer"
        return TlsDuplexChannel(
            transportType = transportType,
            socket = accepted,
            peerDescription = "$remoteAddr:${accepted.port}",
            localCertFingerprintSha256 = localCertFingerprintSha256,
            peerCertFingerprintSha256 = peerFp,
        )
    }

    fun connect(
        keyManagers: Array<KeyManager>,
        localCertFingerprintSha256: ByteArray,
        transportType: BootstrapCandidateType,
        host: String,
        port: Int,
        timeoutMs: Int,
        trustPolicy: TlsTrustPolicy,
        socketFactory: SocketFactory = SocketFactory.getDefault(),
        localBindAddress: java.net.InetAddress? = null,
    ): TlsDuplexChannel {
        val capturedFp = AtomicReference<ByteArray?>(null)
        val tm = when (trustPolicy) {
            is TlsTrustPolicy.PinnedSha256 -> PinnedCertTrustManager(trustPolicy.expectedFingerprint).also {
                capturedFp.set(trustPolicy.expectedFingerprint)
            }
            TlsTrustPolicy.SasCapture -> SasSelfSignedTrustManager { fp -> capturedFp.set(fp) }
        }
        val ctx = createSslContext(keyManagers, arrayOf(tm))
        val rawSocket = socketFactory.createSocket()
        try {
            configureRawSocket(rawSocket, timeoutMs)
            if (localBindAddress != null) {
                rawSocket.bind(InetSocketAddress(localBindAddress, 0))
            }
            rawSocket.connect(InetSocketAddress(host, port), timeoutMs)
            val sslSocket = ctx.socketFactory.createSocket(rawSocket, host, port, true) as SSLSocket
            configureProtocolsAndCiphers(
                supportedProtocols = sslSocket.supportedProtocols,
                supportedCiphers = sslSocket.supportedCipherSuites,
                setProtocols = { sslSocket.enabledProtocols = it },
                setCiphers = { sslSocket.enabledCipherSuites = it },
            )
            configureSocketTuning(sslSocket)
            sslSocket.startHandshake()
            val peerFp = capturedFp.get()
                ?: throw CertificateException("Peer certificate fingerprint missing after TLS handshake")
            return TlsDuplexChannel(
                transportType = transportType,
                socket = sslSocket,
                peerDescription = "$host:$port",
                localCertFingerprintSha256 = localCertFingerprintSha256,
                peerCertFingerprintSha256 = peerFp,
            )
        } catch (t: Throwable) {
            runCatching { rawSocket.close() }
            throw t
        }
    }

    fun createSslContext(keyManagers: Array<KeyManager>, trustManagers: Array<TrustManager>?): SSLContext {
        val algo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) "TLSv1.3" else "TLSv1.2"
        val ctx = runCatching { SSLContext.getInstance(algo) }
            .getOrElse { SSLContext.getInstance("TLSv1.2") }
        ctx.init(keyManagers, trustManagers, SecureRandom())
        return ctx
    }

    private fun configureRawSocket(socket: Socket, timeoutMs: Int) {
        socket.tcpNoDelay = true
        socket.soTimeout = timeoutMs.coerceAtLeast(5_000)
        runCatching {
            socket.sendBufferSize = 512 * 1024
            socket.receiveBufferSize = 512 * 1024
        }
    }

    private fun configureSocketTuning(socket: SSLSocket) {
        socket.tcpNoDelay = true
        // Allow ample read timeout during idle confirmation/large transfers; heartbeats/cancel guard stalls.
        socket.soTimeout = 60_000
    }

    private fun configureProtocolsAndCiphers(
        supportedProtocols: Array<String>,
        supportedCiphers: Array<String>,
        setProtocols: (Array<String>) -> Unit,
        setCiphers: (Array<String>) -> Unit,
    ) {
        val protocols = PREFERRED_PROTOCOLS.filter { it in supportedProtocols }.toTypedArray()
        if (protocols.isNotEmpty()) {
            setProtocols(protocols)
        }
        val aead = supportedCiphers.filter { it in ALLOWED_AEAD_CIPHERS }.toTypedArray()
        if (aead.isNotEmpty()) {
            setCiphers(aead)
        }
    }
}

internal class PinnedCertTrustManager(
    private val expectedSha256: ByteArray,
) : X509TrustManager {
    override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {
        verifyPinned(chain)
    }

    override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
        verifyPinned(chain)
    }

    override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()

    private fun verifyPinned(chain: Array<out X509Certificate>?) {
        val leaf = chain?.firstOrNull()
            ?: throw CertificateException("Empty peer certificate chain")
        leaf.checkValidity()
        val actual = SecurityPrimitives.sha256(leaf.encoded)
        if (!SecurityPrimitives.constantTimeEquals(actual, expectedSha256)) {
            throw CertificateException("Pinned TLS certificate SHA-256 mismatch")
        }
    }
}

internal class SasSelfSignedTrustManager(
    private val onCapturedFingerprint: (ByteArray) -> Unit,
) : X509TrustManager {
    override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {
        verifyAndCapture(chain)
    }

    override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
        verifyAndCapture(chain)
    }

    override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()

    private fun verifyAndCapture(chain: Array<out X509Certificate>?) {
        val leaf = chain?.firstOrNull()
            ?: throw CertificateException("Empty peer certificate chain")
        leaf.checkValidity()
        leaf.verify(leaf.publicKey)
        onCapturedFingerprint(SecurityPrimitives.sha256(leaf.encoded))
    }
}
