package com.applemusic.lyricstool.wear.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.applemusic.android.apple.MusicRepository
import com.applemusic.android.player.PlaybackEngine
import com.applemusic.lyricstool.wear.data.AuthRepository
import com.applemusic.lyricstool.wear.data.AuthState
import com.applemusic.lyricstool.wear.data.DownloadEvent
import com.applemusic.lyricstool.wear.data.DownloadRepository
import com.applemusic.lyricstool.wear.data.FavoritesRepository
import com.applemusic.lyricstool.wear.data.LibraryRepository
import com.applemusic.lyricstool.wear.data.PlaybackRepository
import com.applemusic.lyricstool.wear.data.SleepTimerRepository
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

enum class ToastKind {
    Info,
    Success,
    Error
}

data class ToastMessage(
    val text: String,
    val isError: Boolean = false,
    val kind: ToastKind = if (isError) ToastKind.Error else ToastKind.Info,
    val id: Long = System.nanoTime()
)

class AppViewModel(
    private val authRepository: AuthRepository,
    playbackRepository: PlaybackRepository,
    private val sleepTimerRepository: SleepTimerRepository,
    private val favoritesRepository: FavoritesRepository,
    private val downloadRepository: DownloadRepository,
    private val libraryRepository: LibraryRepository
) : ViewModel() {

    val authState: StateFlow<AuthState> = authRepository.state

    private fun resolveArtworkUrl(snap: PlaybackEngine.Snapshot): String? =
        snap.currentSong?.coverUrl?.takeIf(String::isNotBlank)
            ?: snap.targetSong?.coverUrl?.takeIf(String::isNotBlank)

    private fun resolveUpcomingArtworkUrl(snap: PlaybackEngine.Snapshot): String? {
        val current = resolveArtworkUrl(snap)
        val targetCover = snap.targetSong?.coverUrl?.takeIf(String::isNotBlank)
        if (targetCover != null && targetCover != current) return targetCover
        val cursor = if (snap.playingIndex in snap.queue.indices) snap.playingIndex else snap.queueIndex
        val nextUri = snap.queue.getOrNull(cursor + 1) ?: return null
        if (!MusicRepository.isInitialized()) return null
        val nextCover = MusicRepository.findSong(nextUri)?.coverUrl?.takeIf(String::isNotBlank)
        return nextCover?.takeIf { it != current }
    }

    val currentArtworkUrl: StateFlow<String?> = playbackRepository.stateFlow
        .map(::resolveArtworkUrl)
        .distinctUntilChanged()
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.Eagerly,
            initialValue = resolveArtworkUrl(playbackRepository.stateFlow.value)
        )

    /** 正在准备的新歌或队列下一首的封面 URL，供动态配色提前预热缓存。 */
    val upcomingArtworkUrl: StateFlow<String?> = playbackRepository.stateFlow
        .map(::resolveUpcomingArtworkUrl)
        .distinctUntilChanged()
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000),
            initialValue = resolveUpcomingArtworkUrl(playbackRepository.stateFlow.value)
        )

    private val _toastEvents = MutableSharedFlow<ToastMessage>(extraBufferCapacity = 16)
    val toastEvents: SharedFlow<ToastMessage> = _toastEvents.asSharedFlow()

    init {
        viewModelScope.launch {
            authRepository.state
                .map { it.signedIn }
                .distinctUntilChanged()
                .collect { signedIn ->
                    if (signedIn) {
                        favoritesRepository.refreshFromServer()
                        downloadRepository.refreshDownloaded()
                        libraryRepository.refreshSnapshot()
                    }
                }
        }
        viewModelScope.launch {
            sleepTimerRepository.expiredEvents.collect {
                showToast("定时播放已结束，已暂停播放")
            }
        }
        viewModelScope.launch {
            downloadRepository.events.collect { event ->
                when (event) {
                    is DownloadEvent.Started ->
                        showStatusToast("开始下载《${event.songTitle}》", ToastKind.Info)
                    is DownloadEvent.AlreadyDownloading ->
                        showStatusToast("《${event.songTitle}》正在下载 (${event.percent}%)", ToastKind.Info)
                    is DownloadEvent.AlreadyDownloaded ->
                        showStatusToast("《${event.songTitle}》已下载", ToastKind.Success)
                    DownloadEvent.InvalidSong ->
                        showStatusToast("歌曲 ID 无效，无法下载", ToastKind.Error)
                    is DownloadEvent.Succeeded ->
                        showStatusToast("下载完成：《${event.songTitle}》", ToastKind.Success)
                    is DownloadEvent.Failed ->
                        showStatusToast("下载失败：《${event.songTitle}》${event.reason}", ToastKind.Error)
                    is DownloadEvent.Cancelled ->
                        showStatusToast("已取消下载《${event.songTitle}》", ToastKind.Info)
                }
            }
        }
    }

    fun showToast(message: String, isError: Boolean = false) {
        showStatusToast(message, if (isError) ToastKind.Error else ToastKind.Info)
    }

    fun showStatusToast(message: String, kind: ToastKind) {
        if (message.isBlank()) return
        _toastEvents.tryEmit(
            ToastMessage(
                text = message,
                isError = kind == ToastKind.Error,
                kind = kind
            )
        )
    }

    fun clearTemporaryCache() {
        viewModelScope.launch {
            val result = downloadRepository.clearTemporaryCache()
            result.fold(
                onSuccess = { removed ->
                    showStatusToast("已清理 $removed 首临时缓存，保留全部已下载歌曲", ToastKind.Success)
                },
                onFailure = { err ->
                    showStatusToast("清理缓存失败：${err.message ?: "未知错误"}", ToastKind.Error)
                }
            )
        }
    }

    fun signOut() {
        sleepTimerRepository.cancel()
        authRepository.signOut()
        showToast("已退出当前账号")
    }
}
