package com.applemusic.lyricstool.wear.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.applemusic.android.apple.AppleLibrarySync
import com.applemusic.android.apple.PlayActivityManager
import com.applemusic.android.apple.ShelfItem
import com.applemusic.lyricstool.wear.data.PlaybackRepository
import com.applemusic.lyricstool.wear.data.RadioRepository
import com.applemusic.lyricstool.wear.data.RecentHomeState
import com.applemusic.lyricstool.wear.data.RecentRepository
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

class RecentViewModel(
    private val recentRepository: RecentRepository,
    private val playbackRepository: PlaybackRepository,
    private val radioRepository: RadioRepository
) : ViewModel() {

    val uiState: StateFlow<RecentHomeState> = recentRepository.state

    init {
        viewModelScope.launch {
            recentRepository.load(force = false)
        }
    }

    fun refresh() {
        viewModelScope.launch {
            recentRepository.load(force = true)
        }
    }

    fun playRecentTracks(rows: List<AppleLibrarySync.SongRow>, index: Int) {
        playbackRepository.playSongRows(
            rows = rows,
            index = index,
            context = PlayActivityManager.PlayContext(type = "library", id = "", title = "最近播放")
        )
    }

    fun startStation(
        item: ShelfItem,
        onStarted: () -> Unit,
        onToast: (String, Boolean) -> Unit
    ) {
        onToast("正在启动${item.title}…", false)
        viewModelScope.launch {
            val res = radioRepository.startStation(item.id)
            res.fold(
                onSuccess = { onStarted() },
                onFailure = { e -> onToast("电台启动失败：${e.message ?: "网络异常"}", true) }
            )
        }
    }
}
