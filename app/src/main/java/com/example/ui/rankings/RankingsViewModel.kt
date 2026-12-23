package com.example.ui.rankings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.example.AppContainer
import com.example.data.auth.SpotifyAuthState
import com.example.data.db.TrackEloEntity
import com.example.data.store.AppSettings
import com.example.data.store.CacheSummary
import com.example.domain.EffectiveRotationExecutionResult
import com.example.domain.EffectiveRotationPlan
import com.example.domain.EffectiveRotationProgress
import com.example.domain.EffectiveScoreBreakdown
import com.example.domain.EffectiveScoreEngine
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
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.FlowPreview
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
    EFFECTIVE_SCORE("Effective Score"),
}

enum class RankingsSubView {
    LEADERBOARD,
    TIER1_AUTO_SORT,
    EFFECTIVE_ROTATION,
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
    val directionFilter: TierMoveFilter = TierMoveFilter.ALL,
    val isApplying: Boolean = false,
    val progress: TierSyncBatchProgress? = null,
    val lastResult: TierSyncBatchResult? = null,
    val errorMessage: String? = null,
) {
    val visibleSuggestions: List<TierSyncSuggestion>
        get() = suggestions.filter { it.track.trackId !in dismissedTrackIds }

    val dismissedCount: Int
        get() = suggestions.count { it.track.trackId in dismissedTrackIds }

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
)

@OptIn(FlowPreview::class, ExperimentalCoroutinesApi::class)
class RankingsViewModel(
    private val container: AppContainer,
) : ViewModel() {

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

    private val tierSyncControlState = MutableStateFlow(TierSyncUiState())
    private val tier1AutoSortState = MutableStateFlow(Tier1AutoSortUiState())
    private val effectiveRotationState = MutableStateFlow(EffectiveRotationUiState())
    private val listenMoreState = MutableStateFlow(ListenMoreUiState())

    private data class BaseData(
        val auth: SpotifyAuthState,
        val settings: AppSettings,
        val cache: CacheSummary,
        val tracks: List<TrackEloEntity>,
        val recentPlaysByTrack: Map<String, Int>,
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

    private val recentPlaysFlow = container.settingsStore.settingsFlow
        .map { it.phase3Config.recencyWindowDays }
        .distinctUntilChanged()
        .flatMapLatest { windowDays ->
            val sinceMs = EffectiveScoreEngine.windowStartMs(windowDays)
            container.rankerDao.observeRecentPlayCountsSince(sinceMs).map { rows ->
                rows.associate { it.trackId to it.recentPlays }
            }
        }

    private val baseFlow = combine(
        container.authManager.authState,
        container.settingsStore.settingsFlow,
        container.cacheStore.summary,
        container.rankerDao.observeAllTracks(),
        recentPlaysFlow,
    ) { auth, settings, cache, tracks, recentPlays ->
        BaseData(auth, settings, cache, tracks, recentPlays)
    }

    private val debouncedQueryFlow = _searchQuery.debounce(150L)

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

    private val subViewStatesFlow = combine(
        tierSyncControlState,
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
    ) { base, seed, subStates ->
        val (syncCtrl, t1State, effRotState, lmState, activeSection) = subStates
        val tuning = base.settings.phase3Config
        val isSinglePlaylist = base.settings.isSinglePlaylistMode
        val query = seed.query.trim().lowercase(Locale.US)
        val hasQuery = query.isNotEmpty()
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

        // Compute dynamic effective breakdown for every track (pure Elo untouched!)
        val scored = ArrayList<Pair<TrackEloEntity, EffectiveScoreBreakdown>>(base.tracks.size)
        for (entity in base.tracks) {
            when (entity.currentTier) {
                1 -> t1++
                2 -> t2++
                3 -> t3++
                4 -> t4++
            }
            val recentPlays = base.recentPlaysByTrack[entity.trackId] ?: 0
            val breakdown = EffectiveScoreEngine.compute(entity, recentPlays, tuning)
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
            if (hasQuery) {
                val matches = entity.title.lowercase(Locale.US).contains(query) ||
                    entity.artist.lowercase(Locale.US).contains(query)
                if (!matches) continue
            }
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
        )
    }.flowOn(Dispatchers.Default)
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000),
            initialValue = RankingsUiState(),
        )

    fun selectTier(filter: TierFilter) {
        selectedTier.value = filter
    }

    fun selectSortMode(mode: RankingsSortMode) {
        sortMode.value = mode
    }

    fun updateSearchQuery(query: String) {
        _searchQuery.value = query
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

    // ---- Tier Move Suggestions Controls ----

    fun setTierMoveFilter(filter: TierMoveFilter) {
        tierSyncControlState.value = tierSyncControlState.value.copy(directionFilter = filter)
    }

    fun dismissTierMove(trackId: String) {
        val curr = tierSyncControlState.value
        tierSyncControlState.value = curr.copy(
            dismissedTrackIds = curr.dismissedTrackIds + trackId,
        )
    }

    fun restoreDismissedTierMoves() {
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

        viewModelScope.launch {
            tierSyncControlState.value = tierSyncControlState.value.copy(
                isApplying = true,
                progress = null,
                lastResult = null,
                errorMessage = null,
            )
            try {
                val settings = container.settingsStore.current()
                val token = if (!settings.mockDevModeEnabled && container.authManager.authState.value.isConnected) {
                    container.authManager.getValidAccessToken(settings.clientId)
                } else {
                    null
                }
                val result = container.tierSyncEngine.applySelectedMoves(
                    suggestions = selected,
                    accessToken = token,
                    playlistConfig = settings.playlistConfig,
                    mockDevModeEnabled = settings.mockDevModeEnabled,
                    onProgress = { progress ->
                        tierSyncControlState.value = tierSyncControlState.value.copy(progress = progress)
                    },
                )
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
                    errorMessage = err.message ?: "Batch tier sync failed.",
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
                    // Also bump Tier 1 #5 (Emerald Pulse) above #1 so LIS Auto-Sort has clear moves!
                    Triple("m_t1_05", 1835.0, 8),
                    Triple("m_t1_08", 1790.0, 7),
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
                    errorMessage = err.message ?: "Failed to compute playlist sort plan.",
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
                    errorMessage = err.message ?: "Playlist auto-sort failed.",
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
                    errorMessage = err.message ?: "Failed to build Effective Score Rotation plan.",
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
                    errorMessage = err.message ?: "Effective Score Rotation sync failed.",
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
                    errorMessage = err.message ?: "Failed to build Listen More smart queue.",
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
                    errorMessage = err.message ?: "Failed to sync Songs to Listen to More.",
                )
            }
        }
    }

    // ---- Phase 1 & 4 Seeding ----

    fun seedEloDatabase(wipeHistory: Boolean = false) {
        if (isSeeding.value) return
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
                lastSeedSummary.value = summary
                tierSyncControlState.value = tierSyncControlState.value.copy(
                    dismissedTrackIds = emptySet(),
                    deselectedTrackIds = emptySet(),
                    lastResult = null,
                )
            } catch (err: Exception) {
                seedError.value = err.message ?: "Elo seeding failed."
            } finally {
                isSeeding.value = false
            }
        }
    }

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
