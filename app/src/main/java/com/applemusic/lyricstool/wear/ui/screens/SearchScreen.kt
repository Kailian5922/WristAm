package com.applemusic.lyricstool.wear.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.filled.PlaylistAdd
import androidx.compose.material.icons.automirrored.filled.QueueMusic
import androidx.compose.material.icons.filled.Album
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.wear.compose.foundation.lazy.TransformingLazyColumn
import androidx.wear.compose.foundation.lazy.itemsIndexed
import androidx.wear.compose.foundation.lazy.rememberTransformingLazyColumnState
import androidx.wear.compose.material3.Card
import androidx.wear.compose.material3.FilledTonalButton
import androidx.wear.compose.material3.FilledTonalIconButton
import androidx.wear.compose.material3.Icon
import androidx.wear.compose.material3.IconButton
import androidx.wear.compose.material3.ListHeader
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.OutlinedButton
import androidx.wear.compose.material3.ScreenScaffold
import androidx.wear.compose.material3.Text
import coil.compose.AsyncImage
import com.applemusic.android.apple.AppleTopResult
import com.applemusic.lyricstool.wear.data.containsSong
import com.applemusic.lyricstool.wear.data.findFor
import com.applemusic.lyricstool.wear.data.toSongHit
import com.applemusic.lyricstool.wear.ui.components.HorologistIcons
import com.applemusic.lyricstool.wear.ui.components.SongDownloadActionButton
import com.applemusic.lyricstool.wear.ui.components.WearBackHeader
import com.applemusic.lyricstool.wear.ui.components.WearDownloadLinearProgressBar
import com.applemusic.lyricstool.wear.viewmodel.SearchViewModel
import com.applemusic.lyricstool.wear.viewmodel.SearchedAlbum

@Composable
fun SearchScreen(
    viewModel: SearchViewModel,
    onBack: () -> Unit,
    onPlayed: () -> Unit,
    onOpenArtist: (artistName: String, artistId: String) -> Unit,
    onOpenAlbum: (SearchedAlbum) -> Unit,
    onOpenPlaylist: (String) -> Unit,
    onToast: (String, Boolean) -> Unit
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val listState = rememberTransformingLazyColumnState()

    val hasAnyResults = state.topResults.isNotEmpty() ||
        state.artists.isNotEmpty() ||
        state.albums.isNotEmpty() ||
        state.playlists.isNotEmpty() ||
        state.stations.isNotEmpty() ||
        state.results.isNotEmpty()

    fun openTopResult(top: AppleTopResult) {
        when (top.kind) {
            "artists" -> top.artist?.let { onOpenArtist(it.name, it.id) }
            "albums" -> top.album?.let { a ->
                onOpenAlbum(
                    SearchedAlbum(
                        id = a.id,
                        name = a.name,
                        artistName = a.artistName,
                        artistId = a.artistId,
                        artworkUrl = a.artworkUrl,
                        year = a.year,
                        trackCount = a.trackCount,
                        storefront = a.catalogStorefront,
                        isLibrary = a.isLibrary
                    )
                )
            }
            "songs" -> top.song?.let { s ->
                viewModel.playSong(s.toSongHit())
                onPlayed()
            }
            "playlists" -> top.playlist?.let { p -> onOpenPlaylist(p.id) }
            "stations" -> top.station?.let { st ->
                viewModel.startStation(st, onPlayed = onPlayed, onToast = onToast)
            }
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
            item(key = "search_header") {
                WearBackHeader(title = "搜索", onBack = onBack)
            }

            item(key = "search_input") {
                OutlinedTextField(
                    value = state.query,
                    onValueChange = viewModel::onQueryChanged,
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text(if (state.searchByLyrics) "输入歌词片段" else "歌名/歌手/专辑/歌单") },
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                    keyboardActions = KeyboardActions(onSearch = { viewModel.performSearch() }),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedTextColor = Color.White,
                        unfocusedTextColor = Color.White,
                        focusedBorderColor = MaterialTheme.colorScheme.primary,
                        unfocusedBorderColor = Color(0xFF444444),
                        focusedContainerColor = Color(0xFF1E1E1E),
                        unfocusedContainerColor = Color(0xFF1E1E1E)
                    ),
                    singleLine = true
                )
            }

            item(key = "search_actions") {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    FilledTonalButton(
                        onClick = viewModel::performSearch,
                        enabled = !state.searching && state.query.isNotBlank(),
                        modifier = Modifier.weight(1f)
                    ) {
                        Text(if (state.searching) "搜索中…" else "搜索")
                    }
                    OutlinedButton(
                        onClick = viewModel::toggleSearchByLyrics,
                        modifier = Modifier.weight(1f)
                    ) {
                        Text(
                            text = if (state.searchByLyrics) "搜歌词:开" else "搜歌词:关",
                            style = MaterialTheme.typography.labelSmall
                        )
                    }
                }
            }

            // 实时官方联想词与热门直达（输入中、尚未提交搜索时展示，大幅减少手表小屏打字）
            if (!state.searchByLyrics && !state.searching && state.suggestions.isNotEmpty()) {
                item(key = "search_suggestions_hdr") {
                    ListHeader(modifier = Modifier.fillMaxWidth()) {
                        Text("搜索建议", style = MaterialTheme.typography.labelMedium)
                    }
                }
                itemsIndexed(
                    items = state.suggestions,
                    key = { idx, s -> "sug_${s.kind}_${s.searchTerm}_$idx" }
                ) { _, sug ->
                    val top = sug.topResult
                    if (top != null) {
                        TopResultCard(
                            top = top,
                            badgeSuffix = "直达",
                            onClick = { openTopResult(top) }
                        )
                    } else if (sug.searchTerm.isNotBlank()) {
                        Card(
                            onClick = { viewModel.searchTerm(sug.searchTerm) },
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 2.dp)
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 10.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Search,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(16.dp)
                                )
                                Spacer(modifier = Modifier.width(8.dp))
                                Text(
                                    text = sug.displayTerm.ifBlank { sug.searchTerm },
                                    style = MaterialTheme.typography.bodySmall,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f)
                                )
                            }
                        }
                    }
                }
            }

            // 空白态最近搜索历史（手表端一键复搜，支持单条删除与一键清空）
            if (state.query.isBlank() && !hasAnyResults && state.recentQueries.isNotEmpty()) {
                item(key = "search_history_hdr") {
                    ListHeader(modifier = Modifier.fillMaxWidth()) {
                        Text("最近搜索", style = MaterialTheme.typography.labelMedium)
                    }
                }
                itemsIndexed(
                    items = state.recentQueries,
                    key = { idx, term -> "hist_${term}_$idx" }
                ) { _, term ->
                    Card(
                        onClick = { viewModel.searchTerm(term) },
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 2.dp)
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(start = 10.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                imageVector = Icons.Default.History,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(16.dp)
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = term,
                                style = MaterialTheme.typography.bodySmall,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f)
                            )
                            IconButton(
                                onClick = { viewModel.removeHistory(term) },
                                modifier = Modifier.size(28.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Close,
                                    contentDescription = "删除历史",
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(14.dp)
                                )
                            }
                        }
                    }
                }
                item(key = "search_history_clear") {
                    OutlinedButton(
                        onClick = viewModel::clearHistory,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 4.dp)
                    ) {
                        Text("清空搜索历史", style = MaterialTheme.typography.labelSmall)
                    }
                }
            }

            if (state.status.isNotBlank()) {
                item(key = "search_status") {
                    Text(
                        text = state.status,
                        style = MaterialTheme.typography.bodySmall,
                        color = if (state.status.contains("失败")) {
                            MaterialTheme.colorScheme.error
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                        textAlign = TextAlign.Center,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 8.dp)
                    )
                }
            }

            // 最佳匹配（with=topResults）
            if (!state.searchByLyrics && state.topResults.isNotEmpty()) {
                item(key = "search_top_header") {
                    ListHeader(modifier = Modifier.fillMaxWidth()) {
                        Text("最佳匹配", style = MaterialTheme.typography.labelMedium)
                    }
                }
                itemsIndexed(
                    items = state.topResults,
                    key = { index, top -> "top_${top.kind}_$index" }
                ) { _, top ->
                    TopResultCard(
                        top = top,
                        badgeSuffix = "最佳匹配",
                        onClick = { openTopResult(top) }
                    )
                }
            }

            if (!state.searchByLyrics && state.artists.isNotEmpty()) {
                item(key = "search_artists_header") {
                    ListHeader(modifier = Modifier.fillMaxWidth()) {
                        Text("歌手", style = MaterialTheme.typography.labelMedium)
                    }
                }

                itemsIndexed(
                    items = state.artists,
                    key = { index, artist -> "artist_${artist.id}_${artist.name}_$index" }
                ) { _, artist ->
                    Card(
                        onClick = { onOpenArtist(artist.name, artist.id) },
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 2.dp)
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 8.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(40.dp)
                                    .clip(CircleShape)
                                    .background(MaterialTheme.colorScheme.primaryContainer),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Person,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onPrimaryContainer,
                                    modifier = Modifier.size(22.dp)
                                )
                                if (artist.artworkUrl.isNotBlank()) {
                                    AsyncImage(
                                        model = artist.artworkUrl,
                                        contentDescription = artist.name,
                                        modifier = Modifier.fillMaxSize(),
                                        contentScale = ContentScale.Crop
                                    )
                                }
                            }
                            Spacer(modifier = Modifier.width(10.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = artist.name,
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Text(
                                    text = artist.subtitle,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            Spacer(modifier = Modifier.width(4.dp))
                            Icon(
                                imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                                contentDescription = "进入歌手页",
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(18.dp)
                            )
                        }
                    }
                }
            }

            if (!state.searchByLyrics && state.albums.isNotEmpty()) {
                item(key = "search_albums_header") {
                    ListHeader(modifier = Modifier.fillMaxWidth()) {
                        Text("专辑", style = MaterialTheme.typography.labelMedium)
                    }
                }

                itemsIndexed(
                    items = state.albums,
                    key = { index, album -> "album_${album.id}_${album.name}_$index" }
                ) { _, album ->
                    Card(
                        onClick = { onOpenAlbum(album) },
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 2.dp)
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 8.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(38.dp)
                                    .clip(RoundedCornerShape(6.dp))
                                    .background(MaterialTheme.colorScheme.surfaceContainerHigh),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Album,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(20.dp)
                                )
                                if (album.artworkUrl.isNotBlank()) {
                                    AsyncImage(
                                        model = album.artworkUrl,
                                        contentDescription = album.name,
                                        modifier = Modifier.fillMaxSize(),
                                        contentScale = ContentScale.Crop
                                    )
                                }
                            }
                            Spacer(modifier = Modifier.width(10.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = album.name,
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.Medium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                val yearPart = if (album.year > 0) "${album.year}年" else ""
                                val subtitle = listOf(album.artistName, yearPart)
                                    .filter(String::isNotBlank)
                                    .joinToString(" · ")
                                    .ifBlank { "专辑" }
                                Text(
                                    text = subtitle,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            Spacer(modifier = Modifier.width(4.dp))
                            Icon(
                                imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                                contentDescription = "打开专辑",
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(18.dp)
                            )
                        }
                    }
                }
            }

            // 搜索歌单（支持目录与本地资料库歌单）
            if (!state.searchByLyrics && state.playlists.isNotEmpty()) {
                item(key = "search_playlists_header") {
                    ListHeader(modifier = Modifier.fillMaxWidth()) {
                        Text("歌单", style = MaterialTheme.typography.labelMedium)
                    }
                }
                itemsIndexed(
                    items = state.playlists,
                    key = { index, pl -> "pl_${pl.id}_$index" }
                ) { _, pl ->
                    Card(
                        onClick = { onOpenPlaylist(pl.id) },
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 2.dp)
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 8.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(36.dp)
                                    .clip(RoundedCornerShape(6.dp))
                                    .background(MaterialTheme.colorScheme.surfaceContainerHigh),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    imageVector = Icons.AutoMirrored.Filled.QueueMusic,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(18.dp)
                                )
                                if (pl.artworkUrl.isNotBlank()) {
                                    AsyncImage(
                                        model = pl.artworkUrl,
                                        contentDescription = pl.name,
                                        modifier = Modifier.fillMaxSize(),
                                        contentScale = ContentScale.Crop
                                    )
                                }
                            }
                            Spacer(modifier = Modifier.width(10.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = pl.name.ifBlank { "歌单" },
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.Medium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                val sub = pl.description.ifBlank {
                                    if (pl.isLibrary) "资料库歌单" else "Apple Music 歌单"
                                }
                                Text(
                                    text = sub,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            Spacer(modifier = Modifier.width(4.dp))
                            Icon(
                                imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                                contentDescription = "打开歌单",
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(18.dp)
                            )
                        }
                    }
                }
            }

            // 搜索电台（点击直接起播电台）
            if (!state.searchByLyrics && state.stations.isNotEmpty()) {
                item(key = "search_stations_header") {
                    ListHeader(modifier = Modifier.fillMaxWidth()) {
                        Text("电台", style = MaterialTheme.typography.labelMedium)
                    }
                }
                itemsIndexed(
                    items = state.stations,
                    key = { index, st -> "st_${st.id}_$index" }
                ) { _, st ->
                    val starting = state.startingStationId == st.id
                    Card(
                        onClick = { viewModel.startStation(st, onPlayed = onPlayed, onToast = onToast) },
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 2.dp)
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 8.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(36.dp)
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(MaterialTheme.colorScheme.secondaryContainer),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    imageVector = HorologistIcons.Radio,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onSecondaryContainer,
                                    modifier = Modifier.size(18.dp)
                                )
                                if (st.artworkUrl.isNotBlank()) {
                                    AsyncImage(
                                        model = st.artworkUrl,
                                        contentDescription = st.name,
                                        modifier = Modifier.fillMaxSize(),
                                        contentScale = ContentScale.Crop
                                    )
                                }
                            }
                            Spacer(modifier = Modifier.width(10.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = st.name,
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.Medium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Text(
                                    text = if (starting) {
                                        "正在启动电台…"
                                    } else {
                                        st.subtitle.ifBlank { if (st.isLive) "直播电台" else "Apple Music 电台" }
                                    },
                                    style = MaterialTheme.typography.labelSmall,
                                    color = if (starting) {
                                        MaterialTheme.colorScheme.primary
                                    } else {
                                        MaterialTheme.colorScheme.onSurfaceVariant
                                    },
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                    }
                }
            }

            if (state.results.isNotEmpty() && !state.searchByLyrics &&
                (state.topResults.isNotEmpty() || state.artists.isNotEmpty() || state.albums.isNotEmpty() ||
                    state.playlists.isNotEmpty() || state.stations.isNotEmpty())
            ) {
                item(key = "search_songs_header") {
                    ListHeader(modifier = Modifier.fillMaxWidth()) {
                        Text("歌曲", style = MaterialTheme.typography.labelMedium)
                    }
                }
            }

            itemsIndexed(
                items = state.results,
                key = { index, song -> "${song.id}_$index" }
            ) { _, song ->
                val isDownloaded = state.downloadedIds.containsSong(song)
                val activeDownload = state.activeDownloads.findFor(song)

                Card(
                    onClick = {
                        viewModel.playSong(song)
                        onPlayed()
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 2.dp)
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(8.dp),
                        verticalArrangement = Arrangement.spacedBy(5.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = song.title,
                                    style = MaterialTheme.typography.bodyMedium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Text(
                                    text = if (activeDownload != null) {
                                        "${activeDownload.stageLabel} · ${activeDownload.percent.coerceIn(0, 100)}%"
                                    } else {
                                        song.artist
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
                                val lyricSnippet = if (state.searchByLyrics && activeDownload == null) {
                                    state.lyricSnippets[song.id].orEmpty()
                                } else {
                                    ""
                                }
                                if (lyricSnippet.isNotBlank()) {
                                    Text(
                                        text = "「$lyricSnippet」",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.primary.copy(alpha = 0.85f),
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }
                            Spacer(modifier = Modifier.width(4.dp))
                            SongDownloadActionButton(
                                activeDownload = activeDownload,
                                isDownloaded = isDownloaded,
                                onDownload = { viewModel.downloadSong(song) }
                            )
                            Spacer(modifier = Modifier.width(4.dp))
                            FilledTonalIconButton(
                                onClick = { viewModel.playNext(song, onToast) },
                                modifier = Modifier.size(32.dp)
                            ) {
                                Icon(
                                    Icons.AutoMirrored.Filled.PlaylistAdd,
                                    contentDescription = "下一首播放",
                                    modifier = Modifier.size(18.dp)
                                )
                            }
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

@Composable
private fun TopResultCard(
    top: AppleTopResult,
    badgeSuffix: String,
    onClick: () -> Unit
) {
    val title: String
    val subtitle: String
    val artworkUrl: String
    val isCircle: Boolean
    val fallbackIcon = when (top.kind) {
        "artists" -> {
            title = top.artist?.name.orEmpty()
            subtitle = "歌手 · $badgeSuffix"
            artworkUrl = top.artist?.artworkUrl.orEmpty()
            isCircle = true
            Icons.Default.Person
        }
        "albums" -> {
            title = top.album?.name.orEmpty()
            subtitle = listOf("专辑", top.album?.artistName.orEmpty())
                .filter(String::isNotBlank)
                .joinToString(" · ")
            artworkUrl = top.album?.artworkUrl.orEmpty()
            isCircle = false
            Icons.Default.Album
        }
        "playlists" -> {
            title = top.playlist?.name.orEmpty()
            subtitle = "歌单 · $badgeSuffix"
            artworkUrl = top.playlist?.artworkUrl.orEmpty()
            isCircle = false
            Icons.AutoMirrored.Filled.QueueMusic
        }
        "stations" -> {
            title = top.station?.name.orEmpty()
            subtitle = "电台 · $badgeSuffix"
            artworkUrl = top.station?.artworkUrl.orEmpty()
            isCircle = false
            HorologistIcons.Radio
        }
        else -> {
            title = top.song?.name.orEmpty()
            subtitle = listOf("歌曲", top.song?.artistName.orEmpty())
                .filter(String::isNotBlank)
                .joinToString(" · ")
            artworkUrl = top.song?.artworkUrl.orEmpty()
            isCircle = false
            Icons.Default.MusicNote
        }
    }
    if (title.isBlank()) return

    Card(
        onClick = onClick,
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 2.dp)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 8.dp, vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .size(40.dp)
                    .clip(if (isCircle) CircleShape else RoundedCornerShape(8.dp))
                    .background(MaterialTheme.colorScheme.primaryContainer),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = fallbackIcon,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onPrimaryContainer,
                    modifier = Modifier.size(20.dp)
                )
                if (artworkUrl.isNotBlank()) {
                    AsyncImage(
                        model = artworkUrl,
                        contentDescription = title,
                        modifier = Modifier.fillMaxSize(),
                        contentScale = ContentScale.Crop
                    )
                }
            }
            Spacer(modifier = Modifier.width(10.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            Spacer(modifier = Modifier.width(4.dp))
            Icon(
                imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(18.dp)
            )
        }
    }
}
