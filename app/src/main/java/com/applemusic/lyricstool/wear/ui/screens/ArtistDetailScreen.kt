package com.applemusic.lyricstool.wear.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.filled.PlaylistAdd
import androidx.compose.material.icons.automirrored.filled.QueueMusic
import androidx.compose.material.icons.filled.Album
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.FavoriteBorder
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.wear.compose.foundation.lazy.TransformingLazyColumn
import androidx.wear.compose.foundation.lazy.itemsIndexed
import androidx.wear.compose.foundation.lazy.rememberTransformingLazyColumnState
import androidx.wear.compose.material3.ButtonDefaults
import androidx.wear.compose.material3.Card
import androidx.wear.compose.material3.CircularProgressIndicator
import androidx.wear.compose.material3.FilledTonalButton
import androidx.wear.compose.material3.FilledTonalIconButton
import androidx.wear.compose.material3.Icon
import androidx.wear.compose.material3.ListHeader
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.OutlinedButton
import androidx.wear.compose.material3.ProgressIndicatorDefaults
import androidx.wear.compose.material3.ScreenScaffold
import androidx.wear.compose.material3.Text
import coil.compose.AsyncImage
import com.applemusic.android.apple.AppleAlbum
import com.applemusic.android.apple.ApplePlaylist
import com.applemusic.lyricstool.wear.data.containsSong
import com.applemusic.lyricstool.wear.data.findFor
import com.applemusic.lyricstool.wear.data.toSongHit
import com.applemusic.lyricstool.wear.ui.components.HorologistIcons
import com.applemusic.lyricstool.wear.ui.components.SongDownloadActionButton
import com.applemusic.lyricstool.wear.ui.components.WearBackHeader
import com.applemusic.lyricstool.wear.ui.components.WearDownloadLinearProgressBar
import com.applemusic.lyricstool.wear.viewmodel.ArtistViewModel

@Composable
fun ArtistDetailScreen(
    viewModel: ArtistViewModel,
    onClose: () -> Unit,
    onPlayed: () -> Unit,
    onOpenAlbum: (AppleAlbum) -> Unit,
    onOpenPlaylist: (String) -> Unit,
    onOpenSimilarArtist: (String, String) -> Unit,
    onToast: (String, Boolean) -> Unit
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val listState = rememberTransformingLazyColumnState()

    val fallbackArtistName = state.artistPage?.artist?.name?.ifBlank { state.currentArtist }
        ?: state.currentArtist

    ScreenScaffold(scrollState = listState) { contentPadding ->
        TransformingLazyColumn(
            state = listState,
            contentPadding = contentPadding,
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 10.dp)
        ) {
            item(key = "artist_nav") {
                WearBackHeader(title = "歌手", onBack = onClose)
            }

            if (state.parsedArtists.size > 1) {
                item(key = "artist_switcher") {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState())
                            .padding(vertical = 4.dp),
                        horizontalArrangement = Arrangement.Center,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        state.parsedArtists.forEach { artist ->
                            val isSelected = artist.equals(state.currentArtist, ignoreCase = true)
                            FilledTonalButton(
                                onClick = { viewModel.selectArtistTab(artist) },
                                modifier = Modifier
                                    .padding(horizontal = 3.dp)
                                    .height(32.dp),
                                colors = ButtonDefaults.filledTonalButtonColors(
                                    containerColor = if (isSelected) {
                                        MaterialTheme.colorScheme.primaryContainer
                                    } else {
                                        MaterialTheme.colorScheme.surfaceContainer
                                    },
                                    contentColor = if (isSelected) {
                                        MaterialTheme.colorScheme.onPrimaryContainer
                                    } else {
                                        MaterialTheme.colorScheme.onSurfaceVariant
                                    }
                                )
                            ) {
                                Text(
                                    text = artist,
                                    style = MaterialTheme.typography.labelSmall,
                                    fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Normal,
                                    maxLines = 1
                                )
                            }
                        }
                    }
                }
            }

            item(key = "artist_hero") {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 4.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    val avatarUrl = state.artistPage?.artist?.artworkUrl?.ifBlank { null }
                        ?: state.localSongs.firstOrNull { it.coverUrl.isNotBlank() }?.coverUrl
                    if (!avatarUrl.isNullOrBlank()) {
                        AsyncImage(
                            model = avatarUrl,
                            contentDescription = null,
                            modifier = Modifier
                                .size(56.dp)
                                .clip(CircleShape),
                            contentScale = ContentScale.Crop
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                    }
                    Text(
                        text = state.artistPage?.artist?.name ?: state.currentArtist,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        textAlign = TextAlign.Center,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    val genre = state.artistPage?.artist?.genreNames?.take(2)?.joinToString(" / ")
                    if (!genre.isNullOrBlank()) {
                        Text(
                            text = genre,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            textAlign = TextAlign.Center
                        )
                    }
                }
            }

            if (state.isLoading && state.artistPage == null) {
                item(key = "artist_loading") {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 10.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = "正在载入歌手精选…",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.primary
                        )
                    }
                }
            }

            if (state.errorMessage != null && state.localSongs.isEmpty() && state.artistPage == null) {
                item(key = "artist_error") {
                    Text(
                        text = state.errorMessage.orEmpty(),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                        textAlign = TextAlign.Center,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 10.dp)
                    )
                }
            }

            val allPlayable = if (state.topSongs.isNotEmpty()) {
                state.topSongs.map { it.toSongHit() }
            } else {
                state.localSongs.map { it.toSongHit() }
            }

            if (allPlayable.isNotEmpty()) {
                item(key = "artist_play_actions") {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 3.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        FilledTonalButton(
                            onClick = {
                                viewModel.playQueue(allPlayable, 0)
                                onPlayed()
                            },
                            modifier = Modifier.weight(1f)
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.Center
                            ) {
                                Icon(
                                    imageVector = Icons.Default.PlayArrow,
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp)
                                )
                                Spacer(modifier = Modifier.width(4.dp))
                                Text("播放", style = MaterialTheme.typography.labelMedium)
                            }
                        }

                        FilledTonalButton(
                            onClick = {
                                viewModel.playQueue(allPlayable.shuffled(), 0)
                                onPlayed()
                            },
                            modifier = Modifier.weight(1f)
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.Center
                            ) {
                                Icon(
                                    imageVector = HorologistIcons.Shuffle,
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp)
                                )
                                Spacer(modifier = Modifier.width(4.dp))
                                Text("随机", style = MaterialTheme.typography.labelMedium)
                            }
                        }
                    }
                }
            }

            // 歌手快捷操作：收藏歌手 + 开启歌手专属电台
            if (state.resolvedArtistId.isNotBlank()) {
                item(key = "artist_fav_radio_actions") {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 3.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        FilledTonalButton(
                            onClick = { viewModel.toggleFavoriteArtist(onToast) },
                            enabled = !state.favoritePending,
                            modifier = Modifier.weight(1f),
                            colors = ButtonDefaults.filledTonalButtonColors(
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
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.Center
                            ) {
                                Icon(
                                    imageVector = if (state.isFavorited) {
                                        Icons.Default.Favorite
                                    } else {
                                        Icons.Default.FavoriteBorder
                                    },
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp)
                                )
                                Spacer(modifier = Modifier.width(4.dp))
                                Text(
                                    text = if (state.isFavorited) "已收藏" else "收藏",
                                    style = MaterialTheme.typography.labelSmall,
                                    maxLines = 1
                                )
                            }
                        }

                        FilledTonalButton(
                            onClick = { viewModel.startArtistRadio(onStarted = onPlayed, onToast = onToast) },
                            enabled = !state.startingRadio,
                            modifier = Modifier.weight(1f)
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.Center
                            ) {
                                Icon(
                                    imageVector = HorologistIcons.Radio,
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp)
                                )
                                Spacer(modifier = Modifier.width(4.dp))
                                Text(
                                    text = if (state.startingRadio) "开启中" else "电台",
                                    style = MaterialTheme.typography.labelSmall,
                                    maxLines = 1
                                )
                            }
                        }
                    }
                }
            }

            // 最新发布（Latest Release 高亮卡片）
            val latestRelease = state.artistPage?.latestRelease
            if (latestRelease != null && latestRelease.id.isNotBlank()) {
                item(key = "artist_latest_hdr") {
                    ListHeader(modifier = Modifier.fillMaxWidth()) {
                        Text("最新发布", style = MaterialTheme.typography.labelMedium)
                    }
                }
                item(key = "artist_latest_card") {
                    ArtistAlbumRowCard(
                        album = latestRelease,
                        badgePrefix = if (latestRelease.isSingle) "单曲" else "新专辑",
                        onClick = {
                            onOpenAlbum(
                                latestRelease.copy(
                                    artistName = latestRelease.artistName.ifBlank { fallbackArtistName },
                                    artistId = latestRelease.artistId.ifBlank { state.resolvedArtistId }
                                )
                            )
                        }
                    )
                }
            }

            // 热门歌曲（每页 5 首 + 显式点击加载更多，点卡片播放队列，右侧支持下载与插播下一首）
            if (state.topSongs.isNotEmpty()) {
                item(key = "artist_top_hdr") {
                    ListHeader(modifier = Modifier.fillMaxWidth()) {
                        Text("热门歌曲 (${state.topSongs.size})", style = MaterialTheme.typography.labelMedium)
                    }
                }
                itemsIndexed(
                    items = state.topSongs,
                    key = { index, song -> "top_${song.id}_$index" }
                ) { index, song ->
                    val hit = song.toSongHit()
                    val isDownloaded = state.downloadedIds.containsSong(hit)
                    val activeDownload = state.activeDownloads.findFor(hit)

                    Card(
                        onClick = {
                            val hits = state.topSongs.map { it.toSongHit() }
                            viewModel.playQueue(hits, index)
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
                                Text(
                                    text = "%02d".format(index + 1),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.width(20.dp)
                                )
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = song.name,
                                        style = MaterialTheme.typography.bodyMedium,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    val subText = if (activeDownload != null) {
                                        "${activeDownload.stageLabel} · ${activeDownload.percent.coerceIn(0, 100)}%"
                                    } else {
                                        song.albumName
                                    }
                                    if (subText.isNotBlank()) {
                                        Text(
                                            text = subText,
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
                                }
                                Spacer(modifier = Modifier.width(4.dp))
                                SongDownloadActionButton(
                                    activeDownload = activeDownload,
                                    isDownloaded = isDownloaded,
                                    onDownload = { viewModel.downloadSong(hit) },
                                    buttonSize = 30.dp
                                )
                                Spacer(modifier = Modifier.width(4.dp))
                                FilledTonalIconButton(
                                    onClick = { viewModel.playNext(hit, onToast) },
                                    modifier = Modifier.size(30.dp)
                                ) {
                                    Icon(
                                        Icons.AutoMirrored.Filled.PlaylistAdd,
                                        contentDescription = "下一首播放",
                                        modifier = Modifier.size(16.dp)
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

                if (state.hasMoreTopSongs) {
                    item(key = "artist_load_more") {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 4.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            if (state.loadingMoreTopSongs) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(22.dp),
                                    strokeWidth = 2.dp,
                                    colors = ProgressIndicatorDefaults.colors(
                                        indicatorColor = MaterialTheme.colorScheme.primary
                                    )
                                )
                            } else {
                                OutlinedButton(
                                    onClick = { viewModel.loadMoreTopSongs(onToast) },
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 8.dp)
                                ) {
                                    Text("点击加载更多 (5首)", style = MaterialTheme.typography.labelSmall)
                                }
                            }
                        }
                    }
                }
            }

            // 精选专辑
            val albums = state.artistPage?.albums.orEmpty()
            if (albums.isNotEmpty()) {
                item(key = "artist_albums_hdr") {
                    ListHeader(modifier = Modifier.fillMaxWidth()) {
                        Text("精选专辑 (${albums.size})", style = MaterialTheme.typography.labelMedium)
                    }
                }
                itemsIndexed(
                    items = albums.take(10),
                    key = { index, album -> "album_${album.id}_$index" }
                ) { _, album ->
                    ArtistAlbumRowCard(
                        album = album,
                        onClick = {
                            onOpenAlbum(
                                album.copy(
                                    artistName = album.artistName.ifBlank { fallbackArtistName },
                                    artistId = album.artistId.ifBlank { state.resolvedArtistId }
                                )
                            )
                        }
                    )
                }
            }

            // 艺人精选歌单（代表作 Essentials 等）
            val artistPlaylists = state.artistPage?.playlists.orEmpty()
            if (artistPlaylists.isNotEmpty()) {
                item(key = "artist_playlists_hdr") {
                    ListHeader(modifier = Modifier.fillMaxWidth()) {
                        Text("精选歌单 (${artistPlaylists.size})", style = MaterialTheme.typography.labelMedium)
                    }
                }
                itemsIndexed(
                    items = artistPlaylists.take(6),
                    key = { index, pl -> "apl_${pl.id}_$index" }
                ) { _, playlist ->
                    ArtistPlaylistRowCard(
                        playlist = playlist,
                        onClick = { onOpenPlaylist(playlist.id) }
                    )
                }
            }

            // 单曲与 EP
            val singles = state.artistPage?.singles.orEmpty()
            if (singles.isNotEmpty()) {
                item(key = "artist_singles_hdr") {
                    ListHeader(modifier = Modifier.fillMaxWidth()) {
                        Text("单曲与 EP (${singles.size})", style = MaterialTheme.typography.labelMedium)
                    }
                }
                itemsIndexed(
                    items = singles.take(8),
                    key = { index, single -> "single_${single.id}_$index" }
                ) { _, single ->
                    ArtistAlbumRowCard(
                        album = single,
                        onClick = {
                            onOpenAlbum(
                                single.copy(
                                    artistName = single.artistName.ifBlank { fallbackArtistName },
                                    artistId = single.artistId.ifBlank { state.resolvedArtistId }
                                )
                            )
                        }
                    )
                }
            }

            // 现场专辑与精选合辑
            val extraReleases = buildList {
                state.artistPage?.liveAlbums.orEmpty().forEach { add("现场" to it) }
                state.artistPage?.compilationAlbums.orEmpty().forEach { add("合辑" to it) }
            }
            if (extraReleases.isNotEmpty()) {
                item(key = "artist_extra_albums_hdr") {
                    ListHeader(modifier = Modifier.fillMaxWidth()) {
                        Text("现场与合辑 (${extraReleases.size})", style = MaterialTheme.typography.labelMedium)
                    }
                }
                itemsIndexed(
                    items = extraReleases.take(6),
                    key = { index, (tag, album) -> "extra_${tag}_${album.id}_$index" }
                ) { _, (tag, album) ->
                    ArtistAlbumRowCard(
                        album = album,
                        badgePrefix = tag,
                        onClick = {
                            onOpenAlbum(
                                album.copy(
                                    artistName = album.artistName.ifBlank { fallbackArtistName },
                                    artistId = album.artistId.ifBlank { state.resolvedArtistId }
                                )
                            )
                        }
                    )
                }
            }

            // 资料库已有曲目（当目录热门为空时兜底展示）
            if (state.localSongs.isNotEmpty() && state.topSongs.isEmpty()) {
                item(key = "artist_local_hdr") {
                    ListHeader(modifier = Modifier.fillMaxWidth()) {
                        Text("资料库曲目 (${state.localSongs.size})", style = MaterialTheme.typography.labelMedium)
                    }
                }
                itemsIndexed(
                    items = state.localSongs,
                    key = { index, row -> "local_${row.uri}_$index" }
                ) { index, row ->
                    val hit = row.toSongHit()
                    val isDownloaded = state.downloadedIds.containsSong(hit)
                    val activeDownload = state.activeDownloads.findFor(hit)

                    Card(
                        onClick = {
                            val hits = state.localSongs.map { it.toSongHit() }
                            viewModel.playQueue(hits, index)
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
                                        text = row.title,
                                        style = MaterialTheme.typography.bodyMedium,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    val subText = if (activeDownload != null) {
                                        "${activeDownload.stageLabel} · ${activeDownload.percent.coerceIn(0, 100)}%"
                                    } else {
                                        row.album
                                    }
                                    if (subText.isNotBlank()) {
                                        Text(
                                            text = subText,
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
                                }
                                Spacer(modifier = Modifier.width(4.dp))
                                SongDownloadActionButton(
                                    activeDownload = activeDownload,
                                    isDownloaded = isDownloaded,
                                    onDownload = { viewModel.downloadSong(hit) },
                                    buttonSize = 30.dp
                                )
                                Spacer(modifier = Modifier.width(4.dp))
                                FilledTonalIconButton(
                                    onClick = { viewModel.playNext(hit, onToast) },
                                    modifier = Modifier.size(30.dp)
                                ) {
                                    Icon(
                                        Icons.AutoMirrored.Filled.PlaylistAdd,
                                        contentDescription = "下一首播放",
                                        modifier = Modifier.size(16.dp)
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

            // 歌手简介（已清理 HTML 标签与实体）
            if (state.cleanBio.isNotBlank()) {
                item(key = "artist_bio_hdr") {
                    ListHeader(modifier = Modifier.fillMaxWidth()) {
                        Text("歌手简介", style = MaterialTheme.typography.labelMedium)
                    }
                }
                item(key = "artist_bio") {
                    Card(
                        onClick = {},
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 2.dp)
                    ) {
                        Text(
                            text = state.cleanBio,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(8.dp)
                        )
                    }
                }
            }

            // 相似艺人（压入导航栈，右滑可逐级回退）
            val similar = state.artistPage?.similarArtists.orEmpty()
            if (similar.isNotEmpty()) {
                item(key = "artist_sim_hdr") {
                    ListHeader(modifier = Modifier.fillMaxWidth()) {
                        Text("相似艺人", style = MaterialTheme.typography.labelMedium)
                    }
                }
                itemsIndexed(
                    items = similar.take(6),
                    key = { _, sim -> "sim_${sim.id}_${sim.name}" }
                ) { _, simArtist ->
                    Card(
                        onClick = { onOpenSimilarArtist(simArtist.name, simArtist.id) },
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
                            if (simArtist.artworkUrl.isNotBlank()) {
                                AsyncImage(
                                    model = simArtist.artworkUrl,
                                    contentDescription = null,
                                    modifier = Modifier
                                        .size(32.dp)
                                        .clip(CircleShape),
                                    contentScale = ContentScale.Crop
                                )
                                Spacer(modifier = Modifier.width(8.dp))
                            }
                            Text(
                                text = simArtist.name,
                                style = MaterialTheme.typography.bodyMedium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f)
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ArtistAlbumRowCard(
    album: AppleAlbum,
    badgePrefix: String = "",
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
            Box(
                modifier = Modifier
                    .size(36.dp)
                    .clip(RoundedCornerShape(6.dp))
                    .background(MaterialTheme.colorScheme.surfaceContainerHigh),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.Default.Album,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(18.dp)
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
            Spacer(modifier = Modifier.width(8.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = album.name,
                    style = MaterialTheme.typography.bodyMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                val parts = buildList {
                    if (badgePrefix.isNotBlank()) add(badgePrefix)
                    if (album.year > 0) add("${album.year}年")
                    if (album.trackCount > 0) add("${album.trackCount}首")
                }
                val sub = parts.joinToString(" · ")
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

@Composable
private fun ArtistPlaylistRowCard(
    playlist: ApplePlaylist,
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
                if (playlist.artworkUrl.isNotBlank()) {
                    AsyncImage(
                        model = playlist.artworkUrl,
                        contentDescription = playlist.name,
                        modifier = Modifier.fillMaxSize(),
                        contentScale = ContentScale.Crop
                    )
                }
            }
            Spacer(modifier = Modifier.width(8.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = playlist.name.ifBlank { "精选歌单" },
                    style = MaterialTheme.typography.bodyMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                if (playlist.description.isNotBlank()) {
                    Text(
                        text = playlist.description,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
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
