package com.applemusic.lyricstool.wear.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.applemusic.android.apple.AppleAlbum
import com.applemusic.android.apple.AppleArtist
import com.applemusic.android.apple.AppleLyricSearchHit
import com.applemusic.android.apple.ApplePlaylist
import com.applemusic.android.apple.AppleSearchResult
import com.applemusic.android.apple.AppleSearchSuggestion
import com.applemusic.android.apple.AppleStation
import com.applemusic.android.apple.AppleTopResult
import com.applemusic.android.apple.ArtistAliasTable
import com.applemusic.android.apple.MusicRepository
import com.applemusic.lyricstool.data.LyricSearchCandidate
import com.applemusic.lyricstool.data.QQMusicLyricsClient
import com.applemusic.lyricstool.data.SongHit
import com.applemusic.lyricstool.wear.data.ActiveDownload
import com.applemusic.lyricstool.wear.data.DownloadRepository
import com.applemusic.lyricstool.wear.data.PlaybackRepository
import com.applemusic.lyricstool.wear.data.RadioRepository
import com.applemusic.lyricstool.wear.data.SearchHistoryStore
import com.applemusic.lyricstool.wear.data.toSongHit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

data class SearchedArtist(
    val id: String,
    val name: String,
    val artworkUrl: String = "",
    val subtitle: String = "歌手"
)

data class SearchedAlbum(
    val id: String,
    val name: String,
    val artistName: String,
    val artistId: String = "",
    val artworkUrl: String = "",
    val year: Int = 0,
    val trackCount: Int = 0,
    val storefront: String = "",
    val isLibrary: Boolean = false
)

data class SearchUiState(
    val query: String = "",
    val searchByLyrics: Boolean = false,
    val recentQueries: List<String> = emptyList(),
    val suggestions: List<AppleSearchSuggestion> = emptyList(),
    val topResults: List<AppleTopResult> = emptyList(),
    val artists: List<SearchedArtist> = emptyList(),
    val albums: List<SearchedAlbum> = emptyList(),
    val playlists: List<ApplePlaylist> = emptyList(),
    val stations: List<AppleStation> = emptyList(),
    val results: List<SongHit> = emptyList(),
    val lyricSnippets: Map<String, String> = emptyMap(),
    val searching: Boolean = false,
    val startingStationId: String? = null,
    val status: String = "",
    val downloadedIds: Set<String> = emptySet(),
    val activeDownloads: Map<String, ActiveDownload> = emptyMap()
)

class SearchViewModel(
    private val qqMusicClient: QQMusicLyricsClient,
    private val downloadRepository: DownloadRepository,
    private val playbackRepository: PlaybackRepository,
    private val radioRepository: RadioRepository,
    private val searchHistoryStore: SearchHistoryStore
) : ViewModel() {

    private data class LocalSearchState(
        val query: String = "",
        val searchByLyrics: Boolean = false,
        val suggestions: List<AppleSearchSuggestion> = emptyList(),
        val topResults: List<AppleTopResult> = emptyList(),
        val artists: List<SearchedArtist> = emptyList(),
        val albums: List<SearchedAlbum> = emptyList(),
        val playlists: List<ApplePlaylist> = emptyList(),
        val stations: List<AppleStation> = emptyList(),
        val results: List<SongHit> = emptyList(),
        val lyricSnippets: Map<String, String> = emptyMap(),
        val searching: Boolean = false,
        val startingStationId: String? = null,
        val status: String = ""
    )

    private data class CombinedSearchResult(
        val topResults: List<AppleTopResult> = emptyList(),
        val artists: List<SearchedArtist>,
        val albums: List<SearchedAlbum>,
        val playlists: List<ApplePlaylist> = emptyList(),
        val stations: List<AppleStation> = emptyList(),
        val songs: List<SongHit>,
        val lyricSnippets: Map<String, String> = emptyMap(),
        val note: String
    )

    private val localState = MutableStateFlow(LocalSearchState())
    private var searchJob: Job? = null
    private var suggestJob: Job? = null

    val uiState: StateFlow<SearchUiState> = combine(
        localState,
        downloadRepository.state,
        searchHistoryStore.history
    ) { local, dl, history ->
        SearchUiState(
            query = local.query,
            searchByLyrics = local.searchByLyrics,
            recentQueries = history,
            suggestions = local.suggestions,
            topResults = local.topResults,
            artists = local.artists,
            albums = local.albums,
            playlists = local.playlists,
            stations = local.stations,
            results = local.results,
            lyricSnippets = local.lyricSnippets,
            searching = local.searching,
            startingStationId = local.startingStationId,
            status = local.status,
            downloadedIds = dl.downloadedIds,
            activeDownloads = dl.activeDownloads
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), SearchUiState())

    fun onQueryChanged(value: String) {
        val trimmed = value.trim()
        if (trimmed.isEmpty()) {
            suggestJob?.cancel()
            searchJob?.cancel()
            localState.update {
                it.copy(
                    query = value,
                    suggestions = emptyList(),
                    topResults = emptyList(),
                    artists = emptyList(),
                    albums = emptyList(),
                    playlists = emptyList(),
                    stations = emptyList(),
                    results = emptyList(),
                    lyricSnippets = emptyMap(),
                    searching = false,
                    status = ""
                )
            }
            return
        }
        localState.update { it.copy(query = value) }
        val canSuggest = trimmed.length >= 2 || (trimmed.length == 1 && trimmed[0].code >= 0x2E80)
        if (localState.value.searchByLyrics || !canSuggest) {
            suggestJob?.cancel()
            localState.update { it.copy(suggestions = emptyList()) }
            return
        }
        suggestJob?.cancel()
        suggestJob = viewModelScope.launch {
            delay(SUGGEST_DEBOUNCE_MS)
            val list = withContext(Dispatchers.IO) {
                if (!MusicRepository.isInitialized() || !MusicRepository.api.isAuthorized()) {
                    emptyList()
                } else {
                    MusicRepository.api.getSearchSuggestions(trimmed, limit = 5).also { sugs ->
                        val plList = sugs.mapNotNull { it.topResult?.playlist }
                        if (plList.isNotEmpty()) {
                            MusicRepository.registerTransientPlaylists(plList)
                        }
                    }
                }
            }
            if (localState.value.query.trim() == trimmed && !localState.value.searching) {
                localState.update { it.copy(suggestions = list) }
            }
        }
    }

    fun toggleSearchByLyrics() {
        suggestJob?.cancel()
        localState.update {
            it.copy(
                searchByLyrics = !it.searchByLyrics,
                suggestions = emptyList(),
                status = "",
                lyricSnippets = emptyMap()
            )
        }
    }

    fun searchTerm(term: String) {
        val clean = term.trim()
        if (clean.isEmpty()) return
        localState.update { it.copy(query = clean, suggestions = emptyList()) }
        performSearch()
    }

    fun removeHistory(term: String) {
        searchHistoryStore.remove(term)
    }

    fun clearHistory() {
        searchHistoryStore.clear()
    }

    fun performSearch() {
        val trimmed = localState.value.query.trim()
        if (trimmed.isEmpty()) return

        suggestJob?.cancel()
        searchJob?.cancel()
        searchHistoryStore.record(trimmed)

        val byLyrics = localState.value.searchByLyrics
        localState.update { it.copy(searching = true, suggestions = emptyList(), status = "") }

        searchJob = viewModelScope.launch {
            try {
                val combined = withContext(Dispatchers.IO) {
                    if (byLyrics) {
                        searchByLyricsParallel(trimmed)
                    } else {
                        searchCombinedWithOfflineFallback(trimmed)
                    }
                }
                val hasAny = combined.topResults.isNotEmpty() ||
                    combined.artists.isNotEmpty() ||
                    combined.albums.isNotEmpty() ||
                    combined.playlists.isNotEmpty() ||
                    combined.stations.isNotEmpty() ||
                    combined.songs.isNotEmpty()
                val statusMsg = when {
                    !hasAny -> combined.note.ifBlank {
                        if (byLyrics) "没有找到匹配歌曲" else "没有找到匹配歌手、专辑、歌单或歌曲"
                    }
                    else -> combined.note
                }
                localState.update {
                    it.copy(
                        topResults = combined.topResults,
                        artists = combined.artists,
                        albums = combined.albums,
                        playlists = combined.playlists,
                        stations = combined.stations,
                        results = combined.songs,
                        lyricSnippets = combined.lyricSnippets,
                        searching = false,
                        status = statusMsg
                    )
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                localState.update {
                    it.copy(
                        searching = false,
                        status = "搜索失败：${e.message ?: "网络超时"}"
                    )
                }
            }
        }
    }

    /**
     * 双通道并行歌词搜歌：
     * 1. Apple Music 原生歌词索引检索（`with=lyricHighlights,lyrics,naturalLanguage,serverBubbles`），
     *    直接返回可播放曲目与官方歌词高亮片段，支持中/英/日/韩全语种；
     * 2. QQ 音乐现代桌面歌词搜索（`DoSearchForQQMusicDesktop search_type=7`）+ 网易云 `1006` + 酷狗兜底，
     *    再并行回查 Apple Music 目录匹配最贴合曲目；
     * 任一通道异常互不影响，避免单点接口波动导致整个歌词搜索不可用。
     */
    private suspend fun searchByLyricsParallel(trimmed: String): CombinedSearchResult = coroutineScope {
        val appleNativeDeferred = async(Dispatchers.IO) {
            try {
                Result.success(MusicRepository.api.searchSongsByLyrics(trimmed, limit = 15))
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                Result.failure<List<AppleLyricSearchHit>>(e)
            }
        }

        val externalDeferred = async(Dispatchers.IO) {
            try {
                Result.success(qqMusicClient.searchSongsByLyricsWithSnippets(trimmed).take(6))
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                Result.failure<List<LyricSearchCandidate>>(e)
            }
        }

        val appleResult = appleNativeDeferred.await()
        val externalResult = externalDeferred.await()
        val appleNativeHits = appleResult.getOrDefault(emptyList())
        val externalCandidates = externalResult.getOrDefault(emptyList())

        val resolvedExternalBatches = externalCandidates.map { candidate ->
            async(Dispatchers.IO) {
                try {
                    val artistPart = candidate.song.artist
                        .takeUnless { it.isBlank() || it == "未知艺人" }
                        .orEmpty()
                    val queryTerm = listOf(candidate.song.title, artistPart)
                        .filter { it.isNotBlank() }
                        .joinToString(" ")
                        .trim()
                    if (queryTerm.isEmpty()) return@async emptyList()
                    val catalogSongs = MusicRepository.searchCatalog(queryTerm, 5)
                        .songs
                        .map { it.toSongHit() }
                    selectBestAppleMatches(candidate.song, catalogSongs)
                        .map { it to candidate.lyricSnippet }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Exception) {
                    emptyList()
                }
            }
        }.awaitAll()

        val merged = ArrayList<SongHit>()
        val snippets = LinkedHashMap<String, String>()
        val seenIds = HashSet<String>()
        val seenSig = HashSet<String>()

        fun addSong(song: SongHit, snippet: String) {
            if (merged.size >= 15) return
            val rawId = song.id.trim()
            val primaryId = song.providerSongId?.trim()?.ifBlank { rawId } ?: rawId
            val sigKey = normalizeSignature(song.title, song.artist)
            if ((rawId.isNotEmpty() && rawId in seenIds) ||
                (primaryId.isNotEmpty() && primaryId in seenIds) ||
                sigKey in seenSig
            ) {
                if (snippet.isNotBlank() && rawId.isNotEmpty() && snippets[rawId].isNullOrBlank()) {
                    snippets[rawId] = snippet
                }
                return
            }
            if (rawId.isNotEmpty()) seenIds.add(rawId)
            if (primaryId.isNotEmpty()) seenIds.add(primaryId)
            seenSig.add(sigKey)
            merged.add(song)
            if (snippet.isNotBlank() && rawId.isNotEmpty()) {
                snippets[rawId] = snippet
            }
        }

        // 1) Apple Music 官方明确命中歌词高亮的曲目最优先
        for (hit in appleNativeHits) {
            if (hit.hasLyricSnippet) {
                addSong(hit.song.toSongHit(), hit.lyricSnippet)
            }
        }
        // 2) QQ / 网易云 / 酷狗歌词搜歌命中并已映射到 Apple Music 目录的曲目
        for (batch in resolvedExternalBatches) {
            for ((song, snippet) in batch) {
                addSong(song, snippet)
            }
        }
        // 3) 其余 Apple Music 自然语言/歌词索引召回的曲目
        for (hit in appleNativeHits) {
            if (!hit.hasLyricSnippet) {
                addSong(hit.song.toSongHit(), hit.lyricSnippet)
            }
        }

        val appleErr = appleResult.exceptionOrNull()
        val externalErr = externalResult.exceptionOrNull()
        if (merged.isEmpty() && appleErr != null && externalErr != null) {
            throw appleErr
        }

        CombinedSearchResult(
            artists = emptyList(),
            albums = emptyList(),
            songs = merged,
            lyricSnippets = snippets,
            note = ""
        )
    }

    private fun selectBestAppleMatches(expected: SongHit, candidates: List<SongHit>): List<SongHit> {
        if (candidates.isEmpty()) return emptyList()
        val expectedTitle = ArtistAliasTable.normalizeKey(expected.title)
        val expectedArtists = expected.artist
            .takeUnless { it == "未知艺人" }
            .orEmpty()
            .split(Regex("[,/&、，;]+"))
            .map { ArtistAliasTable.normalizeKey(it) }
            .filter { it.isNotEmpty() }

        val scored = candidates.mapIndexedNotNull { idx, song ->
            val actualTitle = ArtistAliasTable.normalizeKey(song.title)
            val titleScore = when {
                expectedTitle.isBlank() || actualTitle.isBlank() -> 0
                actualTitle == expectedTitle -> 100
                actualTitle.contains(expectedTitle) || expectedTitle.contains(actualTitle) -> 70
                else -> 0
            }
            val actualArtist = ArtistAliasTable.normalizeKey(song.artist)
            val artistMatched = expectedArtists.isNotEmpty() && actualArtist.isNotBlank() &&
                expectedArtists.any { exp ->
                    actualArtist == exp ||
                        (exp.length >= 2 && actualArtist.contains(exp)) ||
                        (actualArtist.length >= 2 && exp.contains(actualArtist))
                }
            val score = titleScore + (if (artistMatched) 40 else 0) - idx * 3
            if (titleScore > 0 || artistMatched) song to score else null
        }.sortedByDescending { it.second }

        return if (scored.isNotEmpty()) {
            scored.take(2).map { it.first }
        } else {
            candidates.take(1)
        }
    }

    private fun searchCombinedWithOfflineFallback(trimmed: String): CombinedSearchResult {
        val localResult = try {
            MusicRepository.searchLocal(trimmed)
        } catch (_: Exception) {
            AppleSearchResult()
        }

        var catalogError: Throwable? = null
        val catalogResult = try {
            MusicRepository.searchCatalog(trimmed, 25)
        } catch (e: Exception) {
            catalogError = e
            null
        }

        val catalogExactArtists = if (catalogResult != null) {
            try {
                MusicRepository.api.resolveExactArtists(
                    term = trimmed,
                    initialCandidates = catalogResult.artists,
                    maxResults = MAX_EXACT_ARTISTS
                )
            } catch (_: Exception) {
                emptyList()
            }
        } else {
            emptyList()
        }

        val targetKeys = ArtistAliasTable.exactTargetKeys(trimmed)
        val localExactArtists = localResult.artists.filter {
            ArtistAliasTable.matchesTargetKeys(it.name, targetKeys)
        }

        val mergedArtists = mergeExactArtists(
            query = trimmed,
            catalogArtists = catalogExactArtists,
            localArtists = localExactArtists
        )

        val mergedAlbums = mergeAlbums(
            query = trimmed,
            catalogAlbums = catalogResult?.albums.orEmpty(),
            localAlbums = localResult.albums
        )

        // 合并目录歌单与本地歌单，并登记临时元数据确保点进歌单详情页有标题
        val mergedPlaylists = ArrayList<ApplePlaylist>()
        val seenPlIds = HashSet<String>()
        for (p in localResult.playlists) {
            if (p.id.isNotBlank() && seenPlIds.add(p.id)) mergedPlaylists.add(p)
        }
        for (p in catalogResult?.playlists.orEmpty()) {
            if (p.id.isNotBlank() && seenPlIds.add(p.id)) mergedPlaylists.add(p)
            if (mergedPlaylists.size >= MAX_PLAYLISTS) break
        }
        val topResults = catalogResult?.topResults.orEmpty().take(MAX_TOP_RESULTS)
        val allTransientPlaylists = mergedPlaylists + topResults.mapNotNull { it.playlist }
        if (allTransientPlaylists.isNotEmpty()) {
            MusicRepository.registerTransientPlaylists(allTransientPlaylists)
        }

        val mergedStations = catalogResult?.stations.orEmpty().take(MAX_STATIONS)

        val mergedSongs = ArrayList<SongHit>()
        val seenIds = HashSet<String>()
        val seenSignatures = HashSet<String>()

        fun addIfUnique(hit: SongHit) {
            val rawId = hit.id.trim()
            val primaryId = hit.providerSongId?.trim()?.ifBlank { rawId } ?: rawId
            val sig = normalizeSignature(hit.title, hit.artist)
            if ((rawId.isNotEmpty() && rawId in seenIds) ||
                (primaryId.isNotEmpty() && primaryId in seenIds) ||
                sig in seenSignatures
            ) {
                return
            }
            if (rawId.isNotEmpty()) seenIds.add(rawId)
            if (primaryId.isNotEmpty()) seenIds.add(primaryId)
            seenSignatures.add(sig)
            mergedSongs.add(hit)
        }

        for (s in localResult.songs) addIfUnique(s.toSongHit())
        for (s in catalogResult?.songs.orEmpty()) addIfUnique(s.toSongHit())

        val hasAnyMatch = topResults.isNotEmpty() ||
            mergedArtists.isNotEmpty() ||
            mergedAlbums.isNotEmpty() ||
            mergedPlaylists.isNotEmpty() ||
            mergedStations.isNotEmpty() ||
            mergedSongs.isNotEmpty()
        val note = when {
            catalogError != null && hasAnyMatch ->
                "网络异常，已展示本地资料库匹配"
            catalogError != null && !hasAnyMatch ->
                throw catalogError
            else -> ""
        }
        return CombinedSearchResult(
            topResults = topResults,
            artists = mergedArtists,
            albums = mergedAlbums,
            playlists = mergedPlaylists,
            stations = mergedStations,
            songs = mergedSongs,
            note = note
        )
    }

    private fun mergeAlbums(
        query: String,
        catalogAlbums: List<AppleAlbum>,
        localAlbums: List<AppleAlbum>
    ): List<SearchedAlbum> {
        val candidates = ArrayList<SearchedAlbum>()
        val seenIds = HashSet<String>()
        val seenSignatures = HashSet<String>()

        fun addAlbum(album: AppleAlbum) {
            val cleanName = album.name.trim()
            if (cleanName.isEmpty()) return
            val cleanId = album.id.trim()
            val cleanArtist = album.artistName.trim()
            val sig = normalizeSignature(cleanName, cleanArtist)
            if (cleanId.isNotEmpty() && cleanId in seenIds) return
            if (sig in seenSignatures) return

            if (cleanId.isNotEmpty()) seenIds.add(cleanId)
            seenSignatures.add(sig)
            candidates.add(
                SearchedAlbum(
                    id = cleanId,
                    name = cleanName,
                    artistName = cleanArtist,
                    artistId = album.artistId.trim(),
                    artworkUrl = album.artworkUrl.trim(),
                    year = album.year,
                    trackCount = album.trackCount,
                    storefront = album.catalogStorefront.trim(),
                    isLibrary = album.isLibrary || cleanId.isEmpty()
                )
            )
        }

        // 目录专辑优先，确保进入专辑页后能完整加载所有曲目
        for (a in catalogAlbums) addAlbum(a)
        for (a in localAlbums) addAlbum(a)

        val normQuery = ArtistAliasTable.normalizeKey(query)
        val ranked = candidates.withIndex().sortedWith(
            compareBy<IndexedValue<SearchedAlbum>>(
                { albumMatchRank(it.value, normQuery) },
                { if (it.value.isLibrary) 1 else 0 },
                { it.index }
            )
        )
        return ranked.map { it.value }.take(MAX_ALBUMS)
    }

    private fun albumMatchRank(album: SearchedAlbum, normQuery: String): Int {
        if (normQuery.isEmpty()) return 3
        val normName = ArtistAliasTable.normalizeKey(album.name)
        return when {
            normName == normQuery -> 0
            normName.startsWith(normQuery) -> 1
            normName.contains(normQuery) -> 2
            else -> 3
        }
    }

    private fun mergeExactArtists(
        query: String,
        catalogArtists: List<AppleArtist>,
        localArtists: List<AppleArtist>
    ): List<SearchedArtist> {
        val out = ArrayList<SearchedArtist>()
        val seenIds = HashSet<String>()
        val seenNameKeys = HashSet<String>()

        fun addArtist(artist: AppleArtist, allowDuplicateNameWithDistinctId: Boolean) {
            val cleanName = artist.name.trim()
            if (cleanName.isEmpty()) return
            val cleanId = artist.id.trim()
            val nameKey = ArtistAliasTable.normalizeKey(cleanName)
            if (cleanId.isNotEmpty() && cleanId in seenIds) return
            if (!allowDuplicateNameWithDistinctId && nameKey.isNotEmpty() && nameKey in seenNameKeys) return
            if (cleanId.isEmpty() && nameKey.isNotEmpty() && nameKey in seenNameKeys) return

            if (cleanId.isNotEmpty()) seenIds.add(cleanId)
            if (nameKey.isNotEmpty()) seenNameKeys.add(nameKey)

            val avatarUrl = artist.artworkUrl.trim().ifBlank {
                MusicRepository.findLocalArtistAvatar(cleanName)
            }
            out.add(
                SearchedArtist(
                    id = cleanId,
                    name = cleanName,
                    artworkUrl = avatarUrl,
                    subtitle = buildArtistSubtitle(artist, query)
                )
            )
        }

        for (a in catalogArtists) {
            addArtist(a, allowDuplicateNameWithDistinctId = true)
            if (out.size >= MAX_EXACT_ARTISTS) return out
        }
        for (a in localArtists) {
            addArtist(a, allowDuplicateNameWithDistinctId = false)
            if (out.size >= MAX_EXACT_ARTISTS) return out
        }
        return out
    }

    private fun buildArtistSubtitle(artist: AppleArtist, query: String): String {
        val displayKey = ArtistAliasTable.normalizeKey(artist.name)
        val queryKey = ArtistAliasTable.normalizeKey(query)
        return when {
            queryKey.isNotEmpty() && displayKey != queryKey -> "歌手 · $query"
            artist.genreNames.isNotEmpty() -> "歌手 · ${artist.genreNames.first()}"
            else -> "歌手"
        }
    }

    private fun normalizeSignature(title: String, artist: String): String =
        "${title.trim().lowercase(Locale.ROOT)}|${artist.trim().lowercase(Locale.ROOT)}"

    fun playSong(song: SongHit) {
        playbackRepository.playSongs(listOf(song), 0)
    }

    fun playNext(song: SongHit, onToast: (String, Boolean) -> Unit) {
        if (playbackRepository.playNext(song)) {
            onToast("已添加到下一首播放", false)
        }
    }

    fun startStation(station: AppleStation, onPlayed: () -> Unit, onToast: (String, Boolean) -> Unit) {
        if (station.id.isBlank() || localState.value.startingStationId != null) return
        localState.update { it.copy(startingStationId = station.id) }
        viewModelScope.launch {
            val res = radioRepository.startStation(station.id)
            localState.update { it.copy(startingStationId = null) }
            res.fold(
                onSuccess = {
                    onToast("已启动「${station.name}」", false)
                    onPlayed()
                },
                onFailure = { e ->
                    onToast("启动电台失败：${e.message ?: "网络异常"}", true)
                }
            )
        }
    }

    fun downloadSong(song: SongHit) {
        downloadRepository.startDownload(song)
    }

    private companion object {
        const val SUGGEST_DEBOUNCE_MS = 300L
        const val MAX_TOP_RESULTS = 2
        const val MAX_EXACT_ARTISTS = 3
        const val MAX_ALBUMS = 6
        const val MAX_PLAYLISTS = 6
        const val MAX_STATIONS = 4
    }
}
