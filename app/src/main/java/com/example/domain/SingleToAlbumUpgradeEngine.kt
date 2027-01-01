package com.example.domain

import com.example.data.api.NormalizedAlbum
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
        val discoveredStudioTracks: List<NormalizedTrack> = emptyList(),
    )

    suspend fun runScan(
        accessToken: String?,
        settings: AppSettings,
        forceRescan: Boolean,
        recentOnlyCutoffYear: Int? = null,
        onProgress: (AlbumUpgradeScanProgress) -> Unit = {},
    ): AlbumUpgradeScanSummary {
        onProgress(AlbumUpgradeScanProgress(phaseLabel = "Loading cached playlists…"))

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
        val localSmallReleaseOccurrences = allSourceEntries.filter { entry ->
            isSmallReleaseCandidateForLocalPass(entry.track)
        }
        val effectiveOccurrences = allSourceEntries.filter { entry ->
            isCandidateSingleOrWaterfall(entry.track)
        }

        val uniqueCandidateSingleCount = effectiveOccurrences.map { it.track.id }.distinct().size

        // Step 2: 0-API local pass (includes <=6-track mini-albums/EPs folding into larger LPs)
        onProgress(
            AlbumUpgradeScanProgress(
                phaseLabel = "Checking local library for album versions…",
                totalSingles = uniqueCandidateSingleCount,
            ),
        )
        val localCandidates = findUpgradesLocalPass(
            singleOccurrences = localSmallReleaseOccurrences,
            studioAlbumPool = localStudioPool,
            trackIdsByTierKey = trackIdsByTierKey,
            preferredAlbumKeys = preferredAlbumKeys,
        )
        val localMatchedSingleIds = localCandidates.map { it.singleTrack.id }.toSet()

        if (forceRescan && recentOnlyCutoffYear == null) {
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
        val protectedCheckedIds = (cacheState.candidates.map { it.singleTrack.id } +
            cacheState.dismissedSingleIds +
            refreshedDbTracks.asSequence().filter { !it.resolvedAlbumId.isNullOrBlank() }.map { it.trackId }).toSet()
        val alreadyCheckedIds = when {
            forceRescan && recentOnlyCutoffYear == null -> protectedCheckedIds
            recentOnlyCutoffYear != null -> {
                // Only re-scan recent unmatched singles (releaseYear >= cutoff or unknown)
                (storeCheckedIds + dbCheckedIds).filterTo(HashSet()) { id ->
                    if (id in protectedCheckedIds) return@filterTo true
                    val yr = dbTrackById[id]?.releaseYear
                    yr != null && yr < recentOnlyCutoffYear
                }
            }
            else -> storeCheckedIds + dbCheckedIds
        }
        val existingCandidateSingleIds = cacheState.candidates.map { it.singleTrack.id }.toSet()

        // One-time back-sync: if AlbumUpgradeStore already had checked IDs from prior runs, mirror
        // them into Room DB (`track_elo.albumUpgradeCheckedAt`) so they survive cache clears.
        val missingInDbChecked = storeCheckedIds.filter { id ->
            val row = dbTrackById[id]
            row != null && row.albumUpgradeCheckedAt == null
        }
        if (!forceRescan && recentOnlyCutoffYear == null && missingInDbChecked.isNotEmpty()) {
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
                        RemoteSearchOutcome(match = pooledMatch)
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
                            }
                        }
                    }

                    // Persist incrementally every 5 singles so progress survives process death
                    if ((idx + 1) % 5 == 0) {
                        persistProgress()
                    }
                }
            }

            // Also resolve standard-edition track counts for unresolved deluxe-only albums (e.g.,
            // "Songs About Jane: 10th Anniversary Edition" 29 tracks -> standard 12-track LP) so
            // Album Score uses the true canonical LP track count when the saved tracks exist on it.
            if (!settings.mockDevModeEnabled && !accessToken.isNullOrBlank()) {
                val deluxeResolutions = resolveUnresolvedDeluxeAlbumsInPass(
                    dbTracks = refreshedDbTracks,
                    resolvedUpdates = resolvedUpdates,
                    accessToken = accessToken,
                    onApiCall = { apiCallsMade += 1 },
                    onProgress = { albumTitle ->
                        onProgress(
                            AlbumUpgradeScanProgress(
                                phaseLabel = "Checking standard edition for \"$albumTitle\"…",
                                scannedSingles = singlesToScanRemotely.size,
                                totalSingles = singlesToScanRemotely.size,
                                foundCount = allCandidatesById.values.map { it.singleTrack.id }.distinct().size,
                                apiCallsMade = apiCallsMade,
                            ),
                        )
                    },
                )
                for (updatedRow in deluxeResolutions) {
                    resolvedUpdates[updatedRow.trackId] = updatedRow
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
            return RemoteSearchOutcome(null)
        }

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
                return RemoteSearchOutcome(best, harvestedStudio)
            }
            val wasIsrcQuery = query.startsWith("isrc:", ignoreCase = true)
            if (!shouldTryNextFallbackQuery(qIdx, results.size, wasIsrcQuery = wasIsrcQuery)) {
                break
            }
        }
        return RemoteSearchOutcome(null, harvestedStudio)
    }

    private suspend fun resolveUnresolvedDeluxeAlbumsInPass(
        dbTracks: List<TrackEloEntity>,
        resolvedUpdates: Map<String, TrackEloEntity>,
        accessToken: String,
        onApiCall: () -> Unit,
        onProgress: (String) -> Unit,
    ): List<TrackEloEntity> {
        val buckets = LinkedHashMap<String, MutableList<TrackEloEntity>>()
        for (raw in dbTracks) {
            val row = resolvedUpdates[raw.trackId] ?: raw
            val key = FavoriteEntityNormalizer.canonicalAlbumKeyForTrack(row) ?: continue
            buckets.getOrPut(key) { mutableListOf() }.add(row)
        }

        val updated = mutableListOf<TrackEloEntity>()
        var checkedAlbums = 0
        for ((_, tracks) in buckets) {
            if (checkedAlbums >= MAX_DELUXE_RESOLUTIONS_PER_SCAN) break
            // Only resolve albums where EVERY saved track is still on an expanded/deluxe edition
            // (no standard non-expanded edition track in library) and track count exceeds 14.
            val allExpanded = tracks.isNotEmpty() && tracks.all { t ->
                val effName = FavoriteEntityNormalizer.effectiveAlbumName(t)
                val effTotal = FavoriteEntityNormalizer.effectiveAlbumTotalTracks(t) ?: 0
                FavoriteEntityNormalizer.isExpandedEditionTitle(effName) && effTotal > EntityScoreCalculator.ALBUM_DELUXE_CORE_CAP_TRACKS
            }
            if (!allExpanded) continue
            // Skip albums we already tried resolving via standard-edition check
            if (tracks.any { it.albumUpgradeCheckedAt != null && it.resolvedAlbumId == null && (it.albumTotalTracks ?: 0) > EntityScoreCalculator.ALBUM_DELUXE_CORE_CAP_TRACKS }) {
                continue
            }

            val sample = tracks.first()
            val cleanBaseName = FavoriteEntityNormalizer.stripEditionSuffixes(
                FavoriteEntityNormalizer.effectiveAlbumName(sample).orEmpty(),
            )
            val albumArtist = FavoriteEntityNormalizer.resolveAlbumArtist(sample)
            if (cleanBaseName.isBlank() || albumArtist.isBlank()) continue

            checkedAlbums += 1
            onProgress(cleanBaseName)
            val res = resolveStandardEditionTracksForDeluxeAlbum(
                baseAlbumName = cleanBaseName,
                albumArtist = albumArtist,
                deluxeTracks = tracks,
                accessToken = accessToken,
                onApiCall = onApiCall,
            )
            updated.addAll(res.updatedTracks)
        }
        return updated
    }

    internal data class DeluxeStandardResolution(
        val standardAlbum: NormalizedAlbum?,
        val updatedTracks: List<TrackEloEntity>,
        val matchedTrackCount: Int,
    )

    internal suspend fun resolveStandardEditionTracksForDeluxeAlbum(
        baseAlbumName: String,
        albumArtist: String,
        deluxeTracks: List<TrackEloEntity>,
        accessToken: String,
        onApiCall: () -> Unit = {},
    ): DeluxeStandardResolution {
        val deluxeMaxTotal = deluxeTracks
            .mapNotNull { FavoriteEntityNormalizer.effectiveAlbumTotalTracks(it) }
            .minOrNull() ?: return DeluxeStandardResolution(null, emptyList(), 0)
        val nowMs = System.currentTimeMillis()
        delay(SEARCH_PACE_DELAY_MS)
        onApiCall()
        val albumHits = runCatching {
            apiClient.searchAlbums(
                accessToken = accessToken,
                query = "$baseAlbumName $albumArtist",
                limit = SpotifyApiClient.MAX_SEARCH_LIMIT,
            )
        }.getOrDefault(emptyList())

        val stdAlbum = chooseStandardEditionAlbum(
            baseAlbumName = baseAlbumName,
            albumArtist = albumArtist,
            deluxeTrackCount = deluxeMaxTotal,
            candidates = albumHits,
        )
        if (stdAlbum == null || stdAlbum.totalTracks == null) {
            // Mark checked so we don't repeat this search on every scan
            val stamped = deluxeTracks.map { it.copy(albumUpgradeCheckedAt = nowMs) }
            return DeluxeStandardResolution(null, stamped, 0)
        }

        // Verify the saved songs actually appear on the standard edition LP (1 API call)
        val syntheticParent = NormalizedTrack(
            id = "std_album_${stdAlbum.id}",
            uri = "spotify:album:${stdAlbum.id}",
            name = stdAlbum.name,
            artists = stdAlbum.albumArtist.ifBlank { albumArtist },
            artistNames = listOf(stdAlbum.albumArtist.ifBlank { albumArtist }),
            albumName = stdAlbum.name,
            albumArtist = stdAlbum.albumArtist.ifBlank { albumArtist },
            albumId = stdAlbum.id,
            albumTotalTracks = stdAlbum.totalTracks,
            albumType = "album",
            albumImageUrl = stdAlbum.imageUrl,
        )
        delay(SEARCH_PACE_DELAY_MS)
        onApiCall()
        val stdTracks = runCatching {
            apiClient.fetchAlbumTracks(
                accessToken = accessToken,
                albumId = stdAlbum.id,
                parentAlbumTrack = syntheticParent,
            )
        }.getOrDefault(emptyList())

        val updatedRows = mutableListOf<TrackEloEntity>()
        var matchedCount = 0
        for (row in deluxeTracks) {
            val nt = row.toNormalizedTrack()
            val existsOnStandard = stdTracks.any { stdTrack ->
                matchTrackOnStandardEdition(nt, stdTrack)
            }
            if (existsOnStandard) {
                matchedCount += 1
                updatedRows.add(
                    row.copy(
                        resolvedAlbumId = stdAlbum.id,
                        resolvedAlbumName = stdAlbum.name,
                        resolvedAlbumArtist = stdAlbum.albumArtist.ifBlank { albumArtist },
                        resolvedAlbumTotalTracks = stdAlbum.totalTracks,
                        resolvedAlbumArtUrl = stdAlbum.imageUrl ?: row.resolvedAlbumArtUrl,
                        albumUpgradeCheckedAt = nowMs,
                    ),
                )
            } else {
                updatedRows.add(row.copy(albumUpgradeCheckedAt = nowMs))
            }
        }
        return DeluxeStandardResolution(
            standardAlbum = if (matchedCount > 0) stdAlbum else null,
            updatedTracks = updatedRows,
            matchedTrackCount = matchedCount,
        )
    }

    internal suspend fun loadConfiguredTierEntries(settings: AppSettings): List<TierTrackEntry> {
        val config = settings.playlistConfig.sanitized()
        val tiers = if (settings.isSinglePlaylistMode) {
            val id = settings.effectiveSinglePlaylistId.trim().ifBlank { return emptyList() }
            listOf(Triple("tier1", "Main Playlist", id))
        } else {
            buildList {
                if (config.tier1Id.isNotBlank()) add(Triple("tier1", "Tier 1", config.tier1Id))
                if (settings.tierCount >= 2 && config.tier2Id.isNotBlank()) add(Triple("tier2", "Tier 2", config.tier2Id))
                if (settings.tierCount >= 3 && config.tier3Id.isNotBlank()) add(Triple("tier3", "Tier 3", config.tier3Id))
                if (settings.tierCount >= 4 && config.tier4Id.isNotBlank()) add(Triple("tier4", "Tier 4", config.tier4Id))
            }
        }

        val cacheCoordinator = com.example.data.store.PlaylistCacheCoordinator(cacheStore, snapshotCache)
        val entries = mutableListOf<TierTrackEntry>()
        for ((tierKey, tierLabel, playlistId) in tiers) {
            val tracks = cacheCoordinator.getFreshestLocalTracks(playlistId).orEmpty()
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

    internal suspend fun loadAllSnapshotTracks(tierEntries: List<TierTrackEntry>): List<NormalizedTrack> {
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

    internal fun buildLocalStudioPool(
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

    internal fun tierPlaylistIdForNumber(tier: Int, settings: AppSettings): String? {
        if (settings.isSinglePlaylistMode) {
            return settings.effectiveSinglePlaylistId.trim().takeIf { it.isNotBlank() }
        }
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

    internal fun TrackEloEntity.toNormalizedTrack(): NormalizedTrack = NormalizedTrack(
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
        const val ISRC_MISMATCH_DURATION_TOLERANCE_MS = 2500L
        const val SEARCH_PACE_DELAY_MS = 180L
        private const val WATERFALL_MAX_TRACKS = 10
        private const val LOCAL_MINI_ALBUM_MAX_TRACKS = 6
        private const val MAX_DELUXE_RESOLUTIONS_PER_SCAN = 12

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
         * Broader 0-API local pass filter: includes all [isCandidateSingleOrWaterfall] tracks PLUS
         * small mini-albums / EPs (<= 6 tracks, e.g. K-pop mini-albums like "Touch" later folded
         * into a 13-track LP like "Hush") so they link to larger local studio LPs at 0 API cost.
         */
        fun isSmallReleaseCandidateForLocalPass(track: NormalizedTrack): Boolean {
            if (track.isLocal || track.id.isBlank()) return false
            if (isCandidateSingleOrWaterfall(track)) return true
            val typeNorm = track.albumType.trim().lowercase(Locale.US)
            if (typeNorm == "compilation") return false
            val total = track.albumTotalTracks
            if (total != null && total in 1..LOCAL_MINI_ALBUM_MAX_TRACKS) return true
            if (FavoriteEntityNormalizer.isSingleOrEpTitle(track.albumName)) return true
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
         * Short-circuits fallback search queries whenever Spotify already returned hits for a
         * title+artist query (meaning Spotify parsed the query fine and no studio LP exists for that
         * recording). An `isrc:` query that returned only the single itself (0 valid studio LP
         * matches) ALWAYS falls through to the title+artist query so tracks re-issued onto studio
         * albums under a new ISRC (common in K-pop mini-album -> LP folds) are still discovered.
         */
        fun shouldTryNextFallbackQuery(
            queryIndex: Int,
            previousHitCount: Int,
            wasIsrcQuery: Boolean = false,
        ): Boolean {
            if (wasIsrcQuery) return true
            return previousHitCount == 0 && queryIndex < 2
        }

        fun isValidStudioAlbumTarget(track: NormalizedTrack): Boolean {
            if (track.isLocal || track.id.isBlank() || track.uri.isBlank()) return false
            val albumName = track.albumName.trim()
            if (albumName.isEmpty()) return false

            val typeNorm = track.albumType.trim().lowercase(Locale.US)
            if (typeNorm == "single" || typeNorm == "compilation") return false
            if (isSingleTrack(track.albumType, track.albumTotalTracks, albumName)) return false

            val total = track.albumTotalTracks
            if (total == null || total < 4) return false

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
            allowMissingDuration: Boolean = false,
        ): SingleToAlbumMatchBasis? {
            if (single.id == candidate.id) return null
            if (!single.albumId.isNullOrBlank() && single.albumId == candidate.albumId) return null
            if (!isValidStudioAlbumTarget(candidate)) return null

            // Prevent single-to-single, duplicate release, and same-album deluxe swaps:
            // If the normalized base album name matches, reject unless the source is an explicit
            // single upgrading to a verified full studio album with strictly more tracks.
            val isExplicitSingle = isSingleTrack(single.albumType, single.albumTotalTracks, single.albumName)
            val srcAlbumNorm = FavoriteEntityNormalizer.normalizeToken(
                FavoriteEntityNormalizer.stripEditionSuffixes(single.albumName),
            )
            val candAlbumNorm = FavoriteEntityNormalizer.normalizeToken(
                FavoriteEntityNormalizer.stripEditionSuffixes(candidate.albumName),
            )
            val srcTotal = single.albumTotalTracks
            val candTotal = candidate.albumTotalTracks
            if (srcAlbumNorm.isNotEmpty() && srcAlbumNorm == candAlbumNorm) {
                if (!isExplicitSingle) return null
                if (candTotal == null || candTotal < 4 || candTotal <= (srcTotal ?: 1)) return null
            }
            if (!isExplicitSingle && srcTotal != null && candTotal != null && candTotal <= srcTotal) {
                return null
            }

            val singleIsrc = single.isrc?.trim()?.uppercase(Locale.US)?.takeIf { it.isNotEmpty() }
            val candIsrc = candidate.isrc?.trim()?.uppercase(Locale.US)?.takeIf { it.isNotEmpty() }

            // Pass 1: Exact ISRC match (highest confidence)
            if (singleIsrc != null && candIsrc != null && singleIsrc == candIsrc) {
                return SingleToAlbumMatchBasis.ISRC
            }

            // Pass 2: Normalized title + credited artist + variant safety + duration verification.
            // When both tracks have differing ISRCs (e.g., an earlier mini-album/EP track re-issued
            // onto a full LP under a new ISRC), use a tighter +/- 2.5s duration tolerance so exact
            // studio masters still match while genuinely different edits/recordings stay rejected.
            val durationToleranceMs = if (singleIsrc != null && candIsrc != null) {
                ISRC_MISMATCH_DURATION_TOLERANCE_MS
            } else {
                DURATION_TOLERANCE_MS
            }
            return matchByTitleArtistVariantDuration(
                source = single,
                candidate = candidate,
                durationToleranceMs = durationToleranceMs,
                allowMissingDuration = allowMissingDuration && !(singleIsrc != null && candIsrc != null),
            )
        }

        internal fun matchByTitleArtistVariantDuration(
            source: NormalizedTrack,
            candidate: NormalizedTrack,
            durationToleranceMs: Long = DURATION_TOLERANCE_MS,
            allowMissingDuration: Boolean = false,
        ): SingleToAlbumMatchBasis? {
            if (!VersionDuplicateDetector.titlesMatch(source.name, candidate.name)) return null

            val singleVariant = VersionDuplicateDetector.extractVariantSignature(source.name, source.albumName)
            val candVariant = VersionDuplicateDetector.extractVariantSignature(candidate.name, candidate.albumName)
            if (singleVariant != candVariant) return null

            val singlePrimary = VersionDuplicateDetector.normalizePrimaryArtist(source.artists)
            val candPrimary = VersionDuplicateDetector.normalizePrimaryArtist(candidate.artists)
            val singleArtistTokens = FavoriteEntityNormalizer.extractCreditedArtists(source)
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

            val singleDur = source.durationMs
            val candDur = candidate.durationMs
            if (singleDur == null || singleDur <= 0L || candDur == null || candDur <= 0L) {
                if (!allowMissingDuration) return null
            } else if (abs(singleDur - candDur) > durationToleranceMs) {
                return null
            }

            return SingleToAlbumMatchBasis.TITLE_DURATION
        }

        /**
         * Permissive matcher for the explicit 1-song "Find Album / Live Version" picker: allows
         * swapping a song to a different live album upload (including same-album re-uploads like
         * label-change editions, standard LP vs deluxe, or single -> LP) as long as the target is
         * a valid studio album with a different track ID & album ID.
         */
        fun matchLiveVersionCandidate(
            source: NormalizedTrack,
            candidate: NormalizedTrack,
            allowMissingDuration: Boolean = true,
        ): SingleToAlbumMatchBasis? {
            if (source.id == candidate.id) return null
            if (!source.albumId.isNullOrBlank() && source.albumId == candidate.albumId) return null
            if (!isValidStudioAlbumTarget(candidate)) return null
            if (VersionDuplicateDetector.extractVariantSignature(source.name, source.albumName) !=
                VersionDuplicateDetector.extractVariantSignature(candidate.name, candidate.albumName)
            ) {
                return null
            }

            val sourceIsrc = source.isrc?.trim()?.uppercase(Locale.US)?.takeIf { it.isNotEmpty() }
            val candIsrc = candidate.isrc?.trim()?.uppercase(Locale.US)?.takeIf { it.isNotEmpty() }
            if (sourceIsrc != null && candIsrc != null && sourceIsrc == candIsrc) {
                return SingleToAlbumMatchBasis.ISRC
            }
            return matchByTitleArtistVariantDuration(
                source = source,
                candidate = candidate,
                durationToleranceMs = DURATION_TOLERANCE_MS,
                allowMissingDuration = allowMissingDuration,
            )
        }

        /**
         * Matcher for user-triggered Targeted Album Sync on a specific studio album: matches
         * library tracks from other releases into the targeted studio album using the same
         * ISRC + title/artist/variant/duration (±5s) rules as [matchLiveVersionCandidate],
         * without rejecting tracks just because their source release had >= tracks or an
         * alternate ISRC.
         */
        fun matchTargetedAlbumCandidate(
            source: NormalizedTrack,
            candidate: NormalizedTrack,
            allowMissingDuration: Boolean = true,
        ): SingleToAlbumMatchBasis? = matchLiveVersionCandidate(
            source = source,
            candidate = candidate,
            allowMissingDuration = allowMissingDuration,
        )

        /**
         * Picks the best canonical non-expanded standard LP matching [baseAlbumName] & [albumArtist]
         * with strictly fewer tracks than [deluxeTrackCount] (e.g. 12-track "Songs About Jane" for
         * the 29-track "Songs About Jane: 10th Anniversary Edition").
         */
        fun chooseStandardEditionAlbum(
            baseAlbumName: String,
            albumArtist: String,
            deluxeTrackCount: Int,
            candidates: List<NormalizedAlbum>,
        ): NormalizedAlbum? {
            val targetKey = FavoriteEntityNormalizer.canonicalAlbumKey(albumArtist, baseAlbumName)
            val valid = candidates.filter { cand ->
                if (!cand.albumType.equals("album", ignoreCase = true)) return@filter false
                val total = cand.totalTracks ?: return@filter false
                if (total < EntityScoreCalculator.ALBUM_EP_FLOOR_TRACKS || total >= deluxeTrackCount) return@filter false
                if (FavoriteEntityNormalizer.isExpandedEditionTitle(cand.name)) return@filter false
                if (FavoriteEntityNormalizer.isSingleOrEpTitle(cand.name)) return@filter false
                if (COMPILATION_TITLE_REGEX.containsMatchIn(cand.name)) return@filter false
                val candArtist = cand.albumArtist.ifBlank { albumArtist }
                FavoriteEntityNormalizer.canonicalAlbumKey(candArtist, cand.name) == targetKey
            }
            if (valid.isEmpty()) return null
            // Prefer non-remastered clean title matching the standard LP (typical 8-16 tracks, smallest valid LP)
            return valid.sortedWith(
                compareBy<NormalizedAlbum> { it.totalTracks ?: Int.MAX_VALUE }
                    .thenBy { it.name.length },
            ).first()
        }

        /**
         * Checks whether a saved deluxe-edition track exists on a candidate standard-edition LP
         * tracklist (same ISRC or same normalized base title + artist + variant + duration ±5s).
         */
        fun matchTrackOnStandardEdition(
            savedTrack: NormalizedTrack,
            standardAlbumTrack: NormalizedTrack,
        ): Boolean {
            val savedIsrc = savedTrack.isrc?.trim()?.uppercase(Locale.US)?.takeIf { it.isNotEmpty() }
            val stdIsrc = standardAlbumTrack.isrc?.trim()?.uppercase(Locale.US)?.takeIf { it.isNotEmpty() }
            if (savedIsrc != null && stdIsrc != null && savedIsrc == stdIsrc) return true
            return matchByTitleArtistVariantDuration(
                source = savedTrack,
                candidate = standardAlbumTrack,
                durationToleranceMs = DURATION_TOLERANCE_MS,
            ) != null
        }

        fun chooseBestAlbumCandidate(
            single: NormalizedTrack,
            pool: List<NormalizedTrack>,
            preferredAlbumKeys: Set<String> = emptySet(),
            allowMissingDuration: Boolean = false,
        ): Pair<NormalizedTrack, SingleToAlbumMatchBasis>? {
            val matches = pool.mapNotNull { candidate ->
                val basis = matchSingleToAlbumTrack(
                    single = single,
                    candidate = candidate,
                    allowMissingDuration = allowMissingDuration,
                ) ?: return@mapNotNull null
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

        fun chooseBestTargetedAlbumCandidate(
            source: NormalizedTrack,
            pool: List<NormalizedTrack>,
            preferredAlbumKeys: Set<String> = emptySet(),
            allowMissingDuration: Boolean = true,
        ): Pair<NormalizedTrack, SingleToAlbumMatchBasis>? {
            val matches = pool.mapNotNull { candidate ->
                val basis = matchTargetedAlbumCandidate(
                    source = source,
                    candidate = candidate,
                    allowMissingDuration = allowMissingDuration,
                ) ?: return@mapNotNull null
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

        /**
         * Re-validates a cached upgrade candidate against the current studio-album and
         * same-album duplicate guards so stale matches disappear immediately without a rescan.
         */
        fun isValidUpgradeCandidate(candidate: SingleToAlbumCandidate): Boolean {
            if (
                matchSingleToAlbumTrack(
                    single = candidate.singleTrack,
                    candidate = candidate.albumTrack,
                    allowMissingDuration = true,
                ) != null
            ) {
                return true
            }
            // Retain cross-album targeted matches (e.g. from Targeted Album Sync where source
            // release had >= tracks or an alternate ISRC) while still rejecting same-album
            // duplicates and deluxe-edition swaps.
            val srcAlbumNorm = FavoriteEntityNormalizer.normalizeToken(
                FavoriteEntityNormalizer.stripEditionSuffixes(candidate.singleTrack.albumName),
            )
            val candAlbumNorm = FavoriteEntityNormalizer.normalizeToken(
                FavoriteEntityNormalizer.stripEditionSuffixes(candidate.albumTrack.albumName),
            )
            if (srcAlbumNorm.isNotEmpty() && srcAlbumNorm == candAlbumNorm) return false
            return matchTargetedAlbumCandidate(
                source = candidate.singleTrack,
                candidate = candidate.albumTrack,
                allowMissingDuration = true,
            ) != null
        }

        /**
         * Returns only valid studio-album upgrades where at least one *other* distinct song from
         * the target album is already in the user's library — either on the actual album in
         * `track_elo` or as another distinct single candidate that maps to the same target album.
         */
        fun filterEligibleCandidates(
            candidates: List<SingleToAlbumCandidate>,
            libraryTracks: List<TrackEloEntity>,
        ): List<SingleToAlbumCandidate> {
            if (candidates.isEmpty()) return emptyList()
            val validCandidates = candidates.filter { isValidUpgradeCandidate(it) }
            if (validCandidates.isEmpty()) return emptyList()

            val actualAlbumTrackIdsByAlbumId = HashMap<String, MutableSet<String>>()
            val actualAlbumTrackIdsByKey = HashMap<String, MutableSet<String>>()
            for (track in libraryTracks) {
                val rawAlbumName = track.albumName?.trim()?.takeIf { it.isNotEmpty() } ?: continue
                val typeNorm = track.albumType?.trim()?.lowercase(Locale.US).orEmpty()
                if (typeNorm == "single" || typeNorm == "compilation") continue
                if (isSingleTrack(track.albumType.orEmpty(), track.albumTotalTracks, rawAlbumName)) continue
                val total = track.albumTotalTracks
                if (total != null && total < 4) continue

                val rawAlbumArtist = track.albumArtist?.trim()?.takeIf { it.isNotEmpty() }
                    ?: FavoriteEntityNormalizer.extractCreditedArtists(track).firstOrNull()
                    ?: track.artist.trim()
                val artistNorm = rawAlbumArtist.trim().lowercase(Locale.US)
                if (artistNorm == "various artists" || artistNorm == "various") continue

                val rawAlbumId = track.albumId?.trim()?.takeIf { it.isNotEmpty() }
                if (rawAlbumId != null) {
                    actualAlbumTrackIdsByAlbumId.getOrPut(rawAlbumId) { mutableSetOf() }.add(track.trackId)
                }
                val rawKey = FavoriteEntityNormalizer.canonicalAlbumKey(rawAlbumArtist, rawAlbumName)
                if (rawKey != null) {
                    actualAlbumTrackIdsByKey.getOrPut(rawKey) { mutableSetOf() }.add(track.trackId)
                }
            }

            val candidateSingleIdsByAlbumKey = HashMap<String, MutableSet<String>>()
            for (c in validCandidates) {
                val key = c.targetAlbumCanonicalKey.ifBlank {
                    FavoriteEntityNormalizer.canonicalAlbumKeyForTrack(c.albumTrack).orEmpty()
                }
                if (key.isNotEmpty()) {
                    candidateSingleIdsByAlbumKey.getOrPut(key) { mutableSetOf() }.add(c.singleTrack.id)
                }
            }

            return validCandidates.filter { c ->
                val singleId = c.singleTrack.id
                val albumTrackId = c.albumTrack.id
                val candAlbumId = c.albumTrack.albumId?.trim()?.takeIf { it.isNotEmpty() }
                val targetKey = c.targetAlbumCanonicalKey.ifBlank {
                    FavoriteEntityNormalizer.canonicalAlbumKeyForTrack(c.albumTrack).orEmpty()
                }

                val hasOtherActualAlbumTrack =
                    (candAlbumId != null &&
                        actualAlbumTrackIdsByAlbumId[candAlbumId]?.any { it != singleId && it != albumTrackId } == true) ||
                        (targetKey.isNotEmpty() &&
                            actualAlbumTrackIdsByKey[targetKey]?.any { it != singleId && it != albumTrackId } == true)

                val hasOtherSingleCandidate =
                    targetKey.isNotEmpty() &&
                        candidateSingleIdsByAlbumKey[targetKey]?.any { it != singleId } == true

                hasOtherActualAlbumTrack || hasOtherSingleCandidate
            }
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
