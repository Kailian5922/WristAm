package com.applemusic.lyricstool.wear.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.applemusic.android.apple.AppleAlbum
import com.applemusic.lyricstool.wear.data.LibraryRepository
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class LibraryAlbumsUiState(
    val albums: List<AppleAlbum> = emptyList(),
    val loading: Boolean = false,
    val error: String? = null
)

class LibraryAlbumsViewModel(
    private val libraryRepository: LibraryRepository
) : ViewModel() {

    private val _uiState = MutableStateFlow(LibraryAlbumsUiState())
    val uiState: StateFlow<LibraryAlbumsUiState> = _uiState.asStateFlow()

    init {
        load(force = false)
    }

    fun load(force: Boolean = false) {
        if (!force && _uiState.value.loading) return
        val cached = libraryRepository.cachedOnlineLibraryAlbums()
            ?: libraryRepository.localAggregatedAlbums().takeIf { it.isNotEmpty() }
        if (cached != null && _uiState.value.albums.isEmpty()) {
            _uiState.update { it.copy(albums = cached) }
        }
        _uiState.update { it.copy(loading = true, error = null) }
        viewModelScope.launch {
            val res = libraryRepository.fetchOnlineLibraryAlbums()
            res.fold(
                onSuccess = { list ->
                    _uiState.update { it.copy(albums = list, loading = false, error = null) }
                },
                onFailure = { err ->
                    val fallback = libraryRepository.localAggregatedAlbums()
                    _uiState.update { cur ->
                        cur.copy(
                            albums = if (cur.albums.isNotEmpty()) cur.albums else fallback,
                            loading = false,
                            error = if (cur.albums.isEmpty() && fallback.isEmpty()) err.message else null
                        )
                    }
                }
            )
        }
    }
}
