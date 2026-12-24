package com.example.data.store

import com.example.data.api.NormalizedTrack
import com.example.data.db.PlaylistSnapshotEntity
import com.example.data.db.RankerDao
import com.squareup.moshi.Moshi
import com.squareup.moshi.Types
import java.io.File
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import okio.buffer
import okio.sink
import okio.source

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
 * Phase 1A `snapshot_id` Caching Layer backed by Room metadata + GZIP-compressed files on disk.
 * Storing large playlist payloads (up to 12,000+ tracks) as compressed files avoids SQLite's
 * 2 MB CursorWindow row size limit while preserving zero-migration Room schema compatibility.
 */
class PlaylistSnapshotCache(
    private val rankerDao: RankerDao,
    private val payloadDir: File,
    moshi: Moshi,
) {
    private val trackListType = Types.newParameterizedType(List::class.java, NormalizedTrack::class.java)
    private val tracksAdapter = moshi.adapter<List<NormalizedTrack>>(trackListType)

    val summaryFlow: Flow<SnapshotCacheSummary> = rankerDao.observeSnapshotSummaries().map { list ->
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
        val cached = runCatching { rankerDao.getSnapshot(playlistId) }.getOrNull() ?: return@withContext null
        if (cached.snapshotId != cleanRemote) return@withContext null

        val parsed = readPayload(cached.cachedJson) ?: return@withContext null
        SnapshotCacheHit(
            playlistName = cached.playlistName,
            tracks = parsed,
            snapshotId = cached.snapshotId,
            cachedAt = cached.cachedAt,
        )
    }

    suspend fun getLatestCached(
        playlistId: String,
    ): SnapshotCacheHit? = withContext(Dispatchers.IO) {
        val cleanId = playlistId.trim().takeIf { it.isNotEmpty() } ?: return@withContext null
        val cached = runCatching { rankerDao.getSnapshot(cleanId) }.getOrNull() ?: return@withContext null
        val parsed = readPayload(cached.cachedJson) ?: return@withContext null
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
        if (!payloadDir.exists()) payloadDir.mkdirs()

        val fileName = "${safeFileKey(playlistId)}.json.gz"
        val targetFile = File(payloadDir, fileName)
        val tmpFile = File(payloadDir, "$fileName.tmp")

        GZIPOutputStream(tmpFile.outputStream().buffered()).sink().buffer().use { sink ->
            tracksAdapter.toJson(sink, tracks)
            sink.flush()
        }
        if (targetFile.exists()) targetFile.delete()
        if (!tmpFile.renameTo(targetFile)) {
            tmpFile.copyTo(targetFile, overwrite = true)
            tmpFile.delete()
        }

        rankerDao.upsertSnapshot(
            PlaylistSnapshotEntity(
                playlistId = playlistId,
                snapshotId = cleanSnapshot,
                playlistName = playlistName,
                trackCount = tracks.size,
                cachedJson = "$GZIP_FILE_PREFIX$fileName",
                cachedAt = System.currentTimeMillis(),
            ),
        )
    }

    suspend fun invalidate(playlistId: String) = withContext(Dispatchers.IO) {
        File(payloadDir, "${safeFileKey(playlistId)}.json.gz").delete()
        rankerDao.deleteSnapshot(playlistId)
    }

    suspend fun getAllCachedTracksById(): Map<String, NormalizedTrack> = withContext(Dispatchers.IO) {
        val snapshots = runCatching { rankerDao.getAllSnapshotsOnce() }.getOrDefault(emptyList())
        val result = LinkedHashMap<String, NormalizedTrack>()
        for (snap in snapshots) {
            val tracks = readPayload(snap.cachedJson) ?: continue
            for (track in tracks) {
                val existing = result[track.id]
                if (existing == null || (existing.albumName.isBlank() && track.albumName.isNotBlank())) {
                    result[track.id] = track
                }
            }
        }
        result
    }

    suspend fun clearAll() = withContext(Dispatchers.IO) {
        payloadDir.listFiles()?.forEach { it.delete() }
        rankerDao.clearSnapshots()
    }

    private fun readPayload(storedValue: String): List<NormalizedTrack>? {
        if (storedValue.startsWith(GZIP_FILE_PREFIX)) {
            val fileName = storedValue.removePrefix(GZIP_FILE_PREFIX)
            val file = File(payloadDir, fileName)
            if (!file.exists()) return null
            return runCatching {
                GZIPInputStream(file.inputStream().buffered()).source().buffer().use { source ->
                    tracksAdapter.fromJson(source)
                }
            }.getOrNull()
        }
        // Backwards compatibility for pre-existing inline JSON snapshots
        return runCatching { tracksAdapter.fromJson(storedValue) }.getOrNull()
    }

    private fun safeFileKey(playlistId: String): String =
        playlistId.replace(Regex("[^a-zA-Z0-9._-]"), "_")

    companion object {
        private const val GZIP_FILE_PREFIX = "@gzip:"
    }
}
