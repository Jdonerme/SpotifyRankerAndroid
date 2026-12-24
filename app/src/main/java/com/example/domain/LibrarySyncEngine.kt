package com.example.domain

import com.example.data.api.NormalizedTrack
import com.example.data.api.RateLimitWaitListener
import com.example.data.api.SpotifyApiClient
import com.example.data.api.SpotifyApiException
import com.example.data.api.SpotifyRateLimitException
import com.example.data.db.RankerDao
import com.example.data.db.TrackEloEntity
import com.example.data.mock.OfflineMockDataProvider
import com.example.data.store.AppSettings
import com.example.data.store.CachedPlaylistEntry
import com.example.data.store.EloModifierRule
import com.example.data.store.PlaylistCacheStore
import com.example.data.store.PlaylistConfig
import com.example.data.store.PlaylistSnapshotCache
import com.example.data.store.sanitizePlaylistId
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

data class LibrarySyncTierChange(
    val existing: TrackEloEntity,
    val updated: TrackEloEntity,
    val oldTier: Int,
    val newTier: Int,
)

data class LibrarySyncDiff(
    val addedTracks: List<LibrarySyncAddedTrack>,
    val tierChangedTracks: List<LibrarySyncTierChange>,
    val metadataUpdatedTracks: List<TrackEloEntity>,
    val removedTracks: List<TrackEloEntity>,
    val crossTierDuplicates: List<String> = emptyList(),
    val removalsBlockedReason: String? = null,
    val isSinglePlaylistMode: Boolean = false,
    val usedCachedDataOnly: Boolean = false,
    val modifierRulesEvaluated: Int = 0,
) {
    val visibleChangeCount: Int
        get() = addedTracks.size + tierChangedTracks.size + removedTracks.size

    val hasVisibleChanges: Boolean
        get() = visibleChangeCount > 0

    val hasAnyChanges: Boolean
        get() = hasVisibleChanges || metadataUpdatedTracks.isNotEmpty()
}

data class LibrarySyncApplyResult(
    val addedCount: Int,
    val tierChangedCount: Int,
    val metadataUpdatedCount: Int,
    val removedCount: Int,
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
) {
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
                    playlistId = sanitizePlaylistId(settings.singlePlaylistId),
                    auditRole = PlaylistRole.TIER_1,
                ),
            )
        }
        val activeTiers = settings.tierCount.coerceIn(2, 4)
        return buildList {
            add(TierSlotSpec(1, "Tier 1", clean.tier1Id, PlaylistRole.TIER_1))
            add(TierSlotSpec(2, "Tier 2", clean.tier2Id, PlaylistRole.TIER_2))
            if (activeTiers >= 3) {
                add(TierSlotSpec(3, "Tier 3", clean.tier3Id, PlaylistRole.TIER_3))
            }
            if (activeTiers >= 4 && clean.tier4Id.isNotBlank()) {
                add(TierSlotSpec(4, "Tier 4", clean.tier4Id, PlaylistRole.TIER_4))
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
                        ?: cacheStore.get(cacheStore.playlistKey(spec.playlistId))?.tracks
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

        return computeDiff(
            tierTracksByNumber = tierTracksByNumber,
            existingTracks = existingTracks,
            modifierTracksByRule = modifierTracksByRule,
            isSinglePlaylistMode = settings.isSinglePlaylistMode,
            singlePlaylistSeedStyle = settings.singlePlaylistSeedStyle,
            removalsBlockedReason = null,
            usedCachedDataOnly = true,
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
        var liveCalls = 0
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
                    priorLiveCount = liveCalls,
                    onProgress = onProgress,
                )
                if (!fetch.fromCache) {
                    liveCalls += 1
                    usedLiveAny = true
                }
                tierTracksByNumber[spec.tierNumber] = fetch.tracks
            } catch (err: Exception) {
                failedTiers.add("${spec.label} (${err.message ?: "fetch error"})")
            }
        }

        if (tierTracksByNumber.isEmpty()) {
            val detail = failedTiers.firstOrNull() ?: "No configured Tier playlists could be loaded."
            throw IllegalStateException("Library Sync failed: $detail")
        }

        val removalsBlockedReason = if (failedTiers.isNotEmpty()) {
            "Removals are paused because ${failedTiers.joinToString(", ")} could not be loaded completely. Retry once all Tier playlists load to safely review removals."
        } else {
            null
        }

        // First compute diff without modifiers to see if there are any newly added songs at all.
        // If 0 songs were added, skip fetching modifier playlists entirely (saves Spotify API calls).
        val prelimDiff = computeDiff(
            tierTracksByNumber = tierTracksByNumber,
            existingTracks = existingTracks,
            modifierTracksByRule = emptyList(),
            isSinglePlaylistMode = settings.isSinglePlaylistMode,
            singlePlaylistSeedStyle = settings.singlePlaylistSeedStyle,
            removalsBlockedReason = removalsBlockedReason,
            usedCachedDataOnly = !usedLiveAny,
            nowMs = nowMs,
        )

        val enabledRules = if (!settings.isSinglePlaylistMode && prelimDiff.addedTracks.isNotEmpty()) {
            settings.modifierRules.map { it.sanitized() }.filter { it.playlistId.isNotBlank() }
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
                    priorLiveCount = liveCalls,
                    onProgress = onProgress,
                )
                if (!fetch.fromCache) {
                    liveCalls += 1
                    usedLiveAny = true
                }
                modifierTracksByRule.add(rule to fetch.tracks)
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
            isSinglePlaylistMode = settings.isSinglePlaylistMode,
            singlePlaylistSeedStyle = settings.singlePlaylistSeedStyle,
            removalsBlockedReason = removalsBlockedReason,
            usedCachedDataOnly = !usedLiveAny,
            nowMs = nowMs,
        )
    }

    /**
     * Commits the user-confirmed Library Sync diff in one atomic Room transaction.
     */
    suspend fun applyDiff(
        diff: LibrarySyncDiff,
        selectedRemovalIds: Set<String>,
        applyModifiersToNew: Boolean,
        freezeLocalDb: Boolean,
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

        if (toUpsert.isNotEmpty() || toDelete.isNotEmpty()) {
            rankerDao.applyLibrarySync(
                tracksToUpsert = toUpsert,
                trackIdsToDelete = toDelete,
            )
        }

        return LibrarySyncApplyResult(
            addedCount = addedEntities.size,
            tierChangedCount = movedEntities.size,
            metadataUpdatedCount = diff.metadataUpdatedTracks.size,
            removedCount = toDelete.size,
        )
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
    )

    private suspend fun fetchTracks(
        accessToken: String?,
        playlistId: String,
        auditRole: PlaylistRole?,
        isSinglePlaylist: Boolean,
        settings: AppSettings,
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
        if (settings.cacheModeEnabled) {
            val cached = cacheStore.get(cacheKey)
            if (cached != null) {
                return FetchResult(tracks = cached.tracks, fromCache = true)
            }
        }

        if (accessToken.isNullOrBlank()) {
            val snapshotFallback = snapshotCache.getLatestCached(playlistId)
            if (snapshotFallback != null) {
                return FetchResult(tracks = snapshotFallback.tracks, fromCache = true)
            }
            throw IllegalStateException("Spotify is not connected.")
        }

        if (priorLiveCount > 0) {
            delay(SpotifyApiClient.PAGE_PACE_DELAY_MS)
        }

        val rateListener = RateLimitWaitListener { waitSec, attempt, max ->
            onProgress("Rate limited — waiting ${waitSec}s (retry $attempt/$max)…")
        }

        val meta = apiClient.fetchPlaylistMeta(
            accessToken = accessToken,
            playlistId = playlistId,
            onRateLimitWait = rateListener,
        )

        if (!meta.snapshotId.isNullOrBlank()) {
            val hit = snapshotCache.getIfSnapshotMatches(playlistId, meta.snapshotId)
            if (hit != null) {
                return FetchResult(tracks = hit.tracks, fromCache = true)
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

        if (!meta.snapshotId.isNullOrBlank()) {
            snapshotCache.save(
                playlistId = playlistId,
                snapshotId = meta.snapshotId,
                playlistName = meta.name,
                tracks = paginated.tracks,
            )
        }

        if (settings.cacheModeEnabled) {
            cacheStore.put(
                CachedPlaylistEntry(
                    cacheKey = cacheKey,
                    playlistName = meta.name,
                    tracks = paginated.tracks,
                    pagesFetched = paginated.pagesFetched,
                    cachedAtMs = System.currentTimeMillis(),
                ),
            )
        }

        return FetchResult(tracks = paginated.tracks, fromCache = false)
    }

    companion object {
        private data class DesiredTrack(
            val track: NormalizedTrack,
            val tierNumber: Int,
            val tier1Position: Int?,
            val baseElo: Double,
        )

        /**
         * Pure relink-aware diff computation shared by Live Sync, Post-Audit Sync, and unit tests.
         */
        fun computeDiff(
            tierTracksByNumber: Map<Int, List<NormalizedTrack>>,
            existingTracks: List<TrackEloEntity>,
            modifierTracksByRule: List<Pair<EloModifierRule, List<NormalizedTrack>>> = emptyList(),
            isSinglePlaylistMode: Boolean = false,
            singlePlaylistSeedStyle: String = AppSettings.SEED_STYLE_NEUTRAL_1500,
            removalsBlockedReason: String? = null,
            usedCachedDataOnly: Boolean = false,
            nowMs: Long = System.currentTimeMillis(),
        ): LibrarySyncDiff {
            val desiredById = linkedMapOf<String, DesiredTrack>()
            val linkedToCanonical = mutableMapOf<String, String>()
            val crossTierDuplicates = linkedMapOf<String, String>()

            val sortedTiers = tierTracksByNumber.keys.sorted()
            val useSingleNeutral = isSinglePlaylistMode &&
                singlePlaylistSeedStyle != AppSettings.SEED_STYLE_PLAYLIST_ORDER

            for (tierNum in sortedTiers) {
                val rawList = tierTracksByNumber[tierNum].orEmpty()
                val uniqueInTier = mutableListOf<NormalizedTrack>()
                val seenInTier = mutableSetOf<String>()
                for (track in rawList) {
                    if (seenInTier.add(track.id)) {
                        uniqueInTier.add(track)
                    }
                }

                val totalInTier = uniqueInTier.size
                for ((pos, track) in uniqueInTier.withIndex()) {
                    val existingDesired = desiredById[track.id]
                        ?: track.linkedFromId?.let { linkedToCanonical[it] }?.let { desiredById[it] }
                        ?: linkedToCanonical[track.id]?.let { desiredById[it] }

                    if (existingDesired != null) {
                        crossTierDuplicates.putIfAbsent(
                            existingDesired.track.id,
                            "${track.name} (Tier ${existingDesired.tierNumber} & Tier $tierNum)",
                        )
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

                    desiredById[track.id] = DesiredTrack(
                        track = track,
                        tierNumber = tierNum,
                        tier1Position = if (tierNum == 1) pos else null,
                        baseElo = baseElo,
                    )
                    track.linkedFromId?.let { linkedToCanonical[it] = track.id }
                }
            }

            // Index modifier rules by normalized track IDs (including linkedFromId)
            val ruleTrackIdSets = modifierTracksByRule.map { (rule, tracks) ->
                val idSet = HashSet<String>(tracks.size * 2)
                for (t in tracks) {
                    idSet.add(t.id)
                    t.linkedFromId?.let { idSet.add(it) }
                }
                rule.sanitized() to idSet
            }

            val existingById = existingTracks.associateBy { it.trackId }
            val matchedExistingIds = mutableSetOf<String>()

            val addedTracks = mutableListOf<LibrarySyncAddedTrack>()
            val tierChangedTracks = mutableListOf<LibrarySyncTierChange>()
            val metadataUpdatedTracks = mutableListOf<TrackEloEntity>()

            for (desired in desiredById.values) {
                val track = desired.track
                val matchedExisting = existingById[track.id]
                    ?: track.linkedFromId?.let { existingById[it] }

                val resolvedAlbumName = track.albumName.takeIf { it.isNotBlank() }
                val resolvedAlbumArtist = FavoriteEntityNormalizer.resolveAlbumArtist(track).takeIf { it.isNotBlank() }
                val resolvedArtistsSerialized = FavoriteEntityNormalizer.serializeArtistNames(
                    FavoriteEntityNormalizer.extractCreditedArtists(track),
                )

                if (matchedExisting != null) {
                    matchedExistingIds.add(matchedExisting.trackId)

                    val tierChanged = matchedExisting.currentTier != desired.tierNumber
                    val updated = matchedExisting.copy(
                        uri = track.uri.ifBlank { matchedExisting.uri },
                        title = track.name.ifBlank { matchedExisting.title },
                        artist = track.artists.ifBlank { matchedExisting.artist },
                        albumArtUrl = track.albumImageUrl ?: matchedExisting.albumArtUrl,
                        albumName = resolvedAlbumName ?: matchedExisting.albumName,
                        albumArtist = resolvedAlbumArtist ?: matchedExisting.albumArtist,
                        artistNamesSerialized = resolvedArtistsSerialized ?: matchedExisting.artistNamesSerialized,
                        currentTier = desired.tierNumber,
                        tier1Position = desired.tier1Position,
                        updatedAt = nowMs,
                    )

                    if (tierChanged) {
                        tierChangedTracks.add(
                            LibrarySyncTierChange(
                                existing = matchedExisting,
                                updated = updated,
                                oldTier = matchedExisting.currentTier,
                                newTier = desired.tierNumber,
                            ),
                        )
                    } else {
                        val metadataOrPosChanged =
                            matchedExisting.tier1Position != updated.tier1Position ||
                                matchedExisting.title != updated.title ||
                                matchedExisting.artist != updated.artist ||
                                matchedExisting.albumArtUrl != updated.albumArtUrl ||
                                matchedExisting.albumName != updated.albumName ||
                                matchedExisting.albumArtist != updated.albumArtist ||
                                matchedExisting.artistNamesSerialized != updated.artistNamesSerialized ||
                                matchedExisting.uri != updated.uri
                        if (metadataOrPosChanged) {
                            metadataUpdatedTracks.add(updated)
                        }
                    }
                } else {
                    val (initialRd, initialMatches) = if (isSinglePlaylistMode && useSingleNeutral) {
                        TrackEloEntity.DEFAULT_RATING_DEVIATION to 0
                    } else {
                        EloSeedingEngine.initialMaturityForTier(desired.tierNumber)
                    }

                    var modifierDelta = 0.0
                    val matchedRuleNames = mutableListOf<String>()
                    for ((rule, idSet) in ruleTrackIdSets) {
                        val matchesRule = track.id in idSet ||
                            (track.linkedFromId != null && track.linkedFromId in idSet)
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
                    )

                    val withModifiers = if (modifierDelta != 0.0) {
                        baseEntity.copy(
                            elo = desired.baseElo + modifierDelta,
                            modifierDelta = modifierDelta,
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

            return LibrarySyncDiff(
                addedTracks = addedTracks,
                tierChangedTracks = tierChangedTracks,
                metadataUpdatedTracks = metadataUpdatedTracks,
                removedTracks = removedTracks,
                crossTierDuplicates = crossTierDuplicates.values.toList(),
                removalsBlockedReason = removalsBlockedReason,
                isSinglePlaylistMode = isSinglePlaylistMode,
                usedCachedDataOnly = usedCachedDataOnly,
                modifierRulesEvaluated = ruleTrackIdSets.size,
            )
        }
    }
}
