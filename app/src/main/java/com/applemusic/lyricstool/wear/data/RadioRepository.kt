package com.applemusic.lyricstool.wear.data

import android.content.Context
import com.applemusic.android.apple.MusicRepository
import com.applemusic.android.apple.PageCache
import com.applemusic.android.apple.ShelfItem
import com.applemusic.android.util.Logx
import com.applemusic.lyricstool.wear.WearRadioPlayback
import com.applemusic.lyricstool.wear.startWearRadio
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import org.json.JSONObject

data class PresetStation(
    val id: String,
    val title: String,
    val subtitle: String
)

data class RadioRecommendationsState(
    val recentStations: List<ShelfItem> = emptyList(),
    val stations: List<ShelfItem> = emptyList(),
    val loading: Boolean = false,
    val loadedOnce: Boolean = false
)

class RadioRepository(
    private val appContext: Context
) {
    val activeStationIdFlow: StateFlow<String> = WearRadioPlayback.activeStationIdFlow

    private val _recommendations = MutableStateFlow(RadioRecommendationsState())
    val recommendations: StateFlow<RadioRecommendationsState> = _recommendations.asStateFlow()

    val presetStations: List<PresetStation> = CorePresetStations

    suspend fun loadRecommendations(force: Boolean = false) {
        val current = _recommendations.value
        if (!force && (current.loading || current.loadedOnce)) return
        if (!MusicRepository.isInitialized() || !MusicRepository.api.isAuthorized()) return

        // Stale-While-Revalidate：秒开上次缓存的电台推荐与最近电台
        if (!current.loadedOnce) {
            PageCache.get(CACHE_KEY)?.let { cached ->
                runCatching {
                    val root = JSONObject(cached.json)
                    val rec = RecentRepository.decodeShelfItems(root.optJSONArray("recommended"))
                    val recent = RecentRepository.decodeShelfItems(root.optJSONArray("recent"))
                    if (rec.isNotEmpty() || recent.isNotEmpty()) {
                        _recommendations.value = RadioRecommendationsState(
                            recentStations = recent,
                            stations = rec,
                            loading = !cached.isFresh(FRESH_TTL_MS),
                            loadedOnce = true
                        )
                        if (!force && cached.isFresh(FRESH_TTL_MS)) return
                    }
                }
            }
        }

        _recommendations.value = _recommendations.value.copy(loading = true)
        try {
            val (recentItems, recItems) = withContext(Dispatchers.IO) {
                val api = MusicRepository.api
                val recent = runCatching { api.getRecentRadioStations(12) }.getOrDefault(emptyList())
                val shelves = runCatching { api.getRecommendations() }.getOrDefault(emptyList())
                val stationShelves = api.stationsFrom(shelves)
                val out = ArrayList<ShelfItem>()
                val seen = HashSet<String>()
                for (shelf in stationShelves) {
                    for (item in shelf.items) {
                        if (item.isStation && seen.add(item.id)) {
                            out.add(item)
                        }
                    }
                }
                recent to out
            }
            if (recentItems.isNotEmpty() || recItems.isNotEmpty()) {
                val payload = JSONObject()
                    .put("recent", RecentRepository.encodeShelfItems(recentItems))
                    .put("recommended", RecentRepository.encodeShelfItems(recItems))
                    .toString()
                PageCache.put(CACHE_KEY, payload)
            }
            _recommendations.value = RadioRecommendationsState(
                recentStations = recentItems,
                stations = recItems,
                loading = false,
                loadedOnce = true
            )
        } catch (ce: CancellationException) {
            _recommendations.value = _recommendations.value.copy(loading = false)
            throw ce
        } catch (e: Exception) {
            Logx.w(TAG, "拉取推荐电台失败：${e.message}")
            _recommendations.value = _recommendations.value.copy(
                loading = false,
                loadedOnce = true
            )
        }
    }

    suspend fun startStation(stationId: String): Result<Int> {
        return try {
            val batch = startWearRadio(appContext, MusicRepository.api, stationId)
            Result.success(batch.rows.size)
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /** 以任意歌曲为种子创建 Apple Music 个性化电台并立即起播。 */
    suspend fun startRadioFromSong(songId: String, catalogId: String): Result<Int> {
        return try {
            if (!MusicRepository.isInitialized() || !MusicRepository.api.isAuthorized()) {
                return Result.failure(IllegalStateException("请先登录 Apple Music"))
            }
            val stationId = withContext(Dispatchers.IO) {
                val api = MusicRepository.api
                val cleanCat = catalogId.trim().ifBlank {
                    val bare = songId.removePrefix("apple:").trim()
                    if (bare.startsWith("i.")) api.librarySongCatalogId(bare) else bare
                }
                if (cleanCat.isBlank()) error("无法解析该歌曲的目录 ID")
                api.getItemStation("songs", cleanCat)
                    ?: error("Apple Music 暂不支持以此歌曲创建电台")
            }
            startStation(stationId)
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /** 以目录艺人为种子创建 Apple Music 艺人专属电台并立即起播。 */
    suspend fun startRadioFromArtist(artistId: String): Result<Int> {
        return try {
            if (!MusicRepository.isInitialized() || !MusicRepository.api.isAuthorized()) {
                return Result.failure(IllegalStateException("请先登录 Apple Music"))
            }
            val cleanId = artistId.trim()
            if (cleanId.isBlank()) {
                return Result.failure(IllegalArgumentException("缺少艺人 ID"))
            }
            val stationId = withContext(Dispatchers.IO) {
                MusicRepository.api.getItemStation("artists", cleanId)
                    ?: error("Apple Music 暂不支持为该歌手创建电台")
            }
            startStation(stationId)
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    companion object {
        private const val TAG = "RadioRepository"
        private const val CACHE_KEY = "radio-recommendations"
        private const val FRESH_TTL_MS = 5 * 60 * 1000L

        val CorePresetStations = listOf(
            PresetStation("ra.u-personal", "我的个性电台", "根据你的音乐喜好量身定制"),
            PresetStation("ra.u-discovery", "新发现电台", "探索未曾听过的宝藏新歌"),
            PresetStation("ra.985499298", "华语流行电台", "经典与当红华语流行热歌"),
            PresetStation("ra.985499304", "粤语流行电台", "经典金曲与新生代粤语流行"),
            PresetStation("ra.985484166", "Apple Music 1", "全球旗舰流行音乐电台"),
            PresetStation("ra.1466858884", "Apple Music Hits", "80/90/00年代经典热门"),
            PresetStation("ra.1466858885", "Apple Music Country", "经典与现代乡村音乐"),
            PresetStation("ra.985499285", "轻松放松电台", "放空心绪，伴你惬意放松"),
            PresetStation("ra.985499278", "经典老歌电台", "跨越时代的黄金时代旋律"),
            PresetStation("ra.985499280", "运动能量电台", "律动节拍，为运动注入能量")
        )
    }
}
