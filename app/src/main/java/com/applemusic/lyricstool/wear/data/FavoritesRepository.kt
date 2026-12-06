package com.applemusic.lyricstool.wear.data

import android.content.Context
import android.os.SystemClock
import com.applemusic.android.apple.MusicRepository
import com.applemusic.android.util.Logx
import com.applemusic.lyricstool.data.SongHit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap

data class FavoritesState(
    val favoritedCatalogIds: Set<String> = emptySet(),
    val pendingSongIds: Set<String> = emptySet(),
    val resolvedCatalogIds: Map<String, String> = emptyMap()
) {
    fun resolveCatalogId(song: SongHit?): String {
        if (song == null) return ""
        val direct = song.resolveFavoriteCatalogId()
        if (direct.isNotBlank()) return direct
        val clean = song.id.removePrefix("apple:").trim()
        return resolvedCatalogIds[song.id]
            ?: resolvedCatalogIds[clean]
            ?: ""
    }

    fun isFavorited(song: SongHit?): Boolean {
        val catId = resolveCatalogId(song)
        return catId.isNotBlank() && catId in favoritedCatalogIds
    }

    fun isPending(song: SongHit?): Boolean {
        val catId = resolveCatalogId(song)
        return catId.isNotBlank() && catId in pendingSongIds
    }
}

/**
 * 收藏歌曲仓库（参考 Cider `q38` + `r38` 三层精准判定机制）：
 * 1. 被动收割：监听 [com.applemusic.android.apple.AppleApi.onSongFavoritesObserved]，
 *    凡接口返回 `inFavorites` / `personalRating` 即零开销自动入库；
 * 2. 按需实时核验：切歌或显式请求时以 5 分钟 TTL 精准核验服务端最新状态（解决跨设备不同步）；
 * 3. 乐观更新 + 失败回滚：点击喜欢瞬间响应红心，写后 15 秒免疫旧列表抖动，失败自动回滚。
 */
class FavoritesRepository(
    appContext: Context,
    private val appScope: CoroutineScope
) {
    private val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val stateLock = Any()

    /** 每首目录歌曲上次经服务端观测/核验的 elapsedRealtime 时间戳。 */
    private val verifiedAtMs = ConcurrentHashMap<String, Long>()

    /** 每首目录歌曲上次由本机成功写入收藏态的时间戳（防写入后短暂 CDN 最终一致性回弹）。 */
    private val lastWriteAtMs = ConcurrentHashMap<String, Long>()

    /** 正在进行实时核验的目录歌曲 ID 集合（防止重复并发请求）。 */
    private val inFlightVerifyIds = Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())

    private val _state = MutableStateFlow(
        FavoritesState(
            favoritedCatalogIds = prefs.getStringSet(KEY_IDS, emptySet())?.toSet().orEmpty()
        )
    )
    val state: StateFlow<FavoritesState> = _state.asStateFlow()

    init {
        attachPassiveObserver()
    }

    fun attachPassiveObserver() {
        if (!MusicRepository.isInitialized()) return
        MusicRepository.api.onSongFavoritesObserved = { observed ->
            ingestObservedFavorites(observed)
        }
    }

    /** 第一层：零开销被动收割所有接口响应携带的 `inFavorites` / `personalRating` 状态。 */
    fun ingestObservedFavorites(observed: Map<String, Boolean>) {
        if (observed.isEmpty()) return
        val now = SystemClock.elapsedRealtime()
        synchronized(stateLock) {
            val current = _state.value
            val updated = LinkedHashSet(current.favoritedCatalogIds)
            var changed = false
            for ((rawId, isFav) in observed) {
                val id = rawId.removePrefix("apple:").trim()
                if (id.isBlank()) continue
                if (id in current.pendingSongIds) continue
                val lastWrite = lastWriteAtMs[id] ?: 0L
                if (lastWrite > 0L && now - lastWrite < WRITE_PROTECT_MS) continue

                verifiedAtMs[id] = now
                if (isFav) {
                    if (updated.add(id)) changed = true
                } else {
                    if (updated.remove(id)) changed = true
                }
            }
            if (changed) {
                val immutable = updated.toSet()
                prefs.edit().putStringSet(KEY_IDS, immutable).apply()
                _state.value = current.copy(favoritedCatalogIds = immutable)
            }
        }
    }

    /** 启动/登录时的全量同步（优先 `/v1/me/favorites?types=songs`，且不覆盖并发的新写入/新核验）。 */
    fun refreshFromServer() {
        attachPassiveObserver()
        if (!MusicRepository.isInitialized() || !MusicRepository.api.isAuthorized()) return
        val startedAt = SystemClock.elapsedRealtime()
        appScope.launch(Dispatchers.IO) {
            try {
                val serverIds = MusicRepository.api.getFavoriteCatalogSongIds()
                val now = SystemClock.elapsedRealtime()
                synchronized(stateLock) {
                    val current = _state.value
                    val merged = LinkedHashSet(serverIds)

                    // 保留全量同步期间本机刚刚触发的乐观写入、待处理项，或更新时间的单曲核验结果
                    val protectedIds = LinkedHashSet<String>().apply {
                        addAll(current.pendingSongIds)
                        for ((id, ts) in lastWriteAtMs) {
                            if (ts >= startedAt) add(id)
                        }
                        for ((id, ts) in verifiedAtMs) {
                            if (ts >= startedAt) add(id)
                        }
                    }
                    for (id in protectedIds) {
                        if (id in current.favoritedCatalogIds) {
                            merged.add(id)
                        } else {
                            merged.remove(id)
                        }
                    }

                    for (id in serverIds) {
                        if (id !in protectedIds) {
                            verifiedAtMs[id] = now
                        }
                    }

                    val immutable = merged.toSet()
                    prefs.edit().putStringSet(KEY_IDS, immutable).apply()
                    _state.value = current.copy(favoritedCatalogIds = immutable)
                }
            } catch (e: Exception) {
                Logx.w(TAG, "获取收藏歌曲列表失败：${e.message}")
            }
        }
    }

    /** 若歌曲只有资料库 ID（i.xxx），解析其 catalogId 并同步到 MusicRepository 与全局解析表。 */
    suspend fun ensureCatalogIdResolved(song: SongHit): String = withContext(Dispatchers.IO) {
        val currentResolved = _state.value.resolveCatalogId(song)
        if (currentResolved.isNotBlank()) return@withContext currentResolved

        val cleanId = song.id.removePrefix("apple:").trim()
        if (!cleanId.startsWith("i.") || !MusicRepository.isInitialized()) return@withContext ""
        try {
            val resolved = MusicRepository.api.librarySongCatalogId(cleanId)
            if (resolved.isNotBlank()) {
                val row = MusicRepository.findSong("apple:$cleanId")
                    ?: MusicRepository.findSong(cleanId)
                    ?: song.toSongRow()
                row.catalogId = resolved
                MusicRepository.registerTransient(listOf(row))
                recordResolvedCatalogId(cleanId, resolved)
            }
            resolved
        } catch (e: Exception) {
            Logx.w(TAG, "解析资料库歌曲 catalogId 失败 ($cleanId)：${e.message}")
            ""
        }
    }

    private fun recordResolvedCatalogId(songId: String, catalogId: String) {
        if (songId.isBlank() || catalogId.isBlank()) return
        synchronized(stateLock) {
            val current = _state.value
            if (current.resolvedCatalogIds[songId] == catalogId) return
            val nextMap = LinkedHashMap<String, String>(current.resolvedCatalogIds)
            if (nextMap.size >= MAX_RESOLVED_MAP) {
                val eldest = nextMap.keys.firstOrNull()
                if (eldest != null) nextMap.remove(eldest)
            }
            nextMap[songId] = catalogId
            _state.value = current.copy(resolvedCatalogIds = nextMap)
        }
    }

    /**
     * 第二层：切歌时按需精准核验当前歌曲的收藏态（5 分钟 TTL + 并发去重）。
     * 先让本地缓存/资料库秒出状态，若过期则后台查 Apple 官方最新 `inFavorites` 刷新 UI 与通知栏。
     */
    suspend fun verifySongFavorite(song: SongHit, force: Boolean = false) {
        attachPassiveObserver()
        if (!MusicRepository.isInitialized() || !MusicRepository.api.isAuthorized()) return
        val catalogId = ensureCatalogIdResolved(song)
        if (catalogId.isBlank()) return

        val now = SystemClock.elapsedRealtime()
        if (!force) {
            val lastChecked = verifiedAtMs[catalogId] ?: 0L
            if (lastChecked > 0L && now - lastChecked < VERIFY_TTL_MS) return
            if (catalogId in _state.value.pendingSongIds) return
        }
        if (!inFlightVerifyIds.add(catalogId)) return
        try {
            withContext(Dispatchers.IO) {
                MusicRepository.api.getCatalogSongFavoriteStates(listOf(catalogId))
            }
        } catch (e: Exception) {
            Logx.w(TAG, "单曲实时核验收藏态失败 ($catalogId)：${e.message}")
        } finally {
            inFlightVerifyIds.remove(catalogId)
        }
    }

    /** 批量核验多首目录歌曲的收藏态（自动过滤 5 分钟内已核验与进行中的 ID）。 */
    suspend fun verifyBatch(catalogIds: Collection<String>) {
        attachPassiveObserver()
        if (!MusicRepository.isInitialized() || !MusicRepository.api.isAuthorized()) return
        val now = SystemClock.elapsedRealtime()
        val pending = _state.value.pendingSongIds
        val stale = catalogIds
            .map { it.removePrefix("apple:").trim() }
            .filter { id ->
                id.isNotBlank() &&
                    !id.startsWith("i.") &&
                    id !in pending &&
                    (now - (verifiedAtMs[id] ?: 0L) >= VERIFY_TTL_MS) &&
                    inFlightVerifyIds.add(id)
            }
            .distinct()
        if (stale.isEmpty()) return
        try {
            withContext(Dispatchers.IO) {
                MusicRepository.api.getCatalogSongFavoriteStates(stale)
            }
        } catch (e: Exception) {
            Logx.w(TAG, "批量核验收藏态失败：${e.message}")
        } finally {
            stale.forEach { inFlightVerifyIds.remove(it) }
        }
    }

    /** 第三层：乐观切换收藏态 + 写后保护 + 失败自动回滚。 */
    suspend fun toggleFavorite(song: SongHit): Result<Boolean> {
        attachPassiveObserver()
        val catalogId = ensureCatalogIdResolved(song)
        if (catalogId.isBlank()) {
            return Result.failure(IllegalStateException("无法确定歌曲曲库 ID"))
        }

        val prevFav: Boolean
        val nextFav: Boolean
        synchronized(stateLock) {
            val current = _state.value
            if (catalogId in current.pendingSongIds) {
                return Result.failure(IllegalStateException("正在处理中，请稍候"))
            }
            prevFav = catalogId in current.favoritedCatalogIds
            nextFav = !prevFav
            val optimisticIds = if (nextFav) {
                current.favoritedCatalogIds + catalogId
            } else {
                current.favoritedCatalogIds - catalogId
            }
            _state.value = current.copy(
                favoritedCatalogIds = optimisticIds,
                pendingSongIds = current.pendingSongIds + catalogId
            )
        }

        return try {
            withContext(Dispatchers.IO) {
                MusicRepository.api.setCatalogSongFavorite(catalogId, nextFav)
                if (nextFav) {
                    try {
                        MusicRepository.api.addCatalogSongToLibrary(catalogId)
                    } catch (_: Exception) {
                    }
                }
            }
            val now = SystemClock.elapsedRealtime()
            synchronized(stateLock) {
                verifiedAtMs[catalogId] = now
                lastWriteAtMs[catalogId] = now
                val current = _state.value
                val finalIds = if (nextFav) {
                    current.favoritedCatalogIds + catalogId
                } else {
                    current.favoritedCatalogIds - catalogId
                }
                prefs.edit().putStringSet(KEY_IDS, finalIds).apply()
                _state.value = current.copy(
                    favoritedCatalogIds = finalIds,
                    pendingSongIds = current.pendingSongIds - catalogId
                )
            }
            Result.success(nextFav)
        } catch (e: Exception) {
            synchronized(stateLock) {
                val current = _state.value
                val rolledBack = if (prevFav) {
                    current.favoritedCatalogIds + catalogId
                } else {
                    current.favoritedCatalogIds - catalogId
                }
                _state.value = current.copy(
                    favoritedCatalogIds = rolledBack,
                    pendingSongIds = current.pendingSongIds - catalogId
                )
            }
            Result.failure(e)
        }
    }

    fun clearForLogout() {
        synchronized(stateLock) {
            verifiedAtMs.clear()
            lastWriteAtMs.clear()
            inFlightVerifyIds.clear()
            prefs.edit().clear().apply()
            _state.value = FavoritesState()
        }
    }

    private companion object {
        const val TAG = "FavoritesRepository"
        const val PREFS_NAME = "favorite_songs_cache"
        const val KEY_IDS = "song_ids"
        const val VERIFY_TTL_MS = 5 * 60 * 1000L
        const val WRITE_PROTECT_MS = 15 * 1000L
        const val MAX_RESOLVED_MAP = 256
    }
}
