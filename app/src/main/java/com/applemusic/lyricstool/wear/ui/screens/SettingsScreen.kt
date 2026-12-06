package com.applemusic.lyricstool.wear.ui.screens

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.wear.compose.foundation.lazy.TransformingLazyColumn
import androidx.wear.compose.foundation.lazy.rememberTransformingLazyColumnState
import androidx.wear.compose.material3.Card
import androidx.wear.compose.material3.ListHeader
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.OutlinedButton
import androidx.wear.compose.material3.ScreenScaffold
import androidx.wear.compose.material3.Text
import com.applemusic.lyricstool.wear.ui.components.WearBackHeader
import com.applemusic.lyricstool.wear.viewmodel.SettingsViewModel

@Composable
fun SettingsScreen(
    viewModel: SettingsViewModel,
    onBack: () -> Unit,
    onToast: (String, Boolean) -> Unit
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val listState = rememberTransformingLazyColumnState()

    ScreenScaffold(scrollState = listState) { contentPadding ->
        TransformingLazyColumn(
            state = listState,
            contentPadding = contentPadding,
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 10.dp)
        ) {
            item(key = "settings_header") {
                WearBackHeader(title = "播放设置", onBack = onBack)
            }

            item(key = "sec_audio") {
                ListHeader(modifier = Modifier.fillMaxWidth()) {
                    Text("音质与播放", style = MaterialTheme.typography.labelMedium)
                }
            }

            item(key = "set_quality") {
                SettingItemCard(
                    title = "音频码率",
                    value = state.prefs.audioQuality.label,
                    subtitle = "${state.prefs.audioQuality.desc} · 当前 ${state.network.transportLabel}",
                    onClick = viewModel::cycleAudioQuality
                )
            }

            item(key = "set_hls") {
                SettingItemCard(
                    title = "HLS 流式秒播",
                    value = if (state.prefs.hlsStreamingEnabled) "开" else "关",
                    subtitle = "优先系统 Widevine 边下边播，异常自动回落内置 WVD",
                    onClick = viewModel::toggleHlsStreaming
                )
            }

            item(key = "set_soundcheck") {
                SettingItemCard(
                    title = "SoundCheck 响度均衡",
                    value = if (state.prefs.soundCheckEnabled) "开" else "关",
                    subtitle = "ITU-R BS.1770 自动平衡歌曲音量 (-16 LUFS)",
                    onClick = viewModel::toggleSoundCheck
                )
            }

            item(key = "set_autoplay") {
                SettingItemCard(
                    title = "尾端自动续播",
                    value = if (state.prefs.autoplayEnabled) "开" else "关",
                    subtitle = "队列快播完时自动续接相似歌曲",
                    onClick = viewModel::toggleAutoplay
                )
            }

            item(key = "sec_ui") {
                ListHeader(modifier = Modifier.fillMaxWidth()) {
                    Text("歌词与省电", style = MaterialTheme.typography.labelMedium)
                }
            }

            item(key = "set_lyrics_sub") {
                SettingItemCard(
                    title = "歌词副行显示",
                    value = state.prefs.lyricsSubtitleMode.label,
                    subtitle = "支持切换中文译文、日韩罗马音或仅原文",
                    onClick = viewModel::cycleLyricsSubtitleMode
                )
            }

            item(key = "set_effects") {
                val powerHint = when {
                    state.power.isThermallyThrottled -> "当前温升节流中"
                    state.power.isPowerSaveMode -> "当前省电模式"
                    else -> "正常性能模式"
                }
                SettingItemCard(
                    title = "省电动效降级",
                    value = state.prefs.reduceEffectsMode.label,
                    subtitle = "省电/高温时简化背景与景深模糊 · $powerHint",
                    onClick = viewModel::cycleReduceEffectsMode
                )
            }

            item(key = "sec_experimental") {
                ListHeader(modifier = Modifier.fillMaxWidth()) {
                    Text("实验性功能", style = MaterialTheme.typography.labelMedium)
                }
            }

            item(key = "set_gapless") {
                SettingItemCard(
                    title = "无缝播放",
                    value = if (state.prefs.gaplessPlaybackEnabled) "开" else "关",
                    subtitle = "默认关闭 · 单引擎预挂下一首，专辑与离线曲目 0 停顿衔接",
                    onClick = viewModel::toggleGaplessPlayback
                )
            }

            item(key = "set_smooth_skip") {
                SettingItemCard(
                    title = "轻量平滑切歌",
                    value = if (state.prefs.smoothSkipEnabled) "开" else "关",
                    subtitle = "默认关闭 · 手动切歌时短暂淡出淡入，减少切歌突兀感",
                    onClick = viewModel::toggleSmoothSkip
                )
            }

            item(key = "sec_diag") {
                ListHeader(modifier = Modifier.fillMaxWidth()) {
                    Text("诊断与缓存", style = MaterialTheme.typography.labelMedium)
                }
            }

            item(key = "set_widevine") {
                val wv = state.widevine
                val advice = wv.failureReason?.advice ?: "点击重新探测系统 DRM 状态"
                SettingItemCard(
                    title = "系统 Widevine",
                    value = wv.securityLevel,
                    subtitle = "${wv.summaryLine()} · $advice",
                    onClick = { viewModel.resetWidevineProbe(onToast) }
                )
            }

            item(key = "set_clear_cache") {
                val kb = (state.pageCacheBytes / 1024L).coerceAtLeast(0L)
                OutlinedButton(
                    onClick = { viewModel.clearPageAndStreamCache(onToast) },
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 4.dp)
                ) {
                    Text("清理临时与页面缓存 (${kb}KB)", maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
    }
}

@Composable
private fun SettingItemCard(
    title: String,
    value: String,
    subtitle: String,
    onClick: () -> Unit
) {
    Card(
        onClick = onClick,
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 2.dp)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 10.dp, vertical = 8.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                Text(
                    text = value,
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.primary
                )
            }
            if (subtitle.isNotBlank()) {
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}
