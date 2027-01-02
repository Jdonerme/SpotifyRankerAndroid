package com.example.data.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import kotlinx.coroutines.flow.Flow

data class TierCountRow(
    val currentTier: Int,
    val trackCount: Int,
)

data class SnapshotSummaryRow(
    val playlistId: String,
    val snapshotId: String,
    val playlistName: String?,
    val trackCount: Int,
    val cachedAt: Long,
)

data class TrackRecentPlayRow(
    val trackId: String,
    val recentPlays: Int,
)

data class TrackPlayTimestampRow(
    val trackId: String,
    val playedAt: Long,
)

data class CalibrationCountsRow(
    val artistCount: Int = 0,
    val albumCount: Int = 0,
    val songCount: Int = 0,
    val convergenceCount: Int = 0,
) {
    val totalMatchups: Int
        get() = artistCount + albumCount + songCount

    val totalRows: Int
        get() = totalMatchups + convergenceCount
}

@Dao
interface RankerDao {
    @Query(
        """
        SELECT * FROM track_elo
        ORDER BY elo DESC,
                 CASE WHEN tier1Position IS NULL THEN 1 ELSE 0 END ASC,
                 tier1Position ASC,
                 title COLLATE NOCASE ASC
        """
    )
    fun observeAllTracks(): Flow<List<TrackEloEntity>>

    @Query("SELECT COUNT(*) FROM track_elo")
    fun observeTrackCount(): Flow<Int>

    @Query("SELECT COUNT(*) FROM track_elo")
    suspend fun getTrackCountOnce(): Int

    @Query(
        """
        SELECT MAX(ts) FROM (
            SELECT MAX(updatedAt) AS ts FROM track_elo
            UNION ALL
            SELECT MAX(playedAt) AS ts FROM play_event
            UNION ALL
            SELECT MAX(createdAt) AS ts FROM comparison_log
            UNION ALL
            SELECT MAX(endedAt) AS ts FROM ranking_session
            UNION ALL
            SELECT MAX(updatedAt) AS ts FROM favorite_entity_elo
            UNION ALL
            SELECT MAX(createdAt) AS ts FROM entity_comparison_log
        )
        """
    )
    suspend fun getLatestDataChangeTimestampMs(): Long?

    @Query(
        """
        SELECT
            (SELECT COUNT(*) FROM track_elo) || ':' ||
            COALESCE((SELECT MAX(updatedAt) FROM track_elo), 0) || '|' ||
            (SELECT COUNT(*) FROM play_event) || ':' ||
            COALESCE((SELECT MAX(playedAt) FROM play_event), 0) || '|' ||
            (SELECT COUNT(*) FROM comparison_log) || ':' ||
            COALESCE((SELECT MAX(id) FROM comparison_log), 0) || '|' ||
            (SELECT COUNT(*) FROM ranking_session) || ':' ||
            COALESCE((SELECT MAX(comparisonsDone) FROM ranking_session), 0) || '|' ||
            (SELECT COUNT(*) FROM favorite_entity_elo) || ':' ||
            COALESCE((SELECT MAX(updatedAt) FROM favorite_entity_elo), 0) || '|' ||
            (SELECT COUNT(*) FROM entity_comparison_log) || ':' ||
            COALESCE((SELECT MAX(id) FROM entity_comparison_log), 0) || '|' ||
            (SELECT COUNT(*) FROM playlist_snapshot) || ':' ||
            COALESCE((SELECT MAX(cachedAt) FROM playlist_snapshot), 0)
        """
    )
    fun observeDataMutationFingerprint(): Flow<String>

    @Query("SELECT currentTier, COUNT(*) AS trackCount FROM track_elo GROUP BY currentTier")
    fun observeTierCounts(): Flow<List<TierCountRow>>

    @Query("SELECT * FROM track_elo")
    suspend fun getAllTracksOnce(): List<TrackEloEntity>

    @Query("SELECT * FROM play_event ORDER BY playedAt DESC")
    suspend fun getAllPlayEventsOnce(): List<PlayEventEntity>

    @Query("SELECT * FROM ranking_session ORDER BY endedAt DESC")
    suspend fun getAllSessionsOnce(): List<RankingSessionEntity>

    @Query("SELECT * FROM comparison_log ORDER BY createdAt DESC")
    suspend fun getAllComparisonLogsOnce(): List<ComparisonLogEntity>

    @Query("SELECT * FROM comparison_log ORDER BY createdAt DESC")
    fun observeAllComparisonLogs(): Flow<List<ComparisonLogEntity>>

    @Query("SELECT COUNT(*) + 1 FROM track_elo WHERE elo > :elo")
    suspend fun getGlobalRankForElo(elo: Double): Int

    @Query(
        "UPDATE track_elo SET peakRank = :peakRank, peakRankAt = :peakRankAt " +
            "WHERE trackId = :trackId AND (peakRank IS NULL OR :peakRank < peakRank)",
    )
    suspend fun updateTrackPeakRankIfBetter(trackId: String, peakRank: Int, peakRankAt: Long)

    @Query(
        "UPDATE track_elo SET genresSerialized = :genresSerialized, " +
            "genresManualOverride = :manualOverride, genreEnrichedAt = :enrichedAt " +
            "WHERE trackId = :trackId",
    )
    suspend fun updateTrackManualGenres(
        trackId: String,
        genresSerialized: String?,
        manualOverride: Boolean,
        enrichedAt: Long,
    )

    @Query(
        "UPDATE track_elo SET genresSerialized = :genresSerialized, " +
            "genresManualOverride = :manualOverride, genreEnrichedAt = :enrichedAt " +
            "WHERE trackId IN (:trackIds)",
    )
    suspend fun updateTracksManualGenresChunk(
        trackIds: List<String>,
        genresSerialized: String?,
        manualOverride: Boolean,
        enrichedAt: Long,
    )

    @Transaction
    suspend fun updateTracksManualGenresChunked(
        trackIds: List<String>,
        genresSerialized: String?,
        manualOverride: Boolean,
        enrichedAt: Long,
    ) {
        for (chunk in trackIds.distinct().chunked(500)) {
            updateTracksManualGenresChunk(chunk, genresSerialized, manualOverride, enrichedAt)
        }
    }

    @Query(
        "UPDATE track_elo SET genresSerialized = NULL, genreEnrichedAt = NULL " +
            "WHERE genresManualOverride = 0",
    )
    suspend fun clearAutoTaggedGenres(): Int

    @Query(
        "UPDATE track_elo SET songwritersSerialized = NULL, producersSerialized = NULL, creditsEnrichedAt = NULL",
    )
    suspend fun clearSongCredits(): Int

    @Query("SELECT COUNT(*) FROM play_event WHERE trackId = :trackId AND playedAt >= :sinceMs")
    suspend fun countRecentPlays(trackId: String, sinceMs: Long): Int

    @Query("SELECT trackId, COUNT(*) AS recentPlays FROM play_event WHERE playedAt >= :sinceMs GROUP BY trackId")
    fun observeRecentPlayCountsSince(sinceMs: Long): Flow<List<TrackRecentPlayRow>>

    @Query("SELECT trackId, COUNT(*) AS recentPlays FROM play_event WHERE playedAt >= :sinceMs GROUP BY trackId")
    suspend fun getRecentPlayCountsSinceOnce(sinceMs: Long): List<TrackRecentPlayRow>

    @Query("SELECT trackId, playedAt FROM play_event WHERE playedAt >= :sinceMs")
    fun observeRecentPlayTimestampsSince(sinceMs: Long): Flow<List<TrackPlayTimestampRow>>

    @Query("SELECT trackId, playedAt FROM play_event WHERE playedAt >= :sinceMs")
    suspend fun getRecentPlayTimestampsSinceOnce(sinceMs: Long): List<TrackPlayTimestampRow>

    @Query("UPDATE track_elo SET currentTier = :newTier, tier1Position = :tier1Position, updatedAt = :updatedAt WHERE trackId = :trackId")
    suspend fun updateTrackTier(trackId: String, newTier: Int, tier1Position: Int?, updatedAt: Long)

    @Query("UPDATE track_elo SET tier1Position = :position, updatedAt = :updatedAt WHERE trackId = :trackId")
    suspend fun updateTier1Position(trackId: String, position: Int?, updatedAt: Long)

    @Query("SELECT COUNT(*) FROM track_elo WHERE albumUpgradeCheckedAt IS NOT NULL")
    fun observeAlbumUpgradeCheckedCount(): Flow<Int>

    @Query("UPDATE track_elo SET albumUpgradeCheckedAt = :checkedAt WHERE trackId IN (:trackIds)")
    suspend fun markAlbumUpgradeCheckedChunk(trackIds: List<String>, checkedAt: Long)

    @Transaction
    suspend fun markAlbumUpgradeChecked(trackIds: Collection<String>, checkedAt: Long) {
        if (trackIds.isEmpty()) return
        for (chunk in trackIds.distinct().chunked(500)) {
            markAlbumUpgradeCheckedChunk(chunk, checkedAt)
        }
    }

    @Query("UPDATE track_elo SET albumUpgradeCheckedAt = NULL WHERE resolvedAlbumId IS NULL")
    suspend fun clearUnmatchedAlbumUpgradeChecked()

    // PlaylistSnapshot (snapshot_id caching — Phase 1A)
    @Query("SELECT * FROM playlist_snapshot WHERE playlistId = :playlistId LIMIT 1")
    suspend fun getSnapshot(playlistId: String): PlaylistSnapshotEntity?

    @Query("SELECT * FROM playlist_snapshot ORDER BY cachedAt DESC")
    suspend fun getAllSnapshotsOnce(): List<PlaylistSnapshotEntity>

    @Query("SELECT playlistId, snapshotId, playlistName, trackCount, cachedAt FROM playlist_snapshot ORDER BY cachedAt DESC")
    fun observeSnapshotSummaries(): Flow<List<SnapshotSummaryRow>>

    @Query("SELECT * FROM playlist_snapshot ORDER BY cachedAt DESC")
    fun observeAllSnapshots(): Flow<List<PlaylistSnapshotEntity>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertSnapshot(snapshot: PlaylistSnapshotEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertSnapshots(snapshots: List<PlaylistSnapshotEntity>)

    @Query("DELETE FROM playlist_snapshot WHERE playlistId = :playlistId")
    suspend fun deleteSnapshot(playlistId: String)

    @Query("DELETE FROM playlist_snapshot")
    suspend fun clearSnapshots()

    @Query("SELECT * FROM track_elo WHERE trackId = :trackId LIMIT 1")
    suspend fun getTrackById(trackId: String): TrackEloEntity?

    @Query(
        "SELECT * FROM track_elo WHERE LOWER(title) LIKE :titlePattern OR LOWER(artist) LIKE :artistPattern"
    )
    suspend fun findCandidateTracksForOfflineMatch(
        titlePattern: String,
        artistPattern: String,
    ): List<TrackEloEntity>

    @Query("SELECT * FROM track_elo WHERE trackId IN (:trackIds)")
    suspend fun getTracksByIds(trackIds: List<String>): List<TrackEloEntity>

    @Query("SELECT * FROM track_elo WHERE trackId IN (:trackIds)")
    fun observeTracksByIds(trackIds: List<String>): Flow<List<TrackEloEntity>>

    @Query("SELECT * FROM play_event ORDER BY playedAt DESC")
    fun observeAllPlayEvents(): Flow<List<PlayEventEntity>>

    @Query("SELECT * FROM play_event WHERE sessionId = :sessionId ORDER BY playedAt ASC")
    suspend fun getPlayEventsForSession(sessionId: String): List<PlayEventEntity>

    @Query("SELECT * FROM ranking_session ORDER BY endedAt DESC")
    fun observeAllSessions(): Flow<List<RankingSessionEntity>>

    @Query("SELECT * FROM ranking_session WHERE sessionId = :sessionId LIMIT 1")
    suspend fun getSessionById(sessionId: String): RankingSessionEntity?

    @Query("SELECT * FROM comparison_log WHERE createdAt >= :sinceMs ORDER BY createdAt DESC, id DESC")
    suspend fun getComparisonLogsSince(sinceMs: Long): List<ComparisonLogEntity>

    @Query("SELECT * FROM comparison_log ORDER BY createdAt DESC, id DESC LIMIT :limit")
    suspend fun getRecentComparisonLogs(limit: Int): List<ComparisonLogEntity>

    @Query(
        "SELECT * FROM comparison_log " +
            "WHERE winnerTrackId = :trackId " +
            "AND (sessionId IS NULL OR sessionId NOT IN ('__binary_search_placement__', '__drag_reorder__')) " +
            "AND (isTie = 1 OR winnerEloDelta != 0.0) " +
            "AND NOT (sessionId IS NULL AND isTie = 0 AND (winnerEloDelta = 0.0 OR loserEloDelta = 0.0)) " +
            "ORDER BY createdAt DESC, id DESC LIMIT :limit",
    )
    suspend fun getRecentWinsForTrack(trackId: String, limit: Int): List<ComparisonLogEntity>

    @Query(
        "SELECT * FROM comparison_log " +
            "WHERE loserTrackId = :trackId " +
            "AND (sessionId IS NULL OR sessionId NOT IN ('__binary_search_placement__', '__drag_reorder__')) " +
            "AND (isTie = 1 OR loserEloDelta != 0.0) " +
            "AND NOT (sessionId IS NULL AND isTie = 0 AND (winnerEloDelta = 0.0 OR loserEloDelta = 0.0)) " +
            "ORDER BY createdAt DESC, id DESC LIMIT :limit",
    )
    suspend fun getRecentLossesForTrack(trackId: String, limit: Int): List<ComparisonLogEntity>

    /**
     * Fetches recent non-placement comparison logs for [trackId] with generous raw-row headroom so
     * multi-pair batch session writes collapsed in [com.example.domain.TrackFormCalculator.fromLogs]
     * never crowd out earlier real matches within the target [limit]-event window.
     */
    suspend fun getRecentComparisonLogsForTrack(trackId: String, limit: Int = 10): List<ComparisonLogEntity> {
        val rawFetchLimit = (limit * 20).coerceAtLeast(120)
        val wins = getRecentWinsForTrack(trackId, rawFetchLimit)
        val losses = getRecentLossesForTrack(trackId, rawFetchLimit)
        return (wins + losses)
            .sortedWith(compareByDescending<ComparisonLogEntity> { it.createdAt }.thenByDescending { it.id })
    }

    @Query("SELECT COUNT(*) FROM comparison_log")
    fun observeComparisonCount(): Flow<Int>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertTrack(track: TrackEloEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertTracks(tracks: List<TrackEloEntity>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertPlayEvents(events: List<PlayEventEntity>)

    @Query(
        "UPDATE play_event SET playedAt = :newPlayedAt " +
            "WHERE trackId = :trackId AND source = :source AND playedAt = :oldPlayedAt",
    )
    suspend fun updatePlayEventTimestampByMatch(
        trackId: String,
        source: String,
        oldPlayedAt: Long,
        newPlayedAt: Long,
    ): Int

    @Query(
        "UPDATE play_event SET source = :apiSource, playedAt = :apiPlayedAt " +
            "WHERE id = :eventId",
    )
    suspend fun reconcilePlayEventToApi(
        eventId: Long,
        apiPlayedAt: Long,
        apiSource: String = PlayEventEntity.SOURCE_SPOTIFY_API,
    ): Int

    @Query(
        "UPDATE track_elo SET lastPlayedAt = CASE " +
            "WHEN lastPlayedAt IS NULL OR lastPlayedAt < :playedAt THEN :playedAt " +
            "ELSE lastPlayedAt END " +
            "WHERE trackId = :trackId",
    )
    suspend fun updateTrackLastPlayedAtIfNewer(trackId: String, playedAt: Long)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertSession(session: RankingSessionEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertSessions(sessions: List<RankingSessionEntity>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertComparisonLog(log: ComparisonLogEntity): Long

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertComparisonLogs(logs: List<ComparisonLogEntity>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertComparisonLogsReturningIds(logs: List<ComparisonLogEntity>): List<Long>

    @Query("DELETE FROM comparison_log WHERE id = :logId")
    suspend fun deleteComparisonLogById(logId: Long)

    @Query("DELETE FROM comparison_log WHERE id IN (:logIds)")
    suspend fun deleteComparisonLogsByIds(logIds: List<Long>)

    @Query("UPDATE ranking_session SET status = :status, comparisonsDone = :comparisonsDone WHERE sessionId = :sessionId")
    suspend fun updateSessionProgress(sessionId: String, status: String, comparisonsDone: Int)

    @Query("UPDATE ranking_session SET orderedTrackIds = :orderedTrackIds WHERE sessionId = :sessionId")
    suspend fun updateSessionOrderedTrackIds(sessionId: String, orderedTrackIds: String?)

    @Query("UPDATE play_event SET isRanked = 1 WHERE sessionId = :sessionId")
    suspend fun markSessionEventsRanked(sessionId: String)

    @Query("DELETE FROM track_elo")
    suspend fun clearTracks()

    @Query("DELETE FROM play_event")
    suspend fun clearPlayEvents()

    @Query("DELETE FROM ranking_session")
    suspend fun clearSessions()

    @Query("DELETE FROM comparison_log")
    suspend fun clearComparisonLogs()

    @Transaction
    suspend fun applyComparison(
        updatedTrackA: TrackEloEntity,
        updatedTrackB: TrackEloEntity,
        log: ComparisonLogEntity,
        sessionId: String? = null,
        sessionComparisonsDone: Int? = null,
        markSessionCompleted: Boolean = false,
    ): Long {
        val trackedA = com.example.domain.TrackPeakTracker.withRecordedRating(updatedTrackA, log.createdAt)
        val trackedB = com.example.domain.TrackPeakTracker.withRecordedRating(updatedTrackB, log.createdAt)
        upsertTrack(trackedA)
        upsertTrack(trackedB)
        refreshPeakRanks(listOf(trackedA, trackedB), log.createdAt)
        val insertedId = insertComparisonLog(log)
        if (sessionId != null && sessionComparisonsDone != null) {
            val status = if (markSessionCompleted) {
                RankingSessionEntity.STATUS_COMPLETED
            } else {
                RankingSessionEntity.STATUS_PENDING
            }
            updateSessionProgress(sessionId, status, sessionComparisonsDone)
            if (markSessionCompleted) {
                markSessionEventsRanked(sessionId)
            }
        }
        return insertedId
    }

    suspend fun refreshPeakRanks(tracks: List<TrackEloEntity>, nowMs: Long) {
        for (track in tracks) {
            val rank = getGlobalRankForElo(track.elo)
            if (track.peakRank == null || rank < track.peakRank) {
                updateTrackPeakRankIfBetter(track.trackId, rank, nowMs)
            }
        }
    }

    @Transaction
    suspend fun undoComparison(
        restoredTrackA: TrackEloEntity,
        restoredTrackB: TrackEloEntity,
        logId: Long,
        sessionId: String? = null,
        revertedComparisonsDone: Int? = null,
    ) {
        upsertTrack(restoredTrackA)
        upsertTrack(restoredTrackB)
        deleteComparisonLogById(logId)
        if (sessionId != null && revertedComparisonsDone != null) {
            updateSessionProgress(sessionId, RankingSessionEntity.STATUS_PENDING, revertedComparisonsDone)
        }
    }

    @Query("SELECT * FROM comparison_log WHERE sessionId = :sessionId ORDER BY createdAt ASC, id ASC")
    suspend fun getComparisonLogsForSession(sessionId: String): List<ComparisonLogEntity>

    @Transaction
    suspend fun applyBatchRanking(
        updatedTracks: List<TrackEloEntity>,
        logs: List<ComparisonLogEntity>,
        sessionId: String,
        comparisonsDone: Int,
        orderedTrackIds: String? = null,
    ) {
        val nowMs = logs.maxOfOrNull { it.createdAt } ?: System.currentTimeMillis()
        if (updatedTracks.isNotEmpty()) {
            val tracked = updatedTracks.map { com.example.domain.TrackPeakTracker.withRecordedRating(it, nowMs) }
            upsertTracks(tracked)
            refreshPeakRanks(tracked, nowMs)
        }
        if (logs.isNotEmpty()) insertComparisonLogs(logs)
        updateSessionProgress(sessionId, RankingSessionEntity.STATUS_COMPLETED, comparisonsDone)
        if (orderedTrackIds != null) {
            updateSessionOrderedTrackIds(sessionId, orderedTrackIds)
        }
        markSessionEventsRanked(sessionId)
    }

    @Transaction
    suspend fun applySessionReorderCommit(
        updatedTracks: List<TrackEloEntity>,
        logs: List<ComparisonLogEntity>,
        sessionId: String,
        comparisonsDone: Int,
        orderedTrackIds: String? = null,
    ): List<Long> {
        val nowMs = logs.maxOfOrNull { it.createdAt } ?: System.currentTimeMillis()
        if (updatedTracks.isNotEmpty()) {
            val tracked = updatedTracks.map { com.example.domain.TrackPeakTracker.withRecordedRating(it, nowMs) }
            upsertTracks(tracked)
            refreshPeakRanks(tracked, nowMs)
        }
        val insertedIds = if (logs.isNotEmpty()) insertComparisonLogsReturningIds(logs) else emptyList()
        updateSessionProgress(sessionId, RankingSessionEntity.STATUS_COMPLETED, comparisonsDone)
        if (orderedTrackIds != null) {
            updateSessionOrderedTrackIds(sessionId, orderedTrackIds)
        }
        markSessionEventsRanked(sessionId)
        return insertedIds
    }

    @Transaction
    suspend fun undoSessionReorderCommit(
        previousTracks: List<TrackEloEntity>,
        insertedLogIds: List<Long>,
        sessionId: String,
        previousComparisonsDone: Int,
        previousOrderedTrackIds: String? = null,
    ) {
        if (previousTracks.isNotEmpty()) upsertTracks(previousTracks)
        if (insertedLogIds.isNotEmpty()) deleteComparisonLogsByIds(insertedLogIds)
        updateSessionProgress(sessionId, RankingSessionEntity.STATUS_COMPLETED, previousComparisonsDone)
        updateSessionOrderedTrackIds(sessionId, previousOrderedTrackIds)
    }

    @Transaction
    suspend fun replaceTracks(tracks: List<TrackEloEntity>, wipeHistory: Boolean) {
        clearTracks()
        if (wipeHistory) {
            clearPlayEvents()
            clearSessions()
            clearComparisonLogs()
        }
        if (tracks.isNotEmpty()) {
            upsertTracks(tracks)
        }
    }

    @Query("DELETE FROM track_elo WHERE trackId IN (:trackIds)")
    suspend fun deleteTracksByIds(trackIds: List<String>)

    @Query(
        """
        DELETE FROM play_event
        WHERE trackId IN (:trackIds)
          AND isRanked = 0
          AND sessionId IN (SELECT sessionId FROM ranking_session WHERE status = 'PENDING')
        """
    )
    suspend fun deleteUnrankedPendingPlayEventsForTracks(trackIds: List<String>)

    @Query("SELECT * FROM ranking_session WHERE status = 'PENDING'")
    suspend fun getPendingSessionsOnce(): List<RankingSessionEntity>

    @Query("SELECT * FROM ranking_session WHERE status != 'PENDING' ORDER BY endedAt DESC")
    suspend fun getPastSessionsOnce(): List<RankingSessionEntity>

    @Query("DELETE FROM ranking_session WHERE sessionId IN (:sessionIds)")
    suspend fun deleteSessionsByIds(sessionIds: List<String>)

    @Query("UPDATE play_event SET sessionId = :targetSessionId WHERE sessionId IN (:sourceSessionIds)")
    suspend fun reassignPlayEventsSession(sourceSessionIds: List<String>, targetSessionId: String)

    @Query("UPDATE play_event SET sessionId = :targetSessionId WHERE id IN (:eventIds)")
    suspend fun reassignPlayEventsById(eventIds: List<Long>, targetSessionId: String)

    @Transaction
    suspend fun applySessionSyncAndCoalesce(
        sessionsToUpsert: List<RankingSessionEntity>,
        eventsToInsert: List<PlayEventEntity>,
        sessionReassignments: Map<String, String> = emptyMap(),
        sessionIdsToDelete: List<String> = emptyList(),
        eventReassignments: Map<Long, String> = emptyMap(),
    ) {
        if (sessionsToUpsert.isNotEmpty()) {
            insertSessions(sessionsToUpsert)
        }
        if (eventsToInsert.isNotEmpty()) {
            insertPlayEvents(eventsToInsert)
        }
        if (eventReassignments.isNotEmpty()) {
            val eventIdsByTarget = eventReassignments.entries.groupBy(
                keySelector = { it.value },
                valueTransform = { it.key },
            )
            for ((targetId, eventIds) in eventIdsByTarget) {
                for (chunk in eventIds.chunked(500)) {
                    reassignPlayEventsById(eventIds = chunk, targetSessionId = targetId)
                }
            }
        }
        if (sessionReassignments.isNotEmpty()) {
            val sourcesByTarget = sessionReassignments.entries.groupBy(
                keySelector = { it.value },
                valueTransform = { it.key },
            )
            for ((targetId, sourceIds) in sourcesByTarget) {
                for (chunk in sourceIds.chunked(500)) {
                    reassignPlayEventsSession(sourceSessionIds = chunk, targetSessionId = targetId)
                }
            }
        }
        if (sessionIdsToDelete.isNotEmpty()) {
            for (chunk in sessionIdsToDelete.chunked(500)) {
                deleteSessionsByIds(chunk)
            }
        }
    }

    @Query("UPDATE play_event SET trackId = :newTrackId WHERE trackId = :oldTrackId")
    suspend fun migratePlayEventTrackId(oldTrackId: String, newTrackId: String)

    @Query("UPDATE comparison_log SET winnerTrackId = :newTrackId WHERE winnerTrackId = :oldTrackId")
    suspend fun migrateComparisonLogWinner(oldTrackId: String, newTrackId: String)

    @Query("UPDATE comparison_log SET loserTrackId = :newTrackId WHERE loserTrackId = :oldTrackId")
    suspend fun migrateComparisonLogLoser(oldTrackId: String, newTrackId: String)

    @Transaction
    suspend fun applyLibrarySync(
        tracksToUpsert: List<TrackEloEntity>,
        trackIdsToDelete: List<String>,
        trackIdMigrations: Map<String, String> = emptyMap(),
        favoriteEntitiesToUpsert: List<FavoriteEntityElo> = emptyList(),
        favoriteEntityKeysToDelete: List<String> = emptyList(),
    ) {
        if (trackIdMigrations.isNotEmpty()) {
            val oldIdsToRemove = mutableListOf<String>()
            for ((oldId, newId) in trackIdMigrations) {
                if (oldId != newId) {
                    migratePlayEventTrackId(oldId, newId)
                    migrateComparisonLogWinner(oldId, newId)
                    migrateComparisonLogLoser(oldId, newId)
                    oldIdsToRemove.add(oldId)
                }
            }
            for (chunk in oldIdsToRemove.chunked(500)) {
                deleteTracksByIds(chunk)
            }
            val sessionsWithOrder = getAllSessionsOnce().filter { !it.orderedTrackIds.isNullOrBlank() }
            for (session in sessionsWithOrder) {
                val parsed = session.parsedOrderedTrackIds()
                var changed = false
                val migrated = parsed.map { tid ->
                    val replacement = trackIdMigrations[tid]
                    if (replacement != null && replacement != tid) {
                        changed = true
                        replacement
                    } else {
                        tid
                    }
                }
                if (changed) {
                    updateSessionOrderedTrackIds(
                        sessionId = session.sessionId,
                        orderedTrackIds = RankingSessionEntity.encodeOrderedTrackIds(migrated),
                    )
                }
            }
        }
        for (chunk in tracksToUpsert.chunked(500)) {
            upsertTracks(chunk)
        }
        if (trackIdsToDelete.isNotEmpty()) {
            for (chunk in trackIdsToDelete.chunked(500)) {
                deleteTracksByIds(chunk)
                deleteUnrankedPendingPlayEventsForTracks(chunk)
            }
            val pendingSessions = getPendingSessionsOnce()
            val emptySessionIds = mutableListOf<String>()
            val updatedSessions = mutableListOf<RankingSessionEntity>()
            for (session in pendingSessions) {
                val remainingEvents = getPlayEventsForSession(session.sessionId)
                if (remainingEvents.isEmpty()) {
                    emptySessionIds.add(session.sessionId)
                } else {
                    val distinctTracks = remainingEvents.map { it.trackId }.distinct().size
                    val minStarted = remainingEvents.minOf { it.playedAt }
                    val maxEnded = remainingEvents.maxOf { it.playedAt }
                    if (
                        distinctTracks != session.trackCount ||
                        minStarted != session.startedAt ||
                        maxEnded != session.endedAt
                    ) {
                        updatedSessions.add(
                            session.copy(
                                startedAt = minStarted,
                                endedAt = maxEnded,
                                trackCount = distinctTracks,
                            ),
                        )
                    }
                }
            }
            if (updatedSessions.isNotEmpty()) {
                insertSessions(updatedSessions)
            }
            if (emptySessionIds.isNotEmpty()) {
                for (chunk in emptySessionIds.chunked(500)) {
                    deleteSessionsByIds(chunk)
                }
            }
        }
        if (favoriteEntitiesToUpsert.isNotEmpty()) {
            for (chunk in favoriteEntitiesToUpsert.chunked(500)) {
                upsertFavoriteEntities(chunk)
            }
        }
        if (favoriteEntityKeysToDelete.isNotEmpty()) {
            for (chunk in favoriteEntityKeysToDelete.chunked(500)) {
                deleteFavoriteEntitiesByKeys(chunk)
            }
        }
    }

    @Transaction
    suspend fun restoreFullBackup(
        tracks: List<TrackEloEntity>,
        playEvents: List<PlayEventEntity>,
        sessions: List<RankingSessionEntity>,
        comparisonLogs: List<ComparisonLogEntity>,
        playlistSnapshots: List<PlaylistSnapshotEntity> = emptyList(),
        favoriteEntities: List<FavoriteEntityElo> = emptyList(),
        entityComparisonLogs: List<EntityComparisonLogEntity> = emptyList(),
        calibrationMatchupSnapshots: List<CalibrationMatchupSnapshotEntity> = emptyList(),
        calibrationConvergenceSnapshots: List<CalibrationConvergenceSnapshotEntity> = emptyList(),
    ) {
        clearTracks()
        clearPlayEvents()
        clearSessions()
        clearComparisonLogs()
        clearSnapshots()
        clearAllFavoriteEntities()
        clearAllEntityComparisonLogs()
        clearCalibrationMatchups()
        clearConvergenceSnapshots()
        if (tracks.isNotEmpty()) upsertTracks(tracks)
        if (playEvents.isNotEmpty()) insertPlayEvents(playEvents)
        if (sessions.isNotEmpty()) insertSessions(sessions)
        if (comparisonLogs.isNotEmpty()) insertComparisonLogs(comparisonLogs)
        if (playlistSnapshots.isNotEmpty()) upsertSnapshots(playlistSnapshots)
        if (favoriteEntities.isNotEmpty()) upsertFavoriteEntities(favoriteEntities)
        if (entityComparisonLogs.isNotEmpty()) insertEntityComparisonLogs(entityComparisonLogs)
        if (calibrationMatchupSnapshots.isNotEmpty()) {
            for (chunk in calibrationMatchupSnapshots.chunked(500)) {
                insertCalibrationMatchups(chunk)
            }
        }
        if (calibrationConvergenceSnapshots.isNotEmpty()) {
            for (chunk in calibrationConvergenceSnapshots.chunked(250)) {
                insertConvergenceSnapshots(chunk)
            }
        }
    }

    @Transaction
    suspend fun applyDragReorder(
        updatedTracks: List<TrackEloEntity>,
        logs: List<ComparisonLogEntity>,
    ): List<Long> {
        val nowMs = logs.maxOfOrNull { it.createdAt } ?: System.currentTimeMillis()
        if (updatedTracks.isNotEmpty()) {
            val tracked = updatedTracks.map { com.example.domain.TrackPeakTracker.withRecordedRating(it, nowMs) }
            upsertTracks(tracked)
            refreshPeakRanks(tracked, nowMs)
        }
        return if (logs.isNotEmpty()) insertComparisonLogsReturningIds(logs) else emptyList()
    }

    @Transaction
    suspend fun undoDragReorder(
        previousTracks: List<TrackEloEntity>,
        insertedLogIds: List<Long>,
    ) {
        if (previousTracks.isNotEmpty()) upsertTracks(previousTracks)
        if (insertedLogIds.isNotEmpty()) deleteComparisonLogsByIds(insertedLogIds)
    }

    // ---- Favorite Albums & Artists (v3) ----

    @Query(
        """
        SELECT * FROM favorite_entity_elo
        WHERE entityType = :entityType
        ORDER BY elo DESC,
                 CASE WHEN playlistPosition IS NULL THEN 1 ELSE 0 END ASC,
                 playlistPosition ASC,
                 displayName COLLATE NOCASE ASC
        """
    )
    fun observeFavoriteEntities(entityType: String): Flow<List<FavoriteEntityElo>>

    @Query("SELECT * FROM favorite_entity_elo ORDER BY entityType ASC, elo DESC")
    suspend fun getAllFavoriteEntitiesOnce(): List<FavoriteEntityElo>

    @Query("SELECT * FROM favorite_entity_elo WHERE entityType = :entityType ORDER BY elo DESC")
    suspend fun getFavoriteEntitiesOnce(entityType: String): List<FavoriteEntityElo>

    @Query("SELECT * FROM favorite_entity_elo WHERE entityKey = :entityKey LIMIT 1")
    suspend fun getFavoriteEntityByKey(entityKey: String): FavoriteEntityElo?

    @Query("SELECT COUNT(*) FROM favorite_entity_elo WHERE entityType = :entityType")
    fun observeFavoriteEntityCount(entityType: String): Flow<Int>

    @Query("SELECT COUNT(*) FROM entity_comparison_log WHERE entityType = :entityType")
    fun observeEntityComparisonCount(entityType: String): Flow<Int>

    @Query("SELECT * FROM entity_comparison_log WHERE entityType = :entityType AND createdAt >= :sinceMs ORDER BY createdAt DESC")
    suspend fun getEntityComparisonLogsSince(entityType: String, sinceMs: Long): List<EntityComparisonLogEntity>

    @Query("SELECT * FROM entity_comparison_log WHERE winnerEntityKey = :entityKey OR loserEntityKey = :entityKey ORDER BY createdAt DESC, id DESC")
    suspend fun getEntityComparisonLogsForKey(entityKey: String): List<EntityComparisonLogEntity>

    @Query("SELECT * FROM entity_comparison_log ORDER BY createdAt DESC")
    suspend fun getAllEntityComparisonLogsOnce(): List<EntityComparisonLogEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertFavoriteEntity(entity: FavoriteEntityElo)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertFavoriteEntities(entities: List<FavoriteEntityElo>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertEntityComparisonLog(log: EntityComparisonLogEntity): Long

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertEntityComparisonLogs(logs: List<EntityComparisonLogEntity>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertEntityComparisonLogsReturningIds(logs: List<EntityComparisonLogEntity>): List<Long>

    @Query("DELETE FROM entity_comparison_log WHERE id = :logId")
    suspend fun deleteEntityComparisonLogById(logId: Long)

    @Query("DELETE FROM entity_comparison_log WHERE id IN (:logIds)")
    suspend fun deleteEntityComparisonLogsByIds(logIds: List<Long>)

    @Query("DELETE FROM favorite_entity_elo WHERE entityKey IN (:entityKeys)")
    suspend fun deleteFavoriteEntitiesByKeys(entityKeys: List<String>)

    @Query("DELETE FROM favorite_entity_elo WHERE entityType = :entityType")
    suspend fun clearFavoriteEntitiesByType(entityType: String)

    @Query("DELETE FROM favorite_entity_elo")
    suspend fun clearAllFavoriteEntities()

    @Query("DELETE FROM entity_comparison_log WHERE entityType = :entityType")
    suspend fun clearEntityComparisonLogsByType(entityType: String)

    @Query("DELETE FROM entity_comparison_log")
    suspend fun clearAllEntityComparisonLogs()

    @Query(
        """
        UPDATE track_elo
        SET albumName = :albumName,
            albumArtist = :albumArtist,
            albumId = :albumId,
            albumTotalTracks = :albumTotalTracks,
            artistNamesSerialized = :artistNamesSerialized
        WHERE trackId = :trackId
        """
    )
    suspend fun updateTrackAlbumMetadata(
        trackId: String,
        albumName: String?,
        albumArtist: String?,
        albumId: String?,
        albumTotalTracks: Int?,
        artistNamesSerialized: String?,
    )

    @Query("UPDATE favorite_entity_elo SET artworkUrl = :artworkUrl, updatedAt = :updatedAt WHERE entityKey = :entityKey")
    suspend fun updateFavoriteEntityArtwork(entityKey: String, artworkUrl: String?, updatedAt: Long)

    @Query("UPDATE favorite_entity_elo SET playlistPosition = :position, updatedAt = :updatedAt WHERE entityKey = :entityKey")
    suspend fun updateFavoriteEntityPlaylistPosition(entityKey: String, position: Int?, updatedAt: Long)

    @Query("UPDATE entity_comparison_log SET winnerEntityKey = :newKey WHERE winnerEntityKey = :oldKey")
    suspend fun migrateEntityComparisonLogWinner(oldKey: String, newKey: String)

    @Query("UPDATE entity_comparison_log SET loserEntityKey = :newKey WHERE loserEntityKey = :oldKey")
    suspend fun migrateEntityComparisonLogLoser(oldKey: String, newKey: String)

    @Transaction
    suspend fun migrateFavoriteEntityKeys(
        keyMigrations: Map<String, String>,
        entitiesToUpsert: List<FavoriteEntityElo>,
        keysToDelete: List<String>,
    ) {
        for ((oldKey, newKey) in keyMigrations) {
            if (oldKey != newKey) {
                migrateEntityComparisonLogWinner(oldKey, newKey)
                migrateEntityComparisonLogLoser(oldKey, newKey)
            }
        }
        if (keysToDelete.isNotEmpty()) {
            for (chunk in keysToDelete.chunked(500)) {
                deleteFavoriteEntitiesByKeys(chunk)
            }
        }
        if (entitiesToUpsert.isNotEmpty()) {
            for (chunk in entitiesToUpsert.chunked(500)) {
                upsertFavoriteEntities(chunk)
            }
        }
    }

    @Transaction
    suspend fun replaceFavoriteEntities(
        entityType: String,
        entities: List<FavoriteEntityElo>,
        wipeLogs: Boolean,
    ) {
        clearFavoriteEntitiesByType(entityType)
        if (wipeLogs) {
            clearEntityComparisonLogsByType(entityType)
        }
        if (entities.isNotEmpty()) {
            upsertFavoriteEntities(entities)
        }
    }

    @Transaction
    suspend fun applyEntityComparison(
        updatedA: FavoriteEntityElo,
        updatedB: FavoriteEntityElo,
        log: EntityComparisonLogEntity,
    ): Long {
        upsertFavoriteEntity(updatedA)
        upsertFavoriteEntity(updatedB)
        return insertEntityComparisonLog(log)
    }

    @Transaction
    suspend fun undoEntityComparison(
        restoredA: FavoriteEntityElo,
        restoredB: FavoriteEntityElo,
        logId: Long,
    ) {
        upsertFavoriteEntity(restoredA)
        upsertFavoriteEntity(restoredB)
        deleteEntityComparisonLogById(logId)
    }

    @Transaction
    suspend fun applyEntityDragReorder(
        updatedEntities: List<FavoriteEntityElo>,
        logs: List<EntityComparisonLogEntity>,
    ): List<Long> {
        if (updatedEntities.isNotEmpty()) upsertFavoriteEntities(updatedEntities)
        return if (logs.isNotEmpty()) insertEntityComparisonLogsReturningIds(logs) else emptyList()
    }

    @Transaction
    suspend fun undoEntityDragReorder(
        previousEntities: List<FavoriteEntityElo>,
        insertedLogIds: List<Long>,
    ) {
        if (previousEntities.isNotEmpty()) upsertFavoriteEntities(previousEntities)
        if (insertedLogIds.isNotEmpty()) deleteEntityComparisonLogsByIds(insertedLogIds)
    }

    // ---- Calibration & Convergence Telemetry (v10) ----

    @Query(
        """
        SELECT
            (SELECT COUNT(*) FROM calibration_matchup_snapshot WHERE domain = 'ARTIST') AS artistCount,
            (SELECT COUNT(*) FROM calibration_matchup_snapshot WHERE domain = 'ALBUM') AS albumCount,
            (SELECT COUNT(*) FROM calibration_matchup_snapshot WHERE domain = 'SONG') AS songCount,
            (SELECT COUNT(*) FROM calibration_convergence_snapshot) AS convergenceCount
        """
    )
    fun observeCalibrationCounts(): Flow<CalibrationCountsRow>

    @Query("SELECT COUNT(*) FROM calibration_matchup_snapshot")
    suspend fun getCalibrationMatchupCountOnce(): Int

    @Query("SELECT * FROM calibration_matchup_snapshot ORDER BY createdAt ASC, id ASC")
    suspend fun getAllCalibrationMatchupsOnce(): List<CalibrationMatchupSnapshotEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertCalibrationMatchup(snapshot: CalibrationMatchupSnapshotEntity): Long

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertCalibrationMatchups(snapshots: List<CalibrationMatchupSnapshotEntity>)

    @Query("DELETE FROM calibration_matchup_snapshot WHERE domain = :domain AND linkedLogId IN (:logIds)")
    suspend fun deleteCalibrationMatchupsByLinkedLogIds(domain: String, logIds: List<Long>)

    @Query(
        """
        DELETE FROM calibration_matchup_snapshot
        WHERE id IN (
            SELECT id FROM calibration_matchup_snapshot
            WHERE domain = 'SONG'
            ORDER BY createdAt ASC, id ASC
            LIMIT :limit
        )
        """
    )
    suspend fun trimOldestSongCalibrationMatchups(limit: Int): Int

    @Query(
        """
        DELETE FROM calibration_matchup_snapshot
        WHERE id IN (
            SELECT id FROM calibration_matchup_snapshot
            ORDER BY createdAt ASC, id ASC
            LIMIT :limit
        )
        """
    )
    suspend fun trimOldestCalibrationMatchups(limit: Int): Int

    @Query("DELETE FROM calibration_matchup_snapshot")
    suspend fun clearCalibrationMatchups()

    @Query("SELECT * FROM calibration_convergence_snapshot ORDER BY createdAt ASC, id ASC")
    suspend fun getAllConvergenceSnapshotsOnce(): List<CalibrationConvergenceSnapshotEntity>

    @Query("SELECT * FROM calibration_convergence_snapshot ORDER BY createdAt DESC, id DESC LIMIT 1")
    suspend fun getLatestConvergenceSnapshot(): CalibrationConvergenceSnapshotEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertConvergenceSnapshot(snapshot: CalibrationConvergenceSnapshotEntity): Long

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertConvergenceSnapshots(snapshots: List<CalibrationConvergenceSnapshotEntity>)

    @Query(
        """
        DELETE FROM calibration_convergence_snapshot
        WHERE id NOT IN (
            SELECT id FROM calibration_convergence_snapshot
            ORDER BY createdAt DESC, id DESC
            LIMIT :keepCount
        )
        """
    )
    suspend fun trimOldestConvergenceSnapshots(keepCount: Int)

    @Query("DELETE FROM calibration_convergence_snapshot")
    suspend fun clearConvergenceSnapshots()

    @Transaction
    suspend fun clearAllCalibrationData() {
        clearCalibrationMatchups()
        clearConvergenceSnapshots()
    }
}
