package com.applemusic.lyricstool.wear.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.Hyphens
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.wear.compose.foundation.lazy.TransformingLazyColumn
import androidx.wear.compose.foundation.lazy.itemsIndexed
import androidx.wear.compose.foundation.lazy.rememberTransformingLazyColumnState
import androidx.wear.compose.material3.Card
import androidx.wear.compose.material3.CardDefaults
import androidx.wear.compose.material3.EdgeButton
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.ScreenScaffold
import androidx.wear.compose.material3.SurfaceTransformation
import androidx.wear.compose.material3.Text
import androidx.wear.compose.material3.lazy.rememberTransformationSpec
import androidx.wear.compose.material3.lazy.transformedHeight
import com.applemusic.android.apple.AppleLibrarySync
import com.applemusic.lyricstool.data.SongHit
import com.applemusic.lyricstool.wear.data.containsSong
import com.applemusic.lyricstool.wear.data.findFor
import com.applemusic.lyricstool.wear.data.toSongHit
import com.applemusic.lyricstool.wear.ui.components.SongDownloadActionButton
import com.applemusic.lyricstool.wear.ui.components.WearBackHeader
import com.applemusic.lyricstool.wear.ui.components.WearDownloadLinearProgressBar
import com.applemusic.lyricstool.wear.viewmodel.BrowseViewModel

@Suppress("UNUSED_PARAMETER")
@Composable
fun LibrarySongsScreen(
    browseViewModel: BrowseViewModel,
    onBack: () -> Unit,
    onPlaySong: (SongHit) -> Unit,
    onPlayQueue: (List<AppleLibrarySync.SongRow>, Int) -> Unit
) {
    val state by browseViewModel.uiState.collectAsStateWithLifecycle()
    val songs = state.librarySongs
    val listState = rememberTransformingLazyColumnState()
    val transformationSpec = rememberTransformationSpec()
    var visibleLimit by remember { mutableIntStateOf(20) }

    ScreenScaffold(
        scrollState = listState,
        edgeButton = {
            if (songs.size > visibleLimit) {
                EdgeButton(
                    onClick = { visibleLimit += 25 }
                ) {
                    Text("更多 (${songs.size - visibleLimit})")
                }
            }
        }
    ) { contentPadding ->
        TransformingLazyColumn(
            state = listState,
            contentPadding = contentPadding,
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 10.dp)
        ) {
            item(key = "lib_header") {
                WearBackHeader(title = "资料库 (${songs.size})", onBack = onBack)
            }

            if (songs.isEmpty()) {
                item(key = "lib_empty") {
                    Text(
                        text = "资料库为空，可在上一页点击“全库刷新同步”",
                        style = MaterialTheme.typography.bodySmall.copy(hyphens = Hyphens.Auto),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 20.dp)
                    )
                }
            } else {
                val displayed = songs.take(visibleLimit)
                itemsIndexed(
                    items = displayed,
                    key = { index, row -> "${row.uri.ifBlank { row.appleId }}_$index" }
                ) { index, row ->
                    val hit = row.toSongHit()
                    val isDownloaded = state.downloadedIds.containsSong(hit)
                    val activeDownload = state.activeDownloads.findFor(hit)

                    Card(
                        onClick = {
                            // 传入完整资料库列表而非截断后的 10/20 首，防止队列被莫名截断
                            onPlayQueue(songs, index)
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .transformedHeight(this, transformationSpec)
                            .minimumVerticalContentPadding(CardDefaults.minimumVerticalListContentPadding),
                        transformation = SurfaceTransformation(transformationSpec)
                    ) {
                        Column(
                            modifier = Modifier.fillMaxWidth(),
                            verticalArrangement = Arrangement.spacedBy(5.dp)
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = row.title,
                                        style = MaterialTheme.typography.bodyMedium.copy(hyphens = Hyphens.Auto),
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    Text(
                                        text = if (activeDownload != null) {
                                            "${activeDownload.stageLabel} · ${activeDownload.percent.coerceIn(0, 100)}%"
                                        } else {
                                            row.artist
                                        },
                                        style = MaterialTheme.typography.labelSmall,
                                        color = if (activeDownload != null) {
                                            MaterialTheme.colorScheme.primary
                                        } else {
                                            MaterialTheme.colorScheme.onSurfaceVariant
                                        },
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                                Spacer(modifier = Modifier.width(6.dp))
                                SongDownloadActionButton(
                                    activeDownload = activeDownload,
                                    isDownloaded = isDownloaded,
                                    onDownload = { browseViewModel.downloadSong(hit) }
                                )
                            }
                            if (activeDownload != null) {
                                WearDownloadLinearProgressBar(
                                    percent = activeDownload.percent,
                                    barHeight = 3.dp
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}
