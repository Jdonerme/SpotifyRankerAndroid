package com.example.ui.favorites

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.example.AppContainer
import com.example.data.auth.SpotifyAuthState
import com.example.data.db.EntityComparisonLogEntity
import com.example.data.db.FavoriteEntityElo
import com.example.data.db.FavoriteEntityType
import com.example.data.db.TrackEloEntity
import com.example.data.store.AppSettings
import com.example.data.store.StagedEditOp
import com.example.domain.BinarySearchVote
import com.example.domain.ComparisonOutcome
import com.example.domain.EntityBinarySearchRankEngine
import com.example.domain.EntityBinarySearchRankResult
import com.example.domain.EntityBinarySearchSessionState
import com.example.domain.EntityCompareScope
import com.example.domain.EntityMatchup
import com.example.domain.EntityScoreCalculator
import com.example.domain.EntityScoreMetrics
import com.example.domain.EntityStatsHistoryBuilder
import com.example.domain.FavoriteEntityMatchmaker
import com.example.domain.FavoriteEntityNormalizer
import com.example.domain.FavoriteEntitySuggestion
import com.example.domain.FavoriteEntitySyncEngine
import com.example.domain.FavoriteReorderExecutionResult
import com.example.domain.FavoriteReorderPlan
import com.example.domain.FavoriteSeedSummary
import com.example.domain.FavoriteSuggestionAction
import com.example.domain.MatchupLookaheadQueue
import com.example.domain.PairwiseMatchmaker
import com.example.domain.RepresentativeTrackPick
import com.example.domain.Tier1ReorderProgress
import com.example.domain.TrackFormCalculator
import com.example.domain.TrackRecentForm
import com.example.domain.throttleLatest
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class EntityLeaderboardFilter(val label: String) {
    ALL("All"),
    IN_PLAYLIST("In Playlist"),
    CANDIDATES("Candidates"),
}

enum class EntityLeaderboardSortMode {
    PURE_ELO,
    ENTITY_SCORE;

    fun labelFor(type: FavoriteEntityType): String = when (this) {
        PURE_ELO -> "Pure Elo"
        ENTITY_SCORE -> if (type == FavoriteEntityType.ALBUM) "Album Score" else "Artist Score"
    }
}

enum class FavoriteLeaderboardSubView {
    LIST,
    SUGGESTIONS,
    REORDER,
    BINARY_SEARCH_RANK,
}

data class RankedEntityRow(
    val globalRank: Int,
    val entity: FavoriteEntityElo,
    val topSongTitles: List<String>,
    val scoreMetrics: EntityScoreMetrics,
)

data class EntityVoteFeedback(
    val nameA: String,
    val deltaA: Double,
    val nameB: String,
    val deltaB: Double,
    val isTie: Boolean,
)

private class EntityUndoRecord(
    @Volatile var logId: Long = 0L,
    val previousA: FavoriteEntityElo,
    val previousB: FavoriteEntityElo,
    val previousLogsA: List<EntityComparisonLogEntity>,
    val previousLogsB: List<EntityComparisonLogEntity>,
    val matchup: EntityMatchup,
)

data class EntityDragUndoSnapshot(
    val entityType: FavoriteEntityType,
    val movedKey: String,
    val movedName: String,
    val previousEntities: List<FavoriteEntityElo>,
    val insertedLogIds: List<Long>,
)

data class EntityArenaState(
    val activeType: FavoriteEntityType? = null,
    val scope: EntityCompareScope = EntityCompareScope.ALL_ELIGIBLE,
    val currentMatchup: EntityMatchup? = null,
    val topSongsA: List<String> = emptyList(),
    val topSongsB: List<String> = emptyList(),
    val metricsA: EntityScoreMetrics? = null,
    val metricsB: EntityScoreMetrics? = null,
    val comparisonsInRun: Int = 0,
    val rollIndex: Int = 0,
    val canUndo: Boolean = false,
    val lastFeedback: EntityVoteFeedback? = null,
)

data class EntityReorderUiState(
    val entityType: FavoriteEntityType = FavoriteEntityType.ALBUM,
    val isPlanning: Boolean = false,
    val plan: FavoriteReorderPlan? = null,
    val isExecuting: Boolean = false,
    val progress: Tier1ReorderProgress? = null,
    val lastResult: FavoriteReorderExecutionResult? = null,
    val errorMessage: String? = null,
)

data class EntityNotice(
    val id: Long,
    val message: String,
    val isError: Boolean = false,
    val showUndoDrag: Boolean = false,
)

data class EntityBinarySearchRankUiState(
    val session: EntityBinarySearchSessionState? = null,
    val historyStack: List<EntityBinarySearchSessionState> = emptyList(),
    val isPersisting: Boolean = false,
    val completionResult: EntityBinarySearchRankResult? = null,
    val lastCompletedUndoSnapshot: EntityDragUndoSnapshot? = null,
    val errorMessage: String? = null,
) {
    val canUndoStep: Boolean
        get() = historyStack.isNotEmpty() && !isPersisting && completionResult == null
}

data class FavoriteEntitiesUiState(
    val authState: SpotifyAuthState = SpotifyAuthState(),
    val settings: AppSettings = AppSettings(),
    val seededSongCount: Int = 0,
    val albums: List<FavoriteEntityElo> = emptyList(),
    val artists: List<FavoriteEntityElo> = emptyList(),
    val albumComparisonsCount: Int = 0,
    val artistComparisonsCount: Int = 0,
    val albumTopSongsByKey: Map<String, List<String>> = emptyMap(),
    val artistTopSongsByKey: Map<String, List<String>> = emptyMap(),
    val albumGenresByKey: Map<String, List<String>> = emptyMap(),
    val artistGenresByKey: Map<String, List<String>> = emptyMap(),
    val albumWritersByKey: Map<String, List<String>> = emptyMap(),
    val artistWritersByKey: Map<String, List<String>> = emptyMap(),
    val albumProducersByKey: Map<String, List<String>> = emptyMap(),
    val artistProducersByKey: Map<String, List<String>> = emptyMap(),
    val albumYearsByKey: Map<String, Set<Int>> = emptyMap(),
    val artistYearsByKey: Map<String, Set<Int>> = emptyMap(),
    val albumMetricsByKey: Map<String, EntityScoreMetrics> = emptyMap(),
    val artistMetricsByKey: Map<String, EntityScoreMetrics> = emptyMap(),
    val albumSuggestions: List<FavoriteEntitySuggestion> = emptyList(),
    val artistSuggestions: List<FavoriteEntitySuggestion> = emptyList(),
    val dismissedSuggestionKeys: Set<String> = emptySet(),
    val albumCompareScope: EntityCompareScope = EntityCompareScope.ALL_ELIGIBLE,
    val artistCompareScope: EntityCompareScope = EntityCompareScope.ALL_ELIGIBLE,
    val arena: EntityArenaState = EntityArenaState(),
    val leaderboardFilter: EntityLeaderboardFilter = EntityLeaderboardFilter.ALL,
    val leaderboardSortMode: EntityLeaderboardSortMode = EntityLeaderboardSortMode.PURE_ELO,
    val leaderboardSearch: String = "",
    val leaderboardSubView: FavoriteLeaderboardSubView = FavoriteLeaderboardSubView.LIST,
    val isEditMode: Boolean = false,
    val lastDragUndo: EntityDragUndoSnapshot? = null,
    val highlightedEntityKey: String? = null,
    val pendingScrollToEntityKey: String? = null,
    val recentDragDeltaByKey: Map<String, Double> = emptyMap(),
    val binarySearchState: EntityBinarySearchRankUiState = EntityBinarySearchRankUiState(),
    val reorderState: EntityReorderUiState = EntityReorderUiState(),
    val isSeeding: Boolean = false,
    val seedingStepText: String? = null,
    val lastSeedSummary: FavoriteSeedSummary? = null,
    val isMutatingSuggestion: Boolean = false,
    val notice: EntityNotice? = null,
) {
    fun entitiesFor(type: FavoriteEntityType): List<FavoriteEntityElo> =
        if (type == FavoriteEntityType.ALBUM) albums else artists

    fun comparisonsFor(type: FavoriteEntityType): Int =
        if (type == FavoriteEntityType.ALBUM) albumComparisonsCount else artistComparisonsCount

    fun compareScopeFor(type: FavoriteEntityType): EntityCompareScope =
        if (type == FavoriteEntityType.ALBUM) albumCompareScope else artistCompareScope

    fun visibleSuggestionsFor(type: FavoriteEntityType): List<FavoriteEntitySuggestion> {
        val raw = if (type == FavoriteEntityType.ALBUM) albumSuggestions else artistSuggestions
        return raw.filter { it.entity.entityKey !in dismissedSuggestionKeys }
    }

    fun metricsFor(type: FavoriteEntityType): Map<String, EntityScoreMetrics> =
        if (type == FavoriteEntityType.ALBUM) albumMetricsByKey else artistMetricsByKey

    fun filteredLeaderboardRows(
        type: FavoriteEntityType,
        queryOverride: String = leaderboardSearch,
    ): List<RankedEntityRow> {
        val topMap = if (type == FavoriteEntityType.ALBUM) albumTopSongsByKey else artistTopSongsByKey
        val metricsMap = metricsFor(type)
        val rawWithMetrics = entitiesFor(type).map { item ->
            val fallbackMetrics = if (type == FavoriteEntityType.ALBUM) {
                EntityScoreCalculator.computeAlbumMetrics(
                    rankedSongCount = item.rankedSongCount,
                    avgSongElo = item.avgSongElo,
                    totalAlbumTracks = item.totalAlbumTracks,
                )
            } else {
                EntityScoreCalculator.computeArtistMetrics(
                    rankedSongCount = item.rankedSongCount,
                    avgSongElo = item.avgSongElo,
                )
            }
            item to (metricsMap[item.entityKey] ?: fallbackMetrics)
        }
        val sorted = when (leaderboardSortMode) {
            EntityLeaderboardSortMode.PURE_ELO -> rawWithMetrics.sortedWith(
                compareByDescending<Pair<FavoriteEntityElo, EntityScoreMetrics>> { it.first.elo }
                    .thenBy { it.first.displayName.lowercase(Locale.US) },
            )
            EntityLeaderboardSortMode.ENTITY_SCORE -> rawWithMetrics.sortedWith(
                compareByDescending<Pair<FavoriteEntityElo, EntityScoreMetrics>> { it.second.hasLibrarySongs }
                    .thenByDescending { it.second.score }
                    .thenByDescending { it.first.elo }
                    .thenBy { it.first.displayName.lowercase(Locale.US) },
            )
        }
        val trimmedQuery = queryOverride.trim()
        val genresMap = if (type == FavoriteEntityType.ALBUM) albumGenresByKey else artistGenresByKey
        val writersMap = if (type == FavoriteEntityType.ALBUM) albumWritersByKey else artistWritersByKey
        val producersMap = if (type == FavoriteEntityType.ALBUM) albumProducersByKey else artistProducersByKey
        val yearsMap = if (type == FavoriteEntityType.ALBUM) albumYearsByKey else artistYearsByKey
        return sorted.mapIndexedNotNull { idx, (item, metrics) ->
            val passesFilter = when (leaderboardFilter) {
                EntityLeaderboardFilter.ALL -> true
                EntityLeaderboardFilter.IN_PLAYLIST -> item.inPlaylist
                EntityLeaderboardFilter.CANDIDATES -> !item.inPlaylist
            }
            if (!passesFilter) return@mapIndexedNotNull null
            if (trimmedQuery.isNotEmpty()) {
                val match = EntityStatsHistoryBuilder.matchesEntityQuery(
                    entity = item,
                    rawQuery = trimmedQuery,
                    entityGenres = genresMap[item.entityKey].orEmpty(),
                    entityWriters = writersMap[item.entityKey].orEmpty(),
                    entityProducers = producersMap[item.entityKey].orEmpty(),
                    entityYears = yearsMap[item.entityKey].orEmpty(),
                )
                if (!match) return@mapIndexedNotNull null
            }
            RankedEntityRow(
                globalRank = idx + 1,
                entity = item,
                topSongTitles = topMap[item.entityKey].orEmpty(),
                scoreMetrics = metrics,
            )
        }
    }

    fun unfilteredEntityRow(entity: FavoriteEntityElo): RankedEntityRow {
        val type = entity.type
        val topMap = if (type == FavoriteEntityType.ALBUM) albumTopSongsByKey else artistTopSongsByKey
        val metricsMap = metricsFor(type)
        val sorted = entitiesFor(type).sortedWith(
            compareByDescending<FavoriteEntityElo> { it.elo }
                .thenBy { it.displayName.lowercase(Locale.US) },
        )
        val foundIdx = sorted.indexOfFirst { it.entityKey == entity.entityKey }
        val freshEntity = if (foundIdx >= 0) sorted[foundIdx] else entity
        val globalRank = if (foundIdx >= 0) foundIdx + 1 else 1
        val fallbackMetrics = if (type == FavoriteEntityType.ALBUM) {
            EntityScoreCalculator.computeAlbumMetrics(
                rankedSongCount = freshEntity.rankedSongCount,
                avgSongElo = freshEntity.avgSongElo,
                totalAlbumTracks = freshEntity.totalAlbumTracks,
            )
        } else {
            EntityScoreCalculator.computeArtistMetrics(
                rankedSongCount = freshEntity.rankedSongCount,
                avgSongElo = freshEntity.avgSongElo,
            )
        }
        return RankedEntityRow(
            globalRank = globalRank,
            entity = freshEntity,
            topSongTitles = topMap[freshEntity.entityKey].orEmpty(),
            scoreMetrics = metricsMap[freshEntity.entityKey] ?: fallbackMetrics,
        )
    }
}

data class EntityDetailSnapshot(
    val row: RankedEntityRow,
    val recentForm: TrackRecentForm,
)

@OptIn(ExperimentalCoroutinesApi::class)
class FavoriteEntitiesViewModel(
    private val container: AppContainer,
) : ViewModel() {

    private val noticeIdGen = AtomicLong(0L)
    private val albumCompareScope = MutableStateFlow(EntityCompareScope.ALL_ELIGIBLE)
    private val artistCompareScope = MutableStateFlow(EntityCompareScope.ALL_ELIGIBLE)
    private val arenaState = MutableStateFlow(EntityArenaState())
    val activeArenaState: StateFlow<EntityArenaState> = arenaState.asStateFlow()
    private val leaderboardFilter = MutableStateFlow(EntityLeaderboardFilter.ALL)
    private val leaderboardSortMode = MutableStateFlow(EntityLeaderboardSortMode.PURE_ELO)
    private val _leaderboardSearch = MutableStateFlow("")
    val leaderboardSearchState: StateFlow<String> = _leaderboardSearch.asStateFlow()
    private val leaderboardSubView = MutableStateFlow(FavoriteLeaderboardSubView.LIST)
    private val dismissedSuggestions = MutableStateFlow<Set<String>>(emptySet())
    private data class EntityHighlightState(
        val highlightedKey: String? = null,
        val pendingScrollToKey: String? = null,
        val recentDeltaByKey: Map<String, Double> = emptyMap(),
    )

    private val isEditMode = MutableStateFlow(false)
    private val lastDragUndo = MutableStateFlow<EntityDragUndoSnapshot?>(null)
    private val highlightState = MutableStateFlow(EntityHighlightState())
    private val binarySearchRankState = MutableStateFlow(EntityBinarySearchRankUiState())
    private val reorderState = MutableStateFlow(EntityReorderUiState())
    private val isSeeding = MutableStateFlow(false)
    private val seedingStepText = MutableStateFlow<String?>(null)
    private val lastSeedSummary = MutableStateFlow<FavoriteSeedSummary?>(null)
    private val isMutatingSuggestion = MutableStateFlow(false)
    private val notice = MutableStateFlow<EntityNotice?>(null)

    private val undoStack = ArrayDeque<EntityUndoRecord>()
    private val seenPairKeys = mutableSetOf<String>()
    private val poolByKey = LinkedHashMap<String, FavoriteEntityElo>()
    private val cooldownKeys = mutableSetOf<String>()
    private val arenaLookahead = MatchupLookaheadQueue<EntityMatchup>(MatchupLookaheadQueue.DEFAULT_BUFFER_SIZE)
    private val recentEntityLogsCache = HashMap<String, List<EntityComparisonLogEntity>>()
    private val dbWriteChannel = Channel<suspend () -> Unit>(Channel.UNLIMITED)
    private val pendingDbWrites = AtomicInteger(0)
    private var nextPreloadSlotIndex: Int = 0
    private var arenaGeneration: Long = 0L
    private var refillJob: Job? = null

    @Volatile private var cachedAlbumTopSongs: Map<String, List<String>> = emptyMap()
    @Volatile private var cachedArtistTopSongs: Map<String, List<String>> = emptyMap()
    @Volatile private var cachedAlbumMetrics: Map<String, EntityScoreMetrics> = emptyMap()
    @Volatile private var cachedArtistMetrics: Map<String, EntityScoreMetrics> = emptyMap()

    init {
        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                val config = container.settingsStore.current().favoriteEntitiesConfig
                container.favoriteEntitySeedingEngine.repairLegacyEntitiesAndRefreshFromLibrary(config)
            }
        }
        viewModelScope.launch(Dispatchers.IO) {
            for (writeOp in dbWriteChannel) {
                runCatching { writeOp() }
            }
        }
        // Live-sync active arena cards when an album/artist's Elo is edited externally (e.g., on Leaderboard)
        viewModelScope.launch {
            arenaState
                .map { it.activeType }
                .distinctUntilChanged()
                .flatMapLatest { type ->
                    if (type == null) {
                        flowOf(emptyList())
                    } else {
                        container.rankerDao.observeFavoriteEntities(type.dbValue)
                    }
                }
                .collect { freshEntities ->
                    if (freshEntities.isNotEmpty()) {
                        syncFreshEntitiesIntoActiveArena(freshEntities)
                    }
                }
        }
    }

    private fun enqueueDbWrite(op: suspend () -> Unit) {
        pendingDbWrites.incrementAndGet()
        dbWriteChannel.trySend {
            try {
                op()
            } finally {
                pendingDbWrites.decrementAndGet()
            }
        }
    }

    private fun syncFreshEntitiesIntoActiveArena(freshEntities: List<FavoriteEntityElo>) {
        if (pendingDbWrites.get() > 0) return
        val current = arenaState.value
        val activeType = current.activeType ?: return
        val freshByKey = freshEntities.associateBy { it.entityKey }
        for ((key, fresh) in freshByKey) {
            if (key in poolByKey) {
                poolByKey[key] = fresh
            }
        }
        if (arenaLookahead.current != null || arenaLookahead.bufferedCount > 0) {
            arenaLookahead.transformAll { m ->
                val freshA = freshByKey[m.entityA.entityKey] ?: m.entityA
                val freshB = freshByKey[m.entityB.entityKey] ?: m.entityB
                if (freshA != m.entityA || freshB != m.entityB) {
                    m.copy(entityA = freshA, entityB = freshB)
                } else {
                    m
                }
            }
        }
        val currentMatch = current.currentMatchup ?: return
        val freshA = freshByKey[currentMatch.entityA.entityKey] ?: currentMatch.entityA
        val freshB = freshByKey[currentMatch.entityB.entityKey] ?: currentMatch.entityB
        if (freshA != currentMatch.entityA || freshB != currentMatch.entityB) {
            val updatedMatchup = currentMatch.copy(entityA = freshA, entityB = freshB)
            arenaState.value = buildEntityArenaState(
                activeType = activeType,
                scope = current.scope,
                matchup = updatedMatchup,
                comparisonsInRun = current.comparisonsInRun,
                rollIndex = current.rollIndex,
                canUndo = current.canUndo,
                lastFeedback = current.lastFeedback,
            )
        }
    }

    private data class TrackTopSongsCache(
        val tracks: List<TrackEloEntity>,
        val albumTopSongsByKey: Map<String, List<String>>,
        val artistTopSongsByKey: Map<String, List<String>>,
        val albumGenresByKey: Map<String, List<String>>,
        val artistGenresByKey: Map<String, List<String>>,
        val albumWritersByKey: Map<String, List<String>>,
        val artistWritersByKey: Map<String, List<String>>,
        val albumProducersByKey: Map<String, List<String>>,
        val artistProducersByKey: Map<String, List<String>>,
        val albumYearsByKey: Map<String, Set<Int>>,
        val artistYearsByKey: Map<String, Set<Int>>,
    )

    private data class DerivedDbState(
        val auth: SpotifyAuthState,
        val settings: AppSettings,
        val seededSongCount: Int,
        val albums: List<FavoriteEntityElo>,
        val artists: List<FavoriteEntityElo>,
        val albumComps: Int,
        val artistComps: Int,
        val albumTopSongsByKey: Map<String, List<String>>,
        val artistTopSongsByKey: Map<String, List<String>>,
        val albumGenresByKey: Map<String, List<String>>,
        val artistGenresByKey: Map<String, List<String>>,
        val albumWritersByKey: Map<String, List<String>>,
        val artistWritersByKey: Map<String, List<String>>,
        val albumProducersByKey: Map<String, List<String>>,
        val artistProducersByKey: Map<String, List<String>>,
        val albumYearsByKey: Map<String, Set<Int>>,
        val artistYearsByKey: Map<String, Set<Int>>,
        val albumMetricsByKey: Map<String, EntityScoreMetrics>,
        val artistMetricsByKey: Map<String, EntityScoreMetrics>,
        val albumSuggestions: List<FavoriteEntitySuggestion>,
        val artistSuggestions: List<FavoriteEntitySuggestion>,
    )

    private data class CountsAndStaged(
        val albumComps: Int,
        val artistComps: Int,
        val stagedAddIds: Set<String>,
    )

    private data class UiControlBundle(
        val albumScope: EntityCompareScope,
        val artistScope: EntityCompareScope,
        val arena: EntityArenaState,
        val filter: EntityLeaderboardFilter,
        val sortMode: EntityLeaderboardSortMode,
        val highlight: EntityHighlightState,
    )

    private data class SecondaryControlBundle(
        val subView: FavoriteLeaderboardSubView,
        val dismissed: Set<String>,
        val editMode: Boolean,
        val dragUndo: EntityDragUndoSnapshot?,
        val reorder: EntityReorderUiState,
    )

    private data class StatusBundle(
        val seeding: Boolean,
        val stepText: String?,
        val summary: FavoriteSeedSummary?,
        val mutating: Boolean,
        val notice: EntityNotice?,
    )

    // Computed ONLY when track_elo changes — throttled so rapid bursts coalesce without thrashing CPU
    private val trackTopSongsFlow = container.rankerDao.observeAllTracks()
        .throttleLatest(1_200L)
        .map { tracks ->
            val tracksByElo = tracks.sortedByDescending { it.elo }
            val albumTopMap = HashMap<String, MutableList<String>>()
            val artistTopMap = HashMap<String, MutableList<String>>()
            val albumGenresAcc = HashMap<String, LinkedHashSet<String>>()
            val artistGenresAcc = HashMap<String, LinkedHashSet<String>>()
            val albumWritersAcc = HashMap<String, LinkedHashSet<String>>()
            val artistWritersAcc = HashMap<String, LinkedHashSet<String>>()
            val albumProducersAcc = HashMap<String, LinkedHashSet<String>>()
            val artistProducersAcc = HashMap<String, LinkedHashSet<String>>()
            val albumYearsAcc = HashMap<String, HashSet<Int>>()
            val artistYearsAcc = HashMap<String, HashSet<Int>>()

            for (track in tracksByElo) {
                val genres = track.parsedGenres()
                val writers = track.parsedSongwriters()
                val producers = track.parsedProducers()
                val year = track.releaseYear

                FavoriteEntityNormalizer.canonicalAlbumKeyForTrack(track)?.let { aKey ->
                    val list = albumTopMap.getOrPut(aKey) { mutableListOf() }
                    if (list.size < 3) list.add(track.title)
                    if (genres.isNotEmpty()) albumGenresAcc.getOrPut(aKey) { LinkedHashSet() }.addAll(genres)
                    if (writers.isNotEmpty()) albumWritersAcc.getOrPut(aKey) { LinkedHashSet() }.addAll(writers)
                    if (producers.isNotEmpty()) albumProducersAcc.getOrPut(aKey) { LinkedHashSet() }.addAll(producers)
                    if (year != null) albumYearsAcc.getOrPut(aKey) { HashSet() }.add(year)
                }
                for (artistName in FavoriteEntityNormalizer.extractCreditedArtists(track)) {
                    val artKey = FavoriteEntityNormalizer.canonicalArtistKey(artistName)
                    val list = artistTopMap.getOrPut(artKey) { mutableListOf() }
                    if (list.size < 3) list.add(track.title)
                    if (genres.isNotEmpty()) artistGenresAcc.getOrPut(artKey) { LinkedHashSet() }.addAll(genres)
                    if (writers.isNotEmpty()) artistWritersAcc.getOrPut(artKey) { LinkedHashSet() }.addAll(writers)
                    if (producers.isNotEmpty()) artistProducersAcc.getOrPut(artKey) { LinkedHashSet() }.addAll(producers)
                    if (year != null) artistYearsAcc.getOrPut(artKey) { HashSet() }.add(year)
                }
            }
            cachedAlbumTopSongs = albumTopMap
            cachedArtistTopSongs = artistTopMap
            TrackTopSongsCache(
                tracks = tracks,
                albumTopSongsByKey = albumTopMap,
                artistTopSongsByKey = artistTopMap,
                albumGenresByKey = albumGenresAcc.mapValues { it.value.toList() },
                artistGenresByKey = artistGenresAcc.mapValues { it.value.toList() },
                albumWritersByKey = albumWritersAcc.mapValues { it.value.toList() },
                artistWritersByKey = artistWritersAcc.mapValues { it.value.toList() },
                albumProducersByKey = albumProducersAcc.mapValues { it.value.toList() },
                artistProducersByKey = artistProducersAcc.mapValues { it.value.toList() },
                albumYearsByKey = albumYearsAcc,
                artistYearsByKey = artistYearsAcc,
            )
        }
        .flowOn(Dispatchers.Default)

    private val countsFlow = combine(
        container.rankerDao.observeEntityComparisonCount(FavoriteEntityType.ALBUM.dbValue),
        container.rankerDao.observeEntityComparisonCount(FavoriteEntityType.ARTIST.dbValue),
        container.stagedAuditCommitStore.actions,
    ) { albumComps, artistComps, stagedActions ->
        val stagedAdds = stagedActions
            .flatMap { it.operations }
            .filter { it.op == StagedEditOp.ADD_TO_PLAYLIST }
            .map { it.track.id }
            .toSet()
        CountsAndStaged(albumComps, artistComps, stagedAdds)
    }

    private val authAndSettingsFlow = combine(
        container.authManager.authState,
        container.settingsStore.settingsFlow,
    ) { auth, settings -> auth to settings }

    // Metrics & suggestions recompute only when DB tables or staged actions change — never on arena taps
    private val derivedDbFlow = combine(
        authAndSettingsFlow,
        trackTopSongsFlow,
        container.rankerDao.observeFavoriteEntities(FavoriteEntityType.ALBUM.dbValue),
        container.rankerDao.observeFavoriteEntities(FavoriteEntityType.ARTIST.dbValue),
        countsFlow,
    ) { (auth, settings), trackCache, albums, artists, counts ->
        val albumMetricsMap = EntityScoreCalculator.computeLiveAlbumMetricsByKey(
            libraryTracks = trackCache.tracks,
            albums = albums,
        )
        val artistMetricsMap = EntityScoreCalculator.computeLiveArtistMetricsByKey(
            libraryTracks = trackCache.tracks,
            artists = artists,
        )
        cachedAlbumMetrics = albumMetricsMap
        cachedArtistMetrics = artistMetricsMap

        val allEntitiesAcrossBoth = albums + artists
        val favConfig = settings.favoriteEntitiesConfig
        val albumSuggestions = FavoriteEntitySyncEngine.evaluateSuggestions(
            entityType = FavoriteEntityType.ALBUM,
            entitiesOfType = albums,
            allFavoriteEntitiesAcrossBothTypes = allEntitiesAcrossBoth,
            libraryTracks = trackCache.tracks,
            config = favConfig,
            stagedAddTrackIds = counts.stagedAddIds,
        )
        val artistSuggestions = FavoriteEntitySyncEngine.evaluateSuggestions(
            entityType = FavoriteEntityType.ARTIST,
            entitiesOfType = artists,
            allFavoriteEntitiesAcrossBothTypes = allEntitiesAcrossBoth,
            libraryTracks = trackCache.tracks,
            config = favConfig,
            stagedAddTrackIds = counts.stagedAddIds,
        )

        DerivedDbState(
            auth = auth,
            settings = settings,
            seededSongCount = trackCache.tracks.size,
            albums = albums,
            artists = artists,
            albumComps = counts.albumComps,
            artistComps = counts.artistComps,
            albumTopSongsByKey = trackCache.albumTopSongsByKey,
            artistTopSongsByKey = trackCache.artistTopSongsByKey,
            albumGenresByKey = trackCache.albumGenresByKey,
            artistGenresByKey = trackCache.artistGenresByKey,
            albumWritersByKey = trackCache.albumWritersByKey,
            artistWritersByKey = trackCache.artistWritersByKey,
            albumProducersByKey = trackCache.albumProducersByKey,
            artistProducersByKey = trackCache.artistProducersByKey,
            albumYearsByKey = trackCache.albumYearsByKey,
            artistYearsByKey = trackCache.artistYearsByKey,
            albumMetricsByKey = albumMetricsMap,
            artistMetricsByKey = artistMetricsMap,
            albumSuggestions = albumSuggestions,
            artistSuggestions = artistSuggestions,
        )
    }.flowOn(Dispatchers.Default)

    private val filterAndSortFlow = combine(
        leaderboardFilter,
        leaderboardSortMode,
    ) { filter, sortMode ->
        filter to sortMode
    }

    private val uiControlsFlow = combine(
        albumCompareScope,
        artistCompareScope,
        arenaState,
        filterAndSortFlow,
        highlightState,
    ) { albScope, artScope, arena, (filter, sortMode), highlight ->
        UiControlBundle(albScope, artScope, arena, filter, sortMode, highlight)
    }

    private val secondaryFlow = combine(
        leaderboardSubView,
        dismissedSuggestions,
        isEditMode,
        lastDragUndo,
        reorderState,
    ) { sub, dismissed, edit, dragUndo, reorder ->
        SecondaryControlBundle(sub, dismissed, edit, dragUndo, reorder)
    }

    private val statusFlow = combine(
        isSeeding,
        seedingStepText,
        lastSeedSummary,
        isMutatingSuggestion,
        notice,
    ) { seeding, stepText, summary, mutating, n ->
        StatusBundle(seeding, stepText, summary, mutating, n)
    }

    private val statusAndBinaryFlow = combine(statusFlow, binarySearchRankState) { st, bin ->
        st to bin
    }

    val uiState: StateFlow<FavoriteEntitiesUiState> = combine(
        derivedDbFlow,
        uiControlsFlow,
        secondaryFlow,
        statusAndBinaryFlow,
    ) { db, ctrl, sec, (st, bin) ->
        FavoriteEntitiesUiState(
            authState = db.auth,
            settings = db.settings,
            seededSongCount = db.seededSongCount,
            albums = db.albums,
            artists = db.artists,
            albumComparisonsCount = db.albumComps + db.settings.prunedAlbumComparisonsCount,
            artistComparisonsCount = db.artistComps + db.settings.prunedArtistComparisonsCount,
            albumTopSongsByKey = db.albumTopSongsByKey,
            artistTopSongsByKey = db.artistTopSongsByKey,
            albumGenresByKey = db.albumGenresByKey,
            artistGenresByKey = db.artistGenresByKey,
            albumWritersByKey = db.albumWritersByKey,
            artistWritersByKey = db.artistWritersByKey,
            albumProducersByKey = db.albumProducersByKey,
            artistProducersByKey = db.artistProducersByKey,
            albumYearsByKey = db.albumYearsByKey,
            artistYearsByKey = db.artistYearsByKey,
            albumMetricsByKey = db.albumMetricsByKey,
            artistMetricsByKey = db.artistMetricsByKey,
            albumSuggestions = db.albumSuggestions,
            artistSuggestions = db.artistSuggestions,
            dismissedSuggestionKeys = sec.dismissed,
            albumCompareScope = ctrl.albumScope,
            artistCompareScope = ctrl.artistScope,
            arena = ctrl.arena,
            leaderboardFilter = ctrl.filter,
            leaderboardSortMode = ctrl.sortMode,
            leaderboardSearch = _leaderboardSearch.value,
            leaderboardSubView = sec.subView,
            isEditMode = sec.editMode,
            lastDragUndo = sec.dragUndo,
            highlightedEntityKey = ctrl.highlight.highlightedKey,
            pendingScrollToEntityKey = ctrl.highlight.pendingScrollToKey,
            recentDragDeltaByKey = ctrl.highlight.recentDeltaByKey,
            binarySearchState = bin,
            reorderState = sec.reorder,
            isSeeding = st.seeding,
            seedingStepText = st.stepText,
            lastSeedSummary = st.summary,
            isMutatingSuggestion = st.mutating,
            notice = st.notice,
        )
    }.flowOn(Dispatchers.Default)
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000),
            initialValue = FavoriteEntitiesUiState(),
        )

    private fun emitNotice(message: String, isError: Boolean = false, showUndoDrag: Boolean = false) {
        notice.value = EntityNotice(
            id = noticeIdGen.incrementAndGet(),
            message = message,
            isError = isError,
            showUndoDrag = showUndoDrag,
        )
    }

    fun dismissNotice() {
        notice.value = null
    }

    fun dismissSeedSummary() {
        lastSeedSummary.value = null
    }

    // ---- Seeding (Preserves Song Elo) ----

    fun seedFavoritesOnly(
        wipeEntityLogs: Boolean = false,
        targetType: FavoriteEntityType? = null,
    ) {
        if (isSeeding.value) return
        container.leaderboardRefreshTracker.recordExternalAction()
        viewModelScope.launch {
            isSeeding.value = true
            seedingStepText.value = "Preparing Favorite ${targetType?.pluralLabel ?: "Albums & Artists"}…"
            lastSeedSummary.value = null
            try {
                val settings = container.settingsStore.current()
                val token = if (!settings.mockDevModeEnabled && container.authManager.authState.value.isConnected) {
                    container.authManager.getValidAccessToken(settings.clientId)
                } else {
                    null
                }
                val summary = container.favoriteEntitySeedingEngine.seedFavoritesOnly(
                    accessToken = token,
                    config = settings.favoriteEntitiesConfig,
                    cacheModeEnabled = settings.cacheModeEnabled,
                    mockDevModeEnabled = settings.mockDevModeEnabled,
                    freezeLocalDb = settings.freezeLocalDb,
                    wipeEntityLogs = wipeEntityLogs,
                    targetType = targetType,
                    onProgress = { text -> seedingStepText.value = text },
                )
                if (wipeEntityLogs) {
                    container.settingsStore.resetPrunedEntityComparisonsCounts()
                }
                lastSeedSummary.value = summary
                dismissedSuggestions.value = emptySet()
                val message = when (targetType) {
                    FavoriteEntityType.ALBUM ->
                        "Seeded ${summary.totalAlbums} albums (${summary.albumsInPlaylist} in playlist). Artist & Song Elo untouched."
                    FavoriteEntityType.ARTIST ->
                        "Seeded ${summary.totalArtists} artists (${summary.artistsInPlaylist} in playlist). Album & Song Elo untouched."
                    null ->
                        "Seeded ${summary.totalAlbums} albums (${summary.albumsInPlaylist} in playlist) & " +
                            "${summary.totalArtists} artists (${summary.artistsInPlaylist} in playlist). Song Elo untouched."
                }
                emitNotice(message)
            } catch (err: Exception) {
                if (!isSurfacedGlobally(err)) {
                    emitNotice(err.message ?: "Failed to seed Favorite ${targetType?.pluralLabel ?: "Albums & Artists"}.", isError = true)
                }
            } finally {
                isSeeding.value = false
                seedingStepText.value = null
            }
        }
    }

    /**
     * Non-destructively reads the Favorite Albums and/or Favorite Artists playlist(s) to update
     * playlist membership, positions, representative tracks, and library candidates while
     * preserving all existing Album & Artist Elo ratings, RD, match counts, and history.
     *
     * When [targetType] is provided, only that page's playlist is read and synced.
     */
    fun syncFavoritePlaylists(targetType: FavoriteEntityType? = null) {
        if (isSeeding.value) return
        container.leaderboardRefreshTracker.recordExternalAction()
        viewModelScope.launch {
            isSeeding.value = true
            seedingStepText.value = when (targetType) {
                FavoriteEntityType.ALBUM -> "Syncing Favorite Albums playlist…"
                FavoriteEntityType.ARTIST -> "Syncing Favorite Artists playlist…"
                null -> "Syncing Favorite Albums & Artists playlists…"
            }
            try {
                val settings = container.settingsStore.current()
                val token = if (!settings.mockDevModeEnabled && container.authManager.authState.value.isConnected) {
                    container.authManager.getValidAccessToken(settings.clientId)
                } else {
                    null
                }
                val summary = container.favoriteEntitySeedingEngine.syncFavoritePlaylists(
                    accessToken = token,
                    config = settings.favoriteEntitiesConfig,
                    cacheModeEnabled = settings.cacheModeEnabled,
                    mockDevModeEnabled = settings.mockDevModeEnabled,
                    freezeLocalDb = settings.freezeLocalDb,
                    targetType = targetType,
                    onProgress = { text -> seedingStepText.value = text },
                )
                dismissedSuggestions.value = emptySet()
                emitNotice(summary.summaryMessage)
            } catch (err: Exception) {
                if (!isSurfacedGlobally(err)) {
                    emitNotice(err.message ?: "Failed to sync Favorite playlists.", isError = true)
                }
            } finally {
                isSeeding.value = false
                seedingStepText.value = null
            }
        }
    }

    // ---- Pairwise Comparison Arena ----

    fun selectCompareScope(type: FavoriteEntityType, scope: EntityCompareScope) {
        if (type == FavoriteEntityType.ALBUM) {
            albumCompareScope.value = scope
        } else {
            artistCompareScope.value = scope
        }
    }

    fun startPairwiseArena(
        type: FavoriteEntityType,
        scope: EntityCompareScope = uiState.value.compareScopeFor(type),
        preserveRunCount: Boolean = false,
    ) {
        selectCompareScope(type, scope)
        val generation = ++arenaGeneration
        refillJob?.cancel()
        viewModelScope.launch {
            val loaded = withContext(Dispatchers.IO) {
                val entities = container.rankerDao.getFavoriteEntitiesOnce(type.dbValue)
                val logs = container.rankerDao.getEntityComparisonLogsSince(
                    entityType = type.dbValue,
                    sinceMs = System.currentTimeMillis() - PairwiseMatchmaker.COOLDOWN_DAYS_MS,
                )
                entities to logs
            }
            if (generation != arenaGeneration) return@launch
            val (entities, recentLogs) = loaded
            val eligibleCount = when (scope) {
                EntityCompareScope.IN_PLAYLIST_ONLY -> entities.count { it.inPlaylist }
                else -> entities.size
            }
            if (eligibleCount < 2) {
                emitNotice(
                    "Need at least 2 ${type.pluralLabel.lowercase()} in that scope to start Quick Compare.",
                    isError = true,
                )
                return@launch
            }
            if (scope == EntityCompareScope.CANDIDATES_VS_PLAYLIST &&
                (entities.none { it.inPlaylist } || entities.none { !it.inPlaylist })
            ) {
                emitNotice(
                    "Candidates vs Playlist requires both in-playlist items and library candidates.",
                    isError = true,
                )
                return@launch
            }

            if (!preserveRunCount) {
                undoStack.clear()
            }
            seenPairKeys.clear()
            poolByKey.clear()
            entities.forEach { poolByKey[it.entityKey] = it }
            cooldownKeys.clear()
            cooldownKeys.addAll(FavoriteEntityMatchmaker.buildCooldownSet(recentLogs))
            recentEntityLogsCache.clear()
            arenaLookahead.clear()

            val initialBatch = withContext(Dispatchers.Default) {
                val poolList = poolByKey.values.toList()
                val localSeen = HashSet<String>()
                val batch = ArrayList<EntityMatchup>(MatchupLookaheadQueue.DEFAULT_BUFFER_SIZE + 1)
                var slot = 0
                repeat(MatchupLookaheadQueue.DEFAULT_BUFFER_SIZE + 1) {
                    val picked = FavoriteEntityMatchmaker.pickNextMatchup(
                        allEntities = poolList,
                        scope = scope,
                        cooldownPairKeys = cooldownKeys.toSet(),
                        sessionSeenPairKeys = localSeen,
                        slotIndex = slot,
                    )
                    slot++
                    if (picked != null && localSeen.add(picked.pairKey)) {
                        batch.add(picked)
                    }
                }
                batch to slot
            }
            if (generation != arenaGeneration) return@launch
            val (batch, nextSlot) = initialBatch
            val first = batch.firstOrNull()
            if (first == null) {
                emitNotice("Could not build a matchup for ${type.pluralLabel}.", isError = true)
                return@launch
            }
            val upcoming = batch.drop(1)
            batch.forEach { seenPairKeys.add(it.pairKey) }
            nextPreloadSlotIndex = nextSlot
            arenaLookahead.reset(firstMatchup = first, initialUpcoming = upcoming)

            // Preload artwork immediately for current + all buffered upcoming cards
            preloadEntityMatchupArtwork(batch)
            // Warm recent form logs for the first matchup + upcoming buffer in the background
            prefetchEntityLogsAsync(batch, generation)

            arenaState.value = buildEntityArenaState(
                activeType = type,
                scope = scope,
                matchup = first,
                comparisonsInRun = if (preserveRunCount) arenaState.value.comparisonsInRun else 0,
                rollIndex = 1,
                canUndo = undoStack.isNotEmpty(),
                lastFeedback = if (preserveRunCount) arenaState.value.lastFeedback else null,
            )
        }
    }

    fun switchArenaScope(scope: EntityCompareScope) {
        val activeType = arenaState.value.activeType ?: return
        startPairwiseArena(type = activeType, scope = scope, preserveRunCount = true)
    }

    fun recordEntityVote(outcome: ComparisonOutcome) {
        val current = arenaState.value
        val activeType = current.activeType ?: return
        val matchup = current.currentMatchup ?: return
        val generation = arenaGeneration
        container.leaderboardRefreshTracker.recordExternalAction()

        val nowMs = System.currentTimeMillis()
        val freshA = poolByKey[matchup.entityA.entityKey] ?: matchup.entityA
        val freshB = poolByKey[matchup.entityB.entityKey] ?: matchup.entityB
        val logsA = recentEntityLogsCache[freshA.entityKey].orEmpty()
        val logsB = recentEntityLogsCache[freshB.entityKey].orEmpty()
        val formA = TrackFormCalculator.fromEntityLogs(freshA, logsA, nowMs = nowMs)
        val formB = TrackFormCalculator.fromEntityLogs(freshB, logsB, nowMs = nowMs)
        val eval = FavoriteEntityMatchmaker.evaluateMatchup(
            entityA = freshA,
            entityB = freshB,
            outcome = outcome,
            nowMs = nowMs,
            recentFormA = formA,
            recentFormB = formB,
        )

        val undoRecord = EntityUndoRecord(
            previousA = freshA,
            previousB = freshB,
            previousLogsA = logsA,
            previousLogsB = logsB,
            matchup = matchup.copy(entityA = freshA, entityB = freshB),
        )
        undoStack.addLast(undoRecord)
        if (undoStack.size > 20) undoStack.removeFirst()

        poolByKey[freshA.entityKey] = eval.updatedA
        poolByKey[freshB.entityKey] = eval.updatedB
        cooldownKeys.add(matchup.pairKey)
        recentEntityLogsCache[freshA.entityKey] = (listOf(eval.log) + logsA).take(TrackFormCalculator.RECENT_FORM_WINDOW)
        recentEntityLogsCache[freshB.entityKey] = (listOf(eval.log) + logsB).take(TrackFormCalculator.RECENT_FORM_WINDOW)

        // Refresh buffered upcoming matchups with any updated Elo in memory and advance immediately
        arenaLookahead.transformAll(::hydrateEntityMatchupFromPool)
        val nextMatch = arenaLookahead.advance()?.let(::hydrateEntityMatchupFromPool)
        val feedback = EntityVoteFeedback(
            nameA = freshA.displayName,
            deltaA = eval.deltaA,
            nameB = freshB.displayName,
            deltaB = eval.deltaB,
            isTie = outcome == ComparisonOutcome.TIE,
        )

        // Persist vote strictly FIFO in the background without blocking the next card
        enqueueDbWrite {
            val logId = container.rankerDao.applyEntityComparison(
                updatedA = eval.updatedA,
                updatedB = eval.updatedB,
                log = eval.log,
            )
            undoRecord.logId = logId
            container.calibrationRecorder.recordEntityMatchup(
                entityA = freshA,
                entityB = freshB,
                outcome = outcome,
                interactionMode = com.example.data.db.CalibrationMatchupSnapshotEntity.MODE_QUICK_COMPARE,
                kFactor = eval.log.kFactor,
                eloDeltaA = eval.deltaA,
                eloDeltaB = eval.deltaB,
                linkedLogId = logId,
                recentLogsA = logsA,
                recentLogsB = logsB,
                nowMs = nowMs,
            )
            if (activeType == FavoriteEntityType.ALBUM) {
                container.favoriteEntitySeedingEngine.refreshArtistArtworksFromAlbums()
            }
        }

        if (nextMatch != null) {
            arenaState.value = buildEntityArenaState(
                activeType = activeType,
                scope = current.scope,
                matchup = nextMatch,
                comparisonsInRun = current.comparisonsInRun + 1,
                rollIndex = current.rollIndex + 1,
                canUndo = undoStack.isNotEmpty(),
                lastFeedback = feedback,
            )
            scheduleEntityLookaheadRefill(activeType, current.scope, generation)
        } else {
            // Buffer momentarily empty (very fast tapping): generate fallback off main thread
            viewModelScope.launch {
                val fallback = pickSingleFallbackEntityMatchup(current.scope, generation)
                if (generation != arenaGeneration) return@launch
                if (fallback != null) {
                    arenaLookahead.reset(firstMatchup = fallback)
                    preloadEntityMatchupArtwork(listOf(fallback))
                }
                arenaState.value = buildEntityArenaState(
                    activeType = activeType,
                    scope = current.scope,
                    matchup = fallback,
                    comparisonsInRun = current.comparisonsInRun + 1,
                    rollIndex = current.rollIndex + 1,
                    canUndo = undoStack.isNotEmpty(),
                    lastFeedback = feedback,
                )
                scheduleEntityLookaheadRefill(activeType, current.scope, generation)
            }
        }
    }

    fun skipEntityMatchup() {
        val current = arenaState.value
        val activeType = current.activeType ?: return
        if (current.currentMatchup == null) return
        val generation = arenaGeneration

        val nextMatch = arenaLookahead.advance()?.let(::hydrateEntityMatchupFromPool)
        if (nextMatch != null) {
            arenaState.value = buildEntityArenaState(
                activeType = activeType,
                scope = current.scope,
                matchup = nextMatch,
                comparisonsInRun = current.comparisonsInRun,
                rollIndex = current.rollIndex + 1,
                canUndo = current.canUndo,
                lastFeedback = current.lastFeedback,
            )
            scheduleEntityLookaheadRefill(activeType, current.scope, generation)
        } else {
            viewModelScope.launch {
                val fallback = pickSingleFallbackEntityMatchup(current.scope, generation)
                if (generation != arenaGeneration) return@launch
                if (fallback != null) {
                    arenaLookahead.reset(firstMatchup = fallback)
                    preloadEntityMatchupArtwork(listOf(fallback))
                }
                arenaState.value = buildEntityArenaState(
                    activeType = activeType,
                    scope = current.scope,
                    matchup = fallback,
                    comparisonsInRun = current.comparisonsInRun,
                    rollIndex = current.rollIndex + 1,
                    canUndo = current.canUndo,
                    lastFeedback = current.lastFeedback,
                )
                scheduleEntityLookaheadRefill(activeType, current.scope, generation)
            }
        }
    }

    fun undoLastEntityVote() {
        val last = undoStack.removeLastOrNull() ?: return
        val current = arenaState.value
        val activeType = current.activeType ?: return
        container.leaderboardRefreshTracker.recordExternalAction()

        poolByKey[last.previousA.entityKey] = last.previousA
        poolByKey[last.previousB.entityKey] = last.previousB
        cooldownKeys.remove(last.matchup.pairKey)
        recentEntityLogsCache[last.previousA.entityKey] = last.previousLogsA
        recentEntityLogsCache[last.previousB.entityKey] = last.previousLogsB

        // Push the current card back onto the front of the lookahead queue so re-voting
        // presents the exact same next matchup the user would have seen
        arenaLookahead.undoTo(last.matchup)
        arenaLookahead.transformAll(::hydrateEntityMatchupFromPool)

        arenaState.value = buildEntityArenaState(
            activeType = activeType,
            scope = current.scope,
            matchup = last.matchup,
            comparisonsInRun = (current.comparisonsInRun - 1).coerceAtLeast(0),
            rollIndex = (current.rollIndex - 1).coerceAtLeast(1),
            canUndo = undoStack.isNotEmpty(),
            lastFeedback = null,
        )

        enqueueDbWrite {
            val persistedId = last.logId
            if (persistedId > 0L) {
                container.rankerDao.undoEntityComparison(
                    restoredA = last.previousA,
                    restoredB = last.previousB,
                    logId = persistedId,
                )
                val domain = if (activeType == FavoriteEntityType.ARTIST) {
                    com.example.data.db.CalibrationMatchupSnapshotEntity.DOMAIN_ARTIST
                } else {
                    com.example.data.db.CalibrationMatchupSnapshotEntity.DOMAIN_ALBUM
                }
                container.calibrationRecorder.deleteByLinkedLogIds(domain, listOf(persistedId))
                if (activeType == FavoriteEntityType.ALBUM) {
                    container.favoriteEntitySeedingEngine.refreshArtistArtworksFromAlbums()
                }
            }
        }
    }

    fun exitArena() {
        arenaGeneration++
        refillJob?.cancel()
        refillJob = null
        undoStack.clear()
        seenPairKeys.clear()
        poolByKey.clear()
        cooldownKeys.clear()
        recentEntityLogsCache.clear()
        arenaLookahead.clear()
        nextPreloadSlotIndex = 0
        arenaState.value = EntityArenaState()
    }

    private fun hydrateEntityMatchupFromPool(matchup: EntityMatchup): EntityMatchup {
        val freshA = poolByKey[matchup.entityA.entityKey] ?: matchup.entityA
        val freshB = poolByKey[matchup.entityB.entityKey] ?: matchup.entityB
        return if (freshA != matchup.entityA || freshB != matchup.entityB) {
            matchup.copy(entityA = freshA, entityB = freshB)
        } else {
            matchup
        }
    }

    private fun buildEntityArenaState(
        activeType: FavoriteEntityType,
        scope: EntityCompareScope,
        matchup: EntityMatchup?,
        comparisonsInRun: Int,
        rollIndex: Int,
        canUndo: Boolean,
        lastFeedback: EntityVoteFeedback?,
    ): EntityArenaState {
        val topMap = if (activeType == FavoriteEntityType.ALBUM) cachedAlbumTopSongs else cachedArtistTopSongs
        val metricsMap = if (activeType == FavoriteEntityType.ALBUM) cachedAlbumMetrics else cachedArtistMetrics
        return EntityArenaState(
            activeType = activeType,
            scope = scope,
            currentMatchup = matchup,
            topSongsA = matchup?.let { topMap[it.entityA.entityKey].orEmpty() }.orEmpty(),
            topSongsB = matchup?.let { topMap[it.entityB.entityKey].orEmpty() }.orEmpty(),
            metricsA = matchup?.let { metricsMap[it.entityA.entityKey] },
            metricsB = matchup?.let { metricsMap[it.entityB.entityKey] },
            comparisonsInRun = comparisonsInRun,
            rollIndex = rollIndex,
            canUndo = canUndo,
            lastFeedback = lastFeedback,
        )
    }

    private fun scheduleEntityLookaheadRefill(
        type: FavoriteEntityType,
        scope: EntityCompareScope,
        generation: Long,
    ) {
        if (!arenaLookahead.needsRefill) return
        if (refillJob?.isActive == true) return
        refillJob = viewModelScope.launch {
            while (generation == arenaGeneration && arenaLookahead.needsRefill) {
                val deficit = (arenaLookahead.targetBufferSize - arenaLookahead.bufferedCount).coerceAtLeast(1)
                val poolSnapshot = poolByKey.values.toList()
                val cooldownSnapshot = cooldownKeys.toSet()
                val seenSnapshot = HashSet(seenPairKeys)
                val startSlot = nextPreloadSlotIndex

                val generated = withContext(Dispatchers.Default) {
                    val picks = ArrayList<EntityMatchup>(deficit)
                    var slot = startSlot
                    repeat(deficit) {
                        val picked = FavoriteEntityMatchmaker.pickNextMatchup(
                            allEntities = poolSnapshot,
                            scope = scope,
                            cooldownPairKeys = cooldownSnapshot,
                            sessionSeenPairKeys = seenSnapshot,
                            slotIndex = slot,
                        )
                        slot++
                        if (picked != null && seenSnapshot.add(picked.pairKey)) {
                            picks.add(picked)
                        }
                    }
                    picks to slot
                }
                if (generation != arenaGeneration) return@launch
                val (picks, updatedSlot) = generated
                nextPreloadSlotIndex = updatedSlot
                if (picks.isEmpty()) break
                val accepted = ArrayList<EntityMatchup>(picks.size)
                for (pick in picks) {
                    if (seenPairKeys.add(pick.pairKey)) {
                        val hydrated = hydrateEntityMatchupFromPool(pick)
                        arenaLookahead.enqueueUpcoming(hydrated)
                        accepted.add(hydrated)
                    }
                }
                if (accepted.isNotEmpty()) {
                    preloadEntityMatchupArtwork(accepted)
                    prefetchEntityLogsAsync(accepted, generation)
                }
                if (accepted.isEmpty()) break
            }
        }
    }

    private suspend fun pickSingleFallbackEntityMatchup(
        scope: EntityCompareScope,
        generation: Long,
    ): EntityMatchup? {
        val poolSnapshot = poolByKey.values.toList()
        val cooldownSnapshot = cooldownKeys.toSet()
        val seenSnapshot = seenPairKeys.toSet()
        val slot = nextPreloadSlotIndex++
        val picked = withContext(Dispatchers.Default) {
            FavoriteEntityMatchmaker.pickNextMatchup(
                allEntities = poolSnapshot,
                scope = scope,
                cooldownPairKeys = cooldownSnapshot,
                sessionSeenPairKeys = seenSnapshot,
                slotIndex = slot,
            )
        } ?: return null
        if (generation != arenaGeneration) return null
        seenPairKeys.add(picked.pairKey)
        return hydrateEntityMatchupFromPool(picked)
    }

    private fun preloadEntityMatchupArtwork(matchups: List<EntityMatchup>) {
        val urls = matchups.flatMap { listOf(it.entityA.artworkUrl, it.entityB.artworkUrl) }
        container.artworkPreloader.preloadUrls(urls)
    }

    private fun prefetchEntityLogsAsync(
        matchups: List<EntityMatchup>,
        generation: Long,
    ) {
        val missingKeys = matchups
            .flatMap { listOf(it.entityA.entityKey, it.entityB.entityKey) }
            .distinct()
            .filter { it !in recentEntityLogsCache }
        if (missingKeys.isEmpty()) return
        viewModelScope.launch {
            val loaded = withContext(Dispatchers.IO) {
                missingKeys.associateWith { key ->
                    container.rankerDao.getEntityComparisonLogsForKey(key)
                }
            }
            if (generation != arenaGeneration) return@launch
            for ((key, logs) in loaded) {
                recentEntityLogsCache.putIfAbsent(key, logs)
            }
        }
    }

    private fun preloadBinarySearchEntityArtwork(session: EntityBinarySearchSessionState) {
        val urls = LinkedHashSet<String?>()
        urls.add(session.target.artworkUrl)
        urls.add(session.currentChallenger?.artworkUrl)
        if (!session.isComplete) {
            val branchBetter = EntityBinarySearchRankEngine.applyVote(session, BinarySearchVote.PREFER_TARGET)
            val branchWorse = EntityBinarySearchRankEngine.applyVote(session, BinarySearchVote.PREFER_CHALLENGER)
            urls.add(branchBetter.currentChallenger?.artworkUrl)
            urls.add(branchWorse.currentChallenger?.artworkUrl)
            if (!branchBetter.isComplete) {
                urls.add(EntityBinarySearchRankEngine.applyVote(branchBetter, BinarySearchVote.PREFER_TARGET).currentChallenger?.artworkUrl)
                urls.add(EntityBinarySearchRankEngine.applyVote(branchBetter, BinarySearchVote.PREFER_CHALLENGER).currentChallenger?.artworkUrl)
            }
            if (!branchWorse.isComplete) {
                urls.add(EntityBinarySearchRankEngine.applyVote(branchWorse, BinarySearchVote.PREFER_TARGET).currentChallenger?.artworkUrl)
                urls.add(EntityBinarySearchRankEngine.applyVote(branchWorse, BinarySearchVote.PREFER_CHALLENGER).currentChallenger?.artworkUrl)
            }
            if (session.canSkipChallenger) {
                urls.add(EntityBinarySearchRankEngine.skipCurrentChallenger(session).currentChallenger?.artworkUrl)
            }
        }
        container.artworkPreloader.preloadUrls(urls)
    }

    // ---- Leaderboard Filtering & Drag-to-Rank ----

    fun selectLeaderboardFilter(filter: EntityLeaderboardFilter) {
        leaderboardFilter.value = filter
    }

    fun selectLeaderboardSortMode(mode: EntityLeaderboardSortMode) {
        if (mode == EntityLeaderboardSortMode.ENTITY_SCORE && isEditMode.value) {
            isEditMode.value = false
        }
        leaderboardSortMode.value = mode
    }

    fun updateLeaderboardSearch(query: String) {
        _leaderboardSearch.value = query
    }

    fun setEditMode(enabled: Boolean) {
        if (enabled && uiState.value.settings.freezeLocalDb) {
            emitNotice("Local Room DB is frozen in Settings — unlock it to reorder.", isError = true)
            return
        }
        if (enabled && leaderboardSortMode.value != EntityLeaderboardSortMode.PURE_ELO) {
            leaderboardSortMode.value = EntityLeaderboardSortMode.PURE_ELO
        }
        isEditMode.value = enabled
    }

    fun moveEntityInLeaderboard(
        type: FavoriteEntityType,
        visibleRows: List<RankedEntityRow>,
        fromIndex: Int,
        toIndex: Int,
    ) {
        if (uiState.value.settings.freezeLocalDb) {
            emitNotice("Local Room DB is frozen — unlock it in Settings to reorder.", isError = true)
            return
        }
        if (leaderboardSortMode.value != EntityLeaderboardSortMode.PURE_ELO) {
            leaderboardSortMode.value = EntityLeaderboardSortMode.PURE_ELO
        }
        val entities = visibleRows.map { it.entity }
        val result = FavoriteEntityMatchmaker.computeDragReorder(
            visibleEntities = entities,
            fromIndex = fromIndex,
            toIndex = toIndex,
        ) ?: return

        viewModelScope.launch {
            try {
                val logIds = withContext(Dispatchers.IO) {
                    val ids = container.rankerDao.applyEntityDragReorder(
                        updatedEntities = result.updatedEntities,
                        logs = result.logs,
                    )
                    container.calibrationRecorder.recordEntityDragBatch(
                        previousByKey = result.previousEntities.associateBy { it.entityKey },
                        logs = result.logs,
                        insertedLogIds = ids,
                    )
                    if (type == FavoriteEntityType.ALBUM) {
                        container.favoriteEntitySeedingEngine.refreshArtistArtworksFromAlbums()
                    }
                    ids
                }
                val delta = result.movedDeltaElo.roundToInt()
                val signed = if (delta >= 0) "+$delta" else "$delta"
                lastDragUndo.value = EntityDragUndoSnapshot(
                    entityType = type,
                    movedKey = result.movedAfter.entityKey,
                    movedName = result.movedAfter.displayName,
                    previousEntities = result.previousEntities,
                    insertedLogIds = logIds,
                )
                highlightState.value = EntityHighlightState(
                    highlightedKey = result.movedAfter.entityKey,
                    recentDeltaByKey = mapOf(result.movedAfter.entityKey to result.movedDeltaElo),
                )
                emitNotice(
                    message = "Moved \"${result.movedAfter.displayName}\" ($signed Elo)",
                    showUndoDrag = true,
                )
            } catch (err: Exception) {
                emitNotice(err.message ?: "Failed to save rank order.", isError = true)
            }
        }
    }

    fun locateEntityInFullList(entityKey: String) {
        _leaderboardSearch.value = ""
        leaderboardFilter.value = EntityLeaderboardFilter.ALL
        highlightState.value = highlightState.value.copy(
            highlightedKey = entityKey,
            pendingScrollToKey = entityKey,
        )
    }

    fun consumePendingScroll() {
        val current = highlightState.value
        if (current.pendingScrollToKey != null) {
            highlightState.value = current.copy(pendingScrollToKey = null)
        }
    }

    fun clearHighlight(entityKey: String) {
        val current = highlightState.value
        if (current.highlightedKey == entityKey) {
            highlightState.value = current.copy(
                highlightedKey = null,
                recentDeltaByKey = current.recentDeltaByKey - entityKey,
            )
        }
    }

    fun undoLastDragReorder() {
        val snap = lastDragUndo.value ?: return
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    container.rankerDao.undoEntityDragReorder(
                        previousEntities = snap.previousEntities,
                        insertedLogIds = snap.insertedLogIds,
                    )
                    val domain = if (snap.entityType == FavoriteEntityType.ARTIST) {
                        com.example.data.db.CalibrationMatchupSnapshotEntity.DOMAIN_ARTIST
                    } else {
                        com.example.data.db.CalibrationMatchupSnapshotEntity.DOMAIN_ALBUM
                    }
                    container.calibrationRecorder.deleteByLinkedLogIds(domain, snap.insertedLogIds)
                    if (snap.entityType == FavoriteEntityType.ALBUM) {
                        container.favoriteEntitySeedingEngine.refreshArtistArtworksFromAlbums()
                    }
                }
                lastDragUndo.value = null
                highlightState.value = EntityHighlightState(highlightedKey = snap.movedKey)
                emitNotice("Undid rank move for \"${snap.movedName}\".")
            } catch (err: Exception) {
                emitNotice(err.message ?: "Failed to undo rank change.", isError = true)
            }
        }
    }

    // ---- "Rank This Album / Artist" Windowed Binary Search Insertion ----

    fun startBinarySearchRank(entityKey: String) {
        if (uiState.value.settings.freezeLocalDb) {
            emitNotice("Local Room DB is frozen in Settings — unlock it to rank.", isError = true)
            return
        }
        viewModelScope.launch {
            val target = withContext(Dispatchers.IO) {
                container.rankerDao.getFavoriteEntityByKey(entityKey)
            }
            if (target == null) {
                emitNotice("Could not find item to rank.", isError = true)
                return@launch
            }
            val loaded = withContext(Dispatchers.IO) {
                container.rankerDao.getFavoriteEntitiesOnce(target.entityType)
            }
            if (loaded.size < 2) {
                emitNotice("Need at least 2 seeded ${target.type.pluralLabel.lowercase()} to rank.")
                return@launch
            }
            val session = EntityBinarySearchRankEngine.startSession(target, loaded)
            if (session == null) {
                emitNotice("Need at least 2 seeded ${target.type.pluralLabel.lowercase()} to rank.")
                return@launch
            }
            preloadBinarySearchEntityArtwork(session)
            binarySearchRankState.value = EntityBinarySearchRankUiState(session = session)
            leaderboardSubView.value = FavoriteLeaderboardSubView.BINARY_SEARCH_RANK
        }
    }

    fun voteBinarySearch(vote: BinarySearchVote) {
        val current = binarySearchRankState.value
        val activeSession = current.session ?: return
        if (current.isPersisting || current.completionResult != null) return

        val nextSession = EntityBinarySearchRankEngine.applyVote(activeSession, vote)
        val nextHistory = current.historyStack + activeSession

        if (!nextSession.isComplete) {
            preloadBinarySearchEntityArtwork(nextSession)
            binarySearchRankState.value = current.copy(
                session = nextSession,
                historyStack = nextHistory,
                errorMessage = null,
            )
            return
        }

        viewModelScope.launch {
            binarySearchRankState.value = current.copy(
                session = nextSession,
                historyStack = nextHistory,
                isPersisting = true,
                errorMessage = null,
            )
            try {
                val result = EntityBinarySearchRankEngine.finalizePlacement(nextSession)
                val insertedLogIds = withContext(Dispatchers.IO) {
                    val ids = container.rankerDao.applyEntityDragReorder(
                        updatedEntities = result.updatedEntities,
                        logs = result.logs,
                    )
                    val anchorLogId = ids.firstOrNull()
                    val nowMs = System.currentTimeMillis()
                    for (step in nextSession.steps) {
                        val stepOutcome = if (step.vote == BinarySearchVote.PREFER_TARGET) {
                            ComparisonOutcome.WINNER_A
                        } else {
                            ComparisonOutcome.WINNER_B
                        }
                        container.calibrationRecorder.recordEntityMatchup(
                            entityA = nextSession.target,
                            entityB = step.opponent,
                            outcome = stepOutcome,
                            interactionMode = com.example.data.db.CalibrationMatchupSnapshotEntity.MODE_BINARY_SEARCH,
                            kFactor = 0.0,
                            eloDeltaA = result.deltaElo,
                            eloDeltaB = 0.0,
                            linkedLogId = anchorLogId,
                            nowMs = nowMs,
                        )
                    }
                    if (result.targetAfter.type == FavoriteEntityType.ALBUM) {
                        container.favoriteEntitySeedingEngine.refreshArtistArtworksFromAlbums()
                    }
                    ids
                }
                val undoSnapshot = EntityDragUndoSnapshot(
                    entityType = result.targetAfter.type,
                    movedKey = result.targetAfter.entityKey,
                    movedName = result.targetAfter.displayName,
                    previousEntities = result.previousEntities,
                    insertedLogIds = insertedLogIds,
                )
                lastDragUndo.value = undoSnapshot
                binarySearchRankState.value = binarySearchRankState.value.copy(
                    isPersisting = false,
                    completionResult = result,
                    lastCompletedUndoSnapshot = undoSnapshot,
                )
            } catch (err: Exception) {
                binarySearchRankState.value = current.copy(
                    isPersisting = false,
                    errorMessage = err.message ?: "Failed to save placement.",
                )
            }
        }
    }

    fun skipBinarySearchChallenger() {
        val current = binarySearchRankState.value
        val activeSession = current.session ?: return
        if (current.isPersisting || current.completionResult != null) return
        if (!activeSession.canSkipChallenger) return

        val nextSession = EntityBinarySearchRankEngine.skipCurrentChallenger(activeSession)
        binarySearchRankState.value = current.copy(
            session = nextSession,
            historyStack = current.historyStack + activeSession,
            errorMessage = null,
        )
    }

    fun undoBinarySearchStep() {
        val current = binarySearchRankState.value
        if (!current.canUndoStep) return
        val prev = current.historyStack.last()
        binarySearchRankState.value = current.copy(
            session = prev,
            historyStack = current.historyStack.dropLast(1),
            errorMessage = null,
        )
    }

    fun undoCompletedBinarySearch() {
        val current = binarySearchRankState.value
        val snap = current.lastCompletedUndoSnapshot ?: return
        if (current.isPersisting) return
        viewModelScope.launch {
            binarySearchRankState.value = current.copy(isPersisting = true)
            try {
                withContext(Dispatchers.IO) {
                    container.rankerDao.undoEntityDragReorder(
                        previousEntities = snap.previousEntities,
                        insertedLogIds = snap.insertedLogIds,
                    )
                    val domain = if (snap.entityType == FavoriteEntityType.ARTIST) {
                        com.example.data.db.CalibrationMatchupSnapshotEntity.DOMAIN_ARTIST
                    } else {
                        com.example.data.db.CalibrationMatchupSnapshotEntity.DOMAIN_ALBUM
                    }
                    container.calibrationRecorder.deleteByLinkedLogIds(domain, snap.insertedLogIds)
                    if (snap.entityType == FavoriteEntityType.ALBUM) {
                        container.favoriteEntitySeedingEngine.refreshArtistArtworksFromAlbums()
                    }
                }
                binarySearchRankState.value = EntityBinarySearchRankUiState()
                leaderboardSubView.value = FavoriteLeaderboardSubView.LIST
                lastDragUndo.value = null
                highlightState.value = EntityHighlightState(highlightedKey = snap.movedKey)
                emitNotice("Undid placement for \"${snap.movedName}\".")
            } catch (err: Exception) {
                binarySearchRankState.value = current.copy(
                    isPersisting = false,
                    errorMessage = err.message ?: "Failed to undo placement.",
                )
            }
        }
    }

    fun finishBinarySearchAndLocate() {
        val result = binarySearchRankState.value.completionResult
        binarySearchRankState.value = EntityBinarySearchRankUiState()
        leaderboardSubView.value = FavoriteLeaderboardSubView.LIST
        if (result != null) {
            _leaderboardSearch.value = ""
            leaderboardFilter.value = EntityLeaderboardFilter.ALL
            val deltaRounded = result.deltaElo.roundToInt()
            val signed = if (deltaRounded >= 0) "+$deltaRounded" else "$deltaRounded"
            highlightState.value = EntityHighlightState(
                highlightedKey = result.targetAfter.entityKey,
                pendingScrollToKey = result.targetAfter.entityKey,
                recentDeltaByKey = mapOf(result.targetAfter.entityKey to result.deltaElo),
            )
            emitNotice(
                message = "Ranked \"${result.targetAfter.displayName}\" at #${result.newRank} ($signed Elo)",
                showUndoDrag = true,
            )
        }
    }

    fun cancelBinarySearch() {
        binarySearchRankState.value = EntityBinarySearchRankUiState()
        leaderboardSubView.value = FavoriteLeaderboardSubView.LIST
    }

    // ---- Suggestions & History-Preserving Playlist Edits ----

    fun openSuggestionsView() {
        leaderboardSubView.value = FavoriteLeaderboardSubView.SUGGESTIONS
    }

    fun openReorderView(type: FavoriteEntityType) {
        leaderboardSubView.value = FavoriteLeaderboardSubView.REORDER
        refreshReorderPlan(type)
    }

    fun closeLeaderboardSubView() {
        leaderboardSubView.value = FavoriteLeaderboardSubView.LIST
    }

    fun dismissSuggestion(entityKey: String) {
        dismissedSuggestions.value = dismissedSuggestions.value + entityKey
    }

    fun restoreDismissedSuggestions() {
        dismissedSuggestions.value = emptySet()
    }

    fun applySuggestion(suggestion: FavoriteEntitySuggestion) {
        if (isMutatingSuggestion.value) return
        viewModelScope.launch {
            isMutatingSuggestion.value = true
            try {
                val settings = container.settingsStore.current()
                val token = if (!settings.mockDevModeEnabled && !settings.stageEditsEnabled &&
                    container.authManager.authState.value.isConnected
                ) {
                    container.authManager.getValidAccessToken(settings.clientId)
                } else {
                    null
                }
                val msg = when (suggestion.action) {
                    FavoriteSuggestionAction.ADD_TO_PLAYLIST -> {
                        val pick = suggestion.representativePick
                            ?: throw IllegalStateException("No available non-duplicate song found to add.")
                        container.favoriteEntitySyncEngine.applyAddEntityToPlaylist(
                            entity = suggestion.entity,
                            pick = pick,
                            accessToken = token,
                            config = settings.favoriteEntitiesConfig,
                            stageEditsEnabled = settings.stageEditsEnabled,
                            mockDevModeEnabled = settings.mockDevModeEnabled,
                        )
                    }
                    FavoriteSuggestionAction.REMOVE_FROM_PLAYLIST -> {
                        container.favoriteEntitySyncEngine.applyRemoveEntityFromPlaylist(
                            entity = suggestion.entity,
                            accessToken = token,
                            config = settings.favoriteEntitiesConfig,
                            stageEditsEnabled = settings.stageEditsEnabled,
                            mockDevModeEnabled = settings.mockDevModeEnabled,
                        )
                    }
                }
                emitNotice(msg)
            } catch (err: Exception) {
                if (!isSurfacedGlobally(err)) {
                    emitNotice(err.message ?: "Failed to update playlist.", isError = true)
                }
            } finally {
                isMutatingSuggestion.value = false
            }
        }
    }

    suspend fun loadEntityRecentForm(entity: FavoriteEntityElo): TrackRecentForm =
        withContext(Dispatchers.IO) {
            val logs = container.rankerDao.getEntityComparisonLogsForKey(entity.entityKey)
            TrackFormCalculator.fromEntityLogs(entity = entity, logsForEntity = logs)
        }

    suspend fun loadEntityDetailSnapshot(entity: FavoriteEntityElo): EntityDetailSnapshot {
        val row = uiState.value.unfilteredEntityRow(entity)
        val form = loadEntityRecentForm(row.entity)
        return EntityDetailSnapshot(row = row, recentForm = form)
    }

    fun manualAddCandidateToPlaylist(entity: FavoriteEntityElo) {
        if (isMutatingSuggestion.value) return
        viewModelScope.launch {
            isMutatingSuggestion.value = true
            try {
                val current = uiState.value
                val allEntities = current.albums + current.artists
                val stagedAdds = container.stagedAuditCommitStore.actions.value
                    .flatMap { it.operations }
                    .filter { it.op == StagedEditOp.ADD_TO_PLAYLIST }
                    .map { it.track.id }
                    .toSet()
                val occupied = buildSet {
                    allEntities.filter { it.inPlaylist }.mapNotNull { it.representativeTrackId }.forEach { add(it) }
                    addAll(stagedAdds)
                }
                val libraryTracks = withContext(Dispatchers.IO) { container.rankerDao.getAllTracksOnce() }
                val pick: RepresentativeTrackPick = FavoriteEntitySyncEngine.pickRepresentativeTrack(
                    entity = entity,
                    libraryTracks = libraryTracks,
                    occupiedTrackIdsAcrossBothPlaylists = occupied,
                ) ?: throw IllegalStateException(
                    "No eligible non-duplicate track found in your library for ${entity.displayName}.",
                )
                val settings = container.settingsStore.current()
                val token = if (!settings.mockDevModeEnabled && !settings.stageEditsEnabled &&
                    container.authManager.authState.value.isConnected
                ) {
                    container.authManager.getValidAccessToken(settings.clientId)
                } else {
                    null
                }
                val msg = container.favoriteEntitySyncEngine.applyAddEntityToPlaylist(
                    entity = entity,
                    pick = pick,
                    accessToken = token,
                    config = settings.favoriteEntitiesConfig,
                    stageEditsEnabled = settings.stageEditsEnabled,
                    mockDevModeEnabled = settings.mockDevModeEnabled,
                )
                emitNotice(msg)
            } catch (err: Exception) {
                if (!isSurfacedGlobally(err)) {
                    emitNotice(err.message ?: "Failed to add to playlist.", isError = true)
                }
            } finally {
                isMutatingSuggestion.value = false
            }
        }
    }

    /**
     * Targeted 1–2 API call refresh for a single Album ("Sync Singles & Edition") or Artist
     * ("Scan Artist's Singles") from the leaderboard overflow menu.
     */
    fun syncTargetedEntity(entity: FavoriteEntityElo) {
        if (isMutatingSuggestion.value) return
        viewModelScope.launch {
            isMutatingSuggestion.value = true
            try {
                val settings = container.settingsStore.current()
                val token = if (!settings.mockDevModeEnabled && container.authManager.authState.value.isConnected) {
                    runCatching { container.authManager.getValidAccessToken(settings.clientId) }.getOrNull()
                } else {
                    null
                }
                val summaryMessage = withContext(Dispatchers.IO) {
                    when (entity.type) {
                        FavoriteEntityType.ALBUM -> {
                            container.targetedAlbumSyncHelper.syncTargetedAlbum(
                                albumEntity = entity,
                                accessToken = token,
                                settings = settings,
                            ).summaryMessage
                        }
                        FavoriteEntityType.ARTIST -> {
                            container.targetedAlbumSyncHelper.scanArtistSingles(
                                artistEntity = entity,
                                accessToken = token,
                                settings = settings,
                            ).summaryMessage
                        }
                    }
                }
                runCatching {
                    withContext(Dispatchers.IO) {
                        container.favoriteEntitySeedingEngine.repairLegacyEntitiesAndRefreshFromLibrary(
                            settings.favoriteEntitiesConfig,
                        )
                    }
                }
                emitNotice(summaryMessage)
            } catch (err: Exception) {
                if (!isSurfacedGlobally(err)) {
                    emitNotice(err.message ?: "Targeted sync failed.", isError = true)
                }
            } finally {
                isMutatingSuggestion.value = false
            }
        }
    }

    // ---- In-Place LIS Playlist Reorder ----

    fun refreshReorderPlan(type: FavoriteEntityType) {
        if (reorderState.value.isExecuting) return
        viewModelScope.launch {
            reorderState.value = EntityReorderUiState(
                entityType = type,
                isPlanning = true,
            )
            try {
                val settings = container.settingsStore.current()
                val token = if (!settings.mockDevModeEnabled && container.authManager.authState.value.isConnected) {
                    container.authManager.getValidAccessToken(settings.clientId)
                } else {
                    null
                }
                val plan = withContext(Dispatchers.Default) {
                    container.favoriteEntitySyncEngine.buildReorderPlan(
                        entityType = type,
                        accessToken = token,
                        config = settings.favoriteEntitiesConfig,
                        mockDevModeEnabled = settings.mockDevModeEnabled,
                    )
                }
                reorderState.value = reorderState.value.copy(
                    isPlanning = false,
                    plan = plan,
                )
            } catch (err: Exception) {
                reorderState.value = reorderState.value.copy(
                    isPlanning = false,
                    plan = null,
                    errorMessage = if (isSurfacedGlobally(err)) null else (err.message ?: "Failed to plan playlist sort."),
                )
            }
        }
    }

    fun executeReorderPlan() {
        val current = reorderState.value
        val plan = current.plan ?: return
        if (current.isExecuting || current.isPlanning) return
        viewModelScope.launch {
            reorderState.value = current.copy(
                isExecuting = true,
                progress = null,
                lastResult = null,
                errorMessage = null,
            )
            try {
                val settings = container.settingsStore.current()
                val token = if (!plan.usedMockData && container.authManager.authState.value.isConnected) {
                    container.authManager.getValidAccessToken(settings.clientId)
                } else {
                    null
                }
                val result = container.favoriteEntitySyncEngine.executeReorderPlan(
                    plan = plan,
                    accessToken = token,
                    onProgress = { progress ->
                        reorderState.value = reorderState.value.copy(progress = progress)
                    },
                )
                val refreshed = runCatching {
                    withContext(Dispatchers.Default) {
                        container.favoriteEntitySyncEngine.buildReorderPlan(
                            entityType = plan.entityType,
                            accessToken = token,
                            config = settings.favoriteEntitiesConfig,
                            mockDevModeEnabled = settings.mockDevModeEnabled,
                        )
                    }
                }.getOrNull()
                reorderState.value = reorderState.value.copy(
                    isExecuting = false,
                    progress = null,
                    lastResult = result,
                    plan = refreshed ?: plan,
                )
            } catch (err: Exception) {
                reorderState.value = reorderState.value.copy(
                    isExecuting = false,
                    progress = null,
                    errorMessage = if (isSurfacedGlobally(err)) null else (err.message ?: "Playlist sort failed."),
                )
            }
        }
    }

    private fun isSurfacedGlobally(err: Throwable): Boolean =
        container.spotifyApiStatusTracker.isAlreadySurfacedGlobally(err) ||
            container.spotifyApiStatusTracker.matchesActiveIssueMessage(err.message)

    class Factory(private val container: AppContainer) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T =
            FavoriteEntitiesViewModel(container) as T
    }
}
