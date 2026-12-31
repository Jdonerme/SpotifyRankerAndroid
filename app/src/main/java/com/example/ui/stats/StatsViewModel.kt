package com.example.ui.stats

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.example.AppContainer
import com.example.data.db.TrackEloEntity
import com.example.domain.LibraryStatsSnapshot
import com.example.domain.MetadataEnrichmentState
import com.example.domain.StatsAnalyticsEngine
import com.example.ui.rankings.TrackDetailSnapshot
import com.example.ui.rankings.loadTrackDetailSnapshot
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

data class StatsUiState(
    val snapshot: LibraryStatsSnapshot = LibraryStatsSnapshot(),
    val enrichment: MetadataEnrichmentState = MetadataEnrichmentState(),
    val showTierBadges: Boolean = true,
    val isLoading: Boolean = true,
    val suggestedGenres: List<String> = DEFAULT_SUGGESTED_GENRES,
) {
    companion object {
        val DEFAULT_SUGGESTED_GENRES = listOf(
            "Pop",
            "Hip-Hop / Rap",
            "R&B / Soul",
            "Alternative",
            "Indie Rock",
            "Indie Pop",
            "Rock",
            "Electronic",
            "Dance / Club",
            "Folk",
            "Jazz",
            "Country",
            "Metal",
            "Punk",
            "Latin",
            "Soundtrack",
        )
    }
}

class StatsViewModel(
    private val container: AppContainer,
) : ViewModel() {

    private val _statusBanner = MutableStateFlow<String?>(null)
    val statusBanner: StateFlow<String?> = _statusBanner.asStateFlow()

    private val rawDataFlow = combine(
        container.rankerDao.observeAllTracks(),
        container.rankerDao.observeAllPlayEvents(),
        container.rankerDao.observeAllComparisonLogs(),
        container.rankerDao.observeAllSessions(),
        container.settingsStore.settingsFlow,
    ) { tracks, plays, logs, sessions, settings ->
        val snapshot = StatsAnalyticsEngine.computeSnapshot(
            tracks = tracks,
            playEvents = plays,
            comparisonLogs = logs,
            sessions = sessions,
            phase3Config = settings.phase3Config,
            tierCount = settings.tierCount,
            isSinglePlaylistMode = settings.isSinglePlaylistMode,
            prunedSongComparisonsCount = settings.prunedSongComparisonsCount,
        )
        val libraryGenres = snapshot.genreRows.map { it.genreName }
        val mergedSuggested = (libraryGenres + StatsUiState.DEFAULT_SUGGESTED_GENRES)
            .distinctBy { it.lowercase() }
        Triple(snapshot, !settings.isSinglePlaylistMode, mergedSuggested)
    }.flowOn(Dispatchers.Default)

    val uiState: StateFlow<StatsUiState> = combine(
        rawDataFlow,
        container.genreMetadataResolver.state,
    ) { (snapshot, showTiers, suggested), enrichment ->
        StatsUiState(
            snapshot = snapshot,
            enrichment = enrichment,
            showTierBadges = showTiers,
            isLoading = false,
            suggestedGenres = suggested,
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000L),
        initialValue = StatsUiState(),
    )

    fun startMetadataEnrichment(
        includeMusicBrainz: Boolean,
        forceRefreshUnlocked: Boolean,
    ) {
        container.genreMetadataResolver.startEnrichment(
            includeMusicBrainz = includeMusicBrainz,
            forceRefreshUnlocked = forceRefreshUnlocked,
        )
    }

    fun cancelMetadataEnrichment() {
        container.genreMetadataResolver.cancelEnrichment()
    }

    fun clearAutoTaggedGenres() {
        viewModelScope.launch {
            val cleared = runCatching {
                container.genreMetadataResolver.clearAutoTaggedGenres()
            }.getOrDefault(0)
            _statusBanner.value = if (cleared > 0) {
                "Cleared auto-tagged genres on $cleared song${if (cleared == 1) "" else "s"} (manual edits kept)."
            } else {
                "No auto-tagged genres to clear."
            }
        }
    }

    fun saveManualGenres(
        trackId: String,
        genres: List<String>,
        applyToArtist: Boolean,
        onComplete: (Int) -> Unit = {},
    ) {
        viewModelScope.launch {
            val count = runCatching {
                container.genreMetadataResolver.saveManualGenres(
                    trackId = trackId,
                    genres = genres,
                    applyToArtist = applyToArtist,
                )
            }.getOrDefault(0)
            if (count > 0) {
                _statusBanner.value = if (applyToArtist && count > 1) {
                    "Updated genres on $count songs by this artist."
                } else {
                    "Saved custom genres for this song."
                }
            }
            onComplete(count)
        }
    }

    fun clearStatusBanner() {
        _statusBanner.value = null
    }

    suspend fun loadTrackDetail(track: TrackEloEntity): TrackDetailSnapshot {
        val fresh = runCatching { container.rankerDao.getTrackById(track.trackId) }.getOrNull() ?: track
        return loadTrackDetailSnapshot(container, fresh)
    }

    class Factory(private val container: AppContainer) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            return StatsViewModel(container) as T
        }
    }
}
