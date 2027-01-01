package com.example.domain

import com.example.data.api.NormalizedTrack
import com.example.data.api.SpotifyApiClient
import com.example.data.db.RankerDao
import com.example.data.mock.OfflineMockDataProvider
import com.example.data.store.AppSettings
import com.example.data.store.PlaylistCacheCoordinator
import com.example.data.store.PlaylistCacheStore
import com.example.data.store.PlaylistSnapshotCache
import com.example.data.store.SingleToAlbumCandidate
import com.example.data.store.StagedAuditAction
import com.example.data.store.StagedEditOp
import com.example.data.store.StagedTrackOp
import com.example.data.store.TrackIdMigrationSpec
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay

data class AlbumSwapPlanResult(
    val action: StagedAuditAction,
    val touchedPlaylistIds: Set<String>,
    val touchedPlaylistLabels: List<String>,
)

/**
 * Resolves EVERY configured app playlist containing a single being upgraded to its studio album
 * version — across all Tiers, Cumulatives (1-2, 1-3), Modifiers, Discovery Gap, Effective Rotation,
 * Favorite Albums, and Favorite Artists — with full `linked_from` identity matching and live
 * snapshot verification when online so stale or invalidated local caches never skip a playlist.
 *
 * In Live Mode (`!cacheModeEnabled`), local caches are NOT mutated at staging time; they are only
 * updated after Spotify responds 2xx during [StagedAuditCommitEngine.commitAllStaged].
 */
class AlbumSwapPlanner(
    private val apiClient: SpotifyApiClient,
    private val cacheStore: PlaylistCacheStore,
    private val snapshotCache: PlaylistSnapshotCache,
    private val mockDataProvider: OfflineMockDataProvider,
    private val rankerDao: RankerDao,
) {
    private val cacheCoordinator = PlaylistCacheCoordinator(cacheStore, snapshotCache)

    suspend fun buildSwapAction(
        candidates: List<SingleToAlbumCandidate>,
        label: String,
        settings: AppSettings,
        accessToken: String?,
        protectedPlaylistIds: Set<String> = emptySet(),
        nowMs: Long = System.currentTimeMillis(),
        preferLocalCache: Boolean = false,
    ): AlbumSwapPlanResult? {
        if (candidates.isEmpty()) return null

        val configuredPlaylists = collectConfiguredAppPlaylists(settings)
        val configuredIdSet = configuredPlaylists.map { it.first }.toSet()

        // Also resolve each candidate's primary tier playlist in case candidate.tierPlaylistId is
        // null/stale from an older scan or the track moved tiers.
        val resolvedPrimaryByCandidateId = HashMap<String, Pair<String, String>>(candidates.size)
        val allPlaylistsOrdered = LinkedHashMap<String, String>().apply {
            configuredPlaylists.forEach { (pid, pLabel) -> put(pid, pLabel) }
        }
        for (candidate in candidates) {
            val resolved = resolvePrimaryTierPlaylist(candidate, settings, configuredIdSet)
            if (resolved != null) {
                resolvedPrimaryByCandidateId[candidate.id] = resolved
                if (resolved.first !in allPlaylistsOrdered) {
                    allPlaylistsOrdered[resolved.first] = resolved.second
                }
            }
        }

        val playlistsToInspect = allPlaylistsOrdered.entries.map { it.key to it.value }
        val tracksByPlaylist = loadPlaylistTracks(
            playlists = playlistsToInspect,
            settings = settings,
            accessToken = accessToken,
            protectedPlaylistIds = protectedPlaylistIds,
            nowMs = nowMs,
            preferLocalCache = preferLocalCache,
        )

        val ops = mutableListOf<StagedTrackOp>()
        val migrations = mutableListOf<TrackIdMigrationSpec>()
        val addedKeys = mutableSetOf<Pair<String, String>>()
        val removedKeys = mutableSetOf<Pair<String, String>>()
        val touchedPlaylistIds = linkedSetOf<String>()
        val touchedPlaylistLabels = linkedSetOf<String>()
        val mutateLocalCacheOnStage = settings.cacheModeEnabled && !settings.mockDevModeEnabled

        suspend fun stagePlaylistSwap(
            playlistId: String,
            playlistLabel: String,
            tracksToRemove: List<NormalizedTrack>,
            albumTrack: NormalizedTrack,
            albumAlreadyPresent: Boolean,
        ) {
            val cacheKey = cacheStore.playlistKey(playlistId)
            val hasCacheEntry = mutateLocalCacheOnStage && cacheStore.get(cacheKey) != null

            val addKey = playlistId to albumTrack.id
            if (!albumAlreadyPresent && addedKeys.add(addKey)) {
                if (hasCacheEntry) {
                    cacheStore.appendTrack(cacheKey, albumTrack)
                }
                ops.add(
                    StagedTrackOp(
                        op = StagedEditOp.ADD_TO_PLAYLIST,
                        targetPlaylistId = playlistId,
                        targetLabel = playlistLabel,
                        track = albumTrack,
                    ),
                )
            }

            for (singleToRemove in tracksToRemove) {
                val removeKey = playlistId to StagedAuditCommitEngine.trackIdentityKey(singleToRemove)
                if (removedKeys.add(removeKey)) {
                    if (hasCacheEntry) {
                        cacheStore.removeTrack(cacheKey, singleToRemove)
                    }
                    ops.add(
                        StagedTrackOp(
                            op = StagedEditOp.REMOVE_FROM_PLAYLIST,
                            targetPlaylistId = playlistId,
                            targetLabel = playlistLabel,
                            track = singleToRemove,
                        ),
                    )
                }
            }

            touchedPlaylistIds.add(playlistId)
            touchedPlaylistLabels.add(playlistLabel)
        }

        for (candidate in candidates) {
            val singleKeys = PlaylistCacheCoordinator.buildTrackIdentityKeys(candidate.singleTrack)
            val albumKeys = PlaylistCacheCoordinator.buildTrackIdentityKeys(candidate.albumTrack)
            var matchedAnyPlaylist = false

            for ((pid, pLabel) in playlistsToInspect) {
                val tracks = tracksByPlaylist[pid] ?: continue
                val matchedSingles = tracks
                    .filter { PlaylistCacheCoordinator.matchesAnyIdentityKey(it, singleKeys) }
                    .distinctBy { StagedAuditCommitEngine.trackIdentityKey(it) }
                if (matchedSingles.isEmpty()) continue

                val alreadyHasAlbum = tracks.any {
                    PlaylistCacheCoordinator.matchesAnyIdentityKey(it, albumKeys)
                }
                stagePlaylistSwap(
                    playlistId = pid,
                    playlistLabel = pLabel,
                    tracksToRemove = matchedSingles,
                    albumTrack = candidate.albumTrack,
                    albumAlreadyPresent = alreadyHasAlbum,
                )
                matchedAnyPlaylist = true
            }

            // Offline / completely uncached fallback: if we could not load the primary tier
            // playlist at all (null in tracksByPlaylist), still stage on it so offline users
            // are not blocked.
            if (!matchedAnyPlaylist) {
                val fallback = resolvedPrimaryByCandidateId[candidate.id]
                if (fallback != null && fallback.first !in tracksByPlaylist) {
                    stagePlaylistSwap(
                        playlistId = fallback.first,
                        playlistLabel = fallback.second,
                        tracksToRemove = listOf(candidate.singleTrack),
                        albumTrack = candidate.albumTrack,
                        albumAlreadyPresent = candidate.isAlbumTrackAlreadyInPlaylist,
                    )
                }
            }

            migrations.add(
                TrackIdMigrationSpec(
                    oldTrackId = candidate.singleTrack.id,
                    newTrack = candidate.albumTrack,
                    oldTrack = candidate.singleTrack,
                    swapInLikedSongsIfPresent = true,
                ),
            )
        }

        if (ops.isEmpty() && migrations.isEmpty()) return null

        val action = StagedAuditAction(
            id = UUID.randomUUID().toString(),
            summary = label,
            operations = ops,
            trackMigrations = migrations.distinctBy { it.oldTrackId },
            appliedToLocalCache = mutateLocalCacheOnStage,
        )
        return AlbumSwapPlanResult(
            action = action,
            touchedPlaylistIds = touchedPlaylistIds,
            touchedPlaylistLabels = touchedPlaylistLabels.toList(),
        )
    }

    private suspend fun resolvePrimaryTierPlaylist(
        candidate: SingleToAlbumCandidate,
        settings: AppSettings,
        configuredIds: Set<String>,
    ): Pair<String, String>? {
        val clean = settings.playlistConfig.sanitized()
        if (settings.isSinglePlaylistMode) {
            val singleId = settings.effectiveSinglePlaylistId.trim()
            if (singleId.isNotEmpty()) return singleId to "Main Playlist"
        }

        // 1. Check current DB tier first (handles songs moved between tiers since the scan)
        val dbTier = runCatching { rankerDao.getTrackById(candidate.singleTrack.id)?.currentTier }.getOrNull()
        val dbTierPair = tierPlaylistPairForNumber(dbTier, settings, clean)
        if (dbTierPair != null) return dbTierPair

        // 2. Map candidate.tierKey to currently configured playlist ID
        val keyTierNum = when (candidate.tierKey.lowercase()) {
            "tier1" -> 1
            "tier2" -> 2
            "tier3" -> 3
            "tier4" -> 4
            else -> null
        }
        val keyTierPair = tierPlaylistPairForNumber(keyTierNum, settings, clean)
        if (keyTierPair != null) return keyTierPair

        // 3. Fall back to candidate.tierPlaylistId if present and valid
        val candidatePid = candidate.tierPlaylistId?.trim().orEmpty()
        if (candidatePid.isNotEmpty() && (configuredIds.isEmpty() || candidatePid in configuredIds)) {
            return candidatePid to candidate.tierLabel.ifBlank { "Tier Playlist" }
        }
        return null
    }

    private fun tierPlaylistPairForNumber(
        tier: Int?,
        settings: AppSettings,
        clean: com.example.data.store.PlaylistConfig,
    ): Pair<String, String>? {
        if (tier == null) return null
        return when (tier) {
            1 -> clean.tier1Id.takeIf { it.isNotBlank() }?.let { it to PlaylistRole.TIER_1.displayRole }
            2 -> if (settings.tierCount >= 2) {
                clean.tier2Id.takeIf { it.isNotBlank() }?.let { it to PlaylistRole.TIER_2.displayRole }
            } else null
            3 -> if (settings.tierCount >= 3) {
                clean.tier3Id.takeIf { it.isNotBlank() }?.let { it to PlaylistRole.TIER_3.displayRole }
            } else null
            4 -> if (settings.tierCount >= 4) {
                clean.tier4Id.takeIf { it.isNotBlank() }?.let { it to PlaylistRole.TIER_4.displayRole }
            } else null
            else -> null
        }
    }

    private suspend fun loadPlaylistTracks(
        playlists: List<Pair<String, String>>,
        settings: AppSettings,
        accessToken: String?,
        protectedPlaylistIds: Set<String>,
        nowMs: Long,
        preferLocalCache: Boolean = false,
    ): Map<String, List<NormalizedTrack>> {
        val clean = settings.playlistConfig.sanitized()
        val result = HashMap<String, List<NormalizedTrack>>(playlists.size)
        var liveCalls = 0

        for ((pid, pLabel) in playlists) {
            if (settings.mockDevModeEnabled) {
                val mockTracks = resolveMockPlaylistTracks(pid, settings, clean)
                if (mockTracks != null) {
                    result[pid] = mockTracks
                }
                continue
            }

            if (pid in protectedPlaylistIds) {
                val local = cacheCoordinator.getFreshestLocalTracks(pid, preferCacheStoreForStagedEdits = true)
                if (local != null) {
                    result[pid] = local
                }
                continue
            }

            if (settings.cacheModeEnabled || preferLocalCache) {
                val local = cacheCoordinator.getFreshestLocalTracks(pid, preferCacheStoreForStagedEdits = false)
                if (local != null) {
                    result[pid] = local
                }
                continue
            }

            // Live Mode: trust very fresh snapshots (< 60s), otherwise verify snapshot_id live
            // so missing or remotely-changed playlists are NEVER silently skipped!
            val existingSnap = snapshotCache.getLatestCached(pid)
            val isVeryFresh = existingSnap != null && (nowMs - existingSnap.cachedAt) in 0 until SNAPSHOT_FRESH_WINDOW_MS
            if (isVeryFresh) {
                result[pid] = existingSnap.tracks
                continue
            }

            val token = accessToken?.takeIf { it.isNotBlank() }
            if (token != null) {
                try {
                    if (liveCalls > 0) {
                        delay(SpotifyApiClient.PAGE_PACE_DELAY_MS)
                    }
                    val meta = apiClient.fetchPlaylistMeta(token, pid)
                    liveCalls += 1
                    val matchedSnap = if (!meta.snapshotId.isNullOrBlank()) {
                        snapshotCache.getIfSnapshotMatches(pid, meta.snapshotId)
                    } else {
                        null
                    }
                    if (matchedSnap != null) {
                        cacheCoordinator.recordSnapshotHit(
                            playlistId = pid,
                            snapshotHit = matchedSnap,
                            resolvedName = meta.name ?: matchedSnap.playlistName ?: pLabel,
                            forcePopulateCacheStore = false,
                        )
                        result[pid] = matchedSnap.tracks
                    } else {
                        val fetched = apiClient.fetchAllPlaylistTracks(token, pid)
                        liveCalls += 1
                        cacheCoordinator.recordRemotePlaylistFetched(
                            playlistId = pid,
                            snapshotId = meta.snapshotId,
                            playlistName = meta.name ?: pLabel,
                            tracks = fetched.tracks,
                            pagesFetched = fetched.pagesFetched,
                            forcePopulateCacheStore = false,
                        )
                        result[pid] = fetched.tracks
                    }
                    continue
                } catch (err: CancellationException) {
                    throw err
                } catch (_: Exception) {
                    // Fall back gracefully to local cache if offline or rate-limited
                }
            }

            val fallbackLocal = cacheCoordinator.getFreshestLocalTracks(pid, preferCacheStoreForStagedEdits = false)
            if (fallbackLocal != null) {
                result[pid] = fallbackLocal
            }
        }
        return result
    }

    private suspend fun resolveMockPlaylistTracks(
        pid: String,
        settings: AppSettings,
        clean: com.example.data.store.PlaylistConfig,
    ): List<NormalizedTrack>? {
        if (settings.isSinglePlaylistMode && pid == settings.effectiveSinglePlaylistId.trim()) {
            return mockDataProvider.getMockSinglePlaylist().tracks
        }
        val effective = OfflineMockDataProvider.resolveMockPlaylistConfig(clean)
        val role = when (pid) {
            clean.tier1Id, effective.tier1Id -> PlaylistRole.TIER_1
            clean.tier2Id, effective.tier2Id -> PlaylistRole.TIER_2
            clean.tier3Id, effective.tier3Id -> PlaylistRole.TIER_3
            clean.tier4Id, effective.tier4Id -> PlaylistRole.TIER_4
            clean.cumulative12Id, effective.cumulative12Id -> PlaylistRole.CUMULATIVE_12
            clean.cumulative13Id, effective.cumulative13Id -> PlaylistRole.CUMULATIVE_13
            else -> null
        }
        if (role != null) return mockDataProvider.getAuditPlaylist(role).tracks
        if (pid == settings.listenMoreConfig.sanitized().targetPlaylistId) {
            return mockDataProvider.getListenMoreTracks()
        }
        if (pid == settings.effectiveRotationConfig.sanitized().targetPlaylistId) {
            return mockDataProvider.getEffectiveRotationTracks()
        }
        if (pid == settings.favoriteEntitiesConfig.sanitized().favoriteAlbumsPlaylistId) {
            return mockDataProvider.getFavoritePlaylistTracks(isAlbum = true)
        }
        if (pid == settings.favoriteEntitiesConfig.sanitized().favoriteArtistsPlaylistId) {
            return mockDataProvider.getFavoritePlaylistTracks(isAlbum = false)
        }
        return mockDataProvider.getPlaylistByConfiguredId(
            playlistId = pid,
            playlistConfig = clean,
            modifierConfig = settings.modifierConfig.sanitized(),
        )?.tracks
    }

    companion object {
        const val SNAPSHOT_FRESH_WINDOW_MS: Long = 10 * 60_000L

        fun collectConfiguredAppPlaylists(settings: AppSettings): List<Pair<String, String>> {
            val clean = settings.playlistConfig.sanitized()
            val ordered = LinkedHashMap<String, String>()
            fun addIfPresent(id: String?, label: String) {
                val trimmed = id?.trim().orEmpty()
                if (trimmed.isNotEmpty() && trimmed !in ordered) {
                    ordered[trimmed] = label
                }
            }
            if (settings.isSinglePlaylistMode) {
                addIfPresent(settings.effectiveSinglePlaylistId, "Main Playlist")
            } else {
                addIfPresent(clean.tier1Id, PlaylistRole.TIER_1.displayRole)
                if (settings.tierCount >= 2) addIfPresent(clean.tier2Id, PlaylistRole.TIER_2.displayRole)
                if (settings.tierCount >= 3) addIfPresent(clean.tier3Id, PlaylistRole.TIER_3.displayRole)
                if (settings.tierCount >= 4) addIfPresent(clean.tier4Id, PlaylistRole.TIER_4.displayRole)
                if (settings.tierCount >= 2) addIfPresent(clean.cumulative12Id, PlaylistRole.CUMULATIVE_12.displayRole)
                if (settings.tierCount >= 3) addIfPresent(clean.cumulative13Id, PlaylistRole.CUMULATIVE_13.displayRole)
            }
            settings.modifierRules.forEach { rule ->
                addIfPresent(rule.playlistId, rule.name.ifBlank { "Modifier Playlist" })
            }
            addIfPresent(settings.listenMoreConfig.sanitized().targetPlaylistId, "Discovery Gap")
            addIfPresent(settings.effectiveRotationConfig.sanitized().targetPlaylistId, "Hot Rotation")
            addIfPresent(settings.favoriteEntitiesConfig.sanitized().favoriteAlbumsPlaylistId, "Favorite Albums")
            addIfPresent(settings.favoriteEntitiesConfig.sanitized().favoriteArtistsPlaylistId, "Favorite Artists")
            return ordered.entries.map { it.key to it.value }
        }
    }
}
