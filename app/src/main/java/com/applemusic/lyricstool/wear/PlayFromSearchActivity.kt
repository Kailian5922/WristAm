package com.applemusic.lyricstool.wear

import android.app.Activity
import android.app.SearchManager
import android.content.Intent
import android.os.Bundle
import android.provider.MediaStore
import android.widget.Toast
import com.applemusic.android.apple.AppleLibrarySync
import com.applemusic.android.apple.MusicRepository
import com.applemusic.android.apple.PlayActivityManager
import com.applemusic.android.player.PlaybackEngine
import com.applemusic.android.util.Logx
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Wear OS 语音点歌入口（参考 Cider PlayFromSearchActivity）：
 * - 响应 Google Assistant / 语音助手发出的 `android.media.action.MEDIA_PLAY_FROM_SEARCH`；
 * - 解析 `EXTRA_MEDIA_FOCUS`（艺人 / 专辑 / 单曲 / 歌单 / 自由语句），结合本地资料库与 Apple 目录搜索自动起播；
 * - 透明无历史 Activity，触发播放后立即跳转至主播放器并自动结束。
 */
class PlayFromSearchActivity : Activity() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        handleVoiceIntent(intent)
    }

    private fun handleVoiceIntent(intent: Intent?) {
        val query = intent?.getStringExtra(SearchManager.QUERY).orEmpty().trim()
        val focus = intent?.getStringExtra(MediaStore.EXTRA_MEDIA_FOCUS).orEmpty()
        val artistExtra = intent?.getStringExtra(MediaStore.EXTRA_MEDIA_ARTIST).orEmpty().trim()
        val albumExtra = intent?.getStringExtra(MediaStore.EXTRA_MEDIA_ALBUM).orEmpty().trim()
        val titleExtra = intent?.getStringExtra(MediaStore.EXTRA_MEDIA_TITLE).orEmpty().trim()
        val playlistExtra = intent?.getStringExtra(MediaStore.EXTRA_MEDIA_PLAYLIST).orEmpty().trim()

        val effectiveQuery = when {
            titleExtra.isNotBlank() && artistExtra.isNotBlank() -> "$titleExtra $artistExtra"
            titleExtra.isNotBlank() -> titleExtra
            albumExtra.isNotBlank() -> albumExtra
            artistExtra.isNotBlank() -> artistExtra
            playlistExtra.isNotBlank() -> playlistExtra
            else -> query
        }

        val app = applicationContext as? WristAmApplication
        if (app == null || app.startupError != null) {
            finish()
            return
        }

        if (!MusicRepository.isInitialized() || !MusicRepository.api.isAuthorized()) {
            Toast.makeText(this, "请先在 WristAm 登录 Apple Music", Toast.LENGTH_SHORT).show()
            openPlayerActivity()
            finish()
            return
        }

        // 无查询词时直接恢复播放或开启个性电台
        if (effectiveQuery.isBlank()) {
            val hasQueue = PlaybackEngine.queueSnapshot().isNotEmpty()
            if (hasQueue) {
                PlaybackEngine.playOrResume()
            } else {
                scope.launch {
                    runCatching { startWearRadio(applicationContext, MusicRepository.api, "ra.u-personal") }
                }
            }
            openPlayerActivity()
            finish()
            return
        }

        Logx.i(TAG, "收到语音点歌: query='$effectiveQuery' focus='$focus'")
        Toast.makeText(this, "正在搜索：$effectiveQuery", Toast.LENGTH_SHORT).show()

        scope.launch {
            val resultMsg = resolveAndPlay(
                query = effectiveQuery,
                focus = focus,
                artist = artistExtra,
                album = albumExtra,
                playlist = playlistExtra
            )
            withContext(Dispatchers.Main) {
                if (resultMsg != null) {
                    Toast.makeText(applicationContext, resultMsg, Toast.LENGTH_SHORT).show()
                }
                openPlayerActivity()
                finish()
            }
        }
    }

    private fun resolveAndPlay(
        query: String,
        focus: String,
        artist: String,
        album: String,
        playlist: String
    ): String? {
        return try {
            val api = MusicRepository.api

            // 1) 歌单优先查本地资料库歌单
            if (focus.contains("playlist", ignoreCase = true) || playlist.isNotBlank()) {
                val target = playlist.ifBlank { query }
                val localPl = MusicRepository.allPlaylists().firstOrNull {
                    it.name.contains(target, ignoreCase = true)
                }
                if (localPl != null) {
                    val tracks = MusicRepository.playlistSongs(localPl.id)
                        .ifEmpty { runCatching { MusicRepository.loadPlaylistTracks(localPl.id) }.getOrDefault(emptyList()) }
                    if (tracks.isNotEmpty()) {
                        startQueue(
                            tracks,
                            PlayActivityManager.PlayContext("playlist", localPl.id, localPl.name)
                        )
                        return "正在播放歌单：${localPl.name}"
                    }
                }
            }

            // 2) 专辑优先尝试加载整张专辑
            if (focus.contains("album", ignoreCase = true) && album.isNotBlank()) {
                val res = api.search(query, 8)
                val hitAlbum = res.albums.firstOrNull()
                if (hitAlbum != null && hitAlbum.id.isNotBlank()) {
                    val detail = api.getCatalogAlbumDetail(hitAlbum.id, hitAlbum.catalogStorefront)
                    if (detail.tracks.isNotEmpty()) {
                        val rows = detail.tracks.map { AppleLibrarySync.toRow(it).also { r -> r.isLibrary = false } }
                        startQueue(
                            rows,
                            PlayActivityManager.PlayContext("album", detail.album.id, detail.album.name)
                        )
                        return "正在播放专辑：${detail.album.name}"
                    }
                }
            }

            // 3) 艺人优先拉取热门歌曲
            if (focus.contains("artist", ignoreCase = true) && artist.isNotBlank()) {
                val artists = api.resolveExactArtists(artist, maxResults = 1)
                val firstArtist = artists.firstOrNull()
                if (firstArtist != null && api.isCatalogArtistId(firstArtist.id)) {
                    val topSongs = api.getCatalogArtistTopSongs(firstArtist.id, limit = 15)
                    if (topSongs.isNotEmpty()) {
                        val rows = topSongs.map { AppleLibrarySync.toRow(it).also { r -> r.isLibrary = false } }
                        startQueue(
                            rows,
                            PlayActivityManager.PlayContext("artist", firstArtist.id, firstArtist.name)
                        )
                        return "正在播放：${firstArtist.name}"
                    }
                }
            }

            // 4) 通用点歌：优先在线目录搜索，无网/异常时回落本地资料库
            val online = runCatching { api.search(query, 10) }.getOrNull()
            if (online != null && online.songs.isNotEmpty()) {
                val rows = online.songs.map { AppleLibrarySync.toRow(it).also { r -> r.isLibrary = false } }
                startQueue(rows, PlayActivityManager.PlayContext("search", "", query))
                return "正在播放：${rows.first().title}"
            }

            val local = MusicRepository.searchLocal(query)
            if (local.songs.isNotEmpty()) {
                val rows = local.songs.map { AppleLibrarySync.toRow(it) }
                startQueue(rows, PlayActivityManager.PlayContext("library", "", query))
                return "正在播放资料库：${rows.first().title}"
            }

            "未找到与“$query”匹配的音乐"
        } catch (t: Throwable) {
            Logx.w(TAG, "语音点歌失败：${t.message}")
            "语音点歌失败：${t.message ?: "网络异常"}"
        }
    }

    private fun startQueue(
        rows: List<AppleLibrarySync.SongRow>,
        context: PlayActivityManager.PlayContext
    ) {
        WearRadioPlayback.stop(applicationContext)
        MusicRepository.registerTransient(rows)
        PlaybackEngine.playQueue(rows.map { it.uri }, 0, context)
    }

    private fun openPlayerActivity() {
        val intent = Intent(this, WearLyricsActivity::class.java).apply {
            action = PlaybackEngine.ACTION_OPEN_NOW_PLAYING
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        startActivity(intent)
    }

    companion object {
        private const val TAG = "PlayFromSearch"
    }
}
