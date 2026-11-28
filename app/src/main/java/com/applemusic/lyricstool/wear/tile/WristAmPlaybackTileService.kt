package com.applemusic.lyricstool.wear.tile

import android.content.Context
import androidx.wear.protolayout.ActionBuilders
import androidx.wear.protolayout.DimensionBuilders.expand
import androidx.wear.protolayout.DimensionBuilders.dp
import androidx.wear.protolayout.LayoutElementBuilders
import androidx.wear.protolayout.ModifiersBuilders
import androidx.wear.protolayout.ResourceBuilders
import androidx.wear.protolayout.TimelineBuilders
import androidx.wear.protolayout.material3.ButtonDefaults.filledTonalButtonColors
import androidx.wear.protolayout.material3.Typography
import androidx.wear.protolayout.material3.button
import androidx.wear.protolayout.material3.buttonGroup
import androidx.wear.protolayout.material3.materialScope
import androidx.wear.protolayout.material3.primaryLayout
import androidx.wear.protolayout.material3.text
import androidx.wear.protolayout.material3.textButton
import androidx.wear.protolayout.material3.textEdgeButton
import androidx.wear.protolayout.modifiers.LayoutModifier
import androidx.wear.protolayout.modifiers.contentDescription
import androidx.wear.protolayout.types.layoutString
import androidx.wear.tiles.RequestBuilders
import androidx.wear.tiles.TileBuilders
import androidx.wear.tiles.TileService
import com.applemusic.android.apple.MusicRepository
import com.applemusic.android.player.PlaybackEngine
import com.applemusic.android.util.Logx
import com.applemusic.lyricstool.wear.EncryptedTokenStore
import com.applemusic.lyricstool.wear.WearLyricsActivity
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import org.json.JSONObject

/**
 * WristAM 快捷播放功能块（Wear OS Tiles + ProtoLayout Material 3）：
 * - 零网络请求、离线优先：直接读取本地播放快照与已下载计数，严格遵守功耗指南（停用高频自动刷新）；
 * - 遵循质量标准 WO-V9：未登录时展示清晰登录引导与一键进入登录按钮；
 * - 已登录时展示当前/上次播放歌曲，支持一键「继续播放 / 暂停」、「个性电台」、「离线歌曲」直达；
 * - 遵循无障碍规范：所有按钮均配备简洁准确的 `contentDescription`。
 */
class WristAmPlaybackTileService : TileService() {

    private data class TileSnapshot(
        val signedIn: Boolean,
        val songTitle: String,
        val songArtist: String,
        val isPlaying: Boolean,
        val downloadedCount: Int
    )

    override fun onTileRequest(requestParams: RequestBuilders.TileRequest): ListenableFuture<TileBuilders.Tile> {
        val snap = readLocalSnapshot()
        val rootElement = buildTileLayout(requestParams, snap)
        val timeline = TimelineBuilders.Timeline.fromLayoutElement(rootElement)
        val tile = TileBuilders.Tile.Builder()
            .setResourcesVersion(RESOURCES_VERSION)
            // 仅由播放/登录/下载状态变化时主动 requestUpdate，停用频繁自动轮询省电
            .setFreshnessIntervalMillis(0L)
            .setTileTimeline(timeline)
            .build()
        return Futures.immediateFuture(tile)
    }

    override fun onTileResourcesRequest(
        requestParams: RequestBuilders.ResourcesRequest
    ): ListenableFuture<ResourceBuilders.Resources> {
        val resources = ResourceBuilders.Resources.Builder()
            .setVersion(RESOURCES_VERSION)
            .build()
        return Futures.immediateFuture(resources)
    }

    private fun buildTileLayout(
        requestParams: RequestBuilders.TileRequest,
        snap: TileSnapshot
    ): LayoutElementBuilders.LayoutElement =
        materialScope(
            context = this,
            deviceConfiguration = requestParams.deviceConfiguration,
            allowDynamicTheme = true
        ) {
            if (!snap.signedIn) {
                // WO-V9：未登录态提示用户登录
                primaryLayout(
                    titleSlot = {
                        text(
                            text = "WristAM".layoutString,
                            typography = Typography.TITLE_SMALL,
                            color = colorScheme.primary,
                            maxLines = 1
                        )
                    },
                    mainSlot = {
                        text(
                            text = "登录后即可畅听 Apple Music 与同步逐字歌词".layoutString,
                            typography = Typography.BODY_MEDIUM,
                            color = colorScheme.onSurfaceVariant,
                            maxLines = 3
                        )
                    },
                    bottomSlot = {
                        textEdgeButton(
                            onClick = launchActivityClickable(
                                id = "tile_sign_in",
                                tileAction = WearLyricsActivity.ACTION_TILE_OPEN_LOGIN
                            ),
                            modifier = LayoutModifier.contentDescription("登录 WristAM"),
                            labelContent = {
                                text(
                                    text = "去登录".layoutString,
                                    maxLines = 1
                                )
                            }
                        )
                    }
                )
            } else {
                val primaryLabel = snap.songTitle.ifBlank { "继续聆听" }
                val secondaryLabel = when {
                    snap.isPlaying && snap.songArtist.isNotBlank() -> "正在播放 · ${snap.songArtist}"
                    snap.isPlaying -> "正在播放"
                    snap.songArtist.isNotBlank() -> snap.songArtist
                    else -> "点按打开 WristAM"
                }
                val offlineLabel = if (snap.downloadedCount > 0) {
                    "离线(${snap.downloadedCount})"
                } else {
                    "离线"
                }

                primaryLayout(
                    titleSlot = {
                        text(
                            text = "WristAM".layoutString,
                            typography = Typography.LABEL_SMALL,
                            color = colorScheme.primary,
                            maxLines = 1
                        )
                    },
                    mainSlot = {
                        LayoutElementBuilders.Column.Builder()
                            .setWidth(expand())
                            .addContent(
                                button(
                                    onClick = launchActivityClickable(
                                        id = "tile_open_player",
                                        tileAction = PlaybackEngine.ACTION_OPEN_NOW_PLAYING
                                    ),
                                    modifier = LayoutModifier.contentDescription("打开当前播放：$primaryLabel"),
                                    width = expand(),
                                    colors = filledTonalButtonColors(),
                                    labelContent = {
                                        text(
                                            text = primaryLabel.layoutString,
                                            typography = Typography.TITLE_SMALL,
                                            maxLines = 1
                                        )
                                    },
                                    secondaryLabelContent = {
                                        text(
                                            text = secondaryLabel.layoutString,
                                            typography = Typography.LABEL_SMALL,
                                            maxLines = 1
                                        )
                                    }
                                )
                            )
                            .addContent(
                                LayoutElementBuilders.Spacer.Builder()
                                    .setHeight(dp(4f))
                                    .build()
                            )
                            .addContent(
                                buttonGroup(width = expand()) {
                                    buttonGroupItem {
                                        textButton(
                                            onClick = launchActivityClickable(
                                                id = "tile_radio",
                                                tileAction = WearLyricsActivity.ACTION_TILE_OPEN_RADIO
                                            ),
                                            modifier = LayoutModifier.contentDescription("打开个性电台"),
                                            width = expand(),
                                            colors = filledTonalButtonColors(),
                                            labelContent = {
                                                text(
                                                    text = "电台".layoutString,
                                                    typography = Typography.LABEL_MEDIUM,
                                                    maxLines = 1
                                                )
                                            }
                                        )
                                    }
                                    buttonGroupItem {
                                        textButton(
                                            onClick = launchActivityClickable(
                                                id = "tile_downloads",
                                                tileAction = WearLyricsActivity.ACTION_TILE_OPEN_DOWNLOADS
                                            ),
                                            modifier = LayoutModifier.contentDescription("打开已下载歌曲"),
                                            width = expand(),
                                            colors = filledTonalButtonColors(),
                                            labelContent = {
                                                text(
                                                    text = offlineLabel.layoutString,
                                                    typography = Typography.LABEL_MEDIUM,
                                                    maxLines = 1
                                                )
                                            }
                                        )
                                    }
                                }
                            )
                            .build()
                    },
                    bottomSlot = {
                        textEdgeButton(
                            onClick = launchActivityClickable(
                                id = "tile_play_pause",
                                tileAction = WearLyricsActivity.ACTION_TILE_PLAY_PAUSE
                            ),
                            modifier = LayoutModifier.contentDescription(
                                if (snap.isPlaying) "暂停播放" else "继续播放"
                            ),
                            labelContent = {
                                text(
                                    text = (if (snap.isPlaying) "暂停" else "继续播放").layoutString,
                                    maxLines = 1
                                )
                            }
                        )
                    }
                )
            }
        }

    private fun launchActivityClickable(id: String, tileAction: String): ModifiersBuilders.Clickable {
        val activity = ActionBuilders.AndroidActivity.Builder()
            .setPackageName(packageName)
            .setClassName(WearLyricsActivity::class.java.name)
            .addKeyToExtraMapping(
                WearLyricsActivity.EXTRA_TILE_ACTION,
                ActionBuilders.AndroidStringExtra.Builder().setValue(tileAction).build()
            )
            .build()
        val launch = ActionBuilders.LaunchAction.Builder()
            .setAndroidActivity(activity)
            .build()
        return ModifiersBuilders.Clickable.Builder()
            .setId(id)
            .setOnClick(launch)
            .build()
    }

    private fun readLocalSnapshot(): TileSnapshot {
        val signedIn = try {
            !EncryptedTokenStore(applicationContext).load().isNullOrBlank()
        } catch (_: Throwable) {
            false
        }
        if (!signedIn) {
            return TileSnapshot(
                signedIn = false,
                songTitle = "",
                songArtist = "",
                isPlaying = false,
                downloadedCount = 0
            )
        }

        val liveSnap = PlaybackEngine.stateFlow.value
        val liveSong = liveSnap.currentSong ?: liveSnap.targetSong
        var title = liveSong?.title.orEmpty()
        var artist = liveSong?.artist.orEmpty()
        val isPlaying = liveSnap.isPlaying

        if (title.isBlank()) {
            // 进程冷启动仅拉起 TileService 时从本地持久化播放快照读取最后播放曲目，零网络开销
            try {
                val encoded = applicationContext
                    .getSharedPreferences("playback_state", Context.MODE_PRIVATE)
                    .getString("queue_snapshot", null)
                if (!encoded.isNullOrBlank()) {
                    val root = JSONObject(encoded)
                    val items = root.optJSONArray("items")
                    val idx = root.optInt("playingIndex", root.optInt("queueIndex", 0))
                    if (items != null && items.length() > 0) {
                        val safeIdx = idx.coerceIn(0, items.length() - 1)
                        val songObj = items.optJSONObject(safeIdx)?.optJSONObject("song")
                        if (songObj != null) {
                            title = songObj.optString("title", "")
                            artist = songObj.optString("artist", "")
                        }
                    }
                }
            } catch (_: Throwable) {
            }
        }

        val downloadedCount = try {
            if (MusicRepository.isInitialized()) {
                MusicRepository.cache.getDownloadedEntries().size
            } else {
                0
            }
        } catch (_: Throwable) {
            0
        }

        return TileSnapshot(
            signedIn = true,
            songTitle = title,
            songArtist = artist,
            isPlaying = isPlaying,
            downloadedCount = downloadedCount
        )
    }

    companion object {
        private const val TAG = "WristAmTile"
        private const val RESOURCES_VERSION = "1"

        fun requestUpdate(context: Context) {
            try {
                getUpdater(context.applicationContext)
                    .requestUpdate(WristAmPlaybackTileService::class.java)
            } catch (t: Throwable) {
                Logx.w(TAG, "请求刷新播放功能块失败：${t.message}")
            }
        }
    }
}
