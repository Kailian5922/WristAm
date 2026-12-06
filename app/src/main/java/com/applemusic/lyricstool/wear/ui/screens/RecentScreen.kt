package com.applemusic.lyricstool.wear.ui.screens

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.wear.compose.foundation.lazy.TransformingLazyColumn
import androidx.wear.compose.foundation.lazy.itemsIndexed
import androidx.wear.compose.foundation.lazy.rememberTransformingLazyColumnState
import androidx.wear.compose.material3.Card
import androidx.wear.compose.material3.ListHeader
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.OutlinedButton
import androidx.wear.compose.material3.ScreenScaffold
import androidx.wear.compose.material3.Text
import coil.compose.AsyncImage
import com.applemusic.android.apple.ShelfItem
import com.applemusic.lyricstool.wear.ui.components.WearBackHeader
import com.applemusic.lyricstool.wear.viewmodel.RecentViewModel

@Composable
fun RecentScreen(
    viewModel: RecentViewModel,
    onBack: () -> Unit,
    onPlayed: () -> Unit,
    onOpenAlbum: (ShelfItem) -> Unit,
    onOpenPlaylist: (String) -> Unit,
    onToast: (String, Boolean) -> Unit
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val listState = rememberTransformingLazyColumnState()

    fun handleShelfItemClick(item: ShelfItem) {
        when {
            item.isStation -> viewModel.startStation(item, onPlayed, onToast)
            item.isAlbum -> onOpenAlbum(item)
            item.isPlaylist -> {
                val targetId = item.relatedCatalogId.ifBlank { item.id }
                if (targetId.isNotBlank()) onOpenPlaylist(targetId)
            }
            else -> onToast("暂不支持直接打开此项目", false)
        }
    }

    ScreenScaffold(scrollState = listState) { contentPadding ->
        TransformingLazyColumn(
            state = listState,
            contentPadding = contentPadding,
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 10.dp)
        ) {
            item(key = "recent_header") {
                WearBackHeader(title = "最近播放", onBack = onBack)
            }

            if (state.loading && !state.loadedOnce) {
                item(key = "recent_loading") {
                    Text(
                        text = "正在同步最近播放…",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.padding(vertical = 12.dp)
                    )
                }
            }

            if (state.pins.isNotEmpty()) {
                item(key = "hdr_pins") {
                    ListHeader(modifier = Modifier.fillMaxWidth()) {
                        Text("置顶", style = MaterialTheme.typography.labelMedium)
                    }
                }
                itemsIndexed(
                    items = state.pins,
                    key = { idx, it -> "pin_${idx}_${it.id}" }
                ) { _, item ->
                    RecentShelfCard(item = item, onClick = { handleShelfItemClick(item) })
                }
            }

            if (state.recentTracks.isNotEmpty()) {
                item(key = "hdr_tracks") {
                    ListHeader(modifier = Modifier.fillMaxWidth()) {
                        Text("最近播放单曲", style = MaterialTheme.typography.labelMedium)
                    }
                }
                itemsIndexed(
                    items = state.recentTracks,
                    key = { idx, row -> "trk_${idx}_${row.uri}" }
                ) { idx, row ->
                    Card(
                        onClick = {
                            viewModel.playRecentTracks(state.recentTracks, idx)
                            onPlayed()
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 2.dp)
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            if (row.coverUrl.isNotBlank()) {
                                AsyncImage(
                                    model = row.coverUrl,
                                    contentDescription = null,
                                    modifier = Modifier
                                        .size(34.dp)
                                        .clip(RoundedCornerShape(6.dp)),
                                    contentScale = ContentScale.Crop
                                )
                                Spacer(modifier = Modifier.width(8.dp))
                            }
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = row.title,
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.Medium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                if (row.artist.isNotBlank()) {
                                    Text(
                                        text = row.artist,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }
                        }
                    }
                }
            }

            if (state.recentlyPlayed.isNotEmpty()) {
                item(key = "hdr_played") {
                    ListHeader(modifier = Modifier.fillMaxWidth()) {
                        Text("最近收听", style = MaterialTheme.typography.labelMedium)
                    }
                }
                itemsIndexed(
                    items = state.recentlyPlayed,
                    key = { idx, it -> "rp_${idx}_${it.id}" }
                ) { _, item ->
                    RecentShelfCard(item = item, onClick = { handleShelfItemClick(item) })
                }
            }

            if (state.recentlyAdded.isNotEmpty()) {
                item(key = "hdr_added") {
                    ListHeader(modifier = Modifier.fillMaxWidth()) {
                        Text("最近添加", style = MaterialTheme.typography.labelMedium)
                    }
                }
                itemsIndexed(
                    items = state.recentlyAdded,
                    key = { idx, it -> "ra_${idx}_${it.id}" }
                ) { _, item ->
                    RecentShelfCard(item = item, onClick = { handleShelfItemClick(item) })
                }
            }

            if (!state.loading &&
                state.pins.isEmpty() &&
                state.recentTracks.isEmpty() &&
                state.recentlyPlayed.isEmpty() &&
                state.recentlyAdded.isEmpty()
            ) {
                item(key = "recent_empty") {
                    Text(
                        text = state.errorMessage ?: "暂无最近播放记录",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(vertical = 16.dp)
                    )
                }
            }

            item(key = "recent_refresh") {
                OutlinedButton(
                    enabled = !state.loading,
                    onClick = viewModel::refresh,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 6.dp)
                ) {
                    Text(if (state.loading) "刷新中…" else "刷新记录")
                }
            }
        }
    }
}

@Composable
private fun RecentShelfCard(
    item: ShelfItem,
    onClick: () -> Unit
) {
    Card(
        onClick = onClick,
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 2.dp)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (item.artwork.isNotBlank()) {
                AsyncImage(
                    model = item.artwork,
                    contentDescription = null,
                    modifier = Modifier
                        .size(36.dp)
                        .clip(RoundedCornerShape(8.dp)),
                    contentScale = ContentScale.Crop
                )
                Spacer(modifier = Modifier.width(8.dp))
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = item.title,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                val sub = item.subtitle.ifBlank { item.creator }.ifBlank { item.badge }
                if (sub.isNotBlank()) {
                    Text(
                        text = sub,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }
    }
}
