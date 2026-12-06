package com.applemusic.android.apple

import com.applemusic.android.util.Logx
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/**
 * WebPlayback 资产 30 分钟预热缓存（参考 Cider PlaybackUrlCache）：
 * - 32 条有界 LRU，单条 TTL 30 分钟；
 * - single-flight 并发合并：同一首歌同时请求时共享同一个 CompletableFuture，避免重复打 Apple 播放接口；
 * - 切歌时后台静默预热队列后 1~3 首，实现近乎 0 延迟切歌。
 */
object WebPlaybackCache {
    private const val TAG = "WebPlaybackCache"
    private const val MAX_ENTRIES = 32
    private const val TTL_MS = 30L * 60 * 1000

    private data class CachedEntry(
        val info: WebPlaybackInfo,
        val fetchedAtMs: Long
    )

    private val lock = Any()
    private val cache = object : LinkedHashMap<String, CachedEntry>(MAX_ENTRIES, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CachedEntry>?): Boolean =
            size > MAX_ENTRIES
    }
    private val inflight = ConcurrentHashMap<String, CompletableFuture<WebPlaybackInfo>>()

    private val warmExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "webplayback-warm").apply { isDaemon = true }
    }

    private fun cacheKey(songId: String, isLibrary: Boolean): String =
        "${if (isLibrary) "lib" else "cat"}:$songId"

    /** 返回未过期的缓存条目；未命中返回 null。 */
    fun peek(songId: String, isLibrary: Boolean): WebPlaybackInfo? {
        val key = cacheKey(songId, isLibrary)
        synchronized(lock) {
            val entry = cache[key] ?: return null
            if (System.currentTimeMillis() - entry.fetchedAtMs > TTL_MS) {
                cache.remove(key)
                return null
            }
            return entry.info
        }
    }

    /** 写入或更新缓存。 */
    fun put(songId: String, isLibrary: Boolean, info: WebPlaybackInfo) {
        if (info.assets.isEmpty()) return
        val key = cacheKey(songId, isLibrary)
        synchronized(lock) {
            cache[key] = CachedEntry(info, System.currentTimeMillis())
        }
    }

    /** 使某首歌的播放资产缓存失效（例如 CDN URL 过期返回 403 时）。 */
    fun invalidate(songId: String) {
        synchronized(lock) {
            cache.remove(cacheKey(songId, true))
            cache.remove(cacheKey(songId, false))
        }
    }

    /** 清空全部缓存（登出或内存紧张）。 */
    fun clear() {
        synchronized(lock) {
            cache.clear()
        }
    }

    /**
     * 获取 WebPlaybackInfo（命中 30 分钟缓存直接返回，否则 single-flight 拉取并自动回退 catalogId）。
     */
    fun resolve(
        api: AppleApi,
        songId: String,
        isLibrary: Boolean,
        forceRefresh: Boolean = false
    ): WebPlaybackInfo {
        if (!forceRefresh) {
            peek(songId, isLibrary)?.let { return it }
        }
        val key = cacheKey(songId, isLibrary)
        val newFuture = CompletableFuture<WebPlaybackInfo>()
        val existing = inflight.putIfAbsent(key, newFuture)
        if (existing != null) {
            return existing.get()
        }
        try {
            val resolved = fetchWithFallback(api, songId, isLibrary)
            put(songId, isLibrary, resolved)
            newFuture.complete(resolved)
            return resolved
        } catch (t: Throwable) {
            newFuture.completeExceptionally(t)
            throw t
        } finally {
            inflight.remove(key, newFuture)
        }
    }

    /** 后台静默预热一首歌的 WebPlayback 资产（异常静默吸收，绝不干扰主播放）。 */
    fun warmAsync(api: AppleApi, songId: String, isLibrary: Boolean) {
        if (songId.isBlank() || peek(songId, isLibrary) != null) return
        val key = cacheKey(songId, isLibrary)
        if (inflight.containsKey(key)) return
        warmExecutor.execute {
            try {
                if (peek(songId, isLibrary) != null) return@execute
                resolve(api, songId, isLibrary, forceRefresh = false)
                Logx.i(TAG, "预热 WebPlayback 完成：$songId")
            } catch (t: Throwable) {
                Logx.w(TAG, "预热 WebPlayback 跳过 $songId: ${t.message}")
            }
        }
    }

    private fun fetchWithFallback(api: AppleApi, songId: String, isLibrary: Boolean): WebPlaybackInfo {
        return try {
            api.getWebPlayback(songId, isLibrary)
        } catch (firstErr: Throwable) {
            val altId = if (isLibrary) api.librarySongCatalogId(songId) else ""
            if (altId.isNotEmpty() && altId != songId) {
                Logx.w(TAG, "webPlayback($songId) 失败，回落 catalogId=$altId: ${firstErr.message}")
                api.getWebPlayback(altId, false)
            } else if (!isLibrary) {
                val libId = MusicRepository.findSong(songId)?.takeIf { it.isLibrary }?.appleId
                    ?.takeIf { it.startsWith("i.") }
                if (!libId.isNullOrEmpty()) {
                    Logx.w(TAG, "webPlayback($songId) 失败，回落 libraryId=$libId: ${firstErr.message}")
                    api.getWebPlayback(libId, true)
                } else {
                    throw firstErr
                }
            } else {
                throw firstErr
            }
        }
    }
}
