package com.example.ui.rankings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.work.WorkInfo
import androidx.work.WorkManager
import com.example.AppContainer
import com.example.data.auth.SpotifyAuthState
import com.example.data.db.TrackEloEntity
import com.example.data.store.AppSettings
import com.example.data.store.CacheSummary
import com.example.data.store.SingleToAlbumCandidate
import com.example.domain.BinarySearchRankEngine
import com.example.domain.BinarySearchRankResult
import com.example.domain.BinarySearchSessionState
import com.example.domain.BinarySearchVote
import com.example.domain.DragRankEloEngine
import com.example.domain.EditModeReorderSession
import com.example.domain.EffectiveRotationExecutionResult
import com.example.domain.EffectiveRotationPlan
import com.example.domain.EffectiveRotationProgress
import com.example.domain.EffectiveScoreBreakdown
import com.example.domain.EffectiveScoreEngine
import com.example.domain.LibrarySyncWorker
import com.example.domain.LibrarySyncWorkerOutcome
import com.example.domain.StagedSongMoveSummary
import com.example.domain.ListenMoreCandidate
import com.example.domain.ListenMoreGraduation
import com.example.domain.ListenMorePlan
import com.example.domain.ListenMoreSyncProgress
import com.example.domain.ListenMoreSyncResult
import com.example.domain.SeedProgress
import com.example.domain.SeedSummary
import com.example.domain.Tier1ReorderExecutionResult
import com.example.domain.Tier1ReorderPlan
import com.example.domain.Tier1ReorderProgress
import com.example.domain.TierSyncBatchProgress
import com.example.domain.TierSyncBatchResult
import com.example.domain.TierSyncDirection
import com.example.domain.TierSyncEngine
import com.example.domain.TierSyncSuggestion
import com.example.domain.TrackSearchQuery
import com.example.domain.throttleLatest
import com.example.ui.components.LibrarySyncUiState
import com.example.ui.components.SnippetPlaybackState
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class TierFilter(val label: String, val tierNumber: Int?) {
    ALL("All", null),
    TIER_1("Tier 1", 1),
    TIER_2("Tier 2", 2),
    TIER_3("Tier 3", 3),
    TIER_4("Tier 4", 4),
}

enum class RankingsSortMode(val label: String) {
    PURE_ELO("Pure Elo"),
    EFFECTIVE_SCORE("Hot Factor"),
}

enum class RankingsSubView {
    LEADERBOARD,
    TIER1_AUTO_SORT,
    EFFECTIVE_ROTATION,
    BINARY_SEARCH_RANK,
}

enum class SuggestionsSection(val label: String) {
    TIER_MOVES("Tier Moves"),
    DISCOVERY("Discovery"),
}

enum class TierMoveFilter(val label: String) {
    ALL("All"),
    PROMOTIONS("Promotions"),
    DEMOTIONS("Demotions"),
}

data class RankedTrackRow(
    val globalRank: Int,
    val entity: TrackEloEntity,
    val scoreBreakdown: EffectiveScoreBreakdown,
)

data class TierSyncUiState(
    val suggestions: List<TierSyncSuggestion> = emptyList(),
    val deselectedTrackIds: Set<String> = emptySet(),
    val dismissedTrackIds: Set<String> = emptySet(),
    val stagedTrackIds: Set<String> = emptySet(),
    val directionFilter: TierMoveFilter = TierMoveFilter.ALL,
    val isApplying: Boolean = false,
    val progress: TierSyncBatchProgress? = null,
    val lastResult: TierSyncBatchResult? = null,
    val errorMessage: String? = null,
) {
    val visibleSuggestions: List<TierSyncSuggestion>
        get() = suggestions.filter {
            it.track.trackId !in dismissedTrackIds && it.track.trackId !in stagedTrackIds
        }

    val dismissedCount: Int
        get() = suggestions.count {
            it.track.trackId in dismissedTrackIds && it.track.trackId !in stagedTrackIds
        }

    val stagedCount: Int
        get() = suggestions.count { it.track.trackId in stagedTrackIds }

    val filteredSuggestions: List<TierSyncSuggestion>
        get() = when (directionFilter) {
            TierMoveFilter.ALL -> visibleSuggestions
            TierMoveFilter.PROMOTIONS -> visibleSuggestions.filter { it.direction == TierSyncDirection.PROMOTE }
            TierMoveFilter.DEMOTIONS -> visibleSuggestions.filter { it.direction == TierSyncDirection.DEMOTE }
        }

    val selectedSuggestions: List<TierSyncSuggestion>
        get() = filteredSuggestions.filter { !it.isLocalTrack && it.track.trackId !in deselectedTrackIds }
}

data class Tier1AutoSortUiState(
    val useEffectiveScore: Boolean = false,
    val isPlanning: Boolean = false,
    val plan: Tier1ReorderPlan? = null,
    val isExecuting: Boolean = false,
    val progress: Tier1ReorderProgress? = null,
    val lastResult: Tier1ReorderExecutionResult? = null,
    val errorMessage: String? = null,
)

data class EffectiveRotationUiState(
    val isPlanning: Boolean = false,
    val plan: EffectiveRotationPlan? = null,
    val isExecuting: Boolean = false,
    val progress: EffectiveRotationProgress? = null,
    val lastResult: EffectiveRotationExecutionResult? = null,
    val errorMessage: String? = null,
)

data class ListenMoreUiState(
    val isPlanning: Boolean = false,
    val plan: ListenMorePlan? = null,
    val deselectedAddIds: Set<String> = emptySet(),
    val deselectedRemoveIds: Set<String> = emptySet(),
    val isSyncing: Boolean = false,
    val progress: ListenMoreSyncProgress? = null,
    val lastResult: ListenMoreSyncResult? = null,
    val errorMessage: String? = null,
) {
    val selectedAdditions: List<ListenMoreCandidate>
        get() = plan?.suggestedAdditions.orEmpty().filter { it.track.trackId !in deselectedAddIds }

    val selectedRemovals: List<ListenMoreGraduation>
        get() = plan?.suggestedRemovals.orEmpty().filter { it.trackId !in deselectedRemoveIds }
}

data class DragUndoSnapshot(
    val movedTrackId: String,
    val movedTrackTitle: String,
    val previousTracks: List<TrackEloEntity>,
    val insertedLogIds: List<Long>,
    val movedDeltaElo: Double,
)

data class RankingsTransientNotice(
    val id: Long,
    val message: String,
    val showUndoAction: Boolean = false,
)

enum class EditExitAction {
    NONE,
    VIEW_ONLY,
    EFFECTIVE_SCORE,
    SWITCH_TO_CATEGORY,
}

data class DragLeaderboardUiState(
    val isEditMode: Boolean = false,
    val isCommitting: Boolean = false,
    val lastUndoSnapshot: DragUndoSnapshot? = null,
    val highlightedTrackId: String? = null,
    val recentDeltaByTrackId: Map<String, Double> = emptyMap(),
    val pendingScrollToTrackId: String? = null,
    val transientNotice: RankingsTransientNotice? = null,
    val stagedSession: EditModeReorderSession? = null,
    val showSaveConfirmDialog: Boolean = false,
    val pendingExitAction: EditExitAction = EditExitAction.NONE,
    val pendingCategoryTarget: String? = null,
    val completedCategoryTarget: String? = null,
) {
    val stagedMoveSummaries: List<StagedSongMoveSummary>
        get() = EditModeReorderSession.buildMoveSummaries(stagedSession)

    val hasPendingEdits: Boolean
        get() = stagedMoveSummaries.isNotEmpty()

    val canUndo: Boolean
        get() = (isEditMode && stagedSession?.canUndoLastDrag == true) || lastUndoSnapshot != null
}

data class BinarySearchRankUiState(
    val session: BinarySearchSessionState? = null,
    val historyStack: List<BinarySearchSessionState> = emptyList(),
    val isPersisting: Boolean = false,
    val completionResult: BinarySearchRankResult? = null,
    val lastCompletedUndoSnapshot: DragUndoSnapshot? = null,
    val errorMessage: String? = null,
) {
    val canUndoStep: Boolean
        get() = historyStack.isNotEmpty() && !isPersisting && completionResult == null
}

data class RankingsUiState(
    val authState: SpotifyAuthState = SpotifyAuthState(),
    val settings: AppSettings = AppSettings(),
    val cacheSummary: CacheSummary = CacheSummary(),
    val allTrackCount: Int = 0,
    val tierCounts: Map<Int, Int> = emptyMap(),
    val displayedTracks: List<RankedTrackRow> = emptyList(),
    val selectedTier: TierFilter = TierFilter.ALL,
    val sortMode: RankingsSortMode = RankingsSortMode.PURE_ELO,
    val subView: RankingsSubView = RankingsSubView.LEADERBOARD,
    val suggestionsSection: SuggestionsSection = SuggestionsSection.TIER_MOVES,
    val searchQuery: String = "",
    val isSeeding: Boolean = false,
    val seedProgress: SeedProgress? = null,
    val lastSeedSummary: SeedSummary? = null,
    val seedError: String? = null,
    val tierSync: TierSyncUiState = TierSyncUiState(),
    val tier1AutoSort: Tier1AutoSortUiState = Tier1AutoSortUiState(),
    val effectiveRotation: EffectiveRotationUiState = EffectiveRotationUiState(),
    val listenMore: ListenMoreUiState = ListenMoreUiState(),
    val dragState: DragLeaderboardUiState = DragLeaderboardUiState(),
    val binarySearchState: BinarySearchRankUiState = BinarySearchRankUiState(),
)

@OptIn(FlowPreview::class, ExperimentalCoroutinesApi::class)
class RankingsViewModel(
    private val container: AppContainer,
) : ViewModel() {

    @Volatile
    private var latestAllTracksPureElo: List<TrackEloEntity> = emptyList()

    private val selectedTier = MutableStateFlow(TierFilter.ALL)
    private val sortMode = MutableStateFlow(RankingsSortMode.PURE_ELO)
    private val subView = MutableStateFlow(RankingsSubView.LEADERBOARD)
    private val suggestionsSection = MutableStateFlow(SuggestionsSection.TIER_MOVES)
    private val _searchQuery = MutableStateFlow("")
    val searchQueryState: StateFlow<String> = _searchQuery.asStateFlow()

    private val isSeeding = MutableStateFlow(false)
    private val seedProgress = MutableStateFlow<SeedProgress?>(null)
    private val lastSeedSummary = MutableStateFlow<SeedSummary?>(null)
    private val seedError = MutableStateFlow<String?>(null)

    private val noticeIdGen = AtomicLong(0L)
    private val tierSyncControlState = MutableStateFlow(TierSyncUiState())
    private val tier1AutoSortState = MutableStateFlow(Tier1AutoSortUiState())
    private val effectiveRotationState = MutableStateFlow(EffectiveRotationUiState())
    private val listenMoreState = MutableStateFlow(ListenMoreUiState())
    private val dragLeaderboardState = MutableStateFlow(DragLeaderboardUiState())
    private val binarySearchRankState = MutableStateFlow(BinarySearchRankUiState())
    private val _librarySyncState = MutableStateFlow(LibrarySyncUiState())
    val librarySyncState: StateFlow<LibrarySyncUiState> = _librarySyncState.asStateFlow()
    private val _liveVersionLookupState = MutableStateFlow<LiveVersionLookupUiState?>(null)
    val liveVersionLookupState: StateFlow<LiveVersionLookupUiState?> = _liveVersionLookupState.asStateFlow()
    private var liveVersionLookupJob: Job? = null
    private var liveVersionStageJob: Job? = null
    val snippetPlaybackState: StateFlow<SnippetPlaybackState> = container.snippetAudioPlayer.state

    init {
        val workManager = runCatching { WorkManager.getInstance(container.applicationContext) }.getOrNull()
        if (workManager != null) {
            viewModelScope.launch {
                var sawActiveWork = false
                workManager
                    .getWorkInfosForUniqueWorkFlow(LibrarySyncWorker.UNIQUE_WORK_NAME)
                    .collect { infos ->
                        val active = infos.firstOrNull {
                            it.state == WorkInfo.State.RUNNING || it.state == WorkInfo.State.ENQUEUED
                        }
                        if (active != null) {
                            sawActiveWork = true
                            val label = active.progress
                                .getString(LibrarySyncWorker.KEY_PROGRESS)
                                ?.takeIf { it.isNotBlank() }
                                ?: "Checking Tier playlists…"
                            _librarySyncState.value = _librarySyncState.value.copy(
                                isChecking = true,
                                progressLabel = label,
                            )
                        } else if (sawActiveWork) {
                            sawActiveWork = false
                            if (_librarySyncState.value.isChecking) {
                                _librarySyncState.value = _librarySyncState.value.copy(
                                    isChecking = false,
                                    progressLabel = null,
                                )
                            }
                        }
                    }
            }
        }

        viewModelScope.launch {
            container.librarySyncEventHolder.outcome.collect { outcome ->
                when (outcome) {
                    is LibrarySyncWorkerOutcome.DiffReady -> {
                        _librarySyncState.value = LibrarySyncUiState(
                            isChecking = false,
                            pendingDiff = outcome.diff,
                            selectedRemovalIds = outcome.diff.removedTracks.map { it.trackId }.toSet(),
                            selectedCandidateRemovalKeys = outcome.diff.removableCandidateEntities.map { it.entityKey }.toSet(),
                            applyModifiersToNew = true,
                        )
                        container.librarySyncEventHolder.consume(outcome.eventId)
                    }
                    is LibrarySyncWorkerOutcome.UpToDate -> {
                        _librarySyncState.value = LibrarySyncUiState()
                        emitTransientNotice(outcome.message)
                        container.librarySyncEventHolder.consume(outcome.eventId)
                    }
                    is LibrarySyncWorkerOutcome.Failed -> {
                        _librarySyncState.value = LibrarySyncUiState()
                        if (!container.spotifyApiStatusTracker.matchesActiveIssueMessage(outcome.message)) {
                            emitTransientNotice(outcome.message)
                        }
                        container.librarySyncEventHolder.consume(outcome.eventId)
                    }
                    null -> Unit
                }
            }
        }
    }

    private data class BaseData(
        val auth: SpotifyAuthState,
        val settings: AppSettings,
        val cache: CacheSummary,
        val tracks: List<TrackEloEntity>,
        val boostPlaysByTrack: Map<String, Int>,
        val weightedBoostPlaysByTrack: Map<String, Double>,
        val fatiguePlaysByTrack: Map<String, Int>,
    )

    private data class SeedingData(
        val tier: TierFilter,
        val sort: RankingsSortMode,
        val activeSubView: RankingsSubView,
        val query: String,
        val seeding: Boolean,
        val progress: SeedProgress?,
        val summary: SeedSummary?,
        val error: String?,
    )

    private val boostPlaysFlow = container.settingsStore.settingsFlow
        .map { it.phase3Config.recentBoostWindowDays to it.phase3Config.timeDecayRatio }
        .distinctUntilChanged()
        .flatMapLatest { (windowDays, decayRatio) ->
            val nowMs = System.currentTimeMillis()
            val sinceMs = EffectiveScoreEngine.windowStartMs(windowDays, nowMs)
            container.rankerDao.observeRecentPlayTimestampsSince(sinceMs).map { rows ->
                val calcNowMs = System.currentTimeMillis()
                val rawCounts = HashMap<String, Int>()
                val weightedTotals = HashMap<String, Double>()
                for (row in rows) {
                    val weight = EffectiveScoreEngine.computePlayTimeDecayWeight(
                        playedAtMs = row.playedAt,
                        windowDays = windowDays,
                        decayRatio = decayRatio,
                        nowMs = calcNowMs,
                    )
                    rawCounts[row.trackId] = (rawCounts[row.trackId] ?: 0) + 1
                    weightedTotals[row.trackId] = (weightedTotals[row.trackId] ?: 0.0) + weight
                }
                rawCounts to weightedTotals
            }
        }

    private val fatiguePlaysFlow = container.settingsStore.settingsFlow
        .map { it.phase3Config.earFatigueWindowDays }
        .distinctUntilChanged()
        .flatMapLatest { windowDays ->
            val sinceMs = EffectiveScoreEngine.windowStartMs(windowDays)
            container.rankerDao.observeRecentPlayCountsSince(sinceMs).map { rows ->
                rows.associate { it.trackId to it.recentPlays }
            }
        }

    private val telemetryPlaysFlow = combine(boostPlaysFlow, fatiguePlaysFlow) { boostPair, fatigue ->
        Triple(boostPair.first, boostPair.second, fatigue)
    }

    private val baseFlow = combine(
        container.authManager.authState,
        container.settingsStore.settingsFlow,
        container.cacheStore.summary,
        container.rankerDao.observeAllTracks().throttleLatest(400L),
        telemetryPlaysFlow,
    ) { auth, settings, cache, tracks, (boostPlays, weightedBoostPlays, fatiguePlays) ->
        BaseData(auth, settings, cache, tracks, boostPlays, weightedBoostPlays, fatiguePlays)
    }

    // Instant emission when clearing search (e.g., Locate in Full List), smooth 150ms debounce while typing
    private val debouncedQueryFlow = _searchQuery.debounce { query -> if (query.isEmpty()) 0L else 150L }

    private val filterFlow = combine(
        selectedTier,
        sortMode,
        subView,
        debouncedQueryFlow,
    ) { tier, sort, view, query ->
        Quad(tier, sort, view, query)
    }

    private val seedStatusFlow = combine(
        isSeeding,
        seedProgress,
        lastSeedSummary,
        seedError,
    ) { seeding, progress, summary, error ->
        Quad(seeding, progress, summary, error)
    }

    private val seedingFlow = combine(filterFlow, seedStatusFlow) { f, s ->
        SeedingData(
            tier = f.first,
            sort = f.second,
            activeSubView = f.third,
            query = f.fourth,
            seeding = s.first,
            progress = s.second,
            summary = s.third,
            error = s.fourth,
        )
    }

    private val tierSyncControlWithStagedFlow = combine(
        tierSyncControlState,
        container.stagedAuditCommitStore.actions,
    ) { syncCtrl, stagedActions ->
        val stagedIds = stagedActions
            .flatMap { it.tierUpdates }
            .map { it.trackId }
            .toSet()
        syncCtrl.copy(stagedTrackIds = stagedIds)
    }

    private val subViewStatesFlow = combine(
        tierSyncControlWithStagedFlow,
        tier1AutoSortState,
        effectiveRotationState,
        listenMoreState,
        suggestionsSection,
    ) { syncCtrl, t1State, effRotState, lmState, activeSection ->
        SubViewBundle(syncCtrl, t1State, effRotState, lmState, activeSection)
    }

    val uiState: StateFlow<RankingsUiState> = combine(
        baseFlow,
        seedingFlow,
        subViewStatesFlow,
        dragLeaderboardState,
        binarySearchRankState,
    ) { base, seed, subStates, dragUi, binaryUi ->
        val (syncCtrl, t1State, effRotState, lmState, activeSection) = subStates
        val tuning = base.settings.phase3Config
        val isSinglePlaylist = base.settings.isSinglePlaylistMode
        val parsedQuery = TrackSearchQuery.parse(seed.query)
        val hasQuery = !parsedQuery.isEmpty
        val activeTierCount = base.settings.tierCount.coerceIn(1, 4)
        val effectiveTierFilter = if (isSinglePlaylist || (seed.tier.tierNumber ?: 0) > activeTierCount) {
            TierFilter.ALL
        } else {
            seed.tier
        }
        val tierNum = effectiveTierFilter.tierNumber

        var t1 = 0
        var t2 = 0
        var t3 = 0
        var t4 = 0

        latestAllTracksPureElo = base.tracks

        // Overlay staged Edit Order changes so the user sees exact live preview ranks while editing
        val effectiveTracks = if (dragUi.isEditMode && dragUi.stagedSession != null) {
            EditModeReorderSession.applyOverlay(base.tracks, dragUi.stagedSession.overlaidById)
        } else {
            base.tracks
        }

        // Compute dynamic effective breakdown for every track (pure Elo untouched!)
        val scored = ArrayList<Pair<TrackEloEntity, EffectiveScoreBreakdown>>(effectiveTracks.size)
        for (entity in effectiveTracks) {
            when (entity.currentTier) {
                1 -> t1++
                2 -> t2++
                3 -> t3++
                4 -> t4++
            }
            val boostPlays = base.boostPlaysByTrack[entity.trackId] ?: 0
            val weightedBoostPlays = base.weightedBoostPlaysByTrack[entity.trackId] ?: 0.0
            val fatiguePlays = base.fatiguePlaysByTrack[entity.trackId] ?: 0
            val breakdown = EffectiveScoreEngine.compute(
                track = entity,
                recentPlays = boostPlays,
                tuning = tuning,
                fatiguePlays = fatiguePlays,
                weightedRecentPlays = weightedBoostPlays,
            )
            scored.add(entity to breakdown)
        }

        // Order according to active sort mode (Pure Elo is already SQL-sorted)
        val ordered = if (seed.sort == RankingsSortMode.EFFECTIVE_SCORE) {
            scored.sortedWith(
                compareByDescending<Pair<TrackEloEntity, EffectiveScoreBreakdown>> { it.second.effectiveScore }
                    .thenByDescending { it.first.elo }
                    .thenBy { it.first.title.lowercase(Locale.US) },
            )
        } else {
            scored
        }

        val filtered = ArrayList<RankedTrackRow>(
            if (tierNum == null && !hasQuery) ordered.size else (ordered.size / 3).coerceAtLeast(32),
        )
        for (idx in ordered.indices) {
            val (entity, breakdown) = ordered[idx]
            if (tierNum != null && entity.currentTier != tierNum) continue
            if (hasQuery && !parsedQuery.matches(entity)) continue
            filtered.add(
                RankedTrackRow(
                    globalRank = idx + 1,
                    entity = entity,
                    scoreBreakdown = breakdown,
                ),
            )
        }

        val suggestions = if (isSinglePlaylist) {
            emptyList()
        } else {
            val hasTier4 = activeTierCount >= 4 && (
                base.settings.mockDevModeEnabled ||
                    base.settings.playlistConfig.sanitized().tier4Id.isNotBlank() ||
                    t4 > 0
                )
            TierSyncEngine.evaluateSuggestions(
                tracks = base.tracks,
                tuning = tuning,
                hasTier4Playlist = hasTier4,
                maxTier = activeTierCount,
            )
        }

        val tierCounts = mapOf(1 to t1, 2 to t2, 3 to t3, 4 to t4)

        val effectiveSection = if (isSinglePlaylist) SuggestionsSection.DISCOVERY else activeSection

        RankingsUiState(
            authState = base.auth,
            settings = base.settings,
            cacheSummary = base.cache,
            allTrackCount = base.tracks.size,
            tierCounts = tierCounts,
            displayedTracks = filtered,
            selectedTier = effectiveTierFilter,
            sortMode = seed.sort,
            subView = seed.activeSubView,
            suggestionsSection = effectiveSection,
            searchQuery = seed.query,
            isSeeding = seed.seeding,
            seedProgress = seed.progress,
            lastSeedSummary = seed.summary,
            seedError = seed.error,
            tierSync = syncCtrl.copy(suggestions = suggestions),
            tier1AutoSort = t1State,
            effectiveRotation = effRotState,
            listenMore = lmState,
            dragState = dragUi,
            binarySearchState = binaryUi,
        )
    }.flowOn(Dispatchers.Default)
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000),
            initialValue = RankingsUiState(),
        )

    private fun emitTransientNotice(message: String, showUndoAction: Boolean = false) {
        dragLeaderboardState.value = dragLeaderboardState.value.copy(
            transientNotice = RankingsTransientNotice(
                id = noticeIdGen.incrementAndGet(),
                message = message,
                showUndoAction = showUndoAction,
            ),
        )
    }

    fun selectTier(filter: TierFilter) {
        selectedTier.value = filter
    }

    fun selectSortMode(mode: RankingsSortMode) {
        val currentDrag = dragLeaderboardState.value
        if (mode == RankingsSortMode.EFFECTIVE_SCORE && currentDrag.isEditMode) {
            if (currentDrag.hasPendingEdits) {
                dragLeaderboardState.value = currentDrag.copy(
                    showSaveConfirmDialog = true,
                    pendingExitAction = EditExitAction.EFFECTIVE_SCORE,
                    pendingCategoryTarget = null,
                )
                return
            }
            dragLeaderboardState.value = currentDrag.copy(isEditMode = false, stagedSession = null)
            emitTransientNotice("Switched to View Only — Hot Factor is computed from Pure Elo + recent plays.")
        }
        sortMode.value = mode
    }

    fun updateSearchQuery(query: String) {
        _searchQuery.value = query
    }

    fun setEditModeEnabled(enabled: Boolean) {
        if (enabled && uiState.value.settings.freezeLocalDb) {
            emitTransientNotice("Local Room DB is frozen in Settings — unlock it to edit rankings.")
            return
        }
        if (enabled && sortMode.value == RankingsSortMode.EFFECTIVE_SCORE) {
            sortMode.value = RankingsSortMode.PURE_ELO
            dragLeaderboardState.value = dragLeaderboardState.value.copy(isEditMode = true)
            emitTransientNotice("Switched to Pure Elo so you can drag-rank tracks.")
            return
        }
        if (!enabled) {
            val current = dragLeaderboardState.value
            if (current.hasPendingEdits) {
                dragLeaderboardState.value = current.copy(
                    showSaveConfirmDialog = true,
                    pendingExitAction = EditExitAction.VIEW_ONLY,
                    pendingCategoryTarget = null,
                )
                return
            }
            dragLeaderboardState.value = current.copy(
                isEditMode = false,
                stagedSession = null,
                recentDeltaByTrackId = emptyMap(),
                showSaveConfirmDialog = false,
                pendingExitAction = EditExitAction.NONE,
                pendingCategoryTarget = null,
            )
            return
        }
        dragLeaderboardState.value = dragLeaderboardState.value.copy(isEditMode = true)
    }

    fun requestOpenSaveConfirm(pendingCategoryName: String? = null) {
        val current = dragLeaderboardState.value
        if (!current.hasPendingEdits) {
            dragLeaderboardState.value = current.copy(
                isEditMode = false,
                stagedSession = null,
                recentDeltaByTrackId = emptyMap(),
                completedCategoryTarget = pendingCategoryName,
            )
            return
        }
        dragLeaderboardState.value = current.copy(
            showSaveConfirmDialog = true,
            pendingExitAction = if (pendingCategoryName != null) {
                EditExitAction.SWITCH_TO_CATEGORY
            } else {
                EditExitAction.VIEW_ONLY
            },
            pendingCategoryTarget = pendingCategoryName,
        )
    }

    fun dismissSaveConfirmAndKeepEditing() {
        dragLeaderboardState.value = dragLeaderboardState.value.copy(
            showSaveConfirmDialog = false,
            pendingExitAction = EditExitAction.NONE,
            pendingCategoryTarget = null,
        )
    }

    fun consumeCompletedCategoryTarget() {
        if (dragLeaderboardState.value.completedCategoryTarget != null) {
            dragLeaderboardState.value = dragLeaderboardState.value.copy(completedCategoryTarget = null)
        }
    }

    fun locateTrackInFullList(trackId: String) {
        _searchQuery.value = ""
        selectedTier.value = TierFilter.ALL
        dragLeaderboardState.value = dragLeaderboardState.value.copy(
            pendingScrollToTrackId = trackId,
            highlightedTrackId = trackId,
        )
    }

    fun consumePendingScroll() {
        if (dragLeaderboardState.value.pendingScrollToTrackId != null) {
            dragLeaderboardState.value = dragLeaderboardState.value.copy(pendingScrollToTrackId = null)
        }
    }

    fun clearRowHighlight(trackId: String) {
        val current = dragLeaderboardState.value
        val nextHighlight = if (current.highlightedTrackId == trackId) null else current.highlightedTrackId
        val nextDeltas = current.recentDeltaByTrackId - trackId
        if (nextHighlight != current.highlightedTrackId || nextDeltas.size != current.recentDeltaByTrackId.size) {
            dragLeaderboardState.value = current.copy(
                highlightedTrackId = nextHighlight,
                recentDeltaByTrackId = nextDeltas,
            )
        }
    }

    fun dismissTransientNotice() {
        dragLeaderboardState.value = dragLeaderboardState.value.copy(transientNotice = null)
    }

    fun stageDragReorder(
        visibleSnapshot: List<RankedTrackRow>,
        fromIndex: Int,
        toIndex: Int,
    ) {
        if (dragLeaderboardState.value.isCommitting) return
        if (uiState.value.settings.freezeLocalDb) {
            emitTransientNotice("Local Room DB is frozen — unlock it in Settings to edit rankings.")
            return
        }
        if (fromIndex == toIndex) return
        if (sortMode.value != RankingsSortMode.PURE_ELO) {
            sortMode.value = RankingsSortMode.PURE_ELO
            emitTransientNotice("Locked to Pure Elo for Edit Order — please drag again.")
            return
        }

        val current = dragLeaderboardState.value
        val visibleEntities = visibleSnapshot.map { it.entity }
        val allTracksSource = current.stagedSession?.let {
            EditModeReorderSession.applyOverlay(it.baselineTracks, it.overlaidById)
        } ?: latestAllTracksPureElo.ifEmpty { uiState.value.displayedTracks.map { it.entity } }

        val updatedSession = EditModeReorderSession.applyDrag(
            existingSession = current.stagedSession,
            allDbTracksPureElo = allTracksSource,
            visibleTracks = visibleEntities,
            fromIndex = fromIndex,
            toIndex = toIndex,
        ) ?: return

        val summaries = EditModeReorderSession.buildMoveSummaries(updatedSession)
        val previewDeltas = summaries.associate { it.trackId to it.eloDelta }
        val movedId = visibleEntities.getOrNull(fromIndex)?.trackId

        dragLeaderboardState.value = current.copy(
            stagedSession = updatedSession,
            highlightedTrackId = movedId,
            recentDeltaByTrackId = previewDeltas,
        )
    }

    /**
     * Stages drag-and-drop moves cleanly in memory when in Edit Order mode so users can review
     * and confirm Save / Back to Editing / Discard before writing to Room.
     */
    fun commitDragReorder(
        visibleSnapshot: List<RankedTrackRow>,
        fromIndex: Int,
        toIndex: Int,
    ) {
        stageDragReorder(visibleSnapshot, fromIndex, toIndex)
    }

    fun confirmSaveStagedEdits() {
        val current = dragLeaderboardState.value
        if (current.isCommitting) return
        val session = current.stagedSession
        val payload = EditModeReorderSession.buildCommitPayload(session)
        val exitAction = current.pendingExitAction
        val categoryTarget = current.pendingCategoryTarget

        if (payload == null) {
            dragLeaderboardState.value = current.copy(
                stagedSession = null,
                showSaveConfirmDialog = false,
                isEditMode = false,
                recentDeltaByTrackId = emptyMap(),
                pendingExitAction = EditExitAction.NONE,
                pendingCategoryTarget = null,
                completedCategoryTarget = if (exitAction == EditExitAction.SWITCH_TO_CATEGORY) categoryTarget else null,
            )
            if (exitAction == EditExitAction.EFFECTIVE_SCORE) {
                sortMode.value = RankingsSortMode.EFFECTIVE_SCORE
            }
            return
        }

        viewModelScope.launch {
            dragLeaderboardState.value = current.copy(isCommitting = true)
            try {
                val insertedLogIds = withContext(Dispatchers.IO) {
                    val ids = container.rankerDao.applyDragReorder(
                        updatedTracks = payload.updatedTracks,
                        logs = payload.logs,
                    )
                    container.calibrationRecorder.recordSongBatch(
                        previousTracksById = payload.previousTracks.associateBy { it.trackId },
                        logs = payload.logs,
                        insertedLogIds = ids,
                        interactionMode = com.example.data.db.CalibrationMatchupSnapshotEntity.MODE_DRAG_REORDER,
                    )
                    ids
                }
                val undoSnapshot = DragUndoSnapshot(
                    movedTrackId = payload.primaryMovedTrackId,
                    movedTrackTitle = if (payload.summaries.size == 1) {
                        payload.primaryMovedTitle
                    } else {
                        "${payload.summaries.size} edited songs"
                    },
                    previousTracks = payload.previousTracks,
                    insertedLogIds = insertedLogIds,
                    movedDeltaElo = payload.primaryMovedDeltaElo,
                )
                val summaryMsg = if (payload.summaries.size == 1) {
                    val m = payload.summaries.first()
                    val deltaRounded = m.eloDelta.roundToInt()
                    val signedText = if (deltaRounded >= 0) "+$deltaRounded" else "$deltaRounded"
                    "Saved \"${m.title}\" (#${m.beforeRank} → #${m.afterRank}, $signedText Elo)"
                } else {
                    "Saved ${payload.summaries.size} dragged song moves."
                }
                if (exitAction == EditExitAction.EFFECTIVE_SCORE) {
                    sortMode.value = RankingsSortMode.EFFECTIVE_SCORE
                }
                dragLeaderboardState.value = dragLeaderboardState.value.copy(
                    isCommitting = false,
                    isEditMode = false,
                    stagedSession = null,
                    showSaveConfirmDialog = false,
                    pendingExitAction = EditExitAction.NONE,
                    pendingCategoryTarget = null,
                    completedCategoryTarget = if (exitAction == EditExitAction.SWITCH_TO_CATEGORY) categoryTarget else null,
                    lastUndoSnapshot = undoSnapshot,
                    highlightedTrackId = payload.primaryMovedTrackId,
                    recentDeltaByTrackId = payload.summaries.associate { it.trackId to it.eloDelta },
                    transientNotice = RankingsTransientNotice(
                        id = noticeIdGen.incrementAndGet(),
                        message = summaryMsg,
                        showUndoAction = true,
                    ),
                )
            } catch (err: Exception) {
                dragLeaderboardState.value = dragLeaderboardState.value.copy(isCommitting = false)
                emitTransientNotice(err.message ?: "Failed to save ranking changes.")
            }
        }
    }

    fun discardStagedEditsAndExit() {
        val current = dragLeaderboardState.value
        if (current.isCommitting) return
        val exitAction = current.pendingExitAction
        val categoryTarget = current.pendingCategoryTarget
        if (exitAction == EditExitAction.EFFECTIVE_SCORE) {
            sortMode.value = RankingsSortMode.EFFECTIVE_SCORE
        }
        dragLeaderboardState.value = current.copy(
            isEditMode = false,
            stagedSession = null,
            showSaveConfirmDialog = false,
            recentDeltaByTrackId = emptyMap(),
            highlightedTrackId = null,
            pendingExitAction = EditExitAction.NONE,
            pendingCategoryTarget = null,
            completedCategoryTarget = if (exitAction == EditExitAction.SWITCH_TO_CATEGORY) categoryTarget else null,
            transientNotice = RankingsTransientNotice(
                id = noticeIdGen.incrementAndGet(),
                message = "Discarded unsaved ranking edits.",
                showUndoAction = false,
            ),
        )
    }

    fun undoLastDragReorder() {
        val current = dragLeaderboardState.value
        if (current.isCommitting) return
        // While editing with staged moves, Undo pops the latest drag in memory (0 DB writes)
        if (current.isEditMode && current.stagedSession != null) {
            val popped = EditModeReorderSession.undoLastDrag(current.stagedSession)
            val nextDeltas = EditModeReorderSession.buildMoveSummaries(popped)
                .associate { it.trackId to it.eloDelta }
            dragLeaderboardState.value = current.copy(
                stagedSession = popped,
                recentDeltaByTrackId = nextDeltas,
                highlightedTrackId = null,
                transientNotice = RankingsTransientNotice(
                    id = noticeIdGen.incrementAndGet(),
                    message = "Undid last staged drag.",
                    showUndoAction = false,
                ),
            )
            return
        }

        val snapshot = current.lastUndoSnapshot ?: return
        viewModelScope.launch {
            dragLeaderboardState.value = dragLeaderboardState.value.copy(isCommitting = true)
            try {
                withContext(Dispatchers.IO) {
                    container.rankerDao.undoDragReorder(
                        previousTracks = snapshot.previousTracks,
                        insertedLogIds = snapshot.insertedLogIds,
                    )
                    container.calibrationRecorder.deleteByLinkedLogIds(
                        domain = com.example.data.db.CalibrationMatchupSnapshotEntity.DOMAIN_SONG,
                        logIds = snapshot.insertedLogIds,
                    )
                }
                dragLeaderboardState.value = dragLeaderboardState.value.copy(
                    isCommitting = false,
                    lastUndoSnapshot = null,
                    highlightedTrackId = snapshot.movedTrackId,
                    recentDeltaByTrackId = emptyMap(),
                    transientNotice = RankingsTransientNotice(
                        id = noticeIdGen.incrementAndGet(),
                        message = "Undid move for \"${snapshot.movedTrackTitle}\".",
                        showUndoAction = false,
                    ),
                )
            } catch (err: Exception) {
                dragLeaderboardState.value = dragLeaderboardState.value.copy(isCommitting = false)
                emitTransientNotice(err.message ?: "Failed to undo rank change.")
            }
        }
    }

    fun dismissSeedSummary() {
        lastSeedSummary.value = null
    }

    fun dismissSeedError() {
        seedError.value = null
    }

    // ---- Suggestions & Auto-Sort Navigation ----

    fun selectSuggestionsSection(section: SuggestionsSection) {
        if (section == SuggestionsSection.TIER_MOVES) {
            tierSyncControlState.value = tierSyncControlState.value.copy(
                errorMessage = null,
            )
        }
        suggestionsSection.value = section
    }

    fun openTier1AutoSort() {
        subView.value = RankingsSubView.TIER1_AUTO_SORT
        val isSingle = uiState.value.settings.isSinglePlaylistMode
        val preferEffective = if (isSingle) sortMode.value == RankingsSortMode.EFFECTIVE_SCORE else false
        refreshTier1Plan(useEffectiveScore = preferEffective)
    }

    fun openEffectiveRotation() {
        subView.value = RankingsSubView.EFFECTIVE_ROTATION
        refreshEffectiveRotationPlan()
    }

    fun closeSubView() {
        subView.value = RankingsSubView.LEADERBOARD
    }

    // ---- "Rank This Song" Windowed Binary Search Insertion ----

    fun toggleTrackSnippet(track: TrackEloEntity) {
        container.snippetAudioPlayer.toggleTrack(track)
    }

    fun stopTrackSnippet() {
        container.snippetAudioPlayer.stop()
    }

    fun startBinarySearchRank(trackId: String) {
        if (uiState.value.settings.freezeLocalDb) {
            emitTransientNotice("Local Room DB is frozen in Settings — unlock it to rank songs.")
            return
        }
        viewModelScope.launch {
            val loaded = withContext(Dispatchers.IO) {
                container.rankerDao.getAllTracksOnce()
            }
            val target = loaded.firstOrNull { it.trackId == trackId }
            if (target == null || loaded.size < 2) {
                emitTransientNotice("Need at least 2 seeded songs in the leaderboard to rank.")
                return@launch
            }
            val session = BinarySearchRankEngine.startSession(target, loaded)
            if (session == null) {
                emitTransientNotice("Need at least 2 seeded songs in the leaderboard to rank.")
                return@launch
            }
            binarySearchRankState.value = BinarySearchRankUiState(session = session)
            preloadBinarySearchTrackArtwork(session)
            subView.value = RankingsSubView.BINARY_SEARCH_RANK
        }
    }

    fun voteBinarySearch(vote: BinarySearchVote) {
        val current = binarySearchRankState.value
        val activeSession = current.session ?: return
        if (current.isPersisting || current.completionResult != null) return
        container.snippetAudioPlayer.stop()

        val nextSession = BinarySearchRankEngine.applyVote(activeSession, vote)
        val nextHistory = current.historyStack + activeSession

        if (!nextSession.isComplete) {
            binarySearchRankState.value = current.copy(
                session = nextSession,
                historyStack = nextHistory,
                errorMessage = null,
            )
            preloadBinarySearchTrackArtwork(nextSession)
            return
        }

        // Converged! Compute final neighbor-midpoint placement & persist atomically to Room
        viewModelScope.launch {
            binarySearchRankState.value = current.copy(
                session = nextSession,
                historyStack = nextHistory,
                isPersisting = true,
                errorMessage = null,
            )
            try {
                val result = BinarySearchRankEngine.finalizePlacement(nextSession)
                val insertedLogIds = withContext(Dispatchers.IO) {
                    val ids = container.rankerDao.applyDragReorder(
                        updatedTracks = result.updatedTracks,
                        logs = result.logs,
                    )
                    val anchorLogId = ids.firstOrNull()
                    val nowMs = System.currentTimeMillis()
                    for (step in nextSession.steps) {
                        val stepOutcome = if (step.vote == BinarySearchVote.PREFER_TARGET) {
                            com.example.domain.ComparisonOutcome.WINNER_A
                        } else {
                            com.example.domain.ComparisonOutcome.WINNER_B
                        }
                        container.calibrationRecorder.recordSongMatchup(
                            trackA = nextSession.target,
                            trackB = step.opponent,
                            outcome = stepOutcome,
                            interactionMode = com.example.data.db.CalibrationMatchupSnapshotEntity.MODE_BINARY_SEARCH,
                            kFactor = 0.0,
                            eloDeltaA = result.deltaElo,
                            eloDeltaB = 0.0,
                            linkedLogId = anchorLogId,
                            nowMs = nowMs,
                        )
                    }
                    ids
                }
                val undoSnapshot = DragUndoSnapshot(
                    movedTrackId = result.targetAfter.trackId,
                    movedTrackTitle = result.targetAfter.title,
                    previousTracks = result.previousTracks,
                    insertedLogIds = insertedLogIds,
                    movedDeltaElo = result.deltaElo,
                )
                dragLeaderboardState.value = dragLeaderboardState.value.copy(
                    lastUndoSnapshot = undoSnapshot,
                )
                binarySearchRankState.value = binarySearchRankState.value.copy(
                    isPersisting = false,
                    completionResult = result,
                    lastCompletedUndoSnapshot = undoSnapshot,
                )
            } catch (err: Exception) {
                binarySearchRankState.value = current.copy(
                    isPersisting = false,
                    errorMessage = err.message ?: "Failed to save song placement.",
                )
            }
        }
    }

    fun skipBinarySearchChallenger() {
        val current = binarySearchRankState.value
        val activeSession = current.session ?: return
        if (current.isPersisting || current.completionResult != null) return
        if (!activeSession.canSkipChallenger) return
        container.snippetAudioPlayer.stop()

        val nextSession = BinarySearchRankEngine.skipCurrentChallenger(activeSession)
        binarySearchRankState.value = current.copy(
            session = nextSession,
            historyStack = current.historyStack + activeSession,
            errorMessage = null,
        )
        preloadBinarySearchTrackArtwork(nextSession)
    }

    private fun preloadBinarySearchTrackArtwork(session: BinarySearchSessionState) {
        val urls = mutableListOf<String?>()
        val previewTracks = mutableListOf<TrackEloEntity>()
        urls.add(session.target.albumArtUrl)
        previewTracks.add(session.target)
        session.currentChallenger?.let {
            urls.add(it.albumArtUrl)
            previewTracks.add(it)
        }
        if (!session.isComplete) {
            val branches = listOf(
                BinarySearchRankEngine.applyVote(session, BinarySearchVote.PREFER_TARGET),
                BinarySearchRankEngine.applyVote(session, BinarySearchVote.PREFER_CHALLENGER),
            )
            for (b1 in branches) {
                b1.currentChallenger?.let {
                    urls.add(it.albumArtUrl)
                    previewTracks.add(it)
                }
                if (!b1.isComplete) {
                    BinarySearchRankEngine.applyVote(b1, BinarySearchVote.PREFER_TARGET)
                        .currentChallenger?.let { urls.add(it.albumArtUrl) }
                    BinarySearchRankEngine.applyVote(b1, BinarySearchVote.PREFER_CHALLENGER)
                        .currentChallenger?.let { urls.add(it.albumArtUrl) }
                }
            }
            if (session.canSkipChallenger) {
                BinarySearchRankEngine.skipCurrentChallenger(session)
                    .currentChallenger?.let {
                        urls.add(it.albumArtUrl)
                        previewTracks.add(it)
                    }
            }
        }
        container.artworkPreloader.preloadUrls(urls)
        container.snippetAudioPlayer.preloadTracks(previewTracks)
    }

    fun undoBinarySearchStep() {
        val current = binarySearchRankState.value
        if (!current.canUndoStep) return
        container.snippetAudioPlayer.stop()
        val prev = current.historyStack.last()
        binarySearchRankState.value = current.copy(
            session = prev,
            historyStack = current.historyStack.dropLast(1),
            errorMessage = null,
        )
        preloadBinarySearchTrackArtwork(prev)
    }

    fun undoCompletedBinarySearch() {
        val current = binarySearchRankState.value
        val snap = current.lastCompletedUndoSnapshot ?: return
        if (current.isPersisting) return
        viewModelScope.launch {
            binarySearchRankState.value = current.copy(isPersisting = true)
            try {
                withContext(Dispatchers.IO) {
                    container.rankerDao.undoDragReorder(
                        previousTracks = snap.previousTracks,
                        insertedLogIds = snap.insertedLogIds,
                    )
                    container.calibrationRecorder.deleteByLinkedLogIds(
                        domain = com.example.data.db.CalibrationMatchupSnapshotEntity.DOMAIN_SONG,
                        logIds = snap.insertedLogIds,
                    )
                }
                binarySearchRankState.value = BinarySearchRankUiState()
                subView.value = RankingsSubView.LEADERBOARD
                dragLeaderboardState.value = dragLeaderboardState.value.copy(
                    lastUndoSnapshot = null,
                    highlightedTrackId = snap.movedTrackId,
                    recentDeltaByTrackId = emptyMap(),
                    transientNotice = RankingsTransientNotice(
                        id = noticeIdGen.incrementAndGet(),
                        message = "Undid placement for \"${snap.movedTrackTitle}\".",
                        showUndoAction = false,
                    ),
                )
            } catch (err: Exception) {
                binarySearchRankState.value = current.copy(
                    isPersisting = false,
                    errorMessage = err.message ?: "Failed to undo placement.",
                )
            }
        }
    }

    fun finishBinarySearchAndLocate() {
        container.snippetAudioPlayer.stop()
        val result = binarySearchRankState.value.completionResult
        binarySearchRankState.value = BinarySearchRankUiState()
        subView.value = RankingsSubView.LEADERBOARD
        if (result != null) {
            _searchQuery.value = ""
            selectedTier.value = TierFilter.ALL
            sortMode.value = RankingsSortMode.PURE_ELO
            val deltaRounded = result.deltaElo.roundToInt()
            val signed = if (deltaRounded >= 0) "+$deltaRounded" else "$deltaRounded"
            dragLeaderboardState.value = dragLeaderboardState.value.copy(
                pendingScrollToTrackId = result.targetAfter.trackId,
                highlightedTrackId = result.targetAfter.trackId,
                recentDeltaByTrackId = mapOf(result.targetAfter.trackId to result.deltaElo),
                transientNotice = RankingsTransientNotice(
                    id = noticeIdGen.incrementAndGet(),
                    message = "Ranked \"${result.targetAfter.title}\" at #${result.newRank} ($signed Elo)",
                    showUndoAction = true,
                ),
            )
        }
    }

    fun cancelBinarySearch() {
        container.snippetAudioPlayer.stop()
        binarySearchRankState.value = BinarySearchRankUiState()
        subView.value = RankingsSubView.LEADERBOARD
    }

    // ---- Tier Move Suggestions Controls ----

    fun setTierMoveFilter(filter: TierMoveFilter) {
        tierSyncControlState.value = tierSyncControlState.value.copy(directionFilter = filter)
    }

    fun dismissTierMove(trackId: String) {
        container.leaderboardRefreshTracker.recordExternalAction()
        val curr = tierSyncControlState.value
        tierSyncControlState.value = curr.copy(
            dismissedTrackIds = curr.dismissedTrackIds + trackId,
        )
    }

    fun restoreDismissedTierMoves() {
        container.leaderboardRefreshTracker.recordExternalAction()
        tierSyncControlState.value = tierSyncControlState.value.copy(
            dismissedTrackIds = emptySet(),
        )
    }

    fun toggleTierSyncSelection(trackId: String) {
        val curr = tierSyncControlState.value
        val nextDeselected = curr.deselectedTrackIds.toMutableSet()
        if (trackId in nextDeselected) nextDeselected.remove(trackId) else nextDeselected.add(trackId)
        tierSyncControlState.value = curr.copy(deselectedTrackIds = nextDeselected)
    }

    fun selectAllTierSync() {
        val visibleIds = uiState.value.tierSync.filteredSuggestions.map { it.track.trackId }.toSet()
        tierSyncControlState.value = tierSyncControlState.value.copy(
            deselectedTrackIds = tierSyncControlState.value.deselectedTrackIds - visibleIds,
        )
    }

    fun clearAllTierSync() {
        val visibleIds = uiState.value.tierSync.filteredSuggestions.map { it.track.trackId }.toSet()
        tierSyncControlState.value = tierSyncControlState.value.copy(
            deselectedTrackIds = tierSyncControlState.value.deselectedTrackIds + visibleIds,
        )
    }

    fun applySelectedTierMoves() {
        val current = uiState.value.tierSync
        if (current.isApplying) return
        val selected = current.selectedSuggestions
        if (selected.isEmpty()) return
        container.leaderboardRefreshTracker.recordExternalAction()

        viewModelScope.launch {
            tierSyncControlState.value = tierSyncControlState.value.copy(
                isApplying = true,
                progress = null,
                lastResult = null,
                errorMessage = null,
            )
            try {
                val settings = container.settingsStore.current()
                val result = if (settings.stageEditsEnabled && !settings.mockDevModeEnabled) {
                    container.tierSyncEngine.stageSelectedMoves(
                        suggestions = selected,
                        playlistConfig = settings.playlistConfig,
                        stagedStore = container.stagedAuditCommitStore,
                    )
                } else {
                    val token = if (!settings.mockDevModeEnabled && container.authManager.authState.value.isConnected) {
                        container.authManager.getValidAccessToken(settings.clientId)
                    } else {
                        null
                    }
                    container.tierSyncEngine.applySelectedMoves(
                        suggestions = selected,
                        accessToken = token,
                        playlistConfig = settings.playlistConfig,
                        mockDevModeEnabled = settings.mockDevModeEnabled,
                        onProgress = { progress ->
                            tierSyncControlState.value = tierSyncControlState.value.copy(progress = progress)
                        },
                    )
                }
                tierSyncControlState.value = tierSyncControlState.value.copy(
                    isApplying = false,
                    progress = null,
                    lastResult = result,
                    deselectedTrackIds = emptySet(),
                )
            } catch (err: Exception) {
                tierSyncControlState.value = tierSyncControlState.value.copy(
                    isApplying = false,
                    progress = null,
                    errorMessage = if (isSurfacedGlobally(err)) null else (err.message ?: "Batch tier sync failed."),
                )
            }
        }
    }

    /**
     * Offline Mock Dev Mode helper: Adjusts 4 flagship mock tracks past tier hysteresis boundaries
     * (with matchCount >= 6 and low RD) so users can test One-Click Tier Sync & LIS Tier 1 Auto-Sort
     * immediately without doing 30+ manual votes first.
     */
    fun simulateMockBoundaryMovers() {
        container.leaderboardRefreshTracker.recordExternalAction()
        viewModelScope.launch {
            val settings = container.settingsStore.current()
            if (!settings.mockDevModeEnabled || settings.freezeLocalDb) return@launch
            val tuning = settings.phase3Config
            val buffer = tuning.hysteresisBufferElo
            val now = System.currentTimeMillis()

            withContext(Dispatchers.IO) {
                val adjustments = listOf(
                    // Tier 2 -> Tier 1 promotion (+65 past T1 cutoff)
                    Triple("m_t2_01", tuning.tier1Boundary + buffer + 35.0, 6),
                    // Tier 1 -> Tier 2 demotion (-55 past T1 cutoff)
                    Triple("m_t1_10", tuning.tier1Boundary - buffer - 25.0, 7),
                    // Tier 3 -> Tier 2 promotion (+55 past T2 cutoff)
                    Triple("m_t3_04", tuning.tier2Boundary + buffer + 25.0, 6),
                    // Tier 3 -> Tier 4 demotion (-50 past T3 cutoff)
                    Triple("m_t3_08", tuning.tier3Boundary - buffer - 20.0, 6),
                    // Also bump Tier 1 #5 (Emerald Pulse) above #1 (2000) so LIS Auto-Sort has clear moves!
                    Triple("m_t1_05", 2035.0, 18),
                    Triple("m_t1_08", 1990.0, 17),
                )
                for ((trackId, targetElo, matches) in adjustments) {
                    val existing = container.rankerDao.getTrackById(trackId) ?: continue
                    container.rankerDao.upsertTrack(
                        existing.copy(
                            elo = targetElo,
                            matchCount = maxOf(existing.matchCount, matches),
                            ratingDeviation = 104.0,
                            updatedAt = now,
                        ),
                    )
                }
            }
            tierSyncControlState.value = tierSyncControlState.value.copy(
                deselectedTrackIds = emptySet(),
                dismissedTrackIds = emptySet(),
                directionFilter = TierMoveFilter.ALL,
                lastResult = null,
                errorMessage = null,
            )
        }
    }

    // ---- Phase 3 LIS Tier 1 Auto-Sort Controls ----

    fun refreshTier1Plan(useEffectiveScore: Boolean = tier1AutoSortState.value.useEffectiveScore) {
        if (tier1AutoSortState.value.isExecuting) return
        viewModelScope.launch {
            tier1AutoSortState.value = tier1AutoSortState.value.copy(
                isPlanning = true,
                errorMessage = null,
                lastResult = null,
            )
            try {
                val settings = container.settingsStore.current()
                val effectiveBasis = if (settings.isSinglePlaylistMode) useEffectiveScore else false
                tier1AutoSortState.value = tier1AutoSortState.value.copy(
                    useEffectiveScore = effectiveBasis,
                )
                val token = if (!settings.mockDevModeEnabled && container.authManager.authState.value.isConnected) {
                    container.authManager.getValidAccessToken(settings.clientId)
                } else {
                    null
                }
                val overrideId = if (settings.isSinglePlaylistMode) settings.effectiveSinglePlaylistId else null
                val plan = withContext(Dispatchers.Default) {
                    container.tier1ReorderEngine.buildTier1Plan(
                        accessToken = token,
                        playlistConfig = settings.playlistConfig,
                        tuning = settings.phase3Config,
                        useEffectiveScore = effectiveBasis,
                        mockDevModeEnabled = settings.mockDevModeEnabled,
                        overridePlaylistId = overrideId,
                    )
                }
                tier1AutoSortState.value = tier1AutoSortState.value.copy(
                    isPlanning = false,
                    plan = plan,
                )
            } catch (err: Exception) {
                tier1AutoSortState.value = tier1AutoSortState.value.copy(
                    isPlanning = false,
                    plan = null,
                    errorMessage = if (isSurfacedGlobally(err)) null else (err.message ?: "Failed to compute playlist sort plan."),
                )
            }
        }
    }

    fun executeTier1AutoSort() {
        val current = tier1AutoSortState.value
        val plan = current.plan ?: return
        if (current.isExecuting || current.isPlanning) return

        viewModelScope.launch {
            tier1AutoSortState.value = current.copy(
                isExecuting = true,
                progress = null,
                lastResult = null,
                errorMessage = null,
            )
            try {
                val settings = container.settingsStore.current()
                val effectiveBasis = if (settings.isSinglePlaylistMode) current.useEffectiveScore else false
                val token = if (!plan.usedMockData && container.authManager.authState.value.isConnected) {
                    container.authManager.getValidAccessToken(settings.clientId)
                } else {
                    null
                }
                val result = container.tier1ReorderEngine.executePlan(
                    plan = plan,
                    accessToken = token,
                    onProgress = { progress ->
                        tier1AutoSortState.value = tier1AutoSortState.value.copy(progress = progress)
                    },
                )
                val overrideId = if (settings.isSinglePlaylistMode) settings.effectiveSinglePlaylistId else null
                val refreshedPlan = runCatching {
                    withContext(Dispatchers.Default) {
                        container.tier1ReorderEngine.buildTier1Plan(
                            accessToken = token,
                            playlistConfig = settings.playlistConfig,
                            tuning = settings.phase3Config,
                            useEffectiveScore = effectiveBasis,
                            mockDevModeEnabled = settings.mockDevModeEnabled,
                            overridePlaylistId = overrideId,
                        )
                    }
                }.getOrNull()

                tier1AutoSortState.value = tier1AutoSortState.value.copy(
                    isExecuting = false,
                    progress = null,
                    lastResult = result,
                    plan = refreshedPlan ?: plan,
                )
            } catch (err: Exception) {
                tier1AutoSortState.value = tier1AutoSortState.value.copy(
                    isExecuting = false,
                    progress = null,
                    errorMessage = if (isSurfacedGlobally(err)) null else (err.message ?: "Playlist auto-sort failed."),
                )
            }
        }
    }

    // ---- Effective Score Rotation Playlist Controls ----

    fun refreshEffectiveRotationPlan() {
        if (effectiveRotationState.value.isExecuting) return
        viewModelScope.launch {
            effectiveRotationState.value = effectiveRotationState.value.copy(
                isPlanning = true,
                errorMessage = null,
                lastResult = null,
            )
            try {
                val settings = container.settingsStore.current()
                val token = if (!settings.mockDevModeEnabled && container.authManager.authState.value.isConnected) {
                    container.authManager.getValidAccessToken(settings.clientId)
                } else {
                    null
                }
                val plan = withContext(Dispatchers.Default) {
                    container.effectiveRotationSyncEngine.buildPlan(
                        accessToken = token,
                        config = settings.effectiveRotationConfig,
                        tuning = settings.phase3Config,
                        mockDevModeEnabled = settings.mockDevModeEnabled,
                    )
                }
                effectiveRotationState.value = effectiveRotationState.value.copy(
                    isPlanning = false,
                    plan = plan,
                )
            } catch (err: Exception) {
                effectiveRotationState.value = effectiveRotationState.value.copy(
                    isPlanning = false,
                    plan = null,
                    errorMessage = if (isSurfacedGlobally(err)) null else (err.message ?: "Failed to build Hot Rotation plan."),
                )
            }
        }
    }

    fun executeEffectiveRotationSync() {
        val current = effectiveRotationState.value
        val plan = current.plan ?: return
        if (current.isExecuting || current.isPlanning) return

        viewModelScope.launch {
            effectiveRotationState.value = current.copy(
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
                val result = container.effectiveRotationSyncEngine.executePlan(
                    plan = plan,
                    accessToken = token,
                    onProgress = { progress ->
                        effectiveRotationState.value = effectiveRotationState.value.copy(progress = progress)
                    },
                )
                val refreshedPlan = runCatching {
                    withContext(Dispatchers.Default) {
                        container.effectiveRotationSyncEngine.buildPlan(
                            accessToken = token,
                            config = settings.effectiveRotationConfig,
                            tuning = settings.phase3Config,
                            mockDevModeEnabled = settings.mockDevModeEnabled,
                        )
                    }
                }.getOrNull()

                effectiveRotationState.value = effectiveRotationState.value.copy(
                    isExecuting = false,
                    progress = null,
                    lastResult = result,
                    plan = refreshedPlan ?: plan,
                )
            } catch (err: Exception) {
                effectiveRotationState.value = effectiveRotationState.value.copy(
                    isExecuting = false,
                    progress = null,
                    errorMessage = if (isSurfacedGlobally(err)) null else (err.message ?: "Hot Rotation sync failed."),
                )
            }
        }
    }

    // ---- Phase 4 Listen More Smart Queue Controls ----

    fun refreshListenMorePlan() {
        if (listenMoreState.value.isSyncing) return
        viewModelScope.launch {
            listenMoreState.value = listenMoreState.value.copy(
                isPlanning = true,
                errorMessage = null,
                lastResult = null,
            )
            try {
                val settings = container.settingsStore.current()
                val token = if (!settings.mockDevModeEnabled && container.authManager.authState.value.isConnected) {
                    container.authManager.getValidAccessToken(settings.clientId)
                } else {
                    null
                }
                val plan = withContext(Dispatchers.Default) {
                    container.listenMoreSyncEngine.buildPlan(
                        accessToken = token,
                        config = settings.listenMoreConfig,
                        mockDevModeEnabled = settings.mockDevModeEnabled,
                    )
                }
                listenMoreState.value = listenMoreState.value.copy(
                    isPlanning = false,
                    plan = plan,
                    deselectedAddIds = emptySet(),
                    deselectedRemoveIds = emptySet(),
                )
            } catch (err: Exception) {
                listenMoreState.value = listenMoreState.value.copy(
                    isPlanning = false,
                    plan = null,
                    errorMessage = if (isSurfacedGlobally(err)) null else (err.message ?: "Failed to build Listen More smart queue."),
                )
            }
        }
    }

    fun toggleListenMoreAdd(trackId: String) {
        val curr = listenMoreState.value
        val next = curr.deselectedAddIds.toMutableSet()
        if (trackId in next) next.remove(trackId) else next.add(trackId)
        listenMoreState.value = curr.copy(deselectedAddIds = next)
    }

    fun toggleListenMoreRemove(trackId: String) {
        val curr = listenMoreState.value
        val next = curr.deselectedRemoveIds.toMutableSet()
        if (trackId in next) next.remove(trackId) else next.add(trackId)
        listenMoreState.value = curr.copy(deselectedRemoveIds = next)
    }

    fun selectAllListenMore() {
        listenMoreState.value = listenMoreState.value.copy(
            deselectedAddIds = emptySet(),
            deselectedRemoveIds = emptySet(),
        )
    }

    fun clearAllListenMore() {
        val plan = listenMoreState.value.plan ?: return
        listenMoreState.value = listenMoreState.value.copy(
            deselectedAddIds = plan.suggestedAdditions.map { it.track.trackId }.toSet(),
            deselectedRemoveIds = plan.suggestedRemovals.map { it.trackId }.toSet(),
        )
    }

    fun applyListenMoreSync() {
        val curr = listenMoreState.value
        val plan = curr.plan ?: return
        if (curr.isSyncing || curr.isPlanning) return
        val additions = curr.selectedAdditions
        val removals = curr.selectedRemovals
        if (additions.isEmpty() && removals.isEmpty()) return
        container.leaderboardRefreshTracker.recordExternalAction()

        viewModelScope.launch {
            listenMoreState.value = curr.copy(
                isSyncing = true,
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
                val result = container.listenMoreSyncEngine.applySync(
                    playlistId = plan.playlistId,
                    additions = additions,
                    removals = removals,
                    accessToken = token,
                    mockDevModeEnabled = plan.usedMockData,
                    onProgress = { progress ->
                        listenMoreState.value = listenMoreState.value.copy(progress = progress)
                    },
                )
                val refreshed = runCatching {
                    withContext(Dispatchers.Default) {
                        container.listenMoreSyncEngine.buildPlan(
                            accessToken = token,
                            config = settings.listenMoreConfig,
                            mockDevModeEnabled = settings.mockDevModeEnabled,
                        )
                    }
                }.getOrNull()

                listenMoreState.value = listenMoreState.value.copy(
                    isSyncing = false,
                    progress = null,
                    lastResult = result,
                    plan = refreshed ?: plan,
                    deselectedAddIds = emptySet(),
                    deselectedRemoveIds = emptySet(),
                )
            } catch (err: Exception) {
                listenMoreState.value = listenMoreState.value.copy(
                    isSyncing = false,
                    progress = null,
                    errorMessage = if (isSurfacedGlobally(err)) null else (err.message ?: "Failed to sync Songs to Listen to More."),
                )
            }
        }
    }

    // ---- Phase 1 & 4 Seeding ----

    fun seedEloDatabase(
        wipeHistory: Boolean = false,
        alsoSeedFavorites: Boolean = false,
    ) {
        if (isSeeding.value) return
        container.leaderboardRefreshTracker.recordExternalAction()
        viewModelScope.launch {
            isSeeding.value = true
            seedError.value = null
            lastSeedSummary.value = null
            try {
                val settings = container.settingsStore.current()
                val token = if (!settings.mockDevModeEnabled && container.authManager.authState.value.isConnected) {
                    container.authManager.getValidAccessToken(settings.clientId)
                } else {
                    null
                }
                val summary = if (settings.isSinglePlaylistMode) {
                    container.eloSeedingEngine.seedSinglePlaylist(
                        accessToken = token,
                        playlistId = settings.effectiveSinglePlaylistId,
                        seedStyle = settings.singlePlaylistSeedStyle,
                        cacheModeEnabled = settings.cacheModeEnabled,
                        mockDevModeEnabled = settings.mockDevModeEnabled,
                        freezeLocalDb = settings.freezeLocalDb,
                        wipeHistory = wipeHistory,
                        onProgress = { progress -> seedProgress.value = progress },
                    )
                } else {
                    container.eloSeedingEngine.seedDatabase(
                        accessToken = token,
                        playlistConfig = settings.playlistConfig,
                        modifierConfig = settings.modifierConfig,
                        tierCount = settings.tierCount,
                        modifierRules = settings.modifierRules,
                        cacheModeEnabled = settings.cacheModeEnabled,
                        mockDevModeEnabled = settings.mockDevModeEnabled,
                        freezeLocalDb = settings.freezeLocalDb,
                        wipeHistory = wipeHistory,
                        onProgress = { progress -> seedProgress.value = progress },
                    )
                }
                if (wipeHistory) {
                    container.settingsStore.resetPrunedSongComparisonsCount()
                    container.sessionProgressStore.clearAll()
                }
                if (alsoSeedFavorites) {
                    runCatching {
                        container.favoriteEntitySeedingEngine.seedFavoritesOnly(
                            accessToken = token,
                            config = settings.favoriteEntitiesConfig,
                            cacheModeEnabled = settings.cacheModeEnabled,
                            mockDevModeEnabled = settings.mockDevModeEnabled,
                            freezeLocalDb = settings.freezeLocalDb,
                            wipeEntityLogs = wipeHistory,
                        )
                        if (wipeHistory) {
                            container.settingsStore.resetPrunedEntityComparisonsCounts()
                        }
                    }
                }
                lastSeedSummary.value = summary
                tierSyncControlState.value = tierSyncControlState.value.copy(
                    dismissedTrackIds = emptySet(),
                    deselectedTrackIds = emptySet(),
                    lastResult = null,
                )
            } catch (err: Exception) {
                if (!isSurfacedGlobally(err)) {
                    seedError.value = err.message ?: "Elo seeding failed."
                }
            } finally {
                isSeeding.value = false
            }
        }
    }

    // ---- Incremental Library Sync (Non-Destructive) ----

    fun checkLibrarySync() {
        val current = _librarySyncState.value
        if (current.isChecking || current.isApplying || isSeeding.value) return
        viewModelScope.launch {
            val settings = container.settingsStore.current()
            _librarySyncState.value = LibrarySyncUiState(
                isChecking = true,
                progressLabel = "Checking Tier playlists…",
            )
            LibrarySyncWorker.enqueue(
                context = container.applicationContext,
                allowOffline = settings.cacheModeEnabled || settings.mockDevModeEnabled,
            )
        }
    }

    fun toggleLibrarySyncRemoval(trackId: String) {
        val cur = _librarySyncState.value
        val next = if (trackId in cur.selectedRemovalIds) {
            cur.selectedRemovalIds - trackId
        } else {
            cur.selectedRemovalIds + trackId
        }
        _librarySyncState.value = cur.copy(selectedRemovalIds = next, errorMessage = null)
    }

    fun setAllLibrarySyncRemovals(selectAll: Boolean) {
        val cur = _librarySyncState.value
        val diff = cur.pendingDiff ?: return
        val next = if (selectAll) diff.removedTracks.map { it.trackId }.toSet() else emptySet()
        _librarySyncState.value = cur.copy(selectedRemovalIds = next, errorMessage = null)
    }

    fun toggleLibrarySyncCandidateRemoval(entityKey: String) {
        val cur = _librarySyncState.value
        val next = if (entityKey in cur.selectedCandidateRemovalKeys) {
            cur.selectedCandidateRemovalKeys - entityKey
        } else {
            cur.selectedCandidateRemovalKeys + entityKey
        }
        _librarySyncState.value = cur.copy(selectedCandidateRemovalKeys = next, errorMessage = null)
    }

    fun setAllLibrarySyncCandidateRemovals(selectAll: Boolean) {
        val cur = _librarySyncState.value
        val diff = cur.pendingDiff ?: return
        val next = if (selectAll) {
            diff.removableCandidateEntities.map { it.entityKey }.toSet()
        } else {
            emptySet()
        }
        _librarySyncState.value = cur.copy(selectedCandidateRemovalKeys = next, errorMessage = null)
    }

    fun setLibrarySyncApplyModifiers(apply: Boolean) {
        _librarySyncState.value = _librarySyncState.value.copy(applyModifiersToNew = apply)
    }

    fun dismissLibrarySyncSheet() {
        if (_librarySyncState.value.isApplying) return
        _librarySyncState.value = LibrarySyncUiState()
    }

    fun confirmApplyLibrarySync() {
        val cur = _librarySyncState.value
        val diff = cur.pendingDiff ?: return
        if (cur.isApplying) return
        viewModelScope.launch {
            _librarySyncState.value = cur.copy(isApplying = true, errorMessage = null)
            try {
                val settings = container.settingsStore.current()
                val token = if (settings.mockDevModeEnabled) {
                    null
                } else {
                    runCatching { container.authManager.getValidAccessToken(settings.clientId) }.getOrNull()
                }
                val res = container.librarySyncEngine.applyDiff(
                    diff = diff,
                    selectedRemovalIds = cur.selectedRemovalIds,
                    applyModifiersToNew = cur.applyModifiersToNew,
                    freezeLocalDb = settings.freezeLocalDb,
                    selectedCandidateRemovalKeys = cur.selectedCandidateRemovalKeys,
                    favoriteEntitiesConfig = settings.favoriteEntitiesConfig,
                    accessToken = token,
                    settings = settings,
                )
                _librarySyncState.value = LibrarySyncUiState()
                val parts = buildList {
                    if (res.addedCount > 0) add("+${res.addedCount} added")
                    if (res.tierChangedCount > 0) add("${res.tierChangedCount} tier moved")
                    if (res.removedCount > 0) add("${res.removedCount} removed")
                    if (res.addedCandidatesCount > 0) add("+${res.addedCandidatesCount} candidates")
                    if (res.removedCandidatesCount > 0) add("−${res.removedCandidatesCount} candidates")
                    if (res.linkedSinglesCount > 0) add("${res.linkedSinglesCount} single(s) linked to new album")
                    if (isEmpty() && res.metadataUpdatedCount > 0) add("${res.metadataUpdatedCount} refreshed")
                }
                val summary = if (parts.isEmpty()) {
                    "No library changes applied."
                } else {
                    "Synced library: ${parts.joinToString(", ")} — Elo preserved."
                }
                emitTransientNotice(summary)
            } catch (err: Exception) {
                _librarySyncState.value = _librarySyncState.value.copy(
                    isApplying = false,
                    errorMessage = err.message ?: "Failed to apply Library Sync.",
                )
            }
        }
    }

    suspend fun loadTrackDetailSnapshot(track: TrackEloEntity): TrackDetailSnapshot =
        com.example.ui.rankings.loadTrackDetailSnapshot(container, track)

    suspend fun loadTrackRecentForm(track: TrackEloEntity): com.example.domain.TrackRecentForm =
        withContext(Dispatchers.IO) {
            val logs = container.rankerDao.getRecentComparisonLogsForTrack(
                trackId = track.trackId,
                limit = com.example.domain.TrackFormCalculator.RECENT_FORM_WINDOW,
            )
            com.example.domain.TrackFormCalculator.fromLogs(
                track = track,
                logsForTrack = logs,
            )
        }

    fun saveManualGenres(
        trackId: String,
        genres: List<String>,
        applyToArtist: Boolean,
        onComplete: (Int) -> Unit = {},
    ) {
        viewModelScope.launch {
            val updated = withContext(Dispatchers.IO) {
                container.genreMetadataResolver.saveManualGenres(
                    trackId = trackId,
                    genres = genres,
                    applyToArtist = applyToArtist,
                )
            }
            val label = if (updated == 1) "Saved manual genres." else "Updated genres on $updated songs."
            emitTransientNotice(label)
            onComplete(updated)
        }
    }

    fun findLiveVersionsForTrack(track: TrackEloEntity) {
        liveVersionLookupJob?.cancel()
        liveVersionStageJob?.cancel()
        _liveVersionLookupState.value = LiveVersionLookupUiState(track = track, isLoading = true)
        liveVersionLookupJob = viewModelScope.launch {
            try {
                val settings = container.settingsStore.current()
                if (settings.mockDevModeEnabled) {
                    _liveVersionLookupState.value = LiveVersionLookupUiState(
                        track = track,
                        isLoading = false,
                        errorMessage = "Live version lookup requires Spotify connection (turn off Mock Dev Mode).",
                    )
                    return@launch
                }
                val token = runCatching {
                    container.authManager.getValidAccessToken(settings.clientId)
                }.getOrNull()
                if (token.isNullOrBlank()) {
                    _liveVersionLookupState.value = LiveVersionLookupUiState(
                        track = track,
                        isLoading = false,
                        errorMessage = "Connect Spotify in Settings to search live studio album versions.",
                    )
                    return@launch
                }
                val candidates = withContext(Dispatchers.IO) {
                    container.targetedAlbumSyncHelper.searchLiveVersionsForTrack(
                        track = track,
                        accessToken = token,
                        settings = settings,
                    )
                }
                _liveVersionLookupState.value = LiveVersionLookupUiState(
                    track = track,
                    isLoading = false,
                    candidates = candidates,
                )
            } catch (err: CancellationException) {
                throw err
            } catch (err: Exception) {
                if (isSurfacedGlobally(err)) {
                    _liveVersionLookupState.value = null
                } else {
                    _liveVersionLookupState.value = LiveVersionLookupUiState(
                        track = track,
                        isLoading = false,
                        errorMessage = err.message ?: "Spotify search failed.",
                    )
                }
            }
        }
    }

    fun dismissLiveVersionLookup() {
        liveVersionLookupJob?.cancel()
        liveVersionStageJob?.cancel()
        _liveVersionLookupState.value = null
    }

    fun stageLiveVersionSwap(candidate: SingleToAlbumCandidate) {
        val current = _liveVersionLookupState.value ?: return
        if (current.isStaging) return
        _liveVersionLookupState.value = current.copy(isStaging = true, errorMessage = null)
        liveVersionStageJob?.cancel()
        liveVersionStageJob = viewModelScope.launch {
            try {
                val settings = container.settingsStore.current()
                val protectedIds = container.stagedAuditCommitStore.protectedPlaylistIds()
                val label = "Swap \"${candidate.singleTrack.name}\" to ${candidate.albumTrack.albumName}"
                // Use cached local playlists (0 network calls) so staging from the Songs Leaderboard
                // is instant and never stalls re-fetching every configured playlist.
                val plan = withContext(Dispatchers.IO) {
                    container.albumSwapPlanner.buildSwapAction(
                        candidates = listOf(candidate),
                        label = label,
                        settings = settings,
                        accessToken = null,
                        protectedPlaylistIds = protectedIds,
                        preferLocalCache = true,
                    )
                }
                if (plan == null) {
                    _liveVersionLookupState.value = current.copy(
                        isStaging = false,
                        errorMessage = "Could not build swap plan for this track.",
                    )
                    return@launch
                }
                container.stagedAuditCommitStore.enqueue(plan.action)
                val pendingCount = container.stagedAuditCommitStore.actions.value.size
                _liveVersionLookupState.value = null
                emitTransientNotice(
                    "Staged swap to ${candidate.albumTrack.albumName} ($pendingCount pending in Audit) — Elo & history kept.",
                )
            } catch (err: CancellationException) {
                throw err
            } catch (err: Exception) {
                _liveVersionLookupState.value = current.copy(
                    isStaging = false,
                    errorMessage = err.message ?: "Failed to stage swap.",
                )
            }
        }
    }

    private fun isSurfacedGlobally(err: Throwable): Boolean =
        container.spotifyApiStatusTracker.isAlreadySurfacedGlobally(err) ||
            container.spotifyApiStatusTracker.matchesActiveIssueMessage(err.message)

    private data class Quad<A, B, C, D>(
        val first: A,
        val second: B,
        val third: C,
        val fourth: D,
    )

    private data class SubViewBundle(
        val tierSync: TierSyncUiState,
        val tier1AutoSort: Tier1AutoSortUiState,
        val effectiveRotation: EffectiveRotationUiState,
        val listenMore: ListenMoreUiState,
        val suggestionsSection: SuggestionsSection,
    )

    class Factory(private val container: AppContainer) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T =
            RankingsViewModel(container) as T
    }
}
