package com.xjay512.zettashare.media

import android.content.ContentResolver
import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.util.LruCache
import android.util.Size
import android.webkit.MimeTypeMap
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
import java.io.File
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
                val platformThumb = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && uri.scheme == ContentResolver.SCHEME_CONTENT) {
                    context.contentResolver.loadThumbnail(uri, Size(128, 128), null)
                } else {
                    null
                }
                platformThumb ?: if (mimeType.startsWith("image/")) {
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

enum class InAppMediaKind {
    PHOTOS,
    VIDEOS,
    AUDIO,
}

enum class InAppCategoryKind {
    COMPRESSED,
    DOCUMENTS,
    APKS,
}

data class LocalDirEntry(
    val file: File,
    val isDirectory: Boolean,
    val name: String,
    val sizeBytes: Long,
    val childCount: Int,
)

/**
 * Play-compliant in-app MediaStore & directory browser so legacy Android (API 24-32) and
 * ROMs without working DocumentsUI never hang or go black when browsing photos, audio, or folders.
 */
object InAppMediaBrowser {
    fun storageRoot(): File =
        Environment.getExternalStorageDirectory()

    fun zettaReceivedDir(): File =
        File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "Zetta Share")

    suspend fun queryMedia(context: Context, kind: InAppMediaKind): List<PickedFile> = withContext(Dispatchers.IO) {
        val (collection, defaultMime) = when (kind) {
            InAppMediaKind.PHOTOS -> MediaStore.Images.Media.EXTERNAL_CONTENT_URI to "image/jpeg"
            InAppMediaKind.VIDEOS -> MediaStore.Video.Media.EXTERNAL_CONTENT_URI to "video/mp4"
            InAppMediaKind.AUDIO -> MediaStore.Audio.Media.EXTERNAL_CONTENT_URI to "audio/mpeg"
        }
        val projection = arrayOf(
            MediaStore.MediaColumns._ID,
            MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.SIZE,
            MediaStore.MediaColumns.MIME_TYPE,
            MediaStore.MediaColumns.DATE_MODIFIED,
        )
        val out = ArrayList<PickedFile>()
        runCatching {
            context.contentResolver.query(
                collection,
                projection,
                null,
                null,
                "${MediaStore.MediaColumns.DATE_MODIFIED} DESC",
            )?.use { c ->
                val idCol = c.getColumnIndex(MediaStore.MediaColumns._ID)
                val nameCol = c.getColumnIndex(MediaStore.MediaColumns.DISPLAY_NAME)
                val sizeCol = c.getColumnIndex(MediaStore.MediaColumns.SIZE)
                val mimeCol = c.getColumnIndex(MediaStore.MediaColumns.MIME_TYPE)
                val dateCol = c.getColumnIndex(MediaStore.MediaColumns.DATE_MODIFIED)
                while (c.moveToNext() && out.size < 250) {
                    val id = if (idCol >= 0) c.getLong(idCol) else continue
                    val name = if (nameCol >= 0 && !c.isNull(nameCol)) c.getString(nameCol) else "item_$id"
                    val size = if (sizeCol >= 0 && !c.isNull(sizeCol)) c.getLong(sizeCol) else 0L
                    val mime = if (mimeCol >= 0 && !c.isNull(mimeCol)) c.getString(mimeCol) else defaultMime
                    val mtime = if (dateCol >= 0 && !c.isNull(dateCol)) c.getLong(dateCol) * 1000L else 0L
                    val uri = ContentUris.withAppendedId(collection, id)
                    out += PickedFile(
                        uri = uri,
                        displayName = name,
                        sizeBytes = size.coerceAtLeast(0L),
                        mimeType = mime.ifBlank { defaultMime },
                        mtimeUtcMs = mtime,
                        fromPhotoPicker = false,
                        relativePath = name,
                    )
                }
            }
        }
        out
    }

    suspend fun queryCategory(context: Context, category: InAppCategoryKind): List<PickedFile> = withContext(Dispatchers.IO) {
        val extSet = when (category) {
            InAppCategoryKind.COMPRESSED -> setOf("zip", "rar", "7z", "tar", "gz", "iso")
            InAppCategoryKind.DOCUMENTS -> setOf("pdf", "doc", "docx", "xls", "xlsx", "ppt", "pptx", "txt", "csv", "md")
            InAppCategoryKind.APKS -> setOf("apk", "xapk", "apks")
        }
        val out = ArrayList<PickedFile>()
        val filesUri = MediaStore.Files.getContentUri("external")
        val projection = arrayOf(
            MediaStore.MediaColumns._ID,
            MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.SIZE,
            MediaStore.MediaColumns.MIME_TYPE,
            MediaStore.MediaColumns.DATE_MODIFIED,
        )
        runCatching {
            context.contentResolver.query(
                filesUri,
                projection,
                null,
                null,
                "${MediaStore.MediaColumns.DATE_MODIFIED} DESC",
            )?.use { c ->
                val idCol = c.getColumnIndex(MediaStore.MediaColumns._ID)
                val nameCol = c.getColumnIndex(MediaStore.MediaColumns.DISPLAY_NAME)
                val sizeCol = c.getColumnIndex(MediaStore.MediaColumns.SIZE)
                val mimeCol = c.getColumnIndex(MediaStore.MediaColumns.MIME_TYPE)
                val dateCol = c.getColumnIndex(MediaStore.MediaColumns.DATE_MODIFIED)
                while (c.moveToNext() && out.size < 200) {
                    val name = if (nameCol >= 0 && !c.isNull(nameCol)) c.getString(nameCol) else continue
                    val ext = name.substringAfterLast('.', "").lowercase()
                    if (ext !in extSet) continue
                    val id = if (idCol >= 0) c.getLong(idCol) else continue
                    val size = if (sizeCol >= 0 && !c.isNull(sizeCol)) c.getLong(sizeCol) else 0L
                    val mime = if (mimeCol >= 0 && !c.isNull(mimeCol)) c.getString(mimeCol) else guessMime(name)
                    val mtime = if (dateCol >= 0 && !c.isNull(dateCol)) c.getLong(dateCol) * 1000L else 0L
                    out += PickedFile(
                        uri = ContentUris.withAppendedId(filesUri, id),
                        displayName = name,
                        sizeBytes = size.coerceAtLeast(0L),
                        mimeType = mime.ifBlank { "application/octet-stream" },
                        mtimeUtcMs = mtime,
                        fromPhotoPicker = false,
                        relativePath = name,
                    )
                }
            }
        }
        if (out.isEmpty()) {
            // Also scan standard Download / Documents directories directly
            val scanDirs = listOf(
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS),
            )
            for (dir in scanDirs) {
                if (dir != null && dir.isDirectory && dir.canRead()) {
                    dir.walkTopDown().maxDepth(3).filter { it.isFile && it.extension.lowercase() in extSet }
                        .take(100)
                        .forEach { file -> out += fileToPicked(file, file.name) }
                }
            }
        }
        out
    }

    suspend fun listDirectory(dir: File): List<LocalDirEntry> = withContext(Dispatchers.IO) {
        val children = runCatching { dir.listFiles() }.getOrNull() ?: return@withContext emptyList()
        children
            .filter { !it.name.startsWith('.') }
            .sortedWith(compareByDescending<File> { it.isDirectory }.thenBy(String.CASE_INSENSITIVE_ORDER) { it.name })
            .take(300)
            .map { child ->
                LocalDirEntry(
                    file = child,
                    isDirectory = child.isDirectory,
                    name = child.name,
                    sizeBytes = if (child.isFile) child.length() else 0L,
                    childCount = if (child.isDirectory) (runCatching { child.list()?.size }.getOrNull() ?: 0) else 0,
                )
            }
    }

    suspend fun collectFolderAsPickedFiles(folder: File): List<PickedFile> = withContext(Dispatchers.IO) {
        if (!folder.exists()) return@withContext emptyList()
        if (folder.isFile) return@withContext listOf(fileToPicked(folder, folder.name))
        val rootName = folder.name.ifBlank { "Folder" }
        val out = ArrayList<PickedFile>()
        val queue = ArrayDeque<Pair<File, String>>()
        queue.add(folder to rootName)
        var dirs = 0
        while (queue.isNotEmpty() && dirs < 250 && out.size < 2000) {
            val (curDir, relPrefix) = queue.removeFirst()
            dirs++
            val items = runCatching { curDir.listFiles() }.getOrNull() ?: continue
            for (entry in items) {
                if (entry.name.startsWith('.')) continue
                val childRel = "$relPrefix/${entry.name}"
                if (entry.isDirectory) {
                    queue.add(entry to childRel)
                } else if (entry.isFile) {
                    out += fileToPicked(entry, childRel)
                }
                if (out.size >= 2000) break
            }
        }
        out
    }

    fun fileToPicked(file: File, relativePath: String = file.name): PickedFile = PickedFile(
        uri = Uri.fromFile(file),
        displayName = file.name,
        sizeBytes = file.length().coerceAtLeast(0L),
        mimeType = guessMime(file.name),
        mtimeUtcMs = file.lastModified(),
        fromPhotoPicker = false,
        relativePath = relativePath,
    )

    private fun guessMime(fileName: String): String {
        val ext = fileName.substringAfterLast('.', "").lowercase()
        return MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)
            ?: "application/octet-stream"
    }
}
