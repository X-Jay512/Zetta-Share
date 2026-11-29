package com.xjay512.zettashare.media

import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.provider.OpenableColumns
import android.util.LruCache
import android.util.Size
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import dev.offlineshare.protocol.OfferItem
import dev.offlineshare.protocol.OfferItemKind
import dev.offlineshare.protocol.PathSanitizer
import dev.offlineshare.protocol.SendSourceItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.InputStream

data class PickedFile(
    val uri: Uri,
    val displayName: String,
    val sizeBytes: Long,
    val mimeType: String,
    val mtimeUtcMs: Long = 0L,
    val fromPhotoPicker: Boolean,
)

object FilePickerHelper {
    fun resolvePickedUris(
        context: Context,
        uris: List<Uri>,
        fromPhotoPicker: Boolean,
    ): List<PickedFile> {
        val resolver = context.contentResolver
        return uris.mapIndexedNotNull { index, uri ->
            // Persist read grant when offered by SAF (Photo Picker ignores or throws SecurityException).
            if (!fromPhotoPicker) {
                runCatching {
                    resolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
            }
            queryMetadata(resolver, uri, index, fromPhotoPicker)
        }
    }

    fun toSendSources(files: List<PickedFile>, resolver: ContentResolver): List<SendSourceItem> =
        files.mapIndexed { index, file ->
            val safeName = sanitizeSingleFileName(file.displayName, index)
            val offer = OfferItem(
                itemId = index.toLong(),
                kind = OfferItemKind.FILE,
                relativePath = safeName,
                sizeBytes = file.sizeBytes.coerceAtLeast(0L),
                mtimeUtcMs = file.mtimeUtcMs,
                mimeType = file.mimeType,
                sourceTag = "${file.sizeBytes}:${file.mtimeUtcMs}",
            )
            object : SendSourceItem {
                override val offerItem: OfferItem = offer
                override fun openInputStream(): InputStream =
                    resolver.openInputStream(file.uri)
                        ?: error("Cannot open picked URI: ${file.uri}")
            }
        }

    private fun queryMetadata(
        resolver: ContentResolver,
        uri: Uri,
        index: Int,
        fromPhotoPicker: Boolean,
    ): PickedFile? {
        var name: String? = null
        var size = -1L

        runCatching {
            resolver.query(
                uri,
                arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
                null,
                null,
                null,
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                    if (nameIdx >= 0 && !cursor.isNull(nameIdx)) {
                        name = cursor.getString(nameIdx)
                    }
                    if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) {
                        size = cursor.getLong(sizeIdx)
                    }
                }
            }
        }

        if (size < 0L) {
            size = runCatching {
                resolver.openAssetFileDescriptor(uri, "r")?.use { it.length } ?: -1L
            }.getOrDefault(-1L)
        }
        if (size < 0L) {
            size = runCatching {
                resolver.openInputStream(uri)?.use { stream ->
                    var count = 0L
                    val buf = ByteArray(8192)
                    while (true) {
                        val n = stream.read(buf)
                        if (n < 0) break
                        count += n
                    }
                    count
                } ?: 0L
            }.getOrDefault(0L)
        }

        val mime = resolver.getType(uri) ?: "application/octet-stream"
        val fallbackExt = mime.substringAfter('/', "").takeIf { it.isNotBlank() && it != "*" }
        val finalName = name?.takeIf { it.isNotBlank() }
            ?: if (fallbackExt != null) "file_${index + 1}.$fallbackExt" else "file_${index + 1}"

        return PickedFile(
            uri = uri,
            displayName = finalName,
            sizeBytes = size.coerceAtLeast(0L),
            mimeType = mime,
            fromPhotoPicker = fromPhotoPicker,
        )
    }

    private fun sanitizeSingleFileName(raw: String, index: Int): String {
        val base = raw.substringAfterLast('/').substringAfterLast('\\')
        return runCatching {
            PathSanitizer.sanitizeRelativePath(base).last()
        }.getOrElse { "file_${index + 1}" }
    }
}

/**
 * Lightweight thumbnail cache using platform loadThumbnail (API 29+) with BitmapFactory
 * subsampling fallback for API 24-28 (zero external image-loading library).
 */
class ThumbnailCache(maxEntries: Int = 32) {
    private val cache = LruCache<Uri, ImageBitmap>(maxEntries)

    suspend fun load(context: Context, uri: Uri, mimeType: String): ImageBitmap? {
        cache.get(uri)?.let { return it }
        if (!mimeType.startsWith("image/") && !mimeType.startsWith("video/")) {
            return null
        }
        return withContext(Dispatchers.IO) {
            val bmp: Bitmap? = runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    context.contentResolver.loadThumbnail(uri, Size(128, 128), null)
                } else if (mimeType.startsWith("image/")) {
                    decodeSampledBitmap(context.contentResolver, uri, 128, 128)
                } else {
                    null
                }
            }.getOrNull()

            bmp?.asImageBitmap()?.also { cache.put(uri, it) }
        }
    }

    private fun decodeSampledBitmap(
        resolver: ContentResolver,
        uri: Uri,
        reqW: Int,
        reqH: Int,
    ): Bitmap? {
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) }
        if (opts.outWidth <= 0 || opts.outHeight <= 0) return null

        var inSample = 1
        while (opts.outWidth / (inSample * 2) >= reqW && opts.outHeight / (inSample * 2) >= reqH) {
            inSample *= 2
        }
        val decodeOpts = BitmapFactory.Options().apply {
            inSampleSize = inSample
            inPreferredConfig = Bitmap.Config.RGB_565
        }
        return resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, decodeOpts) }
    }
}
