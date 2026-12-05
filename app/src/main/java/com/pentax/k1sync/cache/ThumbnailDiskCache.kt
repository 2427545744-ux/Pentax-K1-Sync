package com.pentax.k1sync.cache

import android.content.Context
import android.graphics.Bitmap
import android.util.LruCache
import com.pentax.k1sync.util.BitmapOrientationUtil
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class ThumbnailDiskCache(context: Context) {

    private val cacheDir = File(context.cacheDir, "k1_thumbs").apply { mkdirs() }
    private val isTrimming = AtomicBoolean(false)

    private val memoryCache = object : LruCache<String, Bitmap>(
        ((Runtime.getRuntime().maxMemory() / 1024).toInt() / 8).coerceAtLeast(8 * 1024)
    ) {
        override fun sizeOf(key: String, value: Bitmap): Int = (value.byteCount / 1024).coerceAtLeast(1)
    }

    private fun hashKey(key: String): String {
        val digest = MessageDigest.getInstance("MD5").digest(key.toByteArray())
        return digest.joinToString("") { "%02x".format(it) }
    }

    suspend fun get(key: String): Bitmap? = withContext(Dispatchers.IO) {
        memoryCache.get(key)?.takeIf { !it.isRecycled }?.let { return@withContext it }
        val file = File(cacheDir, "${hashKey(key)}.jpg")
        if (!file.exists()) return@withContext null
        val bmp = BitmapOrientationUtil.decodeOrientedThumbnailFile(file.absolutePath, maxEdge = 420)
        if (bmp != null) memoryCache.put(key, bmp)
        bmp
    }

    private val writeCountSinceTrim = AtomicInteger(0)

    suspend fun put(key: String, bytes: ByteArray): Bitmap? = withContext(Dispatchers.IO) {
        val bmp = BitmapOrientationUtil.decodeOrientedThumbnail(bytes, maxEdge = 420) ?: return@withContext null
        memoryCache.put(key, bmp)
        try {
            val hash = hashKey(key)
            val target = File(cacheDir, "$hash.jpg")
            val tmp = File(cacheDir, "$hash.tmp.${System.nanoTime()}")
            tmp.writeBytes(bytes)
            if (!tmp.renameTo(target)) {
                target.writeBytes(bytes)
                tmp.delete()
            }
            if (writeCountSinceTrim.incrementAndGet() >= 30) {
                writeCountSinceTrim.set(0)
                trimDiskCacheIfNeeded()
            }
        } catch (_: Exception) {
        }
        bmp
    }

    private fun trimDiskCacheIfNeeded(maxBytes: Long = 120L * 1024L * 1024L, maxFiles: Int = 1500) {
        if (!isTrimming.compareAndSet(false, true)) return
        try {
            val files = cacheDir.listFiles()?.filter { it.name.endsWith(".jpg") } ?: return
            val totalSize = files.sumOf { it.length() }
            if (files.size <= maxFiles && totalSize <= maxBytes) return
            val sortedOldestFirst = files.sortedBy { it.lastModified() }
            val dropCount = (sortedOldestFirst.size / 4).coerceAtLeast(1)
            var remainingBytes = totalSize
            var remainingFiles = sortedOldestFirst.size
            for (idx in sortedOldestFirst.indices) {
                if (idx >= dropCount && remainingFiles <= maxFiles && remainingBytes <= maxBytes) break
                val f = sortedOldestFirst[idx]
                val len = f.length()
                if (f.delete()) {
                    remainingBytes -= len
                    remainingFiles--
                }
            }
        } finally {
            isTrimming.set(false)
        }
    }

    fun trimMemory() {
        memoryCache.evictAll()
    }

    fun clearAll() {
        memoryCache.evictAll()
        cacheDir.listFiles()?.forEach { it.delete() }
    }

    fun cacheSizeMb(): Float {
        val totalBytes = cacheDir.listFiles()?.sumOf { it.length() } ?: 0L
        return totalBytes / (1024f * 1024f)
    }
}
