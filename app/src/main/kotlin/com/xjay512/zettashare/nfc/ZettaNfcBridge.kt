package com.xjay512.zettashare.nfc

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.nfc.NfcAdapter
import android.nfc.cardemulation.HostApduService
import android.nfc.tech.IsoDep
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import dev.offlineshare.protocol.BootstrapPayload
import dev.offlineshare.protocol.NfcApduProtocol
import java.io.ByteArrayOutputStream
import java.io.IOException

/**
 * Holds the currently active binary [BootstrapPayload] strictly while Receive or Reverse-QR
 * hosting is open. Cleared immediately on accept/cancel/close so stray NFC taps never pair.
 */
object ActiveNfcBootstrapStore {
    @Volatile
    var activeBinaryPayload: ByteArray = ByteArray(0)
        private set

    fun publish(payload: BootstrapPayload) {
        activeBinaryPayload = payload.encodeBinary()
    }

    fun clear() {
        activeBinaryPayload = ByteArray(0)
    }
}

class ZettaNfcHostService : HostApduService() {
    override fun processCommandApdu(commandApdu: ByteArray?, extras: Bundle?): ByteArray {
        val apdu = commandApdu ?: return NfcApduProtocol.SW_WRONG_INS
        val payload = ActiveNfcBootstrapStore.activeBinaryPayload

        if (NfcApduProtocol.isSelectAidCommand(apdu)) {
            return NfcApduProtocol.encodeSelectResponse(payload.size)
        }
        val offset = NfcApduProtocol.parseReadChunkOffset(apdu)
        if (offset != null) {
            return NfcApduProtocol.encodeReadChunkResponse(payload, offset)
        }
        return NfcApduProtocol.SW_WRONG_INS
    }

    override fun onDeactivated(reason: Int) = Unit
}

object NfcReaderHelper {
    private val mainHandler = Handler(Looper.getMainLooper())

    fun isHardwareSupported(context: Context): Boolean =
        context.packageManager.hasSystemFeature(PackageManager.FEATURE_NFC) &&
            NfcAdapter.getDefaultAdapter(context) != null

    fun isNfcEnabled(context: Context): Boolean =
        NfcAdapter.getDefaultAdapter(context)?.isEnabled == true

    fun openNfcSettings(context: Context) {
        val ok = runCatching {
            context.startActivity(
                Intent(Settings.ACTION_NFC_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        }.isSuccess
        if (!ok) {
            runCatching {
                context.startActivity(
                    Intent(Settings.ACTION_WIRELESS_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                )
            }
        }
    }

    fun enableReader(
        activity: Activity,
        onPayload: (BootstrapPayload) -> Unit,
        onError: (Throwable) -> Unit,
    ): Boolean {
        val adapter = NfcAdapter.getDefaultAdapter(activity) ?: return false
        if (!adapter.isEnabled) return false

        val flags = NfcAdapter.FLAG_READER_NFC_A or
            NfcAdapter.FLAG_READER_NFC_B or
            NfcAdapter.FLAG_READER_SKIP_NDEF_CHECK

        adapter.enableReaderMode(
            activity,
            { tag ->
                val iso = IsoDep.get(tag) ?: return@enableReaderMode
                try {
                    iso.connect()
                    iso.timeout = 2_500

                    val selectResp = iso.transceive(NfcApduProtocol.buildSelectCommand())
                    val totalLen = NfcApduProtocol.decodeSelectLength(selectResp)
                        ?: throw IOException("Zetta Share is not open to Receive on the other phone")

                    val out = ByteArrayOutputStream(totalLen)
                    var offset = 0
                    while (offset < totalLen) {
                        val readResp = iso.transceive(NfcApduProtocol.buildReadChunkCommand(offset))
                        if (!NfcApduProtocol.hasSuccessStatus(readResp)) {
                            throw IOException("NFC read chunk failed at $offset")
                        }
                        val chunk = NfcApduProtocol.stripStatusBytes(readResp)
                        if (chunk.isEmpty()) break
                        out.write(chunk)
                        offset += chunk.size
                    }

                    val decoded = BootstrapPayload.decodeBinary(out.toByteArray())
                    mainHandler.post { onPayload(decoded) }
                } catch (t: Throwable) {
                    mainHandler.post { onError(t) }
                } finally {
                    runCatching { iso.close() }
                }
            },
            flags,
            null,
        )
        return true
    }

    fun disableReader(activity: Activity) {
        runCatching {
            NfcAdapter.getDefaultAdapter(activity)?.disableReaderMode(activity)
        }
    }
}
