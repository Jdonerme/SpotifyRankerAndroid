package com.example.data.store

import com.example.data.api.NormalizedTrack

/**
 * Coordinates [PlaylistCacheStore] (Developer Cache Mode JSON files) and
 * [PlaylistSnapshotCache] (Room + GZIP snapshot-keyed cache) so both stores stay
 * strictly consistent after live remote reads and server-confirmed Spotify writes.
 *
 * Guarantees:
 * - Remote reads (Audit, Library Sync, Seeding, etc.) always refresh [PlaylistSnapshotCache]
 *   AND overwrite any existing [PlaylistCacheStore] entry so stale entries never linger.
 * - Remote write-through mutations are only invoked AFTER Spotify returns a 2xx response,
 *   updating [PlaylistSnapshotCache] in place with Spotify's new `snapshot_id` (falling back
 *   to invalidation only if Spotify did not return a `snapshot_id`) and keeping any existing
 *   [PlaylistCacheStore] entry in sync.
 * - Lookups compare timestamps across both stores to always return the freshest track list
 *   (unless a playlist has local staged edits applied in Developer Cache Mode).
 */
class PlaylistCacheCoordinator(
    private val cacheStore: PlaylistCacheStore,
    private val snapshotCache: PlaylistSnapshotCache,
) {
    suspend fun recordRemotePlaylistFetched(
        playlistId: String,
        snapshotId: String?,
        playlistName: String?,
        tracks: List<NormalizedTrack>,
        pagesFetched: Int = 1,
        forcePopulateCacheStore: Boolean = false,
    ) {
        val cleanId = playlistId.trim()
        if (cleanId.isEmpty()) return

        if (!snapshotId.isNullOrBlank()) {
            snapshotCache.save(
                playlistId = cleanId,
                snapshotId = snapshotId,
                playlistName = playlistName,
                tracks = tracks,
            )
        }

        val cacheKey = cacheStore.playlistKey(cleanId)
        if (forcePopulateCacheStore || cacheStore.get(cacheKey) != null) {
            cacheStore.put(
                CachedPlaylistEntry(
                    cacheKey = cacheKey,
                    playlistName = playlistName,
                    tracks = tracks,
                    pagesFetched = pagesFetched,
                    cachedAtMs = System.currentTimeMillis(),
                ),
            )
        }
    }

    suspend fun recordSnapshotHit(
        playlistId: String,
        snapshotHit: SnapshotCacheHit,
        resolvedName: String?,
        forcePopulateCacheStore: Boolean = false,
    ) {
        val cleanId = playlistId.trim()
        if (cleanId.isEmpty()) return

        val cacheKey = cacheStore.playlistKey(cleanId)
        val existingCache = cacheStore.get(cacheKey)
        val shouldWriteCache = when {
            existingCache == null -> forcePopulateCacheStore
            existingCache.cachedAtMs < snapshotHit.cachedAt -> true
            existingCache.tracks.size != snapshotHit.tracks.size -> true
            else -> false
        }
        if (shouldWriteCache) {
            cacheStore.put(
                CachedPlaylistEntry(
                    cacheKey = cacheKey,
                    playlistName = resolvedName ?: snapshotHit.playlistName ?: existingCache?.playlistName,
                    tracks = snapshotHit.tracks,
                    pagesFetched = 0,
                    cachedAtMs = snapshotHit.cachedAt,
                ),
            )
        }
    }

    suspend fun recordRemoteLikedSongsFetched(
        tracks: List<NormalizedTrack>,
        pagesFetched: Int = 1,
        forcePopulateCacheStore: Boolean = false,
    ) {
        val likedKey = cacheStore.likedKey()
        if (forcePopulateCacheStore || cacheStore.get(likedKey) != null) {
            cacheStore.put(
                CachedPlaylistEntry(
                    cacheKey = likedKey,
                    playlistName = "Liked Songs",
                    tracks = tracks,
                    pagesFetched = pagesFetched,
                    cachedAtMs = System.currentTimeMillis(),
                ),
            )
        }
    }

    suspend fun getFreshestLocalTracks(
        playlistId: String,
        preferCacheStoreForStagedEdits: Boolean = false,
    ): List<NormalizedTrack>? {
        val cleanId = playlistId.trim()
        if (cleanId.isEmpty()) return null

        val cacheEntry = cacheStore.get(cacheStore.playlistKey(cleanId))
        val snapEntry = snapshotCache.getLatestCached(cleanId)

        if (preferCacheStoreForStagedEdits) {
            return cacheEntry?.tracks ?: snapEntry?.tracks
        }

        return when {
            cacheEntry != null && snapEntry != null -> {
                if (cacheEntry.cachedAtMs >= snapEntry.cachedAt) cacheEntry.tracks else snapEntry.tracks
            }
            snapEntry != null -> snapEntry.tracks
            cacheEntry != null -> cacheEntry.tracks
            else -> null
        }
    }

    /**
     * Call ONLY AFTER Spotify returns 2xx success for adding [addedTracks] to [playlistId].
     */
    suspend fun onRemoteTracksAdded(
        playlistId: String,
        addedTracks: List<NormalizedTrack>,
        newSnapshotId: String?,
        playlistName: String? = null,
    ) {
        val cleanId = playlistId.trim()
        if (cleanId.isEmpty() || addedTracks.isEmpty()) return

        val cacheKey = cacheStore.playlistKey(cleanId)
        cacheStore.appendTracks(cacheKey, addedTracks)

        val existingSnap = snapshotCache.getLatestCached(cleanId)
        if (existingSnap != null) {
            val cleanSnap = newSnapshotId?.trim()?.takeIf { it.isNotEmpty() }
            if (cleanSnap != null) {
                val updatedTracks = appendDistinctTracks(existingSnap.tracks, addedTracks)
                snapshotCache.save(
                    playlistId = cleanId,
                    snapshotId = cleanSnap,
                    playlistName = playlistName?.takeIf { it.isNotBlank() } ?: existingSnap.playlistName,
                    tracks = updatedTracks,
                )
            } else {
                snapshotCache.invalidate(cleanId)
            }
        }
    }

    /**
     * Call ONLY AFTER Spotify returns 2xx success for removing [removedTracks] from [playlistId].
     */
    suspend fun onRemoteTracksRemoved(
        playlistId: String,
        removedTracks: List<NormalizedTrack>,
        newSnapshotId: String?,
    ) {
        val cleanId = playlistId.trim()
        if (cleanId.isEmpty() || removedTracks.isEmpty()) return

        val cacheKey = cacheStore.playlistKey(cleanId)
        cacheStore.removeTracks(cacheKey, removedTracks)

        val existingSnap = snapshotCache.getLatestCached(cleanId)
        if (existingSnap != null) {
            val cleanSnap = newSnapshotId?.trim()?.takeIf { it.isNotEmpty() }
            if (cleanSnap != null) {
                val removalKeys = buildTrackIdentityKeys(removedTracks)
                val updatedTracks = existingSnap.tracks.filterNot { matchesAnyIdentityKey(it, removalKeys) }
                snapshotCache.save(
                    playlistId = cleanId,
                    snapshotId = cleanSnap,
                    playlistName = existingSnap.playlistName,
                    tracks = updatedTracks,
                )
            } else {
                snapshotCache.invalidate(cleanId)
            }
        }
    }

    /**
     * Call ONLY AFTER Spotify returns 2xx success for a full playlist sync or reorder on [playlistId].
     * Updates ONLY [playlistId] (never clears unrelated playlists in [PlaylistCacheStore]).
     */
    suspend fun onRemotePlaylistReplaced(
        playlistId: String,
        resultingTracks: List<NormalizedTrack>,
        newSnapshotId: String?,
        playlistName: String? = null,
        forcePopulateCacheStore: Boolean = false,
    ) {
        val cleanId = playlistId.trim()
        if (cleanId.isEmpty()) return

        val cacheKey = cacheStore.playlistKey(cleanId)
        val existingCache = cacheStore.get(cacheKey)
        val existingSnap = snapshotCache.getLatestCached(cleanId)
        val resolvedName = playlistName?.takeIf { it.isNotBlank() }
            ?: existingSnap?.playlistName
            ?: existingCache?.playlistName

        if (forcePopulateCacheStore || existingCache != null) {
            cacheStore.put(
                CachedPlaylistEntry(
                    cacheKey = cacheKey,
                    playlistName = resolvedName,
                    tracks = resultingTracks,
                    pagesFetched = existingCache?.pagesFetched ?: 1,
                    cachedAtMs = System.currentTimeMillis(),
                ),
            )
        }

        val cleanSnap = newSnapshotId?.trim()?.takeIf { it.isNotEmpty() }
        if (cleanSnap != null) {
            snapshotCache.save(
                playlistId = cleanId,
                snapshotId = cleanSnap,
                playlistName = resolvedName,
                tracks = resultingTracks,
            )
        } else {
            snapshotCache.invalidate(cleanId)
        }
    }

    /**
     * Call ONLY AFTER Spotify returns 2xx success for saving [addedTracks] to Liked Songs.
     */
    suspend fun onRemoteLikedSongsAdded(addedTracks: List<NormalizedTrack>) {
        if (addedTracks.isEmpty()) return
        cacheStore.appendTracks(cacheStore.likedKey(), addedTracks)
    }

    /**
     * Call ONLY AFTER Spotify returns 2xx success for removing [removedTracks] from Liked Songs.
     */
    suspend fun onRemoteLikedSongsRemoved(removedTracks: List<NormalizedTrack>) {
        if (removedTracks.isEmpty()) return
        cacheStore.removeTracks(cacheStore.likedKey(), removedTracks)
    }

    companion object {
        fun buildTrackIdentityKeys(track: NormalizedTrack): Set<String> {
            val keys = HashSet<String>(4)
            if (track.id.isNotBlank()) keys.add(track.id)
            if (track.uri.isNotBlank()) keys.add(track.uri)
            track.linkedFromId?.takeIf { it.isNotBlank() }?.let { linked ->
                keys.add(linked)
                keys.add("spotify:track:$linked")
            }
            return keys
        }

        fun buildTrackIdentityKeys(tracks: List<NormalizedTrack>): Set<String> {
            val keys = HashSet<String>(tracks.size * 3)
            for (t in tracks) {
                if (t.id.isNotBlank()) keys.add(t.id)
                if (t.uri.isNotBlank()) keys.add(t.uri)
                t.linkedFromId?.takeIf { it.isNotBlank() }?.let { linked ->
                    keys.add(linked)
                    keys.add("spotify:track:$linked")
                }
            }
            return keys
        }

        fun matchesAnyIdentityKey(track: NormalizedTrack, keys: Set<String>): Boolean {
            if (keys.isEmpty()) return false
            if (track.id.isNotBlank() && track.id in keys) return true
            if (track.uri.isNotBlank() && track.uri in keys) return true
            val linkedId = track.linkedFromId
            if (!linkedId.isNullOrBlank() && (linkedId in keys || "spotify:track:$linkedId" in keys)) return true
            return false
        }

        fun appendDistinctTracks(
            existing: List<NormalizedTrack>,
            additions: List<NormalizedTrack>,
        ): List<NormalizedTrack> {
            if (additions.isEmpty()) return existing
            val existingKeys = buildTrackIdentityKeys(existing).toMutableSet()
            val result = ArrayList<NormalizedTrack>(existing.size + additions.size)
            result.addAll(existing)
            for (track in additions) {
                if (!matchesAnyIdentityKey(track, existingKeys)) {
                    result.add(track)
                    existingKeys.addAll(buildTrackIdentityKeys(track))
                }
            }
            return result
        }
    }
}
