package com.applemusic.lyricstool.wear.ui.screens

import android.content.Context
import android.content.res.Configuration
import android.media.AudioManager
import android.os.SystemClock
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.basicMarquee
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Timer
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.rotary.onRotaryScrollEvent
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.Hyphens
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.max
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.wear.compose.foundation.AmbientMode
import androidx.wear.compose.foundation.AmbientTickEffect
import androidx.wear.compose.foundation.LocalAmbientModeManager
import androidx.wear.compose.foundation.rememberActiveFocusRequester
import androidx.wear.compose.material3.CircularProgressIndicator
import androidx.wear.compose.material3.FilledIconButton
import androidx.wear.compose.material3.FilledTonalButton
import androidx.wear.compose.material3.FilledTonalIconButton
import androidx.wear.compose.material3.Icon
import androidx.wear.compose.material3.IconButtonDefaults
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.OutlinedIconButton
import androidx.wear.compose.material3.ProgressIndicatorDefaults
import androidx.wear.compose.material3.ScreenScaffold
import androidx.wear.compose.material3.Text
import com.applemusic.lyricstool.R
import com.applemusic.lyricstool.wear.data.formatSleepTimerCountdown
import com.applemusic.lyricstool.wear.ui.components.HorologistIcons
import com.applemusic.lyricstool.wear.ui.components.HorologistPlayPauseProgressButton
import com.applemusic.lyricstool.wear.viewmodel.PlayerViewModel
import kotlinx.coroutines.delay
import kotlin.math.ceil

private val Configuration.isLargeScreen: Boolean
    get() = screenHeightDp > 224

private fun Configuration.getScreenSizeInDpFromPercentage(percent: Float): Dp =
    ceil(screenHeightDp * percent / 100f).dp

/**
 * Google Horologist + Material 3 Expressive 播放器主屏：
 * - 完整支持 Wear OS 氛围模式（AOD / Wear OS 6 全局常亮）：微光态下自动切纯黑、隐藏进度环与跑马灯、轮廓化按钮；
 * - 完整遵循 Wear OS 音频指南：当未连蓝牙耳机触发防外放抑制时，展示一键「连接耳机 / 切换输出」引导；
 * - 完整遵循 Wear OS 质量标准 WO-V1/V2/V14/V16 与系统状态栏边衬区（`contentPadding`）；
 * - 按钮具备 M3 Expressive 按压形变（`IconButtonDefaults.animatedShapes()`）与流动波浪进度环。
 */
@Composable
fun PlayerScreen(
    viewModel: PlayerViewModel,
    isVisible: Boolean,
    onOpenQueue: () -> Unit,
    onOpenArtist: (rawArtist: String, songId: String, catalogId: String) -> Unit,
    onOpenSleepTimer: () -> Unit,
    onToast: (String, Boolean) -> Unit
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val configuration = LocalConfiguration.current
    val context = LocalContext.current
    val hasSleepTimer = state.sleepTimerEndElapsedMs != null

    val ambientModeManager = LocalAmbientModeManager.current
    val ambientMode = ambientModeManager?.currentAmbientMode
    val isAmbient = ambientMode is AmbientMode.Ambient
    val isLowBitAmbient = (ambientMode as? AmbientMode.Ambient)?.isLowBitAmbientSupported == true

    // 微光模式下仅在系统 AmbientTick 回调（约每分钟）刷新一次，确保零高频唤醒
    var ambientTickCount by remember { mutableLongStateOf(0L) }
    if (ambientModeManager != null && isAmbient) {
        ambientModeManager.AmbientTickEffect {
            ambientTickCount++
        }
    }

    val middleSectionMinimumHeight = remember(configuration) {
        if (configuration.isLargeScreen) 84.dp else 78.dp
    }
    val topSectionTopPadding = remember(configuration, hasSleepTimer) {
        if (hasSleepTimer && !configuration.isLargeScreen) {
            10.dp
        } else {
            configuration.getScreenSizeInDpFromPercentage(
                if (configuration.isLargeScreen) 10f else 8f
            )
        }
    }
    val topSectionBottomPadding = remember(configuration, hasSleepTimer) {
        if (hasSleepTimer && !configuration.isLargeScreen) {
            2.dp
        } else if (configuration.isLargeScreen) {
            6.dp
        } else {
            4.dp
        }
    }
    val middleSectionHeight = remember(configuration) {
        max(middleSectionMinimumHeight, configuration.screenHeightDp.dp * 0.36f)
    }

    val lifecycleOwner = LocalLifecycleOwner.current
    var isAppResumed by remember { mutableStateOf(true) }
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            isAppResumed = event.targetState.isAtLeast(Lifecycle.State.RESUMED)
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    // 绘制期实时插值锚点：仅在交互态且可见且播放中才每 500ms 对齐 ExoPlayer，氛围模式零唤醒
    val progressAnchorPosMs = remember { mutableLongStateOf(0L) }
    val progressAnchorElapsedMs = remember { mutableLongStateOf(SystemClock.elapsedRealtime()) }
    val progressDurationMs = remember { mutableLongStateOf(0L) }
    val progressIsLive = remember { mutableStateOf(false) }

    LaunchedEffect(
        state.isPlaying,
        state.durationMs,
        state.currentSong?.id,
        state.seekRevision,
        isVisible,
        isAppResumed,
        isAmbient
    ) {
        fun syncAnchor() {
            val dur = viewModel.durationMs().takeIf { it > 0L } ?: state.durationMs
            val pos = viewModel.positionMs().coerceAtLeast(0L)
            progressDurationMs.longValue = dur
            progressAnchorPosMs.longValue = pos
            progressAnchorElapsedMs.longValue = SystemClock.elapsedRealtime()
        }
        val live = isAppResumed && isVisible && state.isPlaying && !isAmbient
        progressIsLive.value = live
        syncAnchor()
        if (!live) return@LaunchedEffect

        while (true) {
            delay(500L)
            syncAnchor()
        }
    }

    val liveProgressProvider = remember {
        {
            val dur = progressDurationMs.longValue
            if (dur <= 0L) {
                0f
            } else {
                val basePos = progressAnchorPosMs.longValue
                val elapsed = if (progressIsLive.value) {
                    (SystemClock.elapsedRealtime() - progressAnchorElapsedMs.longValue).coerceIn(0L, 1500L)
                } else {
                    0L
                }
                ((basePos + elapsed).toFloat() / dur.toFloat()).coerceIn(0f, 1f)
            }
        }
    }

    // 播放器页表冠 / 表圈旋转调节媒体音量
    val audioManager = remember(context) {
        context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    }
    var rotaryAccumulator by remember { mutableFloatStateOf(0f) }

    ScreenScaffold { contentPadding ->
        val topInset = contentPadding.calculateTopPadding()
        val effectiveTopPadding = max(topSectionTopPadding, topInset)
        val focusRequester = rememberActiveFocusRequester()

        if (isAmbient) {
            // 遵循 Wear OS 氛围模式（AOD）设计准则：>=85% 纯黑像素、元素位置与交互态对齐、轮廓按钮、零动画/跑马灯
            val strokeColor = if (isLowBitAmbient) Color.White else Color.White.copy(alpha = 0.72f)
            val secondaryTextColor = if (isLowBitAmbient) Color.White else Color.White.copy(alpha = 0.65f)
            @Suppress("UNUSED_EXPRESSION")
            ambientTickCount

            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.Black)
                    .padding(horizontal = 16.dp),
                verticalArrangement = Arrangement.SpaceBetween,
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = effectiveTopPadding, bottom = topSectionBottomPadding),
                    contentAlignment = Alignment.Center
                ) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(2.dp)
                    ) {
                        val song = state.currentSong
                        Text(
                            text = song?.title ?: "未在播放",
                            style = MaterialTheme.typography.titleMedium.copy(
                                fontSize = 15.sp,
                                hyphens = Hyphens.Auto
                            ),
                            color = Color.White,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            textAlign = TextAlign.Center
                        )
                        val artist = song?.artist
                        if (!artist.isNullOrBlank()) {
                            Text(
                                text = artist,
                                style = MaterialTheme.typography.labelSmall.copy(fontSize = 12.sp),
                                color = secondaryTextColor,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                textAlign = TextAlign.Center
                            )
                        }
                    }
                }

                // 居中轮廓化播放/暂停按钮（低亮像素 + 保持交互态同位）
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = middleSectionHeight),
                    contentAlignment = Alignment.Center
                ) {
                    OutlinedIconButton(
                        onClick = viewModel::togglePlayPause,
                        border = BorderStroke(1.5.dp, strokeColor),
                        colors = IconButtonDefaults.outlinedIconButtonColors(
                            contentColor = strokeColor
                        ),
                        modifier = Modifier.size(62.dp)
                    ) {
                        Icon(
                            imageVector = if (state.isPlaying) HorologistIcons.Pause else HorologistIcons.Play,
                            contentDescription = if (state.isPlaying) "暂停" else "播放",
                            tint = strokeColor,
                            modifier = Modifier.size(28.dp)
                        )
                    }
                }

                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .padding(bottom = 12.dp),
                    contentAlignment = Alignment.Center
                ) {
                    val ambientSubtitle = when {
                        state.sleepTimerEndElapsedMs != null -> "定时播放已开启"
                        state.audioOutput.hasExternalOutput -> state.audioOutput.outputName
                        else -> if (state.isPlaying) "播放中" else "已暂停"
                    }
                    Text(
                        text = ambientSubtitle,
                        style = MaterialTheme.typography.labelSmall.copy(fontSize = 11.sp),
                        color = secondaryTextColor,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
            return@ScreenScaffold
        }

        Box(
            modifier = Modifier
                .fillMaxSize()
                .onRotaryScrollEvent { event ->
                    val am = audioManager ?: return@onRotaryScrollEvent false
                    val delta = if (event.verticalScrollPixels != 0f) {
                        event.verticalScrollPixels
                    } else {
                        event.horizontalScrollPixels
                    }
                    rotaryAccumulator += delta
                    val threshold = 48f
                    if (rotaryAccumulator >= threshold) {
                        rotaryAccumulator = 0f
                        am.adjustStreamVolume(
                            AudioManager.STREAM_MUSIC,
                            AudioManager.ADJUST_RAISE,
                            AudioManager.FLAG_SHOW_UI
                        )
                    } else if (rotaryAccumulator <= -threshold) {
                        rotaryAccumulator = 0f
                        am.adjustStreamVolume(
                            AudioManager.STREAM_MUSIC,
                            AudioManager.ADJUST_LOWER,
                            AudioManager.FLAG_SHOW_UI
                        )
                    }
                    true
                }
                .focusRequester(focusRequester)
                .focusable()
        ) {
            Column(
                modifier = Modifier.fillMaxSize(),
                verticalArrangement = Arrangement.SpaceBetween
            ) {
                // Top Section (MediaInfoDisplay)：采用弹性最小高度 + contentPadding 避让系统状态栏（WO-V1）
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f, fill = false)
                        .heightIn(min = if (hasSleepTimer && !configuration.isLargeScreen) 48.dp else 56.dp)
                        .padding(top = effectiveTopPadding, bottom = topSectionBottomPadding)
                        .padding(horizontal = 16.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(1.dp)
                    ) {
                        val song = state.currentSong
                        val marqueeIterations = if (isVisible && isAppResumed && !isAmbient) Int.MAX_VALUE else 0
                        Text(
                            text = song?.title ?: "未在播放",
                            style = MaterialTheme.typography.titleMedium.copy(
                                fontSize = 15.sp,
                                hyphens = Hyphens.Auto
                            ),
                            maxLines = 1,
                            overflow = TextOverflow.Clip,
                            textAlign = TextAlign.Center,
                            modifier = Modifier
                                .fillMaxWidth()
                                .basicMarquee(iterations = marqueeIterations, velocity = 28.dp)
                        )
                        val artist = song?.artist
                        if (!artist.isNullOrBlank()) {
                            Text(
                                text = artist,
                                style = MaterialTheme.typography.labelSmall.copy(fontSize = 12.sp),
                                color = MaterialTheme.colorScheme.primary,
                                maxLines = 1,
                                overflow = TextOverflow.Clip,
                                textAlign = TextAlign.Center,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(6.dp))
                                    .clickable {
                                        onOpenArtist(artist, song.id, state.resolvedCatalogId)
                                    }
                                    .padding(horizontal = 6.dp, vertical = 1.dp)
                                    .basicMarquee(iterations = marqueeIterations, velocity = 24.dp)
                            )
                        } else {
                            Text(
                                text = "请在右侧页面点播",
                                style = MaterialTheme.typography.labelSmall.copy(fontSize = 12.sp),
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Clip,
                                textAlign = TextAlign.Center,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .basicMarquee(iterations = marqueeIterations, velocity = 24.dp)
                            )
                        }
                    }
                }

                // Middle Section (Prev / Horologist Interlocking 10-Petal Play-Pause / Next)
                val middleContainerSize = if (configuration.isLargeScreen) 80.dp else 68.dp
                val sideButtonSize = if (configuration.isLargeScreen) IconButtonDefaults.DefaultButtonSize else 48.dp
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = middleSectionHeight),
                    contentAlignment = Alignment.Center
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 8.dp),
                        horizontalArrangement = Arrangement.SpaceEvenly,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        FilledTonalIconButton(
                            onClick = viewModel::prev,
                            shapes = IconButtonDefaults.animatedShapes(),
                            modifier = Modifier.size(sideButtonSize),
                            colors = IconButtonDefaults.filledTonalIconButtonColors(
                                containerColor = MaterialTheme.colorScheme.surfaceContainer,
                                contentColor = MaterialTheme.colorScheme.onSurface
                            )
                        ) {
                            Icon(
                                painter = painterResource(id = R.drawable.rounded_skip_previous_24),
                                contentDescription = "上一首",
                                modifier = Modifier.size(24.dp)
                            )
                        }

                        HorologistPlayPauseProgressButton(
                            isPlaying = state.isPlaying,
                            isPreparing = state.isPreparing,
                            progressProvider = liveProgressProvider,
                            isVisible = isVisible && isAppResumed && !isAmbient,
                            onToggle = viewModel::togglePlayPause,
                            onLongClick = onOpenSleepTimer,
                            onLongClickLabel = "定时播放",
                            containerSize = middleContainerSize,
                            buttonSize = middleContainerSize - 16.dp,
                            strokeWidth = 4.dp
                        )

                        FilledIconButton(
                            onClick = viewModel::next,
                            shapes = IconButtonDefaults.animatedShapes(),
                            modifier = Modifier.size(sideButtonSize),
                            colors = IconButtonDefaults.filledIconButtonColors(
                                containerColor = MaterialTheme.colorScheme.primaryDim,
                                contentColor = MaterialTheme.colorScheme.onPrimary
                            )
                        ) {
                            Icon(
                                painter = painterResource(id = R.drawable.rounded_skip_next_24),
                                contentDescription = "下一首",
                                modifier = Modifier.size(24.dp)
                            )
                        }
                    }
                }

                // Bottom Section (Sleep Timer Badge + Audio Output Guard / Queue, Download & Favorite)
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .padding(
                            top = if (hasSleepTimer) 1.dp else 0.dp,
                            bottom = if (hasSleepTimer) 8.dp else 6.dp
                        ),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = if (hasSleepTimer) {
                        Arrangement.spacedBy(2.dp, Alignment.CenterVertically)
                    } else {
                        Arrangement.Center
                    }
                ) {
                    state.sleepTimerEndElapsedMs?.let { endElapsedMs ->
                        SleepTimerBadge(
                            endElapsedRealtimeMs = endElapsedMs,
                            isVisible = isVisible,
                            isAppResumed = isAppResumed,
                            onClick = onOpenSleepTimer
                        )
                    }

                    val showNote = state.isPreparing ||
                        (!state.isPlaying && state.preparingNote.isNotBlank())
                    if (state.playbackSuppressedForUnsuitableOutput) {
                        // 遵循 Wear OS 音频指南：未连蓝牙耳机防外放拦截时，一键引导至媒体输出切换器/蓝牙设置
                        FilledTonalButton(
                            onClick = { viewModel.openAudioOutputSelector(context, onToast) },
                            modifier = Modifier
                                .heightIn(min = 40.dp)
                                .padding(horizontal = 20.dp)
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(
                                    painter = painterResource(id = R.drawable.rounded_headphones_24),
                                    contentDescription = "连接音频设备",
                                    modifier = Modifier.size(16.dp)
                                )
                                Spacer(modifier = Modifier.width(5.dp))
                                Text(
                                    text = "连接耳机播放",
                                    style = MaterialTheme.typography.labelSmall.copy(fontSize = 11.sp),
                                    maxLines = 1
                                )
                            }
                        }
                    } else if (showNote) {
                        val note = state.preparingNote.ifBlank { "正在下载音频缓存…" }
                        Text(
                            text = note,
                            style = MaterialTheme.typography.labelSmall,
                            color = if (note.startsWith("无法播放") || note.contains("失败")) {
                                MaterialTheme.colorScheme.error
                            } else {
                                MaterialTheme.colorScheme.primary
                            },
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(horizontal = 16.dp)
                        )
                    } else {
                        // 严格保持 >= 40dp 触控目标（WO-V2）与 >= 10sp 字号（WO-V14），且 3 枚按钮总宽在 192dp 圆屏弦长内不裁切
                        val activeDownload = state.activeDownload
                        val bottomButtonSize = 40.dp
                        val bottomIconSize = 20.dp
                        val bottomSpacing = if (configuration.isLargeScreen) 10.dp else 8.dp
                        val downloadRingSize = 34.dp

                        Row(
                            horizontalArrangement = Arrangement.spacedBy(bottomSpacing),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            FilledTonalIconButton(
                                onClick = onOpenQueue,
                                shapes = IconButtonDefaults.animatedShapes(),
                                modifier = Modifier.size(bottomButtonSize),
                                colors = IconButtonDefaults.filledTonalIconButtonColors(
                                    containerColor = MaterialTheme.colorScheme.surfaceContainer,
                                    contentColor = MaterialTheme.colorScheme.onSurface
                                )
                            ) {
                                Icon(
                                    painter = painterResource(id = R.drawable.ic_baseline_queue_music_24),
                                    contentDescription = "播放列表",
                                    modifier = Modifier.size(bottomIconSize)
                                )
                            }
                            FilledTonalIconButton(
                                onClick = viewModel::downloadCurrentSong,
                                enabled = state.currentSong != null,
                                shapes = IconButtonDefaults.animatedShapes(),
                                modifier = Modifier.size(bottomButtonSize),
                                colors = IconButtonDefaults.filledTonalIconButtonColors(
                                    containerColor = if (state.isDownloaded && activeDownload == null) {
                                        MaterialTheme.colorScheme.primaryContainer
                                    } else {
                                        MaterialTheme.colorScheme.surfaceContainer
                                    },
                                    contentColor = if (state.isDownloaded && activeDownload == null) {
                                        MaterialTheme.colorScheme.onPrimaryContainer
                                    } else {
                                        MaterialTheme.colorScheme.onSurface
                                    }
                                )
                            ) {
                                if (activeDownload != null) {
                                    val percent = activeDownload.percent.coerceIn(0, 100)
                                    Box(
                                        modifier = Modifier.fillMaxSize(),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        CircularProgressIndicator(
                                            progress = { (percent / 100f).coerceIn(0.05f, 1f) },
                                            modifier = Modifier.size(downloadRingSize),
                                            strokeWidth = 2.5.dp,
                                            colors = ProgressIndicatorDefaults.colors(
                                                indicatorColor = MaterialTheme.colorScheme.primary
                                            )
                                        )
                                        Text(
                                            text = "$percent",
                                            style = MaterialTheme.typography.labelSmall.copy(
                                                fontSize = 10.sp,
                                                fontWeight = FontWeight.Bold
                                            ),
                                            color = MaterialTheme.colorScheme.primary
                                        )
                                    }
                                } else {
                                    Icon(
                                        imageVector = if (state.isDownloaded) {
                                            HorologistIcons.DownloadDone
                                        } else {
                                            HorologistIcons.Download
                                        },
                                        contentDescription = if (state.isDownloaded) "已下载" else "下载当前歌曲",
                                        modifier = Modifier.size(bottomIconSize)
                                    )
                                }
                            }
                            FilledTonalIconButton(
                                onClick = { viewModel.toggleFavorite(onToast) },
                                enabled = !state.favoritePending && state.currentSong != null,
                                shapes = IconButtonDefaults.animatedShapes(),
                                modifier = Modifier.size(bottomButtonSize),
                                colors = IconButtonDefaults.filledTonalIconButtonColors(
                                    containerColor = if (state.isFavorited) {
                                        MaterialTheme.colorScheme.primaryContainer
                                    } else {
                                        MaterialTheme.colorScheme.surfaceContainer
                                    },
                                    contentColor = if (state.isFavorited) {
                                        MaterialTheme.colorScheme.onPrimaryContainer
                                    } else {
                                        MaterialTheme.colorScheme.onSurface
                                    }
                                )
                            ) {
                                if (state.favoritePending) {
                                    CircularProgressIndicator(
                                        modifier = Modifier.size(bottomIconSize),
                                        strokeWidth = 2.dp,
                                        colors = ProgressIndicatorDefaults.colors(
                                            indicatorColor = MaterialTheme.colorScheme.primary
                                        )
                                    )
                                } else {
                                    Icon(
                                        imageVector = if (state.isFavorited) {
                                            HorologistIcons.Favorite
                                        } else {
                                            HorologistIcons.FavoriteBorder
                                        },
                                        contentDescription = if (state.isFavorited) "已收藏" else "收藏",
                                        tint = if (state.isFavorited) {
                                            Color(0xFFFF4081)
                                        } else {
                                            MaterialTheme.colorScheme.onSurface
                                        },
                                        modifier = Modifier.size(bottomIconSize)
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

private val SleepTimerBadgeShape = RoundedCornerShape(50)

@Composable
private fun SleepTimerBadge(
    endElapsedRealtimeMs: Long,
    isVisible: Boolean,
    isAppResumed: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    var remainingMs by remember(endElapsedRealtimeMs) {
        mutableLongStateOf((endElapsedRealtimeMs - SystemClock.elapsedRealtime()).coerceAtLeast(0L))
    }

    LaunchedEffect(endElapsedRealtimeMs, isVisible, isAppResumed) {
        remainingMs = (endElapsedRealtimeMs - SystemClock.elapsedRealtime()).coerceAtLeast(0L)
        if (!isVisible || !isAppResumed) return@LaunchedEffect
        while (remainingMs > 0L) {
            delay(1000L)
            remainingMs = (endElapsedRealtimeMs - SystemClock.elapsedRealtime()).coerceAtLeast(0L)
        }
    }

    if (remainingMs <= 0L) return

    Row(
        modifier = modifier
            .clip(SleepTimerBadgeShape)
            .background(MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.92f))
            .border(
                width = 1.dp,
                color = MaterialTheme.colorScheme.primary.copy(alpha = 0.55f),
                shape = SleepTimerBadgeShape
            )
            .clickable(onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 2.dp),
        horizontalArrangement = Arrangement.spacedBy(3.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            imageVector = Icons.Default.Timer,
            contentDescription = "定时播放",
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(11.dp)
        )
        Text(
            text = formatSleepTimerCountdown(remainingMs),
            style = MaterialTheme.typography.labelSmall.copy(
                fontSize = 10.sp,
                lineHeight = 12.sp
            ),
            color = MaterialTheme.colorScheme.primary,
            maxLines = 1
        )
    }
}
