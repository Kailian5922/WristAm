package com.applemusic.lyricstool.wear.data

import com.applemusic.android.apple.AppleLibrarySync
import com.applemusic.android.apple.AppleSong
import com.applemusic.android.apple.MusicRepository
import com.applemusic.android.apple.PageCache
import com.applemusic.android.apple.ShelfItem
import com.applemusic.android.util.Logx
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

data class RecentHomeState(
    val pins: List<ShelfItem> = emptyList(),
    val recentTracks: List<AppleLibrarySync.SongRow> = emptyList(),
    val recentlyPlayed: List<ShelfItem> = emptyList(),
    val recentlyAdded: List<ShelfItem> = emptyList(),
    val loading: Boolean = false,
    val loadedOnce: Boolean = false,
    val errorMessage: String? = null
)

/**
 * 「最近播放 & 置顶 & 最近添加」仓库（Stale-While-Revalidate + PageCache）：
 * - 打开页面先秒显磁盘/内存缓存，后台静默并发刷新 Apple Music 最新记录；
 * - 配合 PlayActivityManager 上报，形成手表听歌 -> 最近播放实时同步闭环。
 */
class RecentRepository {
    private val _state = MutableStateFlow(RecentHomeState())
    val state: StateFlow<RecentHomeState> = _state.asStateFlow()

    suspend fun load(force: Boolean = false) {
        if (!MusicRepository.isInitialized() || !MusicRepository.api.isAuthorized()) return
        val cur = _state.value
        if (!force && cur.loading) return

        // 1) Stale-While-Revalidate：首次打开立即展示缓存内容
        if (!cur.loadedOnce) {
            PageCache.get(CACHE_KEY)?.let { cached ->
                decodeState(cached.json)?.let { decoded ->
                    _state.value = decoded.copy(loading = true, loadedOnce = true)
                    if (!force && cached.isFresh(FRESH_TTL_MS)) {
                        _state.value = decoded.copy(loading = false, loadedOnce = true)
                        return
                    }
                }
            }
        }

        _state.value = _state.value.copy(loading = true, errorMessage = null)
        try {
            val fresh = withContext(Dispatchers.IO) {
                val api = MusicRepository.api
                val pins = runCatching { api.getLibraryPins() }.getOrDefault(emptyList())
                val tracks = runCatching { api.getRecentlyPlayedTracks(20) }
                    .getOrDefault(emptyList())
                    .map { AppleLibrarySync.toRow(it).also { r -> r.isLibrary = false } }
                val played = runCatching { api.getRecentlyPlayed(20) }.getOrDefault(emptyList())
                val added = runCatching { api.getRecentlyAdded(20, 0) }.getOrDefault(emptyList())
                RecentHomeState(
                    pins = pins,
                    recentTracks = tracks,
                    recentlyPlayed = played,
                    recentlyAdded = added,
                    loading = false,
                    loadedOnce = true,
                    errorMessage = null
                )
            }
            if (fresh.pins.isNotEmpty() || fresh.recentTracks.isNotEmpty() ||
                fresh.recentlyPlayed.isNotEmpty() || fresh.recentlyAdded.isNotEmpty()
            ) {
                PageCache.put(CACHE_KEY, encodeState(fresh))
                _state.value = fresh
            } else {
                _state.value = _state.value.copy(loading = false, loadedOnce = true)
            }
        } catch (ce: CancellationException) {
            _state.value = _state.value.copy(loading = false)
            throw ce
        } catch (e: Exception) {
            Logx.w(TAG, "刷新最近播放失败：${e.message}")
            _state.value = _state.value.copy(
                loading = false,
                loadedOnce = true,
                errorMessage = if (_state.value.recentTracks.isEmpty() && _state.value.recentlyPlayed.isEmpty()) {
                    e.message ?: "加载失败"
                } else {
                    null
                }
            )
        }
    }

    private fun encodeState(st: RecentHomeState): String {
        val root = JSONObject()
        root.put("pins", encodeShelfItems(st.pins))
        root.put("recentlyPlayed", encodeShelfItems(st.recentlyPlayed))
        root.put("recentlyAdded", encodeShelfItems(st.recentlyAdded))
        val tracksArr = JSONArray()
        for (t in st.recentTracks) tracksArr.put(t.toJson())
        root.put("recentTracks", tracksArr)
        return root.toString()
    }

    private fun decodeState(json: String): RecentHomeState? {
        return try {
            val root = JSONObject(json)
            val tracksArr = root.optJSONArray("recentTracks") ?: JSONArray()
            val tracks = ArrayList<AppleLibrarySync.SongRow>(tracksArr.length())
            for (i in 0 until tracksArr.length()) {
                tracksArr.optJSONObject(i)?.let { tracks.add(AppleLibrarySync.SongRow.fromJson(it)) }
            }
            RecentHomeState(
                pins = decodeShelfItems(root.optJSONArray("pins")),
                recentTracks = tracks,
                recentlyPlayed = decodeShelfItems(root.optJSONArray("recentlyPlayed")),
                recentlyAdded = decodeShelfItems(root.optJSONArray("recentlyAdded")),
                loading = false,
                loadedOnce = true
            )
        } catch (_: Throwable) {
            null
        }
    }

    companion object {
        private const val TAG = "RecentRepository"
        private const val CACHE_KEY = "recent-home"
        private const val FRESH_TTL_MS = 2 * 60 * 1000L

        internal fun encodeShelfItems(items: List<ShelfItem>): JSONArray {
            val arr = JSONArray()
            for (it in items) {
                arr.put(
                    JSONObject()
                        .put("id", it.id)
                        .put("type", it.type)
                        .put("title", it.title)
                        .put("subtitle", it.subtitle)
                        .put("artwork", it.artwork)
                        .put("catalogId", it.catalogId)
                        .put("relatedCatalogId", it.relatedCatalogId)
                        .put("songLike", it.songLike)
                        .put("creator", it.creator)
                        .put("trackCount", it.trackCount)
                        .put("catalogStorefront", it.catalogStorefront)
                )
            }
            return arr
        }

        internal fun decodeShelfItems(arr: JSONArray?): List<ShelfItem> {
            if (arr == null) return emptyList()
            val out = ArrayList<ShelfItem>(arr.length())
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                out.add(
                    ShelfItem(
                        id = o.optString("id", ""),
                        type = o.optString("type", ""),
                        title = o.optString("title", ""),
                        subtitle = o.optString("subtitle", ""),
                        artwork = o.optString("artwork", ""),
                        catalogId = o.optString("catalogId", ""),
                        songLike = o.optBoolean("songLike", false),
                        relatedCatalogId = o.optString("relatedCatalogId", ""),
                        creator = o.optString("creator", ""),
                        trackCount = o.optInt("trackCount", 0),
                        catalogStorefront = o.optString("catalogStorefront", "")
                    )
                )
            }
            return out
        }
    }
}
