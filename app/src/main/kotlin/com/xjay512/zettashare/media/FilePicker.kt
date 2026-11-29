package com.xjay512.zettashare.media

import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import android.util.LruCache
import android.util.Size
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.core.content.IntentCompat
import dev.offlineshare.protocol.OfferItem
import dev.offlineshare.protocol.OfferItemKind
import dev.offlineshare.protocol.PathSanitizer
import dev.offlineshare.protocol.SendSourceItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.nio.charset.StandardCharsets

data class PickedFile(
    val uri: Uri,
    val displayName: String,
    val sizeBytes: Long,
    val mimeType: String,
    val mtimeUtcMs: Long = 0L,
    val fromPhotoPicker: Boolean,
    val relativePath: String = displayName,
    val itemKind: OfferItemKind = OfferItemKind.FILE,
    val inlineTextPayload: String? = null,
)

object FilePickerHelper {
    fun resolvePickedUris(
        context: Context,
        uris: List<Uri>,
        fromPhotoPicker: Boolean,
    ): List<PickedFile> {
        val resolver = context.contentResolver
        return uris.mapIndexedNotNull { index, uri ->
            if (!fromPhotoPicker) {
                runCatching {
                    resolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
            }
            queryMetadata(resolver, uri, index, fromPhotoPicker)
        }
    }

    /**
     * Walks a user-picked SAF folder tree ([OpenDocumentTree]) using built-in [DocumentsContract]
     * APIs (zero extra DocumentFile dependency) and preserves nested relative folder paths cleanly.
     */
    fun resolveTreeUri(context: Context, treeUri: Uri): List<PickedFile> {
        val resolver = context.contentResolver
        runCatching {
            resolver.takePersistableUriPermission(treeUri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        val rootDocId = runCatching { DocumentsContract.getTreeDocumentId(treeUri) }.getOrNull() ?: return emptyList()
        val rootUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, rootDocId)
        val rootName = queryDisplayName(resolver, rootUri)
            ?.let { sanitizeSegmentOrDefault(it, "SharedFolder") }
            ?: "SharedFolder"

        val results = ArrayList<PickedFile>()
        val queue = ArrayDeque<Pair<String, String>>()
        queue.add(rootDocId to rootName)

        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED,
        )

        var visitedDirs = 0
        while (queue.isNotEmpty() && visitedDirs < MAX_TREE_DIRS && results.size < MAX_TREE_ITEMS) {
            val (dirDocId, dirRelPath) = queue.removeFirst()
            visitedDirs++
            val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, dirDocId)
            var childCount = 0

            runCatching {
                resolver.query(childrenUri, projection, null, null, null)?.use { cursor ->
                    val idIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                    val nameIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                    val mimeIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
                    val sizeIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_SIZE)
                    val mtimeIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_LAST_MODIFIED)

                    while (cursor.moveToNext() && results.size < MAX_TREE_ITEMS) {
                        if (idIdx < 0) continue
                        val childId = cursor.getString(idIdx) ?: continue
                        val rawName = if (nameIdx >= 0 && !cursor.isNull(nameIdx)) cursor.getString(nameIdx) else "item"
                        val safeName = sanitizeSegmentOrDefault(rawName, "item_${childCount + 1}")
                        val childMime = if (mimeIdx >= 0 && !cursor.isNull(mimeIdx)) {
                            cursor.getString(mimeIdx) ?: "application/octet-stream"
                        } else {
                            "application/octet-stream"
                        }
                        val childRelPath = "$dirRelPath/$safeName"
                        childCount++

                        if (childMime == DocumentsContract.Document.MIME_TYPE_DIR) {
                            queue.add(childId to childRelPath)
                        } else {
                            val size = if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) {
                                cursor.getLong(sizeIdx).coerceAtLeast(0L)
                            } else {
                                0L
                            }
                            val mtime = if (mtimeIdx >= 0 && !cursor.isNull(mtimeIdx)) {
                                cursor.getLong(mtimeIdx).coerceAtLeast(0L)
                            } else {
                                0L
                            }
                            val childUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, childId)
                            results += PickedFile(
                                uri = childUri,
                                displayName = safeName,
                                sizeBytes = size,
                                mimeType = childMime,
                                mtimeUtcMs = mtime,
                                fromPhotoPicker = false,
                                relativePath = childRelPath,
                                itemKind = OfferItemKind.FILE,
                            )
                        }
                    }
                }
            }

            if (childCount == 0 && dirDocId != rootDocId) {
                // Preserve empty subdirectories cleanly.
                val emptyDirUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, dirDocId)
                results += PickedFile(
                    uri = emptyDirUri,
                    displayName = dirRelPath.substringAfterLast('/'),
                    sizeBytes = 0L,
                    mimeType = "inode/directory",
                    fromPhotoPicker = false,
                    relativePath = dirRelPath,
                    itemKind = OfferItemKind.DIRECTORY,
                )
            }
        }
        return results
    }

    fun fromSharedText(rawText: String, indexHint: Int = 1): PickedFile? {
        val text = rawText.trimEnd()
        if (text.isEmpty()) return null
        val isVcard = text.trimStart().startsWith("BEGIN:VCARD", ignoreCase = true)
        val kind = if (isVcard) OfferItemKind.VCARD else OfferItemKind.TEXT_UTF8
        val ext = if (isVcard) "vcf" else "txt"
        val mime = if (isVcard) "text/x-vcard" else "text/plain"
        val bytes = text.toByteArray(StandardCharsets.UTF_8)
        val fileName = "${if (isVcard) "contact" else "note"}_$indexHint.$ext"
        return PickedFile(
            uri = Uri.parse("zetta-text://${System.nanoTime()}/$indexHint"),
            displayName = fileName,
            sizeBytes = bytes.size.toLong(),
            mimeType = mime,
            mtimeUtcMs = System.currentTimeMillis(),
            fromPhotoPicker = false,
            relativePath = fileName,
            itemKind = kind,
            inlineTextPayload = text,
        )
    }

    fun resolveIncomingShareIntent(context: Context, intent: Intent?): List<PickedFile> {
        if (intent == null) return emptyList()
        return when (intent.action) {
            Intent.ACTION_SEND -> {
                val streamUri = IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)
                if (streamUri != null) {
                    resolvePickedUris(context, listOf(streamUri), fromPhotoPicker = false)
                } else {
                    val sharedText = intent.getStringExtra(Intent.EXTRA_TEXT)
                    listOfNotNull(sharedText?.let { fromSharedText(it) })
                }
            }
            Intent.ACTION_SEND_MULTIPLE -> {
                val uris = IntentCompat.getParcelableArrayListExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)
                if (!uris.isNullOrEmpty()) {
                    resolvePickedUris(context, uris, fromPhotoPicker = false)
                } else {
                    val sharedText = intent.getStringExtra(Intent.EXTRA_TEXT)
                    listOfNotNull(sharedText?.let { fromSharedText(it) })
                }
            }
            else -> emptyList()
        }
    }

    fun toSendSources(files: List<PickedFile>, resolver: ContentResolver): List<SendSourceItem> =
        files.mapIndexed { index, file ->
            val safePath = sanitizeRelativePathOrFallback(file.relativePath, index)
            val offer = OfferItem(
                itemId = index.toLong(),
                kind = file.itemKind,
                relativePath = safePath,
                sizeBytes = if (file.itemKind == OfferItemKind.DIRECTORY) 0L else file.sizeBytes.coerceAtLeast(0L),
                mtimeUtcMs = file.mtimeUtcMs,
                mimeType = file.mimeType,
                sourceTag = "${file.sizeBytes}:${file.mtimeUtcMs}",
            )
            object : SendSourceItem {
                override val offerItem: OfferItem = offer
                override fun openInputStream(): InputStream = when {
                    file.inlineTextPayload != null ->
                        ByteArrayInputStream(file.inlineTextPayload.toByteArray(StandardCharsets.UTF_8))
                    file.itemKind == OfferItemKind.DIRECTORY ->
                        ByteArrayInputStream(ByteArray(0))
                    else ->
                        resolver.openInputStream(file.uri)
                            ?: error("Cannot open picked URI: ${file.uri}")
                }
            }
        }

    private fun queryDisplayName(resolver: ContentResolver, uri: Uri): String? =
        runCatching {
            resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0 && !c.isNull(idx)) c.getString(idx) else null
                } else {
                    null
                }
            }
        }.getOrNull()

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
            relativePath = sanitizeSegmentOrDefault(finalName, "file_${index + 1}"),
        )
    }

    private fun sanitizeSegmentOrDefault(raw: String, fallback: String): String {
        val base = raw.substringAfterLast('/').substringAfterLast('\\')
        return runCatching {
            PathSanitizer.sanitizeRelativePath(base).last()
        }.getOrElse { fallback }
    }

    private fun sanitizeRelativePathOrFallback(raw: String, index: Int): String =
        runCatching {
            PathSanitizer.sanitizeRelativePath(raw).joinToString("/")
        }.getOrElse { "file_${index + 1}" }

    private const val MAX_TREE_DIRS = 500
    private const val MAX_TREE_ITEMS = 5000
}

/**
 * Lightweight thumbnail cache using platform loadThumbnail (API 29+) with BitmapFactory
 * subsampling fallback for API 24-28 (zero external image-loading library).
 */
class ThumbnailCache(maxEntries: Int = 32) {
    private val cache = LruCache<Uri, ImageBitmap>(maxEntries)

    suspend fun load(context: Context, uri: Uri, mimeType: String): ImageBitmap? {
        cache.get(uri)?.let { return it }
        if (uri.scheme == "zetta-text") return null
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
