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
import com.xjay512.zettashare.platform.PermissionHelper
import dev.offlineshare.protocol.OfferItem
import dev.offlineshare.protocol.PathSanitizer
import dev.offlineshare.protocol.ReceiveSink
import dev.offlineshare.protocol.ReceiveWriter
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException

/**
 * Saves received files under Downloads/Zetta Share using MediaStore with IS_PENDING (API 29+)
 * and collision-safe partial files in public Downloads (or app-external fallback if denied) on API 24-28.
 * Never auto-opens or auto-installs any received file.
 */
class MediaStoreFileSaver(
    private val context: Context,
    private val appSubFolder: String = "Zetta Share",
) : ReceiveSink {
    override fun availableFreeBytes(): Long {
        val dir = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            Environment.getExternalStorageDirectory()
        } else {
            @Suppress("DEPRECATION")
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        }
        return runCatching { StatFs(dir.path).availableBytes }.getOrDefault(0L)
    }

    override fun openWriter(item: OfferItem): ReceiveWriter {
        val segments = PathSanitizer.sanitizeRelativePath(item.relativePath)
        val fileName = segments.last()
        val subDirs = segments.dropLast(1)

        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            openMediaStoreWriter(item, fileName, subDirs)
        } else {
            openLegacyWriter(fileName, subDirs)
        }
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun openMediaStoreWriter(
        item: OfferItem,
        fileName: String,
        subDirs: List<String>,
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

        var finished = false
        return object : ReceiveWriter {
            override fun write(buffer: ByteArray, offset: Int, length: Int) {
                stream.write(buffer, offset, length)
            }

            override fun commit() {
                stream.flush()
                stream.close()
                val publish = ContentValues().apply {
                    put(MediaStore.Downloads.IS_PENDING, 0)
                }
                resolver.update(uri, publish, null, null)
                finished = true
            }

            override fun abort() {
                runCatching { stream.close() }
                if (!finished) {
                    runCatching { resolver.delete(uri, null, null) }
                    finished = true
                }
            }

            override fun close() {
                if (!finished) {
                    abort()
                }
            }
        }
    }

    private fun openLegacyWriter(fileName: String, subDirs: List<String>): ReceiveWriter {
        val baseDir = if (PermissionHelper.hasLegacyStorageWritePermission(context)) {
            @Suppress("DEPRECATION")
            File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), appSubFolder)
        } else {
            File(context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS), appSubFolder)
        }

        val canonicalRoot = baseDir.canonicalFile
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

        val partialFile = File(canonicalDir, ".$fileName.partial.${System.nanoTime()}")
        val fos = FileOutputStream(partialFile)
        val bos = BufferedOutputStream(fos, 64 * 1024)
        var finished = false

        return object : ReceiveWriter {
            override fun write(buffer: ByteArray, offset: Int, length: Int) {
                bos.write(buffer, offset, length)
            }

            override fun commit() {
                bos.flush()
                fos.fd.sync()
                bos.close()
                val dest = allocateUniqueFile(canonicalDir, fileName)
                if (!partialFile.renameTo(dest)) {
                    partialFile.delete()
                    throw IOException("Failed to rename partial file to $dest")
                }
                MediaScannerConnection.scanFile(context, arrayOf(dest.absolutePath), null, null)
                finished = true
            }

            override fun abort() {
                runCatching { bos.close() }
                partialFile.delete()
                finished = true
            }

            override fun close() {
                if (!finished) {
                    abort()
                }
            }
        }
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
}
