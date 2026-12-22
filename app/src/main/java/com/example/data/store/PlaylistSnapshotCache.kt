package com.example.data.store

import com.example.data.api.NormalizedTrack
import com.example.data.db.PlaylistSnapshotEntity
import com.example.data.db.RankerDao
import com.squareup.moshi.Moshi
import com.squareup.moshi.Types
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext

data class SnapshotCacheHit(
    val playlistName: String?,
    val tracks: List<NormalizedTrack>,
    val snapshotId: String,
    val cachedAt: Long,
)

data class SnapshotCacheSummary(
    val snapshotCount: Int = 0,
    val totalTracks: Int = 0,
    val lastCachedAt: Long? = null,
)

/**
 * Phase 1A `snapshot_id` Caching Layer backed by Room's `playlist_snapshot` table.
 * Before paginating any playlist's items, callers fetch `fields=name,snapshot_id` (1 API call)
 * and skip pagination completely if `snapshotId` matches the cached Room snapshot.
 */
class PlaylistSnapshotCache(
    private val rankerDao: RankerDao,
    moshi: Moshi,
) {
    private val trackListType = Types.newParameterizedType(List::class.java, NormalizedTrack::class.java)
    private val tracksAdapter = moshi.adapter<List<NormalizedTrack>>(trackListType)

    val summaryFlow: Flow<SnapshotCacheSummary> = rankerDao.observeAllSnapshots().map { list ->
        SnapshotCacheSummary(
            snapshotCount = list.size,
            totalTracks = list.sumOf { it.trackCount },
            lastCachedAt = list.maxOfOrNull { it.cachedAt },
        )
    }

    suspend fun getIfSnapshotMatches(
        playlistId: String,
        remoteSnapshotId: String?,
    ): SnapshotCacheHit? = withContext(Dispatchers.IO) {
        val cleanRemote = remoteSnapshotId?.trim()?.takeIf { it.isNotEmpty() } ?: return@withContext null
        val cached = rankerDao.getSnapshot(playlistId) ?: return@withContext null
        if (cached.snapshotId != cleanRemote) return@withContext null
        val parsed = runCatching { tracksAdapter.fromJson(cached.cachedJson) }.getOrNull()
            ?: return@withContext null
        SnapshotCacheHit(
            playlistName = cached.playlistName,
            tracks = parsed,
            snapshotId = cached.snapshotId,
            cachedAt = cached.cachedAt,
        )
    }

    suspend fun save(
        playlistId: String,
        snapshotId: String?,
        playlistName: String?,
        tracks: List<NormalizedTrack>,
    ) = withContext(Dispatchers.IO) {
        val cleanSnapshot = snapshotId?.trim()?.takeIf { it.isNotEmpty() } ?: return@withContext
        val json = tracksAdapter.toJson(tracks)
        rankerDao.upsertSnapshot(
            PlaylistSnapshotEntity(
                playlistId = playlistId,
                snapshotId = cleanSnapshot,
                playlistName = playlistName,
                trackCount = tracks.size,
                cachedJson = json,
                cachedAt = System.currentTimeMillis(),
            ),
        )
    }

    suspend fun invalidate(playlistId: String) = withContext(Dispatchers.IO) {
        rankerDao.deleteSnapshot(playlistId)
    }

    suspend fun clearAll() = withContext(Dispatchers.IO) {
        rankerDao.clearSnapshots()
    }
}
