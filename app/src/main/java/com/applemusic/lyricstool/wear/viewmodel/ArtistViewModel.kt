package com.applemusic.lyricstool.wear.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.applemusic.android.apple.AppleArtistPage
import com.applemusic.android.apple.AppleLibrarySync
import com.applemusic.android.apple.AppleSong
import com.applemusic.lyricstool.data.SongHit
import com.applemusic.lyricstool.wear.data.ActiveDownload
import com.applemusic.lyricstool.wear.data.ArtistNameParser
import com.applemusic.lyricstool.wear.data.ArtistRepository
import com.applemusic.lyricstool.wear.data.DownloadRepository
import com.applemusic.lyricstool.wear.data.PlaybackRepository
import com.applemusic.lyricstool.wear.data.RadioRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class ArtistUiState(
    val parsedArtists: List<String> = emptyList(),
    val currentArtist: String = "",
    val resolvedArtistId: String = "",
    val artistPage: AppleArtistPage? = null,
    val topSongs: List<AppleSong> = emptyList(),
    val localSongs: List<AppleLibrarySync.SongRow> = emptyList(),
    val hasMoreTopSongs: Boolean = false,
    val loadingMoreTopSongs: Boolean = false,
    val isLoading: Boolean = true,
    val errorMessage: String? = null,
    val cleanBio: String = "",
    val isFavorited: Boolean = false,
    val favoritePending: Boolean = false,
    val startingRadio: Boolean = false,
    val downloadedIds: Set<String> = emptySet(),
    val activeDownloads: Map<String, ActiveDownload> = emptyMap()
)

class ArtistViewModel(
    rawArtistParam: String,
    private val artistRepository: ArtistRepository,
    private val playbackRepository: PlaybackRepository,
    private val downloadRepository: DownloadRepository,
    private val radioRepository: RadioRepository,
    private val directArtistId: String = "",
    private val sourceSongId: String = "",
    private val sourceCatalogId: String = ""
) : ViewModel() {

    private data class LocalArtistState(
        val parsedArtists: List<String> = emptyList(),
        val currentArtist: String = "",
        val resolvedArtistId: String = "",
        val artistPage: AppleArtistPage? = null,
        val topSongs: List<AppleSong> = emptyList(),
        val localSongs: List<AppleLibrarySync.SongRow> = emptyList(),
        val hasMoreTopSongs: Boolean = false,
        val loadingMoreTopSongs: Boolean = false,
        val isLoading: Boolean = true,
        val errorMessage: String? = null,
        val cleanBio: String = "",
        val isFavorited: Boolean = false,
        val favoritePending: Boolean = false,
        val startingRadio: Boolean = false
    )

    private val parsed = if (directArtistId.isNotBlank()) {
        listOf(rawArtistParam.trim())
    } else {
        ArtistNameParser.splitArtists(rawArtistParam).ifEmpty {
            listOf(rawArtistParam.trim())
        }
    }
    private var loadJob: Job? = null
    private var loadMoreJob: Job? = null
    private var topSongsOffset: Int = 0

    private val localState = MutableStateFlow(
        LocalArtistState(
            parsedArtists = parsed,
            currentArtist = parsed.first()
        )
    )

    val uiState: StateFlow<ArtistUiState> = combine(
        localState,
        downloadRepository.state
    ) { local, dl ->
        ArtistUiState(
            parsedArtists = local.parsedArtists,
            currentArtist = local.currentArtist,
            resolvedArtistId = local.resolvedArtistId,
            artistPage = local.artistPage,
            topSongs = local.topSongs,
            localSongs = local.localSongs,
            hasMoreTopSongs = local.hasMoreTopSongs,
            loadingMoreTopSongs = local.loadingMoreTopSongs,
            isLoading = local.isLoading,
            errorMessage = local.errorMessage,
            cleanBio = local.cleanBio,
            isFavorited = local.isFavorited,
            favoritePending = local.favoritePending,
            startingRadio = local.startingRadio,
            downloadedIds = dl.downloadedIds,
            activeDownloads = dl.activeDownloads
        )
    }.stateIn(
        viewModelScope,
        SharingStarted.WhileSubscribed(5_000),
        ArtistUiState(parsedArtists = parsed, currentArtist = parsed.first())
    )

    init {
        loadArtist(parsed.first(), preferredArtistId = directArtistId)
    }

    fun selectArtistTab(artistName: String) {
        if (artistName.equals(localState.value.currentArtist, ignoreCase = true) && !localState.value.isLoading) {
            return
        }
        loadArtist(artistName)
    }

    private fun loadArtist(artistName: String, preferredArtistId: String = "") {
        loadJob?.cancel()
        loadMoreJob?.cancel()
        topSongsOffset = 0

        // Stale-While-Revalidate：若已知目录艺人 ID 且命中本地 PageCache，立刻先渲染缓存页
        val cachedPair = preferredArtistId.takeIf { it.isNotBlank() }?.let {
            artistRepository.getCachedPage(it)
        }
        if (cachedPair != null) {
            val (cachedPage, isFresh) = cachedPair
            val cachedTop = cachedPage.topSongs
            topSongsOffset = cachedTop.size
            localState.update {
                it.copy(
                    currentArtist = artistName,
                    resolvedArtistId = preferredArtistId,
                    artistPage = cachedPage,
                    topSongs = cachedTop,
                    hasMoreTopSongs = cachedTop.size >= PAGE_SIZE,
                    loadingMoreTopSongs = false,
                    isLoading = !isFresh,
                    errorMessage = null,
                    cleanBio = ArtistNameParser.cleanHtmlBio(cachedPage.artist.editorialDescription),
                    isFavorited = cachedPage.artist.inFavorites,
                    favoritePending = false
                )
            }
            if (isFresh) return
        } else {
            localState.update {
                it.copy(
                    currentArtist = artistName,
                    resolvedArtistId = "",
                    artistPage = null,
                    topSongs = emptyList(),
                    localSongs = emptyList(),
                    hasMoreTopSongs = false,
                    loadingMoreTopSongs = false,
                    isLoading = true,
                    errorMessage = null,
                    cleanBio = "",
                    isFavorited = false,
                    favoritePending = false
                )
            }
        }

        loadJob = viewModelScope.launch {
            try {
                val res = artistRepository.loadArtist(
                    artistName = artistName,
                    preferredArtistId = preferredArtistId,
                    sourceSongId = sourceSongId,
                    sourceCatalogId = sourceCatalogId,
                    forceRefresh = cachedPair != null
                )
                val initialTop = res.page?.topSongs.orEmpty()
                topSongsOffset = initialTop.size
                localState.update {
                    it.copy(
                        resolvedArtistId = res.resolvedArtistId,
                        artistPage = res.page ?: it.artistPage,
                        topSongs = if (initialTop.isNotEmpty()) initialTop else it.topSongs,
                        localSongs = res.localSongs,
                        hasMoreTopSongs = res.resolvedArtistId.isNotBlank() &&
                            (if (initialTop.isNotEmpty()) initialTop.size else it.topSongs.size) >= PAGE_SIZE,
                        isLoading = false,
                        errorMessage = if (res.page != null || it.artistPage != null) null else res.errorMessage,
                        cleanBio = res.page?.let { p ->
                            ArtistNameParser.cleanHtmlBio(p.artist.editorialDescription)
                        } ?: it.cleanBio,
                        isFavorited = res.page?.artist?.inFavorites ?: it.isFavorited
                    )
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                localState.update {
                    it.copy(
                        isLoading = false,
                        errorMessage = if (it.artistPage == null) {
                            "加载歌手页失败：${e.message ?: "网络超时"}"
                        } else {
                            null
                        }
                    )
                }
            }
        }
    }

    /** 收藏 / 取消收藏该目录艺人（乐观更新 + 失败回滚）。 */
    fun toggleFavoriteArtist(onToast: (String, Boolean) -> Unit) {
        val state = localState.value
        val artistId = state.resolvedArtistId
        if (artistId.isBlank() || state.favoritePending) return
        val target = !state.isFavorited
        localState.update { it.copy(isFavorited = target, favoritePending = true) }
        viewModelScope.launch {
            val res = artistRepository.toggleFavoriteArtist(artistId, target)
            res.fold(
                onSuccess = { favorited ->
                    localState.update { cur ->
                        val updatedPage = cur.artistPage?.let { p ->
                            p.copy(artist = p.artist.copy(inFavorites = favorited))
                        }
                        cur.copy(
                            isFavorited = favorited,
                            favoritePending = false,
                            artistPage = updatedPage
                        )
                    }
                    onToast(if (favorited) "已收藏该歌手" else "已取消收藏歌手", false)
                },
                onFailure = { e ->
                    localState.update {
                        it.copy(isFavorited = !target, favoritePending = false)
                    }
                    onToast("操作失败：${e.message ?: "网络异常"}", true)
                }
            )
        }
    }

    /** 一键开启该艺人的 Apple Music 专属无限电台。 */
    fun startArtistRadio(onStarted: () -> Unit, onToast: (String, Boolean) -> Unit) {
        val state = localState.value
        val artistId = state.resolvedArtistId
        if (artistId.isBlank() || state.startingRadio) return
        localState.update { it.copy(startingRadio = true) }
        viewModelScope.launch {
            val res = radioRepository.startRadioFromArtist(artistId)
            localState.update { it.copy(startingRadio = false) }
            res.fold(
                onSuccess = {
                    val label = state.artistPage?.artist?.name?.ifBlank { state.currentArtist }
                        ?: state.currentArtist
                    onToast("已开启「$label」电台", false)
                    onStarted()
                },
                onFailure = { e ->
                    onToast("启动艺人电台失败：${e.message ?: "网络异常"}", true)
                }
            )
        }
    }

    /** 保留用户明确的「点击加载更多 (5首)」显式分页，确保精选专辑和歌手简介随时可达。 */
    fun loadMoreTopSongs(onToast: (String, Boolean) -> Unit) {
        val state = localState.value
        if (state.loadingMoreTopSongs || !state.hasMoreTopSongs || state.resolvedArtistId.isBlank()) {
            return
        }
        localState.update { it.copy(loadingMoreTopSongs = true) }
        loadMoreJob?.cancel()
        loadMoreJob = viewModelScope.launch {
            try {
                val res = artistRepository.loadMoreTopSongs(
                    artistId = state.resolvedArtistId,
                    offset = topSongsOffset,
                    limit = PAGE_SIZE
                )
                res.fold(
                    onSuccess = { page ->
                        val existingIds = localState.value.topSongs.mapTo(HashSet()) { it.id }
                        val fresh = page.items.filter { existingIds.add(it.id) }
                        topSongsOffset += page.items.size
                        val moreAvailable = page.next.isNotBlank() || page.items.size >= PAGE_SIZE
                        localState.update {
                            it.copy(
                                topSongs = it.topSongs + fresh,
                                hasMoreTopSongs = moreAvailable && page.items.isNotEmpty(),
                                loadingMoreTopSongs = false
                            )
                        }
                    },
                    onFailure = { e ->
                        localState.update { it.copy(loadingMoreTopSongs = false) }
                        onToast("加载更多失败：${e.message ?: "网络超时"}", true)
                    }
                )
            } catch (ce: CancellationException) {
                throw ce
            }
        }
    }

    fun playSong(song: SongHit) {
        playbackRepository.playSongs(listOf(song), 0)
    }

    fun playNext(song: SongHit, onToast: (String, Boolean) -> Unit) {
        if (playbackRepository.playNext(song)) {
            onToast("已添加到下一首播放", false)
        }
    }

    fun playQueue(songs: List<SongHit>, index: Int) {
        playbackRepository.playSongs(songs, index)
    }

    fun downloadSong(song: SongHit) {
        downloadRepository.startDownload(song)
    }

    private companion object {
        const val PAGE_SIZE = 5
    }
}
