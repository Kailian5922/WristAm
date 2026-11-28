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
import com.applemusic.lyricstool.wear.audio.WearAudioOutputManager
import com.applemusic.lyricstool.wear.data.AlbumRepository
import com.applemusic.lyricstool.wear.data.ArtistRepository
import com.applemusic.lyricstool.wear.data.AuthRepository
import com.applemusic.lyricstool.wear.data.DownloadRepository
import com.applemusic.lyricstool.wear.data.FavoritesRepository
import com.applemusic.lyricstool.wear.data.LibraryRepository
import com.applemusic.lyricstool.wear.data.LyricsRepository
import com.applemusic.lyricstool.wear.data.PlaybackRepository
import com.applemusic.lyricstool.wear.data.RadioRepository
import com.applemusic.lyricstool.wear.data.SleepTimerRepository
import com.applemusic.lyricstool.wear.net.WearWifiNetworkManager
import com.applemusic.lyricstool.wear.tile.WristAmPlaybackTileService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow

enum class WearLaunchTarget {
    NOW_PLAYING,
    RADIO,
    DOWNLOADS
}

data class WearLaunchCommand(
    val target: WearLaunchTarget,
    val autoResumePlayback: Boolean = false,
    val id: Long = System.nanoTime()
)

/**
 * 轻量级手写依赖注入容器（Application 生命周期单例）：
 * 统一装配安全存储、音频输出监测、高带宽 Wi-Fi 租约、网络客户端与全部数据仓库。
 */
class WearAppContainer(context: Context) {
    val appContext: Context = context.applicationContext
    val appScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    val tokenStore: EncryptedTokenStore = EncryptedTokenStore(appContext)
    val appleLyricsClient: AppleLyricsClient = AppleLyricsClient(appContext, tokenStore)
    val qqMusicClient: QQMusicLyricsClient = QQMusicLyricsClient()
    val lyricsCache: LyricsCache = LyricsCache(appContext)
    val audioOutputManager: WearAudioOutputManager = WearAudioOutputManager(appContext)
    val wifiNetworkManager: WearWifiNetworkManager = WearWifiNetworkManager(appContext)

    private val _launchCommands = MutableSharedFlow<WearLaunchCommand>(extraBufferCapacity = 8)
    val launchCommands: SharedFlow<WearLaunchCommand> = _launchCommands.asSharedFlow()

    fun emitLaunchCommand(target: WearLaunchTarget, autoResumePlayback: Boolean = false) {
        _launchCommands.tryEmit(
            WearLaunchCommand(
                target = target,
                autoResumePlayback = autoResumePlayback
            )
        )
    }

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
    val authRepository: AuthRepository = AuthRepository(
        appContext = appContext,
        appScope = appScope,
        tokenStore = tokenStore,
        lyricsClient = appleLyricsClient,
        favoritesRepository = favoritesRepository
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
        lyricsCache = lyricsCache,
        onDownloadsMutated = { WristAmPlaybackTileService.requestUpdate(appContext) }
    )
    val libraryRepository: LibraryRepository = LibraryRepository()
    val radioRepository: RadioRepository = RadioRepository(appContext)
    val artistRepository: ArtistRepository = ArtistRepository()
    val albumRepository: AlbumRepository = AlbumRepository()
}
