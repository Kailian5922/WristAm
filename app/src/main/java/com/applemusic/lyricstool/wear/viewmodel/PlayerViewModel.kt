package com.applemusic.lyricstool.wear.viewmodel

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.applemusic.lyricstool.data.SongHit
import com.applemusic.lyricstool.wear.audio.WearAudioOutputManager
import com.applemusic.lyricstool.wear.audio.WearAudioOutputState
import com.applemusic.lyricstool.wear.data.ActiveDownload
import com.applemusic.lyricstool.wear.data.DownloadRepository
import com.applemusic.lyricstool.wear.data.FavoritesRepository
import com.applemusic.lyricstool.wear.data.PlaybackRepository
import com.applemusic.lyricstool.wear.data.SleepTimerRepository
import com.applemusic.lyricstool.wear.data.SleepTimerState
import com.applemusic.lyricstool.wear.data.resolveFavoriteCatalogId
import com.applemusic.lyricstool.wear.data.toSongHit
import kotlinx.coroutines.flow.MutableStateFlow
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
    val playbackSuppressedForUnsuitableOutput: Boolean = false,
    val audioOutput: WearAudioOutputState = WearAudioOutputState(),
    val durationMs: Long = 0L,
    val queueUris: List<String> = emptyList(),
    val currentQueueIndex: Int = -1,
    val isFavorited: Boolean = false,
    val favoritePending: Boolean = false,
    val isDownloaded: Boolean = false,
    val activeDownload: ActiveDownload? = null,
    val seekRevision: Long = 0L,
    val sleepTimerEndElapsedMs: Long? = null
)

class PlayerViewModel(
    private val playbackRepository: PlaybackRepository,
    private val favoritesRepository: FavoritesRepository,
    private val sleepTimerRepository: SleepTimerRepository,
    private val downloadRepository: DownloadRepository,
    private val audioOutputManager: WearAudioOutputManager
) : ViewModel() {

    private val resolvedCatalogIds = MutableStateFlow<Map<String, String>>(emptyMap())

    val sleepTimerState: StateFlow<SleepTimerState> = sleepTimerRepository.state

    private val basePlayerState = combine(
        playbackRepository.stateFlow,
        favoritesRepository.state,
        resolvedCatalogIds,
        sleepTimerRepository.state,
        downloadRepository.state
    ) { snap, favState, resolvedMap, timerState, dlState ->
        val row = snap.currentSong ?: snap.targetSong
        val song = row?.toSongHit()
        val catId = song?.let { s ->
            s.resolveFavoriteCatalogId().ifBlank { resolvedMap[s.id].orEmpty() }
        }.orEmpty()

        PlayerUiState(
            currentSong = song,
            resolvedCatalogId = catId,
            isPlaying = snap.isPlaying,
            isPreparing = snap.preparing,
            preparingNote = snap.preparingNote,
            playbackSuppressedForUnsuitableOutput = snap.playbackSuppressedForUnsuitableOutput,
            durationMs = snap.durationMs,
            queueUris = snap.queue,
            currentQueueIndex = if (snap.playingIndex >= 0) snap.playingIndex else snap.queueIndex,
            isFavorited = catId.isNotBlank() && catId in favState.favoritedCatalogIds,
            favoritePending = catId.isNotBlank() && favState.pendingSongId == catId,
            isDownloaded = song != null && dlState.isSongDownloaded(song),
            activeDownload = song?.let { dlState.activeDownloadFor(it) },
            seekRevision = snap.seekRevision,
            sleepTimerEndElapsedMs = timerState.endElapsedRealtimeMs
        )
    }

    val uiState: StateFlow<PlayerUiState> = combine(
        basePlayerState,
        audioOutputManager.state
    ) { base, audio ->
        base.copy(audioOutput = audio)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), PlayerUiState())

    init {
        viewModelScope.launch {
            playbackRepository.stateFlow
                .map { (it.currentSong ?: it.targetSong)?.toSongHit() }
                .distinctUntilChanged { a, b -> a?.id == b?.id }
                .collect { song ->
                    if (song != null && song.id.removePrefix("apple:").startsWith("i.")) {
                        val resolved = favoritesRepository.ensureCatalogIdResolved(song)
                        if (resolved.isNotBlank()) {
                            resolvedCatalogIds.value = resolvedCatalogIds.value + (song.id to resolved)
                        }
                    }
                }
        }
    }

    fun positionMs(): Long = playbackRepository.positionMs()
    fun durationMs(): Long = playbackRepository.durationMs()

    fun togglePlayPause() {
        playbackRepository.toggle()
    }

    fun openAudioOutputSelector(context: Context, onToast: (String, Boolean) -> Unit) {
        val opened = WearAudioOutputManager.launchAudioOutputSelector(context)
        if (!opened) {
            onToast("无法打开蓝牙音频设置，请在手表系统设置中连接耳机", true)
        }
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
