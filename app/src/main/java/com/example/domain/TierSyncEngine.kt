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
import com.example.data.store.StagedAuditAction
import com.example.data.store.StagedAuditCommitStore
import com.example.data.store.StagedEditOp
import com.example.data.store.StagedTrackOp
import com.example.data.store.TrackTierChangeSpec
import java.util.UUID
import kotlinx.coroutines.delay

enum class TierSyncDirection(val label: String) {
    PROMOTE("Promote"),
    DEMOTE("Demote"),
}

data class TierSyncSuggestion(
    val track: TrackEloEntity,
    val fromTier: Int,
    val toTier: Int,
    val direction: TierSyncDirection,
    val boundaryElo: Double,
    val marginPastBoundaryElo: Double,
    val affectedCumulativeLabels: List<String>,
    val isLocalTrack: Boolean,
)

data class TierSyncBatchProgress(
    val completedCount: Int,
    val totalCount: Int,
    val currentTrackTitle: String,
    val detail: String,
)

data class TierSyncBatchResult(
    val appliedCount: Int,
    val skippedCount: Int,
    val failedTrackMessages: List<String>,
    val haltedEarlyReason: String? = null,
    val usedMockData: Boolean = false,
    val stagedForCommit: Boolean = false,
)

/**
 * Phase 3 One-Click Tier Sync Engine:
 * - Evaluates promotions & demotions strictly from pure `elo` (never momentum-inflated score).
 * - Enforces Hysteresis buffer (`+-30` Elo past boundary) and confidence gate
 *   (`matchCount >= minMatchesForTierMove` OR `ratingDeviation <= 120.0`).
 * - Executes checked batch moves atomically across source tier, target tier, affected
 *   Cumulative playlists (1-2 / 1-3), local caches, and Room `TrackEloEntity.currentTier`.
 */
class TierSyncEngine(
    private val apiClient: SpotifyApiClient,
    private val cacheStore: PlaylistCacheStore,
    private val snapshotCache: PlaylistSnapshotCache,
    private val mockDataProvider: OfflineMockDataProvider,
    private val rankerDao: RankerDao,
) {

    suspend fun applySelectedMoves(
        suggestions: List<TierSyncSuggestion>,
        accessToken: String?,
        playlistConfig: PlaylistConfig,
        mockDevModeEnabled: Boolean,
        onProgress: (TierSyncBatchProgress) -> Unit = {},
    ): TierSyncBatchResult {
        if (suggestions.isEmpty()) {
            return TierSyncBatchResult(0, 0, emptyList(), usedMockData = mockDevModeEnabled)
        }
        val rawClean = playlistConfig.sanitized()
        val clean = if (mockDevModeEnabled) {
            OfflineMockDataProvider.resolveMockPlaylistConfig(rawClean)
        } else {
            rawClean
        }
        var applied = 0
        var skipped = 0
        val failures = mutableListOf<String>()
        var haltedReason: String? = null

        for ((index, move) in suggestions.withIndex()) {
            val track = move.track
            onProgress(
                TierSyncBatchProgress(
                    completedCount = index,
                    totalCount = suggestions.size,
                    currentTrackTitle = track.title,
                    detail = "Tier ${move.fromTier} → Tier ${move.toTier}",
                ),
            )

            if (move.isLocalTrack) {
                skipped += 1
                failures.add("${track.title}: Local files cannot be moved via Spotify Web API.")
                continue
            }

            val fromPlaylistId = playlistIdForTier(move.fromTier, clean)
            val toPlaylistId = playlistIdForTier(move.toTier, clean)
            if (toPlaylistId.isBlank()) {
                skipped += 1
                failures.add("${track.title}: Tier ${move.toTier} playlist ID is not configured.")
                continue
            }

            val normalized = track.toNormalizedTrack()

            try {
                if (mockDevModeEnabled) {
                    applyMoveInMock(move, normalized, clean)
                } else {
                    val token = accessToken?.takeIf { it.isNotBlank() }
                        ?: throw SpotifyApiException("Connect Spotify in Settings before applying live tier sync.")
                    applyMoveLive(
                        token = token,
                        move = move,
                        normalized = normalized,
                        fromPlaylistId = fromPlaylistId,
                        toPlaylistId = toPlaylistId,
                        config = clean,
                    )
                }

                // Update local Room TrackElo row so Rankings & Audit stay immediately consistent
                val now = System.currentTimeMillis()
                val newTier1Pos = if (move.toTier == 1) Int.MAX_VALUE else null
                rankerDao.updateTrackTier(
                    trackId = track.trackId,
                    newTier = move.toTier,
                    tier1Position = newTier1Pos,
                    updatedAt = now,
                )
                applied += 1
            } catch (err: SpotifyRateLimitException) {
                haltedReason = err.message ?: "Spotify rate limit reached during batch tier sync."
                break
            } catch (err: SpotifyApiException) {
                if (err.status == 401 || err.status == 403) {
                    haltedReason = err.message ?: "Spotify write authorization required."
                    break
                }
                failures.add("${track.title}: ${err.message ?: "API error"}")
            } catch (err: Exception) {
                failures.add("${track.title}: ${err.message ?: "Unexpected error"}")
            }
        }

        onProgress(
            TierSyncBatchProgress(
                completedCount = suggestions.size,
                totalCount = suggestions.size,
                currentTrackTitle = "",
                detail = "Finished",
            ),
        )

        return TierSyncBatchResult(
            appliedCount = applied,
            skippedCount = skipped,
            failedTrackMessages = failures,
            haltedEarlyReason = haltedReason,
            usedMockData = mockDevModeEnabled,
        )
    }

    /**
     * Stages selected Promote/Demote moves into [StagedAuditCommitStore] for Developer Cache Mode
     * without making live Spotify API calls. Updates cached playlist snapshots (when already
     * cached) immediately and defers Room `track_elo.currentTier` changes until the staged queue
     * is committed so cancelling/undoing restores the Suggestions list cleanly.
     */
    suspend fun stageSelectedMoves(
        suggestions: List<TierSyncSuggestion>,
        playlistConfig: PlaylistConfig,
        stagedStore: StagedAuditCommitStore,
    ): TierSyncBatchResult {
        if (suggestions.isEmpty()) {
            return TierSyncBatchResult(0, 0, emptyList(), stagedForCommit = true)
        }
        val clean = playlistConfig.sanitized()
        var staged = 0
        var skipped = 0
        val failures = mutableListOf<String>()

        for (move in suggestions) {
            val track = move.track
            if (move.isLocalTrack) {
                skipped += 1
                failures.add("${track.title}: Local files cannot be moved via Spotify Web API.")
                continue
            }
            val toPlaylistId = playlistIdForTier(move.toTier, clean)
            if (toPlaylistId.isBlank()) {
                skipped += 1
                failures.add("${track.title}: Tier ${move.toTier} playlist ID is not configured.")
                continue
            }
            val ops = buildStagedOperations(move, clean)
            if (ops.isEmpty()) {
                skipped += 1
                continue
            }

            // Mirror ops in local cache only for playlists that already have a cached snapshot
            for (op in ops) {
                val pid = op.targetPlaylistId ?: continue
                val key = cacheStore.playlistKey(pid)
                if (cacheStore.get(key) != null) {
                    when (op.op) {
                        StagedEditOp.ADD_TO_PLAYLIST -> cacheStore.appendTrack(key, op.track)
                        StagedEditOp.REMOVE_FROM_PLAYLIST -> cacheStore.removeTrack(key, op.track)
                        else -> Unit
                    }
                }
            }

            val directionLabel = if (move.direction == TierSyncDirection.PROMOTE) "Promote" else "Demote"
            stagedStore.enqueue(
                StagedAuditAction(
                    id = UUID.randomUUID().toString(),
                    summary = "$directionLabel \"${track.title}\" (Tier ${move.fromTier} → Tier ${move.toTier})",
                    operations = ops,
                    tierUpdates = listOf(
                        TrackTierChangeSpec(
                            trackId = track.trackId,
                            newTier = move.toTier,
                            oldTier = move.fromTier,
                            newTier1Position = if (move.toTier == 1) Int.MAX_VALUE else null,
                        ),
                    ),
                ),
            )
            staged += 1
        }

        return TierSyncBatchResult(
            appliedCount = staged,
            skippedCount = skipped,
            failedTrackMessages = failures,
            stagedForCommit = true,
        )
    }

    private suspend fun applyMoveInMock(
        move: TierSyncSuggestion,
        normalized: NormalizedTrack,
        config: PlaylistConfig,
    ) {
        val fromId = playlistIdForTier(move.fromTier, config)
        val toId = playlistIdForTier(move.toTier, config)

        if (toId.isNotBlank()) {
            mockDataProvider.addTrackToPlaylist(toId, normalized, config)
        }
        if (fromId.isNotBlank()) {
            mockDataProvider.removeTrackFromPlaylist(fromId, normalized, config)
        }

        // Keep Cumulative 1-2 & 1-3 atomically consistent
        if (config.cumulative12Id.isNotBlank()) {
            if (move.fromTier > 2 && move.toTier <= 2) {
                mockDataProvider.addTrackToPlaylist(config.cumulative12Id, normalized, config)
            } else if (move.fromTier <= 2 && move.toTier > 2) {
                mockDataProvider.removeTrackFromPlaylist(config.cumulative12Id, normalized, config)
            }
        }
        if (config.cumulative13Id.isNotBlank()) {
            if (move.fromTier > 3 && move.toTier <= 3) {
                mockDataProvider.addTrackToPlaylist(config.cumulative13Id, normalized, config)
            } else if (move.fromTier <= 3 && move.toTier > 3) {
                mockDataProvider.removeTrackFromPlaylist(config.cumulative13Id, normalized, config)
            }
        }
    }

    private suspend fun applyMoveLive(
        token: String,
        move: TierSyncSuggestion,
        normalized: NormalizedTrack,
        fromPlaylistId: String,
        toPlaylistId: String,
        config: PlaylistConfig,
    ) {
        // 1. Add to destination tier first (safer than removing first!)
        apiClient.addTrackToPlaylist(token, toPlaylistId, normalized)
        cacheStore.appendTrack(cacheStore.playlistKey(toPlaylistId), normalized)
        snapshotCache.invalidate(toPlaylistId)
        delay(SpotifyApiClient.PAGE_PACE_DELAY_MS)

        // 2. Remove from source tier
        if (fromPlaylistId.isNotBlank()) {
            apiClient.removeTrackFromPlaylist(token, fromPlaylistId, normalized)
            cacheStore.removeTrack(cacheStore.playlistKey(fromPlaylistId), normalized)
            snapshotCache.invalidate(fromPlaylistId)
            delay(SpotifyApiClient.PAGE_PACE_DELAY_MS)
        }

        // 3. Cumulative 1-2 delta if crossing boundary between {1,2} and {3,4}
        if (config.cumulative12Id.isNotBlank()) {
            if (move.fromTier > 2 && move.toTier <= 2) {
                apiClient.addTrackToPlaylist(token, config.cumulative12Id, normalized)
                cacheStore.appendTrack(cacheStore.playlistKey(config.cumulative12Id), normalized)
                snapshotCache.invalidate(config.cumulative12Id)
                delay(SpotifyApiClient.PAGE_PACE_DELAY_MS)
            } else if (move.fromTier <= 2 && move.toTier > 2) {
                apiClient.removeTrackFromPlaylist(token, config.cumulative12Id, normalized)
                cacheStore.removeTrack(cacheStore.playlistKey(config.cumulative12Id), normalized)
                snapshotCache.invalidate(config.cumulative12Id)
                delay(SpotifyApiClient.PAGE_PACE_DELAY_MS)
            }
        }

        // 4. Cumulative 1-3 delta if crossing boundary between {1,2,3} and {4}
        if (config.cumulative13Id.isNotBlank()) {
            if (move.fromTier > 3 && move.toTier <= 3) {
                apiClient.addTrackToPlaylist(token, config.cumulative13Id, normalized)
                cacheStore.appendTrack(cacheStore.playlistKey(config.cumulative13Id), normalized)
                snapshotCache.invalidate(config.cumulative13Id)
                delay(SpotifyApiClient.PAGE_PACE_DELAY_MS)
            } else if (move.fromTier <= 3 && move.toTier > 3) {
                apiClient.removeTrackFromPlaylist(token, config.cumulative13Id, normalized)
                cacheStore.removeTrack(cacheStore.playlistKey(config.cumulative13Id), normalized)
                snapshotCache.invalidate(config.cumulative13Id)
                delay(SpotifyApiClient.PAGE_PACE_DELAY_MS)
            }
        }
    }

    private fun playlistIdForTier(tier: Int, config: PlaylistConfig): String = when (tier) {
        1 -> config.tier1Id
        2 -> config.tier2Id
        3 -> config.tier3Id
        4 -> config.tier4Id
        else -> ""
    }

    private fun TrackEloEntity.toNormalizedTrack(): NormalizedTrack = NormalizedTrack(
        id = trackId,
        isLocal = uri.startsWith("spotify:local:"),
        name = title,
        artists = artist,
        albumImageUrl = albumArtUrl,
        uri = uri,
    )

    companion object {
        const val CONFIDENCE_RD_THRESHOLD = 120.0

        private fun playlistIdForTierStatic(tier: Int, config: PlaylistConfig): String = when (tier) {
            1 -> config.tier1Id
            2 -> config.tier2Id
            3 -> config.tier3Id
            4 -> config.tier4Id
            else -> ""
        }

        /**
         * Builds the ordered playlist operations for a tier move:
         * always ADDs to destination tier first, then REMOVEs from source tier, then applies any
         * Cumulative 1–2 / 1–3 boundary deltas.
         */
        fun buildStagedOperations(
            move: TierSyncSuggestion,
            config: PlaylistConfig,
        ): List<StagedTrackOp> {
            val clean = config.sanitized()
            val normalized = NormalizedTrack(
                id = move.track.trackId,
                isLocal = move.track.uri.startsWith("spotify:local:"),
                name = move.track.title,
                artists = move.track.artist,
                albumImageUrl = move.track.albumArtUrl,
                uri = move.track.uri,
            )
            val fromId = playlistIdForTierStatic(move.fromTier, clean)
            val toId = playlistIdForTierStatic(move.toTier, clean)
            val ops = mutableListOf<StagedTrackOp>()

            if (toId.isNotBlank()) {
                ops.add(
                    StagedTrackOp(
                        op = StagedEditOp.ADD_TO_PLAYLIST,
                        targetPlaylistId = toId,
                        targetLabel = "Tier ${move.toTier}",
                        track = normalized,
                    ),
                )
            }
            if (fromId.isNotBlank() && fromId != toId) {
                ops.add(
                    StagedTrackOp(
                        op = StagedEditOp.REMOVE_FROM_PLAYLIST,
                        targetPlaylistId = fromId,
                        targetLabel = "Tier ${move.fromTier}",
                        track = normalized,
                    ),
                )
            }
            if (clean.cumulative12Id.isNotBlank()) {
                if (move.fromTier > 2 && move.toTier <= 2) {
                    ops.add(
                        StagedTrackOp(
                            op = StagedEditOp.ADD_TO_PLAYLIST,
                            targetPlaylistId = clean.cumulative12Id,
                            targetLabel = "Cumulative 1–2",
                            track = normalized,
                        ),
                    )
                } else if (move.fromTier <= 2 && move.toTier > 2) {
                    ops.add(
                        StagedTrackOp(
                            op = StagedEditOp.REMOVE_FROM_PLAYLIST,
                            targetPlaylistId = clean.cumulative12Id,
                            targetLabel = "Cumulative 1–2",
                            track = normalized,
                        ),
                    )
                }
            }
            if (clean.cumulative13Id.isNotBlank()) {
                if (move.fromTier > 3 && move.toTier <= 3) {
                    ops.add(
                        StagedTrackOp(
                            op = StagedEditOp.ADD_TO_PLAYLIST,
                            targetPlaylistId = clean.cumulative13Id,
                            targetLabel = "Cumulative 1–3",
                            track = normalized,
                        ),
                    )
                } else if (move.fromTier <= 3 && move.toTier > 3) {
                    ops.add(
                        StagedTrackOp(
                            op = StagedEditOp.REMOVE_FROM_PLAYLIST,
                            targetPlaylistId = clean.cumulative13Id,
                            targetLabel = "Cumulative 1–3",
                            track = normalized,
                        ),
                    )
                }
            }
            return ops
        }

        /**
         * Pure evaluation of eligible Promotion / Demotion moves enforcing:
         * - Confidence gate: `matchCount >= minMatchesForTierMove` OR `ratingDeviation <= 120.0`
         * - Hysteresis buffer: `+-hysteresisBufferElo` past the tier cutoff using pure `elo`
         */
        fun evaluateSuggestions(
            tracks: List<TrackEloEntity>,
            tuning: Phase3TuningConfig,
            hasTier4Playlist: Boolean,
            maxTier: Int = if (hasTier4Playlist) 4 else 3,
        ): List<TierSyncSuggestion> {
            val effectiveMaxTier = maxTier.coerceIn(1, 4)
            if (effectiveMaxTier <= 1) return emptyList()
            val allowTier4 = effectiveMaxTier >= 4 && hasTier4Playlist
            val allowTier3 = effectiveMaxTier >= 3

            val buffer = tuning.hysteresisBufferElo.coerceAtLeast(0.0)
            val minMatches = tuning.minMatchesForTierMove.coerceAtLeast(1)
            val t1Cutoff = tuning.tier1Boundary
            val t2Cutoff = tuning.tier2Boundary
            val t3Cutoff = tuning.tier3Boundary

            val suggestions = mutableListOf<TierSyncSuggestion>()

            for (track in tracks) {
                val confident = track.matchCount >= minMatches ||
                    track.ratingDeviation <= CONFIDENCE_RD_THRESHOLD
                if (!confident) continue

                val elo = track.elo
                val fromTier = track.currentTier.coerceIn(1, 4)

                var targetTier = fromTier
                var crossedBoundary = 0.0
                var marginPast = 0.0

                // Check upward promotion (with +buffer hysteresis)
                when (fromTier) {
                    2 -> {
                        if (elo >= t1Cutoff + buffer) {
                            targetTier = 1
                            crossedBoundary = t1Cutoff
                            marginPast = elo - t1Cutoff
                        }
                    }
                    3 -> {
                        if (elo >= t1Cutoff + buffer) {
                            targetTier = 1
                            crossedBoundary = t1Cutoff
                            marginPast = elo - t1Cutoff
                        } else if (elo >= t2Cutoff + buffer) {
                            targetTier = 2
                            crossedBoundary = t2Cutoff
                            marginPast = elo - t2Cutoff
                        }
                    }
                    4 -> {
                        if (elo >= t1Cutoff + buffer) {
                            targetTier = 1
                            crossedBoundary = t1Cutoff
                            marginPast = elo - t1Cutoff
                        } else if (elo >= t2Cutoff + buffer) {
                            targetTier = 2
                            crossedBoundary = t2Cutoff
                            marginPast = elo - t2Cutoff
                        } else if (allowTier3 && elo >= t3Cutoff + buffer) {
                            targetTier = 3
                            crossedBoundary = t3Cutoff
                            marginPast = elo - t3Cutoff
                        }
                    }
                }

                // Check downward demotion (with -buffer hysteresis) if not promoting
                if (targetTier == fromTier) {
                    when (fromTier) {
                        1 -> {
                            if (allowTier4 && elo <= t3Cutoff - buffer) {
                                targetTier = 4
                                crossedBoundary = t3Cutoff
                                marginPast = t3Cutoff - elo
                            } else if (allowTier3 && elo <= t2Cutoff - buffer) {
                                targetTier = 3
                                crossedBoundary = t2Cutoff
                                marginPast = t2Cutoff - elo
                            } else if (elo <= t1Cutoff - buffer) {
                                targetTier = 2
                                crossedBoundary = t1Cutoff
                                marginPast = t1Cutoff - elo
                            }
                        }
                        2 -> {
                            if (allowTier4 && elo <= t3Cutoff - buffer) {
                                targetTier = 4
                                crossedBoundary = t3Cutoff
                                marginPast = t3Cutoff - elo
                            } else if (allowTier3 && elo <= t2Cutoff - buffer) {
                                targetTier = 3
                                crossedBoundary = t2Cutoff
                                marginPast = t2Cutoff - elo
                            }
                        }
                        3 -> {
                            if (allowTier4 && elo <= t3Cutoff - buffer) {
                                targetTier = 4
                                crossedBoundary = t3Cutoff
                                marginPast = t3Cutoff - elo
                            }
                        }
                    }
                }

                if (targetTier == fromTier) continue

                val direction = if (targetTier < fromTier) {
                    TierSyncDirection.PROMOTE
                } else {
                    TierSyncDirection.DEMOTE
                }

                val cumLabels = buildList {
                    if (fromTier > 2 && targetTier <= 2) add("+Cum 1–2")
                    if (fromTier <= 2 && targetTier > 2) add("−Cum 1–2")
                    if (fromTier > 3 && targetTier <= 3) add("+Cum 1–3")
                    if (fromTier <= 3 && targetTier > 3) add("−Cum 1–3")
                }

                suggestions.add(
                    TierSyncSuggestion(
                        track = track,
                        fromTier = fromTier,
                        toTier = targetTier,
                        direction = direction,
                        boundaryElo = crossedBoundary,
                        marginPastBoundaryElo = marginPast,
                        affectedCumulativeLabels = cumLabels,
                        isLocalTrack = track.uri.startsWith("spotify:local:"),
                    ),
                )
            }

            return suggestions.sortedWith(
                compareBy<TierSyncSuggestion> { it.direction != TierSyncDirection.PROMOTE }
                    .thenByDescending { it.marginPastBoundaryElo }
                    .thenBy { it.track.title },
            )
        }
    }
}
