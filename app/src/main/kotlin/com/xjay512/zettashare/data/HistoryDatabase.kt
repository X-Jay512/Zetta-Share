package com.xjay512.zettashare.data

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import dev.offlineshare.protocol.OfferItem
import dev.offlineshare.protocol.SecurityPrimitives
import java.nio.charset.StandardCharsets

data class TransferRecordItem(
    val relativePath: String,
    val kind: String,
    val sizeBytes: Long,
    val savedLocation: String?,
    val textPreview: String?,
    val status: String,
)

data class TransferHistoryRecord(
    val id: Long,
    val batchIdHex: String,
    val direction: String,
    val peerName: String,
    val peerCertFpHex: String?,
    val transportLabel: String,
    val totalFiles: Int,
    val totalBytes: Long,
    val avgBytesPerSec: Long,
    val status: String,
    val errorMessage: String?,
    val createdUtcMs: Long,
    val items: List<TransferRecordItem>,
)

data class PartialResumeEntry(
    val resumeKey: String,
    val peerFpHex: String,
    val relativePath: String,
    val totalSizeBytes: Long,
    val mtimeUtcMs: Long,
    val persistedBytes: Long,
    val partialSha256Hex: String,
    val partialHandle: String,
    val updatedUtcMs: Long,
)

data class TrustedDeviceRecord(
    val certFpHex: String,
    val deviceName: String,
    val firstTrustedUtcMs: Long,
    val lastSeenUtcMs: Long,
    val autoAccept: Boolean,
)

/**
 * Lightweight SQLiteOpenHelper database (no ORM/Room size overhead) storing transfer history,
 * received item metadata, partial-file auto-resume state, and trusted peer fingerprints.
 */
class HistoryDatabase private constructor(
    context: Context,
) : SQLiteOpenHelper(context.applicationContext, DB_NAME, null, DB_VERSION) {

    override fun onConfigure(db: SQLiteDatabase) {
        super.onConfigure(db)
        db.setForeignKeyConstraintsEnabled(true)
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE transfers (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                batch_id_hex TEXT NOT NULL,
                direction TEXT NOT NULL,
                peer_name TEXT NOT NULL,
                peer_cert_fp_hex TEXT,
                transport_label TEXT NOT NULL,
                total_files INTEGER NOT NULL,
                total_bytes INTEGER NOT NULL,
                avg_bytes_per_sec INTEGER NOT NULL,
                status TEXT NOT NULL,
                error_message TEXT,
                created_utc_ms INTEGER NOT NULL
            )
            """.trimIndent(),
        )
        db.execSQL("CREATE INDEX idx_transfers_created ON transfers(created_utc_ms DESC)")

        db.execSQL(
            """
            CREATE TABLE transfer_items (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                transfer_id INTEGER NOT NULL REFERENCES transfers(id) ON DELETE CASCADE,
                relative_path TEXT NOT NULL,
                kind TEXT NOT NULL,
                size_bytes INTEGER NOT NULL,
                saved_location TEXT,
                text_preview TEXT,
                status TEXT NOT NULL
            )
            """.trimIndent(),
        )
        db.execSQL("CREATE INDEX idx_transfer_items_parent ON transfer_items(transfer_id)")

        db.execSQL(
            """
            CREATE TABLE partial_resume_state (
                resume_key TEXT PRIMARY KEY,
                peer_fp_hex TEXT NOT NULL,
                relative_path TEXT NOT NULL,
                total_size_bytes INTEGER NOT NULL,
                mtime_utc_ms INTEGER NOT NULL,
                persisted_bytes INTEGER NOT NULL,
                partial_sha256_hex TEXT NOT NULL,
                partial_handle TEXT NOT NULL,
                updated_utc_ms INTEGER NOT NULL
            )
            """.trimIndent(),
        )

        db.execSQL(
            """
            CREATE TABLE trusted_devices (
                cert_fp_hex TEXT PRIMARY KEY,
                device_name TEXT NOT NULL,
                first_trusted_utc_ms INTEGER NOT NULL,
                last_seen_utc_ms INTEGER NOT NULL,
                auto_accept INTEGER NOT NULL DEFAULT 0
            )
            """.trimIndent(),
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit

    @Synchronized
    fun recordTransfer(
        batchIdHex: String,
        direction: String,
        peerName: String,
        peerCertFpHex: String?,
        transportLabel: String,
        totalFiles: Int,
        totalBytes: Long,
        avgBytesPerSec: Long,
        status: String,
        errorMessage: String?,
        items: List<TransferRecordItem>,
        createdUtcMs: Long = System.currentTimeMillis(),
    ): Long {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val cv = ContentValues().apply {
                put("batch_id_hex", batchIdHex)
                put("direction", direction)
                put("peer_name", peerName)
                put("peer_cert_fp_hex", peerCertFpHex)
                put("transport_label", transportLabel)
                put("total_files", totalFiles)
                put("total_bytes", totalBytes)
                put("avg_bytes_per_sec", avgBytesPerSec)
                put("status", status)
                put("error_message", errorMessage)
                put("created_utc_ms", createdUtcMs)
            }
            val rowId = db.insertOrThrow("transfers", null, cv)
            for (item in items) {
                val icv = ContentValues().apply {
                    put("transfer_id", rowId)
                    put("relative_path", item.relativePath)
                    put("kind", item.kind)
                    put("size_bytes", item.sizeBytes)
                    put("saved_location", item.savedLocation)
                    put("text_preview", item.textPreview?.take(MAX_TEXT_PREVIEW_CHARS))
                    put("status", item.status)
                }
                db.insertOrThrow("transfer_items", null, icv)
            }
            db.setTransactionSuccessful()
            return rowId
        } finally {
            db.endTransaction()
        }
    }

    @Synchronized
    fun listTransfers(limit: Int = 100): List<TransferHistoryRecord> {
        val db = readableDatabase
        val results = ArrayList<TransferHistoryRecord>()
        db.rawQuery(
            """
            SELECT id, batch_id_hex, direction, peer_name, peer_cert_fp_hex, transport_label,
                   total_files, total_bytes, avg_bytes_per_sec, status, error_message, created_utc_ms
            FROM transfers
            ORDER BY created_utc_ms DESC
            LIMIT ?
            """.trimIndent(),
            arrayOf(limit.toString()),
        ).use { cursor ->
            while (cursor.moveToNext()) {
                val id = cursor.getLong(0)
                val items = loadItemsForTransfer(db, id)
                results += TransferHistoryRecord(
                    id = id,
                    batchIdHex = cursor.getString(1),
                    direction = cursor.getString(2),
                    peerName = cursor.getString(3),
                    peerCertFpHex = if (cursor.isNull(4)) null else cursor.getString(4),
                    transportLabel = cursor.getString(5),
                    totalFiles = cursor.getInt(6),
                    totalBytes = cursor.getLong(7),
                    avgBytesPerSec = cursor.getLong(8),
                    status = cursor.getString(9),
                    errorMessage = if (cursor.isNull(10)) null else cursor.getString(10),
                    createdUtcMs = cursor.getLong(11),
                    items = items,
                )
            }
        }
        return results
    }

    private fun loadItemsForTransfer(db: SQLiteDatabase, transferId: Long): List<TransferRecordItem> {
        val items = ArrayList<TransferRecordItem>()
        db.rawQuery(
            """
            SELECT relative_path, kind, size_bytes, saved_location, text_preview, status
            FROM transfer_items
            WHERE transfer_id = ?
            ORDER BY id ASC
            """.trimIndent(),
            arrayOf(transferId.toString()),
        ).use { c ->
            while (c.moveToNext()) {
                items += TransferRecordItem(
                    relativePath = c.getString(0),
                    kind = c.getString(1),
                    sizeBytes = c.getLong(2),
                    savedLocation = if (c.isNull(3)) null else c.getString(3),
                    textPreview = if (c.isNull(4)) null else c.getString(4),
                    status = c.getString(5),
                )
            }
        }
        return items
    }

    @Synchronized
    fun clearHistory() {
        writableDatabase.delete("transfers", null, null)
    }

    @Synchronized
    fun upsertTrustedDevice(
        certFpHex: String,
        deviceName: String,
        autoAccept: Boolean,
        nowMs: Long = System.currentTimeMillis(),
    ) {
        val existing = getTrustedDevice(certFpHex)
        val cv = ContentValues().apply {
            put("cert_fp_hex", certFpHex)
            put("device_name", deviceName.take(64))
            put("first_trusted_utc_ms", existing?.firstTrustedUtcMs ?: nowMs)
            put("last_seen_utc_ms", nowMs)
            put("auto_accept", if (autoAccept) 1 else 0)
        }
        writableDatabase.insertWithOnConflict("trusted_devices", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
    }

    @Synchronized
    fun setTrustedAutoAccept(certFpHex: String, autoAccept: Boolean) {
        val cv = ContentValues().apply { put("auto_accept", if (autoAccept) 1 else 0) }
        writableDatabase.update("trusted_devices", cv, "cert_fp_hex = ?", arrayOf(certFpHex))
    }

    @Synchronized
    fun getTrustedDevice(certFpHex: String): TrustedDeviceRecord? {
        readableDatabase.rawQuery(
            """
            SELECT cert_fp_hex, device_name, first_trusted_utc_ms, last_seen_utc_ms, auto_accept
            FROM trusted_devices WHERE cert_fp_hex = ?
            """.trimIndent(),
            arrayOf(certFpHex),
        ).use { c ->
            if (!c.moveToFirst()) return null
            return TrustedDeviceRecord(
                certFpHex = c.getString(0),
                deviceName = c.getString(1),
                firstTrustedUtcMs = c.getLong(2),
                lastSeenUtcMs = c.getLong(3),
                autoAccept = c.getInt(4) != 0,
            )
        }
    }

    @Synchronized
    fun listTrustedDevices(): List<TrustedDeviceRecord> {
        val list = ArrayList<TrustedDeviceRecord>()
        readableDatabase.rawQuery(
            """
            SELECT cert_fp_hex, device_name, first_trusted_utc_ms, last_seen_utc_ms, auto_accept
            FROM trusted_devices
            ORDER BY last_seen_utc_ms DESC
            """.trimIndent(),
            null,
        ).use { c ->
            while (c.moveToNext()) {
                list += TrustedDeviceRecord(
                    certFpHex = c.getString(0),
                    deviceName = c.getString(1),
                    firstTrustedUtcMs = c.getLong(2),
                    lastSeenUtcMs = c.getLong(3),
                    autoAccept = c.getInt(4) != 0,
                )
            }
        }
        return list
    }

    @Synchronized
    fun removeTrustedDevice(certFpHex: String) {
        writableDatabase.delete("trusted_devices", "cert_fp_hex = ?", arrayOf(certFpHex))
    }

    @Synchronized
    fun savePartialResume(entry: PartialResumeEntry) {
        val cv = ContentValues().apply {
            put("resume_key", entry.resumeKey)
            put("peer_fp_hex", entry.peerFpHex)
            put("relative_path", entry.relativePath)
            put("total_size_bytes", entry.totalSizeBytes)
            put("mtime_utc_ms", entry.mtimeUtcMs)
            put("persisted_bytes", entry.persistedBytes)
            put("partial_sha256_hex", entry.partialSha256Hex)
            put("partial_handle", entry.partialHandle)
            put("updated_utc_ms", entry.updatedUtcMs)
        }
        writableDatabase.insertWithOnConflict("partial_resume_state", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
    }

    @Synchronized
    fun findPartialResume(resumeKey: String): PartialResumeEntry? {
        readableDatabase.rawQuery(
            """
            SELECT resume_key, peer_fp_hex, relative_path, total_size_bytes, mtime_utc_ms,
                   persisted_bytes, partial_sha256_hex, partial_handle, updated_utc_ms
            FROM partial_resume_state
            WHERE resume_key = ?
            """.trimIndent(),
            arrayOf(resumeKey),
        ).use { c ->
            if (!c.moveToFirst()) return null
            return PartialResumeEntry(
                resumeKey = c.getString(0),
                peerFpHex = c.getString(1),
                relativePath = c.getString(2),
                totalSizeBytes = c.getLong(3),
                mtimeUtcMs = c.getLong(4),
                persistedBytes = c.getLong(5),
                partialSha256Hex = c.getString(6),
                partialHandle = c.getString(7),
                updatedUtcMs = c.getLong(8),
            )
        }
    }

    @Synchronized
    fun deletePartialResume(resumeKey: String) {
        writableDatabase.delete("partial_resume_state", "resume_key = ?", arrayOf(resumeKey))
    }

    @Synchronized
    fun pruneExpiredResumes(maxAgeMs: Long = SEVEN_DAYS_MS, nowMs: Long = System.currentTimeMillis()) {
        val cutoff = nowMs - maxAgeMs
        writableDatabase.delete("partial_resume_state", "updated_utc_ms < ?", arrayOf(cutoff.toString()))
    }

    companion object {
        private const val DB_NAME = "zettashare_history.db"
        private const val DB_VERSION = 1
        private const val MAX_TEXT_PREVIEW_CHARS = 8192
        private const val SEVEN_DAYS_MS = 7L * 24L * 3600L * 1000L

        @Volatile
        private var instance: HistoryDatabase? = null

        fun getInstance(context: Context): HistoryDatabase =
            instance ?: synchronized(this) {
                instance ?: HistoryDatabase(context.applicationContext).also { instance = it }
            }

        fun computeResumeKey(peerFpHex: String, item: OfferItem): String {
            val raw = "$peerFpHex|${item.relativePath}|${item.sizeBytes}|${item.mtimeUtcMs}"
            return toHex(SecurityPrimitives.sha256(raw.toByteArray(StandardCharsets.UTF_8)))
        }

        fun toHex(bytes: ByteArray): String =
            bytes.joinToString("") { "%02x".format(it) }

        fun fromHex(hex: String): ByteArray {
            if (hex.length % 2 != 0) return ByteArray(0)
            return ByteArray(hex.length / 2) { i ->
                hex.substring(i * 2, i * 2 + 2).toInt(16).toByte()
            }
        }
    }
}
