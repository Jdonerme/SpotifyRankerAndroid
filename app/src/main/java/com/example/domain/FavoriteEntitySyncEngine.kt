package com.example.domain

import com.example.data.api.NormalizedTrack
import com.example.data.api.SpotifyApiClient
import com.example.data.api.SpotifyApiException
import com.example.data.api.SpotifyRateLimitException
import com.example.data.db.FavoriteEntityElo
import com.example.data.db.FavoriteEntityType
import com.example.data.db.RankerDao
import com.example.data.db.TrackEloEntity
import com.example.data.mock.OfflineMockDataProvider
import com.example.data.store.FavoriteEntitiesConfig
import com.example.data.store.PlaylistCacheStore
import com.example.data.store.PlaylistSnapshotCache
import com.example.data.store.StagedAuditAction
import com.example.data.store.StagedAuditCommitStore
import com.example.data.store.StagedEditOp
import com.example.data.store.StagedTrackOp
import java.util.UUID
import kotlinx.coroutines.delay

enum class FavoriteSuggestionAction {
    ADD_TO_PLAYLIST,
    REMOVE_FROM_PLAYLIST,
}

data class RepresentativeTrackPick(
    val track: TrackEloEntity,
    val rankAmongEntitySongs: Int, // 1 = highest ranked, 2 = 2nd highest fallback, etc.
    val skippedDuplicateTitles: List<String>,
)

data class FavoriteEntitySuggestion(
    val entity: FavoriteEntityElo,
    val action: FavoriteSuggestionAction,
    val reason: String,
    val eloGap: Double,
    val representativePick: RepresentativeTrackPick? = null, // for ADD_TO_PLAYLIST
    val warningNote: String? = null,
)

data class FavoriteReorderPlan(
    val entityType: FavoriteEntityType,
    val playlistId: String,
    val initialSnapshotId: String?,
    val totalItems: Int,
    val lisKeptCount: Int,
    val moves: List<LisReorderMove>,
    val targetOrder: List<IndexedPlaylistItem>,
    val usedMockData: Boolean,
    val entityEloByTrackKey: Map<String, Double> = emptyMap(),
    val entityLabelByTrackKey: Map<String, String> = emptyMap(),
)

data class GroupedTargetOrderResult(
    val targetOrder: List<IndexedPlaylistItem>,
    val entityEloByTrackKey: Map<String, Double>,
    val entityLabelByTrackKey: Map<String, String>,
)

data class FavoriteReorderExecutionResult(
    val appliedMoves: Int,
    val totalPlannedMoves: Int,
    val finalSnapshotId: String?,
    val pausedEarlyReason: String? = null,
    val usedMockData: Boolean = false,
)

/**
 * Handles:
 * 1. Hysteresis-guarded Add / Remove suggestions for Favorite Albums & Favorite Artists.
 * 2. Cross-playlist duplicate-avoiding representative track selection (checks BOTH Favorite Albums
 *    and Favorite Artists playlists + any staged cache additions; excludes local files).
 * 3. History-preserving playlist edits (Add/Remove live or staged in Developer Cache Mode, never
 *    swapping an already-pinned representative track).
 * 4. Minimal-move in-place LIS playlist reordering (preserves `added_at` timestamps on every track).
 */
class FavoriteEntitySyncEngine(
    private val apiClient: SpotifyApiClient,
    private val cacheStore: PlaylistCacheStore,
    private val snapshotCache: PlaylistSnapshotCache,
    private val mockDataProvider: OfflineMockDataProvider,
    private val stagedStore: StagedAuditCommitStore,
    private val rankerDao: RankerDao,
) {

    suspend fun applyAddEntityToPlaylist(
        entity: FavoriteEntityElo,
        pick: RepresentativeTrackPick,
        accessToken: String?,
        config: FavoriteEntitiesConfig,
        cacheModeEnabled: Boolean,
        mockDevModeEnabled: Boolean,
    ): String {
        val clean = config.sanitized()
        val isAlbum = entity.type == FavoriteEntityType.ALBUM
        val playlistId = if (isAlbum) clean.favoriteAlbumsPlaylistId else clean.favoriteArtistsPlaylistId
        val playlistLabel = if (isAlbum) "Favorite Albums" else "Favorite Artists"

        if (!mockDevModeEnabled && playlistId.isBlank()) {
            throw IllegalStateException("Configure your $playlistLabel playlist ID in Settings first.")
        }

        val normalizedTrack = trackEntityToNormalized(pick.track)
        if (normalizedTrack.isLocal || normalizedTrack.uri.startsWith("spotify:local:")) {
            throw IllegalStateException("Cannot add a local file via Spotify API.")
        }

        val modeSuffix: String
        if (mockDevModeEnabled) {
            mockDataProvider.addTrackToFavoritePlaylist(isAlbum, normalizedTrack)
            modeSuffix = " (mock)"
        } else if (cacheModeEnabled) {
            val cacheKey = cacheStore.playlistKey(playlistId)
            cacheStore.appendTrack(cacheKey, normalizedTrack)
            stagedStore.enqueue(
                StagedAuditAction(
                    id = "fav_add_${UUID.randomUUID()}",
                    summary = "Add ${entity.displayName} (via \"${pick.track.title}\") → $playlistLabel",
                    operations = listOf(
                        StagedTrackOp(
                            op = StagedEditOp.ADD_TO_PLAYLIST,
                            targetPlaylistId = playlistId,
                            targetLabel = playlistLabel,
                            track = normalizedTrack,
                        ),
                    ),
                ),
            )
            modeSuffix = " (staged in Cache Mode — commit in Audit)"
        } else {
            val token = accessToken?.takeIf { it.isNotBlank() }
                ?: throw SpotifyApiException("Connect Spotify in Settings before editing $playlistLabel.")
            val newSnap = apiClient.addTrackToPlaylist(token, playlistId, normalizedTrack)
            com.example.data.store.PlaylistCacheCoordinator(cacheStore, snapshotCache)
                .onRemoteTracksAdded(playlistId, listOf(normalizedTrack), newSnap, playlistLabel)
            modeSuffix = ""
        }

        // Pin the chosen representative track in Room forever (preserve added_at history)
        val existingCount = rankerDao.getFavoriteEntitiesOnce(entity.entityType).count { it.inPlaylist }
        rankerDao.upsertFavoriteEntity(
            entity.copy(
                inPlaylist = true,
                playlistPosition = existingCount,
                representativeTrackId = pick.track.trackId,
                representativeTrackUri = pick.track.uri,
                representativeTrackTitle = pick.track.title,
                updatedAt = System.currentTimeMillis(),
            ),
        )

        val fallbackNote = if (pick.rankAmongEntitySongs > 1) {
            " (#${pick.rankAmongEntitySongs} song — avoided duplicate)"
        } else {
            ""
        }
        return "Added ${entity.displayName} via \"${pick.track.title}\"$fallbackNote to $playlistLabel$modeSuffix."
    }

    suspend fun applyRemoveEntityFromPlaylist(
        entity: FavoriteEntityElo,
        accessToken: String?,
        config: FavoriteEntitiesConfig,
        cacheModeEnabled: Boolean,
        mockDevModeEnabled: Boolean,
    ): String {
        val clean = config.sanitized()
        val isAlbum = entity.type == FavoriteEntityType.ALBUM
        val playlistId = if (isAlbum) clean.favoriteAlbumsPlaylistId else clean.favoriteArtistsPlaylistId
        val playlistLabel = if (isAlbum) "Favorite Albums" else "Favorite Artists"

        val repUri = entity.representativeTrackUri?.takeIf { it.isNotBlank() }
        val repId = entity.representativeTrackId?.takeIf { it.isNotBlank() }
            ?: repUri?.substringAfterLast(':')
            ?: ""
        val repTitle = entity.representativeTrackTitle ?: entity.displayName

        if (!mockDevModeEnabled && playlistId.isBlank()) {
            throw IllegalStateException("Configure your $playlistLabel playlist ID in Settings first.")
        }

        val repTrack = NormalizedTrack(
            id = repId.ifBlank { entity.entityKey },
            name = repTitle,
            artists = if (isAlbum) entity.subtitle else entity.displayName,
            albumName = if (isAlbum) entity.displayName else "",
            albumImageUrl = entity.artworkUrl,
            uri = repUri ?: "spotify:track:$repId",
        )

        val modeSuffix: String
        if (mockDevModeEnabled) {
            if (!repUri.isNullOrBlank()) {
                mockDataProvider.removeTrackFromFavoritePlaylist(isAlbum, repUri)
            }
            modeSuffix = " (mock)"
        } else if (cacheModeEnabled) {
            if (!repUri.isNullOrBlank()) {
                val cacheKey = cacheStore.playlistKey(playlistId)
                cacheStore.removeTrack(cacheKey, repTrack)
                stagedStore.enqueue(
                    StagedAuditAction(
                        id = "fav_rem_${UUID.randomUUID()}",
                        summary = "Remove ${entity.displayName} (\"$repTitle\") from $playlistLabel",
                        operations = listOf(
                            StagedTrackOp(
                                op = StagedEditOp.REMOVE_FROM_PLAYLIST,
                                targetPlaylistId = playlistId,
                                targetLabel = playlistLabel,
                                track = repTrack,
                            ),
                        ),
                    ),
                )
            }
            modeSuffix = " (staged in Cache Mode — commit in Audit)"
        } else {
            val token = accessToken?.takeIf { it.isNotBlank() }
                ?: throw SpotifyApiException("Connect Spotify in Settings before editing $playlistLabel.")
            if (!repUri.isNullOrBlank()) {
                val newSnap = apiClient.removeTrackFromPlaylist(token, playlistId, repTrack)
                com.example.data.store.PlaylistCacheCoordinator(cacheStore, snapshotCache)
                    .onRemoteTracksRemoved(playlistId, listOf(repTrack), newSnap)
            }
            modeSuffix = ""
        }

        rankerDao.upsertFavoriteEntity(
            entity.copy(
                inPlaylist = false,
                playlistPosition = null,
                representativeTrackId = null,
                representativeTrackUri = null,
                representativeTrackTitle = null,
                updatedAt = System.currentTimeMillis(),
            ),
        )
        return "Removed ${entity.displayName} from $playlistLabel$modeSuffix."
    }

    suspend fun buildReorderPlan(
        entityType: FavoriteEntityType,
        accessToken: String?,
        config: FavoriteEntitiesConfig,
        mockDevModeEnabled: Boolean,
    ): FavoriteReorderPlan {
        val clean = config.sanitized()
        val isAlbum = entityType == FavoriteEntityType.ALBUM
        val playlistId = if (isAlbum) clean.favoriteAlbumsPlaylistId else clean.favoriteArtistsPlaylistId
        val label = if (isAlbum) "Favorite Albums" else "Favorite Artists"

        if (!mockDevModeEnabled && playlistId.isBlank()) {
            throw IllegalStateException("Configure your $label playlist ID in Settings before sorting.")
        }

        val currentTracks: List<NormalizedTrack>
        val initialSnapshotId: String?

        if (mockDevModeEnabled) {
            currentTracks = mockDataProvider.getFavoritePlaylistTracks(isAlbum)
            initialSnapshotId = mockDataProvider.getMockFavoriteSnapshotId(isAlbum)
        } else {
            val token = accessToken?.takeIf { it.isNotBlank() }
                ?: throw SpotifyApiException("Connect Spotify in Settings before sorting $label.")
            val meta = apiClient.fetchPlaylistMeta(token, playlistId)
            initialSnapshotId = meta.snapshotId
            val cacheCoordinator = com.example.data.store.PlaylistCacheCoordinator(cacheStore, snapshotCache)
            val cached = snapshotCache.getIfSnapshotMatches(playlistId, meta.snapshotId)
            currentTracks = if (cached != null) {
                cacheCoordinator.recordSnapshotHit(
                    playlistId = playlistId,
                    snapshotHit = cached,
                    resolvedName = meta.name ?: cached.playlistName,
                    forcePopulateCacheStore = false,
                )
                cached.tracks
            } else {
                val fetched = apiClient.fetchAllPlaylistTracks(token, playlistId)
                cacheCoordinator.recordRemotePlaylistFetched(
                    playlistId = playlistId,
                    snapshotId = meta.snapshotId,
                    playlistName = meta.name,
                    tracks = fetched.tracks,
                    pagesFetched = fetched.pagesFetched,
                    forcePopulateCacheStore = false,
                )
                fetched.tracks
            }
        }

        val entities = rankerDao.getFavoriteEntitiesOnce(entityType.dbValue)

        val currentItems = currentTracks.mapIndexed { idx, track ->
            IndexedPlaylistItem(
                originalIndex = idx,
                trackId = track.id,
                uri = track.uri,
                title = if (isAlbum) {
                    track.albumName.ifBlank { track.name }
                } else {
                    FavoriteEntityNormalizer.extractCreditedArtists(track).firstOrNull() ?: track.artists
                },
                artist = if (isAlbum) {
                    "${FavoriteEntityNormalizer.resolveAlbumArtist(track)} · via ${track.name}"
                } else {
                    "via ${track.name}"
                },
                isLocal = track.isLocal,
            )
        }

        val grouped = computeGroupedTargetOrder(
            currentTracks = currentTracks,
            currentItems = currentItems,
            entityType = entityType,
            entities = entities,
        )

        val (lisKept, moves) = Tier1ReorderEngine.planMinimalMoves(currentItems, grouped.targetOrder)

        return FavoriteReorderPlan(
            entityType = entityType,
            playlistId = playlistId,
            initialSnapshotId = initialSnapshotId,
            totalItems = currentItems.size,
            lisKeptCount = lisKept,
            moves = moves,
            targetOrder = grouped.targetOrder,
            usedMockData = mockDevModeEnabled,
            entityEloByTrackKey = grouped.entityEloByTrackKey,
            entityLabelByTrackKey = grouped.entityLabelByTrackKey,
        )
    }

    suspend fun executeReorderPlan(
        plan: FavoriteReorderPlan,
        accessToken: String?,
        onProgress: (Tier1ReorderProgress) -> Unit = {},
    ): FavoriteReorderExecutionResult {
        val isAlbum = plan.entityType == FavoriteEntityType.ALBUM
        if (plan.moves.isEmpty()) {
            persistPlaylistPositions(plan.entityType, plan.targetOrder)
            return FavoriteReorderExecutionResult(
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
                    currentSnapshotId = mockDataProvider.reorderFavoritePlaylistItem(
                        isAlbum = isAlbum,
                        rangeStart = move.rangeStart,
                        insertBefore = move.insertBefore,
                        rangeLength = move.rangeLength,
                    )
                } else {
                    val token = accessToken?.takeIf { it.isNotBlank() }
                        ?: throw SpotifyApiException("Connect Spotify in Settings before sorting.")
                    val nextSnap = apiClient.reorderPlaylistItems(
                        accessToken = token,
                        playlistId = plan.playlistId,
                        rangeStart = move.rangeStart,
                        insertBefore = move.insertBefore,
                        rangeLength = move.rangeLength,
                        snapshotId = currentSnapshotId,
                    )
                    if (!nextSnap.isNullOrBlank()) currentSnapshotId = nextSnap
                    if (idx < plan.moves.lastIndex) delay(SpotifyApiClient.PAGE_PACE_DELAY_MS)
                }
                applied += 1
            } catch (err: SpotifyRateLimitException) {
                pausedReason = err.message ?: "Paused safely on Spotify rate limit (429)."
                break
            } catch (err: SpotifyApiException) {
                pausedReason = if (err.status == 409) {
                    "Paused safely (409 Conflict): Playlist changed externally. Refresh and re-run."
                } else {
                    err.message ?: "Paused safely on Spotify API error (${err.status})."
                }
                break
            } catch (err: Exception) {
                pausedReason = err.message ?: "Paused safely due to network error."
                break
            }
        }

        val finalOrder = if (applied == plan.moves.size) {
            plan.targetOrder
        } else {
            val initialItems = plan.targetOrder.sortedBy { it.originalIndex }
            Tier1ReorderEngine.simulateMoves(initialItems, plan.moves.take(applied))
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
        persistPlaylistPositions(plan.entityType, finalOrder)

        onProgress(
            Tier1ReorderProgress(
                completedMoves = applied,
                totalMoves = plan.moves.size,
                currentTrackTitle = "",
                latestSnapshotId = currentSnapshotId,
            ),
        )

        return FavoriteReorderExecutionResult(
            appliedMoves = applied,
            totalPlannedMoves = plan.moves.size,
            finalSnapshotId = currentSnapshotId,
            pausedEarlyReason = pausedReason,
            usedMockData = plan.usedMockData,
        )
    }

    private suspend fun persistPlaylistPositions(
        entityType: FavoriteEntityType,
        orderedItems: List<IndexedPlaylistItem>,
    ) {
        val entities = rankerDao.getFavoriteEntitiesOnce(entityType.dbValue)
        val byRepId = entities
            .filter { !it.representativeTrackId.isNullOrBlank() }
            .associateBy { it.representativeTrackId!! }
        val now = System.currentTimeMillis()
        orderedItems.forEachIndexed { idx, item ->
            val entity = byRepId[item.trackId] ?: return@forEachIndexed
            rankerDao.updateFavoriteEntityPlaylistPosition(entity.entityKey, idx, now)
        }
    }

    companion object {
        /**
         * Builds the target playlist order for Favorite Albums or Favorite Artists:
         * 1. Sorts groups by descending Album Elo or Artist Elo (unranked tracks trail at the bottom).
         * 2. Strictly groups multiple tracks belonging to the SAME album or artist contiguously
         *    together (even when two albums/artists have tied Elo or are unranked) using the
         *    group's first-seen playlist position as the stable tiebreaker.
         * 3. Preserves original relative track order inside each group to minimize LIS moves.
         */
        fun computeGroupedTargetOrder(
            currentTracks: List<NormalizedTrack>,
            currentItems: List<IndexedPlaylistItem>,
            entityType: FavoriteEntityType,
            entities: List<FavoriteEntityElo>,
        ): GroupedTargetOrderResult {
            val isAlbum = entityType == FavoriteEntityType.ALBUM
            val entityByRepTrackId = entities
                .filter { !it.representativeTrackId.isNullOrBlank() }
                .associateBy { it.representativeTrackId!! }
            val entityByKey = entities.associateBy { it.entityKey }

            val groupKeyByOrigIndex = HashMap<Int, String>(currentItems.size)
            val groupEloByOrigIndex = HashMap<Int, Double>(currentItems.size)
            val groupFirstIndex = LinkedHashMap<String, Int>(currentItems.size)
            val eloByTrackKey = HashMap<String, Double>(currentItems.size)
            val labelByTrackKey = HashMap<String, String>(currentItems.size)

            for (item in currentItems) {
                val track = currentTracks[item.originalIndex]
                val canonicalKey = if (isAlbum) {
                    FavoriteEntityNormalizer.canonicalAlbumKeyForTrack(track)
                } else {
                    FavoriteEntityNormalizer.extractCreditedArtists(track).firstOrNull()
                        ?.let { FavoriteEntityNormalizer.canonicalArtistKey(it) }
                }
                val matched = entityByRepTrackId[track.id] ?: canonicalKey?.let { entityByKey[it] }
                val groupKey = matched?.entityKey
                    ?: canonicalKey
                    ?: if (isAlbum) {
                        "unmatched_album:${track.albumName.trim().lowercase()}:${track.id}"
                    } else {
                        "unmatched_artist:${track.artists.trim().lowercase()}:${track.id}"
                    }
                val groupElo = matched?.elo ?: Double.NEGATIVE_INFINITY
                val groupLabel = matched?.displayName ?: item.title

                groupKeyByOrigIndex[item.originalIndex] = groupKey
                groupEloByOrigIndex[item.originalIndex] = groupElo
                if (!groupFirstIndex.containsKey(groupKey)) {
                    groupFirstIndex[groupKey] = item.originalIndex
                }
                val trackKey = "${item.originalIndex}_${item.trackId}"
                if (matched != null) {
                    eloByTrackKey[trackKey] = matched.elo
                }
                labelByTrackKey[trackKey] = groupLabel
            }

            val targetOrder = currentItems.sortedWith(
                compareByDescending<IndexedPlaylistItem> { item ->
                    groupEloByOrigIndex[item.originalIndex] ?: Double.NEGATIVE_INFINITY
                }
                    .thenBy { item ->
                        val gKey = groupKeyByOrigIndex[item.originalIndex]
                        groupFirstIndex[gKey] ?: item.originalIndex
                    }
                    .thenBy { item -> groupKeyByOrigIndex[item.originalIndex].orEmpty() }
                    .thenBy { it.originalIndex },
            )

            return GroupedTargetOrderResult(
                targetOrder = targetOrder,
                entityEloByTrackKey = eloByTrackKey,
                entityLabelByTrackKey = labelByTrackKey,
            )
        }

        fun trackEntityToNormalized(track: TrackEloEntity): NormalizedTrack = NormalizedTrack(
            id = track.trackId,
            isLocal = track.uri.startsWith("spotify:local:"),
            name = track.title,
            artists = track.artist,
            artistNames = FavoriteEntityNormalizer.extractCreditedArtists(track),
            albumName = track.albumName.orEmpty(),
            albumArtist = track.albumArtist.orEmpty(),
            albumImageUrl = track.albumArtUrl,
            uri = track.uri,
        )

        /**
         * Selects the highest-ranked non-local song for an album or artist that is NOT already
         * present in EITHER Favorite Albums or Favorite Artists (cross-playlist duplicate avoidance).
         */
        fun pickRepresentativeTrack(
            entity: FavoriteEntityElo,
            libraryTracks: List<TrackEloEntity>,
            occupiedTrackIdsAcrossBothPlaylists: Set<String>,
        ): RepresentativeTrackPick? {
            val matchingTracks = libraryTracks
                .filter { track ->
                    if (track.uri.startsWith("spotify:local:")) return@filter false
                    when (entity.type) {
                        FavoriteEntityType.ALBUM ->
                            FavoriteEntityNormalizer.canonicalAlbumKeyForTrack(track) == entity.entityKey
                        FavoriteEntityType.ARTIST ->
                            FavoriteEntityNormalizer.extractCreditedArtists(track).any {
                                FavoriteEntityNormalizer.canonicalArtistKey(it) == entity.entityKey
                            }
                    }
                }
                .sortedByDescending { it.elo }

            if (matchingTracks.isEmpty()) return null

            val skipped = mutableListOf<String>()
            matchingTracks.forEachIndexed { index, candidate ->
                if (candidate.trackId !in occupiedTrackIdsAcrossBothPlaylists) {
                    return RepresentativeTrackPick(
                        track = candidate,
                        rankAmongEntitySongs = index + 1,
                        skippedDuplicateTitles = skipped.toList(),
                    )
                }
                skipped.add(candidate.title)
            }
            return null
        }

        /**
         * Computes hysteresis-guarded Add / Remove suggestions for Albums or Artists.
         * - Suggests ADD when a library candidate (matchCount >= minMatches) rises above the
         *   lowest in-playlist entity's Elo by at least `hysteresisElo` (or if the playlist is empty,
         *   the top candidates).
         * - Suggests REMOVE when an in-playlist entity (matchCount >= minMatches) drops below the
         *   highest non-playlist candidate's Elo by at least `hysteresisElo`.
         */
        fun evaluateSuggestions(
            entityType: FavoriteEntityType,
            entitiesOfType: List<FavoriteEntityElo>,
            allFavoriteEntitiesAcrossBothTypes: List<FavoriteEntityElo>,
            libraryTracks: List<TrackEloEntity>,
            config: FavoriteEntitiesConfig,
            stagedAddTrackIds: Set<String> = emptySet(),
        ): List<FavoriteEntitySuggestion> {
            val clean = config.sanitized()
            val inPlaylist = entitiesOfType.filter { it.inPlaylist }.sortedByDescending { it.elo }
            val candidates = entitiesOfType.filter { !it.inPlaylist }.sortedByDescending { it.elo }

            val occupiedAcrossBoth = buildSet {
                for (item in allFavoriteEntitiesAcrossBothTypes) {
                    if (item.inPlaylist) {
                        item.representativeTrackId?.takeIf { it.isNotBlank() }?.let { add(it) }
                    }
                }
                addAll(stagedAddTrackIds)
            }

            val suggestions = mutableListOf<FavoriteEntitySuggestion>()
            val playlistFloorElo = inPlaylist.minOfOrNull { it.elo }
            val topCandidateElo = candidates.maxOfOrNull { it.elo }

            // 1. Add Suggestions
            for (cand in candidates) {
                val meetsThreshold = if (playlistFloorElo == null) {
                    cand.matchCount >= clean.minMatchesForSuggestion
                } else {
                    cand.matchCount >= clean.minMatchesForSuggestion &&
                        cand.elo >= playlistFloorElo + clean.suggestionHysteresisElo
                }
                if (!meetsThreshold) continue

                val gap = playlistFloorElo?.let { cand.elo - it } ?: 0.0
                val pick = pickRepresentativeTrack(cand, libraryTracks, occupiedAcrossBoth)
                val warning = if (pick == null) {
                    "Every ranked song for this ${entityType.singularLabel.lowercase()} is already used in your favorites playlists or is a local file."
                } else null

                val reason = if (playlistFloorElo != null) {
                    "Elo ${cand.elo.toInt()} is +${gap.toInt()} above your playlist floor (${playlistFloorElo.toInt()})"
                } else {
                    "Qualified candidate (${cand.rankedSongCount} songs · Elo ${cand.elo.toInt()})"
                }
                suggestions.add(
                    FavoriteEntitySuggestion(
                        entity = cand,
                        action = FavoriteSuggestionAction.ADD_TO_PLAYLIST,
                        reason = reason,
                        eloGap = gap,
                        representativePick = pick,
                        warningNote = warning,
                    ),
                )
            }

            // 2. Remove Suggestions
            if (topCandidateElo != null) {
                for (incumbent in inPlaylist.asReversed()) {
                    if (incumbent.matchCount < clean.minMatchesForSuggestion) continue
                    val deficit = topCandidateElo - incumbent.elo
                    if (deficit >= clean.suggestionHysteresisElo) {
                        suggestions.add(
                            FavoriteEntitySuggestion(
                                entity = incumbent,
                                action = FavoriteSuggestionAction.REMOVE_FROM_PLAYLIST,
                                reason = "Elo ${incumbent.elo.toInt()} fell ${deficit.toInt()} below top library candidate (${topCandidateElo.toInt()})",
                                eloGap = -deficit,
                                representativePick = null,
                            ),
                        )
                    }
                }
            }

            return suggestions
        }
    }
}
