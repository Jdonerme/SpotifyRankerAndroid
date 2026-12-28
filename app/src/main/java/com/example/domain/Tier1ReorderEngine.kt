package com.example.domain

import com.example.data.api.NormalizedTrack
import com.example.data.api.SpotifyApiClient
import com.example.data.api.SpotifyApiException
import com.example.data.api.SpotifyRateLimitException
import com.example.data.db.RankerDao
import com.example.data.db.TrackEloEntity
import com.example.data.mock.OfflineMockDataProvider
import com.example.data.store.Phase3TuningConfig
import com.example.data.store.PlaylistCacheStore
import com.example.data.store.PlaylistConfig
import com.example.data.store.PlaylistSnapshotCache
import kotlinx.coroutines.delay

/**
 * Uniquely identifies a playlist entry by its original position + URI so duplicate URIs
 * and local files are handled accurately without index drift.
 */
data class IndexedPlaylistItem(
    val originalIndex: Int,
    val trackId: String,
    val uri: String,
    val title: String,
    val artist: String,
    val isLocal: Boolean,
)

data class LisReorderMove(
    val stepNumber: Int,
    val item: IndexedPlaylistItem,
    val rangeStart: Int,
    val insertBefore: Int,
    val rangeLength: Int = 1,
    val targetRank: Int,
)

data class Tier1ReorderPlan(
    val playlistId: String,
    val initialSnapshotId: String?,
    val totalTracks: Int,
    val lisKeptCount: Int,
    val moves: List<LisReorderMove>,
    val targetOrder: List<IndexedPlaylistItem>,
    val usedEffectiveScore: Boolean,
    val usedMockData: Boolean,
)

data class Tier1ReorderProgress(
    val completedMoves: Int,
    val totalMoves: Int,
    val currentTrackTitle: String,
    val latestSnapshotId: String?,
)

data class Tier1ReorderExecutionResult(
    val appliedMoves: Int,
    val totalPlannedMoves: Int,
    val finalSnapshotId: String?,
    val pausedEarlyReason: String? = null,
    val usedMockData: Boolean = false,
)

/**
 * Phase 3 LIS Minimal-Move In-Place Tier 1 Auto-Sort Engine.
 * - Never calls `PUT /items` with `uris` (which destroys Spotify `added_at` timestamps).
 * - Computes the Longest Increasing Subsequence (LIS) of already-ordered items so only the
 *   strict minimum number of `PUT /v1/playlists/{id}/items` (`range_start`, `insert_before`)
 *   moves are issued, chaining `snapshot_id` on every step and pausing safely on 409 / 429.
 */
class Tier1ReorderEngine(
    private val apiClient: SpotifyApiClient,
    private val cacheStore: PlaylistCacheStore,
    private val snapshotCache: PlaylistSnapshotCache,
    private val mockDataProvider: OfflineMockDataProvider,
    private val rankerDao: RankerDao,
) {

    suspend fun buildTier1Plan(
        accessToken: String?,
        playlistConfig: PlaylistConfig,
        tuning: Phase3TuningConfig,
        useEffectiveScore: Boolean,
        mockDevModeEnabled: Boolean,
        overridePlaylistId: String? = null,
    ): Tier1ReorderPlan {
        val clean = playlistConfig.sanitized()
        val targetPlaylistId = overridePlaylistId?.takeIf { it.isNotBlank() } ?: clean.tier1Id
        if (!mockDevModeEnabled && targetPlaylistId.isBlank()) {
            val missingLabel = if (overridePlaylistId != null) {
                "Single Playlist ID is not configured in Settings."
            } else {
                "Tier 1 playlist ID is not configured in Settings."
            }
            throw IllegalStateException(missingLabel)
        }

        val currentTracks: List<NormalizedTrack>
        val initialSnapshotId: String?

        if (mockDevModeEnabled) {
            currentTracks = mockDataProvider.getAuditPlaylist(PlaylistRole.TIER_1).tracks
            initialSnapshotId = mockDataProvider.getMockTier1SnapshotId()
        } else {
            val token = accessToken?.takeIf { it.isNotBlank() }
                ?: throw SpotifyApiException("Connect Spotify in Settings before auto-sorting your playlist.")
            val meta = apiClient.fetchPlaylistMeta(token, targetPlaylistId)
            initialSnapshotId = meta.snapshotId
            val cacheCoordinator = com.example.data.store.PlaylistCacheCoordinator(cacheStore, snapshotCache)
            val cached = snapshotCache.getIfSnapshotMatches(targetPlaylistId, meta.snapshotId)
            currentTracks = if (cached != null) {
                cacheCoordinator.recordSnapshotHit(
                    playlistId = targetPlaylistId,
                    snapshotHit = cached,
                    resolvedName = meta.name ?: cached.playlistName,
                    forcePopulateCacheStore = false,
                )
                cached.tracks
            } else {
                val fetched = apiClient.fetchAllPlaylistTracks(token, targetPlaylistId)
                cacheCoordinator.recordRemotePlaylistFetched(
                    playlistId = targetPlaylistId,
                    snapshotId = meta.snapshotId,
                    playlistName = meta.name,
                    tracks = fetched.tracks,
                    pagesFetched = fetched.pagesFetched,
                    forcePopulateCacheStore = false,
                )
                fetched.tracks
            }
        }

        val currentItems = currentTracks.mapIndexed { idx, track ->
            IndexedPlaylistItem(
                originalIndex = idx,
                trackId = track.id,
                uri = track.uri,
                title = track.name,
                artist = track.artists,
                isLocal = track.isLocal,
            )
        }

        val allDbTracks = rankerDao.getAllTracksOnce().associateBy { it.trackId }
        val recentPlaysByTrack: Map<String, Int>
        val weightedPlaysByTrack: Map<String, Double>?
        if (useEffectiveScore) {
            val nowMs = System.currentTimeMillis()
            val sinceMs = EffectiveScoreEngine.windowStartMs(tuning.recentBoostWindowDays, nowMs)
            val rows = rankerDao.getRecentPlayTimestampsSinceOnce(sinceMs)
            val counts = HashMap<String, Int>()
            val weighted = HashMap<String, Double>()
            for (row in rows) {
                val weight = EffectiveScoreEngine.computePlayTimeDecayWeight(
                    playedAtMs = row.playedAt,
                    windowDays = tuning.recentBoostWindowDays,
                    decayRatio = tuning.timeDecayRatio,
                    nowMs = nowMs,
                )
                counts[row.trackId] = (counts[row.trackId] ?: 0) + 1
                weighted[row.trackId] = (weighted[row.trackId] ?: 0.0) + weight
            }
            recentPlaysByTrack = counts
            weightedPlaysByTrack = weighted
        } else {
            recentPlaysByTrack = emptyMap()
            weightedPlaysByTrack = null
        }

        val targetOrder = computeTargetOrder(
            currentItems = currentItems,
            tracksById = allDbTracks,
            recentPlaysByTrack = recentPlaysByTrack,
            tuning = tuning,
            useEffectiveScore = useEffectiveScore,
            weightedPlaysByTrack = weightedPlaysByTrack,
        )

        val (lisKept, moves) = planMinimalMoves(currentItems, targetOrder)

        return Tier1ReorderPlan(
            playlistId = targetPlaylistId,
            initialSnapshotId = initialSnapshotId,
            totalTracks = currentItems.size,
            lisKeptCount = lisKept,
            moves = moves,
            targetOrder = targetOrder,
            usedEffectiveScore = useEffectiveScore,
            usedMockData = mockDevModeEnabled,
        )
    }

    suspend fun executePlan(
        plan: Tier1ReorderPlan,
        accessToken: String?,
        onProgress: (Tier1ReorderProgress) -> Unit = {},
    ): Tier1ReorderExecutionResult {
        if (plan.moves.isEmpty()) {
            persistTier1Positions(plan.targetOrder)
            return Tier1ReorderExecutionResult(
                appliedMoves = 0,
                totalPlannedMoves = 0,
                finalSnapshotId = plan.initialSnapshotId,
                usedMockData = plan.usedMockData,
            )
        }

        var currentSnapshotId = plan.initialSnapshotId
        var applied = 0
        var pausedReason: String? = null

        for ((idx, move) in plan.moves.withIndex()) {
            onProgress(
                Tier1ReorderProgress(
                    completedMoves = idx,
                    totalMoves = plan.moves.size,
                    currentTrackTitle = move.item.title,
                    latestSnapshotId = currentSnapshotId,
                ),
            )

            try {
                if (plan.usedMockData) {
                    currentSnapshotId = mockDataProvider.reorderTier1Item(
                        rangeStart = move.rangeStart,
                        insertBefore = move.insertBefore,
                        rangeLength = move.rangeLength,
                    )
                } else {
                    val token = accessToken?.takeIf { it.isNotBlank() }
                        ?: throw SpotifyApiException("Connect Spotify in Settings before executing live reorder.")
                    val nextSnap = apiClient.reorderPlaylistItems(
                        accessToken = token,
                        playlistId = plan.playlistId,
                        rangeStart = move.rangeStart,
                        insertBefore = move.insertBefore,
                        rangeLength = move.rangeLength,
                        snapshotId = currentSnapshotId,
                    )
                    if (!nextSnap.isNullOrBlank()) {
                        currentSnapshotId = nextSnap
                    }
                    if (idx < plan.moves.lastIndex) {
                        delay(SpotifyApiClient.PAGE_PACE_DELAY_MS)
                    }
                }
                applied += 1
            } catch (err: SpotifyRateLimitException) {
                pausedReason = err.message ?: "Paused safely on Spotify rate limit (429)."
                break
            } catch (err: SpotifyApiException) {
                pausedReason = if (err.status == 409) {
                    "Paused safely (409 Conflict): Playlist was modified externally. Refresh and re-run to finish remaining moves."
                } else {
                    err.message ?: "Paused safely on Spotify API error (${err.status})."
                }
                break
            } catch (err: Exception) {
                pausedReason = err.message ?: "Paused safely due to network error."
                break
            }
        }

        // Persist updated tier1Position in Room for whatever order was achieved
        val finalOrder = if (applied == plan.moves.size) {
            plan.targetOrder
        } else {
            // Re-simulate only the moves that actually succeeded
            val initialItems = plan.targetOrder.sortedBy { it.originalIndex }
            simulateMoves(initialItems, plan.moves.take(applied))
        }

        if (!plan.usedMockData && applied > 0) {
            val cacheCoordinator = com.example.data.store.PlaylistCacheCoordinator(cacheStore, snapshotCache)
            val baseTracks = cacheCoordinator.getFreshestLocalTracks(plan.playlistId)
            if (baseTracks != null && baseTracks.size == finalOrder.size &&
                finalOrder.all { it.originalIndex in baseTracks.indices }
            ) {
                val reorderedTracks = finalOrder.map { baseTracks[it.originalIndex] }
                cacheCoordinator.onRemotePlaylistReplaced(
                    playlistId = plan.playlistId,
                    resultingTracks = reorderedTracks,
                    newSnapshotId = currentSnapshotId,
                )
            } else {
                snapshotCache.invalidate(plan.playlistId)
                cacheStore.remove(cacheStore.playlistKey(plan.playlistId))
            }
        }
        persistTier1Positions(finalOrder)

        onProgress(
            Tier1ReorderProgress(
                completedMoves = applied,
                totalMoves = plan.moves.size,
                currentTrackTitle = "",
                latestSnapshotId = currentSnapshotId,
            ),
        )

        return Tier1ReorderExecutionResult(
            appliedMoves = applied,
            totalPlannedMoves = plan.moves.size,
            finalSnapshotId = currentSnapshotId,
            pausedEarlyReason = pausedReason,
            usedMockData = plan.usedMockData,
        )
    }

    private suspend fun persistTier1Positions(orderedItems: List<IndexedPlaylistItem>) {
        val now = System.currentTimeMillis()
        val nonLocalMirrorKeys = orderedItems
            .filterNot { isLocalItem(it) }
            .flatMap { VersionDuplicateDetector.buildLocalMirrorKeys(it.artist, it.title) }
            .toSet()
        val seen = HashSet<String>(orderedItems.size)
        var position = 0
        for (item in orderedItems) {
            val isIgnoredMirror = isLocalItem(item) &&
                nonLocalMirrorKeys.isNotEmpty() &&
                VersionDuplicateDetector.buildLocalMirrorKeys(item.artist, item.title).any { it in nonLocalMirrorKeys }
            if (isIgnoredMirror) continue
            if (seen.add(item.trackId)) {
                rankerDao.updateTier1Position(
                    trackId = item.trackId,
                    position = position,
                    updatedAt = now,
                )
                position += 1
            }
        }
    }

    companion object {
        private fun isLocalItem(item: IndexedPlaylistItem): Boolean =
            item.isLocal || item.uri.startsWith("spotify:local:") || item.trackId.startsWith("local:")

        fun computeTargetOrder(
            currentItems: List<IndexedPlaylistItem>,
            tracksById: Map<String, TrackEloEntity>,
            recentPlaysByTrack: Map<String, Int>,
            tuning: Phase3TuningConfig,
            useEffectiveScore: Boolean,
            weightedPlaysByTrack: Map<String, Double>? = null,
        ): List<IndexedPlaylistItem> {
            val nonLocalEntityByMirrorKey = HashMap<VersionDuplicateDetector.LocalMirrorKey, TrackEloEntity>()
            for (entity in tracksById.values) {
                if (!VersionDuplicateDetector.isLocalTrack(entity)) {
                    for (key in VersionDuplicateDetector.buildLocalMirrorKeys(entity)) {
                        nonLocalEntityByMirrorKey.putIfAbsent(key, entity)
                    }
                }
            }

            fun resolveEntity(item: IndexedPlaylistItem): Pair<TrackEloEntity?, Boolean> {
                if (isLocalItem(item)) {
                    val mirroredNonLocal = VersionDuplicateDetector
                        .buildLocalMirrorKeys(item.artist, item.title)
                        .firstNotNullOfOrNull { nonLocalEntityByMirrorKey[it] }
                    if (mirroredNonLocal != null) {
                        return mirroredNonLocal to true
                    }
                }
                return tracksById[item.trackId] to false
            }

            fun scoreFor(entity: TrackEloEntity?): Double {
                if (entity == null) return Double.NEGATIVE_INFINITY
                return if (useEffectiveScore) {
                    val recentPlays = recentPlaysByTrack[entity.trackId] ?: 0
                    val weightedPlays = weightedPlaysByTrack?.get(entity.trackId)
                        ?: if (weightedPlaysByTrack != null) 0.0 else recentPlays.toDouble()
                    EffectiveScoreEngine.compute(
                        track = entity,
                        recentPlays = recentPlays,
                        tuning = tuning,
                        weightedRecentPlays = weightedPlays,
                    ).effectiveScore
                } else {
                    entity.elo
                }
            }

            val scored = currentItems.associateWith { item ->
                val (entity, isLocalMirror) = resolveEntity(item)
                scoreFor(entity) to isLocalMirror
            }

            return currentItems.sortedWith(
                compareByDescending<IndexedPlaylistItem> { scored.getValue(it).first }
                    .thenBy { scored.getValue(it).second }
                    .thenBy { it.originalIndex },
            )
        }

        /**
         * Pure O(N log N) Longest Increasing Subsequence (LIS) minimal-move planner.
         * Returns `(lisKeptCount, moves)` where executing `moves` sequentially with Spotify
         * `PUT /playlists/{id}/items` (`range_start`, `insert_before`) semantics transforms
         * `currentItems` into `targetOrder` in the exact theoretical minimum number of single-item moves.
         */
        fun planMinimalMoves(
            currentItems: List<IndexedPlaylistItem>,
            targetOrder: List<IndexedPlaylistItem>,
        ): Pair<Int, List<LisReorderMove>> {
            val n = currentItems.size
            if (n <= 1 || currentItems == targetOrder) return n to emptyList()

            // Map each unique (originalIndex, uri) pair to its target rank 0 until n
            val targetRankByKey = HashMap<Pair<Int, String>, Int>(n)
            targetOrder.forEachIndexed { rank, item ->
                targetRankByKey[item.originalIndex to item.uri] = rank
            }

            val ranks = IntArray(n) { i ->
                val item = currentItems[i]
                targetRankByKey[item.originalIndex to item.uri] ?: i
            }

            // Compute exact LIS indices over `ranks` in O(N log N)
            val lisIndexSet = computeLisIndices(ranks)
            val stationaryKeys = HashSet<Pair<Int, String>>(lisIndexSet.size)
            for (idx in lisIndexSet) {
                val item = currentItems[idx]
                stationaryKeys.add(item.originalIndex to item.uri)
            }

            // Every item NOT in the LIS must be moved exactly once.
            // Process non-LIS items in ascending targetRank order so each inserted item lands
            // right after all smaller targetRanks (which are already in final relative order!).
            val working = currentItems.toMutableList()
            val moves = mutableListOf<LisReorderMove>()

            val itemsToMove = targetOrder.filter { (it.originalIndex to it.uri) !in stationaryKeys }
            val placedOrStationaryKeys = HashSet(stationaryKeys)

            for (itemToMove in itemsToMove) {
                val moveKey = itemToMove.originalIndex to itemToMove.uri
                val moveTargetRank = targetRankByKey[moveKey] ?: continue
                val currentIdx = working.indexOfFirst { (it.originalIndex to it.uri) == moveKey }
                if (currentIdx == -1) continue

                // Find the first item in `working` that is already placed/stationary AND has a
                // larger targetRank than `itemToMove`. Insert right before it (or at end).
                var insertBefore = working.size
                for (wIdx in working.indices) {
                    val candidate = working[wIdx]
                    val candKey = candidate.originalIndex to candidate.uri
                    if (candKey == moveKey) continue
                    if (candKey in placedOrStationaryKeys) {
                        val candRank = targetRankByKey[candKey] ?: Int.MAX_VALUE
                        if (candRank > moveTargetRank) {
                            insertBefore = wIdx
                            break
                        }
                    }
                }

                // Skip no-op moves where the item is already immediately before `insertBefore`
                if (insertBefore != currentIdx && insertBefore != currentIdx + 1) {
                    moves.add(
                        LisReorderMove(
                            stepNumber = moves.size + 1,
                            item = itemToMove,
                            rangeStart = currentIdx,
                            insertBefore = insertBefore,
                            rangeLength = 1,
                            targetRank = moveTargetRank,
                        ),
                    )
                    applySpotifyMoveInPlace(working, currentIdx, insertBefore, 1)
                }

                placedOrStationaryKeys.add(moveKey)
            }

            return lisIndexSet.size to moves
        }

        fun simulateMoves(
            initial: List<IndexedPlaylistItem>,
            moves: List<LisReorderMove>,
        ): List<IndexedPlaylistItem> {
            val working = initial.toMutableList()
            for (move in moves) {
                applySpotifyMoveInPlace(working, move.rangeStart, move.insertBefore, move.rangeLength)
            }
            return working
        }

        private fun applySpotifyMoveInPlace(
            list: MutableList<IndexedPlaylistItem>,
            rangeStart: Int,
            insertBefore: Int,
            rangeLength: Int,
        ) {
            if (rangeStart !in list.indices || rangeLength <= 0 || rangeStart + rangeLength > list.size) return
            val slice = list.subList(rangeStart, rangeStart + rangeLength).toList()
            val adjustedInsert = if (insertBefore > rangeStart) {
                (insertBefore - rangeLength).coerceIn(0, list.size - rangeLength)
            } else {
                insertBefore.coerceIn(0, list.size - rangeLength)
            }
            repeat(rangeLength) { list.removeAt(rangeStart) }
            list.addAll(adjustedInsert, slice)
        }

        private fun computeLisIndices(values: IntArray): Set<Int> {
            val n = values.size
            if (n == 0) return emptySet()

            val tailIndices = IntArray(n)
            val prevIndex = IntArray(n) { -1 }
            var length = 0

            for (i in 0 until n) {
                val x = values[i]
                var lo = 0
                var hi = length
                while (lo < hi) {
                    val mid = (lo + hi) ushr 1
                    if (values[tailIndices[mid]] < x) {
                        lo = mid + 1
                    } else {
                        hi = mid
                    }
                }
                if (lo > 0) {
                    prevIndex[i] = tailIndices[lo - 1]
                }
                tailIndices[lo] = i
                if (lo == length) {
                    length++
                }
            }

            val result = HashSet<Int>(length)
            var curr = tailIndices[length - 1]
            while (curr != -1) {
                result.add(curr)
                curr = prevIndex[curr]
            }
            return result
        }
    }
}
