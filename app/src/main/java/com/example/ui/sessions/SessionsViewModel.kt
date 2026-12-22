package com.example.ui.sessions

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.example.AppContainer
import com.example.data.auth.SpotifyAuthState
import com.example.data.db.PlayEventEntity
import com.example.data.db.RankingSessionEntity
import com.example.data.db.TrackEloEntity
import com.example.data.store.AppSettings
import com.example.domain.ComparisonOutcome
import com.example.domain.EloMath
import com.example.domain.HistorySyncWorker
import com.example.domain.MatchupBucket
import com.example.domain.PairwiseMatchmaker
import com.example.domain.PairwiseMatchup
import kotlin.math.abs
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

enum class ActiveRankingMode {
    HUB,
    QUICK_COMPARE,
    SESSION_BURST,
    SESSION_REORDER,
}

data class SessionCardItem(
    val session: RankingSessionEntity,
    val previewTracks: List<TrackEloEntity>,
    val canDragReorder: Boolean,
)

data class LastVoteFeedback(
    val trackATitle: String,
    val deltaA: Double,
    val trackBTitle: String,
    val deltaB: Double,
    val isTie: Boolean,
)

data class ArenaCompletionSummary(
    val modeLabel: String,
    val comparisonsDone: Int,
    val topMoverTitle: String?,
    val topMoverDelta: Double?,
)

private data class UndoRecord(
    val logId: Long,
    val previousTrackA: TrackEloEntity,
    val previousTrackB: TrackEloEntity,
    val matchup: PairwiseMatchup,
    val sessionId: String?,
    val previousComparisonsDone: Int?,
    val previousQueueIndex: Int,
)

data class ArenaState(
    val mode: ActiveRankingMode = ActiveRankingMode.HUB,
    val activeSessionId: String? = null,
    val quickCompareTierFilter: Int? = null,
    val currentMatchup: PairwiseMatchup? = null,
    val sessionQueue: List<PairwiseMatchup> = emptyList(),
    val queueIndex: Int = 0,
    val comparisonsInRun: Int = 0,
    val quickCompareRollIndex: Int = 0,
    val reorderTracks: List<TrackEloEntity> = emptyList(),
    val canUndo: Boolean = false,
    val lastVoteFeedback: LastVoteFeedback? = null,
    val completionSummary: ArenaCompletionSummary? = null,
)

data class SessionsUiState(
    val authState: SpotifyAuthState = SpotifyAuthState(),
    val settings: AppSettings = AppSettings(),
    val seededTrackCount: Int = 0,
    val totalComparisonsCount: Int = 0,
    val tierCounts: Map<Int, Int> = emptyMap(),
    val pendingSessions: List<SessionCardItem> = emptyList(),
    val pastSessions: List<SessionCardItem> = emptyList(),
    val selectedQuickCompareTier: Int? = null,
    val isSyncing: Boolean = false,
    val statusMessage: String? = null,
    val isStatusError: Boolean = false,
    val arena: ArenaState = ArenaState(),
)

class SessionsViewModel(
    private val appContext: Context,
    private val container: AppContainer,
) : ViewModel() {

    private val selectedQuickTier = MutableStateFlow<Int?>(null)
    private val isSyncing = MutableStateFlow(false)
    private val statusFeedback = MutableStateFlow<Pair<String?, Boolean>>(null to false)
    private val arenaState = MutableStateFlow(ArenaState())

    private val undoStack = ArrayDeque<UndoRecord>()
    private val quickSeenPairKeys = mutableSetOf<String>()
    private val runMovers = mutableMapOf<String, Pair<String, Double>>()

    private data class DbFlows(
        val auth: SpotifyAuthState,
        val settings: AppSettings,
        val tracks: List<TrackEloEntity>,
        val sessions: List<RankingSessionEntity>,
        val playEvents: List<PlayEventEntity>,
    )

    private val dbFlow = combine(
        container.authManager.authState,
        container.settingsStore.settingsFlow,
        container.rankerDao.observeAllTracks(),
        container.rankerDao.observeAllSessions(),
        container.rankerDao.observeAllPlayEvents(),
    ) { auth, settings, tracks, sessions, events ->
        DbFlows(auth, settings, tracks, sessions, events)
    }

    private data class UiControls(
        val comparisonCount: Int,
        val quickTier: Int?,
        val syncing: Boolean,
        val feedback: Pair<String?, Boolean>,
        val arena: ArenaState,
    )

    private val controlsFlow = combine(
        container.rankerDao.observeComparisonCount(),
        selectedQuickTier,
        isSyncing,
        statusFeedback,
        arenaState,
    ) { count, quickTier, syncing, feedback, arena ->
        UiControls(count, quickTier, syncing, feedback, arena)
    }

    val uiState: StateFlow<SessionsUiState> = combine(dbFlow, controlsFlow) { db, ctrl ->
        val tracksById = db.tracks.associateBy { it.trackId }
        val eventsBySession = db.playEvents
            .filter { !it.sessionId.isNullOrBlank() }
            .groupBy { it.sessionId!! }

        val sessionItems = db.sessions.map { session ->
            val sessionTrackIds = eventsBySession[session.sessionId].orEmpty()
                .map { it.trackId }
                .distinct()
            val resolvedTracks = sessionTrackIds.mapNotNull { tracksById[it] }
            SessionCardItem(
                session = session,
                previewTracks = resolvedTracks,
                canDragReorder = resolvedTracks.size in 3..7,
            )
        }

        val pending = sessionItems.filter { it.session.status == RankingSessionEntity.STATUS_PENDING }
        val past = sessionItems.filter { it.session.status != RankingSessionEntity.STATUS_PENDING }

        val tierCounts = mapOf(
            1 to db.tracks.count { it.currentTier == 1 },
            2 to db.tracks.count { it.currentTier == 2 },
            3 to db.tracks.count { it.currentTier == 3 },
            4 to db.tracks.count { it.currentTier == 4 },
        )

        // Keep live track Elo/RD fresh inside the currently visible arena matchup
        val hydratedArena = ctrl.arena.currentMatchup?.let { m ->
            val freshA = tracksById[m.trackA.trackId] ?: m.trackA
            val freshB = tracksById[m.trackB.trackId] ?: m.trackB
            ctrl.arena.copy(currentMatchup = m.copy(trackA = freshA, trackB = freshB))
        } ?: ctrl.arena

        SessionsUiState(
            authState = db.auth,
            settings = db.settings,
            seededTrackCount = db.tracks.size,
            totalComparisonsCount = ctrl.comparisonCount,
            tierCounts = tierCounts,
            pendingSessions = pending,
            pastSessions = past,
            selectedQuickCompareTier = ctrl.quickTier,
            isSyncing = ctrl.syncing,
            statusMessage = ctrl.feedback.first,
            isStatusError = ctrl.feedback.second,
            arena = hydratedArena,
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = SessionsUiState(),
    )

    init {
        HistorySyncWorker.schedulePeriodic(appContext)
    }

    fun selectQuickCompareTier(tier: Int?) {
        selectedQuickTier.value = tier
    }

    fun dismissStatus() {
        statusFeedback.value = null to false
    }

    fun syncRecentlyPlayed() {
        if (isSyncing.value) return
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
                statusFeedback.value = if (summary.newPlayEventsSaved == 0) {
                    "History up to date — ${summary.matchedSeededPlays} matched plays already logged$mockTag." to false
                } else {
                    "Logged ${summary.newPlayEventsSaved} new plays across ${summary.sessionsCreatedOrUpdated} session(s)$mockTag." to false
                }
            } catch (err: Exception) {
                statusFeedback.value = (err.message ?: "Failed to sync recently played history.") to true
            } finally {
                isSyncing.value = false
            }
        }
    }

    fun startQuickCompare(tierFilter: Int? = selectedQuickTier.value) {
        viewModelScope.launch {
            val allTracks = container.rankerDao.getAllTracksOnce()
            val pool = allTracks.filter { tierFilter == null || it.currentTier == tierFilter }
            if (pool.size < 2) {
                statusFeedback.value = "Need at least 2 seeded tracks in the selected tier to start Quick Compare." to true
                return@launch
            }

            undoStack.clear()
            quickSeenPairKeys.clear()
            runMovers.clear()

            val recentLogs = container.rankerDao.getComparisonLogsSince(
                System.currentTimeMillis() - PairwiseMatchmaker.COOLDOWN_DAYS_MS,
            )
            val firstMatch = PairwiseMatchmaker.pickNextQuickCompare(
                allTracks = allTracks,
                tierFilter = tierFilter,
                recentLogs = recentLogs,
                sessionSeenPairKeys = quickSeenPairKeys,
                slotIndex = 0,
            )
            if (firstMatch == null) {
                statusFeedback.value = "Could not generate a matchup from your seeded tracks." to true
                return@launch
            }
            quickSeenPairKeys.add(firstMatch.pairKey)

            arenaState.value = ArenaState(
                mode = ActiveRankingMode.QUICK_COMPARE,
                quickCompareTierFilter = tierFilter,
                currentMatchup = firstMatch,
                comparisonsInRun = 0,
                quickCompareRollIndex = 1,
                canUndo = false,
                lastVoteFeedback = null,
                completionSummary = null,
            )
        }
    }

    fun startSessionBurst(sessionId: String) {
        viewModelScope.launch {
            val allTracks = container.rankerDao.getAllTracksOnce()
            if (allTracks.size < 2) {
                statusFeedback.value = "Seed your Elo database in Rankings before ranking a session." to true
                return@launch
            }
            val events = container.rankerDao.getPlayEventsForSession(sessionId)
            val sessionTrackIds = events.map { it.trackId }.distinct()
            val tracksById = allTracks.associateBy { it.trackId }
            val sessionTracks = sessionTrackIds.mapNotNull { tracksById[it] }
            if (sessionTracks.isEmpty()) {
                statusFeedback.value = "No seeded tracks found in this session." to true
                return@launch
            }

            val recentLogs = container.rankerDao.getComparisonLogsSince(
                System.currentTimeMillis() - PairwiseMatchmaker.COOLDOWN_DAYS_MS,
            )
            val burst = PairwiseMatchmaker.generateSessionBurst(
                sessionTracks = sessionTracks,
                allTracks = allTracks,
                recentLogs = recentLogs,
                targetCount = 6,
                maxCount = 8,
            )
            if (burst.isEmpty()) {
                statusFeedback.value = "Not enough distinct tracks to build a session burst." to true
                return@launch
            }

            undoStack.clear()
            runMovers.clear()

            arenaState.value = ArenaState(
                mode = ActiveRankingMode.SESSION_BURST,
                activeSessionId = sessionId,
                currentMatchup = burst.first(),
                sessionQueue = burst,
                queueIndex = 0,
                comparisonsInRun = 0,
                canUndo = false,
                lastVoteFeedback = null,
                completionSummary = null,
            )
        }
    }

    fun startSessionReorder(sessionId: String) {
        viewModelScope.launch {
            val allTracks = container.rankerDao.getAllTracksOnce().associateBy { it.trackId }
            val events = container.rankerDao.getPlayEventsForSession(sessionId)
            val tracks = events.map { it.trackId }.distinct().mapNotNull { allTracks[it] }
                .sortedByDescending { it.elo }

            if (tracks.size !in 3..7) {
                statusFeedback.value = "Drag-and-drop list ranking is available for sessions with 3–7 tracks." to true
                return@launch
            }

            undoStack.clear()
            runMovers.clear()

            arenaState.value = ArenaState(
                mode = ActiveRankingMode.SESSION_REORDER,
                activeSessionId = sessionId,
                reorderTracks = tracks,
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
        arenaState.value = current.copy(reorderTracks = list)
    }

    fun submitSessionReorder() {
        val current = arenaState.value
        val sessionId = current.activeSessionId ?: return
        if (current.mode != ActiveRankingMode.SESSION_REORDER || current.reorderTracks.size < 2) return

        viewModelScope.launch {
            val result = EloMath.evaluateOrderedList(
                orderedTracks = current.reorderTracks,
                sessionId = sessionId,
            )
            container.rankerDao.applyBatchRanking(
                updatedTracks = result.updatedTracks,
                logs = result.logs,
                sessionId = sessionId,
                comparisonsDone = result.logs.size,
            )

            val topEntry = result.deltasByTrackId.maxByOrNull { abs(it.value) }
            val topTrack = result.updatedTracks.firstOrNull { it.trackId == topEntry?.key }

            arenaState.value = current.copy(
                completionSummary = ArenaCompletionSummary(
                    modeLabel = "Ordered Session Ranked",
                    comparisonsDone = result.logs.size,
                    topMoverTitle = topTrack?.title,
                    topMoverDelta = topEntry?.value,
                ),
            )
        }
    }

    fun dismissSession(sessionId: String) {
        viewModelScope.launch {
            val existing = container.rankerDao.getSessionById(sessionId) ?: return@launch
            container.rankerDao.updateSessionProgress(
                sessionId = sessionId,
                status = RankingSessionEntity.STATUS_DISMISSED,
                comparisonsDone = existing.comparisonsDone,
            )
            statusFeedback.value = "Session dismissed." to false
        }
    }

    fun recordComparison(outcome: ComparisonOutcome) {
        val current = arenaState.value
        val matchup = current.currentMatchup ?: return
        if (current.completionSummary != null) return

        viewModelScope.launch {
            // Re-read fresh track rows so consecutive matchups with the same track use exact live Elo/RD
            val freshA = container.rankerDao.getTrackById(matchup.trackA.trackId) ?: matchup.trackA
            val freshB = container.rankerDao.getTrackById(matchup.trackB.trackId) ?: matchup.trackB

            val eval = EloMath.evaluateMatchup(
                trackA = freshA,
                trackB = freshB,
                outcome = outcome,
                sessionId = current.activeSessionId,
            )

            val nextComparisonsInRun = current.comparisonsInRun + 1
            val isSessionBurst = current.mode == ActiveRankingMode.SESSION_BURST
            val nextQueueIdx = current.queueIndex + 1
            val completedSession = isSessionBurst && nextQueueIdx >= current.sessionQueue.size

            val existingSessionDone = current.activeSessionId?.let {
                container.rankerDao.getSessionById(it)?.comparisonsDone ?: 0
            }
            val newSessionDone = existingSessionDone?.plus(1)

            val insertedLogId = container.rankerDao.applyComparison(
                updatedTrackA = eval.updatedTrackA,
                updatedTrackB = eval.updatedTrackB,
                log = eval.log,
                sessionId = current.activeSessionId,
                sessionComparisonsDone = newSessionDone,
                markSessionCompleted = completedSession,
            )

            undoStack.addLast(
                UndoRecord(
                    logId = insertedLogId,
                    previousTrackA = freshA,
                    previousTrackB = freshB,
                    matchup = matchup.copy(trackA = freshA, trackB = freshB),
                    sessionId = current.activeSessionId,
                    previousComparisonsDone = existingSessionDone,
                    previousQueueIndex = current.queueIndex,
                ),
            )
            if (undoStack.size > 20) undoStack.removeFirst()

            // Track net movers for the completion summary
            runMovers[freshA.trackId] = freshA.title to ((runMovers[freshA.trackId]?.second ?: 0.0) + eval.deltaA)
            runMovers[freshB.trackId] = freshB.title to ((runMovers[freshB.trackId]?.second ?: 0.0) + eval.deltaB)

            val feedback = LastVoteFeedback(
                trackATitle = freshA.title,
                deltaA = eval.deltaA,
                trackBTitle = freshB.title,
                deltaB = eval.deltaB,
                isTie = outcome == ComparisonOutcome.TIE,
            )

            if (isSessionBurst) {
                if (completedSession) {
                    val top = runMovers.values.maxByOrNull { abs(it.second) }
                    arenaState.value = current.copy(
                        currentMatchup = null,
                        queueIndex = nextQueueIdx,
                        comparisonsInRun = nextComparisonsInRun,
                        canUndo = undoStack.isNotEmpty(),
                        lastVoteFeedback = feedback,
                        completionSummary = ArenaCompletionSummary(
                            modeLabel = "Listening Session Ranked",
                            comparisonsDone = nextComparisonsInRun,
                            topMoverTitle = top?.first,
                            topMoverDelta = top?.second,
                        ),
                    )
                } else {
                    val nextRaw = current.sessionQueue[nextQueueIdx]
                    val hydratedNext = hydrateMatchup(nextRaw)
                    arenaState.value = current.copy(
                        currentMatchup = hydratedNext,
                        queueIndex = nextQueueIdx,
                        comparisonsInRun = nextComparisonsInRun,
                        canUndo = undoStack.isNotEmpty(),
                        lastVoteFeedback = feedback,
                    )
                }
            } else {
                // Quick Compare — load next 70/20/10 RD matchup
                val allTracks = container.rankerDao.getAllTracksOnce()
                val recentLogs = container.rankerDao.getComparisonLogsSince(
                    System.currentTimeMillis() - PairwiseMatchmaker.COOLDOWN_DAYS_MS,
                )
                val nextQuick = PairwiseMatchmaker.pickNextQuickCompare(
                    allTracks = allTracks,
                    tierFilter = current.quickCompareTierFilter,
                    recentLogs = recentLogs,
                    sessionSeenPairKeys = quickSeenPairKeys,
                    slotIndex = current.quickCompareRollIndex,
                )
                if (nextQuick != null) {
                    quickSeenPairKeys.add(nextQuick.pairKey)
                }
                arenaState.value = current.copy(
                    currentMatchup = nextQuick,
                    comparisonsInRun = nextComparisonsInRun,
                    quickCompareRollIndex = current.quickCompareRollIndex + 1,
                    canUndo = undoStack.isNotEmpty(),
                    lastVoteFeedback = feedback,
                )
            }
        }
    }

    fun skipCurrentMatchup() {
        val current = arenaState.value
        if (current.currentMatchup == null || current.completionSummary != null) return

        viewModelScope.launch {
            if (current.mode == ActiveRankingMode.SESSION_BURST) {
                val nextIdx = current.queueIndex + 1
                if (nextIdx >= current.sessionQueue.size) {
                    // Complete session if at least 1 vote occurred, otherwise exit cleanly
                    val sid = current.activeSessionId
                    if (sid != null && current.comparisonsInRun > 0) {
                        val existing = container.rankerDao.getSessionById(sid)
                        container.rankerDao.updateSessionProgress(
                            sessionId = sid,
                            status = RankingSessionEntity.STATUS_COMPLETED,
                            comparisonsDone = existing?.comparisonsDone ?: current.comparisonsInRun,
                        )
                        container.rankerDao.markSessionEventsRanked(sid)
                    }
                    val top = runMovers.values.maxByOrNull { abs(it.second) }
                    arenaState.value = current.copy(
                        currentMatchup = null,
                        queueIndex = nextIdx,
                        completionSummary = ArenaCompletionSummary(
                            modeLabel = "Listening Session Complete",
                            comparisonsDone = current.comparisonsInRun,
                            topMoverTitle = top?.first,
                            topMoverDelta = top?.second,
                        ),
                    )
                } else {
                    val hydratedNext = hydrateMatchup(current.sessionQueue[nextIdx])
                    arenaState.value = current.copy(
                        currentMatchup = hydratedNext,
                        queueIndex = nextIdx,
                    )
                }
            } else if (current.mode == ActiveRankingMode.QUICK_COMPARE) {
                val allTracks = container.rankerDao.getAllTracksOnce()
                val recentLogs = container.rankerDao.getComparisonLogsSince(
                    System.currentTimeMillis() - PairwiseMatchmaker.COOLDOWN_DAYS_MS,
                )
                val nextQuick = PairwiseMatchmaker.pickNextQuickCompare(
                    allTracks = allTracks,
                    tierFilter = current.quickCompareTierFilter,
                    recentLogs = recentLogs,
                    sessionSeenPairKeys = quickSeenPairKeys,
                    slotIndex = current.quickCompareRollIndex,
                )
                if (nextQuick != null) {
                    quickSeenPairKeys.add(nextQuick.pairKey)
                }
                arenaState.value = current.copy(
                    currentMatchup = nextQuick,
                    quickCompareRollIndex = current.quickCompareRollIndex + 1,
                )
            }
        }
    }

    fun undoLastComparison() {
        val last = undoStack.removeLastOrNull() ?: return
        val current = arenaState.value

        viewModelScope.launch {
            container.rankerDao.undoComparison(
                restoredTrackA = last.previousTrackA,
                restoredTrackB = last.previousTrackB,
                logId = last.logId,
                sessionId = last.sessionId,
                revertedComparisonsDone = last.previousComparisonsDone,
            )

            arenaState.value = current.copy(
                currentMatchup = last.matchup,
                queueIndex = last.previousQueueIndex,
                comparisonsInRun = (current.comparisonsInRun - 1).coerceAtLeast(0),
                canUndo = undoStack.isNotEmpty(),
                lastVoteFeedback = null,
                completionSummary = null,
            )
        }
    }

    fun exitArena() {
        undoStack.clear()
        quickSeenPairKeys.clear()
        runMovers.clear()
        arenaState.value = ArenaState()
    }

    private suspend fun hydrateMatchup(raw: PairwiseMatchup): PairwiseMatchup {
        val freshA = container.rankerDao.getTrackById(raw.trackA.trackId) ?: raw.trackA
        val freshB = container.rankerDao.getTrackById(raw.trackB.trackId) ?: raw.trackB
        return raw.copy(trackA = freshA, trackB = freshB)
    }

    class Factory(
        private val appContext: Context,
        private val container: AppContainer,
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T =
            SessionsViewModel(appContext, container) as T
    }
}
