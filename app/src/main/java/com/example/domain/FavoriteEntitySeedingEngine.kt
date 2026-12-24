package com.example.domain

import com.example.data.api.NormalizedTrack
import com.example.data.api.RateLimitWaitListener
import com.example.data.api.SpotifyApiClient
import com.example.data.db.FavoriteEntityElo
import com.example.data.db.FavoriteEntityType
import com.example.data.db.RankerDao
import com.example.data.db.TrackEloEntity
import com.example.data.mock.OfflineMockDataProvider
import com.example.data.store.CachedPlaylistEntry
import com.example.data.store.FavoriteEntitiesConfig
import com.example.data.store.PlaylistCacheStore
import com.example.data.store.PlaylistSnapshotCache
import kotlin.math.ln
import kotlin.math.min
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
)

/**
 * Seeds Favorite Albums and Favorite Artists Elo databases without disturbing existing Song Elo.
 *
 * Key guarantees:
 * 1. Zero-wipe local metadata backfill: backfills `albumName`, `albumArtist`, and structured
 *    `artistNamesSerialized` onto existing `track_elo` rows from cached snapshots (0 Spotify API calls)
 *    without touching any song's Elo, RD, matchCount, or comparison history.
 * 2. In-playlist items (already in Favorite Albums / Favorite Artists) start anchored to their
 *    playlist order (`1800 -> 1550`), keep their pinned representative track forever, and are always
 *    retained even if the library has fewer than the threshold songs.
 * 3. Library candidates (albums with >= minSongsForAlbum, artists with >= minSongsForArtist counting
 *    all credited artists including features) are seeded from average song Elo + logarithmic song-count
 *    depth bonus, with elevated RD (220) so pairwise matches quickly calibrate them.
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
        val avgSongElo: Double,
    )

    private data class ArtistAggregate(
        val key: String,
        val displayName: String,
        val tracks: List<TrackEloEntity>,
        val avgSongElo: Double,
    )

    suspend fun seedFavoritesOnly(
        accessToken: String?,
        config: FavoriteEntitiesConfig,
        cacheModeEnabled: Boolean,
        mockDevModeEnabled: Boolean,
        freezeLocalDb: Boolean,
        wipeEntityLogs: Boolean = false,
        onProgress: suspend (String) -> Unit = {},
    ): FavoriteSeedSummary {
        if (freezeLocalDb) {
            throw IllegalStateException(
                "Local Room DB is frozen in Settings. Unlock it to seed Favorite Albums & Artists.",
            )
        }

        val cleanConfig = config.sanitized()
        val existingTracks = rankerDao.getAllTracksOnce()
        if (existingTracks.isEmpty()) {
            throw IllegalStateException(
                "Seed your Song Elo database first before seeding Favorite Albums & Artists.",
            )
        }

        // Step 0: Zero-API local metadata backfill for existing tracks
        onProgress("Backfilling album & artist metadata locally…")
        val (tracksWithMetadata, backfilledCount) = backfillTrackMetadataLocally(
            existingTracks = existingTracks,
            mockDevModeEnabled = mockDevModeEnabled,
        )

        // Step 1: Fetch Favorite Albums & Favorite Artists playlists
        onProgress("Loading Favorite Albums playlist…")
        val favAlbumTracks = if (mockDevModeEnabled) {
            delay(50L)
            mockDataProvider.getFavoritePlaylistTracks(isAlbum = true)
        } else if (cleanConfig.favoriteAlbumsPlaylistId.isNotBlank()) {
            fetchPlaylistTracks(
                accessToken = accessToken,
                playlistId = cleanConfig.favoriteAlbumsPlaylistId,
                cacheModeEnabled = cacheModeEnabled,
                onProgress = { page, count -> onProgress("Favorite Albums · page $page ($count tracks)…") },
            )
        } else {
            emptyList()
        }

        onProgress("Loading Favorite Artists playlist…")
        val favArtistTracks = if (mockDevModeEnabled) {
            delay(50L)
            mockDataProvider.getFavoritePlaylistTracks(isAlbum = false)
        } else if (cleanConfig.favoriteArtistsPlaylistId.isNotBlank()) {
            fetchPlaylistTracks(
                accessToken = accessToken,
                playlistId = cleanConfig.favoriteArtistsPlaylistId,
                cacheModeEnabled = cacheModeEnabled,
                onProgress = { page, count -> onProgress("Favorite Artists · page $page ($count tracks)…") },
            )
        } else {
            emptyList()
        }

        // Step 2: Aggregate library songs into merged albums and all-credited artists
        onProgress("Aggregating albums & artists from ${tracksWithMetadata.size} ranked songs…")
        val now = System.currentTimeMillis()
        val (albumEntities, artistEntities) = computeSeededEntities(
            libraryTracks = tracksWithMetadata,
            favoriteAlbumPlaylistTracks = favAlbumTracks,
            favoriteArtistPlaylistTracks = favArtistTracks,
            config = cleanConfig,
            nowMs = now,
        )

        onProgress("Saving ${albumEntities.size} albums & ${artistEntities.size} artists…")
        rankerDao.replaceFavoriteEntities(
            entityType = FavoriteEntityType.ALBUM.dbValue,
            entities = albumEntities,
            wipeLogs = wipeEntityLogs,
        )
        rankerDao.replaceFavoriteEntities(
            entityType = FavoriteEntityType.ARTIST.dbValue,
            entities = artistEntities,
            wipeLogs = wipeEntityLogs,
        )

        return FavoriteSeedSummary(
            totalAlbums = albumEntities.size,
            albumsInPlaylist = albumEntities.count { it.inPlaylist },
            albumCandidates = albumEntities.count { !it.inPlaylist },
            totalArtists = artistEntities.size,
            artistsInPlaylist = artistEntities.count { it.inPlaylist },
            artistCandidates = artistEntities.count { !it.inPlaylist },
            tracksBackfilledCount = backfilledCount,
            songEloPreserved = true,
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

    private suspend fun backfillTrackMetadataLocally(
        existingTracks: List<TrackEloEntity>,
        mockDevModeEnabled: Boolean,
    ): Pair<List<TrackEloEntity>, Int> {
        val needsBackfill = existingTracks.any {
            it.albumName.isNullOrBlank() || it.artistNamesSerialized.isNullOrBlank()
        }
        if (!needsBackfill) return existingTracks to 0

        val lookupById = LinkedHashMap<String, NormalizedTrack>()
        if (mockDevModeEnabled) {
            mockDataProvider.getAllMockTracks().forEach { lookupById[it.id] = it }
        } else {
            snapshotCache.getAllCachedTracksById().forEach { (id, t) -> lookupById[id] = t }
            cacheStore.getAllCachedTracksById().forEach { (id, t) ->
                val prev = lookupById[id]
                if (prev == null || (prev.albumName.isBlank() && t.albumName.isNotBlank())) {
                    lookupById[id] = t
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
                resolvedSerialized != track.artistNamesSerialized

            if (changed) {
                rankerDao.updateTrackAlbumMetadata(
                    trackId = track.trackId,
                    albumName = resolvedAlbum,
                    albumArtist = resolvedAlbumArtist,
                    artistNamesSerialized = resolvedSerialized,
                )
                updatedCount += 1
                result.add(
                    track.copy(
                        albumName = resolvedAlbum,
                        albumArtist = resolvedAlbumArtist,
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
        if (!meta.snapshotId.isNullOrBlank()) {
            val snapHit = snapshotCache.getIfSnapshotMatches(playlistId, meta.snapshotId)
            if (snapHit != null) return snapHit.tracks
        }

        val fetched = apiClient.fetchAllPlaylistTracks(
            accessToken = token,
            playlistId = playlistId,
            onPageProgress = onProgress,
            onRateLimitWait = rateListener,
        )
        if (!meta.snapshotId.isNullOrBlank()) {
            snapshotCache.save(playlistId, meta.snapshotId, meta.name, fetched.tracks)
        }
        if (cacheModeEnabled) {
            cacheStore.put(
                CachedPlaylistEntry(
                    cacheKey = cacheKey,
                    playlistName = meta.name,
                    tracks = fetched.tracks,
                    pagesFetched = fetched.pagesFetched,
                    cachedAtMs = System.currentTimeMillis(),
                ),
            )
        }
        return fetched.tracks
    }

    companion object {
        const val PLAYLIST_TOP_ELO = 1800.0
        const val PLAYLIST_BOTTOM_ELO = 1550.0
        const val CANDIDATE_MIN_ELO = 1050.0
        const val CANDIDATE_MAX_ELO = 1760.0
        private const val ALBUM_DEPTH_K = 45.0
        private const val ARTIST_DEPTH_K = 40.0
        private const val MAX_DEPTH_BONUS = 140.0

        fun computePlaylistAnchorElo(position: Int, totalInPlaylist: Int): Double {
            if (totalInPlaylist <= 1) return PLAYLIST_TOP_ELO
            val clamped = position.coerceIn(0, totalInPlaylist - 1)
            val span = PLAYLIST_TOP_ELO - PLAYLIST_BOTTOM_ELO
            return PLAYLIST_TOP_ELO - (clamped.toDouble() / (totalInPlaylist - 1).toDouble()) * span
        }

        fun computeCandidateSeedElo(
            avgSongElo: Double,
            rankedSongCount: Int,
            threshold: Int,
            isAlbum: Boolean,
        ): Double {
            val extraSongs = (rankedSongCount - threshold).coerceAtLeast(0)
            val k = if (isAlbum) ALBUM_DEPTH_K else ARTIST_DEPTH_K
            val depthBonus = min(MAX_DEPTH_BONUS, k * ln(1.0 + extraSongs.toDouble()))
            return (avgSongElo + depthBonus).coerceIn(CANDIDATE_MIN_ELO, CANDIDATE_MAX_ELO)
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
        ): Pair<List<FavoriteEntityElo>, List<FavoriteEntityElo>> {
            val clean = config.sanitized()

            // 1. Aggregate Library Albums (edition-merged)
            val albumBuckets = LinkedHashMap<String, MutableList<TrackEloEntity>>()
            for (track in libraryTracks) {
                val key = FavoriteEntityNormalizer.canonicalAlbumKeyForTrack(track) ?: continue
                albumBuckets.getOrPut(key) { mutableListOf() }.add(track)
            }
            val albumAggByKey = albumBuckets.mapValues { (key, tracks) ->
                val sorted = tracks.sortedByDescending { it.elo }
                val cleanTitles = tracks.mapNotNull { it.albumName?.let(FavoriteEntityNormalizer::stripEditionSuffixes) }
                    .filter { it.isNotBlank() }
                val displayTitle = cleanTitles.minByOrNull { it.length }
                    ?: sorted.first().albumName?.trim().orEmpty()
                val albumArtist = FavoriteEntityNormalizer.resolveAlbumArtist(sorted.first())
                val art = sorted.firstNotNullOfOrNull { it.albumArtUrl?.takeIf { u -> u.isNotBlank() } }
                val avg = tracks.map { it.elo }.average()
                AlbumAggregate(
                    key = key,
                    displayTitle = displayTitle,
                    albumArtist = albumArtist,
                    tracks = sorted,
                    artworkUrl = art,
                    avgSongElo = avg,
                )
            }

            // 2. Aggregate Library Artists (ALL credited artists including features)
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
                ArtistAggregate(
                    key = key,
                    displayName = displayName,
                    tracks = sortedTracks,
                    avgSongElo = sortedTracks.map { it.elo }.average(),
                )
            }

            // 3. Build Album Entities (in-playlist first, preserving playlist order & pinned representative tracks)
            val seededAlbums = LinkedHashMap<String, FavoriteEntityElo>()
            val uniqueFavAlbumEntries = mutableListOf<Pair<String, NormalizedTrack>>()
            val seenFavAlbumKeys = HashSet<String>()
            for (track in favoriteAlbumPlaylistTracks) {
                val key = FavoriteEntityNormalizer.canonicalAlbumKeyForTrack(track) ?: continue
                if (seenFavAlbumKeys.add(key)) {
                    uniqueFavAlbumEntries.add(key to track)
                }
            }

            val totalFavAlbums = uniqueFavAlbumEntries.size
            uniqueFavAlbumEntries.forEachIndexed { pos, (key, repTrack) ->
                val agg = albumAggByKey[key]
                val anchorElo = computePlaylistAnchorElo(pos, totalFavAlbums)
                val cleanTitle = agg?.displayTitle
                    ?: FavoriteEntityNormalizer.stripEditionSuffixes(repTrack.albumName).ifBlank { repTrack.albumName }
                val artistLabel = agg?.albumArtist
                    ?: FavoriteEntityNormalizer.resolveAlbumArtist(repTrack)
                val art = agg?.artworkUrl ?: repTrack.albumImageUrl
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
                    elo = anchorElo,
                    ratingDeviation = FavoriteEntityElo.DEFAULT_RATING_DEVIATION,
                    baseElo = anchorElo,
                    matchCount = 0,
                    rankedSongCount = agg?.tracks?.size ?: 0,
                    avgSongElo = agg?.avgSongElo ?: anchorElo,
                    updatedAt = nowMs,
                )
            }

            for ((key, agg) in albumAggByKey) {
                if (key in seededAlbums) continue
                if (agg.tracks.size < clean.minSongsForAlbum) continue
                val seedElo = computeCandidateSeedElo(
                    avgSongElo = agg.avgSongElo,
                    rankedSongCount = agg.tracks.size,
                    threshold = clean.minSongsForAlbum,
                    isAlbum = true,
                )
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
                    avgSongElo = agg.avgSongElo,
                    updatedAt = nowMs,
                )
            }

            val finalAlbums = seededAlbums.values.sortedByDescending { it.elo }

            // 4. Compute dynamic highest-ranked album art for every artist
            val bestArtByArtistKey = computeBestArtistArtworkMap(finalAlbums, libraryTracks)
            val topAlbumTitleByArtistKey = computeTopAlbumTitleByArtist(finalAlbums)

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

            val totalFavArtists = uniqueFavArtistEntries.size
            uniqueFavArtistEntries.forEachIndexed { pos, (key, rawName, repTrack) ->
                val agg = artistAggByKey[key]
                val anchorElo = computePlaylistAnchorElo(pos, totalFavArtists)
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
                    elo = anchorElo,
                    ratingDeviation = FavoriteEntityElo.DEFAULT_RATING_DEVIATION,
                    baseElo = anchorElo,
                    matchCount = 0,
                    rankedSongCount = agg?.tracks?.size ?: 0,
                    avgSongElo = agg?.avgSongElo ?: anchorElo,
                    updatedAt = nowMs,
                )
            }

            for ((key, agg) in artistAggByKey) {
                if (key in seededArtists) continue
                if (agg.tracks.size < clean.minSongsForArtist) continue
                val seedElo = computeCandidateSeedElo(
                    avgSongElo = agg.avgSongElo,
                    rankedSongCount = agg.tracks.size,
                    threshold = clean.minSongsForArtist,
                    isAlbum = false,
                )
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
                    avgSongElo = agg.avgSongElo,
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
    }
}
