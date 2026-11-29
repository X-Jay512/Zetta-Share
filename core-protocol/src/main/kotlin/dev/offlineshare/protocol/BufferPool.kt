package dev.offlineshare.protocol

import java.security.SecureRandom
import java.util.concurrent.ArrayBlockingQueue

/**
 * Bounded pool of reusable byte buffers to keep transfer memory flat and avoid per-chunk GC.
 */
class BufferPool(
    val bufferSizeBytes: Int = DEFAULT_BUFFER_BYTES,
    poolCapacity: Int = DEFAULT_POOL_SLOTS,
) {
    private val pool = ArrayBlockingQueue<ByteArray>(poolCapacity)

    init {
        require(bufferSizeBytes in 4096..ProtocolConstants.MAX_DATA_FRAME_BYTES) {
            "bufferSizeBytes out of bounds: $bufferSizeBytes"
        }
        require(poolCapacity >= 1) { "poolCapacity must be >= 1" }
        repeat(poolCapacity) {
            pool.offer(ByteArray(bufferSizeBytes))
        }
    }

    fun acquire(): ByteArray = pool.take()

    fun release(buffer: ByteArray) {
        if (buffer.size == bufferSizeBytes) {
            pool.offer(buffer)
        }
    }

    inline fun <T> withBuffer(block: (ByteArray) -> T): T {
        val buffer = acquire()
        return try {
            block(buffer)
        } finally {
            release(buffer)
        }
    }

    companion object {
        const val DEFAULT_BUFFER_BYTES: Int = 256 * 1024 // 256 KB baseline
        const val DEFAULT_POOL_SLOTS: Int = 4
    }
}

/**
 * Stores active single-use 128-bit QR/NFC tokens with strict expiration and immediate invalidation.
 */
class OneTimeTokenStore(
    private val clockEpochSec: () -> Long = { System.currentTimeMillis() / 1000L },
    private val random: SecureRandom = SecureRandom(),
) {
    private data class Entry(
        val sessionId: ByteArray,
        val token: ByteArray,
        val expiryEpochSec: Long,
        var consumed: Boolean = false,
    )

    private val lock = Any()
    private val entries = LinkedHashMap<String, Entry>()

    data class IssuedSession(
        val sessionId: ByteArray,
        val token: ByteArray,
        val expiryEpochSec: Long,
    )

    fun issue(ttlSeconds: Long = ProtocolConstants.BOOTSTRAP_TTL_SECONDS): IssuedSession {
        val now = clockEpochSec()
        val sessionId = ByteArray(16).also(random::nextBytes)
        val token = ByteArray(16).also(random::nextBytes)
        val expiry = now + ttlSeconds
        synchronized(lock) {
            pruneExpiredLocked(now)
            entries[sessionKey(sessionId)] = Entry(sessionId, token, expiry)
        }
        return IssuedSession(sessionId, token, expiry)
    }

    /**
     * Verifies and immediately invalidates any matching active token (constant-time comparison).
     */
    fun verifyAndConsume(candidateToken: ByteArray): Boolean {
        if (candidateToken.size != 16) return false
        val now = clockEpochSec()
        synchronized(lock) {
            pruneExpiredLocked(now)
            for (entry in entries.values) {
                if (entry.consumed || now > entry.expiryEpochSec) continue
                if (SecurityPrimitives.constantTimeEquals(entry.token, candidateToken)) {
                    entry.consumed = true
                    return true
                }
            }
            return false
        }
    }

    fun invalidateAll() {
        synchronized(lock) {
            entries.clear()
        }
    }

    private fun pruneExpiredLocked(nowEpochSec: Long) {
        val it = entries.entries.iterator()
        while (it.hasNext()) {
            val e = it.next().value
            if (e.consumed || nowEpochSec > e.expiryEpochSec) {
                it.remove()
            }
        }
    }

    private fun sessionKey(sessionId: ByteArray): String =
        sessionId.joinToString("") { "%02x".format(it) }
}
