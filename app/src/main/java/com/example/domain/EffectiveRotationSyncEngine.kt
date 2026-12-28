package com.example.domain

import com.example.data.api.NormalizedTrack
import com.example.data.api.SpotifyApiClient
import com.example.data.api.SpotifyApiException
import com.example.data.api.SpotifyRateLimitException
import com.example.data.db.RankerDao
import com.example.data.db.TrackEloEntity
import com.example.data.mock.OfflineMockDataProvider
import com.example.data.store.EffectiveRotationConfig
import com.example.data.store.Phase3TuningConfig
import com.example.data.store.PlaylistCacheStore
import com.example.data.store.PlaylistSnapshotCache
import java.util.Locale
import kotlin.math.ceil
import kotlinx.coroutines.delay

data class EffectiveRotationTrack(
    val entity: TrackEloEntity,
    val breakdown: EffectiveScoreBreakdown,
    val targetRank: Int,
)

data class EffectiveRotationRemoval(
    val trackId: String,
    val uri: String,
    val title: String,
    val artist: String,
    val albumArtUrl: String?,
    val reason: String,
)

data class EffectiveRotationPlan(
    val playlistId: String,
    val playlistName: String,
    val initialSnapshotId: String?,
    val topN: Int,
    val currentCount: Int,
    val targetCount: Int,
    val additions: List<EffectiveRotationTrack>,
    val removals: List<EffectiveRotationRemoval>,
    val removalUris: List<String>,
    val lisKeptCount: Int,
    val reorderMoves: List<LisReorderMove>,
    val targetTopTracks: List<EffectiveRotationTrack>,
    val usedMockData: Boolean,
) {
    val isAlreadySynced: Boolean
        get() = additions.isEmpty() && removalUris.isEmpty() && reorderMoves.isEmpty()

    val estimatedApiCalls: Int
        get() {
            val removeBatches = if (removalUris.isEmpty()) 0 else ceil(removalUris.size / 100.0).toInt()
            val addBatches = if (additions.isEmpty()) 0 else ceil(additions.size / 100.0).toInt()
            return removeBatches + addBatches + reorderMoves.size
        }
}

data class EffectiveRotationProgress(
    val phaseLabel: String,
    val completedSteps: Int,
    val totalSteps: Int,
    val detailText: String,
    val latestSnapshotId: String?,
)

data class EffectiveRotationExecutionResult(
    val addedCount: Int,
    val removedCount: Int,
    val appliedMoves: Int,
    val totalPlannedMoves: Int,
    val finalSnapshotId: String?,
    val pausedEarlyReason: String? = null,
    val usedMockData: Boolean = false,
)

/**
 * Auto-managed Effective Score Rotation Playlist Engine:
 * - Pulls the **Top N** tracks across all tiers sorted strictly by **Effective Score**
 *   (`pureElo + RecentPlayBoost`).
 * - Syncs a user-configured dedicated Spotify playlist using:
 *   1. Batched removals (100 URIs per DELETE call) for tracks outside Top N or duplicates,
 *   2. Batched additions (100 URIs per POST call) in exact target Effective Score order,
 *   3. Minimal LIS in-place `PUT /items` moves (`range_start`, `insert_before`) so retained
 *      tracks preserve their Spotify `added_at` timestamps and empty playlists sync with 0 moves.
 */
class EffectiveRotationSyncEngine(
    private val apiClient: SpotifyApiClient,
    private val cacheStore: PlaylistCacheStore,
    private val snapshotCache: PlaylistSnapshotCache,
    private val mockDataProvider: OfflineMockDataProvider,
    private val rankerDao: RankerDao,
) {

    suspend fun buildPlan(
        accessToken: String?,
        config: EffectiveRotationConfig,
        tuning: Phase3TuningConfig,
        mockDevModeEnabled: Boolean,
    ): EffectiveRotationPlan {
        val cleanConfig = config.sanitized()
        val playlistId = cleanConfig.targetPlaylistId
        if (!mockDevModeEnabled && playlistId.isBlank()) {
            throw IllegalStateException(
                "Effective Score Rotation playlist ID is blank. Set an existing Spotify playlist ID in Settings.",
            )
        }

        val currentTracks: List<NormalizedTrack>
        val playlistName: String
        val initialSnapshotId: String?

        if (mockDevModeEnabled) {
            currentTracks = mockDataProvider.getEffectiveRotationTracks()
            playlistName = "Effective Score Rotation (Mock)"
            initialSnapshotId = mockDataProvider.getMockEffectiveRotationSnapshotId()
        } else {
            val token = accessToken?.takeIf { it.isNotBlank() }
                ?: throw SpotifyApiException("Connect Spotify in Settings before syncing Effective Score Rotation.")
            val meta = apiClient.fetchPlaylistMeta(token, playlistId)
            playlistName = meta.name?.takeIf { it.isNotBlank() } ?: "Effective Score Rotation"
            initialSnapshotId = meta.snapshotId
            val cacheCoordinator = com.example.data.store.PlaylistCacheCoordinator(cacheStore, snapshotCache)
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

        val allTracks = rankerDao.getAllTracksOnce()
        val nowMs = System.currentTimeMillis()
        val boostSinceMs = EffectiveScoreEngine.windowStartMs(tuning.recentBoostWindowDays, nowMs)
        val boostRows = rankerDao.getRecentPlayTimestampsSinceOnce(boostSinceMs)
        val recentPlaysByTrack = HashMap<String, Int>()
        val weightedPlaysByTrack = HashMap<String, Double>()
        for (row in boostRows) {
            val weight = EffectiveScoreEngine.computePlayTimeDecayWeight(
                playedAtMs = row.playedAt,
                windowDays = tuning.recentBoostWindowDays,
                decayRatio = tuning.timeDecayRatio,
                nowMs = nowMs,
            )
            recentPlaysByTrack[row.trackId] = (recentPlaysByTrack[row.trackId] ?: 0) + 1
            weightedPlaysByTrack[row.trackId] = (weightedPlaysByTrack[row.trackId] ?: 0.0) + weight
        }
        val fatigueSinceMs = EffectiveScoreEngine.windowStartMs(tuning.earFatigueWindowDays, nowMs)
        val fatiguePlaysByTrack = if (tuning.earFatigueWindowDays == tuning.recentBoostWindowDays) {
            recentPlaysByTrack
        } else {
            rankerDao.getRecentPlayCountsSinceOnce(fatigueSinceMs)
                .associate { it.trackId to it.recentPlays }
        }

        return computePlan(
            allTracks = allTracks,
            recentPlaysByTrack = recentPlaysByTrack,
            currentPlaylistTracks = currentTracks,
            config = cleanConfig,
            tuning = tuning,
            playlistName = playlistName,
            initialSnapshotId = initialSnapshotId,
            usedMockData = mockDevModeEnabled,
            fatiguePlaysByTrack = fatiguePlaysByTrack,
            weightedPlaysByTrack = weightedPlaysByTrack,
        )
    }

    suspend fun executePlan(
        plan: EffectiveRotationPlan,
        accessToken: String?,
        onProgress: (EffectiveRotationProgress) -> Unit = {},
    ): EffectiveRotationExecutionResult {
        if (plan.isAlreadySynced) {
            return EffectiveRotationExecutionResult(
                addedCount = 0,
                removedCount = 0,
                appliedMoves = 0,
                totalPlannedMoves = 0,
                finalSnapshotId = plan.initialSnapshotId,
                usedMockData = plan.usedMockData,
            )
        }

        val token = if (!plan.usedMockData) {
            accessToken?.takeIf { it.isNotBlank() }
                ?: throw SpotifyApiException("Connect Spotify in Settings before syncing live playlists.")
        } else {
            null
        }

        val removeBatches = plan.removalUris.chunked(SpotifyApiClient.MAX_BATCH_TRACK_URIS)
        val addBatches = plan.additions.chunked(SpotifyApiClient.MAX_BATCH_TRACK_URIS)
        val totalSteps = (removeBatches.size + addBatches.size + plan.reorderMoves.size).coerceAtLeast(1)

        var completedSteps = 0
        var removedCount = 0
        var addedCount = 0
        var appliedMoves = 0
        var currentSnapshotId = plan.initialSnapshotId
        var pausedReason: String? = null

        val cacheCoordinator = com.example.data.store.PlaylistCacheCoordinator(cacheStore, snapshotCache)
        val workingTracks = if (!plan.usedMockData) {
            cacheCoordinator.getFreshestLocalTracks(plan.playlistId)?.toMutableList()
        } else {
            null
        }

        // 1. Batch remove tracks outside Top N (or duplicates)
        for ((batchIdx, batchUris) in removeBatches.withIndex()) {
            onProgress(
                EffectiveRotationProgress(
                    phaseLabel = "Removing out-of-range tracks",
                    completedSteps = completedSteps,
                    totalSteps = totalSteps,
                    detailText = "Batch ${batchIdx + 1}/${removeBatches.size} (${batchUris.size} tracks)",
                    latestSnapshotId = currentSnapshotId,
                ),
            )
            try {
                if (plan.usedMockData) {
                    currentSnapshotId = mockDataProvider.removeTracksFromEffectiveRotation(batchUris.toSet())
                } else {
                    val nextSnap = apiClient.removeTracksFromPlaylistBatch(
                        accessToken = token!!,
                        playlistId = plan.playlistId,
                        uris = batchUris,
                    )
                    if (!nextSnap.isNullOrBlank()) currentSnapshotId = nextSnap
                    val batchUriSet = batchUris.toSet()
                    workingTracks?.removeAll { it.uri in batchUriSet }
                    delay(SpotifyApiClient.PAGE_PACE_DELAY_MS)
                }
                removedCount += batchUris.size
                completedSteps += 1
            } catch (err: SpotifyRateLimitException) {
                pausedReason = err.message ?: "Paused safely on Spotify rate limit (429)."
                break
            } catch (err: SpotifyApiException) {
                pausedReason = err.message ?: "Paused safely on Spotify API error (${err.status})."
                break
            } catch (err: Exception) {
                pausedReason = err.message ?: "Paused safely due to network error."
                break
            }
        }

        // 2. Batch add entering Top N tracks in exact target Effective Score order
        if (pausedReason == null) {
            for ((batchIdx, batchTracks) in addBatches.withIndex()) {
                onProgress(
                    EffectiveRotationProgress(
                        phaseLabel = "Adding Top ${plan.topN} tracks",
                        completedSteps = completedSteps,
                        totalSteps = totalSteps,
                        detailText = "Batch ${batchIdx + 1}/${addBatches.size} (${batchTracks.size} tracks)",
                        latestSnapshotId = currentSnapshotId,
                    ),
                )
                try {
                    val normalizedBatch = batchTracks.map { item ->
                        NormalizedTrack(
                            id = item.entity.trackId,
                            isLocal = false,
                            name = item.entity.title,
                            artists = item.entity.artist,
                            albumImageUrl = item.entity.albumArtUrl,
                            uri = item.entity.uri,
                        )
                    }
                    if (plan.usedMockData) {
                        currentSnapshotId = mockDataProvider.addTracksToEffectiveRotation(normalizedBatch)
                    } else {
                        val nextSnap = apiClient.addTracksToPlaylistBatch(
                            accessToken = token!!,
                            playlistId = plan.playlistId,
                            uris = batchTracks.map { it.entity.uri },
                        )
                        if (!nextSnap.isNullOrBlank()) currentSnapshotId = nextSnap
                        workingTracks?.addAll(normalizedBatch)
                        delay(SpotifyApiClient.PAGE_PACE_DELAY_MS)
                    }
                    addedCount += batchTracks.size
                    completedSteps += 1
                } catch (err: SpotifyRateLimitException) {
                    pausedReason = err.message ?: "Paused safely on Spotify rate limit (429)."
                    break
                } catch (err: SpotifyApiException) {
                    pausedReason = err.message ?: "Paused safely on Spotify API error (${err.status})."
                    break
                } catch (err: Exception) {
                    pausedReason = err.message ?: "Paused safely due to network error."
                    break
                }
            }
        }

        // 3. Execute minimal LIS in-place moves to align order while keeping Date Added on retained tracks
        if (pausedReason == null) {
            for ((idx, move) in plan.reorderMoves.withIndex()) {
                onProgress(
                    EffectiveRotationProgress(
                        phaseLabel = "Reordering in place",
                        completedSteps = completedSteps,
                        totalSteps = totalSteps,
                        detailText = "Move ${idx + 1}/${plan.reorderMoves.size}: ${move.item.title}",
                        latestSnapshotId = currentSnapshotId,
                    ),
                )
                try {
                    if (plan.usedMockData) {
                        currentSnapshotId = mockDataProvider.reorderEffectiveRotationItem(
                            rangeStart = move.rangeStart,
                            insertBefore = move.insertBefore,
                            rangeLength = move.rangeLength,
                        )
                    } else {
                        val nextSnap = apiClient.reorderPlaylistItems(
                            accessToken = token!!,
                            playlistId = plan.playlistId,
                            rangeStart = move.rangeStart,
                            insertBefore = move.insertBefore,
                            rangeLength = move.rangeLength,
                            snapshotId = currentSnapshotId,
                        )
                        if (!nextSnap.isNullOrBlank()) currentSnapshotId = nextSnap
                        if (workingTracks != null && move.rangeStart in workingTracks.indices) {
                            val sliceEnd = (move.rangeStart + move.rangeLength).coerceAtMost(workingTracks.size)
                            val moved = workingTracks.subList(move.rangeStart, sliceEnd).toList()
                            workingTracks.subList(move.rangeStart, sliceEnd).clear()
                            val adjustedInsert = if (move.insertBefore > move.rangeStart) {
                                (move.insertBefore - moved.size).coerceIn(0, workingTracks.size)
                            } else {
                                move.insertBefore.coerceIn(0, workingTracks.size)
                            }
                            workingTracks.addAll(adjustedInsert, moved)
                        }
                        if (idx < plan.reorderMoves.lastIndex) {
                            delay(SpotifyApiClient.PAGE_PACE_DELAY_MS)
                        }
                    }
                    appliedMoves += 1
                    completedSteps += 1
                } catch (err: SpotifyRateLimitException) {
                    pausedReason = err.message ?: "Paused safely on Spotify rate limit (429)."
                    break
                } catch (err: SpotifyApiException) {
                    pausedReason = if (err.status == 409) {
                        "Paused safely (409 Conflict): Playlist was modified externally. Refresh and sync again to finish."
                    } else {
                        err.message ?: "Paused safely on Spotify API error (${err.status})."
                    }
                    break
                } catch (err: Exception) {
                    pausedReason = err.message ?: "Paused safely due to network error."
                    break
                }
            }
        }

        if (!plan.usedMockData && (removedCount > 0 || addedCount > 0 || appliedMoves > 0)) {
            if (workingTracks != null) {
                cacheCoordinator.onRemotePlaylistReplaced(
                    playlistId = plan.playlistId,
                    resultingTracks = workingTracks,
                    newSnapshotId = currentSnapshotId,
                    playlistName = plan.playlistName,
                )
            } else {
                snapshotCache.invalidate(plan.playlistId)
                cacheStore.remove(cacheStore.playlistKey(plan.playlistId))
            }
        }

        onProgress(
            EffectiveRotationProgress(
                phaseLabel = if (pausedReason == null) "Sync complete" else "Paused safely",
                completedSteps = completedSteps,
                totalSteps = totalSteps,
                detailText = pausedReason ?: "Effective Score Rotation is up to date.",
                latestSnapshotId = currentSnapshotId,
            ),
        )

        return EffectiveRotationExecutionResult(
            addedCount = addedCount,
            removedCount = removedCount,
            appliedMoves = appliedMoves,
            totalPlannedMoves = plan.reorderMoves.size,
            finalSnapshotId = currentSnapshotId,
            pausedEarlyReason = pausedReason,
            usedMockData = plan.usedMockData,
        )
    }

    companion object {
        /**
         * Pure planner computing exact removals, ordered additions, and minimal LIS reorder moves
         * for the Top N Effective Score Rotation playlist.
         */
        fun computePlan(
            allTracks: List<TrackEloEntity>,
            recentPlaysByTrack: Map<String, Int>,
            currentPlaylistTracks: List<NormalizedTrack>,
            config: EffectiveRotationConfig,
            tuning: Phase3TuningConfig,
            playlistName: String = "Effective Score Rotation",
            initialSnapshotId: String? = null,
            usedMockData: Boolean = false,
            fatiguePlaysByTrack: Map<String, Int> = recentPlaysByTrack,
            weightedPlaysByTrack: Map<String, Double>? = null,
        ): EffectiveRotationPlan {
            val cleanConfig = config.sanitized()
            val topN = cleanConfig.topN

            val targetTracks = allTracks
                .asSequence()
                .filter { track ->
                    track.uri.isNotBlank() && !track.uri.startsWith("spotify:local:")
                }
                .map { track ->
                    val recentPlays = recentPlaysByTrack[track.trackId] ?: 0
                    val weightedPlays = weightedPlaysByTrack?.get(track.trackId)
                        ?: if (weightedPlaysByTrack != null) 0.0 else recentPlays.toDouble()
                    val fatiguePlays = fatiguePlaysByTrack[track.trackId] ?: 0
                    val breakdown = EffectiveScoreEngine.compute(
                        track = track,
                        recentPlays = recentPlays,
                        tuning = tuning,
                        fatiguePlays = fatiguePlays,
                        weightedRecentPlays = weightedPlays,
                    )
                    track to breakdown
                }
                .sortedWith(
                    compareByDescending<Pair<TrackEloEntity, EffectiveScoreBreakdown>> { it.second.effectiveScore }
                        .thenByDescending { it.second.pureElo }
                        .thenBy { it.first.title.lowercase(Locale.US) }
                        .thenBy { it.first.trackId },
                )
                .take(topN)
                .mapIndexed { idx, (entity, breakdown) ->
                    EffectiveRotationTrack(
                        entity = entity,
                        breakdown = breakdown,
                        targetRank = idx + 1,
                    )
                }
                .toList()

            val targetById = targetTracks.associateBy { it.entity.trackId }
            val targetByUri = targetTracks.associateBy { it.entity.uri }

            fun resolveTargetId(track: NormalizedTrack): String? {
                if (track.isLocal || track.uri.startsWith("spotify:local:")) return null
                if (track.id in targetById) return track.id
                val linked = track.linkedFromId
                if (!linked.isNullOrBlank() && linked in targetById) return linked
                return targetByUri[track.uri]?.entity?.trackId
            }

            // Count how many times each target track currently appears in the playlist
            val targetCounts = HashMap<String, Int>()
            for (track in currentPlaylistTracks) {
                val matchedId = resolveTargetId(track) ?: continue
                targetCounts[matchedId] = (targetCounts[matchedId] ?: 0) + 1
            }

            // Remove any non-local track outside Top N, plus any duplicated target URI
            // (Spotify DELETE removes all copies of a URI; step 2 will re-add 1 clean copy).
            val removalUriSet = LinkedHashSet<String>()
            val removals = mutableListOf<EffectiveRotationRemoval>()
            val seenRemovalTrackKeys = HashSet<String>()

            for (track in currentPlaylistTracks) {
                if (track.isLocal || track.uri.startsWith("spotify:local:") || track.uri.isBlank()) continue
                val matchedId = resolveTargetId(track)
                val isDuplicateTarget = matchedId != null && (targetCounts[matchedId] ?: 0) > 1
                if (matchedId == null || isDuplicateTarget) {
                    removalUriSet.add(track.uri)
                    if (seenRemovalTrackKeys.add(track.uri)) {
                        removals.add(
                            EffectiveRotationRemoval(
                                trackId = track.id,
                                uri = track.uri,
                                title = track.name,
                                artist = track.artists,
                                albumArtUrl = track.albumImageUrl,
                                reason = if (isDuplicateTarget) {
                                    "Duplicate in playlist (deduping)"
                                } else {
                                    "Outside Top $topN by Effective Score"
                                },
                            ),
                        )
                    }
                }
            }

            // Simulate the playlist immediately after batch removals
            val postRemovalTracks = currentPlaylistTracks.filter { it.uri !in removalUriSet }
            val retainedTargetIds = HashSet<String>(postRemovalTracks.size)
            for (track in postRemovalTracks) {
                val matchedId = resolveTargetId(track)
                if (matchedId != null) retainedTargetIds.add(matchedId)
            }

            // Entering tracks stay in exact target Effective Score order so appending them
            // yields 0 LIS moves on an empty playlist and minimizes moves on partial updates.
            val additions = targetTracks.filter { it.entity.trackId !in retainedTargetIds }

            // Build simulated playlist after removals + appended additions
            val simulatedCurrent = ArrayList<IndexedPlaylistItem>(postRemovalTracks.size + additions.size)
            val currentItemByTargetId = HashMap<String, IndexedPlaylistItem>(targetTracks.size)
            val preservedLocalItems = mutableListOf<IndexedPlaylistItem>()

            postRemovalTracks.forEachIndexed { idx, track ->
                val matchedId = resolveTargetId(track)
                val indexed = IndexedPlaylistItem(
                    originalIndex = idx,
                    trackId = matchedId ?: track.id,
                    uri = track.uri,
                    title = track.name,
                    artist = track.artists,
                    isLocal = track.isLocal || track.uri.startsWith("spotify:local:"),
                )
                simulatedCurrent.add(indexed)
                if (matchedId != null) {
                    currentItemByTargetId[matchedId] = indexed
                } else {
                    preservedLocalItems.add(indexed)
                }
            }

            additions.forEachIndexed { offset, addTrack ->
                val indexed = IndexedPlaylistItem(
                    originalIndex = postRemovalTracks.size + offset,
                    trackId = addTrack.entity.trackId,
                    uri = addTrack.entity.uri,
                    title = addTrack.entity.title,
                    artist = addTrack.entity.artist,
                    isLocal = false,
                )
                simulatedCurrent.add(indexed)
                currentItemByTargetId[addTrack.entity.trackId] = indexed
            }

            // Desired final order: exact targetTracks order followed by any local files
            val simulatedTarget = ArrayList<IndexedPlaylistItem>(simulatedCurrent.size)
            for (target in targetTracks) {
                currentItemByTargetId[target.entity.trackId]?.let { simulatedTarget.add(it) }
            }
            simulatedTarget.addAll(preservedLocalItems)

            val (lisKeptCount, reorderMoves) = Tier1ReorderEngine.planMinimalMoves(
                currentItems = simulatedCurrent,
                targetOrder = simulatedTarget,
            )

            return EffectiveRotationPlan(
                playlistId = cleanConfig.targetPlaylistId,
                playlistName = playlistName,
                initialSnapshotId = initialSnapshotId,
                topN = topN,
                currentCount = currentPlaylistTracks.size,
                targetCount = targetTracks.size,
                additions = additions,
                removals = removals,
                removalUris = removalUriSet.toList(),
                lisKeptCount = lisKeptCount,
                reorderMoves = reorderMoves,
                targetTopTracks = targetTracks,
                usedMockData = usedMockData,
            )
        }
    }
}
