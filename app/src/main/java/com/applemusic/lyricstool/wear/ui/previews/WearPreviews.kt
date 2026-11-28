package com.applemusic.lyricstool.wear.ui.previews

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.wear.compose.material3.AppScaffold
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.ScreenScaffold
import androidx.wear.compose.ui.tooling.preview.WearPreviewDevices
import androidx.wear.compose.ui.tooling.preview.WearPreviewFontScales
import com.applemusic.lyricstool.wear.ui.components.HorologistPlayPauseProgressButton
import com.applemusic.lyricstool.wear.ui.components.SongDownloadActionButton
import com.applemusic.lyricstool.wear.ui.components.WearBackHeader
import com.applemusic.lyricstool.wear.ui.components.WearConfirmDialog
import com.applemusic.lyricstool.wear.ui.components.WearTextInputPill
import com.applemusic.lyricstool.wear.ui.theme.HorologistColors

/**
 * Wear OS 质量自检预览集合（覆盖 Small/Large Round 屏幕尺寸与多档系统字体缩放，
 * 对应 Wear OS 质量标准 WO-V1 / WO-V2 / WO-V14 / WO-V16）。
 */
@WearPreviewDevices
@WearPreviewFontScales
@Composable
fun PreviewPlayPauseProgressButton() {
    MaterialTheme(colorScheme = HorologistColors) {
        AppScaffold {
            ScreenScaffold {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(Color.Black),
                    contentAlignment = Alignment.Center
                ) {
                    HorologistPlayPauseProgressButton(
                        isPlaying = true,
                        isPreparing = false,
                        progressProvider = { 0.62f },
                        onToggle = {}
                    )
                }
            }
        }
    }
}

@WearPreviewDevices
@WearPreviewFontScales
@Composable
fun PreviewSearchInputAndHeader() {
    MaterialTheme(colorScheme = HorologistColors) {
        AppScaffold {
            ScreenScaffold { contentPadding ->
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(MaterialTheme.colorScheme.background)
                        .padding(contentPadding)
                        .padding(horizontal = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    WearBackHeader(title = "在线搜索", onBack = {})
                    WearTextInputPill(
                        value = "晴天 周杰伦",
                        onValueChange = {},
                        placeholder = "输入歌名或歌手…",
                        modifier = Modifier.fillMaxWidth()
                    )
                    SongDownloadActionButton(
                        activeDownload = null,
                        isDownloaded = false,
                        onDownload = {}
                    )
                }
            }
        }
    }
}

@WearPreviewDevices
@Composable
fun PreviewWearConfirmDialog() {
    MaterialTheme(colorScheme = HorologistColors) {
        WearConfirmDialog(
            title = "清理临时缓存",
            message = "将清理试听临时缓存，完整保留所有已下载的离线歌曲。",
            isDestructive = false,
            onConfirm = {},
            onDismiss = {}
        )
    }
}
