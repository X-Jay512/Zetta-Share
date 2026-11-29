package dev.offlineshare.transport

import android.content.Context
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import dev.offlineshare.protocol.SecurityPrimitives
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.math.BigInteger
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.util.Date
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.net.ssl.KeyManagerFactory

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
 * Manages the per-install ECDSA P-256 identity keypair and self-signed X.509 certificate.
 * Uses a standard PKCS12 keystore stored encrypted at rest with an AndroidKeyStore AES-256-GCM
 * wrapping key in noBackupFilesDir, ensuring full Conscrypt TLS 1.3 and TLS 1.2 compatibility
 * across all Android 7-17 devices and emulators.
 */
object IdentityManager {
    private const val ANDROID_KEYSTORE = "AndroidKeyStore"
    private const val WRAP_KEY_ALIAS = "zetta_share_wrap_aes_v1"
    private const val IDENTITY_FILE = "zetta_identity_v1.p12.gcm"
    private const val IDENTITY_PASS_ALIAS = "id"
    private val PKCS12_PASS = "zetta_p12_local".toCharArray()

    @Synchronized
    fun getOrCreateIdentity(context: Context): DeviceIdentity {
        val file = File(context.noBackupFilesDir, IDENTITY_FILE)
        val loaded = if (file.exists()) runCatching { loadEncryptedPkcs12(file) }.getOrNull() else null
        val keyStore = if (loaded != null && isCertificateValid(loaded)) {
            loaded
        } else {
            createAndSavePkcs12(file)
        }

        val cert = keyStore.getCertificate(IDENTITY_PASS_ALIAS) as X509Certificate
        val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply {
            init(keyStore, PKCS12_PASS)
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

    private fun isCertificateValid(ks: KeyStore): Boolean {
        val cert = ks.getCertificate(IDENTITY_PASS_ALIAS) as? X509Certificate ?: return false
        return runCatching { cert.checkValidity() }.isSuccess
    }

    private fun createAndSavePkcs12(destFile: File): KeyStore {
        val kpg = KeyPairGenerator.getInstance("EC")
        kpg.initialize(ECGenParameterSpec("secp256r1"), SecureRandom())
        val keyPair = kpg.generateKeyPair()

        val nowMs = System.currentTimeMillis()
        val cert = X509SelfSignedGenerator.generate(
            keyPair = keyPair,
            commonName = "ZettaShare",
            serialNumber = BigInteger(63, SecureRandom()).max(BigInteger.ONE),
            notBefore = Date(nowMs - 24L * 60L * 60L * 1000L),
            notAfter = Date(nowMs + 10L * 365L * 24L * 60L * 60L * 1000L),
        )

        val ks = KeyStore.getInstance("PKCS12").apply {
            load(null, null)
            setKeyEntry(IDENTITY_PASS_ALIAS, keyPair.private, PKCS12_PASS, arrayOf(cert))
        }

        val rawP12 = ByteArrayOutputStream().also { ks.store(it, PKCS12_PASS) }.toByteArray()
        saveEncrypted(destFile, rawP12)
        return ks
    }

    private fun saveEncrypted(destFile: File, plainBytes: ByteArray) {
        val wrapKey = getOrCreateWrapKey()
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(Cipher.ENCRYPT_MODE, wrapKey)
        }
        val iv = cipher.iv // 12 bytes
        val encrypted = cipher.doFinal(plainBytes)
        val payload = ByteArray(1 + iv.size + encrypted.size)
        payload[0] = iv.size.toByte()
        System.arraycopy(iv, 0, payload, 1, iv.size)
        System.arraycopy(encrypted, 0, payload, 1 + iv.size, encrypted.size)
        destFile.parentFile?.mkdirs()
        destFile.writeBytes(payload)
    }

    private fun loadEncryptedPkcs12(file: File): KeyStore {
        val blob = file.readBytes()
        require(blob.size > 16) { "Corrupt identity blob" }
        val ivLen = blob[0].toInt() and 0xFF
        require(ivLen in 12..16 && blob.size > 1 + ivLen) { "Invalid GCM IV length" }
        val wrapKey = getOrCreateWrapKey()
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(Cipher.DECRYPT_MODE, wrapKey, GCMParameterSpec(128, blob, 1, ivLen))
        }
        val plain = cipher.doFinal(blob, 1 + ivLen, blob.size - 1 - ivLen)
        return KeyStore.getInstance("PKCS12").apply {
            load(ByteArrayInputStream(plain), PKCS12_PASS)
        }
    }

    private fun getOrCreateWrapKey(): SecretKey {
        val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        (ks.getKey(WRAP_KEY_ALIAS, null) as? SecretKey)?.let { return it }

        val kg = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        kg.init(
            KeyGenParameterSpec.Builder(
                WRAP_KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        return kg.generateKey()
    }
}
