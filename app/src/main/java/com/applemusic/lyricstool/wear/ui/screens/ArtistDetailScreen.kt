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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Album
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.Hyphens
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.wear.compose.foundation.lazy.TransformingLazyColumn
import androidx.wear.compose.foundation.lazy.itemsIndexed
import androidx.wear.compose.foundation.lazy.rememberTransformingLazyColumnState
import androidx.wear.compose.material3.ButtonDefaults
import androidx.wear.compose.material3.Card
import androidx.wear.compose.material3.CardDefaults
import androidx.wear.compose.material3.CircularProgressIndicator
import androidx.wear.compose.material3.FilledTonalButton
import androidx.wear.compose.material3.Icon
import androidx.wear.compose.material3.ListHeader
import androidx.wear.compose.material3.ListHeaderDefaults
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.OutlinedButton
import androidx.wear.compose.material3.ProgressIndicatorDefaults
import androidx.wear.compose.material3.ScreenScaffold
import androidx.wear.compose.material3.SurfaceTransformation
import androidx.wear.compose.material3.Text
import androidx.wear.compose.material3.lazy.rememberTransformationSpec
import androidx.wear.compose.material3.lazy.transformedHeight
import coil.compose.AsyncImage
import com.applemusic.android.apple.AppleAlbum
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
    onOpenSimilarArtist: (String, String) -> Unit,
    onToast: (String, Boolean) -> Unit
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val listState = rememberTransformingLazyColumnState()
    val transformationSpec = rememberTransformationSpec()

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
                                    .heightIn(min = 40.dp),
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
                        style = MaterialTheme.typography.titleMedium.copy(hyphens = Hyphens.Auto),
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

            if (state.isLoading) {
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

            if (state.errorMessage != null && state.localSongs.isEmpty()) {
                item(key = "artist_error") {
                    Text(
                        text = state.errorMessage.orEmpty(),
                        style = MaterialTheme.typography.bodySmall.copy(hyphens = Hyphens.Auto),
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
                            .padding(vertical = 4.dp),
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

            // 热门歌曲（每页 5 首 + 显式点击加载更多，确保精选专辑与歌手简介始终容易滑动到达）
            if (state.topSongs.isNotEmpty()) {
                item(key = "artist_top_hdr") {
                    ListHeader(
                        modifier = Modifier
                            .fillMaxWidth()
                            .transformedHeight(this, transformationSpec)
                            .minimumVerticalContentPadding(ListHeaderDefaults.minimumTopListContentPadding),
                        transformation = SurfaceTransformation(transformationSpec)
                    ) {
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
                                Text(
                                    text = "%02d".format(index + 1),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.width(20.dp)
                                )
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = song.name,
                                        style = MaterialTheme.typography.bodyMedium.copy(hyphens = Hyphens.Auto),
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
                                Spacer(modifier = Modifier.width(6.dp))
                                SongDownloadActionButton(
                                    activeDownload = activeDownload,
                                    isDownloaded = isDownloaded,
                                    onDownload = { viewModel.downloadSong(hit) }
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

                if (state.hasMoreTopSongs) {
                    item(key = "artist_load_more") {
                        if (state.loadingMoreTopSongs) {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 8.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(22.dp),
                                    strokeWidth = 2.dp,
                                    colors = ProgressIndicatorDefaults.colors(
                                        indicatorColor = MaterialTheme.colorScheme.primary
                                    )
                                )
                            }
                        } else {
                            OutlinedButton(
                                onClick = { viewModel.loadMoreTopSongs(onToast) },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .transformedHeight(this, transformationSpec)
                                    .minimumVerticalContentPadding(ButtonDefaults.minimumVerticalListContentPadding),
                                transformation = SurfaceTransformation(transformationSpec)
                            ) {
                                Text("点击加载更多 (5首)", style = MaterialTheme.typography.labelSmall)
                            }
                        }
                    }
                }
            }

            // 精选专辑（点击打开专辑详情页，而非直接播放）
            val albums = state.artistPage?.albums.orEmpty()
            val fallbackArtistName = state.artistPage?.artist?.name?.ifBlank { state.currentArtist }
                ?: state.currentArtist
            if (albums.isNotEmpty()) {
                item(key = "artist_albums_hdr") {
                    ListHeader(
                        modifier = Modifier
                            .fillMaxWidth()
                            .transformedHeight(this, transformationSpec)
                            .minimumVerticalContentPadding(ListHeaderDefaults.minimumTopListContentPadding),
                        transformation = SurfaceTransformation(transformationSpec)
                    ) {
                        Text("精选专辑 (${albums.size})", style = MaterialTheme.typography.labelMedium)
                    }
                }
                itemsIndexed(
                    items = albums.take(10),
                    key = { index, album -> "album_${album.id}_$index" }
                ) { _, album ->
                    Card(
                        onClick = {
                            onOpenAlbum(
                                album.copy(
                                    artistName = album.artistName.ifBlank { fallbackArtistName },
                                    artistId = album.artistId.ifBlank { state.resolvedArtistId }
                                )
                            )
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .transformedHeight(this, transformationSpec)
                            .minimumVerticalContentPadding(CardDefaults.minimumVerticalListContentPadding),
                        transformation = SurfaceTransformation(transformationSpec)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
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
                                    style = MaterialTheme.typography.bodyMedium.copy(hyphens = Hyphens.Auto),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                val yearStr = if (album.year > 0) "${album.year}年" else ""
                                val trackStr = if (album.trackCount > 0) " · ${album.trackCount}首" else ""
                                val sub = "$yearStr$trackStr".trimStart(' ', '·')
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
            }

            // 单曲与 EP（点击同样打开专辑详情页）
            val singles = state.artistPage?.singles.orEmpty()
            if (singles.isNotEmpty()) {
                item(key = "artist_singles_hdr") {
                    ListHeader(
                        modifier = Modifier
                            .fillMaxWidth()
                            .transformedHeight(this, transformationSpec)
                            .minimumVerticalContentPadding(ListHeaderDefaults.minimumTopListContentPadding),
                        transformation = SurfaceTransformation(transformationSpec)
                    ) {
                        Text("单曲与 EP (${singles.size})", style = MaterialTheme.typography.labelMedium)
                    }
                }
                itemsIndexed(
                    items = singles.take(8),
                    key = { index, single -> "single_${single.id}_$index" }
                ) { _, single ->
                    Card(
                        onClick = {
                            onOpenAlbum(
                                single.copy(
                                    artistName = single.artistName.ifBlank { fallbackArtistName },
                                    artistId = single.artistId.ifBlank { state.resolvedArtistId }
                                )
                            )
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .transformedHeight(this, transformationSpec)
                            .minimumVerticalContentPadding(CardDefaults.minimumVerticalListContentPadding),
                        transformation = SurfaceTransformation(transformationSpec)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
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
                                if (single.artworkUrl.isNotBlank()) {
                                    AsyncImage(
                                        model = single.artworkUrl,
                                        contentDescription = single.name,
                                        modifier = Modifier.fillMaxSize(),
                                        contentScale = ContentScale.Crop
                                    )
                                }
                            }
                            Spacer(modifier = Modifier.width(8.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = single.name,
                                    style = MaterialTheme.typography.bodyMedium.copy(hyphens = Hyphens.Auto),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                val yearStr = if (single.year > 0) "${single.year}年" else ""
                                val trackStr = if (single.trackCount > 0) " · ${single.trackCount}首" else ""
                                val sub = "$yearStr$trackStr".trimStart(' ', '·')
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
            }

            // 资料库已有曲目（当目录热门为空时兜底展示）
            if (state.localSongs.isNotEmpty() && state.topSongs.isEmpty()) {
                item(key = "artist_local_hdr") {
                    ListHeader(
                        modifier = Modifier
                            .fillMaxWidth()
                            .transformedHeight(this, transformationSpec)
                            .minimumVerticalContentPadding(ListHeaderDefaults.minimumTopListContentPadding),
                        transformation = SurfaceTransformation(transformationSpec)
                    ) {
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
                                Spacer(modifier = Modifier.width(6.dp))
                                SongDownloadActionButton(
                                    activeDownload = activeDownload,
                                    isDownloaded = isDownloaded,
                                    onDownload = { viewModel.downloadSong(hit) }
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

            // 歌手简介（已清理 HTML 标签与实体）
            if (state.cleanBio.isNotBlank()) {
                item(key = "artist_bio_hdr") {
                    ListHeader(
                        modifier = Modifier
                            .fillMaxWidth()
                            .transformedHeight(this, transformationSpec)
                            .minimumVerticalContentPadding(ListHeaderDefaults.minimumTopListContentPadding),
                        transformation = SurfaceTransformation(transformationSpec)
                    ) {
                        Text("歌手简介", style = MaterialTheme.typography.labelMedium)
                    }
                }
                item(key = "artist_bio") {
                    Card(
                        onClick = {},
                        modifier = Modifier
                            .fillMaxWidth()
                            .transformedHeight(this, transformationSpec)
                            .minimumVerticalContentPadding(CardDefaults.minimumVerticalListContentPadding),
                        transformation = SurfaceTransformation(transformationSpec)
                    ) {
                        Text(
                            text = state.cleanBio,
                            style = MaterialTheme.typography.bodySmall.copy(hyphens = Hyphens.Auto),
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }

            // 相似艺人（压入导航栈，右滑可逐级回退）
            val similar = state.artistPage?.similarArtists.orEmpty()
            if (similar.isNotEmpty()) {
                item(key = "artist_sim_hdr") {
                    ListHeader(
                        modifier = Modifier
                            .fillMaxWidth()
                            .transformedHeight(this, transformationSpec)
                            .minimumVerticalContentPadding(ListHeaderDefaults.minimumTopListContentPadding),
                        transformation = SurfaceTransformation(transformationSpec)
                    ) {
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
                            .transformedHeight(this, transformationSpec)
                            .minimumVerticalContentPadding(CardDefaults.minimumVerticalListContentPadding),
                        transformation = SurfaceTransformation(transformationSpec)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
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
                                style = MaterialTheme.typography.bodyMedium.copy(hyphens = Hyphens.Auto),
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
