package com.xjay512.zettashare.qr

import android.graphics.Bitmap
import android.graphics.Color
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.EncodeHintType
import com.google.zxing.NotFoundException
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel

object QrCodeEngine {
    fun generateQrBitmap(content: String, sizePx: Int = 512): ImageBitmap {
        val hints = mapOf(
            EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.M,
            EncodeHintType.MARGIN to 2,
            EncodeHintType.CHARACTER_SET to "UTF-8",
        )
        val matrix = QRCodeWriter().encode(content, BarcodeFormat.QR_CODE, sizePx, sizePx, hints)
        val w = matrix.width
        val h = matrix.height
        val pixels = IntArray(w * h)
        for (y in 0 until h) {
            val rowOffset = y * w
            for (x in 0 until w) {
                pixels[rowOffset + x] = if (matrix.get(x, y)) Color.BLACK else Color.WHITE
            }
        }
        val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.RGB_565)
        bitmap.setPixels(pixels, 0, w, 0, 0, w, h)
        return bitmap.asImageBitmap()
    }
}

/**
 * Decodes QR frames directly from CameraX YUV_420_888 Y-plane without allocating bitmaps per frame.
 */
class QrImageAnalyzer(
    private val onQrDetected: (String) -> Unit,
    private val onFrameHeartbeat: () -> Unit = {},
) : ImageAnalysis.Analyzer {
    private val reader = QRCodeReader()
    private val hints = mapOf(
        DecodeHintType.TRY_HARDER to true,
        DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE),
    )

    private var yScratch: ByteArray = ByteArray(0)
    @Volatile
    private var delivered = false
    @Volatile
    private var notifiedFrame = false

    override fun analyze(image: ImageProxy) {
        try {
            if (!notifiedFrame) {
                notifiedFrame = true
                onFrameHeartbeat()
            }
            if (delivered) return
            val yPlane = image.planes.firstOrNull() ?: return
            val width = image.width
            val height = image.height
            val rowStride = yPlane.rowStride
            val buffer = yPlane.buffer
            buffer.rewind()
            val needed = rowStride * height
            if (yScratch.size < needed) {
                yScratch = ByteArray(needed)
            }
            val available = buffer.remaining().coerceAtMost(needed)
            buffer.get(yScratch, 0, available)

            val source = PlanarYUVLuminanceSource(
                yScratch,
                rowStride,
                height,
                0,
                0,
                width,
                height,
                false,
            )
            val bitmap = BinaryBitmap(HybridBinarizer(source))
            val result = try {
                reader.decode(bitmap, hints)
            } catch (_: NotFoundException) {
                null
            } finally {
                reader.reset()
            }
            if (result != null && !result.text.isNullOrBlank()) {
                delivered = true
                onQrDetected(result.text)
            }
        } catch (_: Throwable) {
            // Skip malformed/transient frames safely.
        } finally {
            image.close()
        }
    }
}
