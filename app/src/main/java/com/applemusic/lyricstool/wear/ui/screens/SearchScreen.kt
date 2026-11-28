package com.applemusic.lyricstool.wear.ui.screens

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.speech.RecognizerIntent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.compose.material.icons.filled.Album
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.Hyphens
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.wear.compose.foundation.lazy.TransformingLazyColumn
import androidx.wear.compose.foundation.lazy.itemsIndexed
import androidx.wear.compose.foundation.lazy.rememberTransformingLazyColumnState
import androidx.wear.compose.material3.Button
import androidx.wear.compose.material3.ButtonDefaults
import androidx.wear.compose.material3.Card
import androidx.wear.compose.material3.CardDefaults
import androidx.wear.compose.material3.FilledIconButton
import androidx.wear.compose.material3.FilledTonalButton
import androidx.wear.compose.material3.Icon
import androidx.wear.compose.material3.IconButtonDefaults
import androidx.wear.compose.material3.ListHeader
import androidx.wear.compose.material3.ListHeaderDefaults
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.OutlinedButton
import androidx.wear.compose.material3.ScreenScaffold
import androidx.wear.compose.material3.SurfaceTransformation
import androidx.wear.compose.material3.Text
import androidx.wear.compose.material3.lazy.rememberTransformationSpec
import androidx.wear.compose.material3.lazy.transformedHeight
import coil.compose.AsyncImage
import com.applemusic.lyricstool.wear.data.containsSong
import com.applemusic.lyricstool.wear.data.findFor
import com.applemusic.lyricstool.wear.ui.components.SongDownloadActionButton
import com.applemusic.lyricstool.wear.ui.components.WearBackHeader
import com.applemusic.lyricstool.wear.ui.components.WearDownloadLinearProgressBar
import com.applemusic.lyricstool.wear.ui.components.WearTextInputPill
import com.applemusic.lyricstool.wear.viewmodel.SearchViewModel
import com.applemusic.lyricstool.wear.viewmodel.SearchedAlbum

@Composable
fun SearchScreen(
    viewModel: SearchViewModel,
    onBack: () -> Unit,
    onPlayed: () -> Unit,
    onOpenArtist: (artistName: String, artistId: String) -> Unit,
    onOpenAlbum: (SearchedAlbum) -> Unit,
    onToast: (String, Boolean) -> Unit = { _, _ -> }
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val listState = rememberTransformingLazyColumnState()
    val transformationSpec = rememberTransformationSpec()

    val voiceSearchLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { activityResult ->
        if (activityResult.resultCode == Activity.RESULT_OK) {
            val spoken = activityResult.data
                ?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)
                ?.firstOrNull()
                ?.trim()
                .orEmpty()
            if (spoken.isNotBlank()) {
                viewModel.onQueryChanged(spoken)
                viewModel.performSearch()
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

            // 遵循 Wear OS 语音输入指南：手表上优先提供一键自由格式语音搜歌
            item(key = "search_voice") {
                Button(
                    onClick = {
                        val voiceIntent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                            putExtra(
                                RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                                RecognizerIntent.LANGUAGE_MODEL_FREE_FORM
                            )
                            putExtra(
                                RecognizerIntent.EXTRA_PROMPT,
                                if (state.searchByLyrics) "说出想找的歌词片段" else "说出歌名、歌手或专辑"
                            )
                        }
                        try {
                            voiceSearchLauncher.launch(voiceIntent)
                        } catch (_: ActivityNotFoundException) {
                            onToast("当前手表未安装系统语音识别服务，请使用下方键盘输入", true)
                        }
                    },
                    enabled = !state.searching,
                    modifier = Modifier
                        .fillMaxWidth()
                        .transformedHeight(this, transformationSpec)
                        .minimumVerticalContentPadding(ButtonDefaults.minimumVerticalListContentPadding),
                    transformation = SurfaceTransformation(transformationSpec),
                    icon = {
                        Icon(
                            imageVector = Icons.Default.Mic,
                            contentDescription = "语音搜索",
                            modifier = Modifier.size(20.dp)
                        )
                    }
                ) {
                    Text(
                        text = if (state.searchByLyrics) "语音搜歌词" else "语音搜歌",
                        maxLines = 1
                    )
                }
            }

            item(key = "search_input") {
                WearTextInputPill(
                    value = state.query,
                    onValueChange = viewModel::onQueryChanged,
                    placeholder = if (state.searchByLyrics) "输入歌词片段" else "歌名/歌手/专辑",
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                    keyboardActions = KeyboardActions(onSearch = { viewModel.performSearch() }),
                    modifier = Modifier.padding(vertical = 3.dp)
                )
            }

            item(key = "search_actions") {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 2.dp),
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    FilledTonalButton(
                        onClick = viewModel::performSearch,
                        enabled = !state.searching && state.query.isNotBlank(),
                        modifier = Modifier.weight(1f)
                    ) {
                        Text(if (state.searching) "搜索中…" else "搜索", maxLines = 1)
                    }
                    OutlinedButton(
                        onClick = viewModel::toggleSearchByLyrics,
                        modifier = Modifier.weight(1f)
                    ) {
                        Text(
                            text = if (state.searchByLyrics) "歌词:开" else "歌词:关",
                            style = MaterialTheme.typography.labelSmall,
                            maxLines = 1
                        )
                    }
                }
            }

            if (state.status.isNotBlank()) {
                item(key = "search_status") {
                    Text(
                        text = state.status,
                        style = MaterialTheme.typography.bodySmall.copy(hyphens = Hyphens.Auto),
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

            if (!state.searchByLyrics && state.artists.isNotEmpty()) {
                item(key = "search_artists_header") {
                    ListHeader(
                        modifier = Modifier
                            .fillMaxWidth()
                            .transformedHeight(this, transformationSpec)
                            .minimumVerticalContentPadding(ListHeaderDefaults.minimumTopListContentPadding),
                        transformation = SurfaceTransformation(transformationSpec)
                    ) {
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
                                    style = MaterialTheme.typography.titleSmall.copy(hyphens = Hyphens.Auto),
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
                    ListHeader(
                        modifier = Modifier
                            .fillMaxWidth()
                            .transformedHeight(this, transformationSpec)
                            .minimumVerticalContentPadding(ListHeaderDefaults.minimumTopListContentPadding),
                        transformation = SurfaceTransformation(transformationSpec)
                    ) {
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
                                    style = MaterialTheme.typography.bodyMedium.copy(hyphens = Hyphens.Auto),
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

            if (state.results.isNotEmpty() && !state.searchByLyrics &&
                (state.artists.isNotEmpty() || state.albums.isNotEmpty())
            ) {
                item(key = "search_songs_header") {
                    ListHeader(
                        modifier = Modifier
                            .fillMaxWidth()
                            .transformedHeight(this, transformationSpec)
                            .minimumVerticalContentPadding(ListHeaderDefaults.minimumTopListContentPadding),
                        transformation = SurfaceTransformation(transformationSpec)
                    ) {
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
                                    text = song.title,
                                    style = MaterialTheme.typography.bodyMedium.copy(hyphens = Hyphens.Auto),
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
                                onDownload = { viewModel.downloadSong(song) },
                                buttonSize = 40.dp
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
