package com.example.ui.sessions

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.example.AppContainer
import com.example.data.auth.SpotifyAuthState
import com.example.data.db.ComparisonLogEntity
import com.example.data.db.PlayEventEntity
import com.example.data.db.RankingSessionEntity
import com.example.data.db.SnapshotSummaryRow
import com.example.data.db.TierCountRow
import com.example.data.db.TrackEloEntity
import com.example.data.store.AppSettings
import com.example.data.store.SessionProgressStore
import com.example.domain.ComparisonOutcome
import com.example.domain.EffectiveScoreEngine
import com.example.domain.EloMath
import com.example.domain.HistorySyncWorker
import com.example.domain.MatchupLookaheadQueue
import com.example.domain.PairwiseMatchmaker
import com.example.domain.PairwiseMatchup
import com.example.domain.PlaylistAuditor
import com.example.domain.PlaylistRole
import com.example.ui.components.SnippetPlaybackState
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import kotlinx.coroutines.CompletableDeferred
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
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class ActiveRankingMode {
    HUB,
    QUICK_COMPARE,
    SESSION_BURST,
    SESSION_REORDER,
}

sealed class QuickCompareScope {
    data object AllTiers : QuickCompareScope()
    data object SameTierOnly : QuickCompareScope()
    data class SpecificTier(val tier: Int) : QuickCompareScope()

    val tierFilter: Int?
        get() = (this as? SpecificTier)?.tier

    val sameTierOnly: Boolean
        get() = this is SameTierOnly || this is SpecificTier
}

data class SessionCardItem(
    val session: RankingSessionEntity,
    val previewTracks: List<TrackEloEntity>,
    val canDragReorder: Boolean,
    val savedBurstDoneCount: Int? = null,
    val savedBurstTotalCount: Int? = null,
    val hasSavedReorderDraft: Boolean = false,
) {
    val savedBurstRemainingCount: Int?
        get() {
            val done = savedBurstDoneCount ?: return null
            val total = savedBurstTotalCount ?: return null
            return (total - done).coerceAtLeast(0)
        }

    val isInProgress: Boolean
        get() = (savedBurstRemainingCount ?: 0) > 0 ||
            hasSavedReorderDraft ||
            (session.status == RankingSessionEntity.STATUS_PENDING && session.comparisonsDone > 0)
}

data class LastVoteFeedback(
    val trackATitle: String,
    val deltaA: Double,
    val trackBTitle: String,
    val deltaB: Double,
    val isTie: Boolean,
    val trackALossShielded: Boolean = false,
    val trackBLossShielded: Boolean = false,
)

data class ArenaCompletionSummary(
    val modeLabel: String,
    val comparisonsDone: Int,
    val topMoverTitle: String?,
    val topMoverDelta: Double?,
    val detailNote: String? = null,
    val canOrderSessionList: Boolean = false,
    val sessionTrackCount: Int = 0,
)

private class UndoRecord(
    @Volatile var logId: Long = 0L,
    val previousTrackA: TrackEloEntity,
    val previousTrackB: TrackEloEntity,
    val previousLogsA: List<ComparisonLogEntity>,
    val previousLogsB: List<ComparisonLogEntity>,
    val matchup: PairwiseMatchup,
    val sessionId: String?,
    val previousComparisonsDone: Int?,
    val previousQueueIndex: Int,
    val deltaA: Double = 0.0,
    val deltaB: Double = 0.0,
)

private data class ReorderUndoRecord(
    val sessionId: String,
    val previousTracks: List<TrackEloEntity>,
    val insertedLogIds: List<Long>,
    val previousComparisonsDone: Int,
    val previousOrderedTrackIds: String? = null,
)

data class ArenaState(
    val mode: ActiveRankingMode = ActiveRankingMode.HUB,
    val activeSessionId: String? = null,
    val quickCompareScope: QuickCompareScope = QuickCompareScope.AllTiers,
    val currentMatchup: PairwiseMatchup? = null,
    val trackARecentPlays: Int = 0,
    val trackBRecentPlays: Int = 0,
    val earFatigueWindowDays: Int = com.example.data.store.Phase3TuningConfig.DEFAULT_EAR_FATIGUE_WINDOW_DAYS,
    val overplayThreshold: Int = 5,
    val overplayLossShieldPct: Double = 50.0,
    val sessionQueue: List<PairwiseMatchup> = emptyList(),
    val queueIndex: Int = 0,
    val comparisonsInRun: Int = 0,
    val quickCompareRollIndex: Int = 0,
    val initialReorderTracks: List<TrackEloEntity> = emptyList(),
    val reorderTracks: List<TrackEloEntity> = emptyList(),
    val reorderAnchorTrackIds: Set<String> = emptySet(),
    val reorderOrderSource: com.example.domain.SessionOrderSource = com.example.domain.SessionOrderSource.CURRENT_ELO,
    val isPostCardFinalize: Boolean = false,
    val reorderDraftStats: com.example.domain.SessionReorderDraftStats = com.example.domain.SessionReorderDraftStats(),
    val canUndoReorder: Boolean = false,
    val canUndo: Boolean = false,
    val lastVoteFeedback: LastVoteFeedback? = null,
    val completionSummary: ArenaCompletionSummary? = null,
)

data class ArenaChromeState(
    val tierDisplayLabels: Map<Int, String> = mapOf(1 to "T1", 2 to "T2", 3 to "T3", 4 to "T4"),
    val tierCounts: Map<Int, Int> = emptyMap(),
    val tierCount: Int = AppSettings.DEFAULT_TIER_COUNT,
    val isSinglePlaylistMode: Boolean = false,
)

data class PastSessionDetail(
    val session: RankingSessionEntity,
    val tracks: List<TrackEloEntity>,
    val eloDeltaByTrackId: Map<String, Double> = emptyMap(),
    val orderSource: com.example.domain.SessionOrderSource = com.example.domain.SessionOrderSource.CURRENT_ELO,
)

internal fun computeSessionEloDeltas(logs: List<ComparisonLogEntity>): Map<String, Double> {
    val totals = LinkedHashMap<String, Double>()
    for (log in logs) {
        totals[log.winnerTrackId] = (totals[log.winnerTrackId] ?: 0.0) + log.winnerEloDelta
        totals[log.loserTrackId] = (totals[log.loserTrackId] ?: 0.0) + log.loserEloDelta
    }
    return totals
}

data class SessionsUiState(
    val authState: SpotifyAuthState = SpotifyAuthState(),
    val settings: AppSettings = AppSettings(),
    val seededTrackCount: Int = 0,
    val totalComparisonsCount: Int = 0,
    val tierCounts: Map<Int, Int> = emptyMap(),
    val tierDisplayLabels: Map<Int, String> = emptyMap(),
    val pendingSessions: List<SessionCardItem> = emptyList(),
    val pastSessions: List<SessionCardItem> = emptyList(),
    val selectedPastSessionDetail: PastSessionDetail? = null,
    val selectedQuickCompareScope: QuickCompareScope = QuickCompareScope.AllTiers,
    val isSyncing: Boolean = false,
    val statusMessage: String? = null,
    val isStatusError: Boolean = false,
    val arena: ArenaState = ArenaState(),
) {
    fun tierDisplayLabel(tier: Int): String = tierDisplayLabels[tier] ?: "Tier $tier"
}

@OptIn(ExperimentalCoroutinesApi::class)
class SessionsViewModel(
    private val appContext: Context,
    private val container: AppContainer,
) : ViewModel() {

    private val selectedQuickScope = MutableStateFlow<QuickCompareScope>(QuickCompareScope.AllTiers)
    private val isSyncing = MutableStateFlow(false)
    private val statusFeedback = MutableStateFlow<Pair<String?, Boolean>>(null to false)
    private val arenaState = MutableStateFlow(ArenaState())
    val activeArenaState: StateFlow<ArenaState> = arenaState.asStateFlow()
    val snippetPlaybackState: StateFlow<SnippetPlaybackState> = container.snippetAudioPlayer.state
    private val selectedPastSessionDetail = MutableStateFlow<PastSessionDetail?>(null)

    private val undoStack = ArrayDeque<UndoRecord>()
    private val quickSeenPairKeys = mutableSetOf<String>()
    private val runMovers = mutableMapOf<String, Pair<String, Double>>()
    private var activeSessionLogs: List<com.example.data.db.ComparisonLogEntity> = emptyList()
    private var activeSessionVoteMap: Map<String, com.example.domain.SessionPairVote> = emptyMap()
    private var lastReorderUndoRecord: ReorderUndoRecord? = null

    // Cached in-memory pool, cooldown set, per-track recency history, lookahead buffer,
    // recent form logs, and fatigue play counts so consecutive taps transition instantly.
    private val quickPoolById = LinkedHashMap<String, TrackEloEntity>()
    private val burstTrackById = LinkedHashMap<String, TrackEloEntity>()
    private val quickCooldownKeys = mutableSetOf<String>()
    private val quickTrackHistoryNewestFirst = ArrayDeque<Pair<String, String>>()
    private val quickLookahead = MatchupLookaheadQueue<PairwiseMatchup>(
        targetBufferSize = MatchupLookaheadQueue.DEFAULT_BUFFER_SIZE,
    )
    private val recentTrackLogsCache = HashMap<String, List<ComparisonLogEntity>>()
    private var nextQuickPreloadSlot: Int = 0
    private var quickArenaGeneration: Long = 0L
    private var quickRefillJob: Job? = null
    private var activeSessionComparisonsDone: Int = 0
    private var activeSessionTrackCount: Int = 0
    private val dbWriteChannel = Channel<suspend () -> Unit>(Channel.UNLIMITED)
    private val pendingDbWrites = AtomicInteger(0)
    private var activeRecentPlaysByTrack: Map<String, Int> = emptyMap()
    private var activeEarFatigueWindowDays: Int = com.example.data.store.Phase3TuningConfig.DEFAULT_EAR_FATIGUE_WINDOW_DAYS
    private var activeOverplayThreshold: Int = 5
    private var activeLossShieldPct: Double = 50.0

    private data class SummaryFlows(
        val auth: SpotifyAuthState,
        val settings: AppSettings,
        val trackCount: Int,
        val tierCountRows: List<TierCountRow>,
        val comparisonCount: Int,
    )

    private data class SessionData(
        val pending: List<SessionCardItem>,
        val past: List<SessionCardItem>,
    )

    private data class UiControls(
        val quickScope: QuickCompareScope,
        val syncing: Boolean,
        val feedback: Pair<String?, Boolean>,
        val arena: ArenaState,
        val pastDetail: PastSessionDetail?,
    )

    private val summaryFlow = combine(
        container.authManager.authState,
        container.settingsStore.settingsFlow,
        container.rankerDao.observeTrackCount(),
        container.rankerDao.observeTierCounts(),
        container.rankerDao.observeComparisonCount(),
    ) { auth, settings, trackCount, tierRows, compCount ->
        SummaryFlows(auth, settings, trackCount, tierRows, compCount)
    }

    // Only loads the small subset of tracks actually referenced by listening sessions (not all 12k tracks)
    private val sessionsDataFlow = combine(
        container.rankerDao.observeAllSessions(),
        container.rankerDao.observeAllPlayEvents(),
        container.rankerDao.observeTrackCount(),
        container.sessionProgressStore.progressBySession,
    ) { sessions, events, _, progressBySession ->
        Triple(sessions, events, progressBySession)
    }.mapLatest { (sessions, events, progressBySession) ->
        withContext(Dispatchers.IO) {
            val eventsBySession = events
                .filter { !it.sessionId.isNullOrBlank() }
                .groupBy { it.sessionId!! }

            val referencedTrackIds = sessions
                .flatMap { s -> eventsBySession[s.sessionId].orEmpty().map { it.trackId } }
                .distinct()

            val tracksById = loadTracksByIdsChunked(referencedTrackIds)

            val sessionItems = sessions.map { session ->
                val sessionTrackIds = eventsBySession[session.sessionId].orEmpty()
                    .map { it.trackId }
                    .distinct()
                val resolvedTracks = sessionTrackIds.mapNotNull { tracksById[it] }
                val savedProgress = progressBySession[session.sessionId]
                val activeBurst = savedProgress?.burst?.takeIf { it.hasProgress }
                val hasReorderDraft = savedProgress?.reorderDraft?.let {
                    it.hasChanges && !it.isPostCardFinalize
                } == true
                SessionCardItem(
                    session = session,
                    previewTracks = resolvedTracks,
                    canDragReorder = resolvedTracks.size in 3..7,
                    savedBurstDoneCount = activeBurst?.queueIndex,
                    savedBurstTotalCount = activeBurst?.totalCount,
                    hasSavedReorderDraft = hasReorderDraft,
                )
            }

            SessionData(
                pending = sessionItems.filter { it.session.status == RankingSessionEntity.STATUS_PENDING },
                past = sessionItems.filter { it.session.status != RankingSessionEntity.STATUS_PENDING },
            )
        }
    }

    private val controlsFlow = combine(
        selectedQuickScope,
        isSyncing,
        statusFeedback,
        arenaState,
        selectedPastSessionDetail,
    ) { quickScope, syncing, feedback, arena, pastDetail ->
        UiControls(quickScope, syncing, feedback, arena, pastDetail)
    }

    private val tierLabelsFlow = combine(
        container.settingsStore.settingsFlow,
        container.rankerDao.observeSnapshotSummaries(),
        container.cacheStore.summary,
        container.auditResultStore.snapshot,
    ) { settings, snapshots, _, auditSnapshot ->
        Triple(settings, snapshots, auditSnapshot.result?.manifest.orEmpty())
    }.mapLatest { (settings, snapshots, manifest) ->
        withContext(Dispatchers.IO) {
            resolveTierDisplayLabels(settings, snapshots, manifest)
        }
    }

    /**
     * Lightweight metadata flow consumed inside [PairwiseArenaView] so active voting never keeps
     * the heavier [sessionsDataFlow] (play-event grouping & session preview track loading) running.
     */
    val arenaChromeState: StateFlow<ArenaChromeState> = combine(
        container.settingsStore.settingsFlow
            .map { it.tierCount to it.isSinglePlaylistMode }
            .distinctUntilChanged(),
        container.rankerDao.observeTierCounts().distinctUntilChanged(),
        tierLabelsFlow,
    ) { (tierCount, isSinglePlaylist), tierRows, tierLabels ->
        val countsByTier = tierRows.associate { it.currentTier to it.trackCount }
        ArenaChromeState(
            tierDisplayLabels = tierLabels,
            tierCounts = mapOf(
                1 to (countsByTier[1] ?: 0),
                2 to (countsByTier[2] ?: 0),
                3 to (countsByTier[3] ?: 0),
                4 to (countsByTier[4] ?: 0),
            ),
            tierCount = tierCount,
            isSinglePlaylistMode = isSinglePlaylist,
        )
    }.flowOn(Dispatchers.Default)
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000),
            initialValue = ArenaChromeState(),
        )

    val uiState: StateFlow<SessionsUiState> = combine(
        summaryFlow,
        sessionsDataFlow,
        controlsFlow,
        tierLabelsFlow,
    ) { summary, sessionData, ctrl, tierLabels ->
        val countsByTier = summary.tierCountRows.associate { it.currentTier to it.trackCount }
        val tierCounts = mapOf(
            1 to (countsByTier[1] ?: 0),
            2 to (countsByTier[2] ?: 0),
            3 to (countsByTier[3] ?: 0),
            4 to (countsByTier[4] ?: 0),
        )

        SessionsUiState(
            authState = summary.auth,
            settings = summary.settings,
            seededTrackCount = summary.trackCount,
            totalComparisonsCount = summary.comparisonCount + summary.settings.prunedSongComparisonsCount,
            tierCounts = tierCounts,
            tierDisplayLabels = tierLabels,
            pendingSessions = sessionData.pending,
            pastSessions = sessionData.past,
            selectedPastSessionDetail = ctrl.pastDetail,
            selectedQuickCompareScope = ctrl.quickScope,
            isSyncing = ctrl.syncing,
            statusMessage = ctrl.feedback.first,
            isStatusError = ctrl.feedback.second,
            arena = ctrl.arena,
        )
    }.flowOn(Dispatchers.Default)
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000),
            initialValue = SessionsUiState(),
        )

    init {
        viewModelScope.launch(Dispatchers.IO) {
            for (op in dbWriteChannel) {
                runCatching { op() }
            }
        }

        viewModelScope.launch {
            val mins = runCatching { container.settingsStore.current().backgroundSyncMinutes }
                .getOrDefault(AppSettings.DEFAULT_BACKGROUND_SYNC_MINUTES)
            HistorySyncWorker.schedulePeriodic(appContext, mins)
            withContext(Dispatchers.IO) {
                runCatching { container.listeningHistorySyncer.coalescePendingSessions() }
                runCatching { container.listeningHistorySyncer.prunePastSessions() }
            }
        }

        // Live-sync active arena cards/reorder rows whenever track Elo changes externally (e.g., from Leaderboard)
        viewModelScope.launch {
            arenaState
                .map { arena ->
                    buildList {
                        arena.currentMatchup?.let {
                            add(it.trackA.trackId)
                            add(it.trackB.trackId)
                        }
                        arena.reorderTracks.forEach { add(it.trackId) }
                        arena.initialReorderTracks.forEach { add(it.trackId) }
                    }.distinct().sorted()
                }
                .distinctUntilChanged()
                .flatMapLatest { ids ->
                    if (ids.isEmpty()) {
                        flowOf(emptyList())
                    } else {
                        container.rankerDao.observeTracksByIds(ids)
                    }
                }
                .collect { freshTracks ->
                    if (freshTracks.isNotEmpty()) {
                        syncFreshTracksIntoActiveArena(freshTracks)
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

    private suspend fun awaitPendingDbWrites() {
        if (pendingDbWrites.get() <= 0) return
        val barrier = CompletableDeferred<Unit>()
        dbWriteChannel.send { barrier.complete(Unit) }
        barrier.await()
    }

    private fun syncFreshTracksIntoActiveArena(freshTracks: List<TrackEloEntity>) {
        val current = arenaState.value
        if (pendingDbWrites.get() > 0 &&
            (current.mode == ActiveRankingMode.QUICK_COMPARE || current.mode == ActiveRankingMode.SESSION_BURST)
        ) {
            // Avoid letting an in-flight Room echo overwrite newer optimistic in-memory Elo/Undo state.
            return
        }

        val freshById = freshTracks.associateBy { it.trackId }
        for ((trackId, fresh) in freshById) {
            if (trackId in quickPoolById) {
                quickPoolById[trackId] = fresh
            }
            if (trackId in burstTrackById) {
                burstTrackById[trackId] = fresh
            }
        }
        if (quickLookahead.current != null || quickLookahead.bufferedCount > 0) {
            quickLookahead.transformAll { hydrateMatchupFromMap(it, freshById) }
        }

        val updatedMatchup = current.currentMatchup?.let { m ->
            val freshA = freshById[m.trackA.trackId] ?: m.trackA
            val freshB = freshById[m.trackB.trackId] ?: m.trackB
            if (freshA != m.trackA || freshB != m.trackB) {
                m.copy(trackA = freshA, trackB = freshB)
            } else {
                m
            }
        }
        val updatedQueue = if (current.sessionQueue.isEmpty()) {
            current.sessionQueue
        } else {
            current.sessionQueue.map { m ->
                val freshA = freshById[m.trackA.trackId] ?: m.trackA
                val freshB = freshById[m.trackB.trackId] ?: m.trackB
                if (freshA != m.trackA || freshB != m.trackB) {
                    m.copy(trackA = freshA, trackB = freshB)
                } else {
                    m
                }
            }
        }
        val updatedInitialReorder = if (current.initialReorderTracks.isEmpty()) {
            current.initialReorderTracks
        } else {
            current.initialReorderTracks.map { freshById[it.trackId] ?: it }
        }
        val updatedReorder = if (current.reorderTracks.isEmpty()) {
            current.reorderTracks
        } else {
            current.reorderTracks.map { freshById[it.trackId] ?: it }
        }
        val updatedDraftStats = if (
            current.mode == ActiveRankingMode.SESSION_REORDER &&
            (updatedInitialReorder != current.initialReorderTracks || updatedReorder != current.reorderTracks)
        ) {
            com.example.domain.PostSessionReorderEngine.analyzeDraft(
                initialTracks = updatedInitialReorder,
                finalTracks = updatedReorder,
                sessionVotes = if (current.isPostCardFinalize) activeSessionVoteMap else emptyMap(),
                readOnlyAnchorIds = current.reorderAnchorTrackIds,
            )
        } else {
            current.reorderDraftStats
        }

        val updated = current.copy(
            currentMatchup = updatedMatchup,
            sessionQueue = updatedQueue,
            initialReorderTracks = updatedInitialReorder,
            reorderTracks = updatedReorder,
            reorderDraftStats = updatedDraftStats,
        )
        if (updated != current) {
            arenaState.value = updated
        }
    }

    fun selectQuickCompareScope(scope: QuickCompareScope) {
        selectedQuickScope.value = scope
    }

    fun switchQuickCompareScopeInArena(scope: QuickCompareScope) {
        selectedQuickScope.value = scope
        if (arenaState.value.mode == ActiveRankingMode.QUICK_COMPARE) {
            container.snippetAudioPlayer.stop()
            startQuickCompare(scope, preserveRunCount = true)
        }
    }

    fun toggleTrackSnippet(track: TrackEloEntity) {
        container.snippetAudioPlayer.toggleTrack(track)
    }

    fun stopTrackSnippet() {
        container.snippetAudioPlayer.stop()
    }

    fun dismissStatus() {
        statusFeedback.value = null to false
    }

    fun syncRecentlyPlayed() {
        if (isSyncing.value) return
        container.leaderboardRefreshTracker.recordExternalAction()
        viewModelScope.launch {
            isSyncing.value = true
            statusFeedback.value = null to false
            try {
                val settings = container.settingsStore.current()
                val token = if (!settings.mockDevModeEnabled && container.authManager.authState.value.isConnected) {
                    container.authManager.getValidAccessToken(settings.clientId)
                } else {
                    null
                }
                val summary = container.listeningHistorySyncer.syncRecentlyPlayed(
                    accessToken = token,
                    mockDevModeEnabled = settings.mockDevModeEnabled,
                )
                val mockTag = if (summary.usedMockData) " (mock · 0 API calls)" else ""
                val coalesceNote = if (summary.sessionsCoalesced > 0) {
                    " · batched ${summary.sessionsCoalesced} short session(s)"
                } else {
                    ""
                }
                statusFeedback.value = if (summary.newPlayEventsSaved == 0) {
                    if (summary.sessionsCoalesced > 0) {
                        "Grouped ${summary.sessionsCoalesced} short session(s) into larger batches$mockTag." to false
                    } else {
                        "History up to date — ${summary.matchedSeededPlays} matched plays already logged$mockTag." to false
                    }
                } else {
                    "Logged ${summary.newPlayEventsSaved} new plays across ${summary.sessionsCreatedOrUpdated} session(s)$coalesceNote$mockTag." to false
                }
            } catch (err: Exception) {
                if (!container.spotifyApiStatusTracker.isAlreadySurfacedGlobally(err) &&
                    !container.spotifyApiStatusTracker.matchesActiveIssueMessage(err.message)
                ) {
                    statusFeedback.value = (err.message ?: "Failed to sync recently played history.") to true
                }
            } finally {
                isSyncing.value = false
            }
        }
    }

    fun startQuickCompare(
        scope: QuickCompareScope = selectedQuickScope.value,
        preserveRunCount: Boolean = false,
    ) {
        viewModelScope.launch {
            awaitPendingDbWrites()
            refreshActiveFatigueContext()
            val tierFilter = scope.tierFilter
            val sameTierOnly = scope.sameTierOnly
            val nowMs = System.currentTimeMillis()
            val loaded = withContext(Dispatchers.IO) {
                val allTracks = container.rankerDao.getAllTracksOnce()
                val recentLogs = container.rankerDao.getComparisonLogsSince(
                    sinceMs = nowMs - PairwiseMatchmaker.COOLDOWN_DAYS_MS,
                )
                allTracks to recentLogs
            }
            val (allTracks, recentLogs) = loaded
            val pool = withContext(Dispatchers.Default) {
                allTracks
                    .distinctBy { it.trackId }
                    .filter { tierFilter == null || it.currentTier == tierFilter }
            }
            val hasValidPair = if (sameTierOnly) {
                pool.groupingBy { it.currentTier }.eachCount().values.any { it >= 2 }
            } else {
                pool.size >= 2
            }
            if (!hasValidPair) {
                statusFeedback.value = "Need at least 2 seeded tracks in the selected tier to start Quick Compare." to true
                return@launch
            }

            quickArenaGeneration += 1L
            val gen = quickArenaGeneration
            quickRefillJob?.cancel()
            quickRefillJob = null
            quickLookahead.clear()
            recentTrackLogsCache.clear()
            burstTrackById.clear()

            if (!preserveRunCount) {
                undoStack.clear()
                runMovers.clear()
            }
            quickSeenPairKeys.clear()
            quickPoolById.clear()
            pool.forEach { quickPoolById[it.trackId] = it }
            quickCooldownKeys.clear()
            quickCooldownKeys.addAll(PairwiseMatchmaker.buildCooldownSet(recentLogs, nowMs))
            quickTrackHistoryNewestFirst.clear()
            recentLogs.take(500).forEach { log ->
                quickTrackHistoryNewestFirst.addLast(log.winnerTrackId to log.loserTrackId)
            }

            val recentPlaysSnapshot = activeRecentPlaysByTrack
            val overplayThreshold = activeOverplayThreshold
            val poolSnapshot = quickPoolById.values.toList()
            val cooldownSnapshot = quickCooldownKeys.toSet()
            val initialHistory = quickTrackHistoryNewestFirst.toList()
            val targetBatchSize = 1 + quickLookahead.targetBufferSize

            val initialBatch = withContext(Dispatchers.Default) {
                generateQuickCompareBatch(
                    pool = poolSnapshot,
                    cooldownPairKeys = cooldownSnapshot,
                    initialSeenPairKeys = emptySet(),
                    initialTrackHistoryNewestFirst = initialHistory,
                    startSlotIndex = 0,
                    count = targetBatchSize,
                    recentPlaysByTrack = recentPlaysSnapshot,
                    overplayThreshold = overplayThreshold,
                    sameTierOnly = sameTierOnly,
                )
            }
            if (gen != quickArenaGeneration) return@launch
            if (initialBatch.isEmpty()) {
                statusFeedback.value = "Could not generate a matchup from your seeded tracks." to true
                return@launch
            }
            initialBatch.forEach { quickSeenPairKeys.add(it.pairKey) }
            nextQuickPreloadSlot = initialBatch.size
            val firstMatch = initialBatch.first()
            quickLookahead.reset(firstMatchup = firstMatch, initialUpcoming = initialBatch.drop(1))
            preloadMatchupsMediaAndLogs(initialBatch, generation = gen)

            val prevComparisons = if (preserveRunCount) arenaState.value.comparisonsInRun else 0
            arenaState.value = ArenaState(
                mode = ActiveRankingMode.QUICK_COMPARE,
                quickCompareScope = scope,
                currentMatchup = firstMatch,
                trackARecentPlays = recentPlaysSnapshot[firstMatch.trackA.trackId] ?: 0,
                trackBRecentPlays = recentPlaysSnapshot[firstMatch.trackB.trackId] ?: 0,
                earFatigueWindowDays = activeEarFatigueWindowDays,
                overplayThreshold = overplayThreshold,
                overplayLossShieldPct = activeLossShieldPct,
                comparisonsInRun = prevComparisons,
                quickCompareRollIndex = 1,
                canUndo = undoStack.isNotEmpty(),
                lastVoteFeedback = if (preserveRunCount) arenaState.value.lastVoteFeedback else null,
                completionSummary = null,
            )
        }
    }

    fun startSessionBurst(sessionId: String) {
        viewModelScope.launch {
            awaitPendingDbWrites()
            refreshActiveFatigueContext()
            val nowMs = System.currentTimeMillis()
            val savedBurst = container.sessionProgressStore.get(sessionId)?.burst
            val loaded = withContext(Dispatchers.IO) {
                val maxBatchTracks = container.settingsStore.current().sessionMaxBatchTracks
                val allTracks = container.rankerDao.getAllTracksOnce()
                val events = container.rankerDao.getPlayEventsForSession(sessionId)
                val recentLogs = container.rankerDao.getComparisonLogsSince(
                    sinceMs = nowMs - PairwiseMatchmaker.COOLDOWN_DAYS_MS,
                )
                val existingDone = container.rankerDao.getSessionById(sessionId)?.comparisonsDone ?: 0
                Quadruple(maxBatchTracks, existingDone, allTracks, events to recentLogs)
            }
            val (maxBatchTracks, existingDone, allTracks, eventLogPair) = loaded
            val (events, recentLogs) = eventLogPair
            if (allTracks.size < 2) {
                statusFeedback.value = "Seed your Elo database in Leaderboard before ranking a session." to true
                return@launch
            }

            val tracksById = withContext(Dispatchers.Default) {
                allTracks.associateBy { it.trackId }
            }
            val resumed = savedBurst?.let {
                withContext(Dispatchers.Default) {
                    SessionProgressStore.rehydrateBurst(saved = it, tracksById = tracksById)
                }
            }
            if (savedBurst != null && resumed == null) {
                container.sessionProgressStore.clearBurstProgress(sessionId)
            }

            val burst: List<PairwiseMatchup>
            val startQueueIndex: Int
            val startComparisonsInRun: Int
            val restoredMovers: Map<String, Pair<String, Double>>
            if (resumed != null) {
                burst = resumed.queue
                startQueueIndex = resumed.queueIndex
                startComparisonsInRun = resumed.comparisonsInRun
                restoredMovers = resumed.runMovers
            } else {
                burst = withContext(Dispatchers.Default) {
                    val sessionTrackIds = events.map { it.trackId }.distinct()
                    val sessionTracks = sessionTrackIds.mapNotNull { tracksById[it] }
                    if (sessionTracks.isEmpty()) {
                        emptyList()
                    } else {
                        val recommendedCount = PairwiseMatchmaker.recommendedSessionBurstCount(
                            sessionTrackCount = sessionTracks.size,
                            maxBurstComparisons = maxBatchTracks,
                        )
                        PairwiseMatchmaker.generateSessionBurst(
                            sessionTracks = sessionTracks,
                            allTracks = allTracks,
                            recentLogs = recentLogs,
                            targetCount = recommendedCount,
                            maxCount = recommendedCount,
                            nowMs = nowMs,
                        )
                    }
                }
                startQueueIndex = 0
                startComparisonsInRun = 0
                restoredMovers = emptyMap()
            }

            if (burst.isEmpty()) {
                statusFeedback.value = "No seeded tracks found in this session." to true
                return@launch
            }

            quickArenaGeneration += 1L
            val gen = quickArenaGeneration
            quickRefillJob?.cancel()
            quickRefillJob = null
            quickLookahead.clear()
            recentTrackLogsCache.clear()
            burstTrackById.clear()
            burst.forEach { m ->
                burstTrackById[m.trackA.trackId] = tracksById[m.trackA.trackId] ?: m.trackA
                burstTrackById[m.trackB.trackId] = tracksById[m.trackB.trackId] ?: m.trackB
            }
            activeSessionComparisonsDone = existingDone
            activeSessionTrackCount = events.map { it.trackId }.distinct().size

            undoStack.clear()
            runMovers.clear()
            runMovers.putAll(restoredMovers)
            val currentMatch = hydrateMatchupFromMap(burst[startQueueIndex], burstTrackById)
            val preloadWindow = burst.subList(
                startQueueIndex,
                minOf(startQueueIndex + 1 + MatchupLookaheadQueue.DEFAULT_BUFFER_SIZE, burst.size),
            )
            preloadMatchupsMediaAndLogs(preloadWindow, generation = gen)
            lockActiveRankingSession(sessionId)

            arenaState.value = ArenaState(
                mode = ActiveRankingMode.SESSION_BURST,
                activeSessionId = sessionId,
                currentMatchup = currentMatch,
                trackARecentPlays = activeRecentPlaysByTrack[currentMatch.trackA.trackId] ?: 0,
                trackBRecentPlays = activeRecentPlaysByTrack[currentMatch.trackB.trackId] ?: 0,
                earFatigueWindowDays = activeEarFatigueWindowDays,
                overplayThreshold = activeOverplayThreshold,
                overplayLossShieldPct = activeLossShieldPct,
                sessionQueue = burst,
                queueIndex = startQueueIndex,
                comparisonsInRun = startComparisonsInRun,
                canUndo = false,
                lastVoteFeedback = null,
                completionSummary = null,
            )
        }
    }

    fun startSessionReorder(sessionId: String) {
        viewModelScope.launch {
            awaitPendingDbWrites()
            refreshActiveFatigueContext()
            val nowMs = System.currentTimeMillis()
            val savedDraft = container.sessionProgressStore.get(sessionId)?.reorderDraft
            val loaded = withContext(Dispatchers.IO) {
                val anchorCount = container.settingsStore.current().orderSessionAnchorCount
                val session = container.rankerDao.getSessionById(sessionId)
                val events = container.rankerDao.getPlayEventsForSession(sessionId)
                val ids = events.map { it.trackId }.distinct()
                val lookupIds = buildSet {
                    addAll(ids)
                    savedDraft?.orderedTrackIds?.let(::addAll)
                    savedDraft?.initialTrackIds?.let(::addAll)
                }.toList()
                val byId = loadTracksByIdsChunked(lookupIds)
                val rawSessionTracks = ids.mapNotNull { byId[it] }
                val logs = container.rankerDao.getComparisonLogsForSession(sessionId)
                val resolvedOrder = com.example.domain.PostSessionReorderEngine.resolveSessionDisplayOrder(
                    sessionTracks = rawSessionTracks,
                    savedOrderedTrackIds = session?.parsedOrderedTrackIds().orEmpty(),
                    sessionLogs = logs,
                )
                val resumedDraft = savedDraft?.let { draft ->
                    SessionProgressStore.rehydrateReorderDraft(
                        saved = draft,
                        expectedSessionTrackIds = resolvedOrder.orderedTracks.mapTo(LinkedHashSet()) { it.trackId },
                        tracksById = byId,
                        expectedIsPostCardFinalize = false,
                    )
                }
                val anchors = if (resumedDraft == null && anchorCount > 0 && resolvedOrder.orderedTracks.size in 3..7) {
                    val allTracks = container.rankerDao.getAllTracksOnce()
                    val recentLogs = container.rankerDao.getComparisonLogsSince(
                        sinceMs = nowMs - PairwiseMatchmaker.COOLDOWN_DAYS_MS,
                    )
                    PairwiseMatchmaker.selectOrderSessionAnchors(
                        sessionTracks = resolvedOrder.orderedTracks,
                        allTracks = allTracks,
                        recentLogs = recentLogs,
                        desiredCount = anchorCount,
                        nowMs = nowMs,
                    )
                } else {
                    emptyList()
                }
                Triple(resolvedOrder, anchors, resumedDraft)
            }
            val (resolvedOrder, anchors, resumedDraft) = loaded
            val sessionTracks = resolvedOrder.orderedTracks

            if (sessionTracks.size !in 3..7) {
                statusFeedback.value = "Ordered list ranking is available for sessions with 3–7 tracks." to true
                return@launch
            }
            if (savedDraft != null && !savedDraft.isPostCardFinalize && resumedDraft == null) {
                container.sessionProgressStore.clearReorderDraft(sessionId)
            }

            val initialTracks: List<TrackEloEntity>
            val draftTracks: List<TrackEloEntity>
            val anchorIds: Set<String>
            if (resumedDraft != null) {
                initialTracks = resumedDraft.initialTracks
                draftTracks = resumedDraft.reorderTracks
                anchorIds = resumedDraft.anchorTrackIds
            } else {
                anchorIds = anchors.mapTo(HashSet(anchors.size)) { it.trackId }
                val combinedTracks = com.example.domain.PostSessionReorderEngine.insertAnchorsPreservingOrder(
                    orderedSessionTracks = sessionTracks,
                    anchors = anchors,
                )
                initialTracks = combinedTracks
                draftTracks = combinedTracks
            }

            undoStack.clear()
            runMovers.clear()
            activeSessionLogs = emptyList()
            activeSessionVoteMap = emptyMap()
            lastReorderUndoRecord = null
            lockActiveRankingSession(sessionId)

            arenaState.value = ArenaState(
                mode = ActiveRankingMode.SESSION_REORDER,
                activeSessionId = sessionId,
                initialReorderTracks = initialTracks,
                reorderTracks = draftTracks,
                reorderAnchorTrackIds = anchorIds,
                reorderOrderSource = resolvedOrder.source,
                isPostCardFinalize = false,
                reorderDraftStats = com.example.domain.PostSessionReorderEngine.analyzeDraft(
                    initialTracks = initialTracks,
                    finalTracks = draftTracks,
                    sessionVotes = emptyMap(),
                    readOnlyAnchorIds = anchorIds,
                ),
                canUndoReorder = false,
                overplayThreshold = activeOverplayThreshold,
                overplayLossShieldPct = activeLossShieldPct,
                completionSummary = null,
            )
        }
    }

    fun startPostSessionReorder(overrideSessionId: String? = null) {
        val sessionId = overrideSessionId ?: arenaState.value.activeSessionId ?: return
        viewModelScope.launch {
            awaitPendingDbWrites()
            refreshActiveFatigueContext()
            val nowMs = System.currentTimeMillis()
            val savedDraft = container.sessionProgressStore.get(sessionId)?.reorderDraft
            val loaded = withContext(Dispatchers.IO) {
                val anchorCount = container.settingsStore.current().orderSessionAnchorCount
                val session = container.rankerDao.getSessionById(sessionId)
                val events = container.rankerDao.getPlayEventsForSession(sessionId)
                val ids = events.map { it.trackId }.distinct()
                val lookupIds = buildSet {
                    addAll(ids)
                    savedDraft?.orderedTrackIds?.let(::addAll)
                    savedDraft?.initialTrackIds?.let(::addAll)
                }.toList()
                val byId = loadTracksByIdsChunked(lookupIds)
                val rawSessionTracks = ids.mapNotNull { byId[it] }
                val logs = container.rankerDao.getComparisonLogsForSession(sessionId)
                val resolvedOrder = com.example.domain.PostSessionReorderEngine.resolveSessionDisplayOrder(
                    sessionTracks = rawSessionTracks,
                    savedOrderedTrackIds = session?.parsedOrderedTrackIds().orEmpty(),
                    sessionLogs = logs,
                )
                val resumedDraft = savedDraft?.let { draft ->
                    SessionProgressStore.rehydrateReorderDraft(
                        saved = draft,
                        expectedSessionTrackIds = resolvedOrder.orderedTracks.mapTo(LinkedHashSet()) { it.trackId },
                        tracksById = byId,
                        expectedIsPostCardFinalize = true,
                    )
                }
                val anchors = if (resumedDraft == null && anchorCount > 0 && resolvedOrder.orderedTracks.size >= 2) {
                    val allTracks = container.rankerDao.getAllTracksOnce()
                    val recentLogs = container.rankerDao.getComparisonLogsSince(
                        sinceMs = nowMs - PairwiseMatchmaker.COOLDOWN_DAYS_MS,
                    )
                    PairwiseMatchmaker.selectOrderSessionAnchors(
                        sessionTracks = resolvedOrder.orderedTracks,
                        allTracks = allTracks,
                        recentLogs = recentLogs,
                        desiredCount = anchorCount,
                        nowMs = nowMs,
                    )
                } else {
                    emptyList()
                }
                Quadruple(resolvedOrder, logs, anchors, resumedDraft)
            }
            val (resolvedOrder, sessionLogs, anchors, resumedDraft) = loaded
            val tracks = resolvedOrder.orderedTracks

            if (tracks.size < 2) {
                statusFeedback.value = "Need at least 2 tracks in this session to reorder." to true
                return@launch
            }
            if (savedDraft != null && savedDraft.isPostCardFinalize && resumedDraft == null) {
                container.sessionProgressStore.clearReorderDraft(sessionId)
            }

            val initialTracks: List<TrackEloEntity>
            val draftTracks: List<TrackEloEntity>
            val anchorIds: Set<String>
            if (resumedDraft != null) {
                initialTracks = resumedDraft.initialTracks
                draftTracks = resumedDraft.reorderTracks
                anchorIds = resumedDraft.anchorTrackIds
            } else {
                anchorIds = anchors.mapTo(HashSet(anchors.size)) { it.trackId }
                val combinedTracks = com.example.domain.PostSessionReorderEngine.insertAnchorsPreservingOrder(
                    orderedSessionTracks = tracks,
                    anchors = anchors,
                )
                initialTracks = combinedTracks
                draftTracks = combinedTracks
            }

            activeSessionLogs = sessionLogs
            activeSessionVoteMap = com.example.domain.PostSessionReorderEngine.buildSessionVoteMap(sessionLogs)
            lastReorderUndoRecord = null
            lockActiveRankingSession(sessionId)

            arenaState.value = ArenaState(
                mode = ActiveRankingMode.SESSION_REORDER,
                activeSessionId = sessionId,
                initialReorderTracks = initialTracks,
                reorderTracks = draftTracks,
                reorderAnchorTrackIds = anchorIds,
                reorderOrderSource = resolvedOrder.source,
                isPostCardFinalize = true,
                reorderDraftStats = com.example.domain.PostSessionReorderEngine.analyzeDraft(
                    initialTracks = initialTracks,
                    finalTracks = draftTracks,
                    sessionVotes = activeSessionVoteMap,
                    readOnlyAnchorIds = anchorIds,
                ),
                canUndoReorder = false,
                overplayThreshold = activeOverplayThreshold,
                overplayLossShieldPct = activeLossShieldPct,
                completionSummary = null,
            )
        }
    }

    fun moveReorderTrack(fromIndex: Int, toIndex: Int) {
        val current = arenaState.value
        if (current.mode != ActiveRankingMode.SESSION_REORDER) return
        val list = current.reorderTracks.toMutableList()
        if (fromIndex !in list.indices || toIndex !in list.indices || fromIndex == toIndex) return
        val moved = list.removeAt(fromIndex)
        list.add(toIndex, moved)
        updateReorderDraft(current, list)
    }

    fun commitReorderDraftMove(snapshot: List<TrackEloEntity>, fromIndex: Int, toIndex: Int) {
        val current = arenaState.value
        if (current.mode != ActiveRankingMode.SESSION_REORDER) return
        val list = snapshot.toMutableList()
        if (fromIndex !in list.indices || toIndex !in list.indices || fromIndex == toIndex) return
        val moved = list.removeAt(fromIndex)
        list.add(toIndex, moved)
        updateReorderDraft(current, list)
    }

    fun resetReorderToElo() {
        val current = arenaState.value
        if (current.mode != ActiveRankingMode.SESSION_REORDER) return
        updateReorderDraft(current, current.initialReorderTracks)
    }

    private fun updateReorderDraft(current: ArenaState, updatedList: List<TrackEloEntity>) {
        val stats = com.example.domain.PostSessionReorderEngine.analyzeDraft(
            initialTracks = current.initialReorderTracks,
            finalTracks = updatedList,
            sessionVotes = if (current.isPostCardFinalize) activeSessionVoteMap else emptyMap(),
            readOnlyAnchorIds = current.reorderAnchorTrackIds,
        )
        arenaState.value = current.copy(
            reorderTracks = updatedList,
            reorderDraftStats = stats,
        )
        val sessionId = current.activeSessionId ?: return
        val orderedIds = updatedList.map { it.trackId }
        val initialIds = current.initialReorderTracks.map { it.trackId }
        val anchorIds = current.reorderAnchorTrackIds
        val isPostFinalize = current.isPostCardFinalize
        viewModelScope.launch {
            container.sessionProgressStore.saveReorderDraft(
                sessionId = sessionId,
                orderedTrackIds = orderedIds,
                initialTrackIds = initialIds,
                anchorTrackIds = anchorIds,
                isPostCardFinalize = isPostFinalize,
            )
        }
    }

    fun submitSessionReorder() {
        val current = arenaState.value
        val sessionId = current.activeSessionId ?: return
        if (current.mode != ActiveRankingMode.SESSION_REORDER || current.reorderTracks.size < 2) return

        val nonAnchorOrderedIds = RankingSessionEntity.encodeOrderedTrackIds(
            current.reorderTracks
                .filter { it.trackId !in current.reorderAnchorTrackIds }
                .map { it.trackId },
        )

        container.leaderboardRefreshTracker.recordExternalAction()
        viewModelScope.launch {
            if (current.isPostCardFinalize) {
                val existingSession = withContext(Dispatchers.IO) {
                    container.rankerDao.getSessionById(sessionId)
                }
                val existingDone = existingSession?.comparisonsDone ?: 0
                val previousOrderedTrackIds = existingSession?.orderedTrackIds
                val result = withContext(Dispatchers.Default) {
                    com.example.domain.PostSessionReorderEngine.evaluatePostSessionOrder(
                        initialTracks = current.initialReorderTracks,
                        finalTracks = current.reorderTracks,
                        sessionId = sessionId,
                        sessionLogs = activeSessionLogs,
                        recentPlaysByTrack = activeRecentPlaysByTrack,
                        overplayThreshold = activeOverplayThreshold,
                        overplayLossShieldPct = activeLossShieldPct,
                        readOnlyAnchorIds = current.reorderAnchorTrackIds,
                    )
                }

                if (result.logs.isEmpty() && result.updatedTracks.isEmpty()) {
                    if (nonAnchorOrderedIds != previousOrderedTrackIds) {
                        withContext(Dispatchers.IO) {
                            container.rankerDao.updateSessionOrderedTrackIds(
                                sessionId = sessionId,
                                orderedTrackIds = nonAnchorOrderedIds,
                            )
                        }
                    }
                    container.sessionProgressStore.clearReorderDraft(sessionId)
                    arenaState.value = current.copy(
                        completionSummary = ArenaCompletionSummary(
                            modeLabel = "Session Order Kept",
                            comparisonsDone = 0,
                            topMoverTitle = null,
                            topMoverDelta = null,
                            detailNote = if (result.stats.agreedSkippedCount > 0) {
                                "${result.stats.agreedSkippedCount} repeated card ${if (result.stats.agreedSkippedCount == 1) "vote" else "votes"} skipped (no double-counting)"
                            } else if (current.reorderOrderSource == com.example.domain.SessionOrderSource.CURRENT_ELO) {
                                "No changes from the Elo-sorted list"
                            } else {
                                "No changes from the session's starting order"
                            },
                        ),
                        canUndoReorder = false,
                    )
                    return@launch
                }

                val newComparisonsDone = existingDone + result.logs.size
                val insertedIds = withContext(Dispatchers.IO) {
                    val ids = container.rankerDao.applySessionReorderCommit(
                        updatedTracks = result.updatedTracks,
                        logs = result.logs,
                        sessionId = sessionId,
                        comparisonsDone = newComparisonsDone,
                        orderedTrackIds = nonAnchorOrderedIds,
                    )
                    container.calibrationRecorder.recordSongBatch(
                        previousTracksById = result.previousTracks.associateBy { it.trackId },
                        logs = result.logs,
                        insertedLogIds = ids,
                        interactionMode = com.example.data.db.CalibrationMatchupSnapshotEntity.MODE_SESSION_RANK,
                    )
                    ids
                }
                container.sessionProgressStore.clearReorderDraft(sessionId)

                lastReorderUndoRecord = ReorderUndoRecord(
                    sessionId = sessionId,
                    previousTracks = result.previousTracks,
                    insertedLogIds = insertedIds,
                    previousComparisonsDone = existingDone,
                    previousOrderedTrackIds = previousOrderedTrackIds,
                )

                val topEntry = result.deltasByTrackId.maxByOrNull { abs(it.value) }
                val topTrack = result.updatedTracks.firstOrNull { it.trackId == topEntry?.key }
                val parts = buildList {
                    if (result.stats.freshSwapsCount > 0) add("${result.stats.freshSwapsCount} new")
                    if (result.stats.reversedCardFlipsCount > 0) add("${result.stats.reversedCardFlipsCount} flipped")
                    if (result.stats.tieBrokenCount > 0) add("${result.stats.tieBrokenCount} tie-break")
                    if (result.stats.agreedSkippedCount > 0) add("${result.stats.agreedSkippedCount} repeated skipped")
                }

                arenaState.value = current.copy(
                    canUndoReorder = true,
                    completionSummary = ArenaCompletionSummary(
                        modeLabel = "Session Order Applied",
                        comparisonsDone = result.logs.size,
                        topMoverTitle = topTrack?.title,
                        topMoverDelta = topEntry?.value,
                        detailNote = parts.joinToString(" · ").takeIf { it.isNotBlank() },
                    ),
                )
            } else {
                val nowMs = System.currentTimeMillis()
                val recentFormsByTrackId = withContext(Dispatchers.IO) {
                    current.reorderTracks
                        .filter { it.trackId !in current.reorderAnchorTrackIds }
                        .associate { track ->
                            val logsForTrack = container.rankerDao.getRecentComparisonLogsForTrack(
                                trackId = track.trackId,
                                limit = com.example.domain.TrackFormCalculator.RECENT_FORM_WINDOW,
                            )
                            track.trackId to com.example.domain.TrackFormCalculator.fromLogs(
                                track = track,
                                logsForTrack = logsForTrack,
                                nowMs = nowMs,
                            )
                        }
                }
                val result = EloMath.evaluateOrderedList(
                    orderedTracks = current.reorderTracks,
                    sessionId = sessionId,
                    nowMs = nowMs,
                    recentPlaysByTrack = activeRecentPlaysByTrack,
                    overplayThreshold = activeOverplayThreshold,
                    overplayLossShieldPct = activeLossShieldPct,
                    recentFormsByTrackId = recentFormsByTrackId,
                    readOnlyAnchorIds = current.reorderAnchorTrackIds,
                )
                withContext(Dispatchers.IO) {
                    container.rankerDao.applyBatchRanking(
                        updatedTracks = result.updatedTracks,
                        logs = result.logs,
                        sessionId = sessionId,
                        comparisonsDone = result.logs.size,
                        orderedTrackIds = nonAnchorOrderedIds,
                    )
                    container.calibrationRecorder.recordSongBatch(
                        previousTracksById = current.reorderTracks.associateBy { it.trackId },
                        logs = result.logs,
                        interactionMode = com.example.data.db.CalibrationMatchupSnapshotEntity.MODE_SESSION_RANK,
                        nowMs = nowMs,
                    )
                }
                container.sessionProgressStore.clearSession(sessionId)

                val topEntry = result.deltasByTrackId.maxByOrNull { abs(it.value) }
                val topTrack = result.updatedTracks.firstOrNull { it.trackId == topEntry?.key }

                arenaState.value = current.copy(
                    canUndoReorder = false,
                    completionSummary = ArenaCompletionSummary(
                        modeLabel = "Ordered Session Ranked",
                        comparisonsDone = result.logs.size,
                        topMoverTitle = topTrack?.title,
                        topMoverDelta = topEntry?.value,
                    ),
                )
            }
        }
    }

    fun undoLastSessionReorder() {
        val record = lastReorderUndoRecord ?: return
        val current = arenaState.value
        container.leaderboardRefreshTracker.recordExternalAction()
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                container.rankerDao.undoSessionReorderCommit(
                    previousTracks = record.previousTracks,
                    insertedLogIds = record.insertedLogIds,
                    sessionId = record.sessionId,
                    previousComparisonsDone = record.previousComparisonsDone,
                    previousOrderedTrackIds = record.previousOrderedTrackIds,
                )
                container.calibrationRecorder.deleteByLinkedLogIds(
                    domain = com.example.data.db.CalibrationMatchupSnapshotEntity.DOMAIN_SONG,
                    logIds = record.insertedLogIds,
                )
            }
            lastReorderUndoRecord = null
            statusFeedback.value = "Session order changes undone." to false
            // Return cleanly to the editable draft with previous tracks restored
            val restoredById = record.previousTracks.associateBy { it.trackId }
            val restoredDraft = current.reorderTracks.map { restoredById[it.trackId] ?: it }
            val restoredInitial = current.initialReorderTracks.map { restoredById[it.trackId] ?: it }
            arenaState.value = current.copy(
                initialReorderTracks = restoredInitial,
                reorderTracks = restoredDraft,
                canUndoReorder = false,
                completionSummary = null,
                reorderDraftStats = com.example.domain.PostSessionReorderEngine.analyzeDraft(
                    initialTracks = restoredInitial,
                    finalTracks = restoredDraft,
                    sessionVotes = if (current.isPostCardFinalize) activeSessionVoteMap else emptyMap(),
                    readOnlyAnchorIds = current.reorderAnchorTrackIds,
                ),
            )
            container.sessionProgressStore.saveReorderDraft(
                sessionId = record.sessionId,
                orderedTrackIds = restoredDraft.map { it.trackId },
                initialTrackIds = restoredInitial.map { it.trackId },
                anchorTrackIds = current.reorderAnchorTrackIds,
                isPostCardFinalize = current.isPostCardFinalize,
            )
        }
    }

    fun dismissSession(sessionId: String) {
        container.leaderboardRefreshTracker.recordExternalAction()
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                val existing = container.rankerDao.getSessionById(sessionId) ?: return@withContext
                container.rankerDao.updateSessionProgress(
                    sessionId = sessionId,
                    status = RankingSessionEntity.STATUS_DISMISSED,
                    comparisonsDone = existing.comparisonsDone,
                )
            }
            container.sessionProgressStore.clearSession(sessionId)
            if (arenaState.value.activeSessionId == sessionId) {
                unlockActiveRankingSession()
            }
            statusFeedback.value = "Session dismissed." to false
        }
    }

    fun openPastSessionDetail(sessionId: String) {
        viewModelScope.launch {
            awaitPendingDbWrites()
            val detail = withContext(Dispatchers.IO) {
                val session = container.rankerDao.getSessionById(sessionId) ?: return@withContext null
                val events = container.rankerDao.getPlayEventsForSession(sessionId)
                val ids = events.map { it.trackId }.distinct()
                val byId = loadTracksByIdsChunked(ids)
                val rawTracks = ids.mapNotNull { byId[it] }
                val logs = container.rankerDao.getComparisonLogsForSession(sessionId)
                val resolved = com.example.domain.PostSessionReorderEngine.resolveSessionDisplayOrder(
                    sessionTracks = rawTracks,
                    savedOrderedTrackIds = session.parsedOrderedTrackIds(),
                    sessionLogs = logs,
                )
                val eloDeltas = computeSessionEloDeltas(logs)
                PastSessionDetail(
                    session = session,
                    tracks = resolved.orderedTracks,
                    eloDeltaByTrackId = eloDeltas,
                    orderSource = resolved.source,
                )
            }
            selectedPastSessionDetail.value = detail
        }
    }

    fun dismissPastSessionDetail() {
        selectedPastSessionDetail.value = null
    }

    fun orderPastSession(sessionId: String) {
        selectedPastSessionDetail.value = null
        startPostSessionReorder(overrideSessionId = sessionId)
    }

    fun rerankPastSessionCards(sessionId: String) {
        selectedPastSessionDetail.value = null
        startSessionBurst(sessionId)
    }

    fun restoreDismissedSession(sessionId: String) {
        selectedPastSessionDetail.value = null
        container.leaderboardRefreshTracker.recordExternalAction()
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                val existing = container.rankerDao.getSessionById(sessionId) ?: return@withContext
                container.rankerDao.updateSessionProgress(
                    sessionId = sessionId,
                    status = RankingSessionEntity.STATUS_PENDING,
                    comparisonsDone = existing.comparisonsDone,
                )
            }
            statusFeedback.value = "Session restored to active queue." to false
        }
    }

    fun deletePastSession(sessionId: String) {
        selectedPastSessionDetail.value = null
        container.leaderboardRefreshTracker.recordExternalAction()
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                container.rankerDao.deleteSessionsByIds(listOf(sessionId))
            }
            container.sessionProgressStore.clearSession(sessionId)
            statusFeedback.value = "Session removed from history." to false
        }
    }

    fun recordComparison(outcome: ComparisonOutcome) {
        val current = arenaState.value
        val matchup = current.currentMatchup ?: return
        if (current.completionSummary != null) return
        container.snippetAudioPlayer.stop()
        container.leaderboardRefreshTracker.recordExternalAction()

        val isSessionBurst = current.mode == ActiveRankingMode.SESSION_BURST
        val nextComparisonsInRun = current.comparisonsInRun + 1
        val nextQueueIdx = current.queueIndex + 1
        val completedSession = isSessionBurst && nextQueueIdx >= current.sessionQueue.size

        val activeMap = if (isSessionBurst) burstTrackById else quickPoolById
        val freshA = activeMap[matchup.trackA.trackId] ?: matchup.trackA
        val freshB = activeMap[matchup.trackB.trackId] ?: matchup.trackB

        val nowMs = System.currentTimeMillis()
        val recentPlaysA = activeRecentPlaysByTrack[freshA.trackId] ?: 0
        val recentPlaysB = activeRecentPlaysByTrack[freshB.trackId] ?: 0
        val threshold = activeOverplayThreshold
        val shieldPct = activeLossShieldPct

        val prevLogsA = recentTrackLogsCache[freshA.trackId].orEmpty()
        val prevLogsB = recentTrackLogsCache[freshB.trackId].orEmpty()
        val recentFormA = com.example.domain.TrackFormCalculator.fromLogs(
            track = freshA,
            logsForTrack = prevLogsA,
            nowMs = nowMs,
        )
        val recentFormB = com.example.domain.TrackFormCalculator.fromLogs(
            track = freshB,
            logsForTrack = prevLogsB,
            nowMs = nowMs,
        )

        val eval = EloMath.evaluateMatchup(
            trackA = freshA,
            trackB = freshB,
            outcome = outcome,
            sessionId = current.activeSessionId,
            nowMs = nowMs,
            recentPlaysA = recentPlaysA,
            recentPlaysB = recentPlaysB,
            overplayThreshold = threshold,
            overplayLossShieldPct = shieldPct,
            recentFormA = recentFormA,
            recentFormB = recentFormB,
        )

        val previousComparisonsDone = if (isSessionBurst && current.activeSessionId != null) {
            activeSessionComparisonsDone
        } else {
            null
        }
        val newSessionDone = previousComparisonsDone?.plus(1)
        if (newSessionDone != null) {
            activeSessionComparisonsDone = newSessionDone
        }

        val undoRecord = UndoRecord(
            logId = 0L,
            previousTrackA = freshA,
            previousTrackB = freshB,
            previousLogsA = prevLogsA,
            previousLogsB = prevLogsB,
            matchup = matchup.copy(trackA = freshA, trackB = freshB),
            sessionId = current.activeSessionId,
            previousComparisonsDone = previousComparisonsDone,
            previousQueueIndex = current.queueIndex,
            deltaA = eval.deltaA,
            deltaB = eval.deltaB,
        )
        undoStack.addLast(undoRecord)
        if (undoStack.size > 20) undoStack.removeFirst()

        // Update cached in-memory tracks, form logs, cooldowns & recency immediately
        recentTrackLogsCache[freshA.trackId] = (listOf(eval.log) + prevLogsA)
            .take(com.example.domain.TrackFormCalculator.RECENT_FORM_WINDOW)
        recentTrackLogsCache[freshB.trackId] = (listOf(eval.log) + prevLogsB)
            .take(com.example.domain.TrackFormCalculator.RECENT_FORM_WINDOW)

        if (isSessionBurst) {
            burstTrackById[freshA.trackId] = eval.updatedTrackA
            burstTrackById[freshB.trackId] = eval.updatedTrackB
        } else {
            if (freshA.trackId in quickPoolById) quickPoolById[freshA.trackId] = eval.updatedTrackA
            if (freshB.trackId in quickPoolById) quickPoolById[freshB.trackId] = eval.updatedTrackB
            quickCooldownKeys.add(matchup.pairKey)
            quickTrackHistoryNewestFirst.addFirst(freshA.trackId to freshB.trackId)
            while (quickTrackHistoryNewestFirst.size > 500) {
                quickTrackHistoryNewestFirst.removeLast()
            }
        }

        runMovers[freshA.trackId] = freshA.title to ((runMovers[freshA.trackId]?.second ?: 0.0) + eval.deltaA)
        runMovers[freshB.trackId] = freshB.title to ((runMovers[freshB.trackId]?.second ?: 0.0) + eval.deltaB)

        val feedback = LastVoteFeedback(
            trackATitle = freshA.title,
            deltaA = eval.deltaA,
            trackBTitle = freshB.title,
            deltaB = eval.deltaB,
            isTie = outcome == ComparisonOutcome.TIE,
            trackALossShielded = eval.trackALossShielded,
            trackBLossShielded = eval.trackBLossShielded,
        )

        // Persist asynchronously in strict FIFO order so the next card renders with zero wait
        val sessionIdForDb = current.activeSessionId
        val interactionModeForCal = if (isSessionBurst) {
            com.example.data.db.CalibrationMatchupSnapshotEntity.MODE_SESSION_RANK
        } else {
            com.example.data.db.CalibrationMatchupSnapshotEntity.MODE_QUICK_COMPARE
        }
        enqueueDbWrite {
            val insertedLogId = container.rankerDao.applyComparison(
                updatedTrackA = eval.updatedTrackA,
                updatedTrackB = eval.updatedTrackB,
                log = eval.log,
                sessionId = sessionIdForDb,
                sessionComparisonsDone = newSessionDone,
                markSessionCompleted = completedSession,
            )
            undoRecord.logId = insertedLogId
            container.calibrationRecorder.recordSongMatchup(
                trackA = freshA,
                trackB = freshB,
                outcome = outcome,
                interactionMode = interactionModeForCal,
                kFactor = eval.log.kFactor,
                eloDeltaA = eval.deltaA,
                eloDeltaB = eval.deltaB,
                linkedLogId = insertedLogId,
                formA = recentFormA,
                formB = recentFormB,
                nowMs = nowMs,
            )
        }

        if (isSessionBurst) {
            if (completedSession) {
                val sid = current.activeSessionId
                if (sid != null) {
                    viewModelScope.launch {
                        container.sessionProgressStore.clearBurstProgress(sid)
                    }
                }
                val top = runMovers.values.maxByOrNull { abs(it.second) }
                val sessionTrackCount = activeSessionTrackCount
                arenaState.value = current.copy(
                    currentMatchup = null,
                    trackARecentPlays = 0,
                    trackBRecentPlays = 0,
                    queueIndex = nextQueueIdx,
                    comparisonsInRun = nextComparisonsInRun,
                    canUndo = undoStack.isNotEmpty(),
                    lastVoteFeedback = feedback,
                    completionSummary = ArenaCompletionSummary(
                        modeLabel = "Listening Session Ranked",
                        comparisonsDone = nextComparisonsInRun,
                        topMoverTitle = top?.first,
                        topMoverDelta = top?.second,
                        canOrderSessionList = sessionTrackCount >= 2,
                        sessionTrackCount = sessionTrackCount,
                    ),
                )
            } else {
                val sid = current.activeSessionId
                val queueSnapshot = current.sessionQueue
                val moversSnapshot = runMovers.mapValues { it.value.second }
                if (sid != null) {
                    viewModelScope.launch {
                        container.sessionProgressStore.saveBurstProgress(
                            sessionId = sid,
                            queue = queueSnapshot,
                            queueIndex = nextQueueIdx,
                            comparisonsInRun = nextComparisonsInRun,
                            runMoversDeltaByTrackId = moversSnapshot,
                        )
                    }
                }
                val hydratedNext = hydrateMatchupFromMap(queueSnapshot[nextQueueIdx], burstTrackById)
                val preloadWindow = queueSnapshot.subList(
                    nextQueueIdx,
                    minOf(nextQueueIdx + 1 + MatchupLookaheadQueue.DEFAULT_BUFFER_SIZE, queueSnapshot.size),
                )
                preloadMatchupsMediaAndLogs(preloadWindow, generation = quickArenaGeneration)
                arenaState.value = current.copy(
                    currentMatchup = hydratedNext,
                    trackARecentPlays = activeRecentPlaysByTrack[hydratedNext.trackA.trackId] ?: 0,
                    trackBRecentPlays = activeRecentPlaysByTrack[hydratedNext.trackB.trackId] ?: 0,
                    queueIndex = nextQueueIdx,
                    comparisonsInRun = nextComparisonsInRun,
                    canUndo = undoStack.isNotEmpty(),
                    lastVoteFeedback = feedback,
                )
            }
        } else {
            // Quick Compare — pop immediately from preloaded lookahead queue so card swap is instant
            quickLookahead.transformAll { hydrateMatchupFromMap(it, quickPoolById) }
            val nextQuick = quickLookahead.advance()
            val recentPlaysSnapshot = activeRecentPlaysByTrack
            arenaState.value = current.copy(
                currentMatchup = nextQuick,
                trackARecentPlays = nextQuick?.let { recentPlaysSnapshot[it.trackA.trackId] ?: 0 } ?: 0,
                trackBRecentPlays = nextQuick?.let { recentPlaysSnapshot[it.trackB.trackId] ?: 0 } ?: 0,
                comparisonsInRun = nextComparisonsInRun,
                quickCompareRollIndex = current.quickCompareRollIndex + 1,
                canUndo = undoStack.isNotEmpty(),
                lastVoteFeedback = feedback,
            )
            if (nextQuick != null) {
                preloadMatchupsMediaAndLogs(listOf(nextQuick) + quickLookahead.peekUpcoming(), generation = quickArenaGeneration)
            }
            scheduleQuickLookaheadRefill()
        }
    }

    fun skipCurrentMatchup() {
        val current = arenaState.value
        val skippedMatchup = current.currentMatchup ?: return
        if (current.completionSummary != null) return
        container.snippetAudioPlayer.stop()

        if (current.mode == ActiveRankingMode.SESSION_BURST) {
            val nextIdx = current.queueIndex + 1
            if (nextIdx >= current.sessionQueue.size) {
                val sid = current.activeSessionId
                if (sid != null && current.comparisonsInRun > 0) {
                    val doneSnapshot = activeSessionComparisonsDone.coerceAtLeast(current.comparisonsInRun)
                    enqueueDbWrite {
                        val existing = container.rankerDao.getSessionById(sid)
                        container.rankerDao.updateSessionProgress(
                            sessionId = sid,
                            status = RankingSessionEntity.STATUS_COMPLETED,
                            comparisonsDone = existing?.comparisonsDone ?: doneSnapshot,
                        )
                        container.rankerDao.markSessionEventsRanked(sid)
                    }
                }
                if (sid != null) {
                    viewModelScope.launch {
                        container.sessionProgressStore.clearBurstProgress(sid)
                    }
                }
                val top = runMovers.values.maxByOrNull { abs(it.second) }
                arenaState.value = current.copy(
                    currentMatchup = null,
                    trackARecentPlays = 0,
                    trackBRecentPlays = 0,
                    queueIndex = nextIdx,
                    completionSummary = ArenaCompletionSummary(
                        modeLabel = "Listening Session Complete",
                        comparisonsDone = current.comparisonsInRun,
                        topMoverTitle = top?.first,
                        topMoverDelta = top?.second,
                    ),
                )
            } else {
                val sid = current.activeSessionId
                val queueSnapshot = current.sessionQueue
                val moversSnapshot = runMovers.mapValues { it.value.second }
                if (sid != null) {
                    viewModelScope.launch {
                        container.sessionProgressStore.saveBurstProgress(
                            sessionId = sid,
                            queue = queueSnapshot,
                            queueIndex = nextIdx,
                            comparisonsInRun = current.comparisonsInRun,
                            runMoversDeltaByTrackId = moversSnapshot,
                        )
                    }
                }
                val hydratedNext = hydrateMatchupFromMap(queueSnapshot[nextIdx], burstTrackById)
                val preloadWindow = queueSnapshot.subList(
                    nextIdx,
                    minOf(nextIdx + 1 + MatchupLookaheadQueue.DEFAULT_BUFFER_SIZE, queueSnapshot.size),
                )
                preloadMatchupsMediaAndLogs(preloadWindow, generation = quickArenaGeneration)
                arenaState.value = current.copy(
                    currentMatchup = hydratedNext,
                    trackARecentPlays = activeRecentPlaysByTrack[hydratedNext.trackA.trackId] ?: 0,
                    trackBRecentPlays = activeRecentPlaysByTrack[hydratedNext.trackB.trackId] ?: 0,
                    queueIndex = nextIdx,
                )
            }
        } else if (current.mode == ActiveRankingMode.QUICK_COMPARE) {
            quickTrackHistoryNewestFirst.addFirst(skippedMatchup.trackA.trackId to skippedMatchup.trackB.trackId)
            while (quickTrackHistoryNewestFirst.size > 500) {
                quickTrackHistoryNewestFirst.removeLast()
            }
            quickLookahead.transformAll { hydrateMatchupFromMap(it, quickPoolById) }
            val nextQuick = quickLookahead.advance()
            val recentPlaysSnapshot = activeRecentPlaysByTrack
            arenaState.value = current.copy(
                currentMatchup = nextQuick,
                trackARecentPlays = nextQuick?.let { recentPlaysSnapshot[it.trackA.trackId] ?: 0 } ?: 0,
                trackBRecentPlays = nextQuick?.let { recentPlaysSnapshot[it.trackB.trackId] ?: 0 } ?: 0,
                quickCompareRollIndex = current.quickCompareRollIndex + 1,
            )
            if (nextQuick != null) {
                preloadMatchupsMediaAndLogs(listOf(nextQuick) + quickLookahead.peekUpcoming(), generation = quickArenaGeneration)
            }
            scheduleQuickLookaheadRefill()
        }
    }

    fun undoLastComparison() {
        val last = undoStack.removeLastOrNull() ?: return
        val current = arenaState.value
        container.snippetAudioPlayer.stop()
        container.leaderboardRefreshTracker.recordExternalAction()

        // Restore cached form logs & in-memory Elo immediately
        recentTrackLogsCache[last.previousTrackA.trackId] = last.previousLogsA
        recentTrackLogsCache[last.previousTrackB.trackId] = last.previousLogsB

        if (current.mode == ActiveRankingMode.QUICK_COMPARE) {
            if (last.previousTrackA.trackId in quickPoolById) {
                quickPoolById[last.previousTrackA.trackId] = last.previousTrackA
            }
            if (last.previousTrackB.trackId in quickPoolById) {
                quickPoolById[last.previousTrackB.trackId] = last.previousTrackB
            }
            quickCooldownKeys.remove(last.matchup.pairKey)
            val latestHistory = quickTrackHistoryNewestFirst.firstOrNull()
            if (latestHistory != null &&
                PairwiseMatchmaker.canonicalPairKey(latestHistory.first, latestHistory.second) == last.matchup.pairKey
            ) {
                quickTrackHistoryNewestFirst.removeFirst()
            }
            // Push the displaced current card back to the front of the lookahead queue so
            // re-selecting on the undone card advances to the exact same next matchup.
            quickLookahead.undoTo(last.matchup)
            quickLookahead.transformAll { hydrateMatchupFromMap(it, quickPoolById) }
        } else if (current.mode == ActiveRankingMode.SESSION_BURST) {
            burstTrackById[last.previousTrackA.trackId] = last.previousTrackA
            burstTrackById[last.previousTrackB.trackId] = last.previousTrackB
            if (last.previousComparisonsDone != null) {
                activeSessionComparisonsDone = last.previousComparisonsDone
            }
        }

        val updatedDeltaA = (runMovers[last.previousTrackA.trackId]?.second ?: 0.0) - last.deltaA
        if (abs(updatedDeltaA) < 1e-6) {
            runMovers.remove(last.previousTrackA.trackId)
        } else {
            runMovers[last.previousTrackA.trackId] = last.previousTrackA.title to updatedDeltaA
        }
        val updatedDeltaB = (runMovers[last.previousTrackB.trackId]?.second ?: 0.0) - last.deltaB
        if (abs(updatedDeltaB) < 1e-6) {
            runMovers.remove(last.previousTrackB.trackId)
        } else {
            runMovers[last.previousTrackB.trackId] = last.previousTrackB.title to updatedDeltaB
        }

        val revertedComparisonsInRun = (current.comparisonsInRun - 1).coerceAtLeast(0)
        if (current.mode == ActiveRankingMode.SESSION_BURST && last.sessionId != null) {
            val sid = last.sessionId
            val queueSnapshot = current.sessionQueue
            val moversSnapshot = runMovers.mapValues { it.value.second }
            viewModelScope.launch {
                container.sessionProgressStore.saveBurstProgress(
                    sessionId = sid,
                    queue = queueSnapshot,
                    queueIndex = last.previousQueueIndex,
                    comparisonsInRun = revertedComparisonsInRun,
                    runMoversDeltaByTrackId = moversSnapshot,
                )
            }
        }

        arenaState.value = current.copy(
            currentMatchup = last.matchup,
            trackARecentPlays = activeRecentPlaysByTrack[last.matchup.trackA.trackId] ?: 0,
            trackBRecentPlays = activeRecentPlaysByTrack[last.matchup.trackB.trackId] ?: 0,
            queueIndex = last.previousQueueIndex,
            comparisonsInRun = revertedComparisonsInRun,
            canUndo = undoStack.isNotEmpty(),
            lastVoteFeedback = null,
            completionSummary = null,
        )

        // Strict FIFO channel guarantees the earlier applyComparison populated last.logId first
        enqueueDbWrite {
            container.rankerDao.undoComparison(
                restoredTrackA = last.previousTrackA,
                restoredTrackB = last.previousTrackB,
                logId = last.logId,
                sessionId = last.sessionId,
                revertedComparisonsDone = last.previousComparisonsDone,
            )
            container.calibrationRecorder.deleteByLinkedLogIds(
                domain = com.example.data.db.CalibrationMatchupSnapshotEntity.DOMAIN_SONG,
                logIds = listOf(last.logId),
            )
        }
    }

    fun exitArena() {
        container.snippetAudioPlayer.stop()
        quickArenaGeneration += 1L
        quickRefillJob?.cancel()
        quickRefillJob = null
        quickLookahead.clear()
        recentTrackLogsCache.clear()
        burstTrackById.clear()
        nextQuickPreloadSlot = 0
        activeSessionComparisonsDone = 0
        activeSessionTrackCount = 0
        undoStack.clear()
        quickSeenPairKeys.clear()
        runMovers.clear()
        quickPoolById.clear()
        quickCooldownKeys.clear()
        quickTrackHistoryNewestFirst.clear()
        activeRecentPlaysByTrack = emptyMap()
        activeSessionLogs = emptyList()
        activeSessionVoteMap = emptyMap()
        lastReorderUndoRecord = null
        unlockActiveRankingSession()
        arenaState.value = ArenaState()
    }

    private fun scheduleQuickLookaheadRefill() {
        val current = arenaState.value
        if (current.mode != ActiveRankingMode.QUICK_COMPARE) return
        val needsCurrent = current.currentMatchup == null
        val needed = (quickLookahead.targetBufferSize - quickLookahead.bufferedCount) +
            if (needsCurrent) 1 else 0
        if (needed <= 0) return

        val gen = quickArenaGeneration
        val scope = current.quickCompareScope
        val poolSnapshot = quickPoolById.values.toList()
        val cooldownSnapshot = quickCooldownKeys.toSet()
        val seenSnapshot = quickSeenPairKeys.toSet()
        val recentPlaysSnapshot = activeRecentPlaysByTrack
        val threshold = activeOverplayThreshold
        val startSlot = nextQuickPreloadSlot
        // Include already-queued matchups at the front of recency history so newly generated
        // lookahead cards don't immediately repeat a track already sitting in the buffer.
        val combinedHistory = ArrayDeque<Pair<String, String>>()
        quickLookahead.snapshotAll().asReversed().forEach { queued ->
            combinedHistory.addLast(queued.trackA.trackId to queued.trackB.trackId)
        }
        quickTrackHistoryNewestFirst.forEach { combinedHistory.addLast(it) }
        val historyList = combinedHistory.toList()

        quickRefillJob?.cancel()
        quickRefillJob = viewModelScope.launch {
            val generated = withContext(Dispatchers.Default) {
                generateQuickCompareBatch(
                    pool = poolSnapshot,
                    cooldownPairKeys = cooldownSnapshot,
                    initialSeenPairKeys = seenSnapshot,
                    initialTrackHistoryNewestFirst = historyList,
                    startSlotIndex = startSlot,
                    count = needed,
                    recentPlaysByTrack = recentPlaysSnapshot,
                    overplayThreshold = threshold,
                    sameTierOnly = scope.sameTierOnly,
                )
            }
            if (gen != quickArenaGeneration || arenaState.value.mode != ActiveRankingMode.QUICK_COMPARE) {
                return@launch
            }
            if (generated.isEmpty()) return@launch
            val hydrated = generated.map { hydrateMatchupFromMap(it, quickPoolById) }
            hydrated.forEach { quickSeenPairKeys.add(it.pairKey) }
            nextQuickPreloadSlot += hydrated.size
            quickLookahead.enqueueUpcoming(hydrated)
            preloadMatchupsMediaAndLogs(hydrated, generation = gen)

            if (arenaState.value.currentMatchup == null) {
                val nextQuick = quickLookahead.advance()
                if (nextQuick != null) {
                    arenaState.value = arenaState.value.copy(
                        currentMatchup = nextQuick,
                        trackARecentPlays = activeRecentPlaysByTrack[nextQuick.trackA.trackId] ?: 0,
                        trackBRecentPlays = activeRecentPlaysByTrack[nextQuick.trackB.trackId] ?: 0,
                    )
                }
            }
        }
    }

    private fun generateQuickCompareBatch(
        pool: List<TrackEloEntity>,
        cooldownPairKeys: Set<String>,
        initialSeenPairKeys: Set<String>,
        initialTrackHistoryNewestFirst: List<Pair<String, String>>,
        startSlotIndex: Int,
        count: Int,
        recentPlaysByTrack: Map<String, Int>,
        overplayThreshold: Int,
        sameTierOnly: Boolean,
    ): List<PairwiseMatchup> {
        if (pool.size < 2 || count <= 0) return emptyList()
        val seen = initialSeenPairKeys.toMutableSet()
        val history = ArrayDeque(initialTrackHistoryNewestFirst)
        val result = ArrayList<PairwiseMatchup>(count)
        for (offset in 0 until count) {
            val recencyMap = PairwiseMatchmaker.buildTrackRecencyMapFromHistory(history.toList())
            val pick = PairwiseMatchmaker.pickNextQuickCompareFromPool(
                pool = pool,
                cooldownPairKeys = cooldownPairKeys,
                sessionSeenPairKeys = seen,
                slotIndex = startSlotIndex + offset,
                recentPlaysByTrack = recentPlaysByTrack,
                overplayThreshold = overplayThreshold,
                sameTierOnly = sameTierOnly,
                trackRecency = recencyMap,
            ) ?: break
            result.add(pick)
            seen.add(pick.pairKey)
            history.addFirst(pick.trackA.trackId to pick.trackB.trackId)
            while (history.size > 500) {
                history.removeLast()
            }
        }
        return result
    }

    private fun preloadMatchupsMediaAndLogs(
        matchups: List<PairwiseMatchup>,
        generation: Long,
    ) {
        if (matchups.isEmpty()) return
        val tracks = matchups.flatMap { listOf(it.trackA, it.trackB) }
        val urls = tracks.map { it.albumArtUrl }
        container.artworkPreloader.preloadUrls(urls)
        container.snippetAudioPlayer.preloadTracks(tracks)

        val missingIds = matchups
            .flatMap { listOf(it.trackA.trackId, it.trackB.trackId) }
            .distinct()
            .filter { it !in recentTrackLogsCache }
        if (missingIds.isEmpty()) return

        viewModelScope.launch {
            val fetched = withContext(Dispatchers.IO) {
                missingIds.associateWith { trackId ->
                    container.rankerDao.getRecentComparisonLogsForTrack(
                        trackId = trackId,
                        limit = com.example.domain.TrackFormCalculator.RECENT_FORM_WINDOW,
                    )
                }
            }
            if (generation != quickArenaGeneration) return@launch
            for ((trackId, logs) in fetched) {
                if (trackId !in recentTrackLogsCache) {
                    recentTrackLogsCache[trackId] = logs
                }
            }
        }
    }

    private fun hydrateMatchupFromMap(
        raw: PairwiseMatchup,
        map: Map<String, TrackEloEntity>,
    ): PairwiseMatchup {
        val freshA = map[raw.trackA.trackId] ?: raw.trackA
        val freshB = map[raw.trackB.trackId] ?: raw.trackB
        return if (freshA === raw.trackA && freshB === raw.trackB) {
            raw
        } else {
            raw.copy(trackA = freshA, trackB = freshB)
        }
    }

    private fun lockActiveRankingSession(sessionId: String) {
        container.listeningHistorySyncer.setActiveRankingSession(sessionId)
        viewModelScope.launch {
            container.settingsStore.setActiveRankingSessionId(sessionId)
        }
    }

    private fun unlockActiveRankingSession() {
        container.listeningHistorySyncer.setActiveRankingSession(null)
        viewModelScope.launch {
            container.settingsStore.setActiveRankingSessionId(null)
        }
    }

    suspend fun loadTrackDetailSnapshot(track: TrackEloEntity): com.example.ui.rankings.TrackDetailSnapshot =
        com.example.ui.rankings.loadTrackDetailSnapshot(container, track)

    private suspend fun refreshActiveFatigueContext() {
        val tuning = container.settingsStore.current().phase3Config
        val sinceMs = EffectiveScoreEngine.windowStartMs(tuning.earFatigueWindowDays)
        val counts = withContext(Dispatchers.IO) {
            container.rankerDao.getRecentPlayCountsSinceOnce(sinceMs)
                .associate { it.trackId to it.recentPlays }
        }
        activeRecentPlaysByTrack = counts
        activeEarFatigueWindowDays = tuning.earFatigueWindowDays
        activeOverplayThreshold = tuning.overplayThresholdPlays
        activeLossShieldPct = tuning.overplayLossShieldPct
    }

    private suspend fun resolveTierDisplayLabels(
        settings: AppSettings,
        snapshots: List<SnapshotSummaryRow>,
        manifest: List<com.example.domain.PlaylistManifestEntry>,
    ): Map<Int, String> {
        val roleByTier = mapOf(
            1 to PlaylistRole.TIER_1,
            2 to PlaylistRole.TIER_2,
            3 to PlaylistRole.TIER_3,
            4 to PlaylistRole.TIER_4,
        )
        if (settings.mockDevModeEnabled) {
            return roleByTier.mapValues { (_, role) ->
                val mockName = container.mockDataProvider.getAuditPlaylist(role).displayName
                PlaylistAuditor.formatRoleLabel(role, mockName)
            }
        }

        val clean = settings.playlistConfig.sanitized()
        val idByTier = mapOf(
            1 to if (settings.isSinglePlaylistMode) {
                settings.effectiveSinglePlaylistId
            } else {
                clean.tier1Id
            },
            2 to clean.tier2Id,
            3 to clean.tier3Id,
            4 to clean.tier4Id,
        )
        val snapshotNameById = snapshots
            .filter { !it.playlistName.isNullOrBlank() }
            .associate { it.playlistId to it.playlistName!!.trim() }
        val manifestByRole = manifest.associateBy { it.roleKey }

        return roleByTier.mapValues { (tier, role) ->
            val playlistId = idByTier[tier].orEmpty()
            val nameFromSnapshot = playlistId.takeIf { it.isNotBlank() }?.let { snapshotNameById[it] }
            val nameFromCache = if (nameFromSnapshot.isNullOrBlank() && playlistId.isNotBlank()) {
                container.cacheStore.get(container.cacheStore.playlistKey(playlistId))?.playlistName?.trim()
            } else {
                null
            }
            val resolvedName = nameFromSnapshot ?: nameFromCache
            if (!resolvedName.isNullOrBlank()) {
                PlaylistAuditor.formatRoleLabel(role, resolvedName)
            } else {
                val manifestLabel = manifestByRole[role.key]?.displayLabel?.trim()
                if (!manifestLabel.isNullOrBlank()) manifestLabel else role.displayRole
            }
        }
    }

    private suspend fun loadTracksByIdsChunked(ids: List<String>): Map<String, TrackEloEntity> {
        if (ids.isEmpty()) return emptyMap()
        val result = HashMap<String, TrackEloEntity>(ids.size)
        for (chunk in ids.chunked(500)) {
            container.rankerDao.getTracksByIds(chunk).forEach { track ->
                result[track.trackId] = track
            }
        }
        return result
    }

    private data class Quadruple<A, B, C, D>(
        val first: A,
        val second: B,
        val third: C,
        val fourth: D,
    )

    class Factory(
        private val appContext: Context,
        private val container: AppContainer,
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T =
            SessionsViewModel(appContext, container) as T
    }
}
