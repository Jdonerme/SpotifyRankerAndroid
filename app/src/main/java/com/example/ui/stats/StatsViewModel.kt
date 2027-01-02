package com.example.ui.stats

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.example.AppContainer
import com.example.data.db.FavoriteEntityElo
import com.example.data.db.FavoriteEntityType
import com.example.data.db.TrackEloEntity
import com.example.domain.CreditsEnrichmentState
import com.example.domain.EntityEloHistorySummary
import com.example.domain.EntityScoreCalculator
import com.example.domain.EntityScoreMetrics
import com.example.domain.EntityStatsHistoryBuilder
import com.example.domain.FavoriteEntityNormalizer
import com.example.domain.LibraryStatsSnapshot
import com.example.domain.MetadataEnrichmentState
import com.example.domain.StatsAnalyticsEngine
import com.example.domain.TrackFormCalculator
import com.example.domain.TrackRecentForm
import com.example.domain.throttleLatest
import com.example.ui.rankings.TrackDetailSnapshot
import com.example.ui.rankings.loadTrackDetailSnapshot
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class StatsLookupTrackItem(
    val globalRank: Int,
    val track: TrackEloEntity,
)

data class StatsLookupEntityItem(
    val globalRank: Int,
    val entity: FavoriteEntityElo,
    val scoreMetrics: EntityScoreMetrics,
    val topGenres: List<String>,
    val topWriters: List<String> = emptyList(),
    val topProducers: List<String> = emptyList(),
    val releaseYears: Set<Int> = emptySet(),
)

data class StatsLookupCatalog(
    val tracks: List<StatsLookupTrackItem> = emptyList(),
    val albums: List<StatsLookupEntityItem> = emptyList(),
    val artists: List<StatsLookupEntityItem> = emptyList(),
)

data class EntityStatsDetailSnapshot(
    val globalRank: Int,
    val entity: FavoriteEntityElo,
    val scoreMetrics: EntityScoreMetrics,
    val history: EntityEloHistorySummary,
    val recentForm: TrackRecentForm,
    val libraryTracks: List<TrackEloEntity>,
    val topGenres: List<String>,
    val topWriters: List<String> = emptyList(),
    val topProducers: List<String> = emptyList(),
    val releaseYearLabel: String?,
    val totalPlays: Int,
    val tier1TrackCount: Int,
    val showTierBadges: Boolean,
)

data class StatsUiState(
    val snapshot: LibraryStatsSnapshot = LibraryStatsSnapshot(),
    val enrichment: MetadataEnrichmentState = MetadataEnrichmentState(),
    val creditsEnrichment: CreditsEnrichmentState = CreditsEnrichmentState(),
    val showTierBadges: Boolean = true,
    val hasFavoriteEntities: Boolean = false,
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

    private data class RawStatsInputs(
        val tracks: List<TrackEloEntity>,
        val plays: List<com.example.data.db.PlayEventEntity>,
        val logs: List<com.example.data.db.ComparisonLogEntity>,
        val sessions: List<com.example.data.db.RankingSessionEntity>,
        val settings: com.example.data.store.AppSettings,
    )

    private val hasFavoriteEntitiesFlow = combine(
        container.rankerDao.observeFavoriteEntityCount(FavoriteEntityType.ALBUM.dbValue),
        container.rankerDao.observeFavoriteEntityCount(FavoriteEntityType.ARTIST.dbValue),
    ) { albumCount, artistCount ->
        (albumCount + artistCount) > 0
    }

    private val rawDataFlow = combine(
        container.rankerDao.observeAllTracks(),
        container.rankerDao.observeAllPlayEvents(),
        container.rankerDao.observeAllComparisonLogs(),
        container.rankerDao.observeAllSessions(),
        container.settingsStore.settingsFlow,
    ) { tracks, plays, logs, sessions, settings ->
        RawStatsInputs(tracks, plays, logs, sessions, settings)
    }
        .throttleLatest(STATS_RECOMPUTE_THROTTLE_MS)
        .combine(hasFavoriteEntitiesFlow) { inputs, hasFavorites ->
            val snapshot = StatsAnalyticsEngine.computeSnapshot(
                tracks = inputs.tracks,
                playEvents = inputs.plays,
                comparisonLogs = inputs.logs,
                sessions = inputs.sessions,
                phase3Config = inputs.settings.phase3Config,
                tierCount = inputs.settings.tierCount,
                isSinglePlaylistMode = inputs.settings.isSinglePlaylistMode,
                prunedSongComparisonsCount = inputs.settings.prunedSongComparisonsCount,
            )
            val libraryGenres = snapshot.genreRows.map { it.genreName }
            val mergedSuggested = (libraryGenres + StatsUiState.DEFAULT_SUGGESTED_GENRES)
                .distinctBy { it.lowercase() }
            RawStatsBundle(
                snapshot = snapshot,
                showTiers = !inputs.settings.isSinglePlaylistMode,
                hasFavorites = hasFavorites,
                suggested = mergedSuggested,
            )
        }
        .flowOn(Dispatchers.Default)

    private data class RawStatsBundle(
        val snapshot: LibraryStatsSnapshot,
        val showTiers: Boolean,
        val hasFavorites: Boolean,
        val suggested: List<String>,
    )

    val uiState: StateFlow<StatsUiState> = combine(
        rawDataFlow,
        container.genreMetadataResolver.state,
        container.songwriterMetadataResolver.state,
    ) { bundle, enrichment, creditsEnrichment ->
        StatsUiState(
            snapshot = bundle.snapshot,
            enrichment = enrichment,
            creditsEnrichment = creditsEnrichment,
            showTierBadges = bundle.showTiers,
            hasFavoriteEntities = bundle.hasFavorites,
            isLoading = false,
            suggestedGenres = bundle.suggested,
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000L),
        initialValue = StatsUiState(),
    )

    /**
     * Separate catalog flow for the Stats -> Lookup tab (Songs, Albums, and Artists) so lookup
     * queries and entity browsing never trigger recomputation of [StatsAnalyticsEngine].
     */
    val lookupCatalog: StateFlow<StatsLookupCatalog> = combine(
        container.rankerDao.observeAllTracks(),
        container.rankerDao.observeFavoriteEntities(FavoriteEntityType.ALBUM.dbValue),
        container.rankerDao.observeFavoriteEntities(FavoriteEntityType.ARTIST.dbValue),
    ) { tracks, albums, artists ->
        Triple(tracks, albums, artists)
    }
        .throttleLatest(STATS_RECOMPUTE_THROTTLE_MS)
        .combine(kotlinx.coroutines.flow.flowOf(Unit)) { (tracks, albums, artists), _ ->
        val rankedTracks = tracks
            .sortedWith(
                compareByDescending<TrackEloEntity> { it.elo }
                    .thenBy { it.tier1Position ?: Int.MAX_VALUE }
                    .thenBy { it.title.lowercase(Locale.US) },
            )
            .mapIndexed { idx, track ->
                StatsLookupTrackItem(globalRank = idx + 1, track = track)
            }

        val albumMetricsByKey = EntityScoreCalculator.computeLiveAlbumMetricsByKey(tracks, albums)
        val artistMetricsByKey = EntityScoreCalculator.computeLiveArtistMetricsByKey(tracks, artists)

        val albumTracksByKey = HashMap<String, MutableList<TrackEloEntity>>()
        val artistTracksByKey = HashMap<String, MutableList<TrackEloEntity>>()
        for (track in tracks) {
            FavoriteEntityNormalizer.canonicalAlbumKeyForTrack(track)?.let { key ->
                albumTracksByKey.getOrPut(key) { mutableListOf() }.add(track)
            }
            val credited = FavoriteEntityNormalizer.extractCreditedArtists(track)
            val seen = HashSet<String>(credited.size)
            for (name in credited) {
                val key = FavoriteEntityNormalizer.canonicalArtistKey(name)
                if (seen.add(key)) {
                    artistTracksByKey.getOrPut(key) { mutableListOf() }.add(track)
                }
            }
        }

        val rankedAlbums = albums.mapIndexed { idx, album ->
            val entityTracks = albumTracksByKey[album.entityKey].orEmpty()
            val metrics = albumMetricsByKey[album.entityKey]
                ?: EntityScoreCalculator.computeAlbumMetrics(
                    rankedSongCount = album.rankedSongCount,
                    avgSongElo = album.avgSongElo,
                    totalAlbumTracks = album.totalAlbumTracks,
                )
            StatsLookupEntityItem(
                globalRank = idx + 1,
                entity = album,
                scoreMetrics = metrics,
                topGenres = EntityStatsHistoryBuilder.aggregateTopGenres(tracks = entityTracks, limit = 10),
                topWriters = EntityStatsHistoryBuilder.aggregateTopWriters(tracks = entityTracks, limit = 24),
                topProducers = EntityStatsHistoryBuilder.aggregateTopProducers(tracks = entityTracks, limit = 24),
                releaseYears = entityTracks.mapNotNull { it.releaseYear }.toSet(),
            )
        }

        val rankedArtists = artists.mapIndexed { idx, artist ->
            val entityTracks = artistTracksByKey[artist.entityKey].orEmpty()
            val metrics = artistMetricsByKey[artist.entityKey]
                ?: EntityScoreCalculator.computeArtistMetrics(
                    rankedSongCount = artist.rankedSongCount,
                    avgSongElo = artist.avgSongElo,
                )
            StatsLookupEntityItem(
                globalRank = idx + 1,
                entity = artist,
                scoreMetrics = metrics,
                topGenres = EntityStatsHistoryBuilder.aggregateTopGenres(tracks = entityTracks, limit = 10),
                topWriters = EntityStatsHistoryBuilder.aggregateTopWriters(tracks = entityTracks, limit = 32),
                topProducers = EntityStatsHistoryBuilder.aggregateTopProducers(tracks = entityTracks, limit = 32),
                releaseYears = entityTracks.mapNotNull { it.releaseYear }.toSet(),
            )
        }

        StatsLookupCatalog(
            tracks = rankedTracks,
            albums = rankedAlbums,
            artists = rankedArtists,
        )
    }
        .flowOn(Dispatchers.Default)
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000L),
            initialValue = StatsLookupCatalog(),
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

    fun resumeMetadataEnrichment() {
        container.genreMetadataResolver.resumeEnrichment()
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

    fun startCreditsEnrichment(forceRefresh: Boolean) {
        container.songwriterMetadataResolver.startEnrichment(forceRefresh = forceRefresh)
    }

    fun cancelCreditsEnrichment() {
        container.songwriterMetadataResolver.cancelEnrichment()
    }

    fun resumeCreditsEnrichment() {
        container.songwriterMetadataResolver.resumeEnrichment()
    }

    fun clearSongCredits() {
        viewModelScope.launch {
            val cleared = runCatching {
                container.songwriterMetadataResolver.clearCredits()
            }.getOrDefault(0)
            _statusBanner.value = if (cleared > 0) {
                "Cleared songwriter & producer credits on $cleared song${if (cleared == 1) "" else "s"}."
            } else {
                "No songwriter credits to clear."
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

    suspend fun loadEntityStatsDetail(entity: FavoriteEntityElo): EntityStatsDetailSnapshot =
        withContext(Dispatchers.IO) {
            val fresh = container.rankerDao.getFavoriteEntityByKey(entity.entityKey) ?: entity
            val sameTypeEntities = container.rankerDao.getFavoriteEntitiesOnce(fresh.entityType)
                .sortedWith(
                    compareByDescending<FavoriteEntityElo> { it.elo }
                        .thenBy { if (it.playlistPosition == null) 1 else 0 }
                        .thenBy { it.playlistPosition ?: Int.MAX_VALUE }
                        .thenBy { it.displayName.lowercase(Locale.US) },
                )
            val globalRank = sameTypeEntities
                .indexOfFirst { it.entityKey == fresh.entityKey }
                .let { if (it >= 0) it + 1 else 1 }

            val allTracks = container.rankerDao.getAllTracksOnce()
            val libraryTracks = EntityStatsHistoryBuilder.tracksForEntity(fresh, allTracks)
            val isAlbum = fresh.type == FavoriteEntityType.ALBUM
            val scoreMetrics = if (libraryTracks.isNotEmpty()) {
                if (isAlbum) {
                    EntityScoreCalculator.computeAlbumMetrics(
                        tracks = libraryTracks,
                        fallbackTotalTracks = fresh.totalAlbumTracks,
                    )
                } else {
                    EntityScoreCalculator.computeArtistMetrics(tracks = libraryTracks)
                }
            } else {
                if (isAlbum) {
                    EntityScoreCalculator.computeAlbumMetrics(
                        rankedSongCount = fresh.rankedSongCount,
                        avgSongElo = fresh.avgSongElo,
                        totalAlbumTracks = fresh.totalAlbumTracks,
                    )
                } else {
                    EntityScoreCalculator.computeArtistMetrics(
                        rankedSongCount = fresh.rankedSongCount,
                        avgSongElo = fresh.avgSongElo,
                    )
                }
            }

            val logs = container.rankerDao.getEntityComparisonLogsForKey(fresh.entityKey)
            val history = EntityStatsHistoryBuilder.buildHistory(entity = fresh, logs = logs)
            val recentForm = TrackFormCalculator.fromEntityLogs(entity = fresh, logsForEntity = logs)
            val topGenres = EntityStatsHistoryBuilder.aggregateTopGenres(libraryTracks, limit = 8)
            val topWriters = EntityStatsHistoryBuilder.aggregateTopWriters(libraryTracks, limit = 10)
            val topProducers = EntityStatsHistoryBuilder.aggregateTopProducers(libraryTracks, limit = 8)
            val releaseYearLabel = EntityStatsHistoryBuilder.releaseYearLabel(libraryTracks, isAlbum = isAlbum)
            val totalPlays = libraryTracks.sumOf { it.playCount }
            val tier1Count = libraryTracks.count { it.currentTier == 1 }
            val showTierBadges = uiState.value.showTierBadges

            EntityStatsDetailSnapshot(
                globalRank = globalRank,
                entity = fresh,
                scoreMetrics = scoreMetrics,
                history = history,
                recentForm = recentForm,
                libraryTracks = libraryTracks,
                topGenres = topGenres,
                topWriters = topWriters,
                topProducers = topProducers,
                releaseYearLabel = releaseYearLabel,
                totalPlays = totalPlays,
                tier1TrackCount = tier1Count,
                showTierBadges = showTierBadges,
            )
        }

    class Factory(private val container: AppContainer) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            return StatsViewModel(container) as T
        }
    }

    companion object {
        private const val STATS_RECOMPUTE_THROTTLE_MS = 1_500L
    }
}
