package com.example.domain

import com.example.data.api.NormalizedTrack
import com.example.data.api.SpotifyApiClient
import com.example.data.db.FavoriteEntityElo
import com.example.data.db.RankerDao
import com.example.data.db.TrackEloEntity
import com.example.data.store.AlbumUpgradeStore
import com.example.data.store.AppSettings
import com.example.data.store.SingleToAlbumCandidate
import com.example.data.store.SingleToAlbumMatchBasis
import kotlinx.coroutines.delay

data class NewAlbumsLinkSummary(
    val albumsChecked: Int = 0,
    val singlesLinked: Int = 0,
    val apiCallsMade: Int = 0,
)

data class TargetedAlbumSyncResult(
    val albumName: String,
    val singlesLinked: Int,
    val standardEditionTracksResolved: Int? = null,
    val apiCallsMade: Int,
    val summaryMessage: String,
)

data class TargetedArtistScanResult(
    val artistName: String,
    val singlesScanned: Int,
    val matchesFound: Int,
    val apiCallsMade: Int,
    val summaryMessage: String,
)

/**
 * Targeted, low-API-call single/album version sync operations:
 * 1. Automatic new-album hook ([checkNewlyDiscoveredAlbums]) — when a library sync introduces a
 *    new studio album, checks all library singles/EPs by that artist against its tracklist in 1 call.
 * 2. Targeted Album sync ([syncTargetedAlbum]) — fetches 1 album's tracklist to link missing
 *    singles/mini-albums (e.g. Touch -> Hush) and resolves standard-edition LP track count if
 *    the album only has deluxe/anniversary tracks saved (e.g. Songs About Jane 29 -> 12).
 * 3. Targeted Artist scan ([scanArtistSingles]) — re-checks only one artist's unmatched singles.
 * 4. Targeted Song live-version lookup ([searchLiveVersionsForTrack]) — finds live Spotify studio
 *    album versions for any individual track (including older/re-uploaded album editions like Shoebox).
 */
class TargetedAlbumSyncHelper(
    private val apiClient: SpotifyApiClient,
    private val rankerDao: RankerDao,
    private val albumUpgradeStore: AlbumUpgradeStore,
    private val upgradeEngine: SingleToAlbumUpgradeEngine,
) {
    /**
     * Automatically links any library singles/EPs (even ones previously marked checked!) when a
     * newly synced studio album enters the library. Spends 0 API calls if the artist has no
     * unmatched singles in the library, or 1 `fetchAlbumTracks` call per qualifying new album.
     */
    suspend fun checkNewlyDiscoveredAlbums(
        newAlbumTracks: List<TrackEloEntity>,
        accessToken: String?,
        settings: AppSettings,
    ): NewAlbumsLinkSummary {
        if (newAlbumTracks.isEmpty() || settings.mockDevModeEnabled) return NewAlbumsLinkSummary()

        val newStudioByAlbumId = LinkedHashMap<String, TrackEloEntity>()
        for (track in newAlbumTracks) {
            val albId = track.albumId?.trim()?.takeIf { it.isNotEmpty() } ?: continue
            val nt = with(upgradeEngine) { track.toNormalizedTrack() }
            if (SingleToAlbumUpgradeEngine.isValidStudioAlbumTarget(nt)) {
                newStudioByAlbumId.putIfAbsent(albId, track)
            }
        }
        if (newStudioByAlbumId.isEmpty()) return NewAlbumsLinkSummary()

        val dbTracks = rankerDao.getAllTracksOnce()
        val dbById = dbTracks.associateBy { it.trackId }
        val tierEntries = upgradeEngine.loadConfiguredTierEntries(settings)
        val mergedOccurrences = buildMergedOccurrences(tierEntries, dbTracks, dbById, settings)
        val trackIdsByTierKey = mergedOccurrences.groupBy(
            keySelector = { it.tierKey },
            valueTransform = { it.track.id },
        ).mapValues { it.value.toSet() }

        val smallReleaseOccurrences = mergedOccurrences.filter {
            SingleToAlbumUpgradeEngine.isSmallReleaseCandidateForLocalPass(it.track)
        }
        if (smallReleaseOccurrences.isEmpty()) return NewAlbumsLinkSummary()

        val newlyLinkedCandidates = LinkedHashMap<String, SingleToAlbumCandidate>()
        val dbUpdates = LinkedHashMap<String, TrackEloEntity>()
        var albumsChecked = 0
        var apiCalls = 0
        val nowMs = System.currentTimeMillis()

        for ((albumId, repEntity) in newStudioByAlbumId) {
            val repNorm = with(upgradeEngine) { repEntity.toNormalizedTrack() }
            val albumArtistKey = VersionDuplicateDetector.normalizePrimaryArtist(
                FavoriteEntityNormalizer.resolveAlbumArtist(repEntity),
            )
            if (albumArtistKey.isEmpty()) continue

            val artistSingles = smallReleaseOccurrences.filter { occ ->
                val row = dbById[occ.track.id]
                val alreadyResolvedToThis = row?.resolvedAlbumId == albumId
                !alreadyResolvedToThis && matchesArtistKey(occ.track, albumArtistKey)
            }
            if (artistSingles.isEmpty()) continue

            albumsChecked += 1
            val albumPool = mutableListOf(repNorm)
            if (!accessToken.isNullOrBlank()) {
                runCatching {
                    delay(SingleToAlbumUpgradeEngine.SEARCH_PACE_DELAY_MS)
                    apiCalls += 1
                    apiClient.fetchAlbumTracks(
                        accessToken = accessToken,
                        albumId = albumId,
                        parentAlbumTrack = repNorm,
                    )
                }.onSuccess { fetched ->
                    albumPool.addAll(fetched)
                }
            }

            linkOccurrencesAgainstAlbumPool(
                occurrences = artistSingles,
                albumPool = albumPool,
                trackIdsByTierKey = trackIdsByTierKey,
                dbById = dbById,
                nowMs = nowMs,
                isLocalMatch = accessToken.isNullOrBlank(),
                outCandidates = newlyLinkedCandidates,
                outDbUpdates = dbUpdates,
            )
        }

        persistLinks(newlyLinkedCandidates, dbUpdates)
        return NewAlbumsLinkSummary(
            albumsChecked = albumsChecked,
            singlesLinked = newlyLinkedCandidates.values.map { it.singleTrack.id }.distinct().size,
            apiCallsMade = apiCalls,
        )
    }

    /**
     * Targeted 1-to-2 API call refresh for a single Favorite Album:
     * 1. Pulls the album's full tracklist and links any missing singles or small mini-album/EP
     *    tracks by that artist in your library (ignoring old `albumUpgradeCheckedAt` stamps).
     * 2. If all saved tracks for the album are from an expanded/deluxe edition (e.g. 29-track
     *    anniversary box set), looks up the standard non-deluxe LP and verifies the saved songs
     *    appear on it so Album Score uses the true standard LP track count.
     */
    suspend fun syncTargetedAlbum(
        albumEntity: FavoriteEntityElo,
        accessToken: String?,
        settings: AppSettings,
    ): TargetedAlbumSyncResult {
        val dbTracks = rankerDao.getAllTracksOnce()
        val dbById = dbTracks.associateBy { it.trackId }
        val albumLibraryTracks = EntityStatsHistoryBuilder.tracksForEntity(albumEntity, dbTracks)
        val tierEntries = upgradeEngine.loadConfiguredTierEntries(settings)
        val mergedOccurrences = buildMergedOccurrences(tierEntries, dbTracks, dbById, settings)
        val trackIdsByTierKey = mergedOccurrences.groupBy(
            keySelector = { it.tierKey },
            valueTransform = { it.track.id },
        ).mapValues { it.value.toSet() }

        val cleanAlbumName = FavoriteEntityNormalizer.stripEditionSuffixes(albumEntity.displayName)
            .ifBlank { albumEntity.displayName }
        val albumArtist = albumEntity.subtitle.ifBlank {
            albumLibraryTracks.firstOrNull()?.let { FavoriteEntityNormalizer.resolveAlbumArtist(it) }.orEmpty()
        }

        var apiCalls = 0
        var resolvedStandardTotal: Int? = null
        val dbUpdates = LinkedHashMap<String, TrackEloEntity>()
        val newlyLinkedCandidates = LinkedHashMap<String, SingleToAlbumCandidate>()
        val nowMs = System.currentTimeMillis()

        // Step 1: If all tracks in this album are on an expanded/deluxe edition, resolve standard LP
        val allExpanded = albumLibraryTracks.isNotEmpty() && albumLibraryTracks.all { t ->
            val effName = FavoriteEntityNormalizer.effectiveAlbumName(t)
            val effTotal = FavoriteEntityNormalizer.effectiveAlbumTotalTracks(t) ?: 0
            FavoriteEntityNormalizer.isExpandedEditionTitle(effName) &&
                effTotal > EntityScoreCalculator.ALBUM_DELUXE_CORE_CAP_TRACKS
        }
        var targetAlbumId: String? = null
        var targetParentTrack: NormalizedTrack? = null

        if (allExpanded && !settings.mockDevModeEnabled && !accessToken.isNullOrBlank() && albumArtist.isNotBlank()) {
            val stdRes = upgradeEngine.resolveStandardEditionTracksForDeluxeAlbum(
                baseAlbumName = cleanAlbumName,
                albumArtist = albumArtist,
                deluxeTracks = albumLibraryTracks,
                accessToken = accessToken,
                onApiCall = { apiCalls += 1 },
            )
            stdRes.updatedTracks.forEach { dbUpdates[it.trackId] = it }
            if (stdRes.standardAlbum != null) {
                resolvedStandardTotal = stdRes.standardAlbum.totalTracks
                targetAlbumId = stdRes.standardAlbum.id
                targetParentTrack = NormalizedTrack(
                    id = "std_${stdRes.standardAlbum.id}",
                    uri = "spotify:album:${stdRes.standardAlbum.id}",
                    name = stdRes.standardAlbum.name,
                    artists = stdRes.standardAlbum.albumArtist.ifBlank { albumArtist },
                    artistNames = listOf(stdRes.standardAlbum.albumArtist.ifBlank { albumArtist }),
                    albumName = stdRes.standardAlbum.name,
                    albumArtist = stdRes.standardAlbum.albumArtist.ifBlank { albumArtist },
                    albumId = stdRes.standardAlbum.id,
                    albumTotalTracks = stdRes.standardAlbum.totalTracks,
                    albumType = "album",
                    albumImageUrl = stdRes.standardAlbum.imageUrl ?: albumEntity.artworkUrl,
                )
            }
        }

        // Step 2: Determine target studio album ID and fetch full tracklist to link missing singles/EPs
        if (targetAlbumId == null) {
            val bestRep = albumLibraryTracks
                .sortedWith(
                    compareBy<TrackEloEntity> {
                        FavoriteEntityNormalizer.isExpandedEditionTitle(FavoriteEntityNormalizer.effectiveAlbumName(it))
                    }.thenByDescending { FavoriteEntityNormalizer.effectiveAlbumTotalTracks(it) ?: 0 },
                )
                .firstOrNull { !FavoriteEntityNormalizer.effectiveAlbumId(it).isNullOrBlank() }
            if (bestRep != null) {
                targetAlbumId = FavoriteEntityNormalizer.effectiveAlbumId(bestRep)
                targetParentTrack = with(upgradeEngine) { bestRep.toNormalizedTrack() }.copy(
                    albumId = targetAlbumId,
                    albumName = FavoriteEntityNormalizer.effectiveAlbumName(bestRep).orEmpty(),
                    albumArtist = FavoriteEntityNormalizer.resolveAlbumArtist(bestRep),
                    albumTotalTracks = FavoriteEntityNormalizer.effectiveAlbumTotalTracks(bestRep),
                    albumType = "album",
                    albumImageUrl = FavoriteEntityNormalizer.effectiveAlbumArtUrl(bestRep),
                )
            }
        }

        if (targetAlbumId == null && !settings.mockDevModeEnabled && !accessToken.isNullOrBlank() && albumArtist.isNotBlank()) {
            delay(SingleToAlbumUpgradeEngine.SEARCH_PACE_DELAY_MS)
            apiCalls += 1
            val hits = runCatching {
                apiClient.searchAlbums(accessToken = accessToken, query = "$cleanAlbumName $albumArtist")
            }.getOrDefault(emptyList())
            val bestAlb = hits.firstOrNull { cand ->
                cand.albumType.equals("album", ignoreCase = true) &&
                    FavoriteEntityNormalizer.canonicalAlbumKey(
                        cand.albumArtist.ifBlank { albumArtist },
                        cand.name,
                    ) == albumEntity.entityKey
            }
            if (bestAlb != null) {
                targetAlbumId = bestAlb.id
                targetParentTrack = NormalizedTrack(
                    id = "alb_${bestAlb.id}",
                    uri = "spotify:album:${bestAlb.id}",
                    name = bestAlb.name,
                    artists = bestAlb.albumArtist.ifBlank { albumArtist },
                    artistNames = listOf(bestAlb.albumArtist.ifBlank { albumArtist }),
                    albumName = bestAlb.name,
                    albumArtist = bestAlb.albumArtist.ifBlank { albumArtist },
                    albumId = bestAlb.id,
                    albumTotalTracks = bestAlb.totalTracks,
                    albumType = "album",
                    albumImageUrl = bestAlb.imageUrl ?: albumEntity.artworkUrl,
                )
            }
        }

        val albumPool = mutableListOf<NormalizedTrack>()
        for (t in albumLibraryTracks) {
            albumPool.add(with(upgradeEngine) { t.toNormalizedTrack() })
        }
        var fetchedTrackCount = 0
        var fetchErrorMessage: String? = null
        if (targetAlbumId != null && targetParentTrack != null && !settings.mockDevModeEnabled && !accessToken.isNullOrBlank()) {
            runCatching {
                delay(SingleToAlbumUpgradeEngine.SEARCH_PACE_DELAY_MS)
                apiCalls += 1
                apiClient.fetchAlbumTracks(
                    accessToken = accessToken,
                    albumId = targetAlbumId,
                    parentAlbumTrack = targetParentTrack,
                )
            }.onSuccess { fetched ->
                fetchedTrackCount = fetched.size
                albumPool.addAll(fetched)
            }.onFailure { err ->
                fetchErrorMessage = err.message
            }
        }

        // Fallback: if the stored albumId failed or returned fewer than 4 tracks (e.g. obsolete or
        // regional upload), look up the current live studio LP via Spotify search and fetch its tracklist.
        if (fetchedTrackCount < 4 && !settings.mockDevModeEnabled && !accessToken.isNullOrBlank() && albumArtist.isNotBlank()) {
            val liveAlb = runCatching {
                delay(SingleToAlbumUpgradeEngine.SEARCH_PACE_DELAY_MS)
                apiCalls += 1
                apiClient.searchAlbums(accessToken = accessToken, query = "$cleanAlbumName $albumArtist")
            }.getOrDefault(emptyList())
                .filter { cand ->
                    cand.id != targetAlbumId &&
                        cand.albumType.equals("album", ignoreCase = true) &&
                        (cand.totalTracks ?: 0) >= 4 &&
                        FavoriteEntityNormalizer.canonicalAlbumKey(
                            cand.albumArtist.ifBlank { albumArtist },
                            cand.name,
                        ) == albumEntity.entityKey
                }
                .sortedWith(
                    compareBy<com.example.data.api.NormalizedAlbum> {
                        FavoriteEntityNormalizer.isExpandedEditionTitle(it.name)
                    }.thenByDescending { it.totalTracks ?: 0 },
                )
                .firstOrNull()

            if (liveAlb != null) {
                val liveParent = NormalizedTrack(
                    id = "alb_${liveAlb.id}",
                    uri = "spotify:album:${liveAlb.id}",
                    name = liveAlb.name,
                    artists = liveAlb.albumArtist.ifBlank { albumArtist },
                    artistNames = listOf(liveAlb.albumArtist.ifBlank { albumArtist }),
                    albumName = liveAlb.name,
                    albumArtist = liveAlb.albumArtist.ifBlank { albumArtist },
                    albumId = liveAlb.id,
                    albumTotalTracks = liveAlb.totalTracks,
                    albumType = "album",
                    albumImageUrl = liveAlb.imageUrl ?: albumEntity.artworkUrl,
                )
                runCatching {
                    delay(SingleToAlbumUpgradeEngine.SEARCH_PACE_DELAY_MS)
                    apiCalls += 1
                    apiClient.fetchAlbumTracks(
                        accessToken = accessToken,
                        albumId = liveAlb.id,
                        parentAlbumTrack = liveParent,
                    )
                }.onSuccess { fetched ->
                    fetchedTrackCount = maxOf(fetchedTrackCount, fetched.size)
                    fetchErrorMessage = null
                    albumPool.addAll(fetched)
                }
            }
        }

        // Check ALL non-local library tracks by this artist not already grouped into this album
        // (including EPs, 7+ track special editions, compilations, or rows missing albumTotalTracks).
        // Uses the same ISRC + title/artist/variant/duration matcher as "Find Album / Live Version".
        val albumArtistKey = VersionDuplicateDetector.normalizePrimaryArtist(albumArtist)
        val candidateOccurrences = mergedOccurrences.filter { occ ->
            !occ.track.isLocal &&
                dbById[occ.track.id]?.let { FavoriteEntityNormalizer.canonicalAlbumKeyForTrack(it) } != albumEntity.entityKey &&
                (albumArtistKey.isEmpty() || matchesArtistKey(occ.track, albumArtistKey))
        }

        linkOccurrencesAgainstAlbumPool(
            occurrences = candidateOccurrences,
            albumPool = albumPool,
            trackIdsByTierKey = trackIdsByTierKey,
            dbById = dbById,
            nowMs = nowMs,
            isLocalMatch = false,
            allowMissingDuration = true,
            useTargetedMatcher = true,
            outCandidates = newlyLinkedCandidates,
            outDbUpdates = dbUpdates,
        )

        // Step 2B: Spotify's `/albums/{id}/tracks` returns simplified tracks without `isrc`.
        // If unmatched tracks remain for this artist, try one quiet batch lookup to hydrate
        // `isrc` & `durationMs` on the album tracks and re-check against the hydrated pool.
        val afterPass1Matched = newlyLinkedCandidates.values.mapTo(HashSet()) { it.singleTrack.id }
        val afterPass1Remaining = candidateOccurrences.filter { it.track.id !in afterPass1Matched }
        if (afterPass1Remaining.isNotEmpty() && !settings.mockDevModeEnabled && !accessToken.isNullOrBlank()) {
            val missingIsrcIds = albumPool
                .asSequence()
                .filter { it.isrc.isNullOrBlank() && !it.isLocal && it.id.isNotBlank() }
                .map { it.id }
                .distinct()
                .take(SpotifyApiClient.MAX_BATCH_TRACK_LOOKUP)
                .toList()
            if (missingIsrcIds.isNotEmpty()) {
                val hydratedById = runCatching {
                    delay(SingleToAlbumUpgradeEngine.SEARCH_PACE_DELAY_MS)
                    apiCalls += 1
                    apiClient.fetchTracksMetadataBatch(
                        accessToken = accessToken,
                        trackIds = missingIsrcIds,
                        reportNonBlockingError = false,
                    )
                }.getOrDefault(emptyMap())
                if (hydratedById.isNotEmpty()) {
                    val hydratedPool = albumPool.map { t ->
                        val full = hydratedById[t.id] ?: return@map t
                        t.copy(
                            isrc = full.isrc?.takeIf { it.isNotBlank() } ?: t.isrc,
                            durationMs = full.durationMs?.takeIf { it > 0L } ?: t.durationMs,
                        )
                    }
                    linkOccurrencesAgainstAlbumPool(
                        occurrences = afterPass1Remaining,
                        albumPool = hydratedPool,
                        trackIdsByTierKey = trackIdsByTierKey,
                        dbById = dbById,
                        nowMs = nowMs,
                        isLocalMatch = false,
                        allowMissingDuration = true,
                        useTargetedMatcher = true,
                        outCandidates = newlyLinkedCandidates,
                        outDbUpdates = dbUpdates,
                    )
                }
            }
        }

        // Step 2C: Live-search parity fallback with "Find Album / Live Version".
        // Covers cases where `/v1/tracks?ids=` is restricted or the user's saved album tracks
        // come from an older/regional edition of this album while Spotify's live edition has the
        // missing song (e.g. Touch -> Hush). Prioritizes singles/EPs and caps calls tightly.
        val afterPass2Matched = newlyLinkedCandidates.values.mapTo(HashSet()) { it.singleTrack.id }
        val remainingBySingleId = candidateOccurrences
            .filter { it.track.id !in afterPass2Matched }
            .groupBy { it.track.id }
        if (remainingBySingleId.isNotEmpty() && !settings.mockDevModeEnabled && !accessToken.isNullOrBlank()) {
            val prioritized = remainingBySingleId.entries
                .sortedWith(
                    compareByDescending<Map.Entry<String, List<SingleToAlbumUpgradeEngine.TierTrackEntry>>> {
                        SingleToAlbumUpgradeEngine.isSmallReleaseCandidateForLocalPass(it.value.first().track)
                    }.thenByDescending { !it.value.first().track.isrc.isNullOrBlank() }
                        .thenBy { it.value.first().track.albumTotalTracks ?: Int.MAX_VALUE },
                )
                .take(MAX_TARGETED_ALBUM_TRACK_SEARCHES)

            for ((_, occs) in prioritized) {
                val rep = occs.first().track
                val queries = SingleToAlbumUpgradeEngine.buildSearchQueries(rep)
                if (queries.isEmpty()) continue
                val matchingAlbumHits = LinkedHashMap<String, NormalizedTrack>()
                for ((qIdx, q) in queries.withIndex()) {
                    delay(SingleToAlbumUpgradeEngine.SEARCH_PACE_DELAY_MS)
                    apiCalls += 1
                    val hits = runCatching {
                        apiClient.searchTracks(
                            accessToken = accessToken,
                            query = q,
                            limit = SpotifyApiClient.MAX_SEARCH_LIMIT,
                        )
                    }.getOrDefault(emptyList())
                    hits.filter { hit ->
                        FavoriteEntityNormalizer.canonicalAlbumKeyForTrack(hit) == albumEntity.entityKey
                    }.forEach { matchingAlbumHits.putIfAbsent(it.id, it) }
                    if (matchingAlbumHits.isNotEmpty() || qIdx >= 1) break
                }
                if (matchingAlbumHits.isEmpty()) continue
                val best = SingleToAlbumUpgradeEngine.chooseBestTargetedAlbumCandidate(
                    source = rep,
                    pool = matchingAlbumHits.values.toList(),
                    allowMissingDuration = true,
                ) ?: continue
                recordCandidateAndDbUpdate(
                    occs = occs,
                    albumTrack = best.first,
                    basis = best.second,
                    trackIdsByTierKey = trackIdsByTierKey,
                    dbById = dbById,
                    nowMs = nowMs,
                    isLocalMatch = false,
                    outCandidates = newlyLinkedCandidates,
                    outDbUpdates = dbUpdates,
                )
            }
        }

        persistLinks(newlyLinkedCandidates, dbUpdates)
        val linkedCount = newlyLinkedCandidates.values.map { it.singleTrack.id }.distinct().size
        val summary = buildString {
            when {
                linkedCount > 0 && resolvedStandardTotal != null ->
                    append("Linked $linkedCount song(s) to $cleanAlbumName & resolved standard edition ($resolvedStandardTotal tracks).")
                linkedCount > 0 ->
                    append("Linked $linkedCount missing song(s) to $cleanAlbumName — review in Audit to swap playlists.")
                resolvedStandardTotal != null ->
                    append("Resolved $cleanAlbumName standard edition ($resolvedStandardTotal tracks).")
                !fetchErrorMessage.isNullOrBlank() && fetchedTrackCount == 0 ->
                    append("Could not fetch $cleanAlbumName tracklist from Spotify: $fetchErrorMessage")
                else -> {
                    val trackInfo = if (fetchedTrackCount > 0) "$fetchedTrackCount tracks checked, " else ""
                    append("Checked $cleanAlbumName ($trackInfo$apiCalls API call${if (apiCalls == 1) "" else "s"}) — no missing singles or alternate standard edition found.")
                }
            }
        }
        return TargetedAlbumSyncResult(
            albumName = cleanAlbumName,
            singlesLinked = linkedCount,
            standardEditionTracksResolved = resolvedStandardTotal,
            apiCallsMade = apiCalls,
            summaryMessage = summary,
        )
    }

    /**
     * Targeted scan for one specific Artist: re-scans ONLY that artist's unmatched singles &
     * small-release tracks (ignoring old `albumUpgradeCheckedAt` stamps), using 1-call album
     * expansion so sibling singles resolve cleanly in minimal API calls.
     */
    suspend fun scanArtistSingles(
        artistEntity: FavoriteEntityElo,
        accessToken: String?,
        settings: AppSettings,
    ): TargetedArtistScanResult {
        val dbTracks = rankerDao.getAllTracksOnce()
        val dbById = dbTracks.associateBy { it.trackId }
        val tierEntries = upgradeEngine.loadConfiguredTierEntries(settings)
        val snapshotPool = upgradeEngine.loadAllSnapshotTracks(tierEntries)
        val mergedOccurrences = buildMergedOccurrences(tierEntries, dbTracks, dbById, settings)
        val trackIdsByTierKey = mergedOccurrences.groupBy(
            keySelector = { it.tierKey },
            valueTransform = { it.track.id },
        ).mapValues { it.value.toSet() }
        val localStudioPool = upgradeEngine.buildLocalStudioPool(snapshotPool, dbTracks)
        val preferredAlbumKeys = localStudioPool
            .mapNotNull { FavoriteEntityNormalizer.canonicalAlbumKeyForTrack(it) }
            .toSet()

        val artistKey = VersionDuplicateDetector.normalizePrimaryArtist(artistEntity.displayName)
        val artistSmallOccurrences = mergedOccurrences.filter { occ ->
            val row = dbById[occ.track.id]
            val alreadyResolved = !row?.resolvedAlbumId.isNullOrBlank()
            !alreadyResolved &&
                SingleToAlbumUpgradeEngine.isSmallReleaseCandidateForLocalPass(occ.track) &&
                matchesArtistKey(occ.track, artistKey)
        }
        if (artistSmallOccurrences.isEmpty()) {
            return TargetedArtistScanResult(
                artistName = artistEntity.displayName,
                singlesScanned = 0,
                matchesFound = 0,
                apiCallsMade = 0,
                summaryMessage = "No unmatched singles or EPs found for ${artistEntity.displayName}.",
            )
        }

        val newlyLinkedCandidates = LinkedHashMap<String, SingleToAlbumCandidate>()
        val dbUpdates = LinkedHashMap<String, TrackEloEntity>()
        val nowMs = System.currentTimeMillis()
        var apiCalls = 0

        // Pass 1: Local studio pool (0 API calls)
        linkOccurrencesAgainstAlbumPool(
            occurrences = artistSmallOccurrences,
            albumPool = localStudioPool,
            trackIdsByTierKey = trackIdsByTierKey,
            dbById = dbById,
            nowMs = nowMs,
            isLocalMatch = true,
            preferredAlbumKeys = preferredAlbumKeys,
            outCandidates = newlyLinkedCandidates,
            outDbUpdates = dbUpdates,
        )

        val locallyMatchedIds = newlyLinkedCandidates.values.map { it.singleTrack.id }.toSet()
        val remainingBySingleId = artistSmallOccurrences
            .filter { it.track.id !in locallyMatchedIds }
            .groupBy { it.track.id }

        if (!settings.mockDevModeEnabled && !accessToken.isNullOrBlank() && remainingBySingleId.isNotEmpty()) {
            val discoveredPool = LinkedHashMap<String, NormalizedTrack>()
            val expandedAlbumIds = HashSet<String>()

            for ((singleId, occs) in remainingBySingleId) {
                val rep = occs.first().track
                val pooled = if (discoveredPool.isNotEmpty()) {
                    SingleToAlbumUpgradeEngine.chooseBestAlbumCandidate(
                        single = rep,
                        pool = discoveredPool.values.toList(),
                        preferredAlbumKeys = preferredAlbumKeys,
                    )
                } else {
                    null
                }
                val match = pooled ?: run {
                    val queries = SingleToAlbumUpgradeEngine.buildSearchQueries(rep)
                    var found: Pair<NormalizedTrack, SingleToAlbumMatchBasis>? = null
                    for ((qIdx, q) in queries.withIndex()) {
                        delay(SingleToAlbumUpgradeEngine.SEARCH_PACE_DELAY_MS)
                        apiCalls += 1
                        val hits = apiClient.searchTracks(
                            accessToken = accessToken,
                            query = q,
                            limit = SpotifyApiClient.MAX_SEARCH_LIMIT,
                        )
                        hits.filter { SingleToAlbumUpgradeEngine.isValidStudioAlbumTarget(it) }
                            .forEach { discoveredPool.putIfAbsent(it.id, it) }
                        found = SingleToAlbumUpgradeEngine.chooseBestAlbumCandidate(rep, hits, preferredAlbumKeys)
                        if (found != null) break
                        if (!SingleToAlbumUpgradeEngine.shouldTryNextFallbackQuery(qIdx, hits.size, q.startsWith("isrc:", ignoreCase = true))) {
                            break
                        }
                    }
                    found
                }

                if (match != null) {
                    val (albumTrack, basis) = match
                    recordCandidateAndDbUpdate(
                        occs = occs,
                        albumTrack = albumTrack,
                        basis = basis,
                        trackIdsByTierKey = trackIdsByTierKey,
                        dbById = dbById,
                        nowMs = nowMs,
                        isLocalMatch = false,
                        outCandidates = newlyLinkedCandidates,
                        outDbUpdates = dbUpdates,
                    )
                    val albId = albumTrack.albumId?.takeIf { it.isNotBlank() }
                    if (albId != null && albId !in expandedAlbumIds && remainingBySingleId.size > 1) {
                        expandedAlbumIds.add(albId)
                        runCatching {
                            delay(SingleToAlbumUpgradeEngine.SEARCH_PACE_DELAY_MS)
                            apiCalls += 1
                            apiClient.fetchAlbumTracks(accessToken, albId, albumTrack)
                        }.onSuccess { fetched ->
                            fetched.forEach { discoveredPool.putIfAbsent(it.id, it) }
                        }
                    }
                }
            }
        }

        persistLinks(newlyLinkedCandidates, dbUpdates)
        val matchedCount = newlyLinkedCandidates.values.map { it.singleTrack.id }.distinct().size
        val scannedCount = artistSmallOccurrences.map { it.track.id }.distinct().size
        val msg = if (matchedCount > 0) {
            "Linked $matchedCount song(s) by ${artistEntity.displayName} to studio albums ($apiCalls API call${if (apiCalls == 1) "" else "s"}) — review in Audit to swap."
        } else {
            "Scanned $scannedCount single(s) by ${artistEntity.displayName} ($apiCalls API call${if (apiCalls == 1) "" else "s"}) — no new studio album versions found."
        }
        return TargetedArtistScanResult(
            artistName = artistEntity.displayName,
            singlesScanned = scannedCount,
            matchesFound = matchedCount,
            apiCallsMade = apiCalls,
            summaryMessage = msg,
        )
    }

    /**
     * Searches Spotify specifically for ONE track (1–2 API calls) and returns all matching live
     * studio album versions (including alternate live uploads of the same album like Shoebox,
     * standard LPs for deluxe tracks, or LPs for singles) ready to stage via [AlbumSwapPlanner].
     */
    suspend fun searchLiveVersionsForTrack(
        track: TrackEloEntity,
        accessToken: String?,
        settings: AppSettings,
    ): List<SingleToAlbumCandidate> {
        if (settings.mockDevModeEnabled || accessToken.isNullOrBlank()) return emptyList()
        val sourceNorm = with(upgradeEngine) { track.toNormalizedTrack() }
        val queries = SingleToAlbumUpgradeEngine.buildSearchQueries(sourceNorm)
        if (queries.isEmpty()) return emptyList()

        val hitsById = LinkedHashMap<String, NormalizedTrack>()
        for ((qIdx, q) in queries.withIndex()) {
            if (qIdx > 0) delay(SingleToAlbumUpgradeEngine.SEARCH_PACE_DELAY_MS)
            val hits = apiClient.searchTracks(
                accessToken = accessToken,
                query = q,
                limit = SpotifyApiClient.MAX_SEARCH_LIMIT,
            )
            hits.forEach { hitsById.putIfAbsent(it.id, it) }
            // Always run both ISRC + title/artist so alternate-ISRC live re-uploads also appear!
            if (qIdx >= 1) break
        }

        val tierKey = "tier${track.currentTier}"
        val tierLabel = if (settings.isSinglePlaylistMode) "Main Playlist" else "Tier ${track.currentTier}"
        val tierPlaylistId = upgradeEngine.tierPlaylistIdForNumber(track.currentTier, settings)

        val matched = hitsById.values.mapNotNull { candidate ->
            val basis = SingleToAlbumUpgradeEngine.matchLiveVersionCandidate(sourceNorm, candidate)
                ?: return@mapNotNull null
            candidate to basis
        }

        // Deduplicate by target albumId so each live album edition appears once
        val bestPerAlbumId = LinkedHashMap<String, Pair<NormalizedTrack, SingleToAlbumMatchBasis>>()
        val sorted = matched.sortedWith(
            compareByDescending<Pair<NormalizedTrack, SingleToAlbumMatchBasis>> { it.second == SingleToAlbumMatchBasis.ISRC }
                .thenBy { FavoriteEntityNormalizer.isExpandedEditionTitle(it.first.albumName) }
                .thenByDescending { it.first.albumTotalTracks ?: 0 }
                .thenBy { it.first.albumName.length },
        )
        for (pair in sorted) {
            val key = pair.first.albumId?.takeIf { it.isNotBlank() } ?: pair.first.id
            bestPerAlbumId.putIfAbsent(key, pair)
        }

        return bestPerAlbumId.values.map { (albumTrack, basis) ->
            val canonicalKey = FavoriteEntityNormalizer.canonicalAlbumKeyForTrack(albumTrack)
                ?: "album:unknown::${FavoriteEntityNormalizer.normalizeToken(albumTrack.albumName)}"
            SingleToAlbumCandidate(
                id = "${sourceNorm.id}:$tierKey:${albumTrack.id}",
                singleTrack = sourceNorm,
                albumTrack = albumTrack,
                matchBasis = basis,
                tierKey = tierKey,
                tierLabel = tierLabel,
                tierPlaylistId = tierPlaylistId,
                targetAlbumCanonicalKey = canonicalKey,
                isAlbumTrackAlreadyInPlaylist = false,
                isLocalMatch = false,
            )
        }
    }

    private fun buildMergedOccurrences(
        tierEntries: List<SingleToAlbumUpgradeEngine.TierTrackEntry>,
        dbTracks: List<TrackEloEntity>,
        dbById: Map<String, TrackEloEntity>,
        settings: AppSettings,
    ): List<SingleToAlbumUpgradeEngine.TierTrackEntry> {
        val result = ArrayList<SingleToAlbumUpgradeEngine.TierTrackEntry>(maxOf(tierEntries.size, dbTracks.size))
        val seenTrackIds = HashSet<String>(tierEntries.size)
        for (entry in tierEntries) {
            seenTrackIds.add(entry.track.id)
            val dbRow = dbById[entry.track.id]
            if (dbRow == null) {
                result.add(entry)
            } else {
                val merged = SingleToAlbumUpgradeEngine.mergeTrackWithDbMetadata(entry.track, dbRow)
                result.add(if (merged === entry.track) entry else entry.copy(track = merged))
            }
        }
        // Always include any Room DB tracks absent from cached tier snapshots so no library song is skipped.
        for (entity in dbTracks) {
            if (entity.trackId !in seenTrackIds && !VersionDuplicateDetector.isLocalTrack(entity)) {
                result.add(
                    SingleToAlbumUpgradeEngine.TierTrackEntry(
                        tierKey = "tier${entity.currentTier}",
                        tierLabel = if (settings.isSinglePlaylistMode) "Main Playlist" else "Tier ${entity.currentTier}",
                        tierPlaylistId = upgradeEngine.tierPlaylistIdForNumber(entity.currentTier, settings),
                        track = with(upgradeEngine) { entity.toNormalizedTrack() },
                    ),
                )
            }
        }
        return result
    }

    private fun matchesArtistKey(track: NormalizedTrack, artistKey: String): Boolean {
        if (artistKey.isEmpty()) return true
        val primary = VersionDuplicateDetector.normalizePrimaryArtist(track.artists)
        if (primary == artistKey) return true
        return FavoriteEntityNormalizer.extractCreditedArtists(track).any {
            FavoriteEntityNormalizer.normalizeToken(it) == artistKey
        }
    }

    private fun linkOccurrencesAgainstAlbumPool(
        occurrences: List<SingleToAlbumUpgradeEngine.TierTrackEntry>,
        albumPool: List<NormalizedTrack>,
        trackIdsByTierKey: Map<String, Set<String>>,
        dbById: Map<String, TrackEloEntity>,
        nowMs: Long,
        isLocalMatch: Boolean,
        preferredAlbumKeys: Set<String> = emptySet(),
        allowMissingDuration: Boolean = false,
        useTargetedMatcher: Boolean = false,
        outCandidates: MutableMap<String, SingleToAlbumCandidate>,
        outDbUpdates: MutableMap<String, TrackEloEntity>,
    ) {
        if (occurrences.isEmpty() || albumPool.isEmpty()) return
        val bySingleId = occurrences.groupBy { it.track.id }
        for ((_, occs) in bySingleId) {
            val rep = occs.first().track
            val best = if (useTargetedMatcher) {
                SingleToAlbumUpgradeEngine.chooseBestTargetedAlbumCandidate(
                    source = rep,
                    pool = albumPool,
                    preferredAlbumKeys = preferredAlbumKeys,
                    allowMissingDuration = allowMissingDuration,
                )
            } else {
                SingleToAlbumUpgradeEngine.chooseBestAlbumCandidate(
                    single = rep,
                    pool = albumPool,
                    preferredAlbumKeys = preferredAlbumKeys,
                    allowMissingDuration = allowMissingDuration,
                )
            } ?: continue
            recordCandidateAndDbUpdate(
                occs = occs,
                albumTrack = best.first,
                basis = best.second,
                trackIdsByTierKey = trackIdsByTierKey,
                dbById = dbById,
                nowMs = nowMs,
                isLocalMatch = isLocalMatch,
                outCandidates = outCandidates,
                outDbUpdates = outDbUpdates,
            )
        }
    }

    private fun recordCandidateAndDbUpdate(
        occs: List<SingleToAlbumUpgradeEngine.TierTrackEntry>,
        albumTrack: NormalizedTrack,
        basis: SingleToAlbumMatchBasis,
        trackIdsByTierKey: Map<String, Set<String>>,
        dbById: Map<String, TrackEloEntity>,
        nowMs: Long,
        isLocalMatch: Boolean,
        outCandidates: MutableMap<String, SingleToAlbumCandidate>,
        outDbUpdates: MutableMap<String, TrackEloEntity>,
    ) {
        val canonicalKey = FavoriteEntityNormalizer.canonicalAlbumKeyForTrack(albumTrack)
            ?: "album:unknown::${FavoriteEntityNormalizer.normalizeToken(albumTrack.albumName)}"
        for (occ in occs) {
            val cid = "${occ.track.id}:${occ.tierKey}:${albumTrack.id}"
            outCandidates[cid] = SingleToAlbumCandidate(
                id = cid,
                singleTrack = occ.track,
                albumTrack = albumTrack,
                matchBasis = basis,
                tierKey = occ.tierKey,
                tierLabel = occ.tierLabel,
                tierPlaylistId = occ.tierPlaylistId,
                targetAlbumCanonicalKey = canonicalKey,
                isAlbumTrackAlreadyInPlaylist = albumTrack.id in (trackIdsByTierKey[occ.tierKey] ?: emptySet()),
                isLocalMatch = isLocalMatch,
            )
        }
        val singleId = occs.first().track.id
        val existing = outDbUpdates[singleId] ?: dbById[singleId] ?: return
        val albumArtist = FavoriteEntityNormalizer.resolveAlbumArtist(albumTrack)
        val updated = existing.copy(
            resolvedAlbumId = albumTrack.albumId ?: existing.resolvedAlbumId,
            resolvedAlbumName = albumTrack.albumName.takeIf { it.isNotBlank() } ?: existing.resolvedAlbumName,
            resolvedAlbumArtist = albumArtist.takeIf { it.isNotBlank() } ?: existing.resolvedAlbumArtist,
            resolvedAlbumTotalTracks = albumTrack.albumTotalTracks?.takeIf { it > 0 } ?: existing.resolvedAlbumTotalTracks,
            resolvedAlbumArtUrl = albumTrack.albumImageUrl ?: existing.resolvedAlbumArtUrl,
            albumUpgradeCheckedAt = nowMs,
        )
        if (updated != existing) {
            outDbUpdates[singleId] = updated
        }
    }

    private suspend fun persistLinks(
        newCandidates: Map<String, SingleToAlbumCandidate>,
        dbUpdates: Map<String, TrackEloEntity>,
    ) {
        if (dbUpdates.isNotEmpty()) {
            rankerDao.upsertTracks(dbUpdates.values.toList())
        }
        if (newCandidates.isNotEmpty()) {
            val existingState = albumUpgradeStore.state.value
            val merged = LinkedHashMap<String, SingleToAlbumCandidate>()
            existingState.candidates.forEach { merged[it.id] = it }
            newCandidates.values.forEach { merged[it.id] = it }
            albumUpgradeStore.saveScanResult(
                candidates = merged.values.toList(),
                newlyCheckedSingleIds = newCandidates.values.map { it.singleTrack.id }.toSet(),
            )
        }
    }

    companion object {
        private const val MAX_TARGETED_ALBUM_TRACK_SEARCHES = 6
    }
}
