package com.example.domain

import com.example.data.api.NormalizedTrack
import com.example.data.api.SpotifyApiClient
import com.example.data.db.RankerDao
import com.example.data.store.AlbumUpgradeStore
import com.example.data.store.PlaylistCacheCoordinator
import com.example.data.store.PlaylistCacheStore
import com.example.data.store.PlaylistSnapshotCache
import com.example.data.store.StagedAuditAction
import com.example.data.store.StagedAuditCommitStore
import com.example.data.store.StagedEditOp
import com.example.data.store.StagedTrackOp
import com.example.data.store.TrackIdMigrationSpec
import com.example.data.store.TrackTierChangeSpec
import java.util.Locale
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
    val likedSongsRemoves: List<NormalizedTrack> = emptyList(),
    val playlistRemoves: List<StagedPlaylistBatch>,
    val conditionalLikedSwaps: List<TrackIdMigrationSpec> = emptyList(),
    val targetSummaries: List<StagedTargetSummary>,
    val totalNetOps: Int,
    val estimatedApiCalls: Int,
) {
    val affectedTargetCount: Int
        get() = targetSummaries.size

    val hasAnyWork: Boolean
        get() = totalNetOps > 0 || conditionalLikedSwaps.isNotEmpty()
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
    val migratedTrackCount: Int = 0,
    val likedSongsSwappedCount: Int = 0,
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
    private val rankerDao: RankerDao? = null,
    private val albumUpgradeStore: AlbumUpgradeStore? = null,
) {
    private val cacheCoordinator = PlaylistCacheCoordinator(cacheStore, snapshotCache)

    suspend fun reverseActionInCache(action: StagedAuditAction) {
        if (!action.appliedToLocalCache) return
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
                StagedEditOp.REMOVE_FROM_LIKED_SONGS -> {
                    cacheStore.appendTrack(cacheStore.likedKey(), op.track)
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
        if (!plan.hasAnyWork) {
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
        var likedSongsSwappedCount = 0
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
                    val newSnapshotId = apiClient.addTracksToPlaylistBatch(
                        accessToken = accessToken,
                        playlistId = batch.playlistId,
                        uris = chunk.map { it.uri },
                    )
                    cacheCoordinator.onRemoteTracksAdded(
                        playlistId = batch.playlistId,
                        addedTracks = chunk,
                        newSnapshotId = newSnapshotId,
                        playlistName = batch.label,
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
                    cacheCoordinator.onRemoteLikedSongsAdded(chunk)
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

            // Phase B2: Conditional Liked Songs swaps for upgraded singles (checks /me/library/contains
            // in batches of 40 so we only swap tracks actually present in Liked Songs).
            val conditionalLikedRemoves = mutableListOf<NormalizedTrack>()
            if (plan.conditionalLikedSwaps.isNotEmpty()) {
                val urisToCheck = buildList {
                    for (spec in plan.conditionalLikedSwaps) {
                        spec.oldTrack?.uri?.takeIf { it.isNotBlank() && !it.startsWith("spotify:local:") }?.let { add(it) }
                        spec.newTrack.uri.takeIf { it.isNotBlank() && !it.startsWith("spotify:local:") }?.let { add(it) }
                    }
                }.distinct()

                if (urisToCheck.isNotEmpty()) {
                    paceIfNeeded()
                    onProgress(
                        StagedCommitProgress(
                            currentStepLabel = "Checking ${plan.conditionalLikedSwaps.size} single(s) in Liked Songs…",
                            completedApiCalls = callsMade,
                            totalApiCalls = totalCalls,
                        ),
                    )
                    val savedByUri = apiClient.checkTracksInLikedSongsBatch(
                        accessToken = accessToken,
                        uris = urisToCheck,
                    )
                    callsMade += ceil(urisToCheck.size.toDouble() / SpotifyApiClient.MAX_BATCH_LIKED_URIS).toInt()

                    val alreadyAddedInPhaseB = plan.likedSongsAdds.map { trackIdentityKey(it) }.toSet()
                    val swapAdds = linkedMapOf<String, NormalizedTrack>()
                    val swapRemoves = linkedMapOf<String, NormalizedTrack>()

                    for (spec in plan.conditionalLikedSwaps) {
                        val oldTrack = spec.oldTrack ?: continue
                        if (savedByUri[oldTrack.uri] == true) {
                            val newKey = trackIdentityKey(spec.newTrack)
                            if (savedByUri[spec.newTrack.uri] != true && newKey !in alreadyAddedInPhaseB) {
                                swapAdds[newKey] = spec.newTrack
                            }
                            swapRemoves[trackIdentityKey(oldTrack)] = oldTrack
                        }
                    }

                    // Always add album versions to Liked Songs BEFORE removing old singles
                    if (swapAdds.isNotEmpty()) {
                        for (chunk in swapAdds.values.toList().chunked(SpotifyApiClient.MAX_BATCH_LIKED_URIS)) {
                            paceIfNeeded()
                            onProgress(
                                StagedCommitProgress(
                                    currentStepLabel = "Saving ${chunk.size} album version(s) to Liked Songs…",
                                    completedApiCalls = callsMade,
                                    totalApiCalls = totalCalls,
                                ),
                            )
                            apiClient.addTracksToLikedSongsBatch(
                                accessToken = accessToken,
                                tracks = chunk,
                            )
                            cacheCoordinator.onRemoteLikedSongsAdded(chunk)
                            callsMade += 1
                            committedTrackOps += chunk.size
                        }
                    }

                    conditionalLikedRemoves.addAll(swapRemoves.values)
                    likedSongsSwappedCount = swapRemoves.size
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
                    val newSnapshotId = apiClient.removeTracksFromPlaylistBatch(
                        accessToken = accessToken,
                        playlistId = batch.playlistId,
                        uris = chunk.map { it.uri },
                    )
                    cacheCoordinator.onRemoteTracksRemoved(
                        playlistId = batch.playlistId,
                        removedTracks = chunk,
                        newSnapshotId = newSnapshotId,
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
                    val newSnapshotId = apiClient.removeTrackFromPlaylist(
                        accessToken = accessToken,
                        playlistId = batch.playlistId,
                        track = localTrack,
                    )
                    cacheCoordinator.onRemoteTracksRemoved(
                        playlistId = batch.playlistId,
                        removedTracks = listOf(localTrack),
                        newSnapshotId = newSnapshotId,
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
            }

            // Phase C2: All Liked Songs REMOVEs (explicit + verified conditional single swaps, 40 per request)
            val allLikedRemoves = (plan.likedSongsRemoves + conditionalLikedRemoves)
                .distinctBy { trackIdentityKey(it) }
            if (allLikedRemoves.isNotEmpty()) {
                for (chunk in allLikedRemoves.chunked(SpotifyApiClient.MAX_BATCH_LIKED_URIS)) {
                    paceIfNeeded()
                    onProgress(
                        StagedCommitProgress(
                            currentStepLabel = "Removing ${chunk.size} old single(s) from Liked Songs…",
                            completedApiCalls = callsMade,
                            totalApiCalls = totalCalls,
                        ),
                    )
                    apiClient.removeTracksFromLikedSongsBatch(
                        accessToken = accessToken,
                        tracks = chunk,
                    )
                    cacheCoordinator.onRemoteLikedSongsRemoved(chunk)
                    callsMade += 1
                    committedTrackOps += chunk.size
                    chunk.forEach { track ->
                        completedKeys.add(
                            CompletedOpKey(
                                op = StagedEditOp.REMOVE_FROM_LIKED_SONGS,
                                targetKey = LIKED_TARGET_KEY,
                                trackKey = trackIdentityKey(track),
                            ),
                        )
                    }
                }
            }

            val allMigrations = actions.flatMap { it.trackMigrations }
                .distinctBy { it.oldTrackId }
            val migratedCount = applyTrackMigrations(allMigrations)
            val allTierUpdates = actions.flatMap { it.tierUpdates }
            applyTierUpdates(allTierUpdates)

            stagedStore.clear()
            return StagedCommitOutcome(
                committedTrackOps = committedTrackOps,
                apiCallsMade = callsMade,
                remainingActionsCount = 0,
                migratedTrackCount = migratedCount,
                likedSongsSwappedCount = likedSongsSwappedCount,
            )
        } catch (err: Exception) {
            val completedActionMigrations = collectFullyCompletedMigrations(actions, completedKeys)
            val migratedCount = if (completedActionMigrations.isNotEmpty()) {
                runCatching { applyTrackMigrations(completedActionMigrations) }.getOrDefault(0)
            } else {
                0
            }
            val completedTierUpdates = collectFullyCompletedTierUpdates(actions, completedKeys)
            if (completedTierUpdates.isNotEmpty()) {
                runCatching { applyTierUpdates(completedTierUpdates) }
            }
            val remaining = pruneCompletedFromActions(actions, completedKeys)
            stagedStore.replaceAll(remaining)
            val status = (err as? com.example.data.api.SpotifyApiException)?.status
            return StagedCommitOutcome(
                committedTrackOps = committedTrackOps,
                apiCallsMade = callsMade,
                remainingActionsCount = remaining.size,
                migratedTrackCount = migratedCount,
                likedSongsSwappedCount = likedSongsSwappedCount,
                errorMessage = err.message ?: "Bulk commit failed.",
                errorStatus = status,
            )
        }
    }

    /**
     * Atomically migrates Elo, RD, play history, comparison logs, and tier metadata from
     * single track IDs to their studio album replacements, clearing temporary `resolvedAlbum*`
     * overrides and removing upgraded singles from [AlbumUpgradeStore].
     */
    suspend fun applyTrackMigrations(
        migrations: List<TrackIdMigrationSpec>,
        nowMs: Long = System.currentTimeMillis(),
    ): Int {
        val dao = rankerDao ?: return 0
        if (migrations.isEmpty()) return 0

        val uniqueMigrations = migrations
            .filter { it.oldTrackId.isNotBlank() && it.newTrack.id.isNotBlank() && it.oldTrackId != it.newTrack.id }
            .distinctBy { it.oldTrackId }
        if (uniqueMigrations.isEmpty()) return 0

        val migratedIds = mutableSetOf<String>()
        for (spec in uniqueMigrations) {
            val oldEntity = dao.getTrackById(spec.oldTrackId)
            val targetExisting = dao.getTrackById(spec.newTrack.id)
            val track = spec.newTrack
            val resolvedAlbumArtist = FavoriteEntityNormalizer.resolveAlbumArtist(track).takeIf { it.isNotBlank() }
            val resolvedArtistsSerialized = FavoriteEntityNormalizer.serializeArtistNames(
                FavoriteEntityNormalizer.extractCreditedArtists(track),
            )
            val cleanIsrc = track.isrc?.trim()?.uppercase(Locale.US)?.takeIf { it.isNotEmpty() }
            val cleanAlbumType = track.albumType.trim().takeIf { it.isNotEmpty() }
            val cleanDurationMs = track.durationMs?.takeIf { it > 0L }

            val mergedEntity = when {
                oldEntity != null && targetExisting == null -> oldEntity.copy(
                    trackId = track.id,
                    uri = track.uri.ifBlank { oldEntity.uri },
                    title = track.name.ifBlank { oldEntity.title },
                    artist = track.artists.ifBlank { oldEntity.artist },
                    albumArtUrl = track.albumImageUrl ?: oldEntity.albumArtUrl,
                    albumName = track.albumName.takeIf { it.isNotBlank() } ?: oldEntity.albumName,
                    albumArtist = resolvedAlbumArtist ?: oldEntity.albumArtist,
                    albumId = track.albumId ?: oldEntity.albumId,
                    albumTotalTracks = track.albumTotalTracks ?: oldEntity.albumTotalTracks,
                    isrc = cleanIsrc ?: oldEntity.isrc,
                    albumType = cleanAlbumType ?: oldEntity.albumType,
                    durationMs = cleanDurationMs ?: oldEntity.durationMs,
                    resolvedAlbumId = null,
                    resolvedAlbumName = null,
                    resolvedAlbumArtist = null,
                    resolvedAlbumTotalTracks = null,
                    resolvedAlbumArtUrl = null,
                    artistNamesSerialized = resolvedArtistsSerialized ?: oldEntity.artistNamesSerialized,
                    updatedAt = nowMs,
                )
                oldEntity != null && targetExisting != null -> {
                    val primary = if (targetExisting.matchCount > oldEntity.matchCount) targetExisting else oldEntity
                    val latestPlayedAt = listOfNotNull(oldEntity.lastPlayedAt, targetExisting.lastPlayedAt).maxOrNull()
                    primary.copy(
                        trackId = track.id,
                        uri = track.uri.ifBlank { targetExisting.uri },
                        title = track.name.ifBlank { targetExisting.title },
                        artist = track.artists.ifBlank { targetExisting.artist },
                        albumArtUrl = track.albumImageUrl ?: targetExisting.albumArtUrl ?: oldEntity.albumArtUrl,
                        albumName = track.albumName.takeIf { it.isNotBlank() } ?: targetExisting.albumName,
                        albumArtist = resolvedAlbumArtist ?: targetExisting.albumArtist,
                        albumId = track.albumId ?: targetExisting.albumId,
                        albumTotalTracks = track.albumTotalTracks ?: targetExisting.albumTotalTracks,
                        isrc = cleanIsrc ?: targetExisting.isrc ?: oldEntity.isrc,
                        albumType = cleanAlbumType ?: targetExisting.albumType,
                        durationMs = cleanDurationMs ?: targetExisting.durationMs ?: oldEntity.durationMs,
                        resolvedAlbumId = null,
                        resolvedAlbumName = null,
                        resolvedAlbumArtist = null,
                        resolvedAlbumTotalTracks = null,
                        resolvedAlbumArtUrl = null,
                        artistNamesSerialized = resolvedArtistsSerialized ?: targetExisting.artistNamesSerialized,
                        matchCount = oldEntity.matchCount + targetExisting.matchCount,
                        playCount = oldEntity.playCount + targetExisting.playCount,
                        lastPlayedAt = latestPlayedAt,
                        ratingDeviation = minOf(oldEntity.ratingDeviation, targetExisting.ratingDeviation),
                        updatedAt = nowMs,
                    )
                }
                else -> null
            }

            if (mergedEntity != null) {
                dao.applyLibrarySync(
                    tracksToUpsert = listOf(mergedEntity),
                    trackIdsToDelete = emptyList(),
                    trackIdMigrations = mapOf(spec.oldTrackId to track.id),
                )
            }
            migratedIds.add(spec.oldTrackId)
        }

        if (migratedIds.isNotEmpty()) {
            albumUpgradeStore?.removeForTrackIds(migratedIds)
        }
        return migratedIds.size
    }

    private fun collectFullyCompletedMigrations(
        actions: List<StagedAuditAction>,
        completedKeys: Set<CompletedOpKey>,
    ): List<TrackIdMigrationSpec> {
        if (completedKeys.isEmpty()) return emptyList()
        return actions.flatMap { action ->
            if (action.trackMigrations.isEmpty()) return@flatMap emptyList()
            val allOpsCompleted = action.operations.all { op ->
                val targetKey = when (op.op) {
                    StagedEditOp.ADD_TO_LIKED_SONGS, StagedEditOp.REMOVE_FROM_LIKED_SONGS -> LIKED_TARGET_KEY
                    else -> op.targetPlaylistId.orEmpty()
                }
                CompletedOpKey(
                    op = op.op,
                    targetKey = targetKey,
                    trackKey = trackIdentityKey(op.track),
                ) in completedKeys
            }
            if (allOpsCompleted) action.trackMigrations else emptyList()
        }.distinctBy { it.oldTrackId }
    }

    /**
     * Applies staged Promote/Demote tier updates to Room `track_elo` rows after their playlist
     * operations succeed, keeping Rankings & Suggestions consistent with committed Spotify edits.
     */
    suspend fun applyTierUpdates(updates: List<TrackTierChangeSpec>): Int {
        val dao = rankerDao ?: return 0
        if (updates.isEmpty()) return 0
        val nowMs = System.currentTimeMillis()
        // Last update for a given trackId wins if the user staged multiple moves for it.
        val deduped = linkedMapOf<String, TrackTierChangeSpec>()
        for (spec in updates) {
            if (spec.trackId.isNotBlank()) {
                deduped[spec.trackId] = spec
            }
        }
        var applied = 0
        for (spec in deduped.values) {
            dao.updateTrackTier(
                trackId = spec.trackId,
                newTier = spec.newTier,
                tier1Position = spec.newTier1Position,
                updatedAt = nowMs,
            )
            applied += 1
        }
        return applied
    }

    private fun collectFullyCompletedTierUpdates(
        actions: List<StagedAuditAction>,
        completedKeys: Set<CompletedOpKey>,
    ): List<TrackTierChangeSpec> {
        if (completedKeys.isEmpty()) return emptyList()
        return actions.flatMap { action ->
            if (action.tierUpdates.isEmpty()) return@flatMap emptyList()
            val allOpsCompleted = action.operations.all { op ->
                val targetKey = when (op.op) {
                    StagedEditOp.ADD_TO_LIKED_SONGS, StagedEditOp.REMOVE_FROM_LIKED_SONGS -> LIKED_TARGET_KEY
                    else -> op.targetPlaylistId.orEmpty()
                }
                CompletedOpKey(
                    op = op.op,
                    targetKey = targetKey,
                    trackKey = trackIdentityKey(op.track),
                ) in completedKeys
            }
            if (allOpsCompleted) action.tierUpdates else emptyList()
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
                        StagedEditOp.ADD_TO_LIKED_SONGS, StagedEditOp.REMOVE_FROM_LIKED_SONGS -> LIKED_TARGET_KEY
                        StagedEditOp.ADD_TO_PLAYLIST, StagedEditOp.REMOVE_FROM_PLAYLIST ->
                            op.targetPlaylistId?.takeIf { it.isNotBlank() } ?: continue
                    }
                    orderedLabels[targetKey] = op.targetLabel.ifBlank {
                        if (targetKey == LIKED_TARGET_KEY) "Liked Songs" else targetKey
                    }

                    // Spotify Web API cannot add/remove local tracks in Liked Songs or add them to playlists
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

                        StagedEditOp.REMOVE_FROM_PLAYLIST, StagedEditOp.REMOVE_FROM_LIKED_SONGS -> {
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
            val likedRemoves = mutableListOf<NormalizedTrack>()

            for (entry in netByTargetAndTrack.values) {
                when {
                    entry.targetKey == LIKED_TARGET_KEY && entry.state == NetState.ADD ->
                        likedAdds.add(entry.track)
                    entry.targetKey == LIKED_TARGET_KEY && entry.state == NetState.REMOVE ->
                        likedRemoves.add(entry.track)
                    entry.state == NetState.ADD && entry.targetPlaylistId != null ->
                        addsByPlaylist.getOrPut(entry.targetPlaylistId) { mutableListOf() }.add(entry.track)
                    entry.state == NetState.REMOVE && entry.targetPlaylistId != null ->
                        removesByPlaylist.getOrPut(entry.targetPlaylistId) { mutableListOf() }.add(entry.track)
                }
            }

            val conditionalLikedSwaps = actions
                .flatMap { it.trackMigrations }
                .filter { spec ->
                    val oldTrack = spec.oldTrack
                    spec.swapInLikedSongsIfPresent &&
                        oldTrack != null &&
                        oldTrack.uri.isNotBlank() &&
                        !oldTrack.isLocal &&
                        !oldTrack.uri.startsWith("spotify:local:") &&
                        spec.newTrack.uri.isNotBlank() &&
                        !spec.newTrack.isLocal &&
                        !spec.newTrack.uri.startsWith("spotify:local:") &&
                        spec.oldTrackId != spec.newTrack.id
                }
                .distinctBy { it.oldTrackId }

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
                if (likedAdds.isNotEmpty() || likedRemoves.isNotEmpty()) add(LIKED_TARGET_KEY)
                removesByPlaylist.keys.forEach { add(it) }
            }
            val targetSummaries = summaryKeys.map { key ->
                StagedTargetSummary(
                    targetKey = key,
                    label = orderedLabels[key] ?: if (key == LIKED_TARGET_KEY) "Liked Songs" else key,
                    addCount = if (key == LIKED_TARGET_KEY) likedAdds.size else addsByPlaylist[key]?.size ?: 0,
                    removeCount = if (key == LIKED_TARGET_KEY) likedRemoves.size else removesByPlaylist[key]?.size ?: 0,
                )
            }

            val addPlaylistCalls = playlistAdds.sumOf {
                ceil(it.tracks.size.toDouble() / SpotifyApiClient.MAX_BATCH_TRACK_URIS).toInt()
            }
            val likedAddCalls = if (likedAdds.isEmpty()) {
                0
            } else {
                ceil(likedAdds.size.toDouble() / SpotifyApiClient.MAX_BATCH_LIKED_URIS).toInt()
            }
            val likedRemoveCalls = if (likedRemoves.isEmpty()) {
                0
            } else {
                ceil(likedRemoves.size.toDouble() / SpotifyApiClient.MAX_BATCH_LIKED_URIS).toInt()
            }
            val conditionalLikedCalls = if (conditionalLikedSwaps.isEmpty()) {
                0
            } else {
                val urisCount = conditionalLikedSwaps.flatMap { listOfNotNull(it.oldTrack?.uri, it.newTrack.uri) }
                    .distinct()
                    .size
                val checkCalls = ceil(urisCount.toDouble() / SpotifyApiClient.MAX_BATCH_LIKED_URIS).toInt()
                val swapWriteCalls = ceil(conditionalLikedSwaps.size.toDouble() / SpotifyApiClient.MAX_BATCH_LIKED_URIS).toInt() * 2
                checkCalls + swapWriteCalls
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
                likedRemoves.size +
                playlistRemoves.sumOf { it.tracks.size }

            return StagedCommitPlan(
                rawActionCount = actions.size,
                playlistAdds = playlistAdds,
                likedSongsAdds = likedAdds,
                likedSongsRemoves = likedRemoves,
                playlistRemoves = playlistRemoves,
                conditionalLikedSwaps = conditionalLikedSwaps,
                targetSummaries = targetSummaries,
                totalNetOps = totalNetOps,
                estimatedApiCalls = addPlaylistCalls + likedAddCalls + likedRemoveCalls + conditionalLikedCalls + removePlaylistCalls,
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
                        StagedEditOp.ADD_TO_LIKED_SONGS, StagedEditOp.REMOVE_FROM_LIKED_SONGS -> LIKED_TARGET_KEY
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
