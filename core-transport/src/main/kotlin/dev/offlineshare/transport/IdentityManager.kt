package dev.offlineshare.transport

import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import dev.offlineshare.protocol.SecurityPrimitives
import java.math.BigInteger
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.util.Date
import javax.net.ssl.KeyManagerFactory
import javax.security.auth.x500.X500Principal

data class DeviceIdentity(
    val keyStore: KeyStore,
    val keyManagerFactory: KeyManagerFactory,
    val certificate: X509Certificate,
    val fingerprintSha256: ByteArray,
    val defaultDeviceName: String,
) {
    override fun equals(other: Any?): Boolean =
        other is DeviceIdentity && fingerprintSha256.contentEquals(other.fingerprintSha256)

    override fun hashCode(): Int = fingerprintSha256.contentHashCode()
}

/**
 * Manages the per-install ECDSA P-256 identity keypair and self-signed X.509 certificate
 * stored in AndroidKeyStore (no private key bytes ever leave the keystore boundary).
 */
object IdentityManager {
    private const val ANDROID_KEYSTORE = "AndroidKeyStore"
    private const val KEY_ALIAS = "zetta_share_identity_v1"

    fun getOrCreateIdentity(): DeviceIdentity {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        val existingCert = keyStore.getCertificate(KEY_ALIAS) as? X509Certificate
        val needsGenerate = existingCert == null || !keyStore.containsAlias(KEY_ALIAS) ||
            runCatching { existingCert.checkValidity() }.isFailure

        if (needsGenerate) {
            runCatching { keyStore.deleteEntry(KEY_ALIAS) }
            generateKeyPair()
            keyStore.load(null)
        }

        val cert = keyStore.getCertificate(KEY_ALIAS) as? X509Certificate
            ?: error("AndroidKeyStore did not yield X509Certificate for $KEY_ALIAS")
        val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply {
            init(keyStore, null)
        }
        val fp = SecurityPrimitives.sha256(cert.encoded)
        val modelName = Build.MODEL?.takeIf { it.isNotBlank() } ?: "Android"
        return DeviceIdentity(
            keyStore = keyStore,
            keyManagerFactory = kmf,
            certificate = cert,
            fingerprintSha256 = fp,
            defaultDeviceName = modelName.take(32),
        )
    }

    private fun generateKeyPair() {
        val nowMs = System.currentTimeMillis()
        val notBefore = Date(nowMs - 24L * 60L * 60L * 1000L)
        val notAfter = Date(nowMs + 10L * 365L * 24L * 60L * 60L * 1000L)
        val serial = BigInteger(63, SecureRandom()).max(BigInteger.ONE)

        val spec = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_SIGN or KeyProperties.PURPOSE_VERIFY,
        )
            .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
            .setDigests(
                KeyProperties.DIGEST_SHA256,
                KeyProperties.DIGEST_SHA384,
                KeyProperties.DIGEST_SHA512,
            )
            .setCertificateSubject(X500Principal("CN=ZettaShare"))
            .setCertificateSerialNumber(serial)
            .setCertificateNotBefore(notBefore)
            .setCertificateNotAfter(notAfter)
            .build()

        val kpg = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, ANDROID_KEYSTORE)
        kpg.initialize(spec)
        kpg.generateKeyPair()
    }
}
