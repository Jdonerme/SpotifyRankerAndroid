package com.example.ui.favorites

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.example.AppContainer
import com.example.data.auth.SpotifyAuthState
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
import com.example.domain.FavoriteEntityMatchmaker
import com.example.domain.FavoriteEntityNormalizer
import com.example.domain.FavoriteEntitySuggestion
import com.example.domain.FavoriteEntitySyncEngine
import com.example.domain.FavoriteReorderExecutionResult
import com.example.domain.FavoriteReorderPlan
import com.example.domain.FavoriteSeedSummary
import com.example.domain.FavoriteSuggestionAction
import com.example.domain.PairwiseMatchmaker
import com.example.domain.RepresentativeTrackPick
import com.example.domain.Tier1ReorderProgress
import com.example.domain.TrackFormCalculator
import com.example.domain.TrackRecentForm
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.roundToInt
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

private data class EntityUndoRecord(
    val logId: Long,
    val previousA: FavoriteEntityElo,
    val previousB: FavoriteEntityElo,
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
        val q = queryOverride.trim().lowercase(Locale.US)
        return sorted.mapIndexedNotNull { idx, (item, metrics) ->
            val passesFilter = when (leaderboardFilter) {
                EntityLeaderboardFilter.ALL -> true
                EntityLeaderboardFilter.IN_PLAYLIST -> item.inPlaylist
                EntityLeaderboardFilter.CANDIDATES -> !item.inPlaylist
            }
            if (!passesFilter) return@mapIndexedNotNull null
            if (q.isNotEmpty()) {
                val match = item.displayName.lowercase(Locale.US).contains(q) ||
                    item.subtitle.lowercase(Locale.US).contains(q) ||
                    (item.representativeTrackTitle?.lowercase(Locale.US)?.contains(q) == true)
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
}

class FavoriteEntitiesViewModel(
    private val container: AppContainer,
) : ViewModel() {

    init {
        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                val config = container.settingsStore.current().favoriteEntitiesConfig
                container.favoriteEntitySeedingEngine.repairLegacyEntitiesAndRefreshFromLibrary(config)
            }
        }
    }

    private val noticeIdGen = AtomicLong(0L)
    private val albumCompareScope = MutableStateFlow(EntityCompareScope.ALL_ELIGIBLE)
    private val artistCompareScope = MutableStateFlow(EntityCompareScope.ALL_ELIGIBLE)
    private val arenaState = MutableStateFlow(EntityArenaState())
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

    private data class DbBundle(
        val auth: SpotifyAuthState,
        val settings: AppSettings,
        val tracks: List<TrackEloEntity>,
        val albums: List<FavoriteEntityElo>,
        val artists: List<FavoriteEntityElo>,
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

    private val dbFlow = combine(
        container.authManager.authState,
        container.settingsStore.settingsFlow,
        container.rankerDao.observeAllTracks(),
        container.rankerDao.observeFavoriteEntities(FavoriteEntityType.ALBUM.dbValue),
        container.rankerDao.observeFavoriteEntities(FavoriteEntityType.ARTIST.dbValue),
    ) { auth, settings, tracks, albums, artists ->
        DbBundle(auth, settings, tracks, albums, artists)
    }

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
        dbFlow,
        countsFlow,
        uiControlsFlow,
        secondaryFlow,
        statusAndBinaryFlow,
    ) { db, counts, ctrl, sec, (st, bin) ->
        val tracksByElo = db.tracks.sortedByDescending { it.elo }

        val albumTopMap = HashMap<String, MutableList<String>>()
        val artistTopMap = HashMap<String, MutableList<String>>()
        for (track in tracksByElo) {
            FavoriteEntityNormalizer.canonicalAlbumKeyForTrack(track)?.let { aKey ->
                val list = albumTopMap.getOrPut(aKey) { mutableListOf() }
                if (list.size < 3) list.add(track.title)
            }
            for (artistName in FavoriteEntityNormalizer.extractCreditedArtists(track)) {
                val artKey = FavoriteEntityNormalizer.canonicalArtistKey(artistName)
                val list = artistTopMap.getOrPut(artKey) { mutableListOf() }
                if (list.size < 3) list.add(track.title)
            }
        }

        val albumMetricsMap = EntityScoreCalculator.computeLiveAlbumMetricsByKey(
            libraryTracks = db.tracks,
            albums = db.albums,
        )
        val artistMetricsMap = EntityScoreCalculator.computeLiveArtistMetricsByKey(
            libraryTracks = db.tracks,
            artists = db.artists,
        )
        val enrichedArena = ctrl.arena.let { arena ->
            val matchup = arena.currentMatchup
            if (matchup == null || arena.activeType == null) {
                arena
            } else {
                val activeEntities = if (arena.activeType == FavoriteEntityType.ALBUM) {
                    db.albums
                } else {
                    db.artists
                }
                val activeEntitiesByKey = activeEntities.associateBy { it.entityKey }
                val freshA = activeEntitiesByKey[matchup.entityA.entityKey] ?: matchup.entityA
                val freshB = activeEntitiesByKey[matchup.entityB.entityKey] ?: matchup.entityB
                val activeMetricsMap = if (arena.activeType == FavoriteEntityType.ALBUM) {
                    albumMetricsMap
                } else {
                    artistMetricsMap
                }
                val activeTopMap = if (arena.activeType == FavoriteEntityType.ALBUM) {
                    albumTopMap
                } else {
                    artistTopMap
                }
                arena.copy(
                    currentMatchup = matchup.copy(entityA = freshA, entityB = freshB),
                    topSongsA = activeTopMap[freshA.entityKey].orEmpty(),
                    topSongsB = activeTopMap[freshB.entityKey].orEmpty(),
                    metricsA = activeMetricsMap[freshA.entityKey],
                    metricsB = activeMetricsMap[freshB.entityKey],
                )
            }
        }

        val allEntitiesAcrossBoth = db.albums + db.artists
        val favConfig = db.settings.favoriteEntitiesConfig
        val albumSuggestions = FavoriteEntitySyncEngine.evaluateSuggestions(
            entityType = FavoriteEntityType.ALBUM,
            entitiesOfType = db.albums,
            allFavoriteEntitiesAcrossBothTypes = allEntitiesAcrossBoth,
            libraryTracks = db.tracks,
            config = favConfig,
            stagedAddTrackIds = counts.stagedAddIds,
        )
        val artistSuggestions = FavoriteEntitySyncEngine.evaluateSuggestions(
            entityType = FavoriteEntityType.ARTIST,
            entitiesOfType = db.artists,
            allFavoriteEntitiesAcrossBothTypes = allEntitiesAcrossBoth,
            libraryTracks = db.tracks,
            config = favConfig,
            stagedAddTrackIds = counts.stagedAddIds,
        )

        FavoriteEntitiesUiState(
            authState = db.auth,
            settings = db.settings,
            seededSongCount = db.tracks.size,
            albums = db.albums,
            artists = db.artists,
            albumComparisonsCount = counts.albumComps + db.settings.prunedAlbumComparisonsCount,
            artistComparisonsCount = counts.artistComps + db.settings.prunedArtistComparisonsCount,
            albumTopSongsByKey = albumTopMap,
            artistTopSongsByKey = artistTopMap,
            albumMetricsByKey = albumMetricsMap,
            artistMetricsByKey = artistMetricsMap,
            albumSuggestions = albumSuggestions,
            artistSuggestions = artistSuggestions,
            dismissedSuggestionKeys = sec.dismissed,
            albumCompareScope = ctrl.albumScope,
            artistCompareScope = ctrl.artistScope,
            arena = enrichedArena,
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

    fun seedFavoritesOnly(wipeEntityLogs: Boolean = false) {
        if (isSeeding.value) return
        container.leaderboardRefreshTracker.recordExternalAction()
        viewModelScope.launch {
            isSeeding.value = true
            seedingStepText.value = "Preparing Favorite Albums & Artists…"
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
                    onProgress = { text -> seedingStepText.value = text },
                )
                if (wipeEntityLogs) {
                    container.settingsStore.resetPrunedEntityComparisonsCounts()
                }
                lastSeedSummary.value = summary
                dismissedSuggestions.value = emptySet()
                emitNotice(
                    "Seeded ${summary.totalAlbums} albums (${summary.albumsInPlaylist} in playlist) & " +
                        "${summary.totalArtists} artists (${summary.artistsInPlaylist} in playlist). Song Elo untouched.",
                )
            } catch (err: Exception) {
                if (!isSurfacedGlobally(err)) {
                    emitNotice(err.message ?: "Failed to seed Favorite Albums & Artists.", isError = true)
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
        viewModelScope.launch {
            val loaded = withContext(Dispatchers.IO) {
                val entities = container.rankerDao.getFavoriteEntitiesOnce(type.dbValue)
                val logs = container.rankerDao.getEntityComparisonLogsSince(
                    entityType = type.dbValue,
                    sinceMs = System.currentTimeMillis() - PairwiseMatchmaker.COOLDOWN_DAYS_MS,
                )
                entities to logs
            }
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

            val first = withContext(Dispatchers.Default) {
                FavoriteEntityMatchmaker.pickNextMatchup(
                    allEntities = poolByKey.values.toList(),
                    scope = scope,
                    cooldownPairKeys = cooldownKeys.toSet(),
                    sessionSeenPairKeys = seenPairKeys.toSet(),
                    slotIndex = 0,
                )
            }
            if (first == null) {
                emitNotice("Could not build a matchup for ${type.pluralLabel}.", isError = true)
                return@launch
            }
            seenPairKeys.add(first.pairKey)

            val topMap = if (type == FavoriteEntityType.ALBUM) {
                uiState.value.albumTopSongsByKey
            } else {
                uiState.value.artistTopSongsByKey
            }
            arenaState.value = EntityArenaState(
                activeType = type,
                scope = scope,
                currentMatchup = first,
                topSongsA = topMap[first.entityA.entityKey].orEmpty(),
                topSongsB = topMap[first.entityB.entityKey].orEmpty(),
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
        container.leaderboardRefreshTracker.recordExternalAction()

        viewModelScope.launch {
            val dbPair = withContext(Dispatchers.IO) {
                val nowMs = System.currentTimeMillis()
                val freshA = container.rankerDao.getFavoriteEntityByKey(matchup.entityA.entityKey) ?: matchup.entityA
                val freshB = container.rankerDao.getFavoriteEntityByKey(matchup.entityB.entityKey) ?: matchup.entityB
                val logsA = container.rankerDao.getEntityComparisonLogsForKey(freshA.entityKey)
                val logsB = container.rankerDao.getEntityComparisonLogsForKey(freshB.entityKey)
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
                val logId = container.rankerDao.applyEntityComparison(
                    updatedA = eval.updatedA,
                    updatedB = eval.updatedB,
                    log = eval.log,
                )
                // If an Album ranking changed, dynamically refresh artist artwork to reflect new top album!
                if (activeType == FavoriteEntityType.ALBUM) {
                    container.favoriteEntitySeedingEngine.refreshArtistArtworksFromAlbums()
                }
                val refreshedPool = container.rankerDao.getFavoriteEntitiesOnce(activeType.dbValue)
                Pair(Triple(freshA to freshB, eval, logId), refreshedPool)
            }

            val (voteTriple, refreshedPool) = dbPair
            val (freshPair, eval, logId) = voteTriple
            val (freshA, freshB) = freshPair

            undoStack.addLast(
                EntityUndoRecord(
                    logId = logId,
                    previousA = freshA,
                    previousB = freshB,
                    matchup = matchup.copy(entityA = freshA, entityB = freshB),
                ),
            )
            if (undoStack.size > 20) undoStack.removeFirst()

            poolByKey.clear()
            refreshedPool.forEach { poolByKey[it.entityKey] = it }
            poolByKey[freshA.entityKey] = eval.updatedA
            poolByKey[freshB.entityKey] = eval.updatedB
            cooldownKeys.add(matchup.pairKey)

            val nextMatch = withContext(Dispatchers.Default) {
                FavoriteEntityMatchmaker.pickNextMatchup(
                    allEntities = poolByKey.values.toList(),
                    scope = current.scope,
                    cooldownPairKeys = cooldownKeys.toSet(),
                    sessionSeenPairKeys = seenPairKeys.toSet(),
                    slotIndex = current.rollIndex,
                )
            }
            if (nextMatch != null) seenPairKeys.add(nextMatch.pairKey)

            val topMap = if (activeType == FavoriteEntityType.ALBUM) {
                uiState.value.albumTopSongsByKey
            } else {
                uiState.value.artistTopSongsByKey
            }
            arenaState.value = current.copy(
                currentMatchup = nextMatch,
                topSongsA = nextMatch?.let { topMap[it.entityA.entityKey].orEmpty() }.orEmpty(),
                topSongsB = nextMatch?.let { topMap[it.entityB.entityKey].orEmpty() }.orEmpty(),
                comparisonsInRun = current.comparisonsInRun + 1,
                rollIndex = current.rollIndex + 1,
                canUndo = undoStack.isNotEmpty(),
                lastFeedback = EntityVoteFeedback(
                    nameA = freshA.displayName,
                    deltaA = eval.deltaA,
                    nameB = freshB.displayName,
                    deltaB = eval.deltaB,
                    isTie = outcome == ComparisonOutcome.TIE,
                ),
            )
        }
    }

    fun skipEntityMatchup() {
        val current = arenaState.value
        val activeType = current.activeType ?: return
        if (current.currentMatchup == null) return

        viewModelScope.launch {
            val refreshedPool = withContext(Dispatchers.IO) {
                container.rankerDao.getFavoriteEntitiesOnce(activeType.dbValue)
            }
            poolByKey.clear()
            refreshedPool.forEach { poolByKey[it.entityKey] = it }

            val nextMatch = withContext(Dispatchers.Default) {
                FavoriteEntityMatchmaker.pickNextMatchup(
                    allEntities = poolByKey.values.toList(),
                    scope = current.scope,
                    cooldownPairKeys = cooldownKeys.toSet(),
                    sessionSeenPairKeys = seenPairKeys.toSet(),
                    slotIndex = current.rollIndex,
                )
            }
            if (nextMatch != null) seenPairKeys.add(nextMatch.pairKey)
            val topMap = if (activeType == FavoriteEntityType.ALBUM) {
                uiState.value.albumTopSongsByKey
            } else {
                uiState.value.artistTopSongsByKey
            }
            arenaState.value = current.copy(
                currentMatchup = nextMatch,
                topSongsA = nextMatch?.let { topMap[it.entityA.entityKey].orEmpty() }.orEmpty(),
                topSongsB = nextMatch?.let { topMap[it.entityB.entityKey].orEmpty() }.orEmpty(),
                rollIndex = current.rollIndex + 1,
            )
        }
    }

    fun undoLastEntityVote() {
        val last = undoStack.removeLastOrNull() ?: return
        val current = arenaState.value
        val activeType = current.activeType ?: return
        container.leaderboardRefreshTracker.recordExternalAction()

        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                container.rankerDao.undoEntityComparison(
                    restoredA = last.previousA,
                    restoredB = last.previousB,
                    logId = last.logId,
                )
                if (activeType == FavoriteEntityType.ALBUM) {
                    container.favoriteEntitySeedingEngine.refreshArtistArtworksFromAlbums()
                }
            }
            poolByKey[last.previousA.entityKey] = last.previousA
            poolByKey[last.previousB.entityKey] = last.previousB
            cooldownKeys.remove(last.matchup.pairKey)

            val topMap = if (activeType == FavoriteEntityType.ALBUM) {
                uiState.value.albumTopSongsByKey
            } else {
                uiState.value.artistTopSongsByKey
            }
            arenaState.value = current.copy(
                currentMatchup = last.matchup,
                topSongsA = topMap[last.matchup.entityA.entityKey].orEmpty(),
                topSongsB = topMap[last.matchup.entityB.entityKey].orEmpty(),
                comparisonsInRun = (current.comparisonsInRun - 1).coerceAtLeast(0),
                canUndo = undoStack.isNotEmpty(),
                lastFeedback = null,
            )
        }
    }

    fun exitArena() {
        undoStack.clear()
        seenPairKeys.clear()
        poolByKey.clear()
        cooldownKeys.clear()
        arenaState.value = EntityArenaState()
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
