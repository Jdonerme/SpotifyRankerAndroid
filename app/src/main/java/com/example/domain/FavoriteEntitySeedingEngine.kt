package com.example.domain

import com.example.data.api.NormalizedTrack
import com.example.data.api.RateLimitWaitListener
import com.example.data.api.SpotifyApiClient
import com.example.data.api.SpotifyApiException
import com.example.data.db.FavoriteEntityElo
import com.example.data.db.FavoriteEntityType
import com.example.data.db.RankerDao
import com.example.data.db.TrackEloEntity
import com.example.data.mock.OfflineMockDataProvider
import com.example.data.store.CachedPlaylistEntry
import com.example.data.store.FavoriteEntitiesConfig
import com.example.data.store.PlaylistCacheStore
import com.example.data.store.PlaylistSnapshotCache
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay

data class FavoriteSeedSummary(
    val totalAlbums: Int,
    val albumsInPlaylist: Int,
    val albumCandidates: Int,
    val totalArtists: Int,
    val artistsInPlaylist: Int,
    val artistCandidates: Int,
    val tracksBackfilledCount: Int,
    val songEloPreserved: Boolean = true,
    val usedMockData: Boolean = false,
    val seededType: FavoriteEntityType? = null,
)

data class FavoriteCandidateSyncDiff(
    val addedCandidates: List<FavoriteEntityElo> = emptyList(),
    val updatedExisting: List<FavoriteEntityElo> = emptyList(),
    val removableCandidates: List<FavoriteEntityElo> = emptyList(),
) {
    val isEmpty: Boolean
        get() = addedCandidates.isEmpty() && updatedExisting.isEmpty() && removableCandidates.isEmpty()
}

data class FavoritePlaylistSyncPlan(
    val toUpsert: List<FavoriteEntityElo> = emptyList(),
    val keysToDelete: List<String> = emptyList(),
    val addedToPlaylist: Int = 0,
    val removedFromPlaylist: Int = 0,
    val positionsUpdated: Int = 0,
    val candidatesAdded: Int = 0,
) {
    val hasChanges: Boolean
        get() = toUpsert.isNotEmpty() || keysToDelete.isNotEmpty()
}

data class FavoritePlaylistSyncSummary(
    val addedToPlaylist: Int,
    val removedFromPlaylist: Int,
    val positionsUpdated: Int,
    val candidatesAdded: Int,
    val summaryMessage: String,
    val usedMockData: Boolean = false,
)

/**
 * Seeds Favorite Albums and Favorite Artists Elo databases without disturbing existing Song Elo.
 *
 * Key guarantees:
 * 1. Zero-wipe metadata backfill: populates `albumName`, `albumArtist`, `albumId`, `albumTotalTracks`,
 *    and `artistNamesSerialized` onto existing `track_elo` rows from cached snapshots first (0 API calls)
 *    and, for pre-existing tracks still missing `albumTotalTracks`, via a one-time paced Spotify batch
 *    lookup (`GET /v1/tracks?ids=...`, 50 tracks/call) without touching Song Elo, RD, or history.
 * 2. In-playlist items (already in Favorite Albums / Favorite Artists) seed strictly from their
 *    playlist order (`1800 -> 1550`) without Album/Artist Score Elo nudging, keep their pinned
 *    representative track forever, and are always retained even below library thresholds.
 * 3. Library candidates (albums with >= minSongsForAlbum, artists with >= minSongsForArtist counting
 *    all credited artists including features) seed from presence-normalized **Album Score** or
 *    Bayesian quality + catalog-depth **Artist Score**, mapped into the contender band (`1050..1660`)
 *    with elevated RD (220) so standout discoveries surface below the top playlist staples.
 * 4. Artist UI artwork dynamically displays the cover art of the artist's highest-ranked album.
 */
class FavoriteEntitySeedingEngine(
    private val apiClient: SpotifyApiClient,
    private val cacheStore: PlaylistCacheStore,
    private val snapshotCache: PlaylistSnapshotCache,
    private val mockDataProvider: OfflineMockDataProvider,
    private val rankerDao: RankerDao,
) {
    private data class AlbumAggregate(
        val key: String,
        val displayTitle: String,
        val albumArtist: String,
        val tracks: List<TrackEloEntity>,
        val artworkUrl: String?,
        val metrics: EntityScoreMetrics,
    )

    private data class ArtistAggregate(
        val key: String,
        val displayName: String,
        val tracks: List<TrackEloEntity>,
        val metrics: EntityScoreMetrics,
    )

    suspend fun seedFavoritesOnly(
        accessToken: String?,
        config: FavoriteEntitiesConfig,
        cacheModeEnabled: Boolean,
        mockDevModeEnabled: Boolean,
        freezeLocalDb: Boolean,
        wipeEntityLogs: Boolean = false,
        targetType: FavoriteEntityType? = null,
        onProgress: suspend (String) -> Unit = {},
    ): FavoriteSeedSummary {
        if (freezeLocalDb) {
            throw IllegalStateException(
                "Local Room DB is frozen in Settings. Unlock it to seed Favorite Albums & Artists.",
            )
        }

        val seedAlbums = targetType == null || targetType == FavoriteEntityType.ALBUM
        val seedArtists = targetType == null || targetType == FavoriteEntityType.ARTIST
        val cleanConfig = config.sanitized()
        val existingTracks = rankerDao.getAllTracksOnce()
        if (existingTracks.isEmpty()) {
            throw IllegalStateException(
                "Seed your Song Elo database first before seeding Favorite ${targetType?.pluralLabel ?: "Albums & Artists"}.",
            )
        }

        // Step 0: Zero-wipe metadata backfill (local cache first, then one-time Spotify batch for missing total_tracks)
        onProgress("Backfilling album & artist metadata locally…")
        val (tracksWithMetadata, backfilledCount) = backfillTrackMetadata(
            existingTracks = existingTracks,
            accessToken = accessToken,
            mockDevModeEnabled = mockDevModeEnabled,
            onProgress = onProgress,
        )

        // Step 1: Fetch only the requested Favorite playlist(s)
        val favAlbumTracks = if (!seedAlbums) {
            emptyList()
        } else if (mockDevModeEnabled) {
            onProgress("Loading Favorite Albums playlist…")
            delay(50L)
            mockDataProvider.getFavoritePlaylistTracks(isAlbum = true)
        } else if (cleanConfig.favoriteAlbumsPlaylistId.isNotBlank()) {
            onProgress("Loading Favorite Albums playlist…")
            fetchPlaylistTracks(
                accessToken = accessToken,
                playlistId = cleanConfig.favoriteAlbumsPlaylistId,
                cacheModeEnabled = cacheModeEnabled,
                onProgress = { page, count -> onProgress("Favorite Albums · page $page ($count tracks)…") },
            )
        } else {
            emptyList()
        }

        val favArtistTracks = if (!seedArtists) {
            emptyList()
        } else if (mockDevModeEnabled) {
            onProgress("Loading Favorite Artists playlist…")
            delay(50L)
            mockDataProvider.getFavoritePlaylistTracks(isAlbum = false)
        } else if (cleanConfig.favoriteArtistsPlaylistId.isNotBlank()) {
            onProgress("Loading Favorite Artists playlist…")
            fetchPlaylistTracks(
                accessToken = accessToken,
                playlistId = cleanConfig.favoriteArtistsPlaylistId,
                cacheModeEnabled = cacheModeEnabled,
                onProgress = { page, count -> onProgress("Favorite Artists · page $page ($count tracks)…") },
            )
        } else {
            emptyList()
        }

        // Step 2: Aggregate library songs into merged albums and/or all-credited artists
        val scopeDesc = targetType?.pluralLabel?.lowercase() ?: "albums & artists"
        onProgress("Scoring $scopeDesc from ${tracksWithMetadata.size} ranked songs…")
        val existingAlbumsForArtistMeta = if (!seedAlbums && seedArtists) {
            rankerDao.getFavoriteEntitiesOnce(FavoriteEntityType.ALBUM.dbValue)
        } else {
            null
        }
        val now = System.currentTimeMillis()
        val (albumEntities, artistEntities) = computeSeededEntities(
            libraryTracks = tracksWithMetadata,
            favoriteAlbumPlaylistTracks = favAlbumTracks,
            favoriteArtistPlaylistTracks = favArtistTracks,
            config = cleanConfig,
            nowMs = now,
            existingAlbumsForArtistMetadata = existingAlbumsForArtistMeta,
        )

        if (seedAlbums) {
            onProgress("Saving ${albumEntities.size} albums…")
            rankerDao.replaceFavoriteEntities(
                entityType = FavoriteEntityType.ALBUM.dbValue,
                entities = albumEntities,
                wipeLogs = wipeEntityLogs,
            )
        }
        if (seedArtists) {
            onProgress("Saving ${artistEntities.size} artists…")
            rankerDao.replaceFavoriteEntities(
                entityType = FavoriteEntityType.ARTIST.dbValue,
                entities = artistEntities,
                wipeLogs = wipeEntityLogs,
            )
        } else if (seedAlbums) {
            // Keep existing artists' cover art aligned with the newly seeded albums without touching Artist Elo
            refreshArtistArtworksFromAlbums()
        }

        return FavoriteSeedSummary(
            totalAlbums = if (seedAlbums) albumEntities.size else 0,
            albumsInPlaylist = if (seedAlbums) albumEntities.count { it.inPlaylist } else 0,
            albumCandidates = if (seedAlbums) albumEntities.count { !it.inPlaylist } else 0,
            totalArtists = if (seedArtists) artistEntities.size else 0,
            artistsInPlaylist = if (seedArtists) artistEntities.count { it.inPlaylist } else 0,
            artistCandidates = if (seedArtists) artistEntities.count { !it.inPlaylist } else 0,
            tracksBackfilledCount = backfilledCount,
            songEloPreserved = true,
            usedMockData = mockDevModeEnabled,
            seededType = targetType,
        )
    }

    /**
     * Non-destructively reads the configured Favorite Albums and/or Favorite Artists playlist(s)
     * and updates playlist membership, positions, representative tracks, and library candidates
     * while strictly preserving all existing Album & Artist Elo ratings, RD, match counts, and history.
     *
     * When [targetType] is non-null, ONLY that entity type's playlist is read and synced.
     */
    suspend fun syncFavoritePlaylists(
        accessToken: String?,
        config: FavoriteEntitiesConfig,
        cacheModeEnabled: Boolean,
        mockDevModeEnabled: Boolean,
        freezeLocalDb: Boolean,
        targetType: FavoriteEntityType? = null,
        onProgress: suspend (String) -> Unit = {},
    ): FavoritePlaylistSyncSummary {
        if (freezeLocalDb) {
            throw IllegalStateException(
                "Local Room DB is frozen in Settings. Unlock it to sync Favorite playlists.",
            )
        }

        val syncAlbums = targetType == null || targetType == FavoriteEntityType.ALBUM
        val syncArtists = targetType == null || targetType == FavoriteEntityType.ARTIST
        val cleanConfig = config.sanitized()
        val hasAlbumsConfigured = mockDevModeEnabled || cleanConfig.favoriteAlbumsPlaylistId.isNotBlank()
        val hasArtistsConfigured = mockDevModeEnabled || cleanConfig.favoriteArtistsPlaylistId.isNotBlank()
        when (targetType) {
            FavoriteEntityType.ALBUM -> if (!hasAlbumsConfigured) {
                throw IllegalStateException("Configure your Favorite Albums playlist ID in Settings first.")
            }
            FavoriteEntityType.ARTIST -> if (!hasArtistsConfigured) {
                throw IllegalStateException("Configure your Favorite Artists playlist ID in Settings first.")
            }
            null -> if (!hasAlbumsConfigured && !hasArtistsConfigured) {
                throw IllegalStateException(
                    "Configure your Favorite Albums or Favorite Artists playlist ID in Settings first.",
                )
            }
        }

        val existingEntities = rankerDao.getAllFavoriteEntitiesOnce()
        val libraryTracks = rankerDao.getAllTracksOnce()

        val favAlbumTracks: List<NormalizedTrack>? = if (!syncAlbums) {
            null
        } else if (mockDevModeEnabled) {
            onProgress("Reading mock Favorite Albums playlist…")
            delay(50L)
            mockDataProvider.getFavoritePlaylistTracks(isAlbum = true)
        } else if (cleanConfig.favoriteAlbumsPlaylistId.isNotBlank()) {
            onProgress("Reading Favorite Albums playlist…")
            fetchPlaylistTracks(
                accessToken = accessToken,
                playlistId = cleanConfig.favoriteAlbumsPlaylistId,
                cacheModeEnabled = cacheModeEnabled,
                onProgress = { page, count -> onProgress("Favorite Albums · page $page ($count tracks)…") },
            )
        } else {
            null
        }

        val favArtistTracks: List<NormalizedTrack>? = if (!syncArtists) {
            null
        } else if (mockDevModeEnabled) {
            onProgress("Reading mock Favorite Artists playlist…")
            delay(50L)
            mockDataProvider.getFavoritePlaylistTracks(isAlbum = false)
        } else if (cleanConfig.favoriteArtistsPlaylistId.isNotBlank()) {
            onProgress("Reading Favorite Artists playlist…")
            fetchPlaylistTracks(
                accessToken = accessToken,
                playlistId = cleanConfig.favoriteArtistsPlaylistId,
                cacheModeEnabled = cacheModeEnabled,
                onProgress = { page, count -> onProgress("Favorite Artists · page $page ($count tracks)…") },
            )
        } else {
            null
        }

        onProgress("Syncing playlist changes (preserving Elo)…")
        val plan = computeFavoritePlaylistSync(
            existingEntities = existingEntities,
            libraryTracks = libraryTracks,
            favoriteAlbumPlaylistTracks = favAlbumTracks,
            favoriteArtistPlaylistTracks = favArtistTracks,
            config = cleanConfig,
            targetType = targetType,
            nowMs = System.currentTimeMillis(),
        )

        if (plan.hasChanges) {
            rankerDao.migrateFavoriteEntityKeys(
                keyMigrations = emptyMap(),
                entitiesToUpsert = plan.toUpsert,
                keysToDelete = plan.keysToDelete,
            )
        }
        if (syncArtists) {
            refreshArtistArtworksFromAlbums()
        }

        val scopeLabel = when (targetType) {
            FavoriteEntityType.ALBUM -> "Favorite Albums playlist"
            FavoriteEntityType.ARTIST -> "Favorite Artists playlist"
            null -> "Favorite playlists"
        }
        val parts = buildList {
            if (plan.addedToPlaylist > 0) add("+${plan.addedToPlaylist} in playlist")
            if (plan.removedFromPlaylist > 0) add("${plan.removedFromPlaylist} removed from playlist")
            if (plan.positionsUpdated > 0) add("${plan.positionsUpdated} moved")
            if (plan.candidatesAdded > 0) add("+${plan.candidatesAdded} candidate${if (plan.candidatesAdded == 1) "" else "s"}")
        }
        val summaryMessage = if (parts.isEmpty()) {
            "$scopeLabel is up to date — Elo preserved."
        } else {
            "Synced $scopeLabel (${parts.joinToString(", ")}) — Elo preserved."
        }

        return FavoritePlaylistSyncSummary(
            addedToPlaylist = plan.addedToPlaylist,
            removedFromPlaylist = plan.removedFromPlaylist,
            positionsUpdated = plan.positionsUpdated,
            candidatesAdded = plan.candidatesAdded,
            summaryMessage = summaryMessage,
            usedMockData = mockDevModeEnabled,
        )
    }

    /**
     * Dynamically refreshes every artist's UI `artworkUrl` to match the cover art of their
     * highest-ranked album (falling back to their highest-ranked song's artwork).
     * Never modifies any Spotify playlist or pinned representative track.
     */
    suspend fun refreshArtistArtworksFromAlbums() {
        val albums = rankerDao.getFavoriteEntitiesOnce(FavoriteEntityType.ALBUM.dbValue)
        val artists = rankerDao.getFavoriteEntitiesOnce(FavoriteEntityType.ARTIST.dbValue)
        if (artists.isEmpty()) return
        val tracks = rankerDao.getAllTracksOnce()
        val now = System.currentTimeMillis()

        val bestArtByArtistKey = computeBestArtistArtworkMap(albums, tracks)
        for (artist in artists) {
            val best = bestArtByArtistKey[artist.entityKey]
            if (!best.isNullOrBlank() && best != artist.artworkUrl) {
                rankerDao.updateFavoriteEntityArtwork(artist.entityKey, best, now)
            }
        }
    }

    /**
     * Self-healing migration for legacy pre-Unicode `::untitled` album rows (e.g. CJK albums that
     * collapsed into `album:<artist>::untitled` before Unicode `\p{L}` normalization), followed by
     * a non-destructive refresh of `favorite_entity_elo` so newly resolved or upgraded studio
     * albums immediately appear on the Albums Leaderboard with accurate counts and preserved Elo.
     */
    suspend fun repairLegacyEntitiesAndRefreshFromLibrary(
        config: FavoriteEntitiesConfig,
        nowMs: Long = System.currentTimeMillis(),
    ): Int {
        val existingFavorites = rankerDao.getAllFavoriteEntitiesOnce()
        if (existingFavorites.isEmpty()) return 0

        val libraryTracks = rankerDao.getAllTracksOnce()
        val cachedTracksById = LinkedHashMap<String, NormalizedTrack>()
        runCatching { snapshotCache.getAllCachedTracksById() }.getOrDefault(emptyMap())
            .forEach { (id, t) -> cachedTracksById[id] = t }
        runCatching { cacheStore.getAllCachedTracksById() }.getOrDefault(emptyMap())
            .forEach { (id, t) -> cachedTracksById.putIfAbsent(id, t) }

        val repairPlan = buildLegacyUntitledRepairPlan(
            existingFavorites = existingFavorites,
            libraryTracks = libraryTracks,
            cachedTracksById = cachedTracksById,
            nowMs = nowMs,
        )
        var touched = 0
        if (repairPlan.keyMigrations.isNotEmpty() || repairPlan.entitiesToUpsert.isNotEmpty() || repairPlan.keysToDelete.isNotEmpty()) {
            rankerDao.migrateFavoriteEntityKeys(
                keyMigrations = repairPlan.keyMigrations,
                entitiesToUpsert = repairPlan.entitiesToUpsert,
                keysToDelete = repairPlan.keysToDelete,
            )
            touched += repairPlan.entitiesToUpsert.size + repairPlan.keysToDelete.size
        }

        // Non-destructively add newly qualifying albums (e.g. from resolvedAlbum* after an album
        // upgrade scan) and update cached counts/artwork without deleting any existing entries.
        val refreshedFavorites = if (touched > 0) rankerDao.getAllFavoriteEntitiesOnce() else existingFavorites
        val syncDiff = computeCandidateSyncDiff(
            projectedLibraryTracks = libraryTracks,
            existingFavoriteEntities = refreshedFavorites,
            config = config,
            allowRemovals = false,
            nowMs = nowMs,
        )
        val toUpsert = syncDiff.addedCandidates + syncDiff.updatedExisting
        if (toUpsert.isNotEmpty()) {
            rankerDao.upsertFavoriteEntities(toUpsert)
            touched += toUpsert.size
        }
        return touched
    }

    private suspend fun backfillTrackMetadata(
        existingTracks: List<TrackEloEntity>,
        accessToken: String?,
        mockDevModeEnabled: Boolean,
        onProgress: suspend (String) -> Unit,
    ): Pair<List<TrackEloEntity>, Int> {
        val needsAnyBackfill = existingTracks.any {
            it.albumName.isNullOrBlank() ||
                it.artistNamesSerialized.isNullOrBlank() ||
                it.albumTotalTracks == null
        }
        if (!needsAnyBackfill) return existingTracks to 0

        val lookupById = LinkedHashMap<String, NormalizedTrack>()
        if (mockDevModeEnabled) {
            mockDataProvider.getAllMockTracks().forEach { lookupById[it.id] = it }
        } else {
            snapshotCache.getAllCachedTracksById().forEach { (id, t) -> lookupById[id] = t }
            cacheStore.getAllCachedTracksById().forEach { (id, t) ->
                val prev = lookupById[id]
                if (
                    prev == null ||
                    (prev.albumName.isBlank() && t.albumName.isNotBlank()) ||
                    (prev.albumTotalTracks == null && t.albumTotalTracks != null)
                ) {
                    lookupById[id] = t
                }
            }
        }

        // One-time Spotify batch lookup (`GET /v1/tracks?ids=...`) for non-local tracks still
        // missing `albumTotalTracks` after inspecting local caches. Persisted permanently in Room.
        if (!mockDevModeEnabled && !accessToken.isNullOrBlank()) {
            val missingTotalIds = existingTracks
                .asSequence()
                .filter { track ->
                    val cached = lookupById[track.trackId]
                    val hasTotal = track.albumTotalTracks != null || cached?.albumTotalTracks != null
                    !hasTotal && !track.uri.startsWith("spotify:local:")
                }
                .map { it.trackId }
                .distinct()
                .toList()

            if (missingTotalIds.isNotEmpty()) {
                onProgress("Fetching album track counts for ${missingTotalIds.size} tracks…")
                try {
                    val fetchedById = apiClient.fetchTracksMetadataBatch(
                        accessToken = accessToken,
                        trackIds = missingTotalIds,
                        onBatchProgress = { batch, totalBatches, fetched ->
                            onProgress("Fetching album track counts · batch $batch/$totalBatches ($fetched tracks)…")
                        },
                        onRateLimitWait = { waitSec, attempt, max ->
                            onProgress("Spotify rate limit — waiting ${waitSec}s (retry $attempt/$max)…")
                        },
                    )
                    fetchedById.forEach { (id, fetchedTrack) ->
                        lookupById[id] = fetchedTrack
                    }
                } catch (err: CancellationException) {
                    throw err
                } catch (_: SpotifyApiException) {
                    // Graceful offline/API fallback: proceed with available cached metadata
                } catch (_: Exception) {
                    // Graceful fallback: never block Favorite seeding on optional track-count backfill
                }
            }
        }

        var updatedCount = 0
        val result = ArrayList<TrackEloEntity>(existingTracks.size)
        for (track in existingTracks) {
            val cached = lookupById[track.trackId]
            val resolvedAlbum = track.albumName?.takeIf { it.isNotBlank() }
                ?: cached?.albumName?.takeIf { it.isNotBlank() }
            val resolvedAlbumArtist = track.albumArtist?.takeIf { it.isNotBlank() }
                ?: cached?.let { FavoriteEntityNormalizer.resolveAlbumArtist(it).takeIf { a -> a.isNotBlank() } }
                ?: FavoriteEntityNormalizer.extractCreditedArtists(track).firstOrNull()
            val resolvedAlbumId = track.albumId?.takeIf { it.isNotBlank() }
                ?: cached?.albumId?.takeIf { it.isNotBlank() }
            val resolvedTotalTracks = track.albumTotalTracks?.takeIf { it > 0 }
                ?: cached?.albumTotalTracks?.takeIf { it > 0 }
            val resolvedArtistsList = if (!track.artistNamesSerialized.isNullOrBlank()) {
                FavoriteEntityNormalizer.deserializeArtistNames(track.artistNamesSerialized)
            } else if (cached != null) {
                FavoriteEntityNormalizer.extractCreditedArtists(cached)
            } else {
                FavoriteEntityNormalizer.extractCreditedArtists(track)
            }
            val resolvedSerialized = FavoriteEntityNormalizer.serializeArtistNames(resolvedArtistsList)

            val changed = resolvedAlbum != track.albumName ||
                resolvedAlbumArtist != track.albumArtist ||
                resolvedAlbumId != track.albumId ||
                resolvedTotalTracks != track.albumTotalTracks ||
                resolvedSerialized != track.artistNamesSerialized

            if (changed) {
                rankerDao.updateTrackAlbumMetadata(
                    trackId = track.trackId,
                    albumName = resolvedAlbum,
                    albumArtist = resolvedAlbumArtist,
                    albumId = resolvedAlbumId,
                    albumTotalTracks = resolvedTotalTracks,
                    artistNamesSerialized = resolvedSerialized,
                )
                updatedCount += 1
                result.add(
                    track.copy(
                        albumName = resolvedAlbum,
                        albumArtist = resolvedAlbumArtist,
                        albumId = resolvedAlbumId,
                        albumTotalTracks = resolvedTotalTracks,
                        artistNamesSerialized = resolvedSerialized,
                    ),
                )
            } else {
                result.add(track)
            }
        }
        return result to updatedCount
    }

    private suspend fun fetchPlaylistTracks(
        accessToken: String?,
        playlistId: String,
        cacheModeEnabled: Boolean,
        onProgress: suspend (page: Int, count: Int) -> Unit,
    ): List<NormalizedTrack> {
        val cacheKey = cacheStore.playlistKey(playlistId)
        if (cacheModeEnabled) {
            val cached = cacheStore.get(cacheKey)
            if (cached != null) return cached.tracks
        }

        val token = accessToken?.takeIf { it.isNotBlank() }
            ?: throw IllegalStateException("Connect Spotify in Settings (or enable Offline Mock Dev Mode) to seed Favorite Albums & Artists.")

        val rateListener = RateLimitWaitListener { waitSec, attempt, max ->
            onProgress(attempt, waitSec.toInt())
        }
        val meta = apiClient.fetchPlaylistMeta(token, playlistId, rateListener)
        val cacheCoordinator = com.example.data.store.PlaylistCacheCoordinator(cacheStore, snapshotCache)
        if (!meta.snapshotId.isNullOrBlank()) {
            val snapHit = snapshotCache.getIfSnapshotMatches(playlistId, meta.snapshotId)
            if (snapHit != null) {
                cacheCoordinator.recordSnapshotHit(
                    playlistId = playlistId,
                    snapshotHit = snapHit,
                    resolvedName = meta.name ?: snapHit.playlistName,
                    forcePopulateCacheStore = cacheModeEnabled,
                )
                return snapHit.tracks
            }
        }

        val fetched = apiClient.fetchAllPlaylistTracks(
            accessToken = token,
            playlistId = playlistId,
            onPageProgress = onProgress,
            onRateLimitWait = rateListener,
        )
        cacheCoordinator.recordRemotePlaylistFetched(
            playlistId = playlistId,
            snapshotId = meta.snapshotId,
            playlistName = meta.name,
            tracks = fetched.tracks,
            pagesFetched = fetched.pagesFetched,
            forcePopulateCacheStore = cacheModeEnabled,
        )
        return fetched.tracks
    }

    companion object {
        const val PLAYLIST_TOP_ELO = 1800.0
        const val PLAYLIST_BOTTOM_ELO = 1550.0
        const val PLAYLIST_SCORE_NUDGE_MAX = 25.0
        const val PLAYLIST_SCORE_NUDGE_WEIGHT = 0.10

        const val CANDIDATE_MIN_ELO = 1050.0
        const val CANDIDATE_MAX_ELO = 1660.0
        private const val CANDIDATE_SCORE_CEILING_REF = 1820.0

        fun computePlaylistAnchorElo(position: Int, totalInPlaylist: Int): Double {
            if (totalInPlaylist <= 1) return PLAYLIST_TOP_ELO
            val clamped = position.coerceIn(0, totalInPlaylist - 1)
            val span = PLAYLIST_TOP_ELO - PLAYLIST_BOTTOM_ELO
            return PLAYLIST_TOP_ELO - (clamped.toDouble() / (totalInPlaylist - 1).toDouble()) * span
        }

        /**
         * Seeds an in-playlist album or artist strictly from its playlist order (`1800 -> 1550`),
         * keeping initial Elo 100% faithful to the user's playlist ranking until head-to-head
         * matches are played. (Album Score / Artist Score remain separate display & candidate
         * seeding metrics and never reshuffle unranked playlist entries.)
         */
        fun computePlaylistSeedElo(
            position: Int,
            totalInPlaylist: Int,
            @Suppress("UNUSED_PARAMETER") entityScore: Double? = null,
            @Suppress("UNUSED_PARAMETER") playlistMedianScore: Double? = null,
        ): Double = computePlaylistAnchorElo(position, totalInPlaylist)

        /**
         * Maps a library candidate's Album Score or Artist Score (`1000..1820+`) smoothly into the
         * contender band (`1050..1660 Elo`) so strong discoveries pop up in the lower third of the
         * Favorite playlist without displacing curated top-half favorites.
         */
        fun computeCandidateSeedEloFromScore(entityScore: Double): Double {
            val normalized = ((entityScore - EntityScoreCalculator.BASELINE_ELO) /
                (CANDIDATE_SCORE_CEILING_REF - EntityScoreCalculator.BASELINE_ELO))
                .coerceIn(0.0, 1.0)
            val mapped = CANDIDATE_MIN_ELO + normalized * (CANDIDATE_MAX_ELO - CANDIDATE_MIN_ELO)
            return mapped.coerceIn(CANDIDATE_MIN_ELO, CANDIDATE_MAX_ELO)
        }

        private fun medianOrNull(values: List<Double>): Double? {
            if (values.size < 2) return null
            val sorted = values.sorted()
            val mid = sorted.size / 2
            return if (sorted.size % 2 == 1) {
                sorted[mid]
            } else {
                (sorted[mid - 1] + sorted[mid]) / 2.0
            }
        }

        /**
         * Pure deterministic computation of seeded Album & Artist entities from library tracks
         * and the user's Favorite Albums / Favorite Artists playlists.
         */
        fun computeSeededEntities(
            libraryTracks: List<TrackEloEntity>,
            favoriteAlbumPlaylistTracks: List<NormalizedTrack>,
            favoriteArtistPlaylistTracks: List<NormalizedTrack>,
            config: FavoriteEntitiesConfig,
            nowMs: Long = System.currentTimeMillis(),
            existingAlbumsForArtistMetadata: List<FavoriteEntityElo>? = null,
        ): Pair<List<FavoriteEntityElo>, List<FavoriteEntityElo>> {
            val clean = config.sanitized()

            // 1. Aggregate Library Albums (edition-merged) with live Album Score metrics
            val albumBuckets = LinkedHashMap<String, MutableList<TrackEloEntity>>()
            for (track in libraryTracks) {
                val key = FavoriteEntityNormalizer.canonicalAlbumKeyForTrack(track) ?: continue
                albumBuckets.getOrPut(key) { mutableListOf() }.add(track)
            }
            val albumAggByKey = albumBuckets.mapValues { (key, tracks) ->
                val sorted = tracks.sortedByDescending { it.elo }
                val cleanTitles = tracks.mapNotNull {
                    FavoriteEntityNormalizer.effectiveAlbumName(it)?.let(FavoriteEntityNormalizer::stripEditionSuffixes)
                }.filter { it.isNotBlank() }
                val displayTitle = cleanTitles.minByOrNull { it.length }
                    ?: FavoriteEntityNormalizer.effectiveAlbumName(sorted.first()).orEmpty()
                val albumArtist = FavoriteEntityNormalizer.resolveAlbumArtist(sorted.first())
                val art = sorted.firstNotNullOfOrNull { FavoriteEntityNormalizer.effectiveAlbumArtUrl(it) }
                val metrics = EntityScoreCalculator.computeAlbumMetrics(tracks = sorted)
                AlbumAggregate(
                    key = key,
                    displayTitle = displayTitle,
                    albumArtist = albumArtist,
                    tracks = sorted,
                    artworkUrl = art,
                    metrics = metrics,
                )
            }

            // 2. Aggregate Library Artists (ALL credited artists including features) with Artist Score metrics
            val artistBuckets = LinkedHashMap<String, MutableList<Pair<String, TrackEloEntity>>>()
            for (track in libraryTracks) {
                val credited = FavoriteEntityNormalizer.extractCreditedArtists(track)
                val seenKeysForTrack = HashSet<String>(credited.size)
                for (name in credited) {
                    val key = FavoriteEntityNormalizer.canonicalArtistKey(name)
                    if (seenKeysForTrack.add(key)) {
                        artistBuckets.getOrPut(key) { mutableListOf() }.add(name to track)
                    }
                }
            }
            val artistAggByKey = artistBuckets.mapValues { (key, pairs) ->
                val displayName = pairs.groupingBy { it.first }.eachCount().maxByOrNull { it.value }?.key
                    ?: pairs.first().first
                val sortedTracks = pairs.map { it.second }.sortedByDescending { it.elo }
                val metrics = EntityScoreCalculator.computeArtistMetrics(tracks = sortedTracks)
                ArtistAggregate(
                    key = key,
                    displayName = displayName,
                    tracks = sortedTracks,
                    metrics = metrics,
                )
            }

            // 3. Build Album Entities (in-playlist first, preserving playlist dominance & pinned representative tracks)
            val seededAlbums = LinkedHashMap<String, FavoriteEntityElo>()
            val uniqueFavAlbumEntries = mutableListOf<Pair<String, NormalizedTrack>>()
            val seenFavAlbumKeys = HashSet<String>()
            for (track in favoriteAlbumPlaylistTracks) {
                val key = FavoriteEntityNormalizer.canonicalAlbumKeyForTrack(track) ?: continue
                if (seenFavAlbumKeys.add(key)) {
                    uniqueFavAlbumEntries.add(key to track)
                }
            }

            val playlistAlbumMetrics = uniqueFavAlbumEntries.map { (key, repTrack) ->
                val agg = albumAggByKey[key]
                if (agg != null) {
                    EntityScoreCalculator.computeAlbumMetrics(
                        tracks = agg.tracks,
                        fallbackTotalTracks = repTrack.albumTotalTracks,
                    )
                } else {
                    null
                }
            }
            val playlistAlbumMedianScore = medianOrNull(playlistAlbumMetrics.mapNotNull { it?.score })

            val totalFavAlbums = uniqueFavAlbumEntries.size
            uniqueFavAlbumEntries.forEachIndexed { pos, (key, repTrack) ->
                val agg = albumAggByKey[key]
                val metrics = playlistAlbumMetrics[pos]
                val seedElo = computePlaylistSeedElo(
                    position = pos,
                    totalInPlaylist = totalFavAlbums,
                    entityScore = metrics?.score,
                    playlistMedianScore = playlistAlbumMedianScore,
                )
                val cleanTitle = agg?.displayTitle
                    ?: FavoriteEntityNormalizer.stripEditionSuffixes(repTrack.albumName).ifBlank { repTrack.albumName }
                val artistLabel = agg?.albumArtist
                    ?: FavoriteEntityNormalizer.resolveAlbumArtist(repTrack)
                val art = agg?.artworkUrl ?: repTrack.albumImageUrl
                val resolvedTotalTracks = metrics?.totalAlbumTracks ?: repTrack.albumTotalTracks
                seededAlbums[key] = FavoriteEntityElo(
                    entityKey = key,
                    entityType = FavoriteEntityType.ALBUM.dbValue,
                    displayName = cleanTitle,
                    subtitle = artistLabel,
                    artworkUrl = art,
                    inPlaylist = true,
                    playlistPosition = pos,
                    representativeTrackId = repTrack.id,
                    representativeTrackUri = repTrack.uri,
                    representativeTrackTitle = repTrack.name,
                    elo = seedElo,
                    ratingDeviation = FavoriteEntityElo.DEFAULT_RATING_DEVIATION,
                    baseElo = seedElo,
                    matchCount = 0,
                    rankedSongCount = agg?.tracks?.size ?: 0,
                    totalAlbumTracks = resolvedTotalTracks,
                    avgSongElo = agg?.metrics?.avgSongElo ?: seedElo,
                    updatedAt = nowMs,
                )
            }

            for ((key, agg) in albumAggByKey) {
                if (key in seededAlbums) continue
                if (agg.tracks.size < clean.minSongsForAlbum) continue
                val seedElo = computeCandidateSeedEloFromScore(agg.metrics.score)
                seededAlbums[key] = FavoriteEntityElo(
                    entityKey = key,
                    entityType = FavoriteEntityType.ALBUM.dbValue,
                    displayName = agg.displayTitle,
                    subtitle = agg.albumArtist,
                    artworkUrl = agg.artworkUrl,
                    inPlaylist = false,
                    playlistPosition = null,
                    representativeTrackId = null,
                    representativeTrackUri = null,
                    representativeTrackTitle = null,
                    elo = seedElo,
                    ratingDeviation = FavoriteEntityElo.CANDIDATE_RATING_DEVIATION,
                    baseElo = seedElo,
                    matchCount = 0,
                    rankedSongCount = agg.tracks.size,
                    totalAlbumTracks = agg.metrics.totalAlbumTracks,
                    avgSongElo = agg.metrics.avgSongElo,
                    updatedAt = nowMs,
                )
            }

            val finalAlbums = seededAlbums.values.sortedByDescending { it.elo }

            // 4. Compute dynamic highest-ranked album art for every artist
            val albumsForArtistMeta = existingAlbumsForArtistMetadata?.takeIf { it.isNotEmpty() } ?: finalAlbums
            val bestArtByArtistKey = computeBestArtistArtworkMap(albumsForArtistMeta, libraryTracks)
            val topAlbumTitleByArtistKey = computeTopAlbumTitleByArtist(albumsForArtistMeta)

            // 5. Build Artist Entities (in-playlist first, preserving pinned representative tracks)
            val seededArtists = LinkedHashMap<String, FavoriteEntityElo>()
            val uniqueFavArtistEntries = mutableListOf<Triple<String, String, NormalizedTrack>>()
            val seenFavArtistKeys = HashSet<String>()
            for (track in favoriteArtistPlaylistTracks) {
                val primaryArtist = FavoriteEntityNormalizer.extractCreditedArtists(track).firstOrNull()
                    ?: continue
                val key = FavoriteEntityNormalizer.canonicalArtistKey(primaryArtist)
                if (seenFavArtistKeys.add(key)) {
                    uniqueFavArtistEntries.add(Triple(key, primaryArtist, track))
                }
            }

            val playlistArtistScores = uniqueFavArtistEntries.map { (key, _, _) ->
                artistAggByKey[key]?.metrics?.score
            }
            val playlistArtistMedianScore = medianOrNull(playlistArtistScores.filterNotNull())

            val totalFavArtists = uniqueFavArtistEntries.size
            uniqueFavArtistEntries.forEachIndexed { pos, (key, rawName, repTrack) ->
                val agg = artistAggByKey[key]
                val seedElo = computePlaylistSeedElo(
                    position = pos,
                    totalInPlaylist = totalFavArtists,
                    entityScore = playlistArtistScores[pos],
                    playlistMedianScore = playlistArtistMedianScore,
                )
                val displayName = agg?.displayName ?: rawName
                val dynamicArt = bestArtByArtistKey[key] ?: repTrack.albumImageUrl
                val topAlbumSubtitle = topAlbumTitleByArtistKey[key]
                    ?.let { "Top album: $it" }
                    ?: repTrack.albumName.takeIf { it.isNotBlank() }?.let { "Via $it" }
                    ?: ""
                seededArtists[key] = FavoriteEntityElo(
                    entityKey = key,
                    entityType = FavoriteEntityType.ARTIST.dbValue,
                    displayName = displayName,
                    subtitle = topAlbumSubtitle,
                    artworkUrl = dynamicArt,
                    inPlaylist = true,
                    playlistPosition = pos,
                    representativeTrackId = repTrack.id,
                    representativeTrackUri = repTrack.uri,
                    representativeTrackTitle = repTrack.name,
                    elo = seedElo,
                    ratingDeviation = FavoriteEntityElo.DEFAULT_RATING_DEVIATION,
                    baseElo = seedElo,
                    matchCount = 0,
                    rankedSongCount = agg?.tracks?.size ?: 0,
                    totalAlbumTracks = null,
                    avgSongElo = agg?.metrics?.avgSongElo ?: seedElo,
                    updatedAt = nowMs,
                )
            }

            for ((key, agg) in artistAggByKey) {
                if (key in seededArtists) continue
                if (agg.tracks.size < clean.minSongsForArtist) continue
                val seedElo = computeCandidateSeedEloFromScore(agg.metrics.score)
                val dynamicArt = bestArtByArtistKey[key]
                val topAlbumSubtitle = topAlbumTitleByArtistKey[key]
                    ?.let { "Top album: $it" }
                    ?: ""
                seededArtists[key] = FavoriteEntityElo(
                    entityKey = key,
                    entityType = FavoriteEntityType.ARTIST.dbValue,
                    displayName = agg.displayName,
                    subtitle = topAlbumSubtitle,
                    artworkUrl = dynamicArt,
                    inPlaylist = false,
                    playlistPosition = null,
                    representativeTrackId = null,
                    representativeTrackUri = null,
                    representativeTrackTitle = null,
                    elo = seedElo,
                    ratingDeviation = FavoriteEntityElo.CANDIDATE_RATING_DEVIATION,
                    baseElo = seedElo,
                    matchCount = 0,
                    rankedSongCount = agg.tracks.size,
                    totalAlbumTracks = null,
                    avgSongElo = agg.metrics.avgSongElo,
                    updatedAt = nowMs,
                )
            }

            return finalAlbums to seededArtists.values.sortedByDescending { it.elo }
        }

        /**
         * Resolves each artist's displayed artwork URL in the app UX:
         * 1. Highest-ranked Album by that artist that has cover art.
         * 2. Fallback: highest-ranked Song credited to that artist that has cover art.
         */
        fun computeBestArtistArtworkMap(
            albums: List<FavoriteEntityElo>,
            tracks: List<TrackEloEntity>,
        ): Map<String, String> {
            val result = HashMap<String, String>()

            // Pass 1: Highest-ranked album cover art per artist
            val albumsByElo = albums
                .filter { it.entityType == FavoriteEntityType.ALBUM.dbValue && !it.artworkUrl.isNullOrBlank() }
                .sortedByDescending { it.elo }
            for (album in albumsByElo) {
                val artistKey = FavoriteEntityNormalizer.canonicalArtistKey(album.subtitle)
                if (artistKey !in result) {
                    result[artistKey] = album.artworkUrl!!
                }
            }

            // Pass 2: Fallback to highest-ranked song cover art per credited artist
            val tracksByElo = tracks
                .filter { !it.albumArtUrl.isNullOrBlank() }
                .sortedByDescending { it.elo }
            for (track in tracksByElo) {
                for (artistName in FavoriteEntityNormalizer.extractCreditedArtists(track)) {
                    val artistKey = FavoriteEntityNormalizer.canonicalArtistKey(artistName)
                    if (artistKey !in result) {
                        result[artistKey] = track.albumArtUrl!!
                    }
                }
            }

            return result
        }

        private fun computeTopAlbumTitleByArtist(albums: List<FavoriteEntityElo>): Map<String, String> {
            val result = HashMap<String, String>()
            albums
                .filter { it.entityType == FavoriteEntityType.ALBUM.dbValue }
                .sortedByDescending { it.elo }
                .forEach { album ->
                    val artistKey = FavoriteEntityNormalizer.canonicalArtistKey(album.subtitle)
                    if (artistKey !in result && album.displayName.isNotBlank()) {
                        result[artistKey] = album.displayName
                    }
                }
            return result
        }

        /**
         * Pure incremental diff for Favorite Album & Artist candidates derived from a post-sync
         * song library snapshot:
         * - Discovers newly qualifying album/artist candidates (using the exact same thresholds
         *   and contender-band Elo seeding as [computeSeededEntities]).
         * - Identifies non-playlist candidates that dropped below threshold for confirmation-gated
         *   removal (never proposes deleting in-playlist favorites).
         * - Refreshes cached song count / avg Elo / dynamic artist artwork on existing entities
         *   without ever altering Elo, RD, match counts, or pinned playlist tracks.
         */
        fun computeCandidateSyncDiff(
            projectedLibraryTracks: List<TrackEloEntity>,
            existingFavoriteEntities: List<FavoriteEntityElo>,
            config: FavoriteEntitiesConfig,
            allowRemovals: Boolean = true,
            nowMs: Long = System.currentTimeMillis(),
        ): FavoriteCandidateSyncDiff {
            if (existingFavoriteEntities.isEmpty()) return FavoriteCandidateSyncDiff()

            val clean = config.sanitized()
            val existingByKey = existingFavoriteEntities.associateBy { it.entityKey }
            val existingAlbums = existingFavoriteEntities.filter { it.type == FavoriteEntityType.ALBUM }
            val existingArtists = existingFavoriteEntities.filter { it.type == FavoriteEntityType.ARTIST }

            // 1. Aggregate projected library albums
            val albumBuckets = LinkedHashMap<String, MutableList<TrackEloEntity>>()
            for (track in projectedLibraryTracks) {
                val key = FavoriteEntityNormalizer.canonicalAlbumKeyForTrack(track) ?: continue
                albumBuckets.getOrPut(key) { mutableListOf() }.add(track)
            }
            val albumAggByKey = albumBuckets.mapValues { (key, tracks) ->
                val sorted = tracks.sortedByDescending { it.elo }
                val cleanTitles = tracks.mapNotNull {
                    FavoriteEntityNormalizer.effectiveAlbumName(it)?.let(FavoriteEntityNormalizer::stripEditionSuffixes)
                }.filter { it.isNotBlank() }
                val displayTitle = cleanTitles.minByOrNull { it.length }
                    ?: FavoriteEntityNormalizer.effectiveAlbumName(sorted.first()).orEmpty()
                val albumArtist = FavoriteEntityNormalizer.resolveAlbumArtist(sorted.first())
                val art = sorted.firstNotNullOfOrNull { FavoriteEntityNormalizer.effectiveAlbumArtUrl(it) }
                val metrics = EntityScoreCalculator.computeAlbumMetrics(tracks = sorted)
                AlbumAggregate(
                    key = key,
                    displayTitle = displayTitle,
                    albumArtist = albumArtist,
                    tracks = sorted,
                    artworkUrl = art,
                    metrics = metrics,
                )
            }

            // 2. Aggregate projected library artists (all credited artists including features)
            val artistBuckets = LinkedHashMap<String, MutableList<Pair<String, TrackEloEntity>>>()
            for (track in projectedLibraryTracks) {
                val credited = FavoriteEntityNormalizer.extractCreditedArtists(track)
                val seenKeysForTrack = HashSet<String>(credited.size)
                for (name in credited) {
                    val key = FavoriteEntityNormalizer.canonicalArtistKey(name)
                    if (seenKeysForTrack.add(key)) {
                        artistBuckets.getOrPut(key) { mutableListOf() }.add(name to track)
                    }
                }
            }
            val artistAggByKey = artistBuckets.mapValues { (key, pairs) ->
                val displayName = pairs.groupingBy { it.first }.eachCount().maxByOrNull { it.value }?.key
                    ?: pairs.first().first
                val sortedTracks = pairs.map { it.second }.sortedByDescending { it.elo }
                val metrics = EntityScoreCalculator.computeArtistMetrics(tracks = sortedTracks)
                ArtistAggregate(
                    key = key,
                    displayName = displayName,
                    tracks = sortedTracks,
                    metrics = metrics,
                )
            }

            // 3. Evaluate Album additions, updates, and below-threshold candidate removals
            val addedAlbums = mutableListOf<FavoriteEntityElo>()
            for ((key, agg) in albumAggByKey) {
                if (key in existingByKey) continue
                if (agg.metrics.rankedSongCount < clean.minSongsForAlbum) continue
                val seedElo = computeCandidateSeedEloFromScore(agg.metrics.score)
                addedAlbums.add(
                    FavoriteEntityElo(
                        entityKey = key,
                        entityType = FavoriteEntityType.ALBUM.dbValue,
                        displayName = agg.displayTitle,
                        subtitle = agg.albumArtist,
                        artworkUrl = agg.artworkUrl,
                        inPlaylist = false,
                        playlistPosition = null,
                        representativeTrackId = null,
                        representativeTrackUri = null,
                        representativeTrackTitle = null,
                        elo = seedElo,
                        ratingDeviation = FavoriteEntityElo.CANDIDATE_RATING_DEVIATION,
                        baseElo = seedElo,
                        matchCount = 0,
                        rankedSongCount = agg.metrics.rankedSongCount,
                        totalAlbumTracks = agg.metrics.totalAlbumTracks,
                        avgSongElo = agg.metrics.avgSongElo,
                        updatedAt = nowMs,
                    ),
                )
            }

            val updatedAlbums = mutableListOf<FavoriteEntityElo>()
            val removableAlbums = mutableListOf<FavoriteEntityElo>()
            val removedAlbumKeys = HashSet<String>()
            for (existing in existingAlbums) {
                val agg = albumAggByKey[existing.entityKey]
                val projectedCount = agg?.metrics?.rankedSongCount ?: 0
                if (!existing.inPlaylist && projectedCount < clean.minSongsForAlbum) {
                    if (allowRemovals) {
                        removableAlbums.add(existing.copy(rankedSongCount = projectedCount))
                        removedAlbumKeys.add(existing.entityKey)
                    }
                    continue
                }
                val nextTotal = agg?.metrics?.totalAlbumTracks ?: existing.totalAlbumTracks
                val nextAvg = agg?.metrics?.avgSongElo ?: if (projectedCount == 0) existing.elo else existing.avgSongElo
                val nextArt = existing.artworkUrl?.takeIf { it.isNotBlank() } ?: agg?.artworkUrl
                val changed = existing.rankedSongCount != projectedCount ||
                    existing.totalAlbumTracks != nextTotal ||
                    kotlin.math.abs(existing.avgSongElo - nextAvg) > 0.01 ||
                    existing.artworkUrl != nextArt
                if (changed) {
                    updatedAlbums.add(
                        existing.copy(
                            rankedSongCount = projectedCount,
                            totalAlbumTracks = nextTotal,
                            avgSongElo = nextAvg,
                            artworkUrl = nextArt,
                            updatedAt = nowMs,
                        ),
                    )
                }
            }

            // 4. Compute dynamic artist artwork & top album subtitle from projected effective albums
            val updatedAlbumsByKey = updatedAlbums.associateBy { it.entityKey }
            val effectiveAlbums = buildList {
                for (existing in existingAlbums) {
                    if (existing.entityKey !in removedAlbumKeys) {
                        add(updatedAlbumsByKey[existing.entityKey] ?: existing)
                    }
                }
                addAll(addedAlbums)
            }
            val bestArtByArtistKey = computeBestArtistArtworkMap(effectiveAlbums, projectedLibraryTracks)
            val topAlbumTitleByArtistKey = computeTopAlbumTitleByArtist(effectiveAlbums)

            // 5. Evaluate Artist additions, updates, and below-threshold candidate removals
            val addedArtists = mutableListOf<FavoriteEntityElo>()
            for ((key, agg) in artistAggByKey) {
                if (key in existingByKey) continue
                if (agg.metrics.rankedSongCount < clean.minSongsForArtist) continue
                val seedElo = computeCandidateSeedEloFromScore(agg.metrics.score)
                val dynamicArt = bestArtByArtistKey[key]
                val topAlbumSubtitle = topAlbumTitleByArtistKey[key]?.let { "Top album: $it" } ?: ""
                addedArtists.add(
                    FavoriteEntityElo(
                        entityKey = key,
                        entityType = FavoriteEntityType.ARTIST.dbValue,
                        displayName = agg.displayName,
                        subtitle = topAlbumSubtitle,
                        artworkUrl = dynamicArt,
                        inPlaylist = false,
                        playlistPosition = null,
                        representativeTrackId = null,
                        representativeTrackUri = null,
                        representativeTrackTitle = null,
                        elo = seedElo,
                        ratingDeviation = FavoriteEntityElo.CANDIDATE_RATING_DEVIATION,
                        baseElo = seedElo,
                        matchCount = 0,
                        rankedSongCount = agg.metrics.rankedSongCount,
                        totalAlbumTracks = null,
                        avgSongElo = agg.metrics.avgSongElo,
                        updatedAt = nowMs,
                    ),
                )
            }

            val updatedArtists = mutableListOf<FavoriteEntityElo>()
            val removableArtists = mutableListOf<FavoriteEntityElo>()
            for (existing in existingArtists) {
                val agg = artistAggByKey[existing.entityKey]
                val projectedCount = agg?.metrics?.rankedSongCount ?: 0
                if (!existing.inPlaylist && projectedCount < clean.minSongsForArtist) {
                    if (allowRemovals) {
                        removableArtists.add(existing.copy(rankedSongCount = projectedCount))
                    }
                    continue
                }
                val nextAvg = agg?.metrics?.avgSongElo ?: if (projectedCount == 0) existing.elo else existing.avgSongElo
                val nextArt = bestArtByArtistKey[existing.entityKey] ?: existing.artworkUrl
                val nextSubtitle = topAlbumTitleByArtistKey[existing.entityKey]
                    ?.let { "Top album: $it" }
                    ?: existing.subtitle
                val changed = existing.rankedSongCount != projectedCount ||
                    kotlin.math.abs(existing.avgSongElo - nextAvg) > 0.01 ||
                    existing.artworkUrl != nextArt ||
                    existing.subtitle != nextSubtitle
                if (changed) {
                    updatedArtists.add(
                        existing.copy(
                            rankedSongCount = projectedCount,
                            avgSongElo = nextAvg,
                            artworkUrl = nextArt,
                            subtitle = nextSubtitle,
                            updatedAt = nowMs,
                        ),
                    )
                }
            }

            val sortedAdded = (addedAlbums + addedArtists).sortedWith(
                compareBy<FavoriteEntityElo> { it.type != FavoriteEntityType.ALBUM }
                    .thenByDescending { it.elo }
                    .thenBy { it.displayName.lowercase() },
            )
            val sortedRemovable = (removableAlbums + removableArtists).sortedWith(
                compareByDescending<FavoriteEntityElo> { it.elo }
                    .thenBy { it.displayName.lowercase() },
            )

            return FavoriteCandidateSyncDiff(
                addedCandidates = sortedAdded,
                updatedExisting = updatedAlbums + updatedArtists,
                removableCandidates = sortedRemovable,
            )
        }

        data class LegacyEntityRepairPlan(
            val keyMigrations: Map<String, String> = emptyMap(),
            val entitiesToUpsert: List<FavoriteEntityElo> = emptyList(),
            val keysToDelete: List<String> = emptyList(),
        )

        /**
         * Detects legacy `::untitled` album keys or `artist:unknown` artist keys created before
         * Unicode `\p{L}` normalization (e.g., CJK albums like G.E.M.'s 啓示錄 / 倒數 collapsing
         * into `album:g e m::untitled`) and migrates them to their true canonical keys while
         * preserving Elo, RD, match counts, playlist membership, and comparison logs.
         */
        fun buildLegacyUntitledRepairPlan(
            existingFavorites: List<FavoriteEntityElo>,
            libraryTracks: List<TrackEloEntity>,
            cachedTracksById: Map<String, NormalizedTrack> = emptyMap(),
            nowMs: Long = System.currentTimeMillis(),
        ): LegacyEntityRepairPlan {
            if (existingFavorites.isEmpty()) return LegacyEntityRepairPlan()

            val existingByKey = existingFavorites.associateBy { it.entityKey }
            val libraryById = libraryTracks.associateBy { it.trackId }
            val albumTracksByKey = HashMap<String, MutableList<TrackEloEntity>>()
            for (t in libraryTracks) {
                val k = FavoriteEntityNormalizer.canonicalAlbumKeyForTrack(t) ?: continue
                albumTracksByKey.getOrPut(k) { mutableListOf() }.add(t)
            }

            val keyMigrations = LinkedHashMap<String, String>()
            val upsertsByKey = LinkedHashMap<String, FavoriteEntityElo>()
            val keysToDelete = LinkedHashSet<String>()

            for (entity in existingFavorites) {
                when (entity.type) {
                    FavoriteEntityType.ALBUM -> {
                        val isLegacyBroken = entity.entityKey.endsWith("::untitled") ||
                            (entity.entityKey.startsWith("album:various::") &&
                                FavoriteEntityNormalizer.normalizeToken(entity.subtitle).isNotEmpty())
                        if (!isLegacyBroken) continue

                        val repDb = entity.representativeTrackId?.let { libraryById[it] }
                            ?: entity.representativeTrackTitle?.takeIf { it.isNotBlank() }?.let { repTitle ->
                                val normRepTitle = FavoriteEntityNormalizer.normalizeToken(repTitle)
                                val normEntityArtist = FavoriteEntityNormalizer.normalizeToken(entity.subtitle)
                                libraryTracks.firstOrNull { t ->
                                    FavoriteEntityNormalizer.normalizeToken(t.title) == normRepTitle &&
                                        (normEntityArtist.isEmpty() ||
                                            FavoriteEntityNormalizer.normalizeToken(FavoriteEntityNormalizer.resolveAlbumArtist(t)) == normEntityArtist)
                                }
                            }
                        val repCache = entity.representativeTrackId?.let { cachedTracksById[it] }

                        val resolvedAlbumName: String? = when {
                            repDb != null -> FavoriteEntityNormalizer.effectiveAlbumName(repDb)
                            repCache != null && repCache.albumName.isNotBlank() -> repCache.albumName
                            else -> entity.displayName.takeIf { it.isNotBlank() }
                        }
                        val resolvedArtist: String = when {
                            repDb != null -> FavoriteEntityNormalizer.resolveAlbumArtist(repDb)
                            repCache != null -> FavoriteEntityNormalizer.resolveAlbumArtist(repCache)
                            else -> entity.subtitle
                        }.ifBlank { entity.subtitle }

                        val repairedKey = resolvedAlbumName?.let {
                            FavoriteEntityNormalizer.canonicalAlbumKey(resolvedArtist, it)
                        } ?: continue

                        if (repairedKey == entity.entityKey || repairedKey.endsWith("::untitled")) continue

                        val matchedTracks = albumTracksByKey[repairedKey].orEmpty()
                        val liveMetrics = if (matchedTracks.isNotEmpty()) {
                            EntityScoreCalculator.computeAlbumMetrics(
                                tracks = matchedTracks,
                                fallbackTotalTracks = repDb?.let { FavoriteEntityNormalizer.effectiveAlbumTotalTracks(it) }
                                    ?: repCache?.albumTotalTracks,
                            )
                        } else {
                            null
                        }
                        val cleanDisplayTitle = FavoriteEntityNormalizer.stripEditionSuffixes(resolvedAlbumName)
                            .ifBlank { resolvedAlbumName }
                        val resolvedArt = repDb?.let { FavoriteEntityNormalizer.effectiveAlbumArtUrl(it) }
                            ?: repCache?.albumImageUrl
                            ?: matchedTracks.firstNotNullOfOrNull { FavoriteEntityNormalizer.effectiveAlbumArtUrl(it) }
                            ?: entity.artworkUrl
                        val resolvedTotalTracks = liveMetrics?.totalAlbumTracks
                            ?: repDb?.let { FavoriteEntityNormalizer.effectiveAlbumTotalTracks(it) }
                            ?: repCache?.albumTotalTracks
                            ?: entity.totalAlbumTracks

                        val existingTarget = upsertsByKey[repairedKey] ?: existingByKey[repairedKey]
                        val merged = if (existingTarget != null) {
                            val preferEntityPlaylist = entity.inPlaylist && !existingTarget.inPlaylist
                            val preferEntityRating = entity.matchCount > existingTarget.matchCount ||
                                (entity.matchCount == existingTarget.matchCount && entity.inPlaylist && !existingTarget.inPlaylist)
                            existingTarget.copy(
                                displayName = cleanDisplayTitle.ifBlank { existingTarget.displayName },
                                subtitle = resolvedArtist.ifBlank { existingTarget.subtitle },
                                artworkUrl = resolvedArt ?: existingTarget.artworkUrl,
                                inPlaylist = existingTarget.inPlaylist || entity.inPlaylist,
                                playlistPosition = if (preferEntityPlaylist) entity.playlistPosition else (existingTarget.playlistPosition ?: entity.playlistPosition),
                                representativeTrackId = if (preferEntityPlaylist) entity.representativeTrackId else (existingTarget.representativeTrackId ?: entity.representativeTrackId),
                                representativeTrackUri = if (preferEntityPlaylist) entity.representativeTrackUri else (existingTarget.representativeTrackUri ?: entity.representativeTrackUri),
                                representativeTrackTitle = if (preferEntityPlaylist) entity.representativeTrackTitle else (existingTarget.representativeTrackTitle ?: entity.representativeTrackTitle),
                                elo = if (preferEntityRating) entity.elo else existingTarget.elo,
                                ratingDeviation = if (preferEntityRating) entity.ratingDeviation else existingTarget.ratingDeviation,
                                baseElo = if (preferEntityRating) entity.baseElo else existingTarget.baseElo,
                                matchCount = maxOf(existingTarget.matchCount, entity.matchCount),
                                rankedSongCount = liveMetrics?.rankedSongCount ?: existingTarget.rankedSongCount,
                                totalAlbumTracks = resolvedTotalTracks ?: existingTarget.totalAlbumTracks,
                                avgSongElo = liveMetrics?.avgSongElo ?: existingTarget.avgSongElo,
                                updatedAt = nowMs,
                            )
                        } else {
                            entity.copy(
                                entityKey = repairedKey,
                                displayName = cleanDisplayTitle,
                                subtitle = resolvedArtist,
                                artworkUrl = resolvedArt,
                                rankedSongCount = liveMetrics?.rankedSongCount ?: entity.rankedSongCount,
                                totalAlbumTracks = resolvedTotalTracks,
                                avgSongElo = liveMetrics?.avgSongElo ?: entity.avgSongElo,
                                updatedAt = nowMs,
                            )
                        }
                        keyMigrations[entity.entityKey] = repairedKey
                        keysToDelete.add(entity.entityKey)
                        upsertsByKey[repairedKey] = merged
                    }

                    FavoriteEntityType.ARTIST -> {
                        if (entity.entityKey != "artist:unknown") continue
                        val repairedKey = FavoriteEntityNormalizer.canonicalArtistKey(entity.displayName)
                        if (repairedKey == entity.entityKey || repairedKey == "artist:unknown") continue

                        val existingTarget = upsertsByKey[repairedKey] ?: existingByKey[repairedKey]
                        val merged = if (existingTarget != null) {
                            existingTarget.copy(
                                inPlaylist = existingTarget.inPlaylist || entity.inPlaylist,
                                playlistPosition = existingTarget.playlistPosition ?: entity.playlistPosition,
                                representativeTrackId = existingTarget.representativeTrackId ?: entity.representativeTrackId,
                                representativeTrackUri = existingTarget.representativeTrackUri ?: entity.representativeTrackUri,
                                representativeTrackTitle = existingTarget.representativeTrackTitle ?: entity.representativeTrackTitle,
                                matchCount = maxOf(existingTarget.matchCount, entity.matchCount),
                                updatedAt = nowMs,
                            )
                        } else {
                            entity.copy(entityKey = repairedKey, updatedAt = nowMs)
                        }
                        keyMigrations[entity.entityKey] = repairedKey
                        keysToDelete.add(entity.entityKey)
                        upsertsByKey[repairedKey] = merged
                    }
                }
            }

            return LegacyEntityRepairPlan(
                keyMigrations = keyMigrations,
                entitiesToUpsert = upsertsByKey.values.toList(),
                keysToDelete = keysToDelete.toList(),
            )
        }

        /**
         * Pure non-destructive sync of Favorite Albums & Favorite Artists against the current
         * Spotify playlists and library tracks.
         *
         * Guarantees:
         * - Existing entities ALWAYS preserve their exact `elo`, `ratingDeviation`, `baseElo`, and
         *   `matchCount` — whether they stay in the playlist, move position, join the playlist from
         *   Candidates, or leave the playlist.
         * - A `null` playlist argument means that playlist is unconfigured or was skipped, so
         *   existing `inPlaylist` membership for that entity type is untouched.
         * - Removed playlist entries that still have library tracks or match history are demoted
         *   to non-playlist entries (`inPlaylist = false`, `playlistPosition = null`) with Elo intact;
         *   only entries with 0 library tracks and 0 matches are marked for deletion.
         */
        fun computeFavoritePlaylistSync(
            existingEntities: List<FavoriteEntityElo>,
            libraryTracks: List<TrackEloEntity>,
            favoriteAlbumPlaylistTracks: List<NormalizedTrack>?,
            favoriteArtistPlaylistTracks: List<NormalizedTrack>?,
            config: FavoriteEntitiesConfig,
            targetType: FavoriteEntityType? = null,
            nowMs: Long = System.currentTimeMillis(),
        ): FavoritePlaylistSyncPlan {
            val clean = config.sanitized()
            val syncAlbums = targetType == null || targetType == FavoriteEntityType.ALBUM
            val syncArtists = targetType == null || targetType == FavoriteEntityType.ARTIST
            val existingAlbumsByKey = existingEntities
                .filter { it.type == FavoriteEntityType.ALBUM }
                .associateBy { it.entityKey }
            val existingArtistsByKey = existingEntities
                .filter { it.type == FavoriteEntityType.ARTIST }
                .associateBy { it.entityKey }

            // 1. Aggregate Library Albums
            val albumBuckets = LinkedHashMap<String, MutableList<TrackEloEntity>>()
            for (track in libraryTracks) {
                val key = FavoriteEntityNormalizer.canonicalAlbumKeyForTrack(track) ?: continue
                albumBuckets.getOrPut(key) { mutableListOf() }.add(track)
            }
            val albumAggByKey = albumBuckets.mapValues { (key, tracks) ->
                val sorted = tracks.sortedByDescending { it.elo }
                val cleanTitles = tracks.mapNotNull {
                    FavoriteEntityNormalizer.effectiveAlbumName(it)?.let(FavoriteEntityNormalizer::stripEditionSuffixes)
                }.filter { it.isNotBlank() }
                val displayTitle = cleanTitles.minByOrNull { it.length }
                    ?: FavoriteEntityNormalizer.effectiveAlbumName(sorted.first()).orEmpty()
                val albumArtist = FavoriteEntityNormalizer.resolveAlbumArtist(sorted.first())
                val art = sorted.firstNotNullOfOrNull { FavoriteEntityNormalizer.effectiveAlbumArtUrl(it) }
                val metrics = EntityScoreCalculator.computeAlbumMetrics(tracks = sorted)
                AlbumAggregate(
                    key = key,
                    displayTitle = displayTitle,
                    albumArtist = albumArtist,
                    tracks = sorted,
                    artworkUrl = art,
                    metrics = metrics,
                )
            }

            // 2. Aggregate Library Artists
            val artistBuckets = LinkedHashMap<String, MutableList<Pair<String, TrackEloEntity>>>()
            for (track in libraryTracks) {
                val credited = FavoriteEntityNormalizer.extractCreditedArtists(track)
                val seenKeysForTrack = HashSet<String>(credited.size)
                for (name in credited) {
                    val key = FavoriteEntityNormalizer.canonicalArtistKey(name)
                    if (seenKeysForTrack.add(key)) {
                        artistBuckets.getOrPut(key) { mutableListOf() }.add(name to track)
                    }
                }
            }
            val artistAggByKey = artistBuckets.mapValues { (key, pairs) ->
                val displayName = pairs.groupingBy { it.first }.eachCount().maxByOrNull { it.value }?.key
                    ?: pairs.first().first
                val sortedTracks = pairs.map { it.second }.sortedByDescending { it.elo }
                val metrics = EntityScoreCalculator.computeArtistMetrics(tracks = sortedTracks)
                ArtistAggregate(
                    key = key,
                    displayName = displayName,
                    tracks = sortedTracks,
                    metrics = metrics,
                )
            }

            val upsertsByKey = LinkedHashMap<String, FavoriteEntityElo>()
            val keysToDelete = LinkedHashSet<String>()
            var addedToPlaylist = 0
            var removedFromPlaylist = 0
            var positionsUpdated = 0
            var candidatesAdded = 0

            // 3. Reconcile Albums
            val projectedAlbumsByKey = LinkedHashMap(existingAlbumsByKey)
            val albumHandledKeys = HashSet<String>()

            if (syncAlbums && favoriteAlbumPlaylistTracks != null) {
                val uniqueFavAlbums = mutableListOf<Pair<String, NormalizedTrack>>()
                val seenFavAlbumKeys = HashSet<String>()
                for (track in favoriteAlbumPlaylistTracks) {
                    val key = FavoriteEntityNormalizer.canonicalAlbumKeyForTrack(track) ?: continue
                    if (seenFavAlbumKeys.add(key)) {
                        uniqueFavAlbums.add(key to track)
                    }
                }
                val totalFavAlbums = uniqueFavAlbums.size
                uniqueFavAlbums.forEachIndexed { pos, (key, repTrack) ->
                    albumHandledKeys.add(key)
                    val agg = albumAggByKey[key]
                    val metrics = agg?.let {
                        EntityScoreCalculator.computeAlbumMetrics(
                            tracks = it.tracks,
                            fallbackTotalTracks = repTrack.albumTotalTracks,
                        )
                    }
                    val resolvedTotalTracks = metrics?.totalAlbumTracks ?: repTrack.albumTotalTracks
                    val existing = existingAlbumsByKey[key]
                    if (existing != null) {
                        if (!existing.inPlaylist) {
                            addedToPlaylist += 1
                        } else if (existing.playlistPosition != pos) {
                            positionsUpdated += 1
                        }
                        val nextRankedCount = agg?.tracks?.size ?: existing.rankedSongCount
                        val nextTotal = resolvedTotalTracks ?: existing.totalAlbumTracks
                        val nextAvg = agg?.metrics?.avgSongElo ?: existing.avgSongElo
                        val nextArt = existing.artworkUrl?.takeIf { it.isNotBlank() }
                            ?: agg?.artworkUrl
                            ?: repTrack.albumImageUrl
                        val changed = !existing.inPlaylist ||
                            existing.playlistPosition != pos ||
                            existing.representativeTrackId != repTrack.id ||
                            existing.representativeTrackUri != repTrack.uri ||
                            existing.representativeTrackTitle != repTrack.name ||
                            existing.rankedSongCount != nextRankedCount ||
                            existing.totalAlbumTracks != nextTotal ||
                            kotlin.math.abs(existing.avgSongElo - nextAvg) > 0.01 ||
                            existing.artworkUrl != nextArt
                        val updated = existing.copy(
                            inPlaylist = true,
                            playlistPosition = pos,
                            representativeTrackId = repTrack.id,
                            representativeTrackUri = repTrack.uri,
                            representativeTrackTitle = repTrack.name,
                            rankedSongCount = nextRankedCount,
                            totalAlbumTracks = nextTotal,
                            avgSongElo = nextAvg,
                            artworkUrl = nextArt,
                            updatedAt = if (changed) nowMs else existing.updatedAt,
                        )
                        projectedAlbumsByKey[key] = updated
                        if (changed) upsertsByKey[key] = updated
                    } else {
                        val seedElo = computePlaylistSeedElo(position = pos, totalInPlaylist = totalFavAlbums)
                        val cleanTitle = agg?.displayTitle
                            ?: FavoriteEntityNormalizer.stripEditionSuffixes(repTrack.albumName)
                                .ifBlank { repTrack.albumName }
                        val artistLabel = agg?.albumArtist
                            ?: FavoriteEntityNormalizer.resolveAlbumArtist(repTrack)
                        val art = agg?.artworkUrl ?: repTrack.albumImageUrl
                        val created = FavoriteEntityElo(
                            entityKey = key,
                            entityType = FavoriteEntityType.ALBUM.dbValue,
                            displayName = cleanTitle,
                            subtitle = artistLabel,
                            artworkUrl = art,
                            inPlaylist = true,
                            playlistPosition = pos,
                            representativeTrackId = repTrack.id,
                            representativeTrackUri = repTrack.uri,
                            representativeTrackTitle = repTrack.name,
                            elo = seedElo,
                            ratingDeviation = FavoriteEntityElo.DEFAULT_RATING_DEVIATION,
                            baseElo = seedElo,
                            matchCount = 0,
                            rankedSongCount = agg?.tracks?.size ?: 0,
                            totalAlbumTracks = resolvedTotalTracks,
                            avgSongElo = agg?.metrics?.avgSongElo ?: seedElo,
                            updatedAt = nowMs,
                        )
                        addedToPlaylist += 1
                        projectedAlbumsByKey[key] = created
                        upsertsByKey[key] = created
                    }
                }

                // Albums removed from the Favorite Albums playlist
                for (existing in existingAlbumsByKey.values) {
                    if (!existing.inPlaylist || existing.entityKey in seenFavAlbumKeys) continue
                    albumHandledKeys.add(existing.entityKey)
                    removedFromPlaylist += 1
                    val agg = albumAggByKey[existing.entityKey]
                    val songCount = agg?.tracks?.size ?: 0
                    if (songCount == 0 && existing.matchCount == 0) {
                        projectedAlbumsByKey.remove(existing.entityKey)
                        keysToDelete.add(existing.entityKey)
                    } else {
                        val demoted = existing.copy(
                            inPlaylist = false,
                            playlistPosition = null,
                            representativeTrackId = null,
                            representativeTrackUri = null,
                            representativeTrackTitle = null,
                            rankedSongCount = songCount,
                            totalAlbumTracks = agg?.metrics?.totalAlbumTracks ?: existing.totalAlbumTracks,
                            avgSongElo = agg?.metrics?.avgSongElo ?: existing.avgSongElo,
                            artworkUrl = existing.artworkUrl?.takeIf { it.isNotBlank() } ?: agg?.artworkUrl,
                            updatedAt = nowMs,
                        )
                        projectedAlbumsByKey[existing.entityKey] = demoted
                        upsertsByKey[existing.entityKey] = demoted
                    }
                }
            }

            // Add newly qualifying library album candidates & refresh non-playlist album stats
            if (syncAlbums) {
            for ((key, agg) in albumAggByKey) {
                val existing = projectedAlbumsByKey[key]
                if (existing == null) {
                    if (agg.tracks.size < clean.minSongsForAlbum) continue
                    val seedElo = computeCandidateSeedEloFromScore(agg.metrics.score)
                    val candidate = FavoriteEntityElo(
                        entityKey = key,
                        entityType = FavoriteEntityType.ALBUM.dbValue,
                        displayName = agg.displayTitle,
                        subtitle = agg.albumArtist,
                        artworkUrl = agg.artworkUrl,
                        inPlaylist = false,
                        playlistPosition = null,
                        representativeTrackId = null,
                        representativeTrackUri = null,
                        representativeTrackTitle = null,
                        elo = seedElo,
                        ratingDeviation = FavoriteEntityElo.CANDIDATE_RATING_DEVIATION,
                        baseElo = seedElo,
                        matchCount = 0,
                        rankedSongCount = agg.tracks.size,
                        totalAlbumTracks = agg.metrics.totalAlbumTracks,
                        avgSongElo = agg.metrics.avgSongElo,
                        updatedAt = nowMs,
                    )
                    candidatesAdded += 1
                    projectedAlbumsByKey[key] = candidate
                    upsertsByKey[key] = candidate
                } else if (key !in albumHandledKeys) {
                    val nextTotal = agg.metrics.totalAlbumTracks ?: existing.totalAlbumTracks
                    val nextArt = existing.artworkUrl?.takeIf { it.isNotBlank() } ?: agg.artworkUrl
                    val changed = existing.rankedSongCount != agg.tracks.size ||
                        existing.totalAlbumTracks != nextTotal ||
                        kotlin.math.abs(existing.avgSongElo - agg.metrics.avgSongElo) > 0.01 ||
                        existing.artworkUrl != nextArt
                    if (changed) {
                        val refreshed = existing.copy(
                            rankedSongCount = agg.tracks.size,
                            totalAlbumTracks = nextTotal,
                            avgSongElo = agg.metrics.avgSongElo,
                            artworkUrl = nextArt,
                            updatedAt = nowMs,
                        )
                        projectedAlbumsByKey[key] = refreshed
                        upsertsByKey[key] = refreshed
                    }
                }
            }
            }

            // 4. Compute dynamic artist artwork & top album titles from projected albums
            val projectedAlbums = projectedAlbumsByKey.values.toList()
            val bestArtByArtistKey = computeBestArtistArtworkMap(projectedAlbums, libraryTracks)
            val topAlbumTitleByArtistKey = computeTopAlbumTitleByArtist(projectedAlbums)

            // 5. Reconcile Artists
            val projectedArtistsByKey = LinkedHashMap(existingArtistsByKey)
            val artistHandledKeys = HashSet<String>()

            if (syncArtists && favoriteArtistPlaylistTracks != null) {
                val uniqueFavArtists = mutableListOf<Triple<String, String, NormalizedTrack>>()
                val seenFavArtistKeys = HashSet<String>()
                for (track in favoriteArtistPlaylistTracks) {
                    val primaryArtist = FavoriteEntityNormalizer.extractCreditedArtists(track).firstOrNull()
                        ?: continue
                    val key = FavoriteEntityNormalizer.canonicalArtistKey(primaryArtist)
                    if (seenFavArtistKeys.add(key)) {
                        uniqueFavArtists.add(Triple(key, primaryArtist, track))
                    }
                }
                val totalFavArtists = uniqueFavArtists.size
                uniqueFavArtists.forEachIndexed { pos, (key, rawName, repTrack) ->
                    artistHandledKeys.add(key)
                    val agg = artistAggByKey[key]
                    val existing = existingArtistsByKey[key]
                    val dynamicArt = bestArtByArtistKey[key] ?: repTrack.albumImageUrl
                    val topAlbumSubtitle = topAlbumTitleByArtistKey[key]
                        ?.let { "Top album: $it" }
                        ?: repTrack.albumName.takeIf { it.isNotBlank() }?.let { "Via $it" }
                        ?: ""
                    if (existing != null) {
                        if (!existing.inPlaylist) {
                            addedToPlaylist += 1
                        } else if (existing.playlistPosition != pos) {
                            positionsUpdated += 1
                        }
                        val nextRankedCount = agg?.tracks?.size ?: existing.rankedSongCount
                        val nextAvg = agg?.metrics?.avgSongElo ?: existing.avgSongElo
                        val nextArt = dynamicArt ?: existing.artworkUrl
                        val nextSubtitle = topAlbumTitleByArtistKey[key]?.let { "Top album: $it" }
                            ?: existing.subtitle.ifBlank { topAlbumSubtitle }
                        val changed = !existing.inPlaylist ||
                            existing.playlistPosition != pos ||
                            existing.representativeTrackId != repTrack.id ||
                            existing.representativeTrackUri != repTrack.uri ||
                            existing.representativeTrackTitle != repTrack.name ||
                            existing.rankedSongCount != nextRankedCount ||
                            kotlin.math.abs(existing.avgSongElo - nextAvg) > 0.01 ||
                            existing.artworkUrl != nextArt ||
                            existing.subtitle != nextSubtitle
                        val updated = existing.copy(
                            inPlaylist = true,
                            playlistPosition = pos,
                            representativeTrackId = repTrack.id,
                            representativeTrackUri = repTrack.uri,
                            representativeTrackTitle = repTrack.name,
                            rankedSongCount = nextRankedCount,
                            avgSongElo = nextAvg,
                            artworkUrl = nextArt,
                            subtitle = nextSubtitle,
                            updatedAt = if (changed) nowMs else existing.updatedAt,
                        )
                        projectedArtistsByKey[key] = updated
                        if (changed) upsertsByKey[key] = updated
                    } else {
                        val seedElo = computePlaylistSeedElo(position = pos, totalInPlaylist = totalFavArtists)
                        val displayName = agg?.displayName ?: rawName
                        val created = FavoriteEntityElo(
                            entityKey = key,
                            entityType = FavoriteEntityType.ARTIST.dbValue,
                            displayName = displayName,
                            subtitle = topAlbumSubtitle,
                            artworkUrl = dynamicArt,
                            inPlaylist = true,
                            playlistPosition = pos,
                            representativeTrackId = repTrack.id,
                            representativeTrackUri = repTrack.uri,
                            representativeTrackTitle = repTrack.name,
                            elo = seedElo,
                            ratingDeviation = FavoriteEntityElo.DEFAULT_RATING_DEVIATION,
                            baseElo = seedElo,
                            matchCount = 0,
                            rankedSongCount = agg?.tracks?.size ?: 0,
                            totalAlbumTracks = null,
                            avgSongElo = agg?.metrics?.avgSongElo ?: seedElo,
                            updatedAt = nowMs,
                        )
                        addedToPlaylist += 1
                        projectedArtistsByKey[key] = created
                        upsertsByKey[key] = created
                    }
                }

                // Artists removed from the Favorite Artists playlist
                for (existing in existingArtistsByKey.values) {
                    if (!existing.inPlaylist || existing.entityKey in seenFavArtistKeys) continue
                    artistHandledKeys.add(existing.entityKey)
                    removedFromPlaylist += 1
                    val agg = artistAggByKey[existing.entityKey]
                    val songCount = agg?.tracks?.size ?: 0
                    if (songCount == 0 && existing.matchCount == 0) {
                        projectedArtistsByKey.remove(existing.entityKey)
                        keysToDelete.add(existing.entityKey)
                    } else {
                        val nextArt = bestArtByArtistKey[existing.entityKey] ?: existing.artworkUrl
                        val nextSubtitle = topAlbumTitleByArtistKey[existing.entityKey]
                            ?.let { "Top album: $it" }
                            ?: existing.subtitle
                        val demoted = existing.copy(
                            inPlaylist = false,
                            playlistPosition = null,
                            representativeTrackId = null,
                            representativeTrackUri = null,
                            representativeTrackTitle = null,
                            rankedSongCount = songCount,
                            avgSongElo = agg?.metrics?.avgSongElo ?: existing.avgSongElo,
                            artworkUrl = nextArt,
                            subtitle = nextSubtitle,
                            updatedAt = nowMs,
                        )
                        projectedArtistsByKey[existing.entityKey] = demoted
                        upsertsByKey[existing.entityKey] = demoted
                    }
                }
            }

            // Add newly qualifying library artist candidates & refresh non-playlist artist stats
            if (syncArtists) {
            for ((key, agg) in artistAggByKey) {
                val existing = projectedArtistsByKey[key]
                if (existing == null) {
                    if (agg.tracks.size < clean.minSongsForArtist) continue
                    val seedElo = computeCandidateSeedEloFromScore(agg.metrics.score)
                    val dynamicArt = bestArtByArtistKey[key]
                    val topAlbumSubtitle = topAlbumTitleByArtistKey[key]?.let { "Top album: $it" } ?: ""
                    val candidate = FavoriteEntityElo(
                        entityKey = key,
                        entityType = FavoriteEntityType.ARTIST.dbValue,
                        displayName = agg.displayName,
                        subtitle = topAlbumSubtitle,
                        artworkUrl = dynamicArt,
                        inPlaylist = false,
                        playlistPosition = null,
                        representativeTrackId = null,
                        representativeTrackUri = null,
                        representativeTrackTitle = null,
                        elo = seedElo,
                        ratingDeviation = FavoriteEntityElo.CANDIDATE_RATING_DEVIATION,
                        baseElo = seedElo,
                        matchCount = 0,
                        rankedSongCount = agg.tracks.size,
                        totalAlbumTracks = null,
                        avgSongElo = agg.metrics.avgSongElo,
                        updatedAt = nowMs,
                    )
                    candidatesAdded += 1
                    projectedArtistsByKey[key] = candidate
                    upsertsByKey[key] = candidate
                } else if (key !in artistHandledKeys) {
                    val nextArt = bestArtByArtistKey[key] ?: existing.artworkUrl
                    val nextSubtitle = topAlbumTitleByArtistKey[key]?.let { "Top album: $it" } ?: existing.subtitle
                    val changed = existing.rankedSongCount != agg.tracks.size ||
                        kotlin.math.abs(existing.avgSongElo - agg.metrics.avgSongElo) > 0.01 ||
                        existing.artworkUrl != nextArt ||
                        existing.subtitle != nextSubtitle
                    if (changed) {
                        val refreshed = existing.copy(
                            rankedSongCount = agg.tracks.size,
                            avgSongElo = agg.metrics.avgSongElo,
                            artworkUrl = nextArt,
                            subtitle = nextSubtitle,
                            updatedAt = nowMs,
                        )
                        projectedArtistsByKey[key] = refreshed
                        upsertsByKey[key] = refreshed
                    }
                }
            }
            }

            return FavoritePlaylistSyncPlan(
                toUpsert = upsertsByKey.values.toList(),
                keysToDelete = keysToDelete.toList(),
                addedToPlaylist = addedToPlaylist,
                removedFromPlaylist = removedFromPlaylist,
                positionsUpdated = positionsUpdated,
                candidatesAdded = candidatesAdded,
            )
        }
    }
}
