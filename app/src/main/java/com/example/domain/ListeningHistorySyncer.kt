package com.example.domain

import com.example.data.api.RecentlyPlayedItem
import com.example.data.api.SpotifyApiClient
import com.example.data.db.PlayEventEntity
import com.example.data.db.RankerDao
import com.example.data.db.RankingSessionEntity
import com.example.data.mock.OfflineMockDataProvider
import com.example.data.store.AppSettingsStore
import java.util.UUID
import kotlin.math.abs

data class HistorySyncSummary(
    val fetchedItems: Int,
    val matchedSeededPlays: Int,
    val newPlayEventsSaved: Int,
    val sessionsCreatedOrUpdated: Int,
    val usedMockData: Boolean,
)

/**
 * Phase 2 Passive Listening History Syncer:
 * - Polls GET /v1/me/player/recently-played?limit=50 with `after` cursor (or uses deterministic
 *   Offline Mock Dev Mode sessions with 0 API calls)
 * - Deduplicates play events within a +-45s window per track (Phase 4 NotificationListener-ready)
 * - Groups contiguous plays separated by <= 45 minutes into RankingSessionEntity records
 * - Updates TrackElo.playCount and TrackElo.lastPlayedAt WITHOUT touching Elo or RD
 *   (strictly decoupling listening momentum from taste)
 */
class ListeningHistorySyncer(
    private val apiClient: SpotifyApiClient,
    private val mockDataProvider: OfflineMockDataProvider,
    private val rankerDao: RankerDao,
    private val settingsStore: AppSettingsStore,
) {
    suspend fun syncRecentlyPlayed(
        accessToken: String?,
        mockDevModeEnabled: Boolean,
        nowMs: Long = System.currentTimeMillis(),
    ): HistorySyncSummary {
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
        val existingEvents = rankerDao.getAllPlayEventsOnce()
        val existingSessions = rankerDao.getAllSessionsOnce()

        // Match only plays that belong to seeded tracks, and deduplicate within +-45 seconds
        val matchedNewPlays = mutableListOf<Pair<String, Long>>()
        var matchedTotal = 0

        for (item in fetchedItems.sortedBy { it.playedAtMs }) {
            val matchedTrackId = when {
                item.track.id in tracksById -> item.track.id
                item.track.linkedFromId != null && item.track.linkedFromId in tracksById -> item.track.linkedFromId
                else -> null
            } ?: continue

            matchedTotal += 1

            val alreadyLogged = existingEvents.any { ev ->
                ev.trackId == matchedTrackId && abs(ev.playedAt - item.playedAtMs) <= DEDUP_WINDOW_MS
            } || matchedNewPlays.any { (tid, ts) ->
                tid == matchedTrackId && abs(ts - item.playedAtMs) <= DEDUP_WINDOW_MS
            }

            if (!alreadyLogged) {
                matchedNewPlays.add(matchedTrackId to item.playedAtMs)
            }
        }

        if (matchedNewPlays.isEmpty()) {
            if (!mockDevModeEnabled) {
                settingsStore.updateHistorySyncCursor(newCursorMs, nowMs)
            }
            return HistorySyncSummary(
                fetchedItems = fetchedItems.size,
                matchedSeededPlays = matchedTotal,
                newPlayEventsSaved = 0,
                sessionsCreatedOrUpdated = 0,
                usedMockData = mockDevModeEnabled,
            )
        }

        val grouped = groupPlaysIntoSessions(
            newPlays = matchedNewPlays,
            existingPendingSessions = existingSessions.filter { it.status == RankingSessionEntity.STATUS_PENDING },
            existingEvents = existingEvents,
        )

        // Persist sessions & play events
        if (grouped.sessionsToUpsert.isNotEmpty()) {
            rankerDao.insertSessions(grouped.sessionsToUpsert)
        }
        if (grouped.eventsToInsert.isNotEmpty()) {
            rankerDao.insertPlayEvents(grouped.eventsToInsert)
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

        return HistorySyncSummary(
            fetchedItems = fetchedItems.size,
            matchedSeededPlays = matchedTotal,
            newPlayEventsSaved = grouped.eventsToInsert.size,
            sessionsCreatedOrUpdated = grouped.sessionsToUpsert.size,
            usedMockData = mockDevModeEnabled,
        )
    }

    companion object {
        const val SESSION_GAP_MS = 45L * 60L * 1000L // 45 minutes
        const val DEDUP_WINDOW_MS = 45L * 1000L // +-45 seconds

        data class GroupedSessionResult(
            val sessionsToUpsert: List<RankingSessionEntity>,
            val eventsToInsert: List<PlayEventEntity>,
        )

        /**
         * Pure 45-minute session grouper:
         * - Contiguous plays separated by <= 45 minutes merge into the same session
         * - If a cluster starts within 45 minutes of an existing PENDING session's `endedAt`,
         *   it extends that pending session instead of creating a fragmented duplicate.
         */
        fun groupPlaysIntoSessions(
            newPlays: List<Pair<String, Long>>,
            existingPendingSessions: List<RankingSessionEntity>,
            existingEvents: List<PlayEventEntity>,
        ): GroupedSessionResult {
            if (newPlays.isEmpty()) return GroupedSessionResult(emptyList(), emptyList())

            val sorted = newPlays.sortedBy { it.second }
            val clusters = mutableListOf<MutableList<Pair<String, Long>>>()

            for (play in sorted) {
                val current = clusters.lastOrNull()
                if (current == null || play.second - current.last().second > SESSION_GAP_MS) {
                    clusters.add(mutableListOf(play))
                } else {
                    current.add(play)
                }
            }

            val pendingById = existingPendingSessions.associateBy { it.sessionId }.toMutableMap()
            val trackIdsBySession = existingEvents
                .filter { !it.sessionId.isNullOrBlank() }
                .groupBy { it.sessionId!! }
                .mapValues { (_, list) -> list.map { it.trackId }.toMutableSet() }
                .toMutableMap()

            val sessionsToUpsert = linkedMapOf<String, RankingSessionEntity>()
            val eventsToInsert = mutableListOf<PlayEventEntity>()

            for (cluster in clusters) {
                val clusterStart = cluster.first().second
                val clusterEnd = cluster.last().second

                val mergeTarget = pendingById.values.firstOrNull { pending ->
                    val closeAfterEnd = clusterStart >= pending.startedAt &&
                        (clusterStart - pending.endedAt) <= SESSION_GAP_MS
                    val closeBeforeStart = clusterEnd <= pending.endedAt &&
                        (pending.startedAt - clusterEnd) <= SESSION_GAP_MS
                    val overlaps = clusterStart <= pending.endedAt && clusterEnd >= pending.startedAt
                    closeAfterEnd || closeBeforeStart || overlaps
                }

                val sessionId = mergeTarget?.sessionId ?: "sess_${clusterStart}_${UUID.randomUUID().toString().take(6)}"
                val trackSet = trackIdsBySession.getOrPut(sessionId) { mutableSetOf() }
                cluster.forEach { trackSet.add(it.first) }

                val updatedSession = if (mergeTarget != null) {
                    mergeTarget.copy(
                        startedAt = minOf(mergeTarget.startedAt, clusterStart),
                        endedAt = maxOf(mergeTarget.endedAt, clusterEnd),
                        trackCount = trackSet.size,
                    )
                } else {
                    RankingSessionEntity(
                        sessionId = sessionId,
                        startedAt = clusterStart,
                        endedAt = clusterEnd,
                        status = RankingSessionEntity.STATUS_PENDING,
                        trackCount = trackSet.size,
                        comparisonsDone = 0,
                    )
                }

                pendingById[sessionId] = updatedSession
                sessionsToUpsert[sessionId] = updatedSession

                for ((trackId, playedAt) in cluster) {
                    eventsToInsert.add(
                        PlayEventEntity(
                            trackId = trackId,
                            playedAt = playedAt,
                            sessionId = sessionId,
                            source = PlayEventEntity.SOURCE_SPOTIFY_API,
                            isRanked = false,
                        ),
                    )
                }
            }

            return GroupedSessionResult(
                sessionsToUpsert = sessionsToUpsert.values.toList(),
                eventsToInsert = eventsToInsert,
            )
        }
    }
}
