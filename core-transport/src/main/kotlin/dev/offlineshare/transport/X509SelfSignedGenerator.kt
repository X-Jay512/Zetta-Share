package dev.offlineshare.transport

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.nio.charset.StandardCharsets
import java.security.KeyPair
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Minimal pure-JVM ASN.1 DER X.509 v3 self-signed certificate generator using SHA256withECDSA.
 * Avoids bundling BouncyCastle (~3+ MB) while supporting TLS 1.3 and TLS 1.2 identically across
 * all Android API levels (24-37) and JVM tests.
 */
object X509SelfSignedGenerator {
    // 1.2.840.10045.4.3.2 (ecdsa-with-SHA256)
    private val OID_ECDSA_SHA256 = byteArrayOf(0x06, 0x08, 0x2A, 0x86.toByte(), 0x48, 0xCE.toByte(), 0x3D, 0x04, 0x03, 0x02)

    // 2.5.4.3 (commonName)
    private val OID_COMMON_NAME = byteArrayOf(0x06, 0x03, 0x55, 0x04, 0x03)

    fun generate(
        keyPair: KeyPair,
        commonName: String = "ZettaShare",
        serialNumber: BigInteger,
        notBefore: Date,
        notAfter: Date,
    ): X509Certificate {
        val algId = derSequence(OID_ECDSA_SHA256)
        val dn = buildSingleCnName(commonName)
        val validity = derSequence(encodeTime(notBefore) + encodeTime(notAfter))
        val versionExplicit = derTagged(0xA0, derInteger(BigInteger.valueOf(2)))

        val tbs = derSequence(
            versionExplicit +
                derInteger(serialNumber) +
                algId +
                dn +
                validity +
                dn +
                keyPair.public.encoded,
        )

        val sig = Signature.getInstance("SHA256withECDSA").apply {
            initSign(keyPair.private)
            update(tbs)
        }.sign()

        val certDer = derSequence(
            tbs + algId + derBitString(sig),
        )

        val cert = CertificateFactory.getInstance("X.509")
            .generateCertificate(ByteArrayInputStream(certDer)) as X509Certificate
        cert.verify(keyPair.public)
        return cert
    }

    private fun buildSingleCnName(cn: String): ByteArray {
        val cnBytes = cn.toByteArray(StandardCharsets.UTF_8)
        val attrVal = derTlv(0x0C, cnBytes) // UTF8String
        val atv = derSequence(OID_COMMON_NAME + attrVal)
        val rdn = derTlv(0x31, atv) // SET
        return derSequence(rdn)
    }

    private fun encodeTime(date: Date): ByteArray {
        val cal = java.util.Calendar.getInstance(TimeZone.getTimeZone("UTC"))
        cal.time = date
        val year = cal.get(java.util.Calendar.YEAR)
        return if (year in 1950..2049) {
            val fmt = SimpleDateFormat("yyMMddHHmmss'Z'", Locale.US).apply {
                timeZone = TimeZone.getTimeZone("UTC")
            }
            derTlv(0x17, fmt.format(date).toByteArray(StandardCharsets.US_ASCII)) // UTCTime
        } else {
            val fmt = SimpleDateFormat("yyyyMMddHHmmss'Z'", Locale.US).apply {
                timeZone = TimeZone.getTimeZone("UTC")
            }
            derTlv(0x18, fmt.format(date).toByteArray(StandardCharsets.US_ASCII)) // GeneralizedTime
        }
    }

    private fun derInteger(value: BigInteger): ByteArray = derTlv(0x02, value.toByteArray())

    private fun derSequence(content: ByteArray): ByteArray = derTlv(0x30, content)

    private fun derTagged(tag: Int, content: ByteArray): ByteArray = derTlv(tag, content)

    private fun derBitString(content: ByteArray): ByteArray {
        val out = ByteArray(content.size + 1)
        out[0] = 0 // 0 unused bits
        System.arraycopy(content, 0, out, 1, content.size)
        return derTlv(0x03, out)
    }

    private fun derTlv(tag: Int, content: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(content.size + 6)
        out.write(tag)
        writeLength(out, content.size)
        out.write(content)
        return out.toByteArray()
    }

    private fun writeLength(out: ByteArrayOutputStream, len: Int) {
        when {
            len < 128 -> out.write(len)
            len <= 0xFF -> {
                out.write(0x81)
                out.write(len)
            }
            len <= 0xFFFF -> {
                out.write(0x82)
                out.write((len ushr 8) and 0xFF)
                out.write(len and 0xFF)
            }
            else -> {
                out.write(0x83)
                out.write((len ushr 16) and 0xFF)
                out.write((len ushr 8) and 0xFF)
                out.write(len and 0xFF)
            }
        }
    }
}
