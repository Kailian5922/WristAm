package com.applemusic.lyricstool.wear.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.applemusic.android.apple.PlaybackPreferences
import com.applemusic.android.player.PlaybackEngine
import com.applemusic.lyricstool.data.SongHit
import com.applemusic.lyricstool.wear.data.ActiveDownload
import com.applemusic.lyricstool.wear.data.DownloadRepository
import com.applemusic.lyricstool.wear.data.FavoritesRepository
import com.applemusic.lyricstool.wear.data.PlaybackRepository
import com.applemusic.lyricstool.wear.data.RadioRepository
import com.applemusic.lyricstool.wear.data.SleepTimerRepository
import com.applemusic.lyricstool.wear.data.SleepTimerState
import com.applemusic.lyricstool.wear.data.toSongHit
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

data class PlayerUiState(
    val currentSong: SongHit? = null,
    val resolvedCatalogId: String = "",
    val isPlaying: Boolean = false,
    val isPreparing: Boolean = false,
    val preparingNote: String = "",
    val durationMs: Long = 0L,
    val queueUris: List<String> = emptyList(),
    val currentQueueIndex: Int = -1,
    val isFavorited: Boolean = false,
    val favoritePending: Boolean = false,
    val isDownloaded: Boolean = false,
    val activeDownload: ActiveDownload? = null,
    val seekRevision: Long = 0L,
    val sleepTimerEndElapsedMs: Long? = null,
    val repeatMode: PlaybackEngine.RepeatMode = PlaybackEngine.RepeatMode.OFF,
    val shuffleEnabled: Boolean = false,
    val autoplayEnabled: Boolean = true,
    val streamBitrateLabel: String = ""
)

class PlayerViewModel(
    private val playbackRepository: PlaybackRepository,
    private val favoritesRepository: FavoritesRepository,
    private val sleepTimerRepository: SleepTimerRepository,
    private val downloadRepository: DownloadRepository,
    private val radioRepository: RadioRepository
) : ViewModel() {

    val sleepTimerState: StateFlow<SleepTimerState> = sleepTimerRepository.state

    private data class BaseCombine(
        val snap: PlaybackEngine.Snapshot,
        val favState: com.applemusic.lyricstool.wear.data.FavoritesState,
        val timerState: SleepTimerState,
        val dlState: com.applemusic.lyricstool.wear.data.DownloadState
    )

    val uiState: StateFlow<PlayerUiState> = combine(
        combine(
            playbackRepository.stateFlow,
            favoritesRepository.state,
            sleepTimerRepository.state,
            downloadRepository.state
        ) { snap, favState, timerState, dlState ->
            BaseCombine(snap, favState, timerState, dlState)
        },
        PlaybackPreferences.state
    ) { base, prefs ->
        val snap = base.snap
        val favState = base.favState
        val timerState = base.timerState
        val dlState = base.dlState

        val row = snap.currentSong ?: snap.targetSong
        val song = row?.toSongHit()
        val catId = favState.resolveCatalogId(song)

        PlayerUiState(
            currentSong = song,
            resolvedCatalogId = catId,
            isPlaying = snap.isPlaying,
            isPreparing = snap.preparing,
            preparingNote = snap.preparingNote,
            durationMs = snap.durationMs,
            queueUris = snap.queue,
            currentQueueIndex = if (snap.playingIndex >= 0) snap.playingIndex else snap.queueIndex,
            isFavorited = favState.isFavorited(song),
            favoritePending = favState.isPending(song),
            isDownloaded = song != null && dlState.isSongDownloaded(song),
            activeDownload = song?.let { dlState.activeDownloadFor(it) },
            seekRevision = snap.seekRevision,
            sleepTimerEndElapsedMs = timerState.endElapsedRealtimeMs,
            repeatMode = snap.repeatMode,
            shuffleEnabled = snap.shuffleEnabled,
            autoplayEnabled = prefs.autoplayEnabled,
            streamBitrateLabel = snap.streamBitrateLabel
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), PlayerUiState())

    init {
        viewModelScope.launch {
            playbackRepository.stateFlow
                .map { (it.currentSong ?: it.targetSong)?.toSongHit() }
                .distinctUntilChanged { a, b -> a?.id == b?.id }
                .collect { song ->
                    if (song != null) {
                        favoritesRepository.verifySongFavorite(song)
                    }
                }
        }
    }

    fun positionMs(): Long = playbackRepository.positionMs()
    fun durationMs(): Long = playbackRepository.durationMs()

    fun togglePlayPause() {
        playbackRepository.toggle()
    }

    fun next() {
        playbackRepository.next()
    }

    fun prev() {
        playbackRepository.prev()
    }

    fun playAt(index: Int) {
        playbackRepository.playAt(index)
    }

    fun cycleRepeatMode(onToast: (String, Boolean) -> Unit) {
        val next = playbackRepository.cycleRepeatMode()
        onToast("循环模式：${next.label}", false)
    }

    fun toggleShuffle(onToast: (String, Boolean) -> Unit) {
        val enabled = playbackRepository.toggleShuffle()
        onToast(if (enabled) "已开启随机播放" else "已恢复顺序播放", false)
    }

    fun toggleAutoplay(onToast: (String, Boolean) -> Unit) {
        val enabled = playbackRepository.toggleAutoplay()
        onToast(if (enabled) "已开启尾端自动续播" else "已关闭自动续播", false)
    }

    fun removeFromQueue(index: Int) {
        playbackRepository.removeFromQueue(index)
    }

    fun startRadioFromCurrent(
        onStarted: () -> Unit,
        onToast: (String, Boolean) -> Unit
    ) {
        val cur = uiState.value
        val song = cur.currentSong
        if (song == null) {
            onToast("当前没有播放中的歌曲", true)
            return
        }
        onToast("正在以《${song.title}》创建电台…", false)
        viewModelScope.launch {
            val res = radioRepository.startRadioFromSong(song.id, cur.resolvedCatalogId)
            res.fold(
                onSuccess = {
                    onToast("已开启相似歌曲电台", false)
                    onStarted()
                },
                onFailure = { e ->
                    onToast("创建电台失败：${e.message ?: "网络异常"}", true)
                }
            )
        }
    }

    fun startSleepTimer(hours: Int, minutes: Int) {
        val durationMs = (hours.coerceAtLeast(0) * 60L + minutes.coerceAtLeast(0)) * 60_000L
        sleepTimerRepository.start(durationMs)
    }

    fun cancelSleepTimer() {
        sleepTimerRepository.cancel()
    }

    fun downloadCurrentSong() {
        val song = uiState.value.currentSong ?: return
        downloadRepository.startDownload(song)
    }

    fun toggleFavorite(onToast: (String, Boolean) -> Unit) {
        val song = uiState.value.currentSong ?: return
        viewModelScope.launch {
            val result = favoritesRepository.toggleFavorite(song)
            result.fold(
                onSuccess = { added ->
                    onToast(if (added) "已添加到收藏与资料库" else "已从收藏中移除", false)
                },
                onFailure = { e ->
                    onToast(e.message ?: "收藏操作失败", true)
                }
            )
        }
    }
}
