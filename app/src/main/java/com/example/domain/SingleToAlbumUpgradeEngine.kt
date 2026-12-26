package com.example.domain

import com.example.data.api.NormalizedTrack
import com.example.data.api.SpotifyApiClient
import com.example.data.db.RankerDao
import com.example.data.db.TrackEloEntity
import com.example.data.store.AlbumUpgradeStore
import com.example.data.store.AppSettings
import com.example.data.store.PlaylistCacheStore
import com.example.data.store.PlaylistSnapshotCache
import com.example.data.store.SingleToAlbumCandidate
import com.example.data.store.SingleToAlbumMatchBasis
import java.util.Locale
import kotlin.coroutines.coroutineContext
import kotlin.math.abs
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

data class AlbumUpgradeScanProgress(
    val phaseLabel: String = "",
    val scannedSingles: Int = 0,
    val totalSingles: Int = 0,
    val foundCount: Int = 0,
    val apiCallsMade: Int = 0,
    val rateLimitNote: String? = null,
)

data class AlbumUpgradeScanSummary(
    val backfilledTracks: Int,
    val localMatchesFound: Int,
    val remoteMatchesFound: Int,
    val totalCandidates: Int,
    val scannedSingles: Int,
    val skippedAlreadyChecked: Int,
    val apiCallsMade: Int,
    val resolvedAlbumsUpdatedInDb: Int,
    val diagnostics: List<String> = emptyList(),
)

data class AlbumUpgradeGroup(
    val canonicalKey: String,
    val albumName: String,
    val albumArtist: String,
    val albumArtUrl: String?,
    val albumTotalTracks: Int?,
    val candidates: List<SingleToAlbumCandidate>,
) {
    val activeCandidates: List<SingleToAlbumCandidate>
        get() = candidates.filterNot { it.isDismissed }

    val uniqueSingleCount: Int
        get() = activeCandidates.map { it.singleTrack.id }.distinct().size
}

/**
 * Discovers full studio album equivalents for tracks saved as singles (and waterfall pre-release
 * containers) using:
 * 1. 0-API local metadata backfill from cached playlist snapshots into `track_elo` (and merging
 *    DB metadata back onto older cached snapshots).
 * 2. 0-API local pass against studio album tracks already present in cached playlists.
 * 3. On-demand paced Spotify `GET /v1/search?limit=10` pass (ISRC first, then punctuation-safe
 *    structured/unstructured title + artist fallback queries with duration ±5s verification),
 *    strictly filtering out compilations, singles, and live/remix/acoustic mismatches.
 *
 * Positive matches non-destructively populate `resolvedAlbum*` on `track_elo` so Favorite
 * Albums grouping works immediately even before a user commits playlist swaps.
 */
class SingleToAlbumUpgradeEngine(
    private val apiClient: SpotifyApiClient,
    private val cacheStore: PlaylistCacheStore,
    private val snapshotCache: PlaylistSnapshotCache,
    private val rankerDao: RankerDao,
    private val albumUpgradeStore: AlbumUpgradeStore,
) {
    data class TierTrackEntry(
        val tierKey: String,
        val tierLabel: String,
        val tierPlaylistId: String?,
        val track: NormalizedTrack,
    )

    private data class RemoteSearchOutcome(
        val match: Pair<NormalizedTrack, SingleToAlbumMatchBasis>?,
        val traceSummary: String,
        val discoveredStudioTracks: List<NormalizedTrack> = emptyList(),
    )

    suspend fun runScan(
        accessToken: String?,
        settings: AppSettings,
        forceRescan: Boolean,
        onProgress: (AlbumUpgradeScanProgress) -> Unit = {},
    ): AlbumUpgradeScanSummary {
        onProgress(AlbumUpgradeScanProgress(phaseLabel = "Loading cached playlists…"))

        val diagnostics = mutableListOf<String>()
        val rawTierEntries = loadConfiguredTierEntries(settings)
        val snapshotPool = loadAllSnapshotTracks(rawTierEntries)
        val dbTracks = rankerDao.getAllTracksOnce()

        // Step 1: Backfill track_elo metadata from cached snapshots (0 API calls)
        val backfilled = backfillTrackMetadataFromSnapshots(dbTracks, snapshotPool)
        if (backfilled.isNotEmpty()) {
            rankerDao.upsertTracks(backfilled)
        }
        val refreshedDbTracks = if (backfilled.isNotEmpty()) {
            val byId = dbTracks.associateByTo(LinkedHashMap()) { it.trackId }
            backfilled.forEach { byId[it.trackId] = it }
            byId.values.toList()
        } else {
            dbTracks
        }
        val dbTrackById = refreshedDbTracks.associateBy { it.trackId }

        // Merge richer DB metadata (albumType, albumTotalTracks, isrc, durationMs) back onto
        // cached playlist entries so pre-existing playlist caches never hide singles.
        val tierEntries = rawTierEntries.map { entry ->
            val dbRow = dbTrackById[entry.track.id]
            if (dbRow == null) {
                entry
            } else {
                val merged = mergeTrackWithDbMetadata(entry.track, dbRow)
                if (merged === entry.track) entry else entry.copy(track = merged)
            }
        }

        // Build playlist membership index for duplicate-in-same-playlist protection
        val trackIdsByTierKey = tierEntries.groupBy(
            keySelector = { it.tierKey },
            valueTransform = { it.track.id },
        ).mapValues { it.value.toSet() }

        // Build candidate pool from known studio album tracks in snapshots + DB
        val localStudioPool = buildLocalStudioPool(snapshotPool, refreshedDbTracks)
        val preferredAlbumKeys = localStudioPool
            .mapNotNull { FavoriteEntityNormalizer.canonicalAlbumKeyForTrack(it) }
            .toSet()

        // Identify single & waterfall-release occurrences across configured playlists (fallback to track_elo if no playlists cached)
        val allSourceEntries = if (tierEntries.isNotEmpty()) {
            tierEntries
        } else {
            refreshedDbTracks.map { entity ->
                TierTrackEntry(
                    tierKey = "tier${entity.currentTier}",
                    tierLabel = "Tier ${entity.currentTier}",
                    tierPlaylistId = tierPlaylistIdForNumber(entity.currentTier, settings),
                    track = entity.toNormalizedTrack(),
                )
            }
        }
        val blankAlbumTypeCount = allSourceEntries.count { it.track.albumType.isBlank() }
        val effectiveOccurrences = allSourceEntries.filter { entry ->
            isCandidateSingleOrWaterfall(entry.track)
        }

        val uniqueSourceCount = allSourceEntries.map { it.track.id }.distinct().size
        val uniqueCandidateSingleCount = effectiveOccurrences.map { it.track.id }.distinct().size
        diagnostics.add(
            "Source: $uniqueSourceCount unique tracks (${if (tierEntries.isNotEmpty()) "cached playlists" else "track_elo fallback"}), " +
                "$blankAlbumTypeCount missing albumType, ${localStudioPool.size} local studio tracks, " +
                "$uniqueCandidateSingleCount single/waterfall candidates" +
                if (forceRescan) " [FORCE RESCAN]" else " [INCREMENTAL]",
        )
        if (blankAlbumTypeCount > 0 && blankAlbumTypeCount == allSourceEntries.size) {
            diagnostics.add(
                "Tip: Cached playlists have blank albumType (saved before albumType tracking). Run a fresh Audit or clear Developer Cache to refresh album_type.",
            )
        }

        // Step 2: 0-API local pass
        onProgress(
            AlbumUpgradeScanProgress(
                phaseLabel = "Checking local library for album versions…",
                totalSingles = uniqueCandidateSingleCount,
            ),
        )
        val localCandidates = findUpgradesLocalPass(
            singleOccurrences = effectiveOccurrences,
            studioAlbumPool = localStudioPool,
            trackIdsByTierKey = trackIdsByTierKey,
            preferredAlbumKeys = preferredAlbumKeys,
        )
        val localMatchedSingleIds = localCandidates.map { it.singleTrack.id }.toSet()
        for (c in localCandidates.distinctBy { it.singleTrack.id }.take(25)) {
            diagnostics.add(
                "✓ [LOCAL] \"${c.singleTrack.name}\" (${formatTrackMeta(c.singleTrack)}) -> " +
                    "\"${c.albumTrack.albumName}\" (${c.albumTrack.albumTotalTracks ?: "?"} trk, ${c.matchBasis.name})",
            )
        }

        if (forceRescan) {
            // Keep already-matched and dismissed singles cached; only clear previously-unmatched singles
            albumUpgradeStore.clearUnmatchedChecked()
            rankerDao.clearUnmatchedAlbumUpgradeChecked()
        }
        val cacheState = albumUpgradeStore.state.value
        val storeCheckedIds = cacheState.checkedSingleIds.toSet()
        val dbCheckedIds = refreshedDbTracks
            .asSequence()
            .filter { it.albumUpgradeCheckedAt != null || !it.resolvedAlbumId.isNullOrBlank() }
            .map { it.trackId }
            .toSet()
        val alreadyCheckedIds = if (forceRescan) {
            // Even on Re-check Unmatched, skip singles that already matched a studio album or were dismissed
            (cacheState.candidates.map { it.singleTrack.id } +
                cacheState.dismissedSingleIds +
                refreshedDbTracks.asSequence().filter { !it.resolvedAlbumId.isNullOrBlank() }.map { it.trackId }).toSet()
        } else {
            storeCheckedIds + dbCheckedIds
        }
        val existingCandidateSingleIds = cacheState.candidates.map { it.singleTrack.id }.toSet()

        // One-time back-sync: if AlbumUpgradeStore already had checked IDs from prior runs, mirror
        // them into Room DB (`track_elo.albumUpgradeCheckedAt`) so they survive cache clears.
        val missingInDbChecked = storeCheckedIds.filter { id ->
            val row = dbTrackById[id]
            row != null && row.albumUpgradeCheckedAt == null
        }
        if (!forceRescan && missingInDbChecked.isNotEmpty()) {
            rankerDao.markAlbumUpgradeChecked(
                trackIds = missingInDbChecked,
                checkedAt = cacheState.lastScanAtMs ?: System.currentTimeMillis(),
            )
        }

        // Group unmatched singles by trackId so we spend at most 1 search round per unique single track,
        // and sort by primary artist so sibling singles from the same album immediately hit the
        // discovered album pool with 0 extra API calls.
        val occurrencesBySingleId = effectiveOccurrences.groupBy { it.track.id }
        val unmatchedSingleIds = occurrencesBySingleId.keys.filter { singleId ->
            singleId !in localMatchedSingleIds
        }

        val singlesToScanRemotely = unmatchedSingleIds
            .filter { singleId ->
                singleId !in alreadyCheckedIds && singleId !in existingCandidateSingleIds
            }
            .sortedBy { singleId ->
                val rep = occurrencesBySingleId[singleId]?.firstOrNull()?.track
                rep?.let { VersionDuplicateDetector.normalizePrimaryArtist(it.artists) }.orEmpty()
            }
        val skippedCount = unmatchedSingleIds.size - singlesToScanRemotely.size
        diagnostics.add(
            "Remote queue: ${singlesToScanRemotely.size} to scan, $skippedCount skipped (DB/store cached), " +
                "${localMatchedSingleIds.size} matched locally, token=${if (accessToken.isNullOrBlank()) "NONE" else "OK"}",
        )

        // Retain existing cached remote candidates (always preserved for already-matched singles)
        val retainedRemoteCandidates = cacheState.candidates.filter { it.singleTrack.id !in localMatchedSingleIds }

        val allCandidatesById = LinkedHashMap<String, SingleToAlbumCandidate>()
        for (c in retainedRemoteCandidates) {
            allCandidatesById[c.id] = c
        }
        for (c in localCandidates) {
            allCandidatesById[c.id] = c
        }

        var apiCallsMade = 0
        var remoteMatchesFound = 0
        var pooledAlbumMatches = 0
        val scanStartedAtMs = System.currentTimeMillis()
        val newlyChecked = LinkedHashSet<String>()
        newlyChecked.addAll(localMatchedSingleIds)

        val resolvedUpdates = mutableMapOf<String, TrackEloEntity>()
        fun recordResolvedAlbum(singleTrackId: String, albumTrack: NormalizedTrack) {
            val existing = resolvedUpdates[singleTrackId] ?: dbTrackById[singleTrackId] ?: return
            val albumArtist = FavoriteEntityNormalizer.resolveAlbumArtist(albumTrack)
            val updated = existing.copy(
                resolvedAlbumId = albumTrack.albumId ?: existing.resolvedAlbumId,
                resolvedAlbumName = albumTrack.albumName.takeIf { it.isNotBlank() } ?: existing.resolvedAlbumName,
                resolvedAlbumArtist = albumArtist.takeIf { it.isNotBlank() } ?: existing.resolvedAlbumArtist,
                resolvedAlbumTotalTracks = albumTrack.albumTotalTracks?.takeIf { it > 0 }
                    ?: existing.resolvedAlbumTotalTracks,
                resolvedAlbumArtUrl = albumTrack.albumImageUrl ?: existing.resolvedAlbumArtUrl,
                albumUpgradeCheckedAt = scanStartedAtMs,
            )
            if (updated != existing) {
                resolvedUpdates[singleTrackId] = updated
            }
        }

        // Apply resolvedAlbum* for local matches immediately
        localCandidates.forEach { recordResolvedAlbum(it.singleTrack.id, it.albumTrack) }

        suspend fun persistProgress() {
            val checkedSnapshot = newlyChecked.toSet()
            val candidatesSnapshot = allCandidatesById.values.toList()
            albumUpgradeStore.saveScanResult(
                candidates = candidatesSnapshot,
                newlyCheckedSingleIds = checkedSnapshot,
                diagnostics = diagnostics.toList(),
            )
            if (resolvedUpdates.isNotEmpty()) {
                rankerDao.upsertTracks(resolvedUpdates.values.toList())
            }
            if (checkedSnapshot.isNotEmpty()) {
                rankerDao.markAlbumUpgradeChecked(checkedSnapshot, System.currentTimeMillis())
            }
        }

        try {
            if (settings.mockDevModeEnabled) {
                val mockMatches = buildMockUpgrades(singlesToScanRemotely, occurrencesBySingleId, trackIdsByTierKey)
                for (match in mockMatches) {
                    allCandidatesById[match.id] = match
                    recordResolvedAlbum(match.singleTrack.id, match.albumTrack)
                    remoteMatchesFound += 1
                }
                newlyChecked.addAll(singlesToScanRemotely)
                diagnostics.add("Mock Dev Mode: generated ${mockMatches.size} mock upgrade candidate(s).")
            } else if (!accessToken.isNullOrBlank() && singlesToScanRemotely.isNotEmpty()) {
                val total = singlesToScanRemotely.size
                // Live pool of studio album tracks discovered during this scan (from search hits +
                // 1-call album tracklist expansion) so sibling singles match in 0 API calls.
                val discoveredAlbumPool = LinkedHashMap<String, NormalizedTrack>()
                val expandedAlbumIds = HashSet<String>()

                // Count remaining unchecked singles per primary artist to decide when 1-call album
                // expansion pays off (only when >= 2 more singles by that artist remain).
                val remainingByArtist = HashMap<String, Int>()
                for (sid in singlesToScanRemotely) {
                    val rep = occurrencesBySingleId[sid]?.firstOrNull()?.track ?: continue
                    val artistKey = VersionDuplicateDetector.normalizePrimaryArtist(rep.artists)
                    if (artistKey.isNotEmpty()) {
                        remainingByArtist[artistKey] = (remainingByArtist[artistKey] ?: 0) + 1
                    }
                }

                for ((idx, singleId) in singlesToScanRemotely.withIndex()) {
                    coroutineContext.ensureActive()
                    val singleOccurrences = occurrencesBySingleId[singleId].orEmpty()
                    val representative = singleOccurrences.firstOrNull()?.track ?: continue
                    val artistKey = VersionDuplicateDetector.normalizePrimaryArtist(representative.artists)
                    if (artistKey.isNotEmpty()) {
                        remainingByArtist[artistKey] = ((remainingByArtist[artistKey] ?: 1) - 1).coerceAtLeast(0)
                    }

                    onProgress(
                        AlbumUpgradeScanProgress(
                            phaseLabel = "Scanning \"${representative.name}\" (${idx + 1}/$total)…",
                            scannedSingles = idx,
                            totalSingles = total,
                            foundCount = allCandidatesById.values.map { it.singleTrack.id }.distinct().size,
                            apiCallsMade = apiCallsMade,
                        ),
                    )

                    // Check already-discovered studio albums first (0 API calls!)
                    val pooledMatch = if (discoveredAlbumPool.isNotEmpty()) {
                        chooseBestAlbumCandidate(
                            single = representative,
                            pool = discoveredAlbumPool.values.toList(),
                            preferredAlbumKeys = preferredAlbumKeys,
                        )
                    } else {
                        null
                    }

                    val outcome = if (pooledMatch != null) {
                        pooledAlbumMatches += 1
                        RemoteSearchOutcome(
                            match = pooledMatch,
                            traceSummary = "0 API (matched from discovered album pool)",
                        )
                    } else {
                        val remote = searchRemoteForSingle(
                            accessToken = accessToken,
                            single = representative,
                            preferredAlbumKeys = preferredAlbumKeys,
                            onApiCall = { apiCallsMade += 1 },
                            onRateLimitWait = { waitSec, attempt, maxAttempts ->
                                onProgress(
                                    AlbumUpgradeScanProgress(
                                        phaseLabel = "Waiting for Spotify rate limit…",
                                        scannedSingles = idx,
                                        totalSingles = total,
                                        foundCount = allCandidatesById.values.map { it.singleTrack.id }.distinct().size,
                                        apiCallsMade = apiCallsMade,
                                        rateLimitNote = "Rate limited · retrying in ${waitSec}s ($attempt/$maxAttempts)",
                                    ),
                                )
                            },
                        )
                        // Harvest any studio album tracks returned by this search for free
                        for (studioTrack in remote.discoveredStudioTracks) {
                            discoveredAlbumPool.putIfAbsent(studioTrack.id, studioTrack)
                        }
                        remote
                    }

                    newlyChecked.add(singleId)
                    val match = outcome.match
                    if (match != null) {
                        val (albumTrack, basis) = match
                        val canonicalKey = FavoriteEntityNormalizer.canonicalAlbumKeyForTrack(albumTrack)
                            ?: "album:unknown::${FavoriteEntityNormalizer.normalizeToken(albumTrack.albumName)}"
                        for (occ in singleOccurrences) {
                            val candidateId = "${occ.track.id}:${occ.tierKey}:${albumTrack.id}"
                            val alreadyInPlaylist = albumTrack.id in (trackIdsByTierKey[occ.tierKey] ?: emptySet())
                            allCandidatesById[candidateId] = SingleToAlbumCandidate(
                                id = candidateId,
                                singleTrack = occ.track,
                                albumTrack = albumTrack,
                                matchBasis = basis,
                                tierKey = occ.tierKey,
                                tierLabel = occ.tierLabel,
                                tierPlaylistId = occ.tierPlaylistId,
                                targetAlbumCanonicalKey = canonicalKey,
                                isAlbumTrackAlreadyInPlaylist = alreadyInPlaylist,
                                isLocalMatch = false,
                            )
                        }
                        recordResolvedAlbum(singleId, albumTrack)
                        remoteMatchesFound += 1

                        // If this artist still has >= 2 more singles in the queue, fetch the full
                        // album tracklist in 1 API call so all sibling singles match in 0 calls.
                        val matchedAlbumId = albumTrack.albumId?.takeIf { it.isNotBlank() }
                        val remainingSameArtist = if (artistKey.isNotEmpty()) remainingByArtist[artistKey] ?: 0 else 0
                        if (matchedAlbumId != null && matchedAlbumId !in expandedAlbumIds && remainingSameArtist >= 2) {
                            expandedAlbumIds.add(matchedAlbumId)
                            runCatching {
                                delay(SEARCH_PACE_DELAY_MS)
                                apiCallsMade += 1
                                apiClient.fetchAlbumTracks(
                                    accessToken = accessToken,
                                    albumId = matchedAlbumId,
                                    parentAlbumTrack = albumTrack,
                                )
                            }.onSuccess { albumTracks ->
                                for (t in albumTracks) {
                                    discoveredAlbumPool.putIfAbsent(t.id, t)
                                }
                                if (diagnostics.size < MAX_DIAGNOSTIC_LINES && albumTracks.isNotEmpty()) {
                                    diagnostics.add(
                                        "↳ Cached ${albumTracks.size} tracks from \"${albumTrack.albumName}\" (1 call) for $remainingSameArtist remaining ${representative.artists} single(s)",
                                    )
                                }
                            }
                        }

                        if (diagnostics.size < MAX_DIAGNOSTIC_LINES) {
                            diagnostics.add(
                                "✓ \"${representative.name}\" (${formatTrackMeta(representative)}) -> " +
                                    "\"${albumTrack.albumName}\" [${albumTrack.albumId ?: "?"}] (${albumTrack.albumTotalTracks ?: "?"} trk, ${basis.name}) · ${outcome.traceSummary}",
                            )
                        }
                    } else if (diagnostics.size < MAX_DIAGNOSTIC_LINES) {
                        diagnostics.add(
                            "✗ \"${representative.name}\" (${formatTrackMeta(representative)}) -> no match · ${outcome.traceSummary}",
                        )
                    }

                    // Persist incrementally every 5 singles so progress survives process death
                    if ((idx + 1) % 5 == 0) {
                        persistProgress()
                    }
                }
                if (pooledAlbumMatches > 0 && diagnostics.size < MAX_DIAGNOSTIC_LINES) {
                    diagnostics.add("Pool savings: $pooledAlbumMatches sibling single(s) matched with 0 extra API calls.")
                }
            }

            // Also update resolvedAlbum* for retained candidates in case DB rows were reset/synced
            for (c in retainedRemoteCandidates) {
                if (c.singleTrack.id !in resolvedUpdates) {
                    recordResolvedAlbum(c.singleTrack.id, c.albumTrack)
                }
            }
        } finally {
            // Always flush progress on completion, pause/cancel, or rate-limit stop so no API call is wasted
            withContext(NonCancellable) {
                runCatching { persistProgress() }
            }
        }

        val finalCandidates = allCandidatesById.values.toList()
        return AlbumUpgradeScanSummary(
            backfilledTracks = backfilled.size,
            localMatchesFound = localCandidates.map { it.singleTrack.id }.distinct().size,
            remoteMatchesFound = remoteMatchesFound,
            totalCandidates = finalCandidates.map { it.singleTrack.id }.distinct().size,
            scannedSingles = singlesToScanRemotely.size,
            skippedAlreadyChecked = skippedCount,
            apiCallsMade = apiCallsMade,
            resolvedAlbumsUpdatedInDb = resolvedUpdates.size,
            diagnostics = diagnostics.toList(),
        )
    }

    private suspend fun searchRemoteForSingle(
        accessToken: String,
        single: NormalizedTrack,
        preferredAlbumKeys: Set<String>,
        onApiCall: () -> Unit,
        onRateLimitWait: suspend (Long, Int, Int) -> Unit,
    ): RemoteSearchOutcome {
        val queries = buildSearchQueries(single)
        if (queries.isEmpty()) {
            return RemoteSearchOutcome(null, "no searchable title/artist/isrc")
        }

        val traceParts = mutableListOf<String>()
        val harvestedStudio = mutableListOf<NormalizedTrack>()
        for ((qIdx, query) in queries.withIndex()) {
            delay(SEARCH_PACE_DELAY_MS)
            onApiCall()
            val results = apiClient.searchTracks(
                accessToken = accessToken,
                query = query,
                limit = SpotifyApiClient.MAX_SEARCH_LIMIT,
                onRateLimitWait = onRateLimitWait,
            )
            results.filter { isValidStudioAlbumTarget(it) }.forEach { harvestedStudio.add(it) }

            val best = chooseBestAlbumCandidate(single, results, preferredAlbumKeys)
            if (best != null) {
                traceParts.add("q=[$query]->${results.size} hits (matched)")
                return RemoteSearchOutcome(best, traceParts.joinToString("; "), harvestedStudio)
            }
            val rejectSample = results.take(2).joinToString(", ") { cand ->
                val reason = diagnoseRejectionReason(single, cand)
                "\"${cand.name}\"@\"${cand.albumName}\"(${cand.albumType}/${cand.albumTotalTracks ?: "?"}:$reason)"
            }
            traceParts.add(
                if (results.isEmpty()) {
                    "q=[$query]->0 hits"
                } else {
                    "q=[$query]->${results.size} hits [$rejectSample]"
                },
            )
            if (!shouldTryNextFallbackQuery(qIdx, results.size)) {
                break
            }
        }
        return RemoteSearchOutcome(null, traceParts.joinToString("; "), harvestedStudio)
    }

    private suspend fun loadConfiguredTierEntries(settings: AppSettings): List<TierTrackEntry> {
        val config = settings.playlistConfig.sanitized()
        val tiers = if (settings.isSinglePlaylistMode) {
            val id = config.tier1Id.ifBlank { return emptyList() }
            listOf(Triple("tier1", "Tier 1", id))
        } else {
            buildList {
                if (config.tier1Id.isNotBlank()) add(Triple("tier1", "Tier 1", config.tier1Id))
                if (settings.tierCount >= 2 && config.tier2Id.isNotBlank()) add(Triple("tier2", "Tier 2", config.tier2Id))
                if (settings.tierCount >= 3 && config.tier3Id.isNotBlank()) add(Triple("tier3", "Tier 3", config.tier3Id))
                if (settings.tierCount >= 4 && config.tier4Id.isNotBlank()) add(Triple("tier4", "Tier 4", config.tier4Id))
            }
        }

        val entries = mutableListOf<TierTrackEntry>()
        for ((tierKey, tierLabel, playlistId) in tiers) {
            val cached = cacheStore.get(cacheStore.playlistKey(playlistId))?.tracks.orEmpty()
            val snap = if (cached.isEmpty()) snapshotCache.getLatestCached(playlistId) else null
            val tracks = cached.ifEmpty { snap?.tracks.orEmpty() }
            for (track in tracks) {
                if (track.isLocal || track.id.isBlank()) continue
                entries.add(
                    TierTrackEntry(
                        tierKey = tierKey,
                        tierLabel = tierLabel,
                        tierPlaylistId = playlistId,
                        track = track,
                    ),
                )
            }
        }
        return entries
    }

    private suspend fun loadAllSnapshotTracks(tierEntries: List<TierTrackEntry>): List<NormalizedTrack> {
        val byId = LinkedHashMap<String, NormalizedTrack>()
        for (entry in tierEntries) {
            byId[entry.track.id] = entry.track
        }
        val cachedMap = runCatching { cacheStore.getAllCachedTracksById() }.getOrDefault(emptyMap())
        val snapMap = runCatching { snapshotCache.getAllCachedTracksById() }.getOrDefault(emptyMap())
        for (track in cachedMap.values + snapMap.values) {
            if (track.id.isNotBlank() && !track.isLocal) {
                val prev = byId[track.id]
                if (prev == null || (prev.isrc.isNullOrBlank() && !track.isrc.isNullOrBlank())) {
                    byId[track.id] = track
                }
            }
        }
        return byId.values.toList()
    }

    private fun buildLocalStudioPool(
        snapshotTracks: List<NormalizedTrack>,
        dbTracks: List<TrackEloEntity>,
    ): List<NormalizedTrack> {
        val byId = LinkedHashMap<String, NormalizedTrack>()
        for (track in snapshotTracks) {
            if (isValidStudioAlbumTarget(track)) {
                byId[track.id] = track
            }
        }
        for (entity in dbTracks) {
            if (entity.trackId !in byId) {
                val nt = entity.toNormalizedTrack()
                if (isValidStudioAlbumTarget(nt)) {
                    byId[entity.trackId] = nt
                }
            }
        }
        return byId.values.toList()
    }

    private fun tierPlaylistIdForNumber(tier: Int, settings: AppSettings): String? {
        val cfg = settings.playlistConfig.sanitized()
        return when (tier) {
            1 -> cfg.tier1Id.takeIf { it.isNotBlank() }
            2 -> cfg.tier2Id.takeIf { it.isNotBlank() }
            3 -> cfg.tier3Id.takeIf { it.isNotBlank() }
            4 -> cfg.tier4Id.takeIf { it.isNotBlank() }
            else -> null
        }
    }

    private fun buildMockUpgrades(
        singlesToScan: List<String>,
        occurrencesBySingleId: Map<String, List<TierTrackEntry>>,
        trackIdsByTierKey: Map<String, Set<String>>,
    ): List<SingleToAlbumCandidate> {
        // Deterministic mock examples so Offline Mock Dev Mode exercises the full Audit flow
        val results = mutableListOf<SingleToAlbumCandidate>()
        for (singleId in singlesToScan.take(3)) {
            val occs = occurrencesBySingleId[singleId].orEmpty()
            val single = occs.firstOrNull()?.track ?: continue
            val albumTrack = single.copy(
                id = "${single.id}_lp_mock",
                uri = "spotify:track:${single.id}_lp_mock",
                albumId = "mock_album_revelation",
                albumName = "啟示錄 (Revelation)",
                albumType = "album",
                albumTotalTracks = 14,
                albumArtist = single.albumArtist.ifBlank {
                    FavoriteEntityNormalizer.extractCreditedArtists(single).firstOrNull().orEmpty()
                },
            )
            val canonicalKey = FavoriteEntityNormalizer.canonicalAlbumKeyForTrack(albumTrack)
                ?: "album:mock::revelation"
            for (occ in occs) {
                results.add(
                    SingleToAlbumCandidate(
                        id = "${occ.track.id}:${occ.tierKey}:${albumTrack.id}",
                        singleTrack = occ.track,
                        albumTrack = albumTrack,
                        matchBasis = if (!single.isrc.isNullOrBlank()) {
                            SingleToAlbumMatchBasis.ISRC
                        } else {
                            SingleToAlbumMatchBasis.TITLE_DURATION
                        },
                        tierKey = occ.tierKey,
                        tierLabel = occ.tierLabel,
                        tierPlaylistId = occ.tierPlaylistId,
                        targetAlbumCanonicalKey = canonicalKey,
                        isAlbumTrackAlreadyInPlaylist = albumTrack.id in (trackIdsByTierKey[occ.tierKey] ?: emptySet()),
                        isLocalMatch = false,
                    ),
                )
            }
        }
        return results
    }

    private fun TrackEloEntity.toNormalizedTrack(): NormalizedTrack = NormalizedTrack(
        id = trackId,
        uri = uri,
        name = title,
        artists = artist,
        artistNames = FavoriteEntityNormalizer.extractCreditedArtists(this),
        albumName = albumName.orEmpty(),
        albumArtist = albumArtist.orEmpty(),
        albumId = albumId,
        albumTotalTracks = albumTotalTracks,
        albumType = albumType.orEmpty(),
        albumImageUrl = albumArtUrl,
        isrc = isrc,
        durationMs = durationMs,
        isLocal = uri.startsWith("spotify:local:"),
    )

    companion object {
        const val DURATION_TOLERANCE_MS = 5000L
        const val SEARCH_PACE_DELAY_MS = 180L
        private const val MAX_DIAGNOSTIC_LINES = 140
        private const val WATERFALL_MAX_TRACKS = 10

        internal fun mergeTrackWithDbMetadata(
            track: NormalizedTrack,
            dbRow: TrackEloEntity,
        ): NormalizedTrack {
            val nextAlbumType = track.albumType.ifBlank { dbRow.albumType.orEmpty().trim() }
            val nextTotal = track.albumTotalTracks?.takeIf { it > 0 } ?: dbRow.albumTotalTracks?.takeIf { it > 0 }
            val nextIsrc = track.isrc?.takeIf { it.isNotBlank() } ?: dbRow.isrc?.takeIf { it.isNotBlank() }
            val nextDur = track.durationMs?.takeIf { it > 0L } ?: dbRow.durationMs?.takeIf { it > 0L }
            val nextAlbumName = track.albumName.ifBlank { dbRow.albumName.orEmpty().trim() }
            val nextAlbumId = track.albumId?.takeIf { it.isNotBlank() } ?: dbRow.albumId?.takeIf { it.isNotBlank() }
            val nextAlbumArtist = track.albumArtist.ifBlank { dbRow.albumArtist.orEmpty().trim() }
            if (
                nextAlbumType == track.albumType &&
                nextTotal == track.albumTotalTracks &&
                nextIsrc == track.isrc &&
                nextDur == track.durationMs &&
                nextAlbumName == track.albumName &&
                nextAlbumId == track.albumId &&
                nextAlbumArtist == track.albumArtist
            ) {
                return track
            }
            return track.copy(
                albumType = nextAlbumType,
                albumTotalTracks = nextTotal,
                isrc = nextIsrc,
                durationMs = nextDur,
                albumName = nextAlbumName,
                albumId = nextAlbumId,
                albumArtist = nextAlbumArtist,
            )
        }

        private val SEARCH_BREAKING_PUNCTUATION_REGEX = Regex("""[.:\-&!?/\\]""")

        private val COMPILATION_TITLE_REGEX = Regex(
            """\b(greatest\s+hits|best\s+of|anthology|compilation|essential|essentials|complete\s+singles|hits\s+collection|selected\s+works|collection|now\s+that's\s+what\s+i\s+call|ministry\s+of\s+sound|soundtrack|motion\s+picture|original\s+score)\b|精选|精選|合辑|合輯|新歌加精选|新歌加精選""",
            RegexOption.IGNORE_CASE,
        )

        private val DELUXE_ALBUM_REGEX = Regex(
            """\b(deluxe|expanded|super\s+deluxe|anniversary|collector|bonus\s+track|complete\s+edition|reissue|special\s+edition)\b""",
            RegexOption.IGNORE_CASE,
        )

        private val SINGLE_SUFFIX_REGEX = Regex(
            """\s*(?:-\s*single|\(single\)|\[single\])\s*$""",
            RegexOption.IGNORE_CASE,
        )

        fun isSingleTrack(
            albumType: String,
            albumTotalTracks: Int?,
            albumName: String,
        ): Boolean {
            val typeNorm = albumType.trim().lowercase(Locale.US)
            if (typeNorm == "compilation") return false
            if (typeNorm == "album" && (albumTotalTracks == null || albumTotalTracks >= 4)) return false
            if (typeNorm == "single") return true
            if (SINGLE_SUFFIX_REGEX.containsMatchIn(albumName.trim())) return true
            if (typeNorm.isEmpty() && albumTotalTracks != null && albumTotalTracks in 1..3) return true
            return false
        }

        /**
         * Returns true for explicit singles AND self-titled waterfall pre-releases (e.g. a 7–10
         * track waterfall single auto-tagged `album_type="album"` by Spotify whose album title
         * matches the track's own title, or an older cached track missing `albumType` &
         * `albumTotalTracks` whose album title equals the track title).
         */
        fun isCandidateSingleOrWaterfall(track: NormalizedTrack): Boolean {
            if (track.isLocal || track.id.isBlank()) return false
            if (isSingleTrack(track.albumType, track.albumTotalTracks, track.albumName)) return true
            val typeNorm = track.albumType.trim().lowercase(Locale.US)
            if (typeNorm == "compilation") return false

            val normTrackTitle = VersionDuplicateDetector.normalizeBaseTitle(track.name)
            val normAlbumTitle = VersionDuplicateDetector.normalizeBaseTitle(
                FavoriteEntityNormalizer.stripEditionSuffixes(track.albumName),
            )
            if (normTrackTitle.isEmpty() || normTrackTitle != normAlbumTitle) return false

            val total = track.albumTotalTracks
            if (typeNorm.isEmpty() && total == null) return true
            if (total != null && total in 1..WATERFALL_MAX_TRACKS) return true
            return false
        }

        /**
         * Builds the leanest high-recall Spotify search sequence (usually 1 API call per single):
         * 1. `isrc:<CODE>` if ISRC is present.
         * 2. Clean free-text `"<Title> <PrimaryArtist>"` (works reliably for normal artists,
         *    punctuated artists like "G.E.M.", and CJK titles without firing redundant structured
         *    field-filter queries).
         * 3. Punctuation-stripped fallback `"<Title> <StrippedArtist>"` (only reached if #2 returns
         *    0 hits).
         */
        fun buildSearchQueries(single: NormalizedTrack): List<String> {
            val queries = LinkedHashSet<String>()
            val isrc = single.isrc?.trim()?.uppercase(Locale.US)?.takeIf { it.isNotEmpty() }
            if (isrc != null) {
                queries.add("isrc:$isrc")
            }

            val cleanTitle = single.name.replace("\"", "").trim()
            val primaryArtist = FavoriteEntityNormalizer.extractCreditedArtists(single).firstOrNull()
                ?.replace("\"", "")
                ?.trim()
                .orEmpty()
            if (cleanTitle.isEmpty() || primaryArtist.isEmpty()) {
                return queries.toList()
            }

            queries.add("$cleanTitle $primaryArtist")

            val strippedArtist = SEARCH_BREAKING_PUNCTUATION_REGEX.replace(primaryArtist, "")
                .replace(Regex("\\s+"), " ")
                .trim()
            if (strippedArtist.isNotEmpty() && !strippedArtist.equals(primaryArtist, ignoreCase = true)) {
                queries.add("$cleanTitle $strippedArtist")
            }
            return queries.toList()
        }

        /**
         * Short-circuits fallback search queries whenever Spotify already returned hits for the
         * previous query (meaning Spotify parsed the query fine and no studio LP exists for that
         * recording), cutting API calls per standalone single from 2–3 down to 1.
         */
        fun shouldTryNextFallbackQuery(queryIndex: Int, previousHitCount: Int): Boolean =
            previousHitCount == 0 && queryIndex < 2

        fun isValidStudioAlbumTarget(track: NormalizedTrack): Boolean {
            if (track.isLocal || track.id.isBlank() || track.uri.isBlank()) return false
            val albumName = track.albumName.trim()
            if (albumName.isEmpty()) return false

            val typeNorm = track.albumType.trim().lowercase(Locale.US)
            if (typeNorm == "single" || typeNorm == "compilation") return false
            if (isSingleTrack(track.albumType, track.albumTotalTracks, albumName)) return false

            val total = track.albumTotalTracks
            if (total != null && total < 4) return false

            val albumArtistNorm = FavoriteEntityNormalizer.resolveAlbumArtist(track)
                .trim()
                .lowercase(Locale.US)
            if (albumArtistNorm == "various artists" || albumArtistNorm == "various") return false

            if (COMPILATION_TITLE_REGEX.containsMatchIn(albumName)) return false
            return true
        }

        fun matchSingleToAlbumTrack(
            single: NormalizedTrack,
            candidate: NormalizedTrack,
        ): SingleToAlbumMatchBasis? {
            if (single.id == candidate.id) return null
            if (!isValidStudioAlbumTarget(candidate)) return null

            // Waterfall / self-titled guard: when the source track wasn't explicitly tagged as a
            // 1-3 track single, require a genuinely DIFFERENT studio album with strictly MORE
            // tracks so a real album's title track (e.g. Purple Rain) never upgrades to a Deluxe edition.
            val isExplicitSingle = isSingleTrack(single.albumType, single.albumTotalTracks, single.albumName)
            if (!isExplicitSingle) {
                val srcAlbumNorm = FavoriteEntityNormalizer.normalizeToken(
                    FavoriteEntityNormalizer.stripEditionSuffixes(single.albumName),
                )
                val candAlbumNorm = FavoriteEntityNormalizer.normalizeToken(
                    FavoriteEntityNormalizer.stripEditionSuffixes(candidate.albumName),
                )
                if (srcAlbumNorm.isNotEmpty() && srcAlbumNorm == candAlbumNorm) return null
                val srcTotal = single.albumTotalTracks
                val candTotal = candidate.albumTotalTracks
                if (srcTotal != null && candTotal != null && candTotal <= srcTotal) return null
            }

            val singleIsrc = single.isrc?.trim()?.uppercase(Locale.US)?.takeIf { it.isNotEmpty() }
            val candIsrc = candidate.isrc?.trim()?.uppercase(Locale.US)?.takeIf { it.isNotEmpty() }

            // Pass 1: Exact ISRC match (highest confidence)
            if (singleIsrc != null && candIsrc != null) {
                return if (singleIsrc == candIsrc) SingleToAlbumMatchBasis.ISRC else null
            }

            // Pass 2: Normalized title + credited artist + variant safety + duration ±5s
            val singleTitle = VersionDuplicateDetector.normalizeBaseTitle(single.name)
            val candTitle = VersionDuplicateDetector.normalizeBaseTitle(candidate.name)
            if (singleTitle.isEmpty() || singleTitle != candTitle) return null

            val singleVariant = VersionDuplicateDetector.extractVariantSignature(single.name, single.albumName)
            val candVariant = VersionDuplicateDetector.extractVariantSignature(candidate.name, candidate.albumName)
            if (singleVariant != candVariant) return null

            val singlePrimary = VersionDuplicateDetector.normalizePrimaryArtist(single.artists)
            val candPrimary = VersionDuplicateDetector.normalizePrimaryArtist(candidate.artists)
            val singleArtistTokens = FavoriteEntityNormalizer.extractCreditedArtists(single)
                .map { FavoriteEntityNormalizer.normalizeToken(it) }
                .filter { it.isNotEmpty() }
                .toSet()
            val candArtistTokens = FavoriteEntityNormalizer.extractCreditedArtists(candidate)
                .map { FavoriteEntityNormalizer.normalizeToken(it) }
                .filter { it.isNotEmpty() }
                .toSet()
            val artistMatches = (singlePrimary.isNotEmpty() && singlePrimary == candPrimary) ||
                (singlePrimary.isNotEmpty() && singlePrimary in candArtistTokens) ||
                (candPrimary.isNotEmpty() && candPrimary in singleArtistTokens)
            if (!artistMatches) return null

            val singleDur = single.durationMs
            val candDur = candidate.durationMs
            if (singleDur == null || singleDur <= 0L || candDur == null || candDur <= 0L) return null
            if (abs(singleDur - candDur) > DURATION_TOLERANCE_MS) return null

            return SingleToAlbumMatchBasis.TITLE_DURATION
        }

        private fun diagnoseRejectionReason(
            single: NormalizedTrack,
            candidate: NormalizedTrack,
        ): String {
            if (single.id == candidate.id) return "same-id"
            if (!isValidStudioAlbumTarget(candidate)) return "not-studio-lp"
            val singleIsrc = single.isrc?.trim()?.uppercase(Locale.US)?.takeIf { it.isNotEmpty() }
            val candIsrc = candidate.isrc?.trim()?.uppercase(Locale.US)?.takeIf { it.isNotEmpty() }
            if (singleIsrc != null && candIsrc != null && singleIsrc != candIsrc) return "isrc-diff"
            val singleTitle = VersionDuplicateDetector.normalizeBaseTitle(single.name)
            val candTitle = VersionDuplicateDetector.normalizeBaseTitle(candidate.name)
            if (singleTitle != candTitle) return "title-diff"
            val sv = VersionDuplicateDetector.extractVariantSignature(single.name, single.albumName)
            val cv = VersionDuplicateDetector.extractVariantSignature(candidate.name, candidate.albumName)
            if (sv != cv) return "variant($sv!=$cv)"
            val singleDur = single.durationMs
            val candDur = candidate.durationMs
            if (singleDur == null || candDur == null) return "no-dur"
            val diff = abs(singleDur - candDur)
            if (diff > DURATION_TOLERANCE_MS) return "dur-diff=${diff}ms"
            return "filtered"
        }

        private fun formatTrackMeta(track: NormalizedTrack): String {
            val durSec = track.durationMs?.let { "${it / 1000}s" } ?: "?"
            val typeStr = track.albumType.ifBlank { "blank" }
            val isrcStr = track.isrc?.takeIf { it.isNotBlank() } ?: "none"
            return "id=${track.id.take(8)}, type=$typeStr, trk=${track.albumTotalTracks ?: "?"}, alb=\"${track.albumName}\", isrc=$isrcStr, dur=$durSec"
        }

        fun chooseBestAlbumCandidate(
            single: NormalizedTrack,
            pool: List<NormalizedTrack>,
            preferredAlbumKeys: Set<String> = emptySet(),
        ): Pair<NormalizedTrack, SingleToAlbumMatchBasis>? {
            val matches = pool.mapNotNull { candidate ->
                val basis = matchSingleToAlbumTrack(single, candidate) ?: return@mapNotNull null
                candidate to basis
            }
            if (matches.isEmpty()) return null

            return matches.sortedWith(
                compareByDescending<Pair<NormalizedTrack, SingleToAlbumMatchBasis>> { it.second == SingleToAlbumMatchBasis.ISRC }
                    .thenByDescending { it.first.albumType.equals("album", ignoreCase = true) }
                    .thenBy { DELUXE_ALBUM_REGEX.containsMatchIn(it.first.albumName) }
                    .thenByDescending {
                        preferredAlbumKeys.isNotEmpty() &&
                            FavoriteEntityNormalizer.canonicalAlbumKeyForTrack(it.first) in preferredAlbumKeys
                    }
                    .thenByDescending { it.first.albumTotalTracks ?: 0 }
                    .thenBy { it.first.albumName.length },
            ).first()
        }

        fun backfillTrackMetadataFromSnapshots(
            dbTracks: List<TrackEloEntity>,
            snapshotTracks: List<NormalizedTrack>,
        ): List<TrackEloEntity> {
            if (dbTracks.isEmpty() || snapshotTracks.isEmpty()) return emptyList()
            val byId = LinkedHashMap<String, NormalizedTrack>()
            for (t in snapshotTracks) {
                if (t.id.isBlank()) continue
                val prev = byId[t.id]
                if (prev == null || (prev.isrc.isNullOrBlank() && !t.isrc.isNullOrBlank())) {
                    byId[t.id] = t
                }
            }

            val updated = mutableListOf<TrackEloEntity>()
            for (entity in dbTracks) {
                val snap = byId[entity.trackId] ?: continue
                val nextIsrc = entity.isrc?.takeIf { it.isNotBlank() }
                    ?: snap.isrc?.trim()?.uppercase(Locale.US)?.takeIf { it.isNotEmpty() }
                val nextAlbumType = entity.albumType?.takeIf { it.isNotBlank() }
                    ?: snap.albumType.trim().takeIf { it.isNotEmpty() }
                val nextDurationMs = entity.durationMs?.takeIf { it > 0L }
                    ?: snap.durationMs?.takeIf { it > 0L }
                val nextAlbumId = entity.albumId?.takeIf { it.isNotBlank() }
                    ?: snap.albumId?.takeIf { it.isNotBlank() }
                val nextAlbumName = entity.albumName?.takeIf { it.isNotBlank() }
                    ?: snap.albumName.takeIf { it.isNotBlank() }
                val nextAlbumArtist = entity.albumArtist?.takeIf { it.isNotBlank() }
                    ?: FavoriteEntityNormalizer.resolveAlbumArtist(snap).takeIf { it.isNotBlank() }
                val nextAlbumTotal = entity.albumTotalTracks?.takeIf { it > 0 }
                    ?: snap.albumTotalTracks?.takeIf { it > 0 }
                val nextArt = entity.albumArtUrl?.takeIf { it.isNotBlank() }
                    ?: snap.albumImageUrl?.takeIf { it.isNotBlank() }

                if (
                    nextIsrc != entity.isrc ||
                    nextAlbumType != entity.albumType ||
                    nextDurationMs != entity.durationMs ||
                    nextAlbumId != entity.albumId ||
                    nextAlbumName != entity.albumName ||
                    nextAlbumArtist != entity.albumArtist ||
                    nextAlbumTotal != entity.albumTotalTracks ||
                    nextArt != entity.albumArtUrl
                ) {
                    updated.add(
                        entity.copy(
                            isrc = nextIsrc,
                            albumType = nextAlbumType,
                            durationMs = nextDurationMs,
                            albumId = nextAlbumId,
                            albumName = nextAlbumName,
                            albumArtist = nextAlbumArtist,
                            albumTotalTracks = nextAlbumTotal,
                            albumArtUrl = nextArt,
                        ),
                    )
                }
            }
            return updated
        }

        fun findUpgradesLocalPass(
            singleOccurrences: List<TierTrackEntry>,
            studioAlbumPool: List<NormalizedTrack>,
            trackIdsByTierKey: Map<String, Set<String>>,
            preferredAlbumKeys: Set<String> = emptySet(),
        ): List<SingleToAlbumCandidate> {
            if (singleOccurrences.isEmpty() || studioAlbumPool.isEmpty()) return emptyList()

            // Index pool by ISRC and normalized base title for fast lookup across 1,000+ tracks
            val poolByIsrc = studioAlbumPool
                .filter { !it.isrc.isNullOrBlank() }
                .groupBy { it.isrc!!.trim().uppercase(Locale.US) }
            val poolByTitle = studioAlbumPool
                .groupBy { VersionDuplicateDetector.normalizeBaseTitle(it.name) }

            val candidates = mutableListOf<SingleToAlbumCandidate>()
            for (occ in singleOccurrences) {
                val single = occ.track
                val isrc = single.isrc?.trim()?.uppercase(Locale.US)?.takeIf { it.isNotEmpty() }
                val normTitle = VersionDuplicateDetector.normalizeBaseTitle(single.name)

                val narrowedPool = LinkedHashMap<String, NormalizedTrack>()
                if (isrc != null) {
                    poolByIsrc[isrc]?.forEach { narrowedPool[it.id] = it }
                }
                if (normTitle.isNotEmpty()) {
                    poolByTitle[normTitle]?.forEach { narrowedPool[it.id] = it }
                }

                val best = chooseBestAlbumCandidate(
                    single = single,
                    pool = narrowedPool.values.toList(),
                    preferredAlbumKeys = preferredAlbumKeys,
                ) ?: continue
                val (albumTrack, basis) = best
                val canonicalKey = FavoriteEntityNormalizer.canonicalAlbumKeyForTrack(albumTrack)
                    ?: "album:unknown::${FavoriteEntityNormalizer.normalizeToken(albumTrack.albumName)}"
                val alreadyInPlaylist = albumTrack.id in (trackIdsByTierKey[occ.tierKey] ?: emptySet())
                candidates.add(
                    SingleToAlbumCandidate(
                        id = "${single.id}:${occ.tierKey}:${albumTrack.id}",
                        singleTrack = single,
                        albumTrack = albumTrack,
                        matchBasis = basis,
                        tierKey = occ.tierKey,
                        tierLabel = occ.tierLabel,
                        tierPlaylistId = occ.tierPlaylistId,
                        targetAlbumCanonicalKey = canonicalKey,
                        isAlbumTrackAlreadyInPlaylist = alreadyInPlaylist,
                        isLocalMatch = true,
                    ),
                )
            }
            return candidates
        }

        fun groupCandidatesByAlbum(candidates: List<SingleToAlbumCandidate>): List<AlbumUpgradeGroup> {
            if (candidates.isEmpty()) return emptyList()
            return candidates
                .groupBy { it.targetAlbumCanonicalKey }
                .map { (key, list) ->
                    val rep = list.first().albumTrack
                    AlbumUpgradeGroup(
                        canonicalKey = key,
                        albumName = rep.albumName.ifBlank { "Unknown Album" },
                        albumArtist = FavoriteEntityNormalizer.resolveAlbumArtist(rep),
                        albumArtUrl = list.firstNotNullOfOrNull { it.albumTrack.albumImageUrl },
                        albumTotalTracks = list.mapNotNull { it.albumTrack.albumTotalTracks }.maxOrNull(),
                        candidates = list.sortedWith(
                            compareBy<SingleToAlbumCandidate> { it.isDismissed }
                                .thenBy { it.tierKey }
                                .thenBy { it.singleTrack.name.lowercase(Locale.US) },
                        ),
                    )
                }
                .sortedWith(
                    compareByDescending<AlbumUpgradeGroup> { it.uniqueSingleCount }
                        .thenBy { it.albumName.lowercase(Locale.US) },
                )
        }
    }
}
