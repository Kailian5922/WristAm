package com.applemusic.lyricstool.wear.data

import com.applemusic.android.apple.AppleAlbum
import com.applemusic.android.apple.AppleLibrarySync
import com.applemusic.android.apple.MusicRepository
import com.applemusic.android.apple.PageCache
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import kotlin.coroutines.resume

data class LibraryState(
    val songs: List<AppleLibrarySync.SongRow> = emptyList(),
    val playlists: List<AppleLibrarySync.PlaylistRow> = emptyList(),
    val syncing: Boolean = false,
    val syncNote: String = "",
    val syncPercent: Int = 0
)

class LibraryRepository {

    private val _state = MutableStateFlow(snapshot())
    val state: StateFlow<LibraryState> = _state.asStateFlow()

    private val repoListener: () -> Unit = {
        _state.value = snapshot()
    }

    init {
        MusicRepository.addListener(repoListener)
    }

    private fun snapshot(): LibraryState {
        if (!MusicRepository.isInitialized()) return LibraryState()
        return LibraryState(
            songs = MusicRepository.allSongs(),
            playlists = MusicRepository.allPlaylists(),
            syncing = MusicRepository.syncing,
            syncNote = MusicRepository.syncNote,
            syncPercent = MusicRepository.syncPercent
        )
    }

    fun refreshSnapshot() {
        _state.value = snapshot()
    }

    suspend fun syncAll(force: Boolean = false): Pair<Boolean, String> = suspendCancellableCoroutine { cont ->
        if (!MusicRepository.isInitialized()) {
            cont.resume(false to "资料库尚未初始化")
            return@suspendCancellableCoroutine
        }
        _state.value = _state.value.copy(syncing = true)
        MusicRepository.syncAll(force = force) { ok, msg ->
            _state.value = snapshot()
            if (cont.isActive) {
                cont.resume(ok to msg)
            }
        }
    }

    fun getPlaylistById(playlistId: String): AppleLibrarySync.PlaylistRow? =
        if (MusicRepository.isInitialized()) MusicRepository.playlistById(playlistId) else null

    suspend fun loadPlaylistTracks(playlistId: String): Result<List<AppleLibrarySync.SongRow>> =
        withContext(Dispatchers.IO) {
            runCatching {
                val local = MusicRepository.playlistSongs(playlistId)
                if (local.isNotEmpty()) {
                    local
                } else {
                    MusicRepository.loadPlaylistTracks(playlistId)
                }
            }
        }

    /** 读取本地已同步曲库聚合的专辑（离线秒开兜底）。 */
    fun localAggregatedAlbums(): List<AppleAlbum> {
        if (!MusicRepository.isInitialized()) return emptyList()
        return MusicRepository.albumList.map { agg ->
            AppleAlbum(
                id = "",
                name = agg.name,
                artistName = agg.artist,
                artworkUrl = agg.coverUrl,
                trackCount = agg.trackCount,
                year = agg.year,
                isLibrary = true
            )
        }
    }

    /** 读取缓存的在线资料库专辑（SWR）。 */
    fun cachedOnlineLibraryAlbums(): List<AppleAlbum>? {
        val entry = PageCache.get(LIBRARY_ALBUMS_CACHE_KEY) ?: return null
        return runCatching { decodeAlbums(entry.json) }.getOrNull()?.takeIf { it.isNotEmpty() }
    }

    /** 拉取 Apple Music 在线资料库专辑（含按添加时间倒序与 catalogId 关联）。 */
    suspend fun fetchOnlineLibraryAlbums(): Result<List<AppleAlbum>> = withContext(Dispatchers.IO) {
        runCatching {
            if (!MusicRepository.isInitialized() || !MusicRepository.api.isAuthorized()) {
                return@runCatching localAggregatedAlbums()
            }
            val api = MusicRepository.api
            val all = ArrayList<AppleAlbum>()
            var offset = 0
            var guard = 0
            while (guard < 8) {
                val page = api.getLibraryAlbums(limit = 50, offset = offset)
                all.addAll(page.items)
                offset += page.items.size
                if (page.next.isBlank() || page.items.size < 50) break
                guard++
            }
            if (all.isNotEmpty()) {
                PageCache.put(LIBRARY_ALBUMS_CACHE_KEY, encodeAlbums(all))
                all
            } else {
                localAggregatedAlbums()
            }
        }
    }

    private fun encodeAlbums(albums: List<AppleAlbum>): String {
        val arr = JSONArray()
        for (a in albums) {
            arr.put(
                JSONObject()
                    .put("id", a.id)
                    .put("catalogId", a.catalogId)
                    .put("name", a.name)
                    .put("artistName", a.artistName)
                    .put("artistId", a.artistId)
                    .put("artworkUrl", a.artworkUrl)
                    .put("trackCount", a.trackCount)
                    .put("year", a.year)
                    .put("isLibrary", a.isLibrary)
                    .put("catalogStorefront", a.catalogStorefront)
            )
        }
        return arr.toString()
    }

    private fun decodeAlbums(json: String): List<AppleAlbum> {
        val arr = JSONArray(json)
        val out = ArrayList<AppleAlbum>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            out.add(
                AppleAlbum(
                    id = o.optString("id", ""),
                    catalogId = o.optString("catalogId", ""),
                    name = o.optString("name", ""),
                    artistName = o.optString("artistName", ""),
                    artistId = o.optString("artistId", ""),
                    artworkUrl = o.optString("artworkUrl", ""),
                    trackCount = o.optInt("trackCount", 0),
                    year = o.optInt("year", 0),
                    isLibrary = o.optBoolean("isLibrary", true),
                    catalogStorefront = o.optString("catalogStorefront", "")
                )
            )
        }
        return out
    }

    private companion object {
        const val LIBRARY_ALBUMS_CACHE_KEY = "library-albums"
    }
}
