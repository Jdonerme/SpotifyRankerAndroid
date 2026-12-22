package com.example.data.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import kotlinx.coroutines.flow.Flow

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

    @Query("SELECT * FROM track_elo")
    suspend fun getAllTracksOnce(): List<TrackEloEntity>

    @Query("SELECT * FROM play_event ORDER BY playedAt DESC")
    suspend fun getAllPlayEventsOnce(): List<PlayEventEntity>

    @Query("SELECT * FROM ranking_session ORDER BY endedAt DESC")
    suspend fun getAllSessionsOnce(): List<RankingSessionEntity>

    @Query("SELECT * FROM comparison_log ORDER BY createdAt DESC")
    suspend fun getAllComparisonLogsOnce(): List<ComparisonLogEntity>

    @Query("SELECT COUNT(*) FROM play_event WHERE trackId = :trackId AND playedAt >= :sinceMs")
    suspend fun countRecentPlays(trackId: String, sinceMs: Long): Int

    // PlaylistSnapshot (snapshot_id caching — Phase 1A)
    @Query("SELECT * FROM playlist_snapshot WHERE playlistId = :playlistId LIMIT 1")
    suspend fun getSnapshot(playlistId: String): PlaylistSnapshotEntity?

    @Query("SELECT * FROM playlist_snapshot ORDER BY cachedAt DESC")
    suspend fun getAllSnapshotsOnce(): List<PlaylistSnapshotEntity>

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

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertTracks(tracks: List<TrackEloEntity>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertPlayEvents(events: List<PlayEventEntity>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertSessions(sessions: List<RankingSessionEntity>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertComparisonLogs(logs: List<ComparisonLogEntity>)

    @Query("DELETE FROM track_elo")
    suspend fun clearTracks()

    @Query("DELETE FROM play_event")
    suspend fun clearPlayEvents()

    @Query("DELETE FROM ranking_session")
    suspend fun clearSessions()

    @Query("DELETE FROM comparison_log")
    suspend fun clearComparisonLogs()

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

    @Transaction
    suspend fun restoreFullBackup(
        tracks: List<TrackEloEntity>,
        playEvents: List<PlayEventEntity>,
        sessions: List<RankingSessionEntity>,
        comparisonLogs: List<ComparisonLogEntity>,
        playlistSnapshots: List<PlaylistSnapshotEntity> = emptyList(),
    ) {
        clearTracks()
        clearPlayEvents()
        clearSessions()
        clearComparisonLogs()
        clearSnapshots()
        if (tracks.isNotEmpty()) upsertTracks(tracks)
        if (playEvents.isNotEmpty()) insertPlayEvents(playEvents)
        if (sessions.isNotEmpty()) insertSessions(sessions)
        if (comparisonLogs.isNotEmpty()) insertComparisonLogs(comparisonLogs)
        if (playlistSnapshots.isNotEmpty()) upsertSnapshots(playlistSnapshots)
    }
}
