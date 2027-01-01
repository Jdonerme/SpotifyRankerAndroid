package com.example.domain

import com.example.data.api.NormalizedTrack
import com.example.data.api.RateLimitWaitListener
import com.example.data.api.SpotifyApiClient
import com.example.data.api.SpotifyApiException
import com.example.data.api.SpotifyRateLimitException
import com.example.data.api.SpotifyTransientNetworkException
import com.example.data.db.FavoriteEntityElo
import com.example.data.db.RankerDao
import com.example.data.db.TrackEloEntity
import com.example.data.mock.OfflineMockDataProvider
import com.example.data.store.AppSettings
import com.example.data.store.CachedPlaylistEntry
import com.example.data.store.EloModifierRule
import com.example.data.store.FavoriteEntitiesConfig
import com.example.data.store.Phase3TuningConfig
import com.example.data.store.PlaylistCacheCoordinator
import com.example.data.store.PlaylistCacheStore
import com.example.data.store.PlaylistConfig
import com.example.data.store.PlaylistSnapshotCache
import com.example.data.store.sanitizePlaylistId
import kotlin.math.abs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay

data class LibrarySyncAddedTrack(
    val baseEntity: TrackEloEntity,
    val entityWithModifiers: TrackEloEntity,
    val modifierDelta: Double,
    val matchedModifierNames: List<String>,
) {
    fun resolveEntity(applyModifiers: Boolean): TrackEloEntity =
        if (applyModifiers) entityWithModifiers else baseEntity
}

data class TierMoveEloAdjustment(
    val newElo: Double,
    val newRatingDeviation: Double,
    val eloAdjusted: Boolean,
    val rdBumped: Boolean,
)

data class LibrarySyncTierChange(
    val existing: TrackEloEntity,
    val updated: TrackEloEntity,
    val oldTier: Int,
    val newTier: Int,
    val migratedFromTrackId: String? = null,
) {
    val isPromotion: Boolean
        get() = newTier < oldTier

    val isDemotion: Boolean
        get() = newTier > oldTier

    val eloAdjusted: Boolean
        get() = abs(updated.elo - existing.elo) > 1e-6

    val rdBumped: Boolean
        get() = abs(updated.ratingDeviation - existing.ratingDeviation) > 1e-6
}

data class LibrarySyncDiff(
    val addedTracks: List<LibrarySyncAddedTrack>,
    val tierChangedTracks: List<LibrarySyncTierChange>,
    val metadataUpdatedTracks: List<TrackEloEntity>,
    val removedTracks: List<TrackEloEntity>,
    val trackIdMigrations: Map<String, String> = emptyMap(),
    val crossTierDuplicates: List<String> = emptyList(),
    val removalsBlockedReason: String? = null,
    val isSinglePlaylistMode: Boolean = false,
    val usedCachedDataOnly: Boolean = false,
    val modifierRulesEvaluated: Int = 0,
    val hadTransientNetworkFailure: Boolean = false,
    val addedCandidateEntities: List<FavoriteEntityElo> = emptyList(),
    val updatedCandidateEntities: List<FavoriteEntityElo> = emptyList(),
    val removableCandidateEntities: List<FavoriteEntityElo> = emptyList(),
    val protectedTierLabels: List<String> = emptyList(),
    val liveFetchedTierCount: Int = 0,
    val snapshotHitTierCount: Int = 0,
) {
    val visibleChangeCount: Int
        get() = addedTracks.size +
            tierChangedTracks.size +
            removedTracks.size +
            addedCandidateEntities.size +
            removableCandidateEntities.size

    val hasVisibleChanges: Boolean
        get() = visibleChangeCount > 0

    val hasAnyChanges: Boolean
        get() = hasVisibleChanges ||
            metadataUpdatedTracks.isNotEmpty() ||
            trackIdMigrations.isNotEmpty() ||
            updatedCandidateEntities.isNotEmpty()
}

data class LibrarySyncApplyResult(
    val addedCount: Int,
    val tierChangedCount: Int,
    val metadataUpdatedCount: Int,
    val removedCount: Int,
    val addedCandidatesCount: Int = 0,
    val removedCandidatesCount: Int = 0,
    val linkedSinglesCount: Int = 0,
)

/**
 * Non-destructive Incremental Library Sync engine:
 * - Compares configured Spotify Tier playlists (or Single Playlist in 1-tier mode) against the
 *   local Room `track_elo` table.
 * - Preserves all existing Elo ratings, RD, match counts, and play counts for kept and moved songs.
 * - Matches Spotify catalog relinks (`linked_from`) so relinked tracks never lose rating history.
 * - Blocks removals automatically if any configured tier playlist fails to fetch completely.
 * - Reuses Audit snapshots / Developer Cache / Mock Dev data for zero-API post-Audit reconciliation.
 */
class LibrarySyncEngine(
    private val apiClient: SpotifyApiClient,
    private val cacheStore: PlaylistCacheStore,
    private val snapshotCache: PlaylistSnapshotCache,
    private val mockDataProvider: OfflineMockDataProvider,
    private val rankerDao: RankerDao,
    private val targetedAlbumSyncHelper: TargetedAlbumSyncHelper? = null,
) {
    private val cacheCoordinator = PlaylistCacheCoordinator(cacheStore, snapshotCache)

    private data class TierSlotSpec(
        val tierNumber: Int,
        val label: String,
        val playlistId: String,
        val auditRole: PlaylistRole,
    )

    private fun buildTierSlotSpecs(settings: AppSettings): List<TierSlotSpec> {
        val clean = settings.playlistConfig.sanitized()
        if (settings.isSinglePlaylistMode) {
            return listOf(
                TierSlotSpec(
                    tierNumber = 1,
                    label = "Single Playlist",
                    playlistId = sanitizePlaylistId(settings.effectiveSinglePlaylistId),
                    auditRole = PlaylistRole.TIER_1,
                ),
            )
        }
        val effective = if (settings.mockDevModeEnabled) {
            OfflineMockDataProvider.resolveMockPlaylistConfig(clean)
        } else {
            clean
        }
        val activeTiers = settings.tierCount.coerceIn(2, 4)
        return buildList {
            add(TierSlotSpec(1, "Tier 1", effective.tier1Id, PlaylistRole.TIER_1))
            add(TierSlotSpec(2, "Tier 2", effective.tier2Id, PlaylistRole.TIER_2))
            if (activeTiers >= 3) {
                add(TierSlotSpec(3, "Tier 3", effective.tier3Id, PlaylistRole.TIER_3))
            }
            if (activeTiers >= 4 && effective.tier4Id.isNotBlank()) {
                add(TierSlotSpec(4, "Tier 4", effective.tier4Id, PlaylistRole.TIER_4))
            }
        }
    }

    /**
     * Zero-API local diff used by the post-Audit prompt banner.
     * Returns `null` if the Elo database is not yet seeded or if any required Tier snapshot is missing locally.
     */
    suspend fun computeDiffFromLocalCacheOnly(
        settings: AppSettings,
        nowMs: Long = System.currentTimeMillis(),
    ): LibrarySyncDiff? {
        val existingTracks = rankerDao.getAllTracksOnce()
        if (existingTracks.isEmpty()) return null

        val specs = buildTierSlotSpecs(settings)
        val tierTracksByNumber = linkedMapOf<Int, List<NormalizedTrack>>()

        for (spec in specs) {
            val tracks: List<NormalizedTrack>? = when {
                settings.mockDevModeEnabled -> {
                    if (settings.isSinglePlaylistMode) {
                        mockDataProvider.getMockSinglePlaylist().tracks
                    } else {
                        mockDataProvider.getAuditPlaylist(spec.auditRole).tracks
                    }
                }
                settings.cacheModeEnabled -> {
                    if (spec.playlistId.isBlank()) null
                    else cacheStore.get(cacheStore.playlistKey(spec.playlistId))?.tracks
                        ?: snapshotCache.getLatestCached(spec.playlistId)?.tracks
                }
                else -> {
                    if (spec.playlistId.isBlank()) null
                    else snapshotCache.getLatestCached(spec.playlistId)?.tracks
                }
            }
            if (tracks == null) return null
            tierTracksByNumber[spec.tierNumber] = tracks
        }

        // Best-effort local modifier lookup (zero network calls)
        val modifierTracksByRule = if (!settings.isSinglePlaylistMode) {
            loadLocalModifierTracks(settings)
        } else {
            emptyList()
        }
        val knownIsrcByTrackId = loadKnownIsrcsFromCache()
        val existingFavorites = rankerDao.getAllFavoriteEntitiesOnce()

        return computeDiff(
            tierTracksByNumber = tierTracksByNumber,
            existingTracks = existingTracks,
            modifierTracksByRule = modifierTracksByRule,
            knownIsrcByTrackId = knownIsrcByTrackId,
            isSinglePlaylistMode = settings.isSinglePlaylistMode,
            singlePlaylistSeedStyle = settings.singlePlaylistSeedStyle,
            removalsBlockedReason = null,
            usedCachedDataOnly = true,
            existingFavoriteEntities = existingFavorites,
            favoriteEntitiesConfig = settings.favoriteEntitiesConfig,
            phase3Config = settings.phase3Config,
            nowMs = nowMs,
        )
    }

    /**
     * Live or snapshot-cached diff used by the standalone "Sync Library" action on the Leaderboard
     * (and as a fallback if a post-Audit snapshot was invalidated by a live edit).
     */
    suspend fun computeDiffLiveOrCached(
        accessToken: String?,
        settings: AppSettings,
        protectedPlaylistIds: Set<String> = emptySet(),
        onProgress: suspend (String) -> Unit = {},
        nowMs: Long = System.currentTimeMillis(),
    ): LibrarySyncDiff {
        val existingTracks = rankerDao.getAllTracksOnce()
        if (existingTracks.isEmpty()) {
            throw IllegalStateException("Seed your Elo database first before running Library Sync.")
        }

        val specs = buildTierSlotSpecs(settings)
        val tierTracksByNumber = linkedMapOf<Int, List<NormalizedTrack>>()
        val failedTiers = mutableListOf<String>()
        val protectedTierLabels = mutableListOf<String>()
        var hadTransientNetworkError = false
        var firstTransientError: Throwable? = null
        var liveCalls = 0
        var liveFetchedTierCount = 0
        var snapshotHitTierCount = 0
        var usedLiveAny = false

        for (spec in specs) {
            if (!settings.mockDevModeEnabled && spec.playlistId.isBlank()) {
                failedTiers.add("${spec.label} (missing playlist ID)")
                continue
            }
            onProgress("Checking ${spec.label}…")
            try {
                val fetch = fetchTracks(
                    accessToken = accessToken,
                    playlistId = spec.playlistId,
                    auditRole = spec.auditRole,
                    isSinglePlaylist = settings.isSinglePlaylistMode,
                    settings = settings,
                    protectedPlaylistIds = protectedPlaylistIds,
                    priorLiveCount = liveCalls,
                    onProgress = onProgress,
                )
                if (fetch.protectedStaged) {
                    protectedTierLabels.add(spec.label)
                }
                if (fetch.snapshotHit) {
                    snapshotHitTierCount += 1
                }
                if (!fetch.fromCache) {
                    liveCalls += 1
                    liveFetchedTierCount += 1
                    usedLiveAny = true
                }
                tierTracksByNumber[spec.tierNumber] = fetch.tracks
            } catch (err: CancellationException) {
                throw err
            } catch (err: Exception) {
                if (SpotifyApiClient.isTransientNetworkError(err)) {
                    hadTransientNetworkError = true
                    if (firstTransientError == null) firstTransientError = err
                }
                failedTiers.add("${spec.label} (${err.message ?: "fetch error"})")
            }
        }

        if (tierTracksByNumber.isEmpty()) {
            val detail = failedTiers.firstOrNull() ?: "No configured Tier playlists could be loaded."
            if (hadTransientNetworkError) {
                throw SpotifyTransientNetworkException(
                    message = "Library Sync interrupted: $detail",
                    cause = firstTransientError,
                )
            }
            throw IllegalStateException("Library Sync failed: $detail")
        }

        val removalsBlockedReason = if (failedTiers.isNotEmpty()) {
            "Removals are paused because ${failedTiers.joinToString(", ")} could not be loaded completely. Retry once all Tier playlists load to safely review removals."
        } else {
            null
        }

        val knownIsrcByTrackId = loadKnownIsrcsFromCache()
        val existingFavorites = rankerDao.getAllFavoriteEntitiesOnce()

        // First compute diff without modifiers to see if there are any newly added songs at all.
        // If 0 songs were added, skip fetching modifier playlists entirely (saves Spotify API calls).
        val prelimDiff = computeDiff(
            tierTracksByNumber = tierTracksByNumber,
            existingTracks = existingTracks,
            modifierTracksByRule = emptyList(),
            knownIsrcByTrackId = knownIsrcByTrackId,
            isSinglePlaylistMode = settings.isSinglePlaylistMode,
            singlePlaylistSeedStyle = settings.singlePlaylistSeedStyle,
            removalsBlockedReason = removalsBlockedReason,
            usedCachedDataOnly = !usedLiveAny,
            existingFavoriteEntities = existingFavorites,
            favoriteEntitiesConfig = settings.favoriteEntitiesConfig,
            phase3Config = settings.phase3Config,
            nowMs = nowMs,
        ).copy(
            hadTransientNetworkFailure = hadTransientNetworkError,
            protectedTierLabels = protectedTierLabels.toList(),
            liveFetchedTierCount = liveFetchedTierCount,
            snapshotHitTierCount = snapshotHitTierCount,
        )

        val enabledRules = if (!settings.isSinglePlaylistMode && prelimDiff.addedTracks.isNotEmpty()) {
            settings.modifierRules.map { raw ->
                val cleanRule = raw.sanitized()
                if (settings.mockDevModeEnabled) {
                    cleanRule.copy(
                        playlistId = OfflineMockDataProvider.resolveMockModifierPlaylistId(
                            cleanRule.id,
                            cleanRule.playlistId,
                        ),
                    )
                } else {
                    cleanRule
                }
            }.filter { it.playlistId.isNotBlank() }
        } else {
            emptyList()
        }

        if (enabledRules.isEmpty()) {
            return prelimDiff
        }

        val modifierTracksByRule = mutableListOf<Pair<EloModifierRule, List<NormalizedTrack>>>()
        for (rule in enabledRules) {
            onProgress("Checking modifier: ${rule.name}…")
            try {
                val fetch = fetchTracks(
                    accessToken = accessToken,
                    playlistId = rule.playlistId,
                    auditRole = null,
                    isSinglePlaylist = false,
                    settings = settings,
                    protectedPlaylistIds = protectedPlaylistIds,
                    priorLiveCount = liveCalls,
                    onProgress = onProgress,
                )
                if (!fetch.fromCache) {
                    liveCalls += 1
                    usedLiveAny = true
                }
                modifierTracksByRule.add(rule to fetch.tracks)
            } catch (err: CancellationException) {
                throw err
            } catch (_: SpotifyApiException) {
                // Non-fatal: skip unavailable modifier playlist without aborting sync
            } catch (_: SpotifyRateLimitException) {
                // Non-fatal: skip rate-limited modifier playlist
            }
        }

        return computeDiff(
            tierTracksByNumber = tierTracksByNumber,
            existingTracks = existingTracks,
            modifierTracksByRule = modifierTracksByRule,
            knownIsrcByTrackId = knownIsrcByTrackId,
            isSinglePlaylistMode = settings.isSinglePlaylistMode,
            singlePlaylistSeedStyle = settings.singlePlaylistSeedStyle,
            removalsBlockedReason = removalsBlockedReason,
            usedCachedDataOnly = !usedLiveAny,
            existingFavoriteEntities = existingFavorites,
            favoriteEntitiesConfig = settings.favoriteEntitiesConfig,
            phase3Config = settings.phase3Config,
            nowMs = nowMs,
        ).copy(
            hadTransientNetworkFailure = hadTransientNetworkError,
            protectedTierLabels = protectedTierLabels.toList(),
            liveFetchedTierCount = liveFetchedTierCount,
            snapshotHitTierCount = snapshotHitTierCount,
        )
    }

    /**
     * Commits the user-confirmed Library Sync diff in one atomic Room transaction, including
     * newly qualifying candidate albums/artists, metadata refreshes, and confirmed candidate removals.
     */
    suspend fun applyDiff(
        diff: LibrarySyncDiff,
        selectedRemovalIds: Set<String>,
        applyModifiersToNew: Boolean,
        freezeLocalDb: Boolean,
        selectedCandidateRemovalKeys: Set<String> = emptySet(),
        favoriteEntitiesConfig: FavoriteEntitiesConfig = FavoriteEntitiesConfig(),
        accessToken: String? = null,
        settings: AppSettings? = null,
    ): LibrarySyncApplyResult {
        if (freezeLocalDb) {
            throw IllegalStateException(
                "Local Room DB is frozen in Settings. Turn off \"Freeze Local Room DB\" to apply Library Sync.",
            )
        }

        val addedEntities = diff.addedTracks.map { it.resolveEntity(applyModifiersToNew) }
        val movedEntities = diff.tierChangedTracks.map { it.updated }
        val toUpsert = addedEntities + movedEntities + diff.metadataUpdatedTracks

        val toDelete = if (diff.removalsBlockedReason == null) {
            diff.removedTracks
                .map { it.trackId }
                .filter { it in selectedRemovalIds }
        } else {
            emptyList()
        }

        val existingTracks = rankerDao.getAllTracksOnce()
        val existingAlbumIds = existingTracks
            .mapNotNull { it.albumId?.trim()?.takeIf { id -> id.isNotEmpty() } }
            .toSet()
        val newlyDiscoveredAlbumTracks = addedEntities.filter { track ->
            val albId = track.albumId?.trim()
            !albId.isNullOrEmpty() && albId !in existingAlbumIds
        }

        val existingFavorites = rankerDao.getAllFavoriteEntitiesOnce()
        val (favoritesToUpsert, favoriteKeysToDelete, addedCandidatesCount) = if (existingFavorites.isNotEmpty()) {
            val projectedTracks = projectTracksAfterDiff(
                existingTracks = existingTracks,
                diff = diff,
                selectedRemovalIds = toDelete.toSet(),
                applyModifiersToNew = applyModifiersToNew,
            )
            val actualCandDiff = FavoriteEntitySeedingEngine.computeCandidateSyncDiff(
                projectedLibraryTracks = projectedTracks,
                existingFavoriteEntities = existingFavorites,
                config = favoriteEntitiesConfig,
                allowRemovals = diff.removalsBlockedReason == null,
            )
            val actualRemovableKeys = actualCandDiff.removableCandidates.map { it.entityKey }.toSet()
            val confirmedCandidateRemovals = if (diff.removalsBlockedReason == null) {
                selectedCandidateRemovalKeys.filter { it in actualRemovableKeys }
            } else {
                emptyList()
            }
            Triple(
                actualCandDiff.addedCandidates + actualCandDiff.updatedExisting,
                confirmedCandidateRemovals,
                actualCandDiff.addedCandidates.size,
            )
        } else {
            Triple(emptyList(), emptyList(), 0)
        }

        if (
            toUpsert.isNotEmpty() ||
            toDelete.isNotEmpty() ||
            diff.trackIdMigrations.isNotEmpty() ||
            favoritesToUpsert.isNotEmpty() ||
            favoriteKeysToDelete.isNotEmpty()
        ) {
            rankerDao.applyLibrarySync(
                tracksToUpsert = toUpsert,
                trackIdsToDelete = toDelete,
                trackIdMigrations = diff.trackIdMigrations,
                favoriteEntitiesToUpsert = favoritesToUpsert,
                favoriteEntityKeysToDelete = favoriteKeysToDelete,
            )
        }

        // Automatically link any library singles/EPs by the same artist to newly discovered studio albums
        var linkedSinglesCount = 0
        val syncHelper = targetedAlbumSyncHelper
        if (newlyDiscoveredAlbumTracks.isNotEmpty() && syncHelper != null && settings != null) {
            val linkSummary = runCatching {
                syncHelper.checkNewlyDiscoveredAlbums(
                    newAlbumTracks = newlyDiscoveredAlbumTracks,
                    accessToken = accessToken,
                    settings = settings,
                )
            }.getOrNull()
            linkedSinglesCount = linkSummary?.singlesLinked ?: 0
            if (linkedSinglesCount > 0 && existingFavorites.isNotEmpty()) {
                runCatching {
                    val refreshedTracks = rankerDao.getAllTracksOnce()
                    val currentFavorites = rankerDao.getAllFavoriteEntitiesOnce()
                    val refreshDiff = FavoriteEntitySeedingEngine.computeCandidateSyncDiff(
                        projectedLibraryTracks = refreshedTracks,
                        existingFavoriteEntities = currentFavorites,
                        config = favoriteEntitiesConfig,
                        allowRemovals = false,
                    )
                    val refreshedEntities = refreshDiff.addedCandidates + refreshDiff.updatedExisting
                    if (refreshedEntities.isNotEmpty()) {
                        rankerDao.applyLibrarySync(
                            tracksToUpsert = emptyList(),
                            trackIdsToDelete = emptyList(),
                            trackIdMigrations = emptyMap(),
                            favoriteEntitiesToUpsert = refreshedEntities,
                            favoriteEntityKeysToDelete = emptyList(),
                        )
                    }
                }
            }
        }

        return LibrarySyncApplyResult(
            addedCount = addedEntities.size,
            tierChangedCount = movedEntities.size,
            metadataUpdatedCount = diff.metadataUpdatedTracks.size,
            removedCount = toDelete.size,
            addedCandidatesCount = addedCandidatesCount,
            removedCandidatesCount = favoriteKeysToDelete.size,
            linkedSinglesCount = linkedSinglesCount,
        )
    }

    private suspend fun loadKnownIsrcsFromCache(): Map<String, String> {
        val cached = runCatching { snapshotCache.getAllCachedTracksById() }.getOrDefault(emptyMap())
        if (cached.isEmpty()) return emptyMap()
        val result = HashMap<String, String>(cached.size)
        for ((id, track) in cached) {
            val isrc = normalizeIsrc(track.isrc) ?: continue
            result[id] = isrc
            track.linkedFromId?.let { result.putIfAbsent(it, isrc) }
        }
        return result
    }

    private suspend fun loadLocalModifierTracks(
        settings: AppSettings,
    ): List<Pair<EloModifierRule, List<NormalizedTrack>>> {
        val rules = settings.modifierRules.map { it.sanitized() }.filter { it.playlistId.isNotBlank() }
        if (rules.isEmpty()) return emptyList()
        val result = mutableListOf<Pair<EloModifierRule, List<NormalizedTrack>>>()
        for (rule in rules) {
            val tracks = when {
                settings.mockDevModeEnabled -> mockDataProvider.getPlaylistByConfiguredId(
                    playlistId = rule.playlistId,
                    playlistConfig = settings.playlistConfig.sanitized(),
                    modifierConfig = settings.modifierConfig.sanitized(),
                )?.tracks
                settings.cacheModeEnabled -> cacheStore.get(cacheStore.playlistKey(rule.playlistId))?.tracks
                    ?: snapshotCache.getLatestCached(rule.playlistId)?.tracks
                else -> snapshotCache.getLatestCached(rule.playlistId)?.tracks
                    ?: cacheStore.get(cacheStore.playlistKey(rule.playlistId))?.tracks
            }
            if (tracks != null) {
                result.add(rule to tracks)
            }
        }
        return result
    }

    private data class FetchResult(
        val tracks: List<NormalizedTrack>,
        val fromCache: Boolean,
        val snapshotHit: Boolean = false,
        val protectedStaged: Boolean = false,
    )

    private suspend fun fetchTracks(
        accessToken: String?,
        playlistId: String,
        auditRole: PlaylistRole?,
        isSinglePlaylist: Boolean,
        settings: AppSettings,
        protectedPlaylistIds: Set<String> = emptySet(),
        priorLiveCount: Int,
        onProgress: suspend (String) -> Unit,
    ): FetchResult {
        if (settings.mockDevModeEnabled) {
            delay(40L)
            val mockTracks = when {
                isSinglePlaylist -> mockDataProvider.getMockSinglePlaylist().tracks
                auditRole != null -> mockDataProvider.getAuditPlaylist(auditRole).tracks
                else -> mockDataProvider.getPlaylistByConfiguredId(
                    playlistId = playlistId,
                    playlistConfig = settings.playlistConfig.sanitized(),
                    modifierConfig = settings.modifierConfig.sanitized(),
                )?.tracks ?: emptyList()
            }
            return FetchResult(tracks = mockTracks, fromCache = true)
        }

        val cacheKey = cacheStore.playlistKey(playlistId)
        val isProtectedByStagedEdits = playlistId in protectedPlaylistIds
        if (isProtectedByStagedEdits) {
            val localTracks = cacheStore.get(cacheKey)?.tracks
                ?: snapshotCache.getLatestCached(playlistId)?.tracks
            if (localTracks != null) {
                return FetchResult(
                    tracks = localTracks,
                    fromCache = true,
                    protectedStaged = true,
                )
            }
        }

        if (accessToken.isNullOrBlank()) {
            val cachedFallback = if (settings.cacheModeEnabled) {
                cacheStore.get(cacheKey)?.tracks ?: snapshotCache.getLatestCached(playlistId)?.tracks
            } else {
                snapshotCache.getLatestCached(playlistId)?.tracks
            }
            if (cachedFallback != null) {
                return FetchResult(tracks = cachedFallback, fromCache = true)
            }
            throw IllegalStateException("Spotify is not connected.")
        }

        if (priorLiveCount > 0) {
            delay(SpotifyApiClient.PAGE_PACE_DELAY_MS)
        }

        val rateListener = RateLimitWaitListener { waitSec, attempt, max ->
            onProgress("Rate limited — waiting ${waitSec}s (retry $attempt/$max)…")
        }

        // Always perform lightweight `snapshot_id` check for unprotected playlists, even in Cache Mode,
        // so new songs added on Spotify are detected without wiping Cumulative/Liked caches.
        val meta = apiClient.fetchPlaylistMeta(
            accessToken = accessToken,
            playlistId = playlistId,
            onRateLimitWait = rateListener,
        )

        if (!meta.snapshotId.isNullOrBlank()) {
            val hit = snapshotCache.getIfSnapshotMatches(playlistId, meta.snapshotId)
            if (hit != null) {
                cacheCoordinator.recordSnapshotHit(
                    playlistId = playlistId,
                    snapshotHit = hit,
                    resolvedName = meta.name ?: hit.playlistName,
                    forcePopulateCacheStore = settings.cacheModeEnabled,
                )
                return FetchResult(
                    tracks = hit.tracks,
                    fromCache = true,
                    snapshotHit = true,
                )
            }
        } else if (settings.cacheModeEnabled) {
            val cached = cacheStore.get(cacheKey)
            if (cached != null) {
                return FetchResult(tracks = cached.tracks, fromCache = true)
            }
        }

        val paginated = apiClient.fetchAllPlaylistTracks(
            accessToken = accessToken,
            playlistId = playlistId,
            onPageProgress = { page, loaded ->
                onProgress("${meta.name ?: "Playlist"} · page $page ($loaded tracks)")
            },
            onRateLimitWait = rateListener,
        )

        cacheCoordinator.recordRemotePlaylistFetched(
            playlistId = playlistId,
            snapshotId = meta.snapshotId,
            playlistName = meta.name,
            tracks = paginated.tracks,
            pagesFetched = paginated.pagesFetched,
            forcePopulateCacheStore = settings.cacheModeEnabled,
        )

        return FetchResult(tracks = paginated.tracks, fromCache = false)
    }

    companion object {
        private data class DesiredTrack(
            val track: NormalizedTrack,
            val tierNumber: Int,
            val tier1Position: Int?,
            val baseElo: Double,
            val normalizedIsrc: String?,
            val recordingKey: RecordingKey?,
        )

        private data class RecordingKey(
            val primaryArtist: String,
            val baseTitle: String,
            val variantSignature: String,
        )

        private fun normalizeIsrc(raw: String?): String? =
            raw?.trim()?.uppercase()?.takeIf { it.isNotEmpty() }

        private fun buildRecordingKey(
            artists: String,
            title: String,
            albumName: String?,
        ): RecordingKey? {
            val primaryArtist = VersionDuplicateDetector.normalizePrimaryArtist(artists)
            val baseTitle = VersionDuplicateDetector.normalizeBaseTitle(title)
            if (primaryArtist.isEmpty() || baseTitle.isEmpty()) return null
            val variantSig = VersionDuplicateDetector.extractVariantSignature(title, albumName.orEmpty())
            return RecordingKey(primaryArtist, baseTitle, variantSig)
        }

        /**
         * Pure multi-pass relink- & version-aware diff computation shared by Live Sync,
         * Post-Audit Sync, and unit tests:
         * - Pass 0: Deduplicates incoming Tier playlists (highest tier wins across exact ID,
         *   linked_from, ISRC, and same-recording title/artist/variant).
         * - Pass 1: Matches existing `track_elo` rows by exact trackId, URI, or linkedFromId.
         * - Pass 2: Matches remaining unmatched incoming tracks against unmatched existing tracks
         *   by ISRC or normalized recording key (primary artist + base title + variant signature),
         *   so tracks moved between tiers with a different Spotify release/version ID (Single vs.
         *   Album, Deluxe, Remaster, Relink, Local↔Spotify) register as Tier Moved (Elo preserved)
         *   with a clean trackId migration instead of false Added + Removed!
         */
        const val TIER_MOVE_CLAMP_MIN_RD = 150.0

        /**
         * Clamps Elo and gently bumps RD when Library Sync detects an external tier move:
         * - Promotion up (`newTier < oldTier`): raises Elo up to the new tier's floor
         *   (`tier1Boundary` for T1, `tier2Boundary` for T2, `tier3Boundary` for T3), never lowering it.
         * - Demotion down (`newTier > oldTier`): lowers Elo down to the new tier's ceiling
         *   (`tier1Boundary` for T2, `tier2Boundary` for T3, `tier3Boundary` for T4), never raising it.
         * - If Elo actually changed, raises RD to at least [TIER_MOVE_CLAMP_MIN_RD] (150) so the song
         *   can dial into its new tier quickly over its next few comparisons.
         */
        fun computeTierMoveEloAdjustment(
            currentElo: Double,
            currentRd: Double,
            oldTier: Int,
            newTier: Int,
            phase3Config: Phase3TuningConfig = Phase3TuningConfig(),
        ): TierMoveEloAdjustment {
            if (oldTier == newTier) {
                return TierMoveEloAdjustment(
                    newElo = currentElo,
                    newRatingDeviation = currentRd,
                    eloAdjusted = false,
                    rdBumped = false,
                )
            }
            val adjustedElo = if (newTier < oldTier) {
                val floor = when (newTier) {
                    1 -> phase3Config.tier1Boundary
                    2 -> phase3Config.tier2Boundary
                    3 -> phase3Config.tier3Boundary
                    else -> currentElo
                }
                maxOf(currentElo, floor)
            } else {
                val ceiling = when (newTier) {
                    2 -> phase3Config.tier1Boundary
                    3 -> phase3Config.tier2Boundary
                    4 -> phase3Config.tier3Boundary
                    else -> currentElo
                }
                minOf(currentElo, ceiling)
            }
            val eloAdjusted = abs(adjustedElo - currentElo) > 1e-6
            val adjustedRd = if (eloAdjusted) {
                maxOf(currentRd, TIER_MOVE_CLAMP_MIN_RD)
            } else {
                currentRd
            }
            val rdBumped = abs(adjustedRd - currentRd) > 1e-6
            return TierMoveEloAdjustment(
                newElo = adjustedElo,
                newRatingDeviation = adjustedRd,
                eloAdjusted = eloAdjusted,
                rdBumped = rdBumped,
            )
        }

        fun computeDiff(
            tierTracksByNumber: Map<Int, List<NormalizedTrack>>,
            existingTracks: List<TrackEloEntity>,
            modifierTracksByRule: List<Pair<EloModifierRule, List<NormalizedTrack>>> = emptyList(),
            knownIsrcByTrackId: Map<String, String> = emptyMap(),
            isSinglePlaylistMode: Boolean = false,
            singlePlaylistSeedStyle: String = AppSettings.SEED_STYLE_NEUTRAL_1500,
            removalsBlockedReason: String? = null,
            usedCachedDataOnly: Boolean = false,
            existingFavoriteEntities: List<FavoriteEntityElo> = emptyList(),
            favoriteEntitiesConfig: FavoriteEntitiesConfig = FavoriteEntitiesConfig(),
            phase3Config: Phase3TuningConfig = Phase3TuningConfig(),
            nowMs: Long = System.currentTimeMillis(),
        ): LibrarySyncDiff {
            val desiredById = linkedMapOf<String, DesiredTrack>()
            val uriToCanonical = mutableMapOf<String, String>()
            val linkedToCanonical = mutableMapOf<String, String>()
            val isrcToCanonical = mutableMapOf<String, String>()
            val recordingKeyToCanonical = mutableMapOf<RecordingKey, String>()
            val crossTierDuplicates = linkedMapOf<String, String>()

            val sortedTiers = tierTracksByNumber.keys.sorted()
            val useSingleNeutral = isSinglePlaylistMode &&
                singlePlaylistSeedStyle != AppSettings.SEED_STYLE_PLAYLIST_ORDER

            val nonLocalMirrorKeys = VersionDuplicateDetector.collectNonLocalMirrorKeys(
                tierTracksByNumber.values.flatten(),
            )

            // Pass 0: Build deduplicated desired tracks (highest tier / lowest tier number wins;
            // local files that duplicate a non-local Spotify track by artist + title are ignored)
            for (tierNum in sortedTiers) {
                val rawList = tierTracksByNumber[tierNum].orEmpty()
                val uniqueInTier = mutableListOf<NormalizedTrack>()
                val seenInTier = mutableSetOf<String>()
                for (track in rawList) {
                    if (VersionDuplicateDetector.isIgnoredLocalMirror(track, nonLocalMirrorKeys)) {
                        continue
                    }
                    if (seenInTier.add(track.id)) {
                        uniqueInTier.add(track)
                    }
                }

                val totalInTier = uniqueInTier.size
                for ((pos, track) in uniqueInTier.withIndex()) {
                    val isrc = normalizeIsrc(track.isrc)
                    val recKey = buildRecordingKey(track.artists, track.name, track.albumName)

                    val existingDesired = desiredById[track.id]
                        ?: uriToCanonical[track.uri]?.let { desiredById[it] }
                        ?: track.linkedFromId?.let { linkedToCanonical[it] }?.let { desiredById[it] }
                        ?: linkedToCanonical[track.id]?.let { desiredById[it] }
                        ?: isrc?.let { isrcToCanonical[it] }?.let { desiredById[it] }
                        ?: recKey?.let { key ->
                            val candidate = recordingKeyToCanonical[key]?.let { desiredById[it] }
                            // Only merge by RecordingKey if ISRCs do not conflict
                            val canMerge = candidate != null &&
                                (isrc == null || candidate.normalizedIsrc == null || isrc == candidate.normalizedIsrc)
                            if (canMerge) candidate else null
                        }

                    if (existingDesired != null) {
                        if (existingDesired.tierNumber != tierNum) {
                            crossTierDuplicates.putIfAbsent(
                                existingDesired.track.id,
                                "${track.name} (Tier ${existingDesired.tierNumber} & Tier $tierNum)",
                            )
                        }
                        continue
                    }

                    val baseElo = when {
                        isSinglePlaylistMode && useSingleNeutral -> EloSeedingEngine.NEUTRAL_SINGLE_PLAYLIST_ELO
                        isSinglePlaylistMode -> EloSeedingEngine.computeTier1BaseElo(pos, totalInTier)
                        tierNum == 1 -> EloSeedingEngine.computeTier1BaseElo(pos, totalInTier)
                        tierNum == 2 -> EloSeedingEngine.TIER_2_BASE_ELO
                        tierNum == 3 -> EloSeedingEngine.TIER_3_BASE_ELO
                        else -> EloSeedingEngine.TIER_4_BASE_ELO
                    }

                    val desired = DesiredTrack(
                        track = track,
                        tierNumber = tierNum,
                        tier1Position = if (tierNum == 1) pos else null,
                        baseElo = baseElo,
                        normalizedIsrc = isrc,
                        recordingKey = recKey,
                    )
                    desiredById[track.id] = desired
                    if (track.uri.isNotBlank()) uriToCanonical.putIfAbsent(track.uri, track.id)
                    track.linkedFromId?.let { linkedToCanonical.putIfAbsent(it, track.id) }
                    isrc?.let { isrcToCanonical.putIfAbsent(it, track.id) }
                    recKey?.let { recordingKeyToCanonical.putIfAbsent(it, track.id) }
                }
            }

            // Index modifier rules by normalized track IDs (including linkedFromId and local-file mirror keys)
            val ruleTrackIdSets = modifierTracksByRule.map { (rule, tracks) ->
                val idSet = HashSet<String>(tracks.size * 2)
                val localKeys = HashSet<VersionDuplicateDetector.LocalMirrorKey>()
                for (t in tracks) {
                    idSet.add(t.id)
                    t.linkedFromId?.let { idSet.add(it) }
                    if (VersionDuplicateDetector.isLocalTrack(t)) {
                        localKeys.addAll(VersionDuplicateDetector.buildLocalMirrorKeys(t))
                    }
                }
                Triple(rule.sanitized(), idSet, localKeys)
            }

            val existingById = existingTracks.associateBy { it.trackId }
            val existingByUri = existingTracks
                .filter { it.uri.isNotBlank() }
                .associateBy { it.uri }
            val matchedExistingIds = mutableSetOf<String>()
            val matchedPairs = mutableListOf<Pair<DesiredTrack, TrackEloEntity>>()
            val unmatchedDesired = mutableListOf<DesiredTrack>()

            // Pass 1: Exact ID / URI / forward linked_from match
            for (desired in desiredById.values) {
                val track = desired.track
                val exactMatch = existingById[track.id]
                    ?: existingByUri[track.uri]
                    ?: track.linkedFromId?.let { existingById[it] }

                if (exactMatch != null && matchedExistingIds.add(exactMatch.trackId)) {
                    matchedPairs.add(desired to exactMatch)
                } else {
                    unmatchedDesired.add(desired)
                }
            }

            // Pass 2: Same-recording / version-swap matching (unmatched desired vs unmatched existing)
            val unmatchedExisting = existingTracks
                .filterNot { it.trackId in matchedExistingIds }
                .sortedWith(
                    compareByDescending<TrackEloEntity> { it.matchCount }
                        .thenByDescending { it.elo },
                )

            val existingByIsrc = mutableMapOf<String, MutableList<TrackEloEntity>>()
            val existingByRecKey = mutableMapOf<RecordingKey, MutableList<TrackEloEntity>>()
            val existingLocalByMirrorKey = mutableMapOf<VersionDuplicateDetector.LocalMirrorKey, MutableList<TrackEloEntity>>()
            for (entity in unmatchedExisting) {
                normalizeIsrc(knownIsrcByTrackId[entity.trackId])?.let { isrc ->
                    existingByIsrc.getOrPut(isrc) { mutableListOf() }.add(entity)
                }
                buildRecordingKey(entity.artist, entity.title, entity.albumName)?.let { key ->
                    existingByRecKey.getOrPut(key) { mutableListOf() }.add(entity)
                }
                if (VersionDuplicateDetector.isLocalTrack(entity)) {
                    for (mirrorKey in VersionDuplicateDetector.buildLocalMirrorKeys(entity)) {
                        existingLocalByMirrorKey.getOrPut(mirrorKey) { mutableListOf() }.add(entity)
                    }
                }
            }

            val trulyAddedDesired = mutableListOf<DesiredTrack>()
            for (desired in unmatchedDesired) {
                // Pass 2a: Exact ISRC match
                val isrcMatch = desired.normalizedIsrc?.let { isrc ->
                    existingByIsrc[isrc]?.firstOrNull { it.trackId !in matchedExistingIds }
                }
                // Pass 2b: Normalized RecordingKey match (skipping if both have distinct ISRCs)
                val recKeyMatch = if (isrcMatch == null && desired.recordingKey != null) {
                    existingByRecKey[desired.recordingKey]?.firstOrNull { candidate ->
                        if (candidate.trackId in matchedExistingIds) return@firstOrNull false
                        val candidateIsrc = normalizeIsrc(knownIsrcByTrackId[candidate.trackId])
                        desired.normalizedIsrc == null || candidateIsrc == null || desired.normalizedIsrc == candidateIsrc
                    }
                } else {
                    null
                }
                // Pass 2c: Local-file -> non-local Spotify migration by artist + song title (ignoring duration)
                val localToSpotifyMatch = if (isrcMatch == null && recKeyMatch == null && !VersionDuplicateDetector.isLocalTrack(desired.track)) {
                    VersionDuplicateDetector.buildLocalMirrorKeys(desired.track)
                        .asSequence()
                        .mapNotNull { key ->
                            existingLocalByMirrorKey[key]?.firstOrNull { it.trackId !in matchedExistingIds }
                        }
                        .firstOrNull()
                } else {
                    null
                }

                val versionMatch = isrcMatch ?: recKeyMatch ?: localToSpotifyMatch
                if (versionMatch != null && matchedExistingIds.add(versionMatch.trackId)) {
                    matchedPairs.add(desired to versionMatch)
                } else {
                    trulyAddedDesired.add(desired)
                }
            }

            val addedTracks = mutableListOf<LibrarySyncAddedTrack>()
            val tierChangedTracks = mutableListOf<LibrarySyncTierChange>()
            val metadataUpdatedTracks = mutableListOf<TrackEloEntity>()
            val trackIdMigrations = linkedMapOf<String, String>()

            // Process matched tracks (preserving 100% of Elo, RD, matchCount, playCount, lastPlayedAt)
            for ((desired, matchedExisting) in matchedPairs) {
                val track = desired.track
                val resolvedAlbumName = track.albumName.takeIf { it.isNotBlank() }
                val resolvedAlbumArtist = FavoriteEntityNormalizer.resolveAlbumArtist(track).takeIf { it.isNotBlank() }
                val resolvedArtistsSerialized = FavoriteEntityNormalizer.serializeArtistNames(
                    FavoriteEntityNormalizer.extractCreditedArtists(track),
                )

                val idChanged = matchedExisting.trackId != track.id
                // Migrate trackId when a version-swapped / relinked track took a new Spotify ID
                val effectiveTrackId = if (idChanged && track.id.isNotBlank() && !track.isLocal) {
                    trackIdMigrations[matchedExisting.trackId] = track.id
                    track.id
                } else {
                    matchedExisting.trackId
                }
                val migratedFrom = if (effectiveTrackId != matchedExisting.trackId) matchedExisting.trackId else null

                val isSwappedToNewAlbum = track.albumId != null &&
                    matchedExisting.albumId != null &&
                    track.albumId != matchedExisting.albumId &&
                    track.albumType.equals("album", ignoreCase = true)
                val nextIsrc = track.isrc?.trim()?.uppercase()?.takeIf { it.isNotEmpty() } ?: matchedExisting.isrc
                val nextAlbumType = track.albumType.trim().takeIf { it.isNotEmpty() } ?: matchedExisting.albumType
                val nextDurationMs = track.durationMs?.takeIf { it > 0L } ?: matchedExisting.durationMs
                val tierChanged = matchedExisting.currentTier != desired.tierNumber
                val tierEloAdjust = if (tierChanged && !isSinglePlaylistMode) {
                    computeTierMoveEloAdjustment(
                        currentElo = matchedExisting.elo,
                        currentRd = matchedExisting.ratingDeviation,
                        oldTier = matchedExisting.currentTier,
                        newTier = desired.tierNumber,
                        phase3Config = phase3Config,
                    )
                } else {
                    null
                }
                val updated = matchedExisting.copy(
                    trackId = effectiveTrackId,
                    uri = track.uri.ifBlank { matchedExisting.uri },
                    title = track.name.ifBlank { matchedExisting.title },
                    artist = track.artists.ifBlank { matchedExisting.artist },
                    albumArtUrl = track.albumImageUrl ?: matchedExisting.albumArtUrl,
                    albumName = resolvedAlbumName ?: matchedExisting.albumName,
                    albumArtist = resolvedAlbumArtist ?: matchedExisting.albumArtist,
                    albumId = track.albumId ?: matchedExisting.albumId,
                    albumTotalTracks = track.albumTotalTracks ?: matchedExisting.albumTotalTracks,
                    isrc = nextIsrc,
                    albumType = nextAlbumType,
                    durationMs = nextDurationMs,
                    resolvedAlbumId = if (isSwappedToNewAlbum) null else matchedExisting.resolvedAlbumId,
                    resolvedAlbumName = if (isSwappedToNewAlbum) null else matchedExisting.resolvedAlbumName,
                    resolvedAlbumArtist = if (isSwappedToNewAlbum) null else matchedExisting.resolvedAlbumArtist,
                    resolvedAlbumTotalTracks = if (isSwappedToNewAlbum) null else matchedExisting.resolvedAlbumTotalTracks,
                    resolvedAlbumArtUrl = if (isSwappedToNewAlbum) null else matchedExisting.resolvedAlbumArtUrl,
                    albumUpgradeCheckedAt = if (isSwappedToNewAlbum) null else matchedExisting.albumUpgradeCheckedAt,
                    artistNamesSerialized = resolvedArtistsSerialized ?: matchedExisting.artistNamesSerialized,
                    currentTier = desired.tierNumber,
                    tier1Position = desired.tier1Position,
                    elo = tierEloAdjust?.newElo ?: matchedExisting.elo,
                    ratingDeviation = tierEloAdjust?.newRatingDeviation ?: matchedExisting.ratingDeviation,
                    updatedAt = nowMs,
                    releaseYear = track.releaseYear ?: matchedExisting.releaseYear,
                )

                if (tierChanged) {
                    tierChangedTracks.add(
                        LibrarySyncTierChange(
                            existing = matchedExisting,
                            updated = updated,
                            oldTier = matchedExisting.currentTier,
                            newTier = desired.tierNumber,
                            migratedFromTrackId = migratedFrom,
                        ),
                    )
                } else {
                    val metadataOrPosChanged =
                        migratedFrom != null ||
                            matchedExisting.tier1Position != updated.tier1Position ||
                            matchedExisting.title != updated.title ||
                            matchedExisting.artist != updated.artist ||
                            matchedExisting.albumArtUrl != updated.albumArtUrl ||
                            matchedExisting.albumName != updated.albumName ||
                            matchedExisting.albumArtist != updated.albumArtist ||
                            matchedExisting.albumId != updated.albumId ||
                            matchedExisting.albumTotalTracks != updated.albumTotalTracks ||
                            matchedExisting.isrc != updated.isrc ||
                            matchedExisting.albumType != updated.albumType ||
                            matchedExisting.durationMs != updated.durationMs ||
                            matchedExisting.resolvedAlbumId != updated.resolvedAlbumId ||
                            matchedExisting.artistNamesSerialized != updated.artistNamesSerialized ||
                            matchedExisting.releaseYear != updated.releaseYear ||
                            matchedExisting.uri != updated.uri
                    if (metadataOrPosChanged) {
                        metadataUpdatedTracks.add(updated)
                    }
                }
            }

            // Process genuinely new tracks
            for (desired in trulyAddedDesired) {
                val track = desired.track
                val resolvedAlbumName = track.albumName.takeIf { it.isNotBlank() }
                val resolvedAlbumArtist = FavoriteEntityNormalizer.resolveAlbumArtist(track).takeIf { it.isNotBlank() }
                val resolvedArtistsSerialized = FavoriteEntityNormalizer.serializeArtistNames(
                    FavoriteEntityNormalizer.extractCreditedArtists(track),
                )

                val (initialRd, initialMatches) = if (isSinglePlaylistMode && useSingleNeutral) {
                    TrackEloEntity.DEFAULT_RATING_DEVIATION to 0
                } else {
                    EloSeedingEngine.initialMaturityForTier(desired.tierNumber)
                }

                var modifierDelta = 0.0
                val matchedRuleNames = mutableListOf<String>()
                val trackMirrorKeys = if (!VersionDuplicateDetector.isLocalTrack(track)) {
                    VersionDuplicateDetector.buildLocalMirrorKeys(track)
                } else {
                    emptyList()
                }
                for ((rule, idSet, localKeys) in ruleTrackIdSets) {
                    val matchesRule = track.id in idSet ||
                        (track.linkedFromId != null && track.linkedFromId in idSet) ||
                        (localKeys.isNotEmpty() && trackMirrorKeys.any { it in localKeys })
                    if (!matchesRule) continue
                    if (rule.excludeTier1 && desired.tierNumber == 1) continue
                    modifierDelta += rule.eloDelta
                    matchedRuleNames.add(rule.name)
                }

                val baseEntity = TrackEloEntity(
                    trackId = track.id,
                    uri = track.uri,
                    title = track.name,
                    artist = track.artists,
                    albumArtUrl = track.albumImageUrl,
                    albumName = resolvedAlbumName,
                    albumArtist = resolvedAlbumArtist,
                    albumId = track.albumId,
                    albumTotalTracks = track.albumTotalTracks,
                    isrc = track.isrc?.trim()?.uppercase()?.takeIf { it.isNotEmpty() },
                    albumType = track.albumType.trim().takeIf { it.isNotEmpty() },
                    durationMs = track.durationMs?.takeIf { it > 0L },
                    artistNamesSerialized = resolvedArtistsSerialized,
                    currentTier = desired.tierNumber,
                    tier1Position = desired.tier1Position,
                    elo = desired.baseElo,
                    ratingDeviation = initialRd,
                    baseElo = desired.baseElo,
                    modifierDelta = 0.0,
                    matchCount = initialMatches,
                    playCount = 0,
                    lastPlayedAt = null,
                    updatedAt = nowMs,
                    releaseYear = track.releaseYear,
                    peakElo = desired.baseElo,
                    peakEloAt = nowMs,
                )

                val withModifiers = if (modifierDelta != 0.0) {
                    val modElo = desired.baseElo + modifierDelta
                    baseEntity.copy(
                        elo = modElo,
                        modifierDelta = modifierDelta,
                        peakElo = maxOf(desired.baseElo, modElo),
                        peakEloAt = nowMs,
                    )
                } else {
                    baseEntity
                }

                addedTracks.add(
                    LibrarySyncAddedTrack(
                        baseEntity = baseEntity,
                        entityWithModifiers = withModifiers,
                        modifierDelta = modifierDelta,
                        matchedModifierNames = matchedRuleNames,
                    ),
                )
            }

            val removedTracks = if (removalsBlockedReason == null) {
                existingTracks
                    .filterNot { it.trackId in matchedExistingIds }
                    .sortedWith(
                        compareByDescending<TrackEloEntity> { it.elo }
                            .thenBy { it.title.lowercase() },
                    )
            } else {
                emptyList()
            }

            addedTracks.sortWith(
                compareBy<LibrarySyncAddedTrack> { it.baseEntity.currentTier }
                    .thenByDescending { it.entityWithModifiers.elo }
                    .thenBy { it.baseEntity.title.lowercase() },
            )
            tierChangedTracks.sortWith(
                compareByDescending<LibrarySyncTierChange> { it.existing.elo }
                    .thenBy { it.existing.title.lowercase() },
            )

            val songDiff = LibrarySyncDiff(
                addedTracks = addedTracks,
                tierChangedTracks = tierChangedTracks,
                metadataUpdatedTracks = metadataUpdatedTracks,
                removedTracks = removedTracks,
                trackIdMigrations = trackIdMigrations,
                crossTierDuplicates = crossTierDuplicates.values.toList(),
                removalsBlockedReason = removalsBlockedReason,
                isSinglePlaylistMode = isSinglePlaylistMode,
                usedCachedDataOnly = usedCachedDataOnly,
                modifierRulesEvaluated = ruleTrackIdSets.size,
            )
            if (existingFavoriteEntities.isEmpty()) {
                return songDiff
            }
            val projectedTracks = projectTracksAfterDiff(
                existingTracks = existingTracks,
                diff = songDiff,
                selectedRemovalIds = removedTracks.map { it.trackId }.toSet(),
                applyModifiersToNew = true,
            )
            val candDiff = FavoriteEntitySeedingEngine.computeCandidateSyncDiff(
                projectedLibraryTracks = projectedTracks,
                existingFavoriteEntities = existingFavoriteEntities,
                config = favoriteEntitiesConfig,
                allowRemovals = removalsBlockedReason == null,
                nowMs = nowMs,
            )
            return songDiff.copy(
                addedCandidateEntities = candDiff.addedCandidates,
                updatedCandidateEntities = candDiff.updatedExisting,
                removableCandidateEntities = candDiff.removableCandidates,
            )
        }

        fun projectTracksAfterDiff(
            existingTracks: List<TrackEloEntity>,
            diff: LibrarySyncDiff,
            selectedRemovalIds: Set<String>,
            applyModifiersToNew: Boolean,
        ): List<TrackEloEntity> {
            val byId = LinkedHashMap<String, TrackEloEntity>(existingTracks.size + diff.addedTracks.size)
            for (track in existingTracks) {
                byId[track.trackId] = track
            }
            for ((oldId, newId) in diff.trackIdMigrations) {
                if (oldId != newId) {
                    byId.remove(oldId)
                }
            }
            if (diff.removalsBlockedReason == null) {
                for (removeId in selectedRemovalIds) {
                    byId.remove(removeId)
                }
            }
            for (change in diff.tierChangedTracks) {
                byId[change.updated.trackId] = change.updated
            }
            for (meta in diff.metadataUpdatedTracks) {
                byId[meta.trackId] = meta
            }
            for (added in diff.addedTracks) {
                val resolved = added.resolveEntity(applyModifiersToNew)
                byId[resolved.trackId] = resolved
            }
            return byId.values.toList()
        }
    }
}
