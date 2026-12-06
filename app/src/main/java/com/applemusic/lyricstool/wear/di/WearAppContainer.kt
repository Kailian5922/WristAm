package com.applemusic.lyricstool.wear.di

import android.content.Context
import com.applemusic.android.apple.MusicRepository
import com.applemusic.android.player.PlaybackEngine
import com.applemusic.lyricstool.data.AppleLyricsClient
import com.applemusic.lyricstool.data.LyricsCache
import com.applemusic.lyricstool.data.QQMusicLyricsClient
import com.applemusic.lyricstool.wear.EncryptedTokenStore
import com.applemusic.lyricstool.wear.WearAppleApiTokenStore
import com.applemusic.lyricstool.wear.WearMusicService
import com.applemusic.lyricstool.wear.data.AlbumRepository
import com.applemusic.lyricstool.wear.data.ArtistRepository
import com.applemusic.lyricstool.wear.data.AuthRepository
import com.applemusic.lyricstool.wear.data.DownloadRepository
import com.applemusic.lyricstool.wear.data.FavoritesRepository
import com.applemusic.lyricstool.wear.data.LibraryRepository
import com.applemusic.lyricstool.wear.data.LyricsRepository
import com.applemusic.lyricstool.wear.data.PlaybackRepository
import com.applemusic.lyricstool.wear.data.RadioRepository
import com.applemusic.lyricstool.wear.data.RecentRepository
import com.applemusic.lyricstool.wear.data.SearchHistoryStore
import com.applemusic.lyricstool.wear.data.SleepTimerRepository
import com.applemusic.lyricstool.wear.data.toSongHit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * 轻量级手写依赖注入容器（Application 生命周期单例）：
 * 统一装配安全存储、网络客户端与全部数据仓库，并桥接 MediaSession 快捷控制命令。
 */
class WearAppContainer(context: Context) {
    val appContext: Context = context.applicationContext
    val appScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    val tokenStore: EncryptedTokenStore = EncryptedTokenStore(appContext)
    val appleLyricsClient: AppleLyricsClient = AppleLyricsClient(appContext, tokenStore)
    val qqMusicClient: QQMusicLyricsClient = QQMusicLyricsClient()
    val lyricsCache: LyricsCache = LyricsCache(appContext)

    init {
        if (!MusicRepository.isInitialized()) {
            MusicRepository.init(
                appContext,
                WearAppleApiTokenStore(appContext, tokenStore)
            )
        }
        // 仅在存在有效令牌时同步，绝不用空串覆写以保护 KEY_TRANSFER_ERROR
        val savedToken = appleLyricsClient.userToken
        if (savedToken.length >= EncryptedTokenStore.MIN_TOKEN_LENGTH) {
            try {
                MusicRepository.api.persist(savedToken)
            } catch (_: Exception) {
            }
        }
        PlaybackEngine.init(appContext, WearMusicService::class.java)
    }

    val favoritesRepository: FavoritesRepository = FavoritesRepository(appContext, appScope)
    val artistRepository: ArtistRepository = ArtistRepository()
    val searchHistoryStore: SearchHistoryStore = SearchHistoryStore(appContext)
    val authRepository: AuthRepository = AuthRepository(
        appContext = appContext,
        appScope = appScope,
        tokenStore = tokenStore,
        lyricsClient = appleLyricsClient,
        favoritesRepository = favoritesRepository,
        onLogoutCleanup = {
            artistRepository.clearCache()
            searchHistoryStore.clear()
        }
    )
    val lyricsRepository: LyricsRepository = LyricsRepository(
        appScope = appScope,
        appleLyricsClient = appleLyricsClient,
        qqMusicClient = qqMusicClient,
        lyricsCache = lyricsCache
    )
    val playbackRepository: PlaybackRepository = PlaybackRepository(
        appContext = appContext,
        lyricsRepository = lyricsRepository
    )
    val sleepTimerRepository: SleepTimerRepository = SleepTimerRepository(
        appScope = appScope,
        playbackRepository = playbackRepository
    )
    val downloadRepository: DownloadRepository = DownloadRepository(
        appContext = appContext,
        appScope = appScope,
        lyricsCache = lyricsCache
    )
    val libraryRepository: LibraryRepository = LibraryRepository()
    val radioRepository: RadioRepository = RadioRepository(appContext)
    val recentRepository: RecentRepository = RecentRepository()
    val albumRepository: AlbumRepository = AlbumRepository()

    init {
        // 桥接 MediaSession 自定义命令（Wear OS 系统媒体控件 / 通知栏上的收藏与电台按钮）
        PlaybackEngine.onToggleFavoriteCommand = {
            val row = PlaybackEngine.currentSong() ?: PlaybackEngine.targetSong()
            if (row != null) {
                appScope.launch {
                    favoritesRepository.toggleFavorite(row.toSongHit())
                }
            }
        }
        PlaybackEngine.onStartRadioCommand = {
            val row = PlaybackEngine.currentSong() ?: PlaybackEngine.targetSong()
            if (row != null) {
                appScope.launch {
                    radioRepository.startRadioFromSong(row.appleId, row.catalogId)
                }
            }
        }
        // 切歌时自动解析 i.xxx catalogId 并按 5 分钟 TTL 后台精准核验服务端收藏态（含息屏/蓝牙切歌场景）
        appScope.launch {
            playbackRepository.stateFlow
                .map { (it.currentSong ?: it.targetSong)?.toSongHit() }
                .distinctUntilChanged { a, b -> a?.id == b?.id }
                .collect { hit ->
                    if (hit != null) {
                        favoritesRepository.verifySongFavorite(hit)
                    }
                }
        }
        // 实时同步当前歌曲的收藏状态到 MediaSession 自定义按钮图标（含异步解析后的 i.xxx 歌曲）
        appScope.launch {
            combine(
                playbackRepository.stateFlow,
                favoritesRepository.state
            ) { snap, favState ->
                val hit = (snap.currentSong ?: snap.targetSong)?.toSongHit()
                favState.isFavorited(hit)
            }.distinctUntilChanged().collect { isFav ->
                PlaybackEngine.updateMediaSessionFavoriteState(isFav)
            }
        }
    }
}
