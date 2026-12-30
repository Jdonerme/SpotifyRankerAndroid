package com.example.domain

import com.example.data.api.RecentlyPlayedItem
import com.example.data.api.SpotifyApiClient
import com.example.data.db.PlayEventEntity
import com.example.data.db.RankerDao
import com.example.data.db.RankingSessionEntity
import com.example.data.mock.OfflineMockDataProvider
import com.example.data.store.AppSettingsStore
import com.example.data.store.SessionProgressStore
import java.util.UUID
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

data class HistorySyncSummary(
    val fetchedItems: Int,
    val matchedSeededPlays: Int,
    val newPlayEventsSaved: Int,
    val sessionsCreatedOrUpdated: Int,
    val usedMockData: Boolean,
    val sessionsCoalesced: Int = 0,
)

/**
 * Phase 2 Passive Listening History Syncer:
 * - Polls GET /v1/me/player/recently-played?limit=50 with `after` cursor (or uses deterministic
 *   Offline Mock Dev Mode sessions with 0 API calls)
 * - Deduplicates play events within +-45s for same-source plays and +-10m (1-to-1) across local
 *   NotificationListener vs. Spotify API sources (reconciling matched local timestamps to API)
 * - Enforces a 1-hour per-song cooldown across listening sessions so a track gets at most one
 *   session card per hour while still logging genuine repeat plays for playCount / Effective Score
 * - Groups contiguous plays separated by <= 45 minutes, then coalesces pending sessions below
 *   [MIN_BATCH_TRACKS] (20) distinct tracks into batches of 20–35 tracks (hard capped at 35)
 * - Updates TrackElo.playCount and TrackElo.lastPlayedAt WITHOUT touching Elo or RD
 *   (strictly decoupling listening momentum from taste)
 */
class ListeningHistorySyncer(
    private val apiClient: SpotifyApiClient,
    private val mockDataProvider: OfflineMockDataProvider,
    private val rankerDao: RankerDao,
    private val settingsStore: AppSettingsStore,
    private val sessionProgressStore: SessionProgressStore? = null,
) {
    private val syncMutex = Mutex()

    @Volatile
    private var inMemoryActiveSessionId: String? = null

    fun setActiveRankingSession(sessionId: String?) {
        inMemoryActiveSessionId = sessionId?.trim()?.takeIf { it.isNotEmpty() }
    }

    private suspend fun activeLockedSessionIds(persistedActiveId: String? = null): Set<String> {
        val resolvedPersisted = persistedActiveId ?: settingsStore.current().activeRankingSessionId
        return buildSet {
            inMemoryActiveSessionId?.takeIf { it.isNotBlank() }?.let(::add)
            resolvedPersisted?.takeIf { it.isNotBlank() }?.let(::add)
            sessionProgressStore?.inProgressSessionIds()?.forEach(::add)
        }
    }

    /**
     * Normalizes existing unstarted PENDING listening sessions:
     * - Splits any oversized session (> [MAX_BATCH_TRACKS] / 35 distinct tracks) into batches of
     *   at most 35 tracks (ordered by when the app learned about each play)
     * - Coalesces small sessions below [MIN_BATCH_TRACKS] (20) distinct tracks into 20–35 batches
     * Runs inside a single atomic Room transaction.
     */
    suspend fun coalescePendingSessions(): Int = syncMutex.withLock {
        val settings = settingsStore.current()
        val existingSessions = rankerDao.getAllSessionsOnce()
        val pending = existingSessions.filter { it.status == RankingSessionEntity.STATUS_PENDING }
        if (pending.isEmpty()) return@withLock 0
        val existingEvents = rankerDao.getAllPlayEventsOnce()
        val lockedIds = activeLockedSessionIds(persistedActiveId = settings.activeRankingSessionId)
        val maxBatch = settings.sessionMaxBatchTracks
        val minBatch = deriveMinBatchTracks(maxBatch)

        val grouped = groupPlaysIntoSessions(
            newPlays = emptyList(),
            existingPendingSessions = pending,
            existingEvents = existingEvents,
            minBatchTracks = minBatch,
            maxBatchTracks = maxBatch,
            lockedSessionIds = lockedIds,
        )
        if (grouped.sessionIdsToDelete.isEmpty() &&
            grouped.sessionsToUpsert.isEmpty() &&
            grouped.eventReassignments.isEmpty()
        ) {
            return@withLock 0
        }
        rankerDao.applySessionSyncAndCoalesce(
            sessionsToUpsert = grouped.sessionsToUpsert,
            eventsToInsert = emptyList(),
            sessionReassignments = grouped.sessionReassignments,
            sessionIdsToDelete = grouped.sessionIdsToDelete,
            eventReassignments = grouped.eventReassignments,
        )
        grouped.sessionIdsToDelete.size + grouped.sessionsToUpsert.size
    }

    /**
     * Silently deletes stale COMPLETED/DISMISSED `ranking_session` rows beyond [MAX_PAST_SESSIONS]
     * (15) or older than [PAST_SESSION_MAX_AGE_DAYS] (30 days), whichever expires first.
     *
     * Never deletes `PENDING` sessions, `play_event` rows, or `comparison_log` rows so Effective
     * Score time decay, Ear Fatigue, Discovery Gap, and Elo cooldown history remain 100% intact.
     */
    suspend fun prunePastSessions(
        nowMs: Long = System.currentTimeMillis(),
        maxKeep: Int = MAX_PAST_SESSIONS,
        maxAgeDays: Int = PAST_SESSION_MAX_AGE_DAYS,
    ): Int {
        val pastSessions = rankerDao.getPastSessionsOnce()
        var deletedSessions = 0
        if (pastSessions.isNotEmpty()) {
            val idsToDelete = selectPastSessionIdsToPrune(
                allSessions = pastSessions,
                nowMs = nowMs,
                maxKeep = maxKeep,
                maxAgeDays = maxAgeDays,
            )
            if (idsToDelete.isNotEmpty()) {
                idsToDelete.chunked(500).forEach { chunk ->
                    rankerDao.deleteSessionsByIds(chunk)
                }
                deletedSessions = idsToDelete.size
            }
        }
        runCatching {
            val survivingIds = rankerDao.getAllSessionsOnce().mapTo(HashSet()) { it.sessionId }
            sessionProgressStore?.retainOnly(survivingIds)
        }
        runCatching {
            ComparisonHistoryPruner.pruneDatabase(
                rankerDao = rankerDao,
                settingsStore = settingsStore,
                nowMs = nowMs,
            )
        }
        return deletedSessions
    }

    suspend fun syncRecentlyPlayed(
        accessToken: String?,
        mockDevModeEnabled: Boolean,
        nowMs: Long = System.currentTimeMillis(),
    ): HistorySyncSummary = syncMutex.withLock {
        val settings = settingsStore.current()
        val seededTracks = rankerDao.getAllTracksOnce()
        if (seededTracks.isEmpty()) {
            throw IllegalStateException("Seed your Elo database in the Rankings tab before syncing listening sessions.")
        }

        val fetchedItems: List<RecentlyPlayedItem>
        val newCursorMs: Long?

        if (mockDevModeEnabled) {
            fetchedItems = mockDataProvider.generateMockRecentlyPlayed(nowMs)
            newCursorMs = fetchedItems.maxOfOrNull { it.playedAtMs }
        } else {
            if (accessToken.isNullOrBlank()) {
                throw IllegalStateException("Spotify is not connected. Sign in under Settings (or enable Offline Mock Dev Mode).")
            }
            val page = apiClient.fetchRecentlyPlayed(
                accessToken = accessToken,
                afterCursorMs = settings.recentlyPlayedAfterCursorMs,
            )
            fetchedItems = page.items
            newCursorMs = page.afterCursorMs
        }

        val tracksById = seededTracks.associateBy { it.trackId }.toMutableMap()
        val nonLocalByMirrorKey = HashMap<VersionDuplicateDetector.LocalMirrorKey, String>()
        for (track in seededTracks) {
            if (!VersionDuplicateDetector.isLocalTrack(track)) {
                for (key in VersionDuplicateDetector.buildLocalMirrorKeys(track)) {
                    nonLocalByMirrorKey.putIfAbsent(key, track.trackId)
                }
            }
        }
        val existingEvents = rankerDao.getAllPlayEventsOnce()
        val existingSessions = rankerDao.getAllSessionsOnce()
        val existingPending = existingSessions.filter { it.status == RankingSessionEntity.STATUS_PENDING }

        // Match only plays that belong to seeded tracks
        val matchedRawPlays = mutableListOf<Pair<String, Long>>()
        for (item in fetchedItems.sortedBy { it.playedAtMs }) {
            val matchedTrackId = when {
                VersionDuplicateDetector.isLocalTrack(item.track) ->
                    VersionDuplicateDetector.buildLocalMirrorKeys(item.track)
                        .firstNotNullOfOrNull { nonLocalByMirrorKey[it] }
                        ?: item.track.id.takeIf { it in tracksById }
                item.track.id in tracksById -> item.track.id
                item.track.linkedFromId != null && item.track.linkedFromId in tracksById -> item.track.linkedFromId
                else -> null
            } ?: continue
            matchedRawPlays.add(matchedTrackId to item.playedAtMs)
        }
        val matchedTotal = matchedRawPlays.size

        // Deduplicate same-source plays (+-45s) and cross-source local vs API plays (+-10m, 1-to-1)
        val dedup = deduplicateIncomingPlays(
            incomingPlays = matchedRawPlays,
            incomingSource = PlayEventEntity.SOURCE_SPOTIFY_API,
            existingEvents = existingEvents,
        )
        val matchedNewPlays = dedup.newPlays

        for (rec in dedup.reconciledLocalPlays) {
            rankerDao.reconcilePlayEventToApi(
                eventId = rec.eventId,
                apiPlayedAt = rec.apiPlayedAtMs,
            )
            rankerDao.updateTrackLastPlayedAtIfNewer(
                trackId = rec.trackId,
                playedAt = rec.apiPlayedAtMs,
            )
        }

        val reconciledById = dedup.reconciledLocalPlays.associateBy { it.eventId }
        val effectiveExistingEvents = if (reconciledById.isEmpty()) {
            existingEvents
        } else {
            existingEvents.map { ev ->
                val rec = reconciledById[ev.id]
                if (rec != null) {
                    ev.copy(source = PlayEventEntity.SOURCE_SPOTIFY_API, playedAt = rec.apiPlayedAtMs)
                } else {
                    ev
                }
            }
        }

        val lockedIds = activeLockedSessionIds(persistedActiveId = settings.activeRankingSessionId)
        val maxBatch = settings.sessionMaxBatchTracks
        val minBatch = deriveMinBatchTracks(maxBatch)
        val grouped = groupPlaysIntoSessions(
            newPlays = matchedNewPlays,
            existingPendingSessions = existingPending,
            existingEvents = effectiveExistingEvents,
            minBatchTracks = minBatch,
            maxBatchTracks = maxBatch,
            lockedSessionIds = lockedIds,
        )

        val hasSessionMutations = grouped.sessionsToUpsert.isNotEmpty() ||
            grouped.eventsToInsert.isNotEmpty() ||
            grouped.sessionIdsToDelete.isNotEmpty() ||
            grouped.eventReassignments.isNotEmpty()

        if (hasSessionMutations) {
            rankerDao.applySessionSyncAndCoalesce(
                sessionsToUpsert = grouped.sessionsToUpsert,
                eventsToInsert = grouped.eventsToInsert,
                sessionReassignments = grouped.sessionReassignments,
                sessionIdsToDelete = grouped.sessionIdsToDelete,
                eventReassignments = grouped.eventReassignments,
            )
        }

        if (matchedNewPlays.isEmpty()) {
            if (!mockDevModeEnabled) {
                settingsStore.updateHistorySyncCursor(newCursorMs, nowMs)
            }
            return@withLock HistorySyncSummary(
                fetchedItems = fetchedItems.size,
                matchedSeededPlays = matchedTotal,
                newPlayEventsSaved = 0,
                sessionsCreatedOrUpdated = grouped.sessionsToUpsert.size,
                usedMockData = mockDevModeEnabled,
                sessionsCoalesced = grouped.sessionIdsToDelete.size,
            )
        }

        // Update listening telemetry ONLY (playCount + lastPlayedAt) — never touch elo or RD!
        val playAddsByTrack = matchedNewPlays.groupBy { it.first }
        val updatedTracks = playAddsByTrack.mapNotNull { (trackId, plays) ->
            val current = tracksById[trackId] ?: return@mapNotNull null
            val latestTs = plays.maxOf { it.second }
            current.copy(
                playCount = current.playCount + plays.size,
                lastPlayedAt = maxOf(current.lastPlayedAt ?: 0L, latestTs),
            )
        }
        if (updatedTracks.isNotEmpty()) {
            rankerDao.upsertTracks(updatedTracks)
        }

        if (!mockDevModeEnabled) {
            settingsStore.updateHistorySyncCursor(newCursorMs, nowMs)
        }

        prunePastSessions(nowMs = nowMs)

        HistorySyncSummary(
            fetchedItems = fetchedItems.size,
            matchedSeededPlays = matchedTotal,
            newPlayEventsSaved = grouped.eventsToInsert.size,
            sessionsCreatedOrUpdated = grouped.sessionsToUpsert.size,
            usedMockData = mockDevModeEnabled,
            sessionsCoalesced = grouped.sessionIdsToDelete.size,
        )
    }

    /**
     * Records a single locally observed play (e.g., from Spotify NotificationListener while
     * offline). Deduplicates against same-source events within ±[DEDUP_WINDOW_MS] (45s) and
     * against Spotify API events within ±[CROSS_SOURCE_DEDUP_WINDOW_MS] (10m), updates
     * `playCount` and `lastPlayedAt` without touching Elo/RD, and folds into pending sessions
     * subject to the 1-hour per-song session cooldown.
     *
     * Returns `true` if a new PlayEvent was persisted, or `false` if skipped (unseeded or duplicate).
     */
    suspend fun recordLocalPlayEvent(
        trackId: String,
        playedAtMs: Long,
        source: String = PlayEventEntity.SOURCE_SPOTIFY_BROADCAST,
        nowMs: Long = playedAtMs,
    ): Boolean = syncMutex.withLock {
        val track = rankerDao.getAllTracksOnce().firstOrNull { it.trackId == trackId } ?: return@withLock false
        val existingEvents = rankerDao.getAllPlayEventsOnce()
        val dedup = deduplicateIncomingPlays(
            incomingPlays = listOf(trackId to playedAtMs),
            incomingSource = source,
            existingEvents = existingEvents,
        )
        if (dedup.newPlays.isEmpty()) return@withLock false

        val existingPending = rankerDao.getAllSessionsOnce()
            .filter { it.status == RankingSessionEntity.STATUS_PENDING }

        val settings = settingsStore.current()
        val lockedIds = activeLockedSessionIds(persistedActiveId = settings.activeRankingSessionId)
        val maxBatch = settings.sessionMaxBatchTracks
        val minBatch = deriveMinBatchTracks(maxBatch)
        val grouped = groupPlaysIntoSessions(
            newPlays = dedup.newPlays,
            existingPendingSessions = existingPending,
            existingEvents = existingEvents,
            minBatchTracks = minBatch,
            maxBatchTracks = maxBatch,
            source = source,
            lockedSessionIds = lockedIds,
        )

        val hasSessionMutations = grouped.sessionsToUpsert.isNotEmpty() ||
            grouped.eventsToInsert.isNotEmpty() ||
            grouped.sessionIdsToDelete.isNotEmpty() ||
            grouped.eventReassignments.isNotEmpty()
        if (hasSessionMutations) {
            rankerDao.applySessionSyncAndCoalesce(
                sessionsToUpsert = grouped.sessionsToUpsert,
                eventsToInsert = grouped.eventsToInsert,
                sessionReassignments = grouped.sessionReassignments,
                sessionIdsToDelete = grouped.sessionIdsToDelete,
                eventReassignments = grouped.eventReassignments,
            )
        }

        rankerDao.upsertTracks(
            listOf(
                track.copy(
                    playCount = track.playCount + 1,
                    lastPlayedAt = maxOf(track.lastPlayedAt ?: 0L, playedAtMs),
                ),
            ),
        )

        prunePastSessions(nowMs = nowMs)
        true
    }

    /**
     * Updates a previously recorded local play's `playedAt` timestamp to the track's actual
     * finish/transition time so it lines up within seconds of Spotify's `/recently-played`
     * `played_at` timestamp (preventing double-counting when syncing hours later).
     */
    suspend fun updateLocalPlayTimestamp(
        trackId: String,
        source: String,
        oldPlayedAtMs: Long,
        newPlayedAtMs: Long,
    ): Boolean = syncMutex.withLock {
        if (newPlayedAtMs <= oldPlayedAtMs) return@withLock false
        val updatedRows = rankerDao.updatePlayEventTimestampByMatch(
            trackId = trackId,
            source = source,
            oldPlayedAt = oldPlayedAtMs,
            newPlayedAt = newPlayedAtMs,
        )
        if (updatedRows > 0) {
            rankerDao.updateTrackLastPlayedAtIfNewer(trackId = trackId, playedAt = newPlayedAtMs)
            return@withLock true
        }
        false
    }

    companion object {
        const val SESSION_GAP_MS = 45L * 60L * 1000L // 45 minutes
        const val DEDUP_WINDOW_MS = 45L * 1000L // +-45 seconds (same-source dedup)
        const val CROSS_SOURCE_DEDUP_WINDOW_MS = 10L * 60L * 1000L // +-10 minutes (local vs Spotify API)
        const val SESSION_TRACK_COOLDOWN_MS = 60L * 60L * 1000L // 1 hour max per-song session placement
        const val MIN_BATCH_TRACKS = 20
        const val MAX_BATCH_TRACKS = 35
        const val MAX_PAST_SESSIONS = 15
        const val PAST_SESSION_MAX_AGE_DAYS = 30
        private const val MS_PER_DAY = 86_400_000L

        data class ReconciledLocalPlay(
            val eventId: Long,
            val trackId: String,
            val apiPlayedAtMs: Long,
        )

        data class DeduplicationResult(
            val newPlays: List<Pair<String, Long>>,
            val reconciledLocalPlays: List<ReconciledLocalPlay> = emptyList(),
        )

        fun isLocalPlaySource(source: String): Boolean =
            source != PlayEventEntity.SOURCE_SPOTIFY_API

        /**
         * Two-tier play deduplicator:
         * - Same-source events (API vs API, or local vs local) deduplicate within ±[sameSourceWindowMs] (45s),
         *   preserving genuine back-to-back repeats of 2–3 minute tracks.
         * - Cross-source events (NotificationListener / Broadcast vs Spotify API) deduplicate 1-to-1
         *   using the closest unused timestamp within ±[crossSourceWindowMs] (10 minutes) so missed
         *   finish-time updates or mid-song pauses never double-count a single listen, while genuine
         *   second listens (e.g., 2 API plays vs 1 local play) are still preserved.
         * - When an incoming Spotify API play matches an existing local play, it returns a
         *   [ReconciledLocalPlay] entry so the DB row can be promoted to Spotify's authoritative
         *   finish timestamp and `SOURCE_SPOTIFY_API` without incrementing `playCount`.
         */
        fun deduplicateIncomingPlays(
            incomingPlays: List<Pair<String, Long>>,
            incomingSource: String,
            existingEvents: List<PlayEventEntity>,
            sameSourceWindowMs: Long = DEDUP_WINDOW_MS,
            crossSourceWindowMs: Long = CROSS_SOURCE_DEDUP_WINDOW_MS,
        ): DeduplicationResult {
            if (incomingPlays.isEmpty()) return DeduplicationResult(emptyList(), emptyList())
            val incomingIsLocal = isLocalPlaySource(incomingSource)
            val accepted = mutableListOf<Pair<String, Long>>()
            val reconciled = mutableListOf<ReconciledLocalPlay>()
            val usedCrossSourceIndices = HashSet<Int>()

            for ((trackId, playedAtMs) in incomingPlays.sortedBy { it.second }) {
                val dupInBatch = accepted.any { (tid, ts) ->
                    tid == trackId && abs(ts - playedAtMs) <= sameSourceWindowMs
                }
                if (dupInBatch) continue

                val dupSameSource = existingEvents.any { ev ->
                    ev.trackId == trackId &&
                        isLocalPlaySource(ev.source) == incomingIsLocal &&
                        abs(ev.playedAt - playedAtMs) <= sameSourceWindowMs
                }
                if (dupSameSource) continue

                var bestIdx = -1
                var bestDelta = Long.MAX_VALUE
                for (i in existingEvents.indices) {
                    if (i in usedCrossSourceIndices) continue
                    val ev = existingEvents[i]
                    if (ev.trackId != trackId) continue
                    if (isLocalPlaySource(ev.source) == incomingIsLocal) continue
                    val delta = abs(ev.playedAt - playedAtMs)
                    if (delta <= crossSourceWindowMs && delta < bestDelta) {
                        bestDelta = delta
                        bestIdx = i
                    }
                }
                if (bestIdx >= 0) {
                    usedCrossSourceIndices.add(bestIdx)
                    val matchedExisting = existingEvents[bestIdx]
                    if (!incomingIsLocal && matchedExisting.id > 0L) {
                        reconciled.add(
                            ReconciledLocalPlay(
                                eventId = matchedExisting.id,
                                trackId = trackId,
                                apiPlayedAtMs = playedAtMs,
                            ),
                        )
                    }
                    continue
                }

                accepted.add(trackId to playedAtMs)
            }

            return DeduplicationResult(
                newPlays = accepted,
                reconciledLocalPlays = reconciled,
            )
        }

        /**
         * Derives the small-session coalescing floor from a configured [maxBatchTracks] cap:
         * returns [MIN_BATCH_TRACKS] (20) for the default 35 cap, and scales proportionally
         * (~58% of max, e.g., 12 for 20, 29 for 50) for custom limits.
         */
        fun deriveMinBatchTracks(maxBatchTracks: Int): Int {
            val clampedMax = maxBatchTracks.coerceAtLeast(1)
            if (clampedMax == MAX_BATCH_TRACKS) return MIN_BATCH_TRACKS
            return (clampedMax * 0.58).roundToInt().coerceIn(1, clampedMax)
        }

        /**
         * Pure retention filter for past (`COMPLETED` / `DISMISSED`) sessions:
         * keeps only rows where both `rankIndex < maxKeep` (newest by `endedAt`) AND
         * `endedAt >= nowMs - maxAgeDays`. `PENDING` sessions are always excluded from pruning.
         */
        fun selectPastSessionIdsToPrune(
            allSessions: List<RankingSessionEntity>,
            nowMs: Long = System.currentTimeMillis(),
            maxKeep: Int = MAX_PAST_SESSIONS,
            maxAgeDays: Int = PAST_SESSION_MAX_AGE_DAYS,
        ): List<String> {
            val safeKeep = maxKeep.coerceAtLeast(0)
            val cutoffMs = nowMs - maxAgeDays.coerceAtLeast(0).toLong() * MS_PER_DAY
            val pastSortedNewestFirst = allSessions
                .filter { it.status != RankingSessionEntity.STATUS_PENDING }
                .sortedWith(
                    compareByDescending<RankingSessionEntity> { it.endedAt }
                        .thenByDescending { it.startedAt }
                        .thenBy { it.sessionId },
                )
            val toDelete = mutableListOf<String>()
            pastSortedNewestFirst.forEachIndexed { index, session ->
                if (index >= safeKeep || session.endedAt < cutoffMs) {
                    toDelete.add(session.sessionId)
                }
            }
            return toDelete
        }

        data class GroupedSessionResult(
            val sessionsToUpsert: List<RankingSessionEntity>,
            val eventsToInsert: List<PlayEventEntity>,
            val sessionReassignments: Map<String, String> = emptyMap(),
            val sessionIdsToDelete: List<String> = emptyList(),
            val eventReassignments: Map<Long, String> = emptyMap(),
        )

        private data class WorkingSession(
            var entity: RankingSessionEntity,
            val trackIds: MutableSet<String>,
            val existedInDb: Boolean,
            var dirty: Boolean,
        )

        /**
         * Three-stage session grouper with a hard [maxBatchTracks] (35) distinct-track cap:
         * 0. **Split oversized existing pending sessions**: any unstarted, unlocked PENDING session
         *    that already holds > [maxBatchTracks] distinct tracks is split into chunks of <= 35
         *    tracks in the order the app learned about each play (`PlayEventEntity.id ASC`).
         * 1. **Capped clustering & insertion**: incoming plays (even if timestamps arrive out of
         *    order from Spotify's `/recently-played` API) fill eligible unstarted, unlocked sessions
         *    up to at most [maxBatchTracks] distinct tracks, spilling overflow into fresh sessions
         *    of up to [maxBatchTracks] tracks each.
         * 2. **Small-session batch coalescing**: unstarted, unlocked PENDING sessions below
         *    [minBatchTracks] (default 20) distinct tracks coalesce into batches targeting
         *    `[minBatchTracks..maxBatchTracks]` (20–35 distinct tracks) without ever exceeding
         *    [maxBatchTracks].
         */
        fun groupPlaysIntoSessions(
            newPlays: List<Pair<String, Long>>,
            existingPendingSessions: List<RankingSessionEntity>,
            existingEvents: List<PlayEventEntity>,
            minBatchTracks: Int = MIN_BATCH_TRACKS,
            maxBatchTracks: Int = MAX_BATCH_TRACKS,
            source: String = PlayEventEntity.SOURCE_SPOTIFY_API,
            lockedSessionIds: Set<String> = emptySet(),
            sessionTrackCooldownMs: Long = SESSION_TRACK_COOLDOWN_MS,
        ): GroupedSessionResult {
            val effectiveMin = minBatchTracks.coerceAtLeast(1)
            val effectiveMax = maxBatchTracks.coerceAtLeast(effectiveMin)

            val eventsBySession = existingEvents
                .filter { !it.sessionId.isNullOrBlank() }
                .groupBy { it.sessionId!! }

            val workingById = LinkedHashMap<String, WorkingSession>()
            for (pending in existingPendingSessions) {
                val existingTracks = eventsBySession[pending.sessionId]
                    .orEmpty()
                    .map { it.trackId }
                    .toMutableSet()
                workingById[pending.sessionId] = WorkingSession(
                    entity = pending,
                    trackIds = existingTracks,
                    existedInDb = true,
                    dirty = false,
                )
            }

            val rawEventReassignments = LinkedHashMap<Long, String>()

            // Stage 0: Split any existing unstarted, unlocked PENDING session exceeding effectiveMax (50)
            // into chunks of <= effectiveMax distinct tracks in play-discovery order (`id ASC`).
            val initialSessionIds = workingById.keys.toList()
            for (sid in initialSessionIds) {
                val working = workingById[sid] ?: continue
                if (working.entity.comparisonsDone > 0 || sid in lockedSessionIds) continue
                if (working.trackIds.size <= effectiveMax) continue

                val sessionEvents = eventsBySession[sid].orEmpty()
                if (sessionEvents.isEmpty()) continue

                val orderedEvents = sessionEvents.sortedBy { it.id }
                val chunkEvents = mutableListOf<MutableList<PlayEventEntity>>()
                val chunkTrackSets = mutableListOf<MutableSet<String>>()
                val trackToChunkIdx = HashMap<String, Int>()

                for (ev in orderedEvents) {
                    val existingChunkIdx = trackToChunkIdx[ev.trackId]
                    if (existingChunkIdx != null) {
                        chunkEvents[existingChunkIdx].add(ev)
                    } else {
                        if (chunkEvents.isEmpty() || chunkTrackSets.last().size >= effectiveMax) {
                            chunkEvents.add(mutableListOf())
                            chunkTrackSets.add(linkedSetOf())
                        }
                        val idx = chunkEvents.lastIndex
                        trackToChunkIdx[ev.trackId] = idx
                        chunkEvents[idx].add(ev)
                        chunkTrackSets[idx].add(ev.trackId)
                    }
                }

                if (chunkEvents.size <= 1) continue

                // Keep chunk 0 in the original session ID
                val firstEvents = chunkEvents[0]
                val firstTracks = chunkTrackSets[0]
                working.trackIds.clear()
                working.trackIds.addAll(firstTracks)
                working.entity = working.entity.copy(
                    startedAt = firstEvents.minOf { it.playedAt },
                    endedAt = firstEvents.maxOf { it.playedAt },
                    trackCount = firstTracks.size,
                )
                working.dirty = true

                // Spawn fresh pending sessions for chunks 1..N (each <= effectiveMax tracks)
                for (i in 1 until chunkEvents.size) {
                    val overflowEvents = chunkEvents[i]
                    val overflowTracks = chunkTrackSets[i]
                    val chunkStart = overflowEvents.minOf { it.playedAt }
                    val chunkEnd = overflowEvents.maxOf { it.playedAt }
                    val newSessionId = "sess_${chunkStart}_${UUID.randomUUID().toString().take(6)}"
                    workingById[newSessionId] = WorkingSession(
                        entity = RankingSessionEntity(
                            sessionId = newSessionId,
                            startedAt = chunkStart,
                            endedAt = chunkEnd,
                            status = RankingSessionEntity.STATUS_PENDING,
                            trackCount = overflowTracks.size,
                            comparisonsDone = 0,
                        ),
                        trackIds = overflowTracks,
                        existedInDb = false,
                        dirty = true,
                    )
                    for (ev in overflowEvents) {
                        if (ev.id > 0L) {
                            rawEventReassignments[ev.id] = newSessionId
                        }
                    }
                }
            }

            val eventsToInsert = mutableListOf<PlayEventEntity>()

            // Track all session-attached plays per track (PENDING, COMPLETED, DISMISSED, plus Stage 0 splits)
            // so a song is placed into at most one listening session per [sessionTrackCooldownMs] (1 hour).
            val sessionPlaysByTrack = HashMap<String, MutableList<Pair<String, Long>>>()
            for (ev in existingEvents) {
                val rawSid = ev.sessionId?.takeIf { it.isNotBlank() } ?: continue
                val effectiveSid = rawEventReassignments[ev.id] ?: rawSid
                sessionPlaysByTrack.getOrPut(ev.trackId) { mutableListOf() }
                    .add(effectiveSid to ev.playedAt)
            }

            fun isBlockedByOtherSessionCooldown(
                trackId: String,
                playedAt: Long,
                targetSessionId: String?,
            ): Boolean {
                if (sessionTrackCooldownMs <= 0L) return false
                val priorSessionPlays = sessionPlaysByTrack[trackId] ?: return false
                return priorSessionPlays.any { (sid, ts) ->
                    sid != targetSessionId && abs(playedAt - ts) <= sessionTrackCooldownMs
                }
            }

            fun recordSessionPlay(trackId: String, sessionId: String, playedAt: Long) {
                sessionPlaysByTrack.getOrPut(trackId) { mutableListOf() }
                    .add(sessionId to playedAt)
            }

            fun createNewWorkingSession(firstPlay: Pair<String, Long>): WorkingSession {
                val (trackId, playedAt) = firstPlay
                val sessionId = "sess_${playedAt}_${UUID.randomUUID().toString().take(6)}"
                val created = WorkingSession(
                    entity = RankingSessionEntity(
                        sessionId = sessionId,
                        startedAt = playedAt,
                        endedAt = playedAt,
                        status = RankingSessionEntity.STATUS_PENDING,
                        trackCount = 1,
                        comparisonsDone = 0,
                    ),
                    trackIds = linkedSetOf(trackId),
                    existedInDb = false,
                    dirty = true,
                )
                workingById[sessionId] = created
                return created
            }

            fun hasCapacityFor(session: WorkingSession, trackId: String): Boolean {
                if (trackId in session.trackIds) return true
                return effectiveTrackCount(session) < effectiveMax
            }

            fun appendPlayToSession(session: WorkingSession, trackId: String, playedAt: Long) {
                val hadZeroTrackSet = session.trackIds.isEmpty() && session.entity.trackCount > 0
                val addedNew = session.trackIds.add(trackId)
                val updatedCount = if (hadZeroTrackSet) {
                    session.entity.trackCount + if (addedNew) 1 else 0
                } else {
                    session.trackIds.size
                }
                session.entity = session.entity.copy(
                    startedAt = minOf(session.entity.startedAt, playedAt),
                    endedAt = maxOf(session.entity.endedAt, playedAt),
                    trackCount = updatedCount,
                )
                session.dirty = true
                eventsToInsert.add(
                    PlayEventEntity(
                        trackId = trackId,
                        playedAt = playedAt,
                        sessionId = session.entity.sessionId,
                        source = source,
                        isRanked = false,
                    ),
                )
            }

            // Stage 1: Contiguous clustering with hard <= effectiveMax cap per session and 1-hour
            // cross-session per-song cooldown. Plays suppressed from creating/joining a second
            // session within 1 hour are still persisted with `sessionId = null` so playCount,
            // Effective Score, and Ear Fatigue remain accurate.
            if (newPlays.isNotEmpty()) {
                val clusters = mutableListOf<MutableList<Pair<String, Long>>>()

                for (play in newPlays) {
                    val current = clusters.lastOrNull()
                    if (current == null || abs(play.second - current.last().second) > SESSION_GAP_MS) {
                        clusters.add(mutableListOf(play))
                    } else {
                        current.add(play)
                    }
                }

                for (cluster in clusters) {
                    val clusterStart = cluster.minOf { it.second }
                    val clusterEnd = cluster.maxOf { it.second }

                    var activeTarget: WorkingSession? = workingById.values.firstOrNull { w ->
                        if (w.entity.comparisonsDone > 0 || w.entity.sessionId in lockedSessionIds) {
                            return@firstOrNull false
                        }
                        if (effectiveTrackCount(w) >= effectiveMax) {
                            return@firstOrNull false
                        }
                        val pending = w.entity
                        val closeAfterEnd = clusterStart >= pending.startedAt &&
                            (clusterStart - pending.endedAt) <= SESSION_GAP_MS
                        val closeBeforeStart = clusterEnd <= pending.endedAt &&
                            (pending.startedAt - clusterEnd) <= SESSION_GAP_MS
                        val overlaps = clusterStart <= pending.endedAt && clusterEnd >= pending.startedAt
                        closeAfterEnd || closeBeforeStart || overlaps
                    }

                    for (play in cluster) {
                        val (trackId, playedAt) = play
                        val current = activeTarget
                        if (current != null && hasCapacityFor(current, trackId)) {
                            val alreadyInThisSession = trackId in current.trackIds
                            if (!alreadyInThisSession &&
                                isBlockedByOtherSessionCooldown(
                                    trackId = trackId,
                                    playedAt = playedAt,
                                    targetSessionId = current.entity.sessionId,
                                )
                            ) {
                                eventsToInsert.add(
                                    PlayEventEntity(
                                        trackId = trackId,
                                        playedAt = playedAt,
                                        sessionId = null,
                                        source = source,
                                        isRanked = false,
                                    ),
                                )
                            } else {
                                appendPlayToSession(current, trackId, playedAt)
                                recordSessionPlay(trackId, current.entity.sessionId, playedAt)
                            }
                        } else {
                            if (isBlockedByOtherSessionCooldown(
                                    trackId = trackId,
                                    playedAt = playedAt,
                                    targetSessionId = null,
                                )
                            ) {
                                eventsToInsert.add(
                                    PlayEventEntity(
                                        trackId = trackId,
                                        playedAt = playedAt,
                                        sessionId = null,
                                        source = source,
                                        isRanked = false,
                                    ),
                                )
                            } else {
                                val fresh = createNewWorkingSession(play)
                                eventsToInsert.add(
                                    PlayEventEntity(
                                        trackId = trackId,
                                        playedAt = playedAt,
                                        sessionId = fresh.entity.sessionId,
                                        source = source,
                                        isRanked = false,
                                    ),
                                )
                                recordSessionPlay(trackId, fresh.entity.sessionId, playedAt)
                                activeTarget = fresh
                            }
                        }
                    }
                }
            }

            // Stage 2: Coalesce unstarted sessions below `effectiveMin` (20) into 20–35 track batches
            val absorbedInto = LinkedHashMap<String, String>()
            val dbSessionIdsToDelete = linkedSetOf<String>()

            if (effectiveMin > 1) {
                val candidates = workingById.values.toList()
                val openSmallBuckets = mutableListOf<WorkingSession>()

                for (session in candidates) {
                    if (session.entity.comparisonsDone > 0 || session.entity.sessionId in lockedSessionIds) continue
                    val distinctCount = effectiveTrackCount(session)
                    if (distinctCount >= effectiveMin) continue

                    // Find the oldest open <30 bucket that can absorb this session within <= maxBatchTracks
                    val targetIdx = openSmallBuckets.indexOfFirst { bucket ->
                        combinedDistinctCount(bucket, session) <= effectiveMax
                    }

                    if (targetIdx >= 0) {
                        val target = openSmallBuckets[targetIdx]
                        target.trackIds.addAll(session.trackIds)
                        val newCount = if (target.trackIds.isNotEmpty()) {
                            target.trackIds.size
                        } else {
                            target.entity.trackCount + session.entity.trackCount
                        }
                        target.entity = target.entity.copy(
                            startedAt = minOf(target.entity.startedAt, session.entity.startedAt),
                            endedAt = maxOf(target.entity.endedAt, session.entity.endedAt),
                            trackCount = newCount,
                        )
                        target.dirty = true

                        val absorbedId = session.entity.sessionId
                        val targetId = target.entity.sessionId
                        absorbedInto[absorbedId] = targetId
                        if (session.existedInDb) {
                            dbSessionIdsToDelete.add(absorbedId)
                        }
                        workingById.remove(absorbedId)

                        // Once a bucket reaches >= 30 tracks, close it so future plays start a new batch
                        if (newCount >= effectiveMin) {
                            openSmallBuckets.removeAt(targetIdx)
                        }
                    } else {
                        openSmallBuckets.add(session)
                    }
                }
            }

            fun resolveFinalId(id: String): String {
                var current = id
                var guard = 0
                while (current in absorbedInto && guard < 100) {
                    current = absorbedInto.getValue(current)
                    guard++
                }
                return current
            }

            val remappedEvents = if (absorbedInto.isEmpty()) {
                eventsToInsert
            } else {
                eventsToInsert.map { ev ->
                    val sid = ev.sessionId
                    if (sid != null && sid in absorbedInto) {
                        ev.copy(sessionId = resolveFinalId(sid))
                    } else {
                        ev
                    }
                }
            }

            val resolvedEventReassignments = if (rawEventReassignments.isEmpty()) {
                emptyMap()
            } else {
                rawEventReassignments.mapValues { (_, targetSid) -> resolveFinalId(targetSid) }
            }

            val dbReassignments = LinkedHashMap<String, String>()
            for (deletedId in dbSessionIdsToDelete) {
                val finalTarget = resolveFinalId(deletedId)
                if (finalTarget != deletedId) {
                    dbReassignments[deletedId] = finalTarget
                }
            }

            val sessionsToUpsert = workingById.values
                .filter { it.dirty }
                .map { it.entity }

            return GroupedSessionResult(
                sessionsToUpsert = sessionsToUpsert,
                eventsToInsert = remappedEvents,
                sessionReassignments = dbReassignments,
                sessionIdsToDelete = dbSessionIdsToDelete.toList(),
                eventReassignments = resolvedEventReassignments,
            )
        }

        private fun effectiveTrackCount(session: WorkingSession): Int =
            if (session.trackIds.isNotEmpty()) session.trackIds.size else session.entity.trackCount

        private fun combinedDistinctCount(a: WorkingSession, b: WorkingSession): Int {
            if (a.trackIds.isEmpty() && b.trackIds.isEmpty()) {
                return a.entity.trackCount + b.entity.trackCount
            }
            var overlap = 0
            for (id in b.trackIds) {
                if (id in a.trackIds) overlap++
            }
            val countA = effectiveTrackCount(a)
            val countB = effectiveTrackCount(b)
            return countA + countB - overlap
        }
    }
}
