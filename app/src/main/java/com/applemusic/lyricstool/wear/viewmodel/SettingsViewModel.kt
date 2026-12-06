package com.applemusic.lyricstool.wear.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.applemusic.android.apple.PageCache
import com.applemusic.android.apple.PlaybackPreferences
import com.applemusic.android.apple.WebPlaybackCache
import com.applemusic.android.drm.WidevineSupport
import com.applemusic.android.player.PlaybackEngine
import com.applemusic.android.sys.NetworkMonitor
import com.applemusic.android.sys.PowerMonitor
import com.applemusic.lyricstool.wear.data.DownloadRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class SettingsUiState(
    val prefs: PlaybackPreferences.Snapshot = PlaybackPreferences.Snapshot(),
    val network: NetworkMonitor.Snapshot = NetworkMonitor.Snapshot(),
    val power: PowerMonitor.Snapshot = PowerMonitor.Snapshot(),
    val widevine: WidevineSupport.Report = WidevineSupport.Report(),
    val pageCacheBytes: Long = 0L
)

class SettingsViewModel(
    private val downloadRepository: DownloadRepository
) : ViewModel() {

    private val pageCacheBytes = MutableStateFlow(PageCache.diskUsageBytes())

    val uiState: StateFlow<SettingsUiState> = combine(
        PlaybackPreferences.state,
        NetworkMonitor.state,
        PowerMonitor.state,
        WidevineSupport.report,
        pageCacheBytes
    ) { prefs, net, power, wv, cacheBytes ->
        SettingsUiState(
            prefs = prefs,
            network = net,
            power = power,
            widevine = wv,
            pageCacheBytes = cacheBytes
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), SettingsUiState())

    fun cycleAudioQuality() {
        val next = when (PlaybackPreferences.audioQuality) {
            PlaybackPreferences.AudioQuality.AUTO -> PlaybackPreferences.AudioQuality.HIGH_256
            PlaybackPreferences.AudioQuality.HIGH_256 -> PlaybackPreferences.AudioQuality.DATA_SAVER_64
            PlaybackPreferences.AudioQuality.DATA_SAVER_64 -> PlaybackPreferences.AudioQuality.AUTO
        }
        PlaybackPreferences.setAudioQuality(next)
    }

    fun toggleHlsStreaming() {
        PlaybackPreferences.setHlsStreamingEnabled(!PlaybackPreferences.hlsStreamingEnabled)
    }

    fun toggleGaplessPlayback() {
        val next = !PlaybackPreferences.gaplessPlaybackEnabled
        PlaybackPreferences.setGaplessPlaybackEnabled(next)
        PlaybackEngine.onGaplessPreferenceChanged(next)
    }

    fun toggleSmoothSkip() {
        val next = !PlaybackPreferences.smoothSkipEnabled
        PlaybackPreferences.setSmoothSkipEnabled(next)
        PlaybackEngine.onSmoothSkipPreferenceChanged(next)
    }

    fun toggleSoundCheck() {
        PlaybackPreferences.setSoundCheckEnabled(!PlaybackPreferences.soundCheckEnabled)
    }

    fun toggleAutoplay() {
        PlaybackPreferences.setAutoplayEnabled(!PlaybackPreferences.autoplayEnabled)
    }

    fun cycleLyricsSubtitleMode() {
        PlaybackPreferences.cycleLyricsSubtitleMode()
    }

    fun cycleReduceEffectsMode() {
        val next = when (PlaybackPreferences.reduceEffectsMode) {
            PlaybackPreferences.ReduceEffectsMode.AUTO -> PlaybackPreferences.ReduceEffectsMode.ON
            PlaybackPreferences.ReduceEffectsMode.ON -> PlaybackPreferences.ReduceEffectsMode.OFF
            PlaybackPreferences.ReduceEffectsMode.OFF -> PlaybackPreferences.ReduceEffectsMode.AUTO
        }
        PlaybackPreferences.setReduceEffectsMode(next)
    }

    fun resetWidevineProbe(onToast: (String, Boolean) -> Unit) {
        WidevineSupport.resetAndReprobe()
        onToast("已重新探测系统 Widevine", false)
    }

    fun clearPageAndStreamCache(onToast: (String, Boolean) -> Unit) {
        viewModelScope.launch {
            val removedTemp = downloadRepository.clearTemporaryCache().getOrDefault(0)
            val removedPages = withContext(Dispatchers.IO) {
                WebPlaybackCache.clear()
                val n = PageCache.clear()
                pageCacheBytes.value = PageCache.diskUsageBytes()
                n
            }
            onToast("已清理 $removedTemp 首临时缓存与 $removedPages 项页面缓存", false)
        }
    }
}
