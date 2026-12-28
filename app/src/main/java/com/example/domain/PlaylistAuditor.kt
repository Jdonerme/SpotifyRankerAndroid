package com.example.domain

import com.example.data.api.NormalizedTrack
import com.example.data.api.SpotifyApiClient
import com.example.data.api.SpotifyApiException
import com.example.data.mock.OfflineMockDataProvider
import com.example.data.store.CachedPlaylistEntry
import com.example.data.store.PlaylistCacheStore
import com.example.data.store.PlaylistConfig
import com.example.data.store.PlaylistSnapshotCache
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay

data class AuditRunOutcome(
    val result: AuditResult?,
    val errorMessage: String?,
    val isTransientNetworkFailure: Boolean = false,
)

/**
 * Full 4-Tier vs. Cumulative & Liked Songs Consistency Auditor:
 * - Supports Phase 1A Offline / Mock Dev Mode (0 Spotify API calls)
 * - Supports Phase 1A `snapshot_id` caching (1 metadata call skips pagination when unchanged)
 * - Optimal sequential fetch order (T1 -> T2 -> C1-2 -> T3 -> C1-3 -> T4 -> Liked Songs)
 * - Live playlist display name formatting: "Role (Playlist Name)"
 * - Track relinking (`linked_from`) identity sets
 * - Partial-audit zero-false-positive evaluation via AuditCompleteness
 * - Seamless Developer Cache Mode reuse + Markdown report builder
 */
class PlaylistAuditor(
    private val apiClient: SpotifyApiClient,
    private val cacheStore: PlaylistCacheStore,
    private val snapshotCache: PlaylistSnapshotCache,
    private val mockDataProvider: OfflineMockDataProvider,
) {
    private data class FetchedSlot(
        val role: PlaylistRole,
        val playlistId: String?,
        val playlistName: String?,
        val tracks: List<NormalizedTrack>,
        val pagesFetched: Int,
        val status: PlaylistFetchStatus,
        val statusNote: String? = null,
    )

    suspend fun runAudit(
        accessToken: String?,
        config: PlaylistConfig,
        tierCount: Int = 4,
        cacheModeEnabled: Boolean,
        mockDevModeEnabled: Boolean = false,
        skipLikedSongsAudit: Boolean = false,
        auditTiersOnly: Boolean = false,
        protectedPlaylistIds: Set<String> = emptySet(),
        onProgress: suspend (AuditProgress) -> Unit,
    ): AuditRunOutcome {
        val rawClean = config.sanitized()
        val clean = if (mockDevModeEnabled) {
            OfflineMockDataProvider.resolveMockPlaylistConfig(rawClean)
        } else {
            rawClean
        }
        val activeTiers = tierCount.coerceIn(2, 4)
        val hasTier3 = activeTiers >= 3
        val hasTier4 = activeTiers >= 4 && clean.tier4Id.isNotBlank()
        val hasCum12 = !auditTiersOnly && activeTiers >= 2 && clean.cumulative12Id.isNotBlank()
        val hasCum13 = !auditTiersOnly && activeTiers >= 3 && clean.cumulative13Id.isNotBlank()
        val effectiveSkipLiked = auditTiersOnly || skipLikedSongsAudit

        data class FetchSpec(
            val role: PlaylistRole,
            val playlistId: String?,
            val isLiked: Boolean = false,
        )

        val specs = buildList {
            add(FetchSpec(PlaylistRole.TIER_1, clean.tier1Id))
            add(FetchSpec(PlaylistRole.TIER_2, clean.tier2Id))
            if (hasCum12) {
                add(FetchSpec(PlaylistRole.CUMULATIVE_12, clean.cumulative12Id))
            }
            if (hasTier3) {
                add(FetchSpec(PlaylistRole.TIER_3, clean.tier3Id))
            }
            if (hasCum13) {
                add(FetchSpec(PlaylistRole.CUMULATIVE_13, clean.cumulative13Id))
            }
            if (hasTier4) {
                add(FetchSpec(PlaylistRole.TIER_4, clean.tier4Id))
            }
            if (!effectiveSkipLiked) {
                add(FetchSpec(PlaylistRole.LIKED_SONGS, null, isLiked = true))
            }
        }

        val totalToFetch = specs.size
        val fetchedSlots = linkedMapOf<PlaylistRole, FetchedSlot>()
        var completedCount = 0
        var livePlaylistCount = 0
        var cachedPlaylistCount = 0
        var failureMessage: String? = null
        var transientNetworkFailure = false

        for (spec in specs) {
            // Phase 1A: Offline / Mock Dev Mode (zero Spotify API calls)
            if (mockDevModeEnabled) {
                val mockData = mockDataProvider.getAuditPlaylist(spec.role)
                delay(65L)
                cachedPlaylistCount += 1
                completedCount += 1
                fetchedSlots[spec.role] = FetchedSlot(
                    role = spec.role,
                    playlistId = spec.playlistId,
                    playlistName = if (spec.isLiked) null else mockData.displayName,
                    tracks = mockData.tracks,
                    pagesFetched = 1,
                    status = PlaylistFetchStatus.COMPLETED_CACHED,
                    statusNote = "mock dev data",
                )
                onProgress(
                    AuditProgress(
                        currentLabel = "${formatRoleLabel(spec.role, mockData.displayName)} (mock)",
                        currentPage = 1,
                        currentTracks = mockData.tracks.size,
                        completedPlaylists = completedCount,
                        totalPlaylists = totalToFetch,
                    ),
                )
                continue
            }

            if (!spec.isLiked && spec.playlistId.isNullOrBlank()) {
                failureMessage = "Missing playlist ID for ${spec.role.displayRole}. Configure it in Settings."
                break
            }

            val cacheKey = if (spec.isLiked) {
                cacheStore.likedKey()
            } else {
                cacheStore.playlistKey(spec.playlistId!!)
            }

            val isTierPlaylist = !spec.isLiked &&
                spec.role != PlaylistRole.CUMULATIVE_12 &&
                spec.role != PlaylistRole.CUMULATIVE_13
            val isProtectedStaged = !spec.isLiked &&
                spec.playlistId != null &&
                spec.playlistId in protectedPlaylistIds
            // Keep staged-dirty playlists strictly local; for unprotected Tier playlists in Cache Mode,
            // run the lightweight snapshot_id check whenever connected so new songs are still detected.
            val useLocalCacheDirectly = isProtectedStaged ||
                (cacheModeEnabled && (!isTierPlaylist || accessToken.isNullOrBlank()))

            val cachedEntry = if (useLocalCacheDirectly) {
                cacheStore.get(cacheKey)
            } else {
                null
            }
            if (cachedEntry != null) {
                cachedPlaylistCount += 1
                completedCount += 1
                val note = if (isProtectedStaged) "staged edits kept local" else "cached"
                fetchedSlots[spec.role] = FetchedSlot(
                    role = spec.role,
                    playlistId = spec.playlistId,
                    playlistName = cachedEntry.playlistName,
                    tracks = cachedEntry.tracks,
                    pagesFetched = cachedEntry.pagesFetched,
                    status = PlaylistFetchStatus.COMPLETED_CACHED,
                    statusNote = note,
                )
                onProgress(
                    AuditProgress(
                        currentLabel = "${spec.role.displayRole} ($note)",
                        currentPage = cachedEntry.pagesFetched,
                        currentTracks = cachedEntry.tracks.size,
                        completedPlaylists = completedCount,
                        totalPlaylists = totalToFetch,
                    ),
                )
                continue
            }

            if (accessToken.isNullOrBlank()) {
                failureMessage = "Spotify is not connected. Sign in under Settings (or enable Offline Mock Dev Mode)."
                break
            }

            if (livePlaylistCount > 0) {
                delay(SpotifyApiClient.PAGE_PACE_DELAY_MS)
            }

            var currentRateNote: String? = null
            val rateListener = com.example.data.api.RateLimitWaitListener { waitSec, attempt, maxRetries ->
                val note = "Rate limited — waiting ${waitSec}s (retry $attempt/$maxRetries)…"
                currentRateNote = note
                onProgress(
                    AuditProgress(
                        currentLabel = "Fetching ${spec.role.displayRole}",
                        currentPage = 0,
                        currentTracks = 0,
                        completedPlaylists = completedCount,
                        totalPlaylists = totalToFetch,
                        rateLimitNote = note,
                    ),
                )
            }

            onProgress(
                AuditProgress(
                    currentLabel = "Checking ${spec.role.displayRole}",
                    currentPage = 0,
                    currentTracks = 0,
                    completedPlaylists = completedCount,
                    totalPlaylists = totalToFetch,
                ),
            )

            try {
                // Phase 1A: Lightweight `fields=name,snapshot_id` check skips pagination when unchanged
                val playlistMeta = if (spec.isLiked) {
                    SpotifyApiClient.PlaylistMeta(name = null, snapshotId = null)
                } else {
                    apiClient.fetchPlaylistMeta(
                        accessToken = accessToken,
                        playlistId = spec.playlistId!!,
                        onRateLimitWait = rateListener,
                    )
                }

                if (!spec.isLiked && !playlistMeta.snapshotId.isNullOrBlank()) {
                    val snapshotHit = snapshotCache.getIfSnapshotMatches(
                        playlistId = spec.playlistId!!,
                        remoteSnapshotId = playlistMeta.snapshotId,
                    )
                    if (snapshotHit != null) {
                        val resolvedName = playlistMeta.name ?: snapshotHit.playlistName
                        if (cacheModeEnabled && cacheStore.get(cacheKey) == null) {
                            cacheStore.put(
                                CachedPlaylistEntry(
                                    cacheKey = cacheKey,
                                    playlistName = resolvedName,
                                    tracks = snapshotHit.tracks,
                                    pagesFetched = 0,
                                    cachedAtMs = snapshotHit.cachedAt,
                                ),
                            )
                        }
                        cachedPlaylistCount += 1
                        completedCount += 1
                        fetchedSlots[spec.role] = FetchedSlot(
                            role = spec.role,
                            playlistId = spec.playlistId,
                            playlistName = resolvedName,
                            tracks = snapshotHit.tracks,
                            pagesFetched = 0,
                            status = PlaylistFetchStatus.COMPLETED_CACHED,
                            statusNote = "snapshot unchanged · 0 pages",
                        )
                        onProgress(
                            AuditProgress(
                                currentLabel = "${formatRoleLabel(spec.role, resolvedName)} (snapshot cached)",
                                currentPage = 0,
                                currentTracks = snapshotHit.tracks.size,
                                completedPlaylists = completedCount,
                                totalPlaylists = totalToFetch,
                            ),
                        )
                        continue
                    }
                }

                val activeLabel = formatRoleLabel(spec.role, playlistMeta.name)
                val paginated = if (spec.isLiked) {
                    apiClient.fetchAllLikedSongs(
                        accessToken = accessToken,
                        onPageProgress = { page, loaded ->
                            onProgress(
                                AuditProgress(
                                    currentLabel = "Fetching $activeLabel",
                                    currentPage = page,
                                    currentTracks = loaded,
                                    completedPlaylists = completedCount,
                                    totalPlaylists = totalToFetch,
                                    rateLimitNote = currentRateNote,
                                ),
                            )
                        },
                        onRateLimitWait = rateListener,
                    )
                } else {
                    apiClient.fetchAllPlaylistTracks(
                        accessToken = accessToken,
                        playlistId = spec.playlistId!!,
                        onPageProgress = { page, loaded ->
                            onProgress(
                                AuditProgress(
                                    currentLabel = "Fetching $activeLabel",
                                    currentPage = page,
                                    currentTracks = loaded,
                                    completedPlaylists = completedCount,
                                    totalPlaylists = totalToFetch,
                                    rateLimitNote = currentRateNote,
                                ),
                            )
                        },
                        onRateLimitWait = rateListener,
                    )
                }

                livePlaylistCount += 1
                completedCount += 1

                if (!spec.isLiked && !playlistMeta.snapshotId.isNullOrBlank()) {
                    snapshotCache.save(
                        playlistId = spec.playlistId!!,
                        snapshotId = playlistMeta.snapshotId,
                        playlistName = playlistMeta.name,
                        tracks = paginated.tracks,
                    )
                }

                if (cacheModeEnabled) {
                    cacheStore.put(
                        CachedPlaylistEntry(
                            cacheKey = cacheKey,
                            playlistName = playlistMeta.name,
                            tracks = paginated.tracks,
                            pagesFetched = paginated.pagesFetched,
                            cachedAtMs = System.currentTimeMillis(),
                        ),
                    )
                }

                fetchedSlots[spec.role] = FetchedSlot(
                    role = spec.role,
                    playlistId = spec.playlistId,
                    playlistName = playlistMeta.name,
                    tracks = paginated.tracks,
                    pagesFetched = paginated.pagesFetched,
                    status = PlaylistFetchStatus.COMPLETED_LIVE,
                )

                onProgress(
                    AuditProgress(
                        currentLabel = activeLabel,
                        currentPage = paginated.pagesFetched,
                        currentTracks = paginated.tracks.size,
                        completedPlaylists = completedCount,
                        totalPlaylists = totalToFetch,
                        rateLimitNote = currentRateNote,
                    ),
                )
            } catch (err: CancellationException) {
                throw err
            } catch (err: SpotifyApiException) {
                val partials = err.partialTracks.orEmpty()
                val partialPages = err.pagesFetched ?: 0
                if (partials.isNotEmpty()) {
                    fetchedSlots[spec.role] = FetchedSlot(
                        role = spec.role,
                        playlistId = spec.playlistId,
                        playlistName = null,
                        tracks = partials,
                        pagesFetched = partialPages,
                        status = PlaylistFetchStatus.PARTIAL,
                        statusNote = "stopped at ${partials.size} tracks",
                    )
                }
                if (SpotifyApiClient.isTransientNetworkError(err)) {
                    transientNetworkFailure = true
                }
                failureMessage = err.message ?: "Spotify error while fetching ${spec.role.displayRole}."
                break
            } catch (err: Exception) {
                if (SpotifyApiClient.isTransientNetworkError(err)) {
                    transientNetworkFailure = true
                }
                failureMessage = err.message ?: "Unexpected error while fetching ${spec.role.displayRole}."
                break
            }
        }

        val hasAnyCompleted = fetchedSlots.values.any {
            it.status == PlaylistFetchStatus.COMPLETED_LIVE || it.status == PlaylistFetchStatus.COMPLETED_CACHED
        }
        if (!hasAnyCompleted) {
            return AuditRunOutcome(
                result = null,
                errorMessage = failureMessage ?: "No playlists could be fetched.",
                isTransientNetworkFailure = transientNetworkFailure,
            )
        }

        val result = evaluateAudit(
            config = clean,
            activeTierCount = activeTiers,
            fetchedSlots = fetchedSlots,
            cachedPlaylistCount = cachedPlaylistCount,
            livePlaylistCount = livePlaylistCount,
            skipLikedSongsAudit = skipLikedSongsAudit,
            auditTiersOnly = auditTiersOnly,
        )
        return AuditRunOutcome(
            result = result,
            errorMessage = failureMessage,
            isTransientNetworkFailure = transientNetworkFailure,
        )
    }

    private fun evaluateAudit(
        config: PlaylistConfig,
        activeTierCount: Int,
        fetchedSlots: Map<PlaylistRole, FetchedSlot>,
        cachedPlaylistCount: Int,
        livePlaylistCount: Int,
        skipLikedSongsAudit: Boolean = false,
        auditTiersOnly: Boolean = false,
    ): AuditResult {
        fun isComplete(role: PlaylistRole): Boolean {
            val s = fetchedSlots[role]?.status
            return s == PlaylistFetchStatus.COMPLETED_LIVE || s == PlaylistFetchStatus.COMPLETED_CACHED
        }

        val tier3Active = activeTierCount >= 3
        val tier4Configured = activeTierCount >= 4 && config.tier4Id.isNotBlank()
        val cum12Configured = activeTierCount >= 2 && config.cumulative12Id.isNotBlank()
        val cum13Configured = activeTierCount >= 3 && config.cumulative13Id.isNotBlank()
        val effectiveSkipLiked = auditTiersOnly || skipLikedSongsAudit
        val completeness = AuditCompleteness(
            activeTierCount = activeTierCount,
            tier1 = isComplete(PlaylistRole.TIER_1),
            tier2 = isComplete(PlaylistRole.TIER_2),
            tier3 = tier3Active && isComplete(PlaylistRole.TIER_3),
            tier4Configured = tier4Configured,
            tier4 = tier4Configured && isComplete(PlaylistRole.TIER_4),
            cumulative12Configured = cum12Configured,
            cumulative12 = !auditTiersOnly && cum12Configured && isComplete(PlaylistRole.CUMULATIVE_12),
            cumulative13Configured = cum13Configured,
            cumulative13 = !auditTiersOnly && cum13Configured && isComplete(PlaylistRole.CUMULATIVE_13),
            cumulativeSkipped = auditTiersOnly,
            likedSongsSkipped = effectiveSkipLiked,
            likedSongs = !effectiveSkipLiked && isComplete(PlaylistRole.LIKED_SONGS),
        )

        val tier1Tracks = fetchedSlots[PlaylistRole.TIER_1]?.tracks.orEmpty()
        val tier2Tracks = fetchedSlots[PlaylistRole.TIER_2]?.tracks.orEmpty()
        val tier3Tracks = if (tier3Active) fetchedSlots[PlaylistRole.TIER_3]?.tracks.orEmpty() else emptyList()
        val tier4Tracks = if (tier4Configured) fetchedSlots[PlaylistRole.TIER_4]?.tracks.orEmpty() else emptyList()
        val cum12Tracks = if (cum12Configured) fetchedSlots[PlaylistRole.CUMULATIVE_12]?.tracks.orEmpty() else emptyList()
        val cum13Tracks = if (cum13Configured) fetchedSlots[PlaylistRole.CUMULATIVE_13]?.tracks.orEmpty() else emptyList()
        val likedTracks = fetchedSlots[PlaylistRole.LIKED_SONGS]?.tracks.orEmpty()

        // Special duplicate rule: when a local file mirrors a non-local Spotify track
        // (matching artist + song title regardless of duration), ignore the local file in audit checks.
        val nonLocalMirrorKeys = VersionDuplicateDetector.collectNonLocalMirrorKeys(
            tier1Tracks + tier2Tracks + tier3Tracks + tier4Tracks + cum12Tracks + cum13Tracks + likedTracks,
        )
        fun List<NormalizedTrack>.withoutIgnoredLocalMirrors(): List<NormalizedTrack> =
            if (nonLocalMirrorKeys.isEmpty()) this
            else filterNot { VersionDuplicateDetector.isIgnoredLocalMirror(it, nonLocalMirrorKeys) }

        val evalTier1Tracks = tier1Tracks.withoutIgnoredLocalMirrors()
        val evalTier2Tracks = tier2Tracks.withoutIgnoredLocalMirrors()
        val evalTier3Tracks = tier3Tracks.withoutIgnoredLocalMirrors()
        val evalTier4Tracks = tier4Tracks.withoutIgnoredLocalMirrors()
        val evalCum12Tracks = cum12Tracks.withoutIgnoredLocalMirrors()
        val evalCum13Tracks = cum13Tracks.withoutIgnoredLocalMirrors()

        val labelFor: (PlaylistRole) -> String = { role ->
            formatRoleLabel(role, fetchedSlots[role]?.playlistName)
        }

        val tier1Opt = TierOption(PlaylistRole.TIER_1.key, labelFor(PlaylistRole.TIER_1), config.tier1Id)
        val tier2Opt = TierOption(PlaylistRole.TIER_2.key, labelFor(PlaylistRole.TIER_2), config.tier2Id)
        val tier3Opt = if (tier3Active && config.tier3Id.isNotBlank()) {
            TierOption(PlaylistRole.TIER_3.key, labelFor(PlaylistRole.TIER_3), config.tier3Id)
        } else {
            null
        }
        val tier4Opt = if (tier4Configured) {
            TierOption(PlaylistRole.TIER_4.key, labelFor(PlaylistRole.TIER_4), config.tier4Id)
        } else {
            null
        }

        val tier1Ids = buildIdentitySet(evalTier1Tracks)
        val tier2Ids = buildIdentitySet(evalTier2Tracks)
        val tier3Ids = buildIdentitySet(evalTier3Tracks)
        val tier4Ids = buildIdentitySet(evalTier4Tracks)
        val cum12Ids = buildIdentitySet(evalCum12Tracks)
        val cum13Ids = buildIdentitySet(evalCum13Tracks)
        val likedIds = buildIdentitySet(likedTracks)

        val completedChecks = mutableListOf<String>()
        val missingList = mutableListOf<MissingTrackDiscrepancy>()
        val extraList = mutableListOf<ExtraTrackDiscrepancy>()

        // Missing from Cumulative 1-2 (only if cumulative12 completed)
        if (completeness.cumulative12) {
            val sourceMap = linkedMapOf<String, Pair<NormalizedTrack, MutableList<TierOption>>>()
            collectIntoSourceOptionMap(sourceMap, evalTier1Tracks, tier1Opt)
            collectIntoSourceOptionMap(sourceMap, evalTier2Tracks, tier2Opt)
            for ((trackId, pair) in sourceMap) {
                val (track, sourceOpts) = pair
                if (!matchesSet(track, cum12Ids)) {
                    missingList.add(
                        MissingTrackDiscrepancy(
                            id = "missing:cum12:$trackId",
                            track = track,
                            sourceTiers = sourceOpts.map { it.label },
                            targetRoleKey = PlaylistRole.CUMULATIVE_12.key,
                            targetLabel = labelFor(PlaylistRole.CUMULATIVE_12),
                            targetPlaylistId = config.cumulative12Id,
                            sourceTierOptions = sourceOpts,
                            demoteTargetTier = tier3Opt,
                        ),
                    )
                }
            }
            if (completeness.tier1 && completeness.tier2) {
                completedChecks.add("Missing from ${PlaylistRole.CUMULATIVE_12.displayRole}")
            }
        }

        // Extra in Cumulative 1-2 (only if BOTH tier1 and tier2 completed)
        if (completeness.tier1 && completeness.tier2 && evalCum12Tracks.isNotEmpty()) {
            val union12 = tier1Ids + tier2Ids
            val seenExtra = mutableSetOf<String>()
            for (track in evalCum12Tracks) {
                if (!matchesSet(track, union12) && seenExtra.add(track.id)) {
                    val existingLowerTiers = buildList {
                        if (tier3Opt != null && matchesSet(track, tier3Ids)) add(tier3Opt)
                        if (tier4Opt != null && matchesSet(track, tier4Ids)) add(tier4Opt)
                    }
                    extraList.add(
                        ExtraTrackDiscrepancy(
                            id = "extra:cum12:${track.id}",
                            track = track,
                            cumulativeRoleKey = PlaylistRole.CUMULATIVE_12.key,
                            cumulativeLabel = labelFor(PlaylistRole.CUMULATIVE_12),
                            cumulativePlaylistId = config.cumulative12Id,
                            eligibleTiers = listOf(tier1Opt, tier2Opt),
                            existingOtherTiers = existingLowerTiers,
                        ),
                    )
                }
            }
            if (completeness.cumulative12) {
                completedChecks.add("Extra in ${PlaylistRole.CUMULATIVE_12.displayRole}")
            }
        }

        // Missing from Cumulative 1-3 (only if cumulative13 configured & completed)
        if (completeness.cumulative13 && tier3Opt != null) {
            val sourceMap = linkedMapOf<String, Pair<NormalizedTrack, MutableList<TierOption>>>()
            collectIntoSourceOptionMap(sourceMap, evalTier1Tracks, tier1Opt)
            collectIntoSourceOptionMap(sourceMap, evalTier2Tracks, tier2Opt)
            collectIntoSourceOptionMap(sourceMap, evalTier3Tracks, tier3Opt)
            for ((trackId, pair) in sourceMap) {
                val (track, sourceOpts) = pair
                if (!matchesSet(track, cum13Ids)) {
                    missingList.add(
                        MissingTrackDiscrepancy(
                            id = "missing:cum13:$trackId",
                            track = track,
                            sourceTiers = sourceOpts.map { it.label },
                            targetRoleKey = PlaylistRole.CUMULATIVE_13.key,
                            targetLabel = labelFor(PlaylistRole.CUMULATIVE_13),
                            targetPlaylistId = config.cumulative13Id,
                            sourceTierOptions = sourceOpts,
                            demoteTargetTier = tier4Opt,
                        ),
                    )
                }
            }
            if (completeness.tier1 && completeness.tier2 && completeness.tier3) {
                completedChecks.add("Missing from ${PlaylistRole.CUMULATIVE_13.displayRole}")
            }
        }

        // Extra in Cumulative 1-3 (only if tier1, tier2, and tier3 all completed)
        if (completeness.tier1 && completeness.tier2 && completeness.tier3 && tier3Opt != null && evalCum13Tracks.isNotEmpty()) {
            val union13 = tier1Ids + tier2Ids + tier3Ids
            val seenExtra = mutableSetOf<String>()
            for (track in evalCum13Tracks) {
                if (!matchesSet(track, union13) && seenExtra.add(track.id)) {
                    val existingLowerTiers = buildList {
                        if (tier4Opt != null && matchesSet(track, tier4Ids)) add(tier4Opt)
                    }
                    extraList.add(
                        ExtraTrackDiscrepancy(
                            id = "extra:cum13:${track.id}",
                            track = track,
                            cumulativeRoleKey = PlaylistRole.CUMULATIVE_13.key,
                            cumulativeLabel = labelFor(PlaylistRole.CUMULATIVE_13),
                            cumulativePlaylistId = config.cumulative13Id,
                            eligibleTiers = listOf(tier1Opt, tier2Opt, tier3Opt),
                            existingOtherTiers = existingLowerTiers,
                        ),
                    )
                }
            }
            if (completeness.cumulative13) {
                completedChecks.add("Extra in ${PlaylistRole.CUMULATIVE_13.displayRole}")
            }
        }

        // Missing from Liked Songs (only if likedSongs completed; never flags extra)
        if (completeness.likedSongs) {
            val sourceMap = linkedMapOf<String, Pair<NormalizedTrack, MutableList<TierOption>>>()
            collectIntoSourceOptionMap(sourceMap, evalTier1Tracks, tier1Opt)
            collectIntoSourceOptionMap(sourceMap, evalTier2Tracks, tier2Opt)
            if (tier3Opt != null) {
                collectIntoSourceOptionMap(sourceMap, evalTier3Tracks, tier3Opt)
            }
            if (tier4Opt != null) {
                collectIntoSourceOptionMap(sourceMap, evalTier4Tracks, tier4Opt)
            }
            for ((trackId, pair) in sourceMap) {
                val (track, sourceOpts) = pair
                if (!matchesSet(track, likedIds)) {
                    missingList.add(
                        MissingTrackDiscrepancy(
                            id = "missing:liked:$trackId",
                            track = track,
                            sourceTiers = sourceOpts.map { it.label },
                            targetRoleKey = PlaylistRole.LIKED_SONGS.key,
                            targetLabel = PlaylistRole.LIKED_SONGS.displayRole,
                            targetPlaylistId = null,
                            sourceTierOptions = sourceOpts,
                            demoteTargetTier = null,
                        ),
                    )
                }
            }
            completedChecks.add("Missing from Liked Songs")
        }

        // Exact Duplicates Across Tiers & Same-Recording Version Duplicates (>= 2 tiers with data)
        val tierBuckets = buildList {
            if (evalTier1Tracks.isNotEmpty()) add(tier1Opt to evalTier1Tracks)
            if (evalTier2Tracks.isNotEmpty()) add(tier2Opt to evalTier2Tracks)
            if (tier3Opt != null && evalTier3Tracks.isNotEmpty()) add(tier3Opt to evalTier3Tracks)
            if (tier4Opt != null && evalTier4Tracks.isNotEmpty()) add(tier4Opt to evalTier4Tracks)
        }

        val duplicatesList = mutableListOf<DuplicateTrackDiscrepancy>()
        val versionGroups = mutableListOf<VersionDuplicateGroup>()
        if (tierBuckets.size >= 2) {
            val byTrackId = linkedMapOf<String, Pair<NormalizedTrack, MutableList<TierOption>>>()
            val allTierEntries = mutableListOf<VersionDuplicateDetector.TierTrackEntry>()

            for ((tierOpt, tracks) in tierBuckets) {
                val seenInThisTier = mutableSetOf<String>()
                for (track in tracks) {
                    allTierEntries.add(VersionDuplicateDetector.TierTrackEntry(tierOpt, track))
                    if (seenInThisTier.add(track.id)) {
                        val existing = byTrackId[track.id]
                        if (existing == null) {
                            byTrackId[track.id] = track to mutableListOf(tierOpt)
                        } else if (existing.second.none { it.key == tierOpt.key }) {
                            existing.second.add(tierOpt)
                        }
                    }
                }
            }

            for ((trackId, pair) in byTrackId) {
                if (pair.second.size >= 2) {
                    duplicatesList.add(
                        DuplicateTrackDiscrepancy(
                            id = "dup:$trackId",
                            track = pair.first,
                            tiers = pair.second.toList(),
                        ),
                    )
                }
            }

            versionGroups.addAll(VersionDuplicateDetector.detect(allTierEntries))
            completedChecks.add("Cross-tier duplicates & version matches")
        }

        // Build active manifest for configured N-tier hierarchy
        val orderedManifestRoles = buildList {
            add(PlaylistRole.TIER_1 to config.tier1Id)
            add(PlaylistRole.TIER_2 to config.tier2Id)
            if (tier3Active) add(PlaylistRole.TIER_3 to config.tier3Id)
            if (activeTierCount >= 4) add(PlaylistRole.TIER_4 to config.tier4Id)
            if (cum12Configured) add(PlaylistRole.CUMULATIVE_12 to config.cumulative12Id)
            if (cum13Configured) add(PlaylistRole.CUMULATIVE_13 to config.cumulative13Id)
            add(PlaylistRole.LIKED_SONGS to null)
        }

        val incompleteNames = mutableListOf<String>()
        val manifest = orderedManifestRoles.map { (role, id) ->
            val slot = fetchedSlots[role]
            when {
                role == PlaylistRole.TIER_4 && !tier4Configured -> PlaylistManifestEntry(
                    roleKey = role.key,
                    roleName = role.displayRole,
                    displayLabel = role.displayRole,
                    ruleSummary = role.ruleSummary,
                    playlistId = null,
                    trackCount = 0,
                    pagesFetched = 0,
                    status = PlaylistFetchStatus.SKIPPED_UNCONFIGURED,
                    statusNote = "skipped",
                )
                (role == PlaylistRole.CUMULATIVE_12 || role == PlaylistRole.CUMULATIVE_13) && auditTiersOnly -> PlaylistManifestEntry(
                    roleKey = role.key,
                    roleName = role.displayRole,
                    displayLabel = role.displayRole,
                    ruleSummary = role.ruleSummary,
                    playlistId = id?.takeIf { it.isNotBlank() },
                    trackCount = 0,
                    pagesFetched = 0,
                    status = PlaylistFetchStatus.SKIPPED_UNCONFIGURED,
                    statusNote = "skipped (Tier-only)",
                )
                role == PlaylistRole.LIKED_SONGS && effectiveSkipLiked -> PlaylistManifestEntry(
                    roleKey = role.key,
                    roleName = role.displayRole,
                    displayLabel = role.displayRole,
                    ruleSummary = role.ruleSummary,
                    playlistId = null,
                    trackCount = 0,
                    pagesFetched = 0,
                    status = PlaylistFetchStatus.SKIPPED_UNCONFIGURED,
                    statusNote = if (auditTiersOnly) "skipped (Tier-only)" else "skipped in settings",
                )
                slot != null -> {
                    if (slot.status == PlaylistFetchStatus.PARTIAL) {
                        incompleteNames.add("${role.displayRole} (${slot.statusNote ?: "partial"})")
                    }
                    PlaylistManifestEntry(
                        roleKey = role.key,
                        roleName = role.displayRole,
                        displayLabel = formatRoleLabel(role, slot.playlistName),
                        ruleSummary = role.ruleSummary,
                        playlistId = slot.playlistId,
                        trackCount = slot.tracks.size,
                        pagesFetched = slot.pagesFetched,
                        status = slot.status,
                        statusNote = slot.statusNote,
                    )
                }
                else -> {
                    incompleteNames.add("${role.displayRole} (not fetched)")
                    PlaylistManifestEntry(
                        roleKey = role.key,
                        roleName = role.displayRole,
                        displayLabel = role.displayRole,
                        ruleSummary = role.ruleSummary,
                        playlistId = id?.takeIf { it.isNotBlank() },
                        trackCount = 0,
                        pagesFetched = 0,
                        status = PlaylistFetchStatus.NOT_FETCHED,
                        statusNote = "not fetched",
                    )
                }
            }
        }

        return AuditResult(
            auditedAtMs = System.currentTimeMillis(),
            isPartial = !completeness.isFullAudit,
            completeness = completeness,
            completedChecks = completedChecks,
            incompletePlaylists = incompleteNames,
            cachedPlaylistCount = cachedPlaylistCount,
            livePlaylistCount = livePlaylistCount,
            manifest = manifest,
            missingFromCumulative = missingList,
            extraInCumulative = extraList,
            duplicateAcrossTiers = duplicatesList,
            versionDuplicates = versionGroups,
        )
    }

    private fun buildIdentitySet(tracks: List<NormalizedTrack>): Set<String> {
        val ids = HashSet<String>(tracks.size * 2)
        for (track in tracks) {
            ids.add(track.id)
            track.linkedFromId?.let { ids.add(it) }
        }
        return ids
    }

    private fun matchesSet(track: NormalizedTrack, idSet: Set<String>): Boolean {
        if (track.id in idSet) return true
        val linked = track.linkedFromId
        return linked != null && linked in idSet
    }

    private fun collectIntoSourceOptionMap(
        target: MutableMap<String, Pair<NormalizedTrack, MutableList<TierOption>>>,
        tracks: List<NormalizedTrack>,
        tierOption: TierOption,
    ) {
        for (track in tracks) {
            val existing = target[track.id]
            if (existing == null) {
                target[track.id] = track to mutableListOf(tierOption)
            } else if (existing.second.none { it.key == tierOption.key }) {
                existing.second.add(tierOption)
            }
        }
    }

    companion object {
        fun formatRoleLabel(role: PlaylistRole, playlistName: String?): String {
            val clean = playlistName?.trim().orEmpty()
            if (clean.isEmpty() || clean.equals(role.displayRole, ignoreCase = true)) {
                return role.displayRole
            }
            return "${role.displayRole} ($clean)"
        }

        /**
         * Resolves source tier options for a Missing track discrepancy, falling back to
         * manifest + configured PlaylistConfig when viewing an older cached AuditResult.
         */
        fun resolveSourceTierOptions(
            item: MissingTrackDiscrepancy,
            manifest: List<PlaylistManifestEntry>,
            config: PlaylistConfig,
            activeTierCount: Int,
        ): List<TierOption> {
            if (item.sourceTierOptions.isNotEmpty()) return item.sourceTierOptions
            val clean = config.sanitized()
            val manifestByKey = manifest.associateBy { it.roleKey }
            val candidates = buildList {
                if (clean.tier1Id.isNotBlank()) {
                    add(TierOption(PlaylistRole.TIER_1.key, manifestByKey[PlaylistRole.TIER_1.key]?.displayLabel ?: PlaylistRole.TIER_1.displayRole, clean.tier1Id))
                }
                if (activeTierCount >= 2 && clean.tier2Id.isNotBlank()) {
                    add(TierOption(PlaylistRole.TIER_2.key, manifestByKey[PlaylistRole.TIER_2.key]?.displayLabel ?: PlaylistRole.TIER_2.displayRole, clean.tier2Id))
                }
                if (activeTierCount >= 3 && clean.tier3Id.isNotBlank()) {
                    add(TierOption(PlaylistRole.TIER_3.key, manifestByKey[PlaylistRole.TIER_3.key]?.displayLabel ?: PlaylistRole.TIER_3.displayRole, clean.tier3Id))
                }
                if (activeTierCount >= 4 && clean.tier4Id.isNotBlank()) {
                    add(TierOption(PlaylistRole.TIER_4.key, manifestByKey[PlaylistRole.TIER_4.key]?.displayLabel ?: PlaylistRole.TIER_4.displayRole, clean.tier4Id))
                }
            }
            return candidates.filter { opt ->
                val rolePrefix = opt.label.substringBefore(" (").trim()
                item.sourceTiers.any { src ->
                    src.equals(opt.label, ignoreCase = true) || src.startsWith(rolePrefix, ignoreCase = true)
                }
            }
        }

        /**
         * Resolves the downward demote target tier for a Missing track discrepancy
         * (e.g. Tier 3 for Missing from Cum 1-2, Tier 4 for Missing from Cum 1-3 when configured),
         * falling back to manifest + PlaylistConfig for older cached AuditResults.
         */
        fun resolveDemoteTargetTier(
            item: MissingTrackDiscrepancy,
            manifest: List<PlaylistManifestEntry>,
            config: PlaylistConfig,
            activeTierCount: Int,
            resolvedSources: List<TierOption> = resolveSourceTierOptions(item, manifest, config, activeTierCount),
        ): TierOption? {
            val clean = config.sanitized()
            val manifestByKey = manifest.associateBy { it.roleKey }
            val candidate = item.demoteTargetTier ?: when (item.targetRoleKey) {
                PlaylistRole.CUMULATIVE_12.key -> {
                    if (activeTierCount >= 3 && clean.tier3Id.isNotBlank()) {
                        TierOption(
                            key = PlaylistRole.TIER_3.key,
                            label = manifestByKey[PlaylistRole.TIER_3.key]?.displayLabel ?: PlaylistRole.TIER_3.displayRole,
                            playlistId = clean.tier3Id,
                        )
                    } else null
                }
                PlaylistRole.CUMULATIVE_13.key -> {
                    if (activeTierCount >= 4 && clean.tier4Id.isNotBlank()) {
                        TierOption(
                            key = PlaylistRole.TIER_4.key,
                            label = manifestByKey[PlaylistRole.TIER_4.key]?.displayLabel ?: PlaylistRole.TIER_4.displayRole,
                            playlistId = clean.tier4Id,
                        )
                    } else null
                }
                else -> null
            } ?: return null

            return candidate.takeIf { target ->
                target.playlistId.isNotBlank() && resolvedSources.any { it.key != target.key }
            }
        }

        fun buildMarkdownReport(result: AuditResult): String {
            val dateStr = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault())
                .format(Date(result.auditedAtMs))
            return buildString {
                appendLine("# Spotify Ranker — Playlist Audit Report")
                appendLine()
                appendLine("- **Audited:** $dateStr")
                val statusText = when {
                    result.completeness.isTierOnlyAudit && result.incompletePlaylists.isEmpty() ->
                        "Tier-Only Audit (Cumulative & Liked skipped)"
                    result.isPartial -> "Partial Audit"
                    else -> "Full Audit"
                }
                appendLine("- **Status:** $statusText")
                appendLine(
                    "- **Summary:** ${result.missingFromCumulative.size} Missing · " +
                        "${result.extraInCumulative.size} Extra · " +
                        "${result.duplicateAcrossTiers.size} Exact Duplicates · " +
                        "${result.versionDuplicates.size} Same-Recording Version Matches",
                )
                appendLine()

                if (result.missingFromCumulative.isNotEmpty()) {
                    appendLine("## Missing from Cumulative / Liked Songs (${result.missingFromCumulative.size})")
                    for (item in result.missingFromCumulative) {
                        appendLine(
                            "- **${item.track.name}** — ${item.track.artists} " +
                                "(in ${item.sourceTiers.joinToString(", ")}; missing from ${item.targetLabel})",
                        )
                    }
                    appendLine()
                }

                if (result.extraInCumulative.isNotEmpty()) {
                    appendLine("## Extra in Cumulative Playlists (${result.extraInCumulative.size})")
                    for (item in result.extraInCumulative) {
                        val lowerTierInfo = if (item.existingOtherTiers.isNotEmpty()) {
                            "; currently in ${item.existingOtherTiers.joinToString(", ") { it.label }}"
                        } else {
                            "; not in any source tier"
                        }
                        appendLine("- **${item.track.name}** — ${item.track.artists} (in ${item.cumulativeLabel}$lowerTierInfo)")
                    }
                    appendLine()
                }

                if (result.duplicateAcrossTiers.isNotEmpty()) {
                    appendLine("## Exact Duplicates Across Tiers (${result.duplicateAcrossTiers.size})")
                    for (item in result.duplicateAcrossTiers) {
                        appendLine(
                            "- **${item.track.name}** — ${item.track.artists} " +
                                "(in ${item.tiers.joinToString(", ") { it.label }})",
                        )
                    }
                    appendLine()
                }

                if (result.versionDuplicates.isNotEmpty()) {
                    appendLine("## Same-Recording Version Duplicates (${result.versionDuplicates.size})")
                    for (group in result.versionDuplicates) {
                        appendLine("- **${group.primaryTitle}** — ${group.primaryArtist} (${group.reasonLabel})")
                        for (occ in group.occurrences) {
                            val source = if (occ.track.isLocal) "Local file" else occ.track.albumName.ifBlank { "Spotify" }
                            appendLine("  - ${occ.tier.label} · $source")
                        }
                    }
                }
            }.trimEnd()
        }
    }
}
