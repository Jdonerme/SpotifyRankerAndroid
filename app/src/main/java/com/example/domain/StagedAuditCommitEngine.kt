package com.example.domain

import com.example.data.api.NormalizedTrack
import com.example.data.api.SpotifyApiClient
import com.example.data.store.PlaylistCacheStore
import com.example.data.store.PlaylistSnapshotCache
import com.example.data.store.StagedAuditAction
import com.example.data.store.StagedAuditCommitStore
import com.example.data.store.StagedEditOp
import com.example.data.store.StagedTrackOp
import kotlin.math.ceil
import kotlinx.coroutines.delay

data class StagedPlaylistBatch(
    val playlistId: String,
    val label: String,
    val tracks: List<NormalizedTrack>,
)

data class StagedTargetSummary(
    val targetKey: String,
    val label: String,
    val addCount: Int,
    val removeCount: Int,
)

data class StagedCommitPlan(
    val rawActionCount: Int,
    val playlistAdds: List<StagedPlaylistBatch>,
    val likedSongsAdds: List<NormalizedTrack>,
    val playlistRemoves: List<StagedPlaylistBatch>,
    val targetSummaries: List<StagedTargetSummary>,
    val totalNetOps: Int,
    val estimatedApiCalls: Int,
) {
    val affectedTargetCount: Int
        get() = targetSummaries.size
}

data class StagedCommitProgress(
    val currentStepLabel: String = "",
    val completedApiCalls: Int = 0,
    val totalApiCalls: Int = 1,
)

data class StagedCommitOutcome(
    val committedTrackOps: Int,
    val apiCallsMade: Int,
    val remainingActionsCount: Int,
    val errorMessage: String? = null,
    val errorStatus: Int? = null,
) {
    val isFullSuccess: Boolean
        get() = errorMessage == null && remainingActionsCount == 0
}

/**
 * Coalesces and bulk-commits Developer Cache Mode staged Audit edits to Spotify:
 * - Cancels out opposite add+remove operations on the same playlist+track (0 API calls)
 * - Deduplicates repeated adds/removes on the same playlist+track
 * - Always executes ADDs before REMOVEs so "Move to Tier X" never orphans a track on mid-sync error
 * - Batches up to 100 tracks per playlist add/remove call and 40 tracks per Liked Songs save call
 * - Preserves only uncommitted operations in StagedAuditCommitStore if a partial error occurs
 */
class StagedAuditCommitEngine(
    private val apiClient: SpotifyApiClient,
    private val cacheStore: PlaylistCacheStore,
    private val snapshotCache: PlaylistSnapshotCache,
    private val stagedStore: StagedAuditCommitStore,
) {
    suspend fun reverseActionInCache(action: StagedAuditAction) {
        // Reverse operations in reverse chronological order to restore local cache state
        for (op in action.operations.asReversed()) {
            when (op.op) {
                StagedEditOp.ADD_TO_PLAYLIST -> {
                    val pid = op.targetPlaylistId ?: continue
                    cacheStore.removeTrack(cacheStore.playlistKey(pid), op.track)
                }
                StagedEditOp.REMOVE_FROM_PLAYLIST -> {
                    val pid = op.targetPlaylistId ?: continue
                    cacheStore.appendTrack(cacheStore.playlistKey(pid), op.track)
                }
                StagedEditOp.ADD_TO_LIKED_SONGS -> {
                    cacheStore.removeTrack(cacheStore.likedKey(), op.track)
                }
            }
        }
    }

    suspend fun commitAllStaged(
        accessToken: String,
        onProgress: (StagedCommitProgress) -> Unit = {},
    ): StagedCommitOutcome {
        val actions = stagedStore.actions.value
        if (actions.isEmpty()) {
            return StagedCommitOutcome(
                committedTrackOps = 0,
                apiCallsMade = 0,
                remainingActionsCount = 0,
            )
        }

        val plan = buildCommitPlan(actions)
        if (plan.totalNetOps == 0) {
            // All staged operations cancelled each other out — clear queue with 0 API calls
            stagedStore.clear()
            return StagedCommitOutcome(
                committedTrackOps = 0,
                apiCallsMade = 0,
                remainingActionsCount = 0,
            )
        }

        val totalCalls = plan.estimatedApiCalls.coerceAtLeast(1)
        var callsMade = 0
        var committedTrackOps = 0
        val completedKeys = mutableSetOf<CompletedOpKey>()

        suspend fun paceIfNeeded() {
            if (callsMade > 0) {
                delay(SpotifyApiClient.PAGE_PACE_DELAY_MS)
            }
        }

        try {
            // Phase A: All playlist ADDs first (100 URIs per request)
            for (batch in plan.playlistAdds) {
                val chunks = batch.tracks.chunked(SpotifyApiClient.MAX_BATCH_TRACK_URIS)
                for (chunk in chunks) {
                    paceIfNeeded()
                    onProgress(
                        StagedCommitProgress(
                            currentStepLabel = "Adding ${chunk.size} to ${batch.label}…",
                            completedApiCalls = callsMade,
                            totalApiCalls = totalCalls,
                        ),
                    )
                    apiClient.addTracksToPlaylistBatch(
                        accessToken = accessToken,
                        playlistId = batch.playlistId,
                        uris = chunk.map { it.uri },
                    )
                    callsMade += 1
                    committedTrackOps += chunk.size
                    chunk.forEach { track ->
                        completedKeys.add(
                            CompletedOpKey(
                                op = StagedEditOp.ADD_TO_PLAYLIST,
                                targetKey = batch.playlistId,
                                trackKey = trackIdentityKey(track),
                            ),
                        )
                    }
                }
                snapshotCache.invalidate(batch.playlistId)
            }

            // Phase B: All Liked Songs ADDs (40 tracks per request)
            if (plan.likedSongsAdds.isNotEmpty()) {
                val chunks = plan.likedSongsAdds.chunked(SpotifyApiClient.MAX_BATCH_LIKED_URIS)
                for (chunk in chunks) {
                    paceIfNeeded()
                    onProgress(
                        StagedCommitProgress(
                            currentStepLabel = "Saving ${chunk.size} to Liked Songs…",
                            completedApiCalls = callsMade,
                            totalApiCalls = totalCalls,
                        ),
                    )
                    apiClient.addTracksToLikedSongsBatch(
                        accessToken = accessToken,
                        tracks = chunk,
                    )
                    callsMade += 1
                    committedTrackOps += chunk.size
                    chunk.forEach { track ->
                        completedKeys.add(
                            CompletedOpKey(
                                op = StagedEditOp.ADD_TO_LIKED_SONGS,
                                targetKey = LIKED_TARGET_KEY,
                                trackKey = trackIdentityKey(track),
                            ),
                        )
                    }
                }
            }

            // Phase C: All playlist REMOVEs last (100 URIs per request for Spotify tracks; single call for local files)
            for (batch in plan.playlistRemoves) {
                val (localTracks, spotifyTracks) = batch.tracks.partition {
                    it.isLocal || it.uri.startsWith("spotify:local:")
                }

                for (chunk in spotifyTracks.chunked(SpotifyApiClient.MAX_BATCH_TRACK_URIS)) {
                    paceIfNeeded()
                    onProgress(
                        StagedCommitProgress(
                            currentStepLabel = "Removing ${chunk.size} from ${batch.label}…",
                            completedApiCalls = callsMade,
                            totalApiCalls = totalCalls,
                        ),
                    )
                    apiClient.removeTracksFromPlaylistBatch(
                        accessToken = accessToken,
                        playlistId = batch.playlistId,
                        uris = chunk.map { it.uri },
                    )
                    callsMade += 1
                    committedTrackOps += chunk.size
                    chunk.forEach { track ->
                        completedKeys.add(
                            CompletedOpKey(
                                op = StagedEditOp.REMOVE_FROM_PLAYLIST,
                                targetKey = batch.playlistId,
                                trackKey = trackIdentityKey(track),
                            ),
                        )
                    }
                }

                for (localTrack in localTracks) {
                    paceIfNeeded()
                    onProgress(
                        StagedCommitProgress(
                            currentStepLabel = "Removing local track from ${batch.label}…",
                            completedApiCalls = callsMade,
                            totalApiCalls = totalCalls,
                        ),
                    )
                    apiClient.removeTrackFromPlaylist(
                        accessToken = accessToken,
                        playlistId = batch.playlistId,
                        track = localTrack,
                    )
                    callsMade += 1
                    committedTrackOps += 1
                    completedKeys.add(
                        CompletedOpKey(
                            op = StagedEditOp.REMOVE_FROM_PLAYLIST,
                            targetKey = batch.playlistId,
                            trackKey = trackIdentityKey(localTrack),
                        ),
                    )
                }

                snapshotCache.invalidate(batch.playlistId)
            }

            stagedStore.clear()
            return StagedCommitOutcome(
                committedTrackOps = committedTrackOps,
                apiCallsMade = callsMade,
                remainingActionsCount = 0,
            )
        } catch (err: Exception) {
            val remaining = pruneCompletedFromActions(actions, completedKeys)
            stagedStore.replaceAll(remaining)
            val status = (err as? com.example.data.api.SpotifyApiException)?.status
            return StagedCommitOutcome(
                committedTrackOps = committedTrackOps,
                apiCallsMade = callsMade,
                remainingActionsCount = remaining.size,
                errorMessage = err.message ?: "Bulk commit failed.",
                errorStatus = status,
            )
        }
    }

    private data class CompletedOpKey(
        val op: StagedEditOp,
        val targetKey: String,
        val trackKey: String,
    )

    companion object {
        private const val LIKED_TARGET_KEY = "__liked_songs__"

        private enum class NetState {
            ADD,
            REMOVE,
        }

        private data class CoalescedEntry(
            val targetKey: String,
            val targetPlaylistId: String?,
            val label: String,
            val track: NormalizedTrack,
            val state: NetState,
        )

        fun trackIdentityKey(track: NormalizedTrack): String =
            track.uri.ifBlank { track.id }

        /**
         * Pure, deterministic coalescer & batch estimator used by both UI previews and the commit runner.
         */
        fun buildCommitPlan(actions: List<StagedAuditAction>): StagedCommitPlan {
            val orderedLabels = linkedMapOf<String, String>()
            val netByTargetAndTrack = linkedMapOf<Pair<String, String>, CoalescedEntry>()

            for (action in actions) {
                for (op in action.operations) {
                    val targetKey = when (op.op) {
                        StagedEditOp.ADD_TO_LIKED_SONGS -> LIKED_TARGET_KEY
                        StagedEditOp.ADD_TO_PLAYLIST, StagedEditOp.REMOVE_FROM_PLAYLIST ->
                            op.targetPlaylistId?.takeIf { it.isNotBlank() } ?: continue
                    }
                    orderedLabels[targetKey] = op.targetLabel.ifBlank {
                        if (targetKey == LIKED_TARGET_KEY) "Liked Songs" else targetKey
                    }

                    // Spotify Web API cannot add local tracks to playlists or Liked Songs
                    val isLocalTrack = op.track.isLocal || op.track.uri.startsWith("spotify:local:")
                    if (isLocalTrack && op.op != StagedEditOp.REMOVE_FROM_PLAYLIST) continue

                    val trackKey = trackIdentityKey(op.track)
                    val compositeKey = targetKey to trackKey
                    val existing = netByTargetAndTrack[compositeKey]

                    when (op.op) {
                        StagedEditOp.ADD_TO_PLAYLIST, StagedEditOp.ADD_TO_LIKED_SONGS -> {
                            if (existing?.state == NetState.REMOVE) {
                                // Remove followed by Add on same target -> net no-op (back to original state)
                                netByTargetAndTrack.remove(compositeKey)
                            } else {
                                netByTargetAndTrack[compositeKey] = CoalescedEntry(
                                    targetKey = targetKey,
                                    targetPlaylistId = op.targetPlaylistId,
                                    label = orderedLabels[targetKey] ?: op.targetLabel,
                                    track = op.track,
                                    state = NetState.ADD,
                                )
                            }
                        }

                        StagedEditOp.REMOVE_FROM_PLAYLIST -> {
                            if (existing?.state == NetState.ADD) {
                                // Add followed by Remove on same target -> cancels out completely (0 API calls!)
                                netByTargetAndTrack.remove(compositeKey)
                            } else {
                                netByTargetAndTrack[compositeKey] = CoalescedEntry(
                                    targetKey = targetKey,
                                    targetPlaylistId = op.targetPlaylistId,
                                    label = orderedLabels[targetKey] ?: op.targetLabel,
                                    track = op.track,
                                    state = NetState.REMOVE,
                                )
                            }
                        }
                    }
                }
            }

            val addsByPlaylist = linkedMapOf<String, MutableList<NormalizedTrack>>()
            val removesByPlaylist = linkedMapOf<String, MutableList<NormalizedTrack>>()
            val likedAdds = mutableListOf<NormalizedTrack>()

            for (entry in netByTargetAndTrack.values) {
                when {
                    entry.targetKey == LIKED_TARGET_KEY && entry.state == NetState.ADD ->
                        likedAdds.add(entry.track)
                    entry.state == NetState.ADD && entry.targetPlaylistId != null ->
                        addsByPlaylist.getOrPut(entry.targetPlaylistId) { mutableListOf() }.add(entry.track)
                    entry.state == NetState.REMOVE && entry.targetPlaylistId != null ->
                        removesByPlaylist.getOrPut(entry.targetPlaylistId) { mutableListOf() }.add(entry.track)
                }
            }

            val playlistAdds = addsByPlaylist.map { (pid, tracks) ->
                StagedPlaylistBatch(
                    playlistId = pid,
                    label = orderedLabels[pid] ?: pid,
                    tracks = tracks,
                )
            }
            val playlistRemoves = removesByPlaylist.map { (pid, tracks) ->
                StagedPlaylistBatch(
                    playlistId = pid,
                    label = orderedLabels[pid] ?: pid,
                    tracks = tracks,
                )
            }

            val summaryKeys = linkedSetOf<String>().apply {
                addsByPlaylist.keys.forEach { add(it) }
                if (likedAdds.isNotEmpty()) add(LIKED_TARGET_KEY)
                removesByPlaylist.keys.forEach { add(it) }
            }
            val targetSummaries = summaryKeys.map { key ->
                StagedTargetSummary(
                    targetKey = key,
                    label = orderedLabels[key] ?: if (key == LIKED_TARGET_KEY) "Liked Songs" else key,
                    addCount = if (key == LIKED_TARGET_KEY) likedAdds.size else addsByPlaylist[key]?.size ?: 0,
                    removeCount = if (key == LIKED_TARGET_KEY) 0 else removesByPlaylist[key]?.size ?: 0,
                )
            }

            val addPlaylistCalls = playlistAdds.sumOf {
                ceil(it.tracks.size.toDouble() / SpotifyApiClient.MAX_BATCH_TRACK_URIS).toInt()
            }
            val likedCalls = if (likedAdds.isEmpty()) {
                0
            } else {
                ceil(likedAdds.size.toDouble() / SpotifyApiClient.MAX_BATCH_LIKED_URIS).toInt()
            }
            val removePlaylistCalls = playlistRemoves.sumOf { batch ->
                val (local, spotify) = batch.tracks.partition {
                    it.isLocal || it.uri.startsWith("spotify:local:")
                }
                val spotifyCalls = if (spotify.isEmpty()) {
                    0
                } else {
                    ceil(spotify.size.toDouble() / SpotifyApiClient.MAX_BATCH_TRACK_URIS).toInt()
                }
                spotifyCalls + local.size
            }

            val totalNetOps = playlistAdds.sumOf { it.tracks.size } +
                likedAdds.size +
                playlistRemoves.sumOf { it.tracks.size }

            return StagedCommitPlan(
                rawActionCount = actions.size,
                playlistAdds = playlistAdds,
                likedSongsAdds = likedAdds,
                playlistRemoves = playlistRemoves,
                targetSummaries = targetSummaries,
                totalNetOps = totalNetOps,
                estimatedApiCalls = addPlaylistCalls + likedCalls + removePlaylistCalls,
            )
        }

        private fun pruneCompletedFromActions(
            actions: List<StagedAuditAction>,
            completedKeys: Set<CompletedOpKey>,
        ): List<StagedAuditAction> {
            if (completedKeys.isEmpty()) return actions
            return actions.mapNotNull { action ->
                val remainingOps = action.operations.filterNot { op ->
                    val targetKey = when (op.op) {
                        StagedEditOp.ADD_TO_LIKED_SONGS -> LIKED_TARGET_KEY
                        else -> op.targetPlaylistId.orEmpty()
                    }
                    CompletedOpKey(
                        op = op.op,
                        targetKey = targetKey,
                        trackKey = trackIdentityKey(op.track),
                    ) in completedKeys
                }
                if (remainingOps.isEmpty()) null else action.copy(operations = remainingOps)
            }
        }
    }
}
