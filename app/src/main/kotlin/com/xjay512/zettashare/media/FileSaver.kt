package com.xjay512.zettashare.media

import android.content.ContentValues
import android.content.Context
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.StatFs
import android.provider.MediaStore
import androidx.annotation.RequiresApi
import com.xjay512.zettashare.data.HistoryDatabase
import com.xjay512.zettashare.data.PartialResumeEntry
import com.xjay512.zettashare.platform.PermissionHelper
import dev.offlineshare.protocol.OfferItem
import dev.offlineshare.protocol.OfferItemKind
import dev.offlineshare.protocol.PathSanitizer
import dev.offlineshare.protocol.ReceiveSink
import dev.offlineshare.protocol.ReceiveWriter
import dev.offlineshare.protocol.ResumePreparation
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

data class SavedItemSummary(
    val relativePath: String,
    val kind: OfferItemKind,
    val sizeBytes: Long,
    val savedLocation: String,
    val textPreview: String? = null,
)

/**
 * Saves received files under Downloads/Zetta Share using MediaStore with IS_PENDING (API 29+)
 * and collision-safe files in public Downloads on API 24-28.
 * Supports byte-offset resume via SQLite [HistoryDatabase], nested folders, and text/vCard capture.
 * Never auto-opens or auto-installs any received file.
 */
class MediaStoreFileSaver(
    private val context: Context,
    private val historyDb: HistoryDatabase? = null,
    private val appSubFolder: String = "Zetta Share",
) : ReceiveSink {

    private var activePeerFpHex: String = ""
    private val activeHandles = ConcurrentHashMap<String, String>() // relativePath -> uriString or filePath
    private var sessionListener: ((SavedItemSummary) -> Unit)? = null

    fun beginSession(peerFingerprintHex: String, onItemCommitted: (SavedItemSummary) -> Unit) {
        activePeerFpHex = peerFingerprintHex
        activeHandles.clear()
        sessionListener = onItemCommitted
    }

    fun endSession() {
        sessionListener = null
        activeHandles.clear()
    }

    override fun availableFreeBytes(): Long {
        val dir = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            Environment.getExternalStorageDirectory()
        } else {
            @Suppress("DEPRECATION")
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        }
        return runCatching { StatFs(dir.path).availableBytes }.getOrDefault(0L)
    }

    override fun createDirectory(item: OfferItem) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            val segments = PathSanitizer.sanitizeRelativePath(item.relativePath)
            val root = legacyRootDir().canonicalFile
            var dir = root
            for (seg in segments) {
                dir = File(dir, seg)
            }
            dir.mkdirs()
        }
    }

    override fun prepareResume(peerFingerprintHex: String, item: OfferItem): ResumePreparation? {
        val db = historyDb ?: return null
        if (peerFingerprintHex.isBlank()) return null
        val key = HistoryDatabase.computeResumeKey(peerFingerprintHex, item)
        val entry = db.findPartialResume(key) ?: return null
        if (entry.persistedBytes <= 0L || entry.persistedBytes > item.sizeBytes) {
            db.deletePartialResume(key)
            return null
        }

        val verified = verifyPartialHandle(entry)
        if (!verified) {
            db.deletePartialResume(key)
            return null
        }
        activeHandles[item.relativePath] = entry.partialHandle
        val shaBytes = HistoryDatabase.fromHex(entry.partialSha256Hex)
        if (shaBytes.size != 32) {
            db.deletePartialResume(key)
            return null
        }
        return ResumePreparation(resumeOffset = entry.persistedBytes, partialSha256 = shaBytes)
    }

    override fun hashPartialPrefix(
        item: OfferItem,
        expectedBytes: Long,
        digest: MessageDigest,
    ): Boolean {
        val handle = activeHandles[item.relativePath] ?: return false
        return runCatching {
            val stream = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && handle.startsWith("content://")) {
                context.contentResolver.openInputStream(Uri.parse(handle))
            } else {
                FileInputStream(File(handle))
            } ?: return false
            stream.use { inp ->
                val buf = ByteArray(32 * 1024)
                var remaining = expectedBytes
                while (remaining > 0L) {
                    val n = inp.read(buf, 0, minOf(buf.size.toLong(), remaining).toInt())
                    if (n < 0) return false
                    digest.update(buf, 0, n)
                    remaining -= n
                }
            }
            true
        }.getOrDefault(false)
    }

    override fun openWriter(item: OfferItem): ReceiveWriter =
        openWriterForResume(item, resumeOffset = 0L, resetToZero = true)

    override fun openWriterForResume(
        item: OfferItem,
        resumeOffset: Long,
        resetToZero: Boolean,
    ): ReceiveWriter {
        val segments = PathSanitizer.sanitizeRelativePath(item.relativePath)
        val fileName = segments.last()
        val subDirs = segments.dropLast(1)
        val existingHandle = activeHandles[item.relativePath]
        val resumeKey = if (activePeerFpHex.isNotBlank()) {
            HistoryDatabase.computeResumeKey(activePeerFpHex, item)
        } else {
            null
        }

        if (resetToZero) {
            if (existingHandle != null) {
                deleteHandle(existingHandle)
                activeHandles.remove(item.relativePath)
            }
            if (resumeKey != null) {
                historyDb?.deletePartialResume(resumeKey)
            }
        }

        val captureText = (item.kind == OfferItemKind.TEXT_UTF8 || item.kind == OfferItemKind.VCARD) &&
            item.sizeBytes <= MAX_CAPTURE_TEXT_BYTES &&
            resumeOffset == 0L

        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            openMediaStoreWriter(
                item = item,
                fileName = fileName,
                subDirs = subDirs,
                resumeUri = if (!resetToZero && resumeOffset > 0L) existingHandle?.let(Uri::parse) else null,
                resumeOffset = resumeOffset,
                resumeKey = resumeKey,
                captureText = captureText,
            )
        } else {
            openLegacyWriter(
                item = item,
                fileName = fileName,
                subDirs = subDirs,
                resumeFile = if (!resetToZero && resumeOffset > 0L) existingHandle?.let(::File) else null,
                resumeOffset = resumeOffset,
                resumeKey = resumeKey,
                captureText = captureText,
            )
        }
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun openMediaStoreWriter(
        item: OfferItem,
        fileName: String,
        subDirs: List<String>,
        resumeUri: Uri?,
        resumeOffset: Long,
        resumeKey: String?,
        captureText: Boolean,
    ): ReceiveWriter {
        val resolver = context.contentResolver
        val relativeDir = buildString {
            append(Environment.DIRECTORY_DOWNLOADS)
            append('/')
            append(appSubFolder)
            for (d in subDirs) {
                append('/')
                append(d)
            }
        }

        val textCapture = if (captureText) ByteArrayOutputStream() else null

        if (resumeUri != null && resumeOffset > 0L) {
            val pfd = resolver.openFileDescriptor(resumeUri, "rw")
                ?: throw IOException("Cannot reopen MediaStore resume URI")
            val fos = FileOutputStream(pfd.fileDescriptor)
            fos.channel.position(resumeOffset)
            val bos = BufferedOutputStream(fos, 64 * 1024)
            activeHandles[item.relativePath] = resumeUri.toString()

            var finished = false
            return object : ReceiveWriter {
                override fun write(buffer: ByteArray, offset: Int, length: Int) {
                    bos.write(buffer, offset, length)
                }

                override fun commit() {
                    bos.flush()
                    runCatching { fos.fd.sync() }
                    bos.close()
                    runCatching { pfd.close() }
                    val publish = ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }
                    resolver.update(resumeUri, publish, null, null)
                    if (resumeKey != null) historyDb?.deletePartialResume(resumeKey)
                    activeHandles.remove(item.relativePath)
                    finished = true
                    sessionListener?.invoke(
                        SavedItemSummary(
                            relativePath = item.relativePath,
                            kind = item.kind,
                            sizeBytes = item.sizeBytes,
                            savedLocation = resumeUri.toString(),
                            textPreview = null,
                        ),
                    )
                }

                override fun abort() {
                    runCatching { bos.close() }
                    runCatching { pfd.close() }
                    if (!finished) {
                        runCatching { resolver.delete(resumeUri, null, null) }
                        if (resumeKey != null) historyDb?.deletePartialResume(resumeKey)
                        activeHandles.remove(item.relativePath)
                        finished = true
                    }
                }

                override fun suspendForResume(persistedBytes: Long) {
                    if (finished) return
                    runCatching {
                        bos.flush()
                        runCatching { fos.fd.sync() }
                        bos.close()
                        pfd.close()
                    }
                    persistResumeRow(item, resumeKey, resumeUri.toString(), persistedBytes)
                    finished = true
                }

                override fun close() {
                    if (!finished) abort()
                }
            }
        }

        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, fileName)
            put(
                MediaStore.Downloads.MIME_TYPE,
                item.mimeType.ifBlank { "application/octet-stream" },
            )
            put(MediaStore.Downloads.RELATIVE_PATH, relativeDir)
            put(MediaStore.Downloads.IS_PENDING, 1)
        }

        val uri: Uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: throw IOException("Failed to create MediaStore Downloads entry for $fileName")
        val stream = resolver.openOutputStream(uri)?.let { BufferedOutputStream(it, 64 * 1024) }
            ?: run {
                resolver.delete(uri, null, null)
                throw IOException("Failed to open output stream for $uri")
            }
        activeHandles[item.relativePath] = uri.toString()

        var finished = false
        return object : ReceiveWriter {
            override fun write(buffer: ByteArray, offset: Int, length: Int) {
                stream.write(buffer, offset, length)
                textCapture?.write(buffer, offset, length)
            }

            override fun commit() {
                stream.flush()
                stream.close()
                val publish = ContentValues().apply {
                    put(MediaStore.Downloads.IS_PENDING, 0)
                }
                resolver.update(uri, publish, null, null)
                if (resumeKey != null) historyDb?.deletePartialResume(resumeKey)
                activeHandles.remove(item.relativePath)
                finished = true
                val preview = textCapture?.let { String(it.toByteArray(), StandardCharsets.UTF_8) }
                sessionListener?.invoke(
                    SavedItemSummary(
                        relativePath = item.relativePath,
                        kind = item.kind,
                        sizeBytes = item.sizeBytes,
                        savedLocation = uri.toString(),
                        textPreview = preview,
                    ),
                )
            }

            override fun abort() {
                runCatching { stream.close() }
                if (!finished) {
                    runCatching { resolver.delete(uri, null, null) }
                    if (resumeKey != null) historyDb?.deletePartialResume(resumeKey)
                    activeHandles.remove(item.relativePath)
                    finished = true
                }
            }

            override fun suspendForResume(persistedBytes: Long) {
                if (finished) return
                runCatching {
                    stream.flush()
                    stream.close()
                }
                persistResumeRow(item, resumeKey, uri.toString(), persistedBytes)
                finished = true
            }

            override fun close() {
                if (!finished) abort()
            }
        }
    }

    private fun openLegacyWriter(
        item: OfferItem,
        fileName: String,
        subDirs: List<String>,
        resumeFile: File?,
        resumeOffset: Long,
        resumeKey: String?,
        captureText: Boolean,
    ): ReceiveWriter {
        val canonicalRoot = legacyRootDir().canonicalFile
        var targetDir = canonicalRoot
        for (seg in subDirs) {
            targetDir = File(targetDir, seg)
        }
        targetDir.mkdirs()

        val canonicalDir = targetDir.canonicalFile
        check(
            canonicalDir == canonicalRoot ||
                canonicalDir.path.startsWith(canonicalRoot.path + File.separator),
        ) {
            "Resolved directory escapes root: $canonicalDir"
        }

        val partialFile = resumeFile?.takeIf { it.exists() }
            ?: File(canonicalDir, ".$fileName.partial.${System.nanoTime()}")
        val raf = RandomAccessFile(partialFile, "rw").apply {
            if (resumeFile != null && resumeOffset > 0L) {
                seek(resumeOffset)
            } else {
                setLength(0L)
            }
        }
        activeHandles[item.relativePath] = partialFile.absolutePath
        val textCapture = if (captureText) ByteArrayOutputStream() else null
        var finished = false

        return object : ReceiveWriter {
            override fun write(buffer: ByteArray, offset: Int, length: Int) {
                raf.write(buffer, offset, length)
                textCapture?.write(buffer, offset, length)
            }

            override fun commit() {
                raf.fd.sync()
                raf.close()
                val dest = allocateUniqueFile(canonicalDir, fileName)
                if (!partialFile.renameTo(dest)) {
                    partialFile.delete()
                    throw IOException("Failed to rename partial file to $dest")
                }
                MediaScannerConnection.scanFile(context, arrayOf(dest.absolutePath), null, null)
                if (resumeKey != null) historyDb?.deletePartialResume(resumeKey)
                activeHandles.remove(item.relativePath)
                finished = true
                val preview = textCapture?.let { String(it.toByteArray(), StandardCharsets.UTF_8) }
                sessionListener?.invoke(
                    SavedItemSummary(
                        relativePath = item.relativePath,
                        kind = item.kind,
                        sizeBytes = item.sizeBytes,
                        savedLocation = dest.absolutePath,
                        textPreview = preview,
                    ),
                )
            }

            override fun abort() {
                runCatching { raf.close() }
                if (!finished) {
                    partialFile.delete()
                    if (resumeKey != null) historyDb?.deletePartialResume(resumeKey)
                    activeHandles.remove(item.relativePath)
                    finished = true
                }
            }

            override fun suspendForResume(persistedBytes: Long) {
                if (finished) return
                runCatching {
                    raf.fd.sync()
                    raf.close()
                }
                persistResumeRow(item, resumeKey, partialFile.absolutePath, persistedBytes)
                finished = true
            }

            override fun close() {
                if (!finished) abort()
            }
        }
    }

    private fun persistResumeRow(
        item: OfferItem,
        resumeKey: String?,
        handle: String,
        persistedBytes: Long,
    ) {
        val db = historyDb
        if (db == null || resumeKey == null || persistedBytes <= 0L) {
            deleteHandle(handle)
            return
        }
        val shaHex = computeHandleSha256Hex(handle, persistedBytes)
        if (shaHex == null) {
            deleteHandle(handle)
            return
        }
        db.savePartialResume(
            PartialResumeEntry(
                resumeKey = resumeKey,
                peerFpHex = activePeerFpHex,
                relativePath = item.relativePath,
                totalSizeBytes = item.sizeBytes,
                mtimeUtcMs = item.mtimeUtcMs,
                persistedBytes = persistedBytes,
                partialSha256Hex = shaHex,
                partialHandle = handle,
                updatedUtcMs = System.currentTimeMillis(),
            ),
        )
    }

    private fun verifyPartialHandle(entry: PartialResumeEntry): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && entry.partialHandle.startsWith("content://")) {
            val uri = Uri.parse(entry.partialHandle)
            val canRw = runCatching {
                context.contentResolver.openFileDescriptor(uri, "rw")?.use { it.statSize == entry.persistedBytes } ?: false
            }.getOrDefault(false)
            if (!canRw) return false
        } else {
            val f = File(entry.partialHandle)
            if (!f.exists() || f.length() != entry.persistedBytes) return false
        }
        val actualSha = computeHandleSha256Hex(entry.partialHandle, entry.persistedBytes) ?: return false
        return actualSha.equals(entry.partialSha256Hex, ignoreCase = true)
    }

    private fun computeHandleSha256Hex(handle: String, expectedBytes: Long): String? {
        return runCatching {
            val stream = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && handle.startsWith("content://")) {
                context.contentResolver.openInputStream(Uri.parse(handle))
            } else {
                FileInputStream(File(handle))
            } ?: return null

            val md = MessageDigest.getInstance("SHA-256")
            var total = 0L
            stream.use { inp ->
                val buf = ByteArray(32 * 1024)
                while (total < expectedBytes) {
                    val want = minOf(buf.size.toLong(), expectedBytes - total).toInt()
                    val n = inp.read(buf, 0, want)
                    if (n < 0) return null
                    md.update(buf, 0, n)
                    total += n
                }
            }
            if (total != expectedBytes) return null
            HistoryDatabase.toHex(md.digest())
        }.getOrNull()
    }

    private fun deleteHandle(handle: String) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && handle.startsWith("content://")) {
            runCatching { context.contentResolver.delete(Uri.parse(handle), null, null) }
        } else {
            runCatching { File(handle).delete() }
        }
    }

    private fun legacyRootDir(): File =
        if (PermissionHelper.hasLegacyStorageWritePermission(context)) {
            @Suppress("DEPRECATION")
            File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), appSubFolder)
        } else {
            File(context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS), appSubFolder)
        }

    private fun allocateUniqueFile(dir: File, rawName: String): File {
        var candidate = File(dir, rawName)
        if (!candidate.exists()) return candidate
        val dot = rawName.lastIndexOf('.')
        val stem = if (dot > 0) rawName.substring(0, dot) else rawName
        val ext = if (dot > 0) rawName.substring(dot) else ""
        var index = 1
        while (candidate.exists()) {
            candidate = File(dir, "$stem ($index)$ext")
            index++
        }
        return candidate
    }

    companion object {
        private const val MAX_CAPTURE_TEXT_BYTES = 64L * 1024L
    }
}
