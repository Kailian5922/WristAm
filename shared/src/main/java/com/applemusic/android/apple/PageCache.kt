package com.applemusic.android.apple

import android.content.Context
import android.util.LruCache
import com.applemusic.android.util.Logx
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest

/**
 * Stale-While-Revalidate 页面 JSON 缓存（参考 Cider PageCache，按 Wear OS 内存预算收紧）：
 * - 内存层：2MB 有界 LruCache（按 UTF-8 字节计费），支持 onTrimMemory() 瞬间释放；
 * - 磁盘层：cacheDir/page_cache/，8MB 容量上限，14 天过期，支持固定键（pinned）优先保留；
 * - 供「最近播放」「推荐电台」「资料库专辑」等页面秒开展示旧数据，后台静默刷新。
 */
object PageCache {
    private const val TAG = "PageCache"
    private const val MEMORY_LIMIT_BYTES = 2 * 1024 * 1024
    private const val DISK_LIMIT_BYTES = 8L * 1024 * 1024
    private const val MAX_AGE_MS = 14L * 24 * 60 * 60 * 1000
    private val PINNED_KEYS = setOf("recent-home", "radio-recommendations", "recent-stations")

    data class Entry(
        val key: String,
        val json: String,
        val savedAt: Long
    ) {
        fun ageMs(now: Long = System.currentTimeMillis()): Long = (now - savedAt).coerceAtLeast(0L)
        fun isFresh(ttlMs: Long, now: Long = System.currentTimeMillis()): Boolean = ageMs(now) <= ttlMs
    }

    @Volatile
    private var cacheDir: File? = null

    private val diskLock = Any()

    private val memory = object : LruCache<String, Entry>(MEMORY_LIMIT_BYTES) {
        override fun sizeOf(key: String, value: Entry): Int =
            (value.json.length * 2).coerceAtLeast(64)
    }

    fun init(context: Context) {
        val dir = File(context.applicationContext.cacheDir, "page_cache")
        if (!dir.exists()) dir.mkdirs()
        cacheDir = dir
    }

    fun get(key: String): Entry? {
        memory.get(key)?.let { cached ->
            if (cached.ageMs() <= MAX_AGE_MS) return cached
            memory.remove(key)
        }
        val dir = cacheDir ?: return null
        val file = fileFor(dir, key)
        if (!file.isFile) return null
        return synchronized(diskLock) {
            try {
                val root = JSONObject(file.readText(Charsets.UTF_8))
                val savedAt = root.optLong("savedAt", 0L)
                val payload = root.optString("json", "")
                if (payload.isEmpty() || (System.currentTimeMillis() - savedAt) > MAX_AGE_MS) {
                    file.delete()
                    return@synchronized null
                }
                val entry = Entry(key = key, json = payload, savedAt = savedAt)
                memory.put(key, entry)
                entry
            } catch (_: Throwable) {
                file.delete()
                null
            }
        }
    }

    fun put(key: String, json: String) {
        if (key.isBlank() || json.isBlank()) return
        val now = System.currentTimeMillis()
        val entry = Entry(key = key, json = json, savedAt = now)
        memory.put(key, entry)
        val dir = cacheDir ?: return
        synchronized(diskLock) {
            try {
                if (!dir.exists()) dir.mkdirs()
                val target = fileFor(dir, key)
                val tmp = File(dir, "${target.name}.tmp")
                val wrapped = JSONObject()
                    .put("key", key)
                    .put("savedAt", now)
                    .put("json", json)
                    .toString()
                tmp.writeText(wrapped, Charsets.UTF_8)
                if (!tmp.renameTo(target)) {
                    tmp.copyTo(target, overwrite = true)
                    tmp.delete()
                }
                evictDiskIfNeededLocked(dir)
            } catch (t: Throwable) {
                Logx.w(TAG, "写入页面缓存失败 ($key): ${t.message}")
            }
        }
    }

    /** 收到系统内存紧张回调时释放全部内存缓存，保留磁盘副本。 */
    fun trimMemory() {
        memory.evictAll()
    }

    /** 清空全部内存与磁盘页面缓存（登出或用户手动清理）。 */
    fun clear(): Int {
        memory.evictAll()
        val dir = cacheDir ?: return 0
        var removed = 0
        synchronized(diskLock) {
            dir.listFiles()?.forEach { f ->
                if (f.isFile && f.delete()) removed++
            }
        }
        return removed
    }

    fun diskUsageBytes(): Long {
        val dir = cacheDir ?: return 0L
        return synchronized(diskLock) {
            dir.listFiles()?.filter { it.isFile }?.sumOf { it.length() } ?: 0L
        }
    }

    private fun evictDiskIfNeededLocked(dir: File) {
        val files = dir.listFiles()?.filter { it.isFile && it.name.endsWith(".json") } ?: return
        var total = files.sumOf { it.length() }
        if (total <= DISK_LIMIT_BYTES) return
        val pinnedNames = PINNED_KEYS.mapTo(HashSet()) { fileNameFor(it) }
        val evictable = files.sortedWith(
            compareBy<File> { if (it.name in pinnedNames) 1 else 0 }
                .thenBy { it.lastModified() }
        )
        for (f in evictable) {
            if (total <= DISK_LIMIT_BYTES * 3 / 4) break
            val len = f.length()
            if (f.delete()) total -= len
        }
    }

    private fun fileFor(dir: File, key: String): File = File(dir, fileNameFor(key))

    private fun fileNameFor(key: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(key.toByteArray(Charsets.UTF_8))
            .take(12)
            .joinToString("") { "%02x".format(it) }
        return "$digest.json"
    }
}
