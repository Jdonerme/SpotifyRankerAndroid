package com.example.data.store

import com.example.data.api.NormalizedTrack
import com.squareup.moshi.JsonClass
import com.squareup.moshi.Moshi
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext

@JsonClass(generateAdapter = true)
data class CachedPlaylistEntry(
    val cacheKey: String,
    val playlistName: String?,
    val tracks: List<NormalizedTrack>,
    val pagesFetched: Int,
    val cachedAtMs: Long,
)

data class CacheSummary(
    val playlistCount: Int = 0,
    val totalTracks: Int = 0,
    val lastUpdatedMs: Long? = null,
)

/**
 * Developer Cache Mode local on-device cache with write-through mutations.
 * Shared across Playlist Auditor and Phase 1 Elo Seeding so repeated runs consume zero extra API calls.
 */
class PlaylistCacheStore(
    private val cacheDir: File,
    moshi: Moshi,
) {
    private val adapter = moshi.adapter(CachedPlaylistEntry::class.java)
    private val _summary = MutableStateFlow(computeSummarySync())
    val summary: StateFlow<CacheSummary> = _summary.asStateFlow()

    init {
        if (!cacheDir.exists()) {
            cacheDir.mkdirs()
        }
    }

    fun playlistKey(playlistId: String): String {
        val safeId = playlistId.replace(Regex("[^A-Za-z0-9_-]"), "")
        return "playlist_$safeId"
    }

    fun likedKey(): String = "liked"

    private fun fileForKey(cacheKey: String): File {
        val safeKey = cacheKey.replace(Regex("[^A-Za-z0-9_-]"), "")
        val resolved = File(cacheDir, "$safeKey.json").canonicalFile
        val baseCanonical = cacheDir.canonicalFile
        require(resolved.path.startsWith(baseCanonical.path + File.separator)) {
            "Invalid cache key path"
        }
        return resolved
    }

    suspend fun get(cacheKey: String): CachedPlaylistEntry? = withContext(Dispatchers.IO) {
        val file = fileForKey(cacheKey)
        if (!file.exists()) return@withContext null
        runCatching { adapter.fromJson(file.readText()) }.getOrNull()
    }

    suspend fun put(entry: CachedPlaylistEntry) = withContext(Dispatchers.IO) {
        if (!cacheDir.exists()) cacheDir.mkdirs()
        val file = fileForKey(entry.cacheKey)
        file.writeText(adapter.toJson(entry))
        _summary.value = computeSummarySync()
    }

    suspend fun appendTrack(cacheKey: String, track: NormalizedTrack) {
        appendTracks(cacheKey, listOf(track))
    }

    suspend fun appendTracks(cacheKey: String, tracks: List<NormalizedTrack>) = withContext(Dispatchers.IO) {
        if (tracks.isEmpty()) return@withContext
        val existing = get(cacheKey) ?: return@withContext
        val updatedTracks = PlaylistCacheCoordinator.appendDistinctTracks(existing.tracks, tracks)
        if (updatedTracks.size == existing.tracks.size) return@withContext
        val updated = existing.copy(
            tracks = updatedTracks,
            cachedAtMs = System.currentTimeMillis(),
        )
        put(updated)
    }

    suspend fun removeTrack(cacheKey: String, track: NormalizedTrack) {
        removeTracks(cacheKey, listOf(track))
    }

    suspend fun removeTracks(cacheKey: String, tracks: List<NormalizedTrack>) = withContext(Dispatchers.IO) {
        if (tracks.isEmpty()) return@withContext
        val existing = get(cacheKey) ?: return@withContext
        val removalKeys = PlaylistCacheCoordinator.buildTrackIdentityKeys(tracks)
        val filtered = existing.tracks.filterNot {
            PlaylistCacheCoordinator.matchesAnyIdentityKey(it, removalKeys)
        }
        val updated = existing.copy(
            tracks = filtered,
            cachedAtMs = System.currentTimeMillis(),
        )
        put(updated)
    }

    suspend fun getAllCachedTracksById(): Map<String, NormalizedTrack> = withContext(Dispatchers.IO) {
        if (!cacheDir.exists()) return@withContext emptyMap()
        val files = cacheDir.listFiles { f -> f.isFile && f.name.endsWith(".json") }
            ?: return@withContext emptyMap()
        val result = LinkedHashMap<String, NormalizedTrack>()
        for (file in files) {
            val entry = runCatching { adapter.fromJson(file.readText()) }.getOrNull() ?: continue
            for (track in entry.tracks) {
                val existing = result[track.id]
                if (existing == null || (existing.albumName.isBlank() && track.albumName.isNotBlank())) {
                    result[track.id] = track
                }
            }
        }
        result
    }

    suspend fun remove(cacheKey: String) = withContext(Dispatchers.IO) {
        val file = fileForKey(cacheKey)
        if (file.exists()) {
            file.delete()
        }
        _summary.value = computeSummarySync()
    }

    suspend fun clearAll() = withContext(Dispatchers.IO) {
        cacheDir.listFiles()?.forEach { file ->
            if (file.isFile && file.name.endsWith(".json")) {
                file.delete()
            }
        }
        _summary.value = CacheSummary()
    }

    private fun computeSummarySync(): CacheSummary {
        if (!cacheDir.exists()) return CacheSummary()
        val files = cacheDir.listFiles { f -> f.isFile && f.name.endsWith(".json") } ?: return CacheSummary()
        var count = 0
        var tracks = 0
        var latest: Long? = null
        for (file in files) {
            val entry = runCatching { adapter.fromJson(file.readText()) }.getOrNull() ?: continue
            count += 1
            tracks += entry.tracks.size
            if (latest == null || entry.cachedAtMs > latest) {
                latest = entry.cachedAtMs
            }
        }
        return CacheSummary(playlistCount = count, totalTracks = tracks, lastUpdatedMs = latest)
    }
}
