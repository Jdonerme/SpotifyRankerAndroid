package com.example.domain

import com.example.data.api.NormalizedTrack
import com.example.data.api.SpotifyApiClient
import com.example.data.api.SpotifyApiException
import com.example.data.api.SpotifyRateLimitException
import com.example.data.db.RankerDao
import com.example.data.db.TrackEloEntity
import com.example.data.mock.OfflineMockDataProvider
import com.example.data.store.ListenMoreConfig
import com.example.data.store.PlaylistCacheCoordinator
import com.example.data.store.PlaylistCacheStore
import com.example.data.store.PlaylistSnapshotCache
import java.util.Locale
import kotlinx.coroutines.delay

data class ListenMoreCandidate(
    val track: TrackEloEntity,
    val discoveryGap: Double,
    val recentPlays: Int,
    val daysSinceLastPlay: Int?,
    val reasonLabel: String,
)

data class ListenMoreGraduation(
    val trackId: String,
    val uri: String,
    val title: String,
    val artist: String,
    val albumArtUrl: String?,
    val recentPlays: Int,
    val elo: Double?,
    val reasonLabel: String = "${formatCappedPlaysLabel(recentPlays, recent = true)} · Ready to clear",
)

data class ListenMorePlan(
    val playlistId: String,
    val playlistName: String,
    val currentQueueCount: Int,
    val targetQueueSize: Int,
    val suggestedAdditions: List<ListenMoreCandidate>,
    val suggestedRemovals: List<ListenMoreGraduation>,
    val usedMockData: Boolean,
)

data class ListenMoreSyncProgress(
    val completedOps: Int,
    val totalOps: Int,
    val detail: String,
)

data class ListenMoreSyncResult(
    val addedCount: Int,
    val removedCount: Int,
    val failedMessages: List<String>,
    val haltedEarlyReason: String? = null,
    val usedMockData: Boolean = false,
)

/**
 * Discovery Queue Engine ("Songs to Listen to More"):
 * - Uses its own dedicated `targetPlaylistId` (separate from Elo seeding modifier playlists) and
 *   syncs your selected picks into that existing Spotify playlist.
 * - Surfaces songs ranked by **Discovery Gap** — the gap between how highly you rate a song (Elo)
 *   and how little you've listened to it recently — so you can discover great songs to revisit.
 * - Optionally surfaces songs already in the Discovery playlist that you've listened to enough
 *   times recently so you can clear them out.
 */
class ListenMoreSyncEngine(
    private val apiClient: SpotifyApiClient,
    private val cacheStore: PlaylistCacheStore,
    private val snapshotCache: PlaylistSnapshotCache,
    private val mockDataProvider: OfflineMockDataProvider,
    private val rankerDao: RankerDao,
) {
    private val cacheCoordinator = PlaylistCacheCoordinator(cacheStore, snapshotCache)

    suspend fun buildPlan(
        accessToken: String?,
        config: ListenMoreConfig,
        mockDevModeEnabled: Boolean,
    ): ListenMorePlan {
        val cleanConfig = config.sanitized()
        val playlistId = cleanConfig.targetPlaylistId
        if (!mockDevModeEnabled && playlistId.isBlank()) {
            throw IllegalStateException(
                "Target Discovery Playlist ID is blank. Set an existing Spotify playlist ID in Settings under Discovery Queue.",
            )
        }

        val currentTracks: List<NormalizedTrack>
        val playlistName: String

        if (mockDevModeEnabled) {
            currentTracks = mockDataProvider.getListenMoreTracks()
            playlistName = "Songs to Listen to More (Mock)"
        } else {
            val token = accessToken?.takeIf { it.isNotBlank() }
                ?: throw SpotifyApiException("Connect Spotify in Settings before syncing your Discovery playlist.")
            val meta = apiClient.fetchPlaylistMeta(token, playlistId)
            playlistName = meta.name?.takeIf { it.isNotBlank() } ?: "Discovery Playlist"
            val cached = snapshotCache.getIfSnapshotMatches(playlistId, meta.snapshotId)
            currentTracks = if (cached != null) {
                cacheCoordinator.recordSnapshotHit(
                    playlistId = playlistId,
                    snapshotHit = cached,
                    resolvedName = playlistName,
                    forcePopulateCacheStore = false,
                )
                cached.tracks
            } else {
                val fetched = apiClient.fetchAllPlaylistTracks(token, playlistId)
                cacheCoordinator.recordRemotePlaylistFetched(
                    playlistId = playlistId,
                    snapshotId = meta.snapshotId,
                    playlistName = playlistName,
                    tracks = fetched.tracks,
                    pagesFetched = fetched.pagesFetched,
                    forcePopulateCacheStore = false,
                )
                fetched.tracks
            }
        }

        val nowMs = System.currentTimeMillis()
        val sinceMs = EffectiveScoreEngine.windowStartMs(cleanConfig.neglectedDays, nowMs)
        val allTracks = rankerDao.getAllTracksOnce()
        val recentPlaysByTrack = rankerDao.getRecentPlayCountsSinceOnce(sinceMs)
            .associate { it.trackId to it.recentPlays }

        return computeQueuePlan(
            allTracks = allTracks,
            recentPlaysByTrack = recentPlaysByTrack,
            currentQueueTracks = currentTracks,
            config = cleanConfig,
            playlistId = playlistId,
            playlistName = playlistName,
            usedMockData = mockDevModeEnabled,
            nowMs = nowMs,
        )
    }

    suspend fun applySync(
        playlistId: String,
        additions: List<ListenMoreCandidate>,
        removals: List<ListenMoreGraduation>,
        accessToken: String?,
        mockDevModeEnabled: Boolean,
        onProgress: (ListenMoreSyncProgress) -> Unit = {},
    ): ListenMoreSyncResult {
        val totalOps = additions.size + removals.size
        if (totalOps == 0) {
            return ListenMoreSyncResult(0, 0, emptyList(), usedMockData = mockDevModeEnabled)
        }
        if (!mockDevModeEnabled && playlistId.isBlank()) {
            throw IllegalStateException("Target Discovery Playlist ID is blank.")
        }

        var completed = 0
        var added = 0
        var removed = 0
        val failures = mutableListOf<String>()
        var haltedReason: String? = null

        val token = if (!mockDevModeEnabled) {
            accessToken?.takeIf { it.isNotBlank() }
                ?: throw SpotifyApiException("Connect Spotify in Settings before applying live playlist changes.")
        } else {
            null
        }

        // 1. Clear songs no longer in the Top N target list (batched up to 100 URIs per Spotify call)
        if (mockDevModeEnabled) {
            for (grad in removals) {
                onProgress(
                    ListenMoreSyncProgress(
                        completedOps = completed,
                        totalOps = totalOps,
                        detail = "Clearing ${grad.title}",
                    ),
                )
                val normalized = NormalizedTrack(
                    id = grad.trackId,
                    isLocal = grad.uri.startsWith("spotify:local:"),
                    name = grad.title,
                    artists = grad.artist,
                    albumImageUrl = grad.albumArtUrl,
                    uri = grad.uri,
                )
                try {
                    mockDataProvider.removeTrackFromListenMore(normalized)
                    removed += 1
                } catch (err: Exception) {
                    failures.add("Remove ${grad.title}: ${err.message ?: "Unexpected error"}")
                }
                completed += 1
            }
        } else {
            val validRemovals = removals.filter { !it.uri.startsWith("spotify:local:") && it.uri.isNotBlank() }
            for (chunk in validRemovals.chunked(SpotifyApiClient.MAX_BATCH_TRACK_URIS)) {
                onProgress(
                    ListenMoreSyncProgress(
                        completedOps = completed,
                        totalOps = totalOps,
                        detail = "Clearing ${chunk.size} song(s)",
                    ),
                )
                try {
                    val newSnap = apiClient.removeTracksFromPlaylistBatch(
                        accessToken = token!!,
                        playlistId = playlistId,
                        uris = chunk.map { it.uri },
                    )
                    cacheCoordinator.onRemoteTracksRemoved(
                        playlistId = playlistId,
                        removedTracks = chunk.map { grad ->
                            NormalizedTrack(
                                id = grad.trackId,
                                isLocal = false,
                                name = grad.title,
                                artists = grad.artist,
                                albumImageUrl = grad.albumArtUrl,
                                uri = grad.uri,
                            )
                        },
                        newSnapshotId = newSnap,
                    )
                    removed += chunk.size
                    delay(SpotifyApiClient.PAGE_PACE_DELAY_MS)
                } catch (err: SpotifyRateLimitException) {
                    haltedReason = err.message ?: "Spotify rate limit reached during sync."
                    break
                } catch (err: SpotifyApiException) {
                    if (err.status == 401 || err.status == 403) {
                        haltedReason = err.message ?: "Spotify playlist write authorization required."
                        break
                    }
                    failures.add("Remove batch (${chunk.size}): ${err.message ?: "API error"}")
                } catch (err: Exception) {
                    failures.add("Remove batch (${chunk.size}): ${err.message ?: "Unexpected error"}")
                }
                completed += chunk.size
            }
        }

        // 2. Add missing Top N discovery songs (batched up to 100 URIs per Spotify call)
        if (haltedReason == null) {
            if (mockDevModeEnabled) {
                for (cand in additions) {
                    val track = cand.track
                    onProgress(
                        ListenMoreSyncProgress(
                            completedOps = completed,
                            totalOps = totalOps,
                            detail = "Adding ${track.title}",
                        ),
                    )
                    val normalized = NormalizedTrack(
                        id = track.trackId,
                        isLocal = track.uri.startsWith("spotify:local:"),
                        name = track.title,
                        artists = track.artist,
                        albumImageUrl = track.albumArtUrl,
                        uri = track.uri,
                    )
                    try {
                        mockDataProvider.addTrackToListenMore(normalized)
                        added += 1
                    } catch (err: Exception) {
                        failures.add("Add ${track.title}: ${err.message ?: "Unexpected error"}")
                    }
                    completed += 1
                }
            } else {
                val validAdditions = additions.filter {
                    !it.track.uri.startsWith("spotify:local:") && it.track.uri.isNotBlank()
                }
                for (chunk in validAdditions.chunked(SpotifyApiClient.MAX_BATCH_TRACK_URIS)) {
                    onProgress(
                        ListenMoreSyncProgress(
                            completedOps = completed,
                            totalOps = totalOps,
                            detail = "Adding ${chunk.size} song(s)",
                        ),
                    )
                    try {
                        val newSnap = apiClient.addTracksToPlaylistBatch(
                            accessToken = token!!,
                            playlistId = playlistId,
                            uris = chunk.map { it.track.uri },
                        )
                        cacheCoordinator.onRemoteTracksAdded(
                            playlistId = playlistId,
                            addedTracks = chunk.map { cand ->
                                val track = cand.track
                                NormalizedTrack(
                                    id = track.trackId,
                                    isLocal = false,
                                    name = track.title,
                                    artists = track.artist,
                                    albumImageUrl = track.albumArtUrl,
                                    uri = track.uri,
                                )
                            },
                            newSnapshotId = newSnap,
                        )
                        added += chunk.size
                        delay(SpotifyApiClient.PAGE_PACE_DELAY_MS)
                    } catch (err: SpotifyRateLimitException) {
                        haltedReason = err.message ?: "Spotify rate limit reached during sync."
                        break
                    } catch (err: SpotifyApiException) {
                        if (err.status == 401 || err.status == 403) {
                            haltedReason = err.message ?: "Spotify playlist write authorization required."
                            break
                        }
                        failures.add("Add batch (${chunk.size}): ${err.message ?: "API error"}")
                    } catch (err: Exception) {
                        failures.add("Add batch (${chunk.size}): ${err.message ?: "Unexpected error"}")
                    }
                    completed += chunk.size
                }
            }
        }

        onProgress(
            ListenMoreSyncProgress(
                completedOps = totalOps,
                totalOps = totalOps,
                detail = "Finished",
            ),
        )

        return ListenMoreSyncResult(
            addedCount = added,
            removedCount = removed,
            failedMessages = failures,
            haltedEarlyReason = haltedReason,
            usedMockData = mockDevModeEnabled,
        )
    }

    companion object {
        private const val MS_PER_DAY = 86_400_000L

        /**
         * Pure fixed Top-N Discovery reconciliation planner:
         * - Computes the exact Top `targetQueueSize` eligible songs across the entire library
         *   ranked by **Discovery Gap** (independent of what is currently in the playlist).
         * - Suggests adding any Top-N song missing from the target playlist.
         * - Suggests removing any non-local song currently in the target playlist that is no
         *   longer in the Top N (either played recently enough or pushed out by higher-gap songs).
         * Once synced, both lists are empty and remain static until Elo or play history changes.
         */
        fun computeQueuePlan(
            allTracks: List<TrackEloEntity>,
            recentPlaysByTrack: Map<String, Int>,
            currentQueueTracks: List<NormalizedTrack>,
            config: ListenMoreConfig,
            playlistId: String = config.targetPlaylistId,
            playlistName: String = "Songs to Listen to More",
            usedMockData: Boolean = false,
            nowMs: Long = System.currentTimeMillis(),
        ): ListenMorePlan {
            val targetSize = config.targetQueueSize.coerceIn(1, 500)
            val minElo = config.minEloThreshold
            val lookbackDays = config.neglectedDays.coerceAtLeast(1)
            val removePlays = config.graduateAfterPlays.coerceAtLeast(1)

            val tracksById = allTracks.associateBy { it.trackId }
            val currentIds = HashSet<String>(currentQueueTracks.size * 2)
            for (item in currentQueueTracks) {
                currentIds.add(item.id)
                item.linkedFromId?.let { currentIds.add(it) }
            }

            // 1. Compute the canonical fixed Top-N Discovery Gap set across the whole library
            val targetTopN = allTracks
                .asSequence()
                .filter { track ->
                    val recent = recentPlaysByTrack[track.trackId] ?: 0
                    !track.uri.startsWith("spotify:local:") &&
                        track.elo >= minElo &&
                        recent < removePlays
                }
                .map { track ->
                    val recent = recentPlaysByTrack[track.trackId] ?: 0
                    val gap = EffectiveScoreEngine.computeDiscoveryGap(
                        pureElo = track.elo,
                        recentPlays = recent,
                        lastPlayedAtMs = track.lastPlayedAt,
                        minEloThreshold = minElo,
                        lookbackDays = lookbackDays,
                        nowMs = nowMs,
                    )
                    val daysAgo = track.lastPlayedAt?.let { last ->
                        ((nowMs - last).coerceAtLeast(0L) / MS_PER_DAY).toInt()
                    }
                    val reason = when {
                        recent == 0 && daysAgo == null -> "Unplayed in history"
                        recent == 0 && daysAgo != null -> "0 plays (${lookbackDays}d) · last played ${daysAgo}d ago"
                        else -> "${formatCappedPlaysLabel(recent)} in ${lookbackDays}d"
                    }
                    ListenMoreCandidate(
                        track = track,
                        discoveryGap = gap,
                        recentPlays = recent,
                        daysSinceLastPlay = daysAgo,
                        reasonLabel = reason,
                    )
                }
                .filter { it.discoveryGap > 0.0 }
                .sortedWith(
                    compareByDescending<ListenMoreCandidate> { it.discoveryGap }
                        .thenByDescending { it.track.elo }
                        .thenBy { it.track.title.lowercase(Locale.US) },
                )
                .take(targetSize)
                .toList()

            val targetTopNIds = targetTopN.mapTo(HashSet(targetTopN.size)) { it.track.trackId }

            // 2. Removals: songs currently in the playlist that are no longer in the Top-N target set
            val removals = mutableListOf<ListenMoreGraduation>()
            val seenRemovalIds = HashSet<String>()
            for (item in currentQueueTracks) {
                if (item.isLocal || item.uri.startsWith("spotify:local:")) continue
                if (!seenRemovalIds.add(item.id)) continue
                val stillInTopN = item.id in targetTopNIds ||
                    (item.linkedFromId != null && item.linkedFromId in targetTopNIds)
                if (!stillInTopN) {
                    val recentPlays = recentPlaysByTrack[item.id]
                        ?: item.linkedFromId?.let { recentPlaysByTrack[it] }
                        ?: 0
                    val entity = tracksById[item.id] ?: item.linkedFromId?.let { tracksById[it] }
                    val reason = if (recentPlays >= removePlays) {
                        "${formatCappedPlaysLabel(recentPlays, recent = true)} · Ready to clear"
                    } else {
                        "Outside Top $targetSize · Ready to clear"
                    }
                    removals.add(
                        ListenMoreGraduation(
                            trackId = item.id,
                            uri = item.uri,
                            title = item.name,
                            artist = item.artists,
                            albumArtUrl = item.albumImageUrl ?: entity?.albumArtUrl,
                            recentPlays = recentPlays,
                            elo = entity?.elo,
                            reasonLabel = reason,
                        ),
                    )
                }
            }
            removals.sortWith(
                compareByDescending<ListenMoreGraduation> { it.recentPlays >= removePlays }
                    .thenByDescending { it.recentPlays }
                    .thenBy { it.title.lowercase(Locale.US) },
            )

            // 3. Additions: Top-N target tracks not yet present in the playlist
            val additions = targetTopN.filter { cand -> cand.track.trackId !in currentIds }

            return ListenMorePlan(
                playlistId = playlistId,
                playlistName = playlistName,
                currentQueueCount = currentQueueTracks.size,
                targetQueueSize = targetSize,
                suggestedAdditions = additions,
                suggestedRemovals = removals,
                usedMockData = usedMockData,
            )
        }
    }
}
