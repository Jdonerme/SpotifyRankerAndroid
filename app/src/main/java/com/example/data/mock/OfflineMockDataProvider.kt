package com.example.data.mock

import com.example.data.api.NormalizedTrack
import com.example.data.api.RecentlyPlayedItem
import com.example.data.store.ModifierPlaylistConfig
import com.example.data.store.PlaylistConfig
import com.example.domain.PlaylistRole
import java.util.Locale
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

data class MockPlaylistData(
    val displayName: String,
    val tracks: List<NormalizedTrack>,
)

/**
 * Deterministic Offline / Mock Dev Mode dataset (scaled to 1,000 unique seeded tracks) so all
 * Phase 0 Auditor flows, one-click fixes, Same-Recording Version Duplicates, Phase 1 Elo Seeding
 * + Rankings, and Phase 2 Listening Sessions + Quick Compare can be exercised at realistic scale
 * with ZERO Spotify API calls.
 */
class OfflineMockDataProvider {
    private val mutex = Mutex()

    private var tier1: MutableList<NormalizedTrack> = mutableListOf()
    private var tier2: MutableList<NormalizedTrack> = mutableListOf()
    private var tier3: MutableList<NormalizedTrack> = mutableListOf()
    private var tier4: MutableList<NormalizedTrack> = mutableListOf()
    private var cumulative12: MutableList<NormalizedTrack> = mutableListOf()
    private var cumulative13: MutableList<NormalizedTrack> = mutableListOf()
    private var likedSongs: MutableList<NormalizedTrack> = mutableListOf()

    private var modPromote: List<NormalizedTrack> = emptyList()
    private var modRankTodo: List<NormalizedTrack> = emptyList()
    private var modHistoric: List<NormalizedTrack> = emptyList()
    private var modListenMore: MutableList<NormalizedTrack> = mutableListOf()
    private var modDemote: List<NormalizedTrack> = emptyList()
    private var effectiveRotation: MutableList<NormalizedTrack> = mutableListOf()
    private var favoriteAlbums: MutableList<NormalizedTrack> = mutableListOf()
    private var favoriteArtists: MutableList<NormalizedTrack> = mutableListOf()
    private var mockFavAlbumsSnapSeq: Int = 1
    private var mockFavArtistsSnapSeq: Int = 1
    private var mockCum12DisplayName: String = "Top Mix 1-2"
    private var mockCum13DisplayName: String = "Master Mix 1-3"
    private var createdCum12Ids: MutableSet<String> = mutableSetOf()
    private var createdCum13Ids: MutableSet<String> = mutableSetOf()
    private var mockCreatedSeq: Int = 0

    init {
        resetSync()
    }

    suspend fun reset() = mutex.withLock {
        resetSync()
    }

    suspend fun getAuditPlaylist(role: PlaylistRole): MockPlaylistData = mutex.withLock {
        when (role) {
            PlaylistRole.TIER_1 -> MockPlaylistData("All-Time Favorites", tier1.toList())
            PlaylistRole.TIER_2 -> MockPlaylistData("Heavy Rotation", tier2.toList())
            PlaylistRole.TIER_3 -> MockPlaylistData("Solid Cuts", tier3.toList())
            PlaylistRole.TIER_4 -> MockPlaylistData("Deep Bench", tier4.toList())
            PlaylistRole.CUMULATIVE_12 -> MockPlaylistData(mockCum12DisplayName, cumulative12.toList())
            PlaylistRole.CUMULATIVE_13 -> MockPlaylistData(mockCum13DisplayName, cumulative13.toList())
            PlaylistRole.LIKED_SONGS -> MockPlaylistData("Liked Songs", likedSongs.toList())
        }
    }

    suspend fun getPlaylistByConfiguredId(
        playlistId: String,
        playlistConfig: PlaylistConfig,
        modifierConfig: ModifierPlaylistConfig = ModifierPlaylistConfig(),
    ): MockPlaylistData? = mutex.withLock {
        if (playlistId.isBlank()) return@withLock null
        val cleanP = playlistConfig.sanitized()
        val cleanM = modifierConfig.sanitized()
        when {
            playlistId == MOCK_TIER_1_ID || (cleanP.tier1Id.isNotBlank() && playlistId == cleanP.tier1Id) ->
                MockPlaylistData("All-Time Favorites", tier1.toList())
            playlistId == MOCK_TIER_2_ID || (cleanP.tier2Id.isNotBlank() && playlistId == cleanP.tier2Id) ->
                MockPlaylistData("Heavy Rotation", tier2.toList())
            playlistId == MOCK_TIER_3_ID || (cleanP.tier3Id.isNotBlank() && playlistId == cleanP.tier3Id) ->
                MockPlaylistData("Solid Cuts", tier3.toList())
            playlistId == MOCK_TIER_4_ID || (cleanP.tier4Id.isNotBlank() && playlistId == cleanP.tier4Id) ->
                MockPlaylistData("Deep Bench", tier4.toList())
            playlistId == MOCK_CUM_12_ID || playlistId in createdCum12Ids ||
                (cleanP.cumulative12Id.isNotBlank() && playlistId == cleanP.cumulative12Id) ->
                MockPlaylistData(mockCum12DisplayName, cumulative12.toList())
            playlistId == MOCK_CUM_13_ID || playlistId in createdCum13Ids ||
                (cleanP.cumulative13Id.isNotBlank() && playlistId == cleanP.cumulative13Id) ->
                MockPlaylistData(mockCum13DisplayName, cumulative13.toList())
            playlistId == MOCK_MOD_PROMOTE_ID || (cleanM.promoteId.isNotBlank() && playlistId == cleanM.promoteId) ->
                MockPlaylistData("Promote?", modPromote)
            playlistId == MOCK_MOD_RANK_TODO_ID || (cleanM.rankTodoId.isNotBlank() && playlistId == cleanM.rankTodoId) ->
                MockPlaylistData("rank todo", modRankTodo)
            playlistId == MOCK_MOD_HISTORIC_ID || (cleanM.historicFavoritesId.isNotBlank() && playlistId == cleanM.historicFavoritesId) ->
                MockPlaylistData("Historic Favorites", modHistoric)
            playlistId == MOCK_MOD_LISTEN_MORE_ID || (cleanM.listenMoreId.isNotBlank() && playlistId == cleanM.listenMoreId) ->
                MockPlaylistData("Songs to Listen to More", modListenMore.toList())
            playlistId == MOCK_MOD_DEMOTE_ID || (cleanM.demoteId.isNotBlank() && playlistId == cleanM.demoteId) ->
                MockPlaylistData("Demote?", modDemote)
            else -> null
        }
    }

    suspend fun createMockCumulativePlaylist(role: PlaylistRole, name: String): String = mutex.withLock {
        mockCreatedSeq += 1
        when (role) {
            PlaylistRole.CUMULATIVE_12 -> {
                val id = "mock_cum12_created_$mockCreatedSeq"
                createdCum12Ids.add(id)
                mockCum12DisplayName = name
                cumulative12.clear()
                id
            }
            PlaylistRole.CUMULATIVE_13 -> {
                val id = "mock_cum13_created_$mockCreatedSeq"
                createdCum13Ids.add(id)
                mockCum13DisplayName = name
                cumulative13.clear()
                id
            }
            else -> throw IllegalArgumentException("Expected cumulative playlist role, got $role")
        }
    }

    suspend fun addTracksToCumulativeMock(role: PlaylistRole, tracks: List<NormalizedTrack>) = mutex.withLock {
        val target = when (role) {
            PlaylistRole.CUMULATIVE_12 -> cumulative12
            PlaylistRole.CUMULATIVE_13 -> cumulative13
            else -> return@withLock
        }
        for (track in tracks) {
            if (target.none { it.id == track.id || it.uri == track.uri }) {
                target.add(track)
            }
        }
    }

    suspend fun removeTracksFromCumulativeMock(role: PlaylistRole, uris: Set<String>) = mutex.withLock {
        val target = when (role) {
            PlaylistRole.CUMULATIVE_12 -> cumulative12
            PlaylistRole.CUMULATIVE_13 -> cumulative13
            else -> return@withLock
        }
        target.removeAll { it.uri in uris }
    }

    suspend fun getMockSinglePlaylist(): MockPlaylistData = mutex.withLock {
        MockPlaylistData("All-Time Favorites (Mock Single Playlist)", tier1.toList())
    }

    suspend fun getListenMoreTracks(): List<NormalizedTrack> = mutex.withLock {
        modListenMore.toList()
    }

    suspend fun addTrackToListenMore(track: NormalizedTrack) = mutex.withLock {
        if (modListenMore.none { it.id == track.id || it.uri == track.uri }) {
            modListenMore.add(track)
        }
    }

    suspend fun removeTrackFromListenMore(track: NormalizedTrack) = mutex.withLock {
        modListenMore.removeAll { it.id == track.id || it.uri == track.uri }
    }

    suspend fun addTrackToPlaylist(
        playlistId: String,
        track: NormalizedTrack,
        config: PlaylistConfig,
    ) = mutex.withLock {
        if (playlistId.isBlank()) return@withLock
        val clean = config.sanitized()
        val target = when {
            playlistId == MOCK_TIER_1_ID || (clean.tier1Id.isNotBlank() && playlistId == clean.tier1Id) -> tier1
            playlistId == MOCK_TIER_2_ID || (clean.tier2Id.isNotBlank() && playlistId == clean.tier2Id) -> tier2
            playlistId == MOCK_TIER_3_ID || (clean.tier3Id.isNotBlank() && playlistId == clean.tier3Id) -> tier3
            playlistId == MOCK_TIER_4_ID || (clean.tier4Id.isNotBlank() && playlistId == clean.tier4Id) -> tier4
            playlistId == MOCK_CUM_12_ID || playlistId in createdCum12Ids ||
                (clean.cumulative12Id.isNotBlank() && playlistId == clean.cumulative12Id) -> cumulative12
            playlistId == MOCK_CUM_13_ID || playlistId in createdCum13Ids ||
                (clean.cumulative13Id.isNotBlank() && playlistId == clean.cumulative13Id) -> cumulative13
            else -> null
        } ?: return@withLock
        if (target.none { it.id == track.id }) {
            target.add(track)
        }
    }

    suspend fun addTrackToLikedSongs(track: NormalizedTrack) = mutex.withLock {
        if (likedSongs.none { it.id == track.id }) {
            likedSongs.add(track)
        }
    }

    suspend fun removeTrackFromLikedSongs(track: NormalizedTrack) = mutex.withLock {
        likedSongs.removeAll { it.id == track.id || it.uri == track.uri }
    }

    suspend fun isTrackInLikedSongs(trackId: String): Boolean = mutex.withLock {
        likedSongs.any { it.id == trackId }
    }

    suspend fun removeTrackFromPlaylist(
        playlistId: String,
        track: NormalizedTrack,
        config: PlaylistConfig,
    ) = mutex.withLock {
        if (playlistId.isBlank()) return@withLock
        val clean = config.sanitized()
        val target = when {
            playlistId == MOCK_TIER_1_ID || (clean.tier1Id.isNotBlank() && playlistId == clean.tier1Id) -> tier1
            playlistId == MOCK_TIER_2_ID || (clean.tier2Id.isNotBlank() && playlistId == clean.tier2Id) -> tier2
            playlistId == MOCK_TIER_3_ID || (clean.tier3Id.isNotBlank() && playlistId == clean.tier3Id) -> tier3
            playlistId == MOCK_TIER_4_ID || (clean.tier4Id.isNotBlank() && playlistId == clean.tier4Id) -> tier4
            playlistId == MOCK_CUM_12_ID || playlistId in createdCum12Ids ||
                (clean.cumulative12Id.isNotBlank() && playlistId == clean.cumulative12Id) -> cumulative12
            playlistId == MOCK_CUM_13_ID || playlistId in createdCum13Ids ||
                (clean.cumulative13Id.isNotBlank() && playlistId == clean.cumulative13Id) -> cumulative13
            else -> null
        } ?: return@withLock
        target.removeAll { it.id == track.id || it.uri == track.uri }
    }

    private var mockTier1SnapshotSeq: Int = 1

    suspend fun getMockTier1SnapshotId(): String = mutex.withLock {
        "mock_t1_snap_$mockTier1SnapshotSeq"
    }

    /**
     * Phase 3 Offline Mock Dev Mode: Applies an exact Spotify-semantics in-place reorder
     * (`range_start`, `range_length`, `insert_before`) to Tier 1 and returns the chained snapshot_id.
     */
    suspend fun reorderTier1Item(
        rangeStart: Int,
        insertBefore: Int,
        rangeLength: Int = 1,
    ): String = mutex.withLock {
        if (rangeStart in tier1.indices && rangeLength > 0 && rangeStart + rangeLength <= tier1.size) {
            val slice = tier1.subList(rangeStart, rangeStart + rangeLength).toList()
            val adjustedInsert = if (insertBefore > rangeStart) {
                (insertBefore - rangeLength).coerceIn(0, tier1.size - rangeLength)
            } else {
                insertBefore.coerceIn(0, tier1.size - rangeLength)
            }
            repeat(rangeLength) { tier1.removeAt(rangeStart) }
            tier1.addAll(adjustedInsert, slice)
        }
        mockTier1SnapshotSeq += 1
        "mock_t1_snap_$mockTier1SnapshotSeq"
    }

    private var mockEffectiveRotationSnapshotSeq: Int = 1

    suspend fun getEffectiveRotationTracks(): List<NormalizedTrack> = mutex.withLock {
        effectiveRotation.toList()
    }

    suspend fun getMockEffectiveRotationSnapshotId(): String = mutex.withLock {
        "mock_eff_rot_snap_$mockEffectiveRotationSnapshotSeq"
    }

    suspend fun addTracksToEffectiveRotation(tracks: List<NormalizedTrack>): String = mutex.withLock {
        for (track in tracks) {
            if (effectiveRotation.none { it.id == track.id || it.uri == track.uri }) {
                effectiveRotation.add(track)
            }
        }
        mockEffectiveRotationSnapshotSeq += 1
        "mock_eff_rot_snap_$mockEffectiveRotationSnapshotSeq"
    }

    suspend fun removeTracksFromEffectiveRotation(uris: Set<String>): String = mutex.withLock {
        effectiveRotation.removeAll { it.uri in uris }
        mockEffectiveRotationSnapshotSeq += 1
        "mock_eff_rot_snap_$mockEffectiveRotationSnapshotSeq"
    }

    suspend fun reorderEffectiveRotationItem(
        rangeStart: Int,
        insertBefore: Int,
        rangeLength: Int = 1,
    ): String = mutex.withLock {
        if (rangeStart in effectiveRotation.indices && rangeLength > 0 && rangeStart + rangeLength <= effectiveRotation.size) {
            val slice = effectiveRotation.subList(rangeStart, rangeStart + rangeLength).toList()
            val adjustedInsert = if (insertBefore > rangeStart) {
                (insertBefore - rangeLength).coerceIn(0, effectiveRotation.size - rangeLength)
            } else {
                insertBefore.coerceIn(0, effectiveRotation.size - rangeLength)
            }
            repeat(rangeLength) { effectiveRotation.removeAt(rangeStart) }
            effectiveRotation.addAll(adjustedInsert, slice)
        }
        mockEffectiveRotationSnapshotSeq += 1
        "mock_eff_rot_snap_$mockEffectiveRotationSnapshotSeq"
    }

    suspend fun getAllMockTracks(): List<NormalizedTrack> = mutex.withLock {
        (tier1 + tier2 + tier3 + tier4 + favoriteAlbums + favoriteArtists).distinctBy { it.id }
    }

    suspend fun getFavoritePlaylistTracks(isAlbum: Boolean): List<NormalizedTrack> = mutex.withLock {
        if (isAlbum) favoriteAlbums.toList() else favoriteArtists.toList()
    }

    suspend fun getMockFavoriteSnapshotId(isAlbum: Boolean): String = mutex.withLock {
        if (isAlbum) "mock_fav_albums_snap_$mockFavAlbumsSnapSeq" else "mock_fav_artists_snap_$mockFavArtistsSnapSeq"
    }

    suspend fun addTrackToFavoritePlaylist(isAlbum: Boolean, track: NormalizedTrack): String = mutex.withLock {
        val list = if (isAlbum) favoriteAlbums else favoriteArtists
        if (list.none { it.id == track.id || it.uri == track.uri }) {
            list.add(track)
        }
        if (isAlbum) {
            mockFavAlbumsSnapSeq += 1
            "mock_fav_albums_snap_$mockFavAlbumsSnapSeq"
        } else {
            mockFavArtistsSnapSeq += 1
            "mock_fav_artists_snap_$mockFavArtistsSnapSeq"
        }
    }

    suspend fun removeTrackFromFavoritePlaylist(isAlbum: Boolean, trackUri: String): String = mutex.withLock {
        val list = if (isAlbum) favoriteAlbums else favoriteArtists
        list.removeAll { it.uri == trackUri || it.id == trackUri }
        if (isAlbum) {
            mockFavAlbumsSnapSeq += 1
            "mock_fav_albums_snap_$mockFavAlbumsSnapSeq"
        } else {
            mockFavArtistsSnapSeq += 1
            "mock_fav_artists_snap_$mockFavArtistsSnapSeq"
        }
    }

    suspend fun reorderFavoritePlaylistItem(
        isAlbum: Boolean,
        rangeStart: Int,
        insertBefore: Int,
        rangeLength: Int = 1,
    ): String = mutex.withLock {
        val list = if (isAlbum) favoriteAlbums else favoriteArtists
        if (rangeStart in list.indices && rangeLength > 0 && rangeStart + rangeLength <= list.size) {
            val slice = list.subList(rangeStart, rangeStart + rangeLength).toList()
            val adjustedInsert = if (insertBefore > rangeStart) {
                (insertBefore - rangeLength).coerceIn(0, list.size - rangeLength)
            } else {
                insertBefore.coerceIn(0, list.size - rangeLength)
            }
            repeat(rangeLength) { list.removeAt(rangeStart) }
            list.addAll(adjustedInsert, slice)
        }
        if (isAlbum) {
            mockFavAlbumsSnapSeq += 1
            "mock_fav_albums_snap_$mockFavAlbumsSnapSeq"
        } else {
            mockFavArtistsSnapSeq += 1
            "mock_fav_artists_snap_$mockFavArtistsSnapSeq"
        }
    }

    /**
     * Phase 2 Offline Mock Dev Mode: Generates two realistic listening sessions separated by
     * > 45 minutes (a 5-track recent mix + a 4-track earlier focus set) using seeded mock tracks
     * so Session grouping, Pairwise burst ranking, and Drag-and-Drop ranking work with 0 API calls.
     */
    suspend fun generateMockRecentlyPlayed(nowMs: Long = System.currentTimeMillis()): List<RecentlyPlayedItem> =
        mutex.withLock {
            val minute = 60_000L
            val session1Tracks = listOfNotNull(
                tier1.getOrNull(0), // Midnight Skyline (T1)
                tier1.getOrNull(3), // Paper Satellites (T1)
                tier2.getOrNull(0), // Neon Shoreline (T2 +115 boost!)
                tier2.getOrNull(2), // Glass Elevator (T2)
                tier3.getOrNull(3), // Fading Polaroid (T3)
            )
            val session2Tracks = listOfNotNull(
                tier1.getOrNull(4), // Emerald Pulse (T1)
                tier2.getOrNull(4), // Amber Streetlights (T2)
                tier2.getOrNull(6), // Saltwater Breeze (T2)
                tier3.getOrNull(5), // Copper Wires (T3)
            )

            val recentStart = nowMs - 24 * minute
            val earlierStart = nowMs - 140 * minute
            val repeatedTrack = tier1.getOrNull(0) // Midnight Skyline: 6 recent plays -> triggers Overplay Loss Shield in Mock Mode
            val listenMoreGradTrack = tier1.getOrNull(6) // Driftwood Radio (in Songs to Listen to More): 2 recent plays -> triggers graduation!

            buildList {
                session1Tracks.forEachIndexed { idx, track ->
                    add(RecentlyPlayedItem(track = track, playedAtMs = recentStart + idx * 4 * minute))
                }
                if (repeatedTrack != null) {
                    add(RecentlyPlayedItem(track = repeatedTrack, playedAtMs = recentStart + 18 * minute))
                    add(RecentlyPlayedItem(track = repeatedTrack, playedAtMs = recentStart + 21 * minute))
                }
                if (listenMoreGradTrack != null) {
                    add(RecentlyPlayedItem(track = listenMoreGradTrack, playedAtMs = recentStart + 14 * minute))
                }
                session2Tracks.forEachIndexed { idx, track ->
                    add(RecentlyPlayedItem(track = track, playedAtMs = earlierStart + idx * 5 * minute))
                }
                if (repeatedTrack != null) {
                    add(RecentlyPlayedItem(track = repeatedTrack, playedAtMs = earlierStart + 22 * minute))
                    add(RecentlyPlayedItem(track = repeatedTrack, playedAtMs = earlierStart + 26 * minute))
                    add(RecentlyPlayedItem(track = repeatedTrack, playedAtMs = earlierStart + 30 * minute))
                }
                if (listenMoreGradTrack != null) {
                    add(RecentlyPlayedItem(track = listenMoreGradTrack, playedAtMs = earlierStart + 34 * minute))
                }
            }.sortedByDescending { it.playedAtMs }
        }

    private fun resetSync() {
        mockCum12DisplayName = "Top Mix 1-2"
        mockCum13DisplayName = "Master Mix 1-3"
        createdCum12Ids.clear()
        createdCum13Ids.clear()
        mockCreatedSeq = 0
        // Flagship Tier 1 (10 handcrafted + 90 generated = 100 tracks -> linear 1800 down to 1600)
        val t1Midnight = mockTrack("m_t1_01", "Midnight Skyline", "Solaris Drive", "Nocturne", 224_000, "USMOCK000001")
        val t1Velvet = mockTrack("m_t1_02", "Velvet Static", "Glass Harbor", "Afterglow", 205_000, "USMOCK000002")
        val t1Obsidian = mockTrack("m_t1_03", "Obsidian Echo", "Kestrel & Co.", "Mono Bloom", 248_000, "USMOCK000003")
        val t1PaperPlanes = mockTrack("m_t1_04", "Paper Satellites", "Maren Vale", "Low Orbit", 198_000, "USMOCK000004")
        val t1Emerald = mockTrack("m_t1_05", "Emerald Pulse", "Tidal Circuit", "Subterranean", 231_000, "USMOCK000005")
        val t1Golden = mockTrack("m_t1_06", "Golden Hour Transit", "The Harborlines", "Commuter Tape", 214_000, "USMOCK000006")
        val t1Drift = mockTrack("m_t1_07", "Driftwood Radio", "Sable & Pine", "Coastal FM", 262_000, "USMOCK000007")
        val t1Cobalt = mockTrack("m_t1_08", "Cobalt Rain", "Nora Solis", "Blue Hour", 191_000, "USMOCK000008")
        val t1Starlight = mockTrack("m_t1_09", "Starlight Overpass", "Vespera", "Highway 9", 239_000, "USMOCK000009")
        val t1Cinder = mockTrack("m_t1_10", "Cinder & Chrome", "Parallel Youth", "Night Shift", 217_000, "USMOCK000010")

        val generatedTier1 = generateSyntheticTracks(tierNumber = 1, startSeq = 11, count = 90)
        tier1 = mutableListOf(
            t1Midnight, t1Velvet, t1Obsidian, t1PaperPlanes, t1Emerald,
            t1Golden, t1Drift, t1Cobalt, t1Starlight, t1Cinder,
        ).apply { addAll(generatedTier1) }

        // Flagship Tier 2 (9 handcrafted + 241 generated = 250 unique Tier 2 + 1 intentional cross-tier dup t1Cinder)
        val t2Neon = mockTrack("m_t2_01", "Neon Shoreline", "Tidal Circuit", "Waveforms", 208_000, "USMOCK000021")
        val t2Sunburst = mockTrack("m_t2_02", "Sunburst (2021 Remaster)", "The Echoes", "Sunburst Deluxe", 201_500, "USMOCK000022")
        val t2Glass = mockTrack("m_t2_03", "Glass Elevator", "Maren Vale", "Atrium", 195_000, "USMOCK000023")
        val t2Signal = mockTrack("m_t2_04", "Signal Tower", "Kestrel & Co.", "Relay", 244_000, "USMOCK000024")
        val t2Amber = mockTrack("m_t2_05", "Amber Streetlights", "Vespera", "Late Return", 229_000, "USMOCK000025")
        val t2Monochrome = mockTrack("m_t2_06", "Monochrome Drift", "Nora Solis", "Still Frames", 188_000, "USMOCK000026")
        val t2Breeze = mockTrack("m_t2_07", "Saltwater Breeze", "Sable & Pine", "Low Tide", 216_000, "USMOCK000027")
        val t2Subway = mockTrack("m_t2_08", "Subway Sonata", "The Harborlines", "Line 4", 233_000, "USMOCK000028")
        val t2Quartz = mockTrack("m_t2_09", "Quartz Horizon", "Solaris Drive", "Refraction", 209_000, "USMOCK000029")

        val generatedTier2 = generateSyntheticTracks(tierNumber = 2, startSeq = 10, count = 241)
        tier2 = mutableListOf(
            t2Neon, t2Sunburst, t2Glass, t2Signal, t2Amber,
            t2Monochrome, t2Breeze, t2Subway, t2Quartz,
            t1Cinder, // Intentional exact cross-tier duplicate (in Tier 1 & Tier 2)
        ).apply { addAll(generatedTier2) }

        // Flagship Tier 3 (9 handcrafted + 341 generated = 350 tracks -> base 1200)
        val t3MidnightSingle = mockTrack(
            id = "m_t3_isrc_dup",
            name = "Midnight Skyline - Single Version",
            artists = "Solaris Drive",
            albumName = "Midnight Skyline (Single)",
            durationMs = 224_400,
            isrc = "USMOCK000001", // Pass 1 ISRC match with t1Midnight!
        )
        val t3SunburstLocal = NormalizedTrack(
            id = "spotify:local:Echoes::Sunburst:200",
            isLocal = true,
            isrc = null,
            durationMs = 200_000, // Within 4s of t2Sunburst -> Pass 2 Local Match!
            name = "Sunburst",
            artists = "Echoes",
            albumName = "",
            uri = "spotify:local:Echoes::Sunburst:200",
        )
        val t3VelvetLive = mockTrack(
            id = "m_t3_live_ok",
            name = "Velvet Static - Live",
            artists = "Glass Harbor",
            albumName = "Live at Red Rocks",
            durationMs = 206_000,
            isrc = null, // Distinct live recording -> must NOT be flagged as duplicate of t1Velvet!
        )
        val t3Fading = mockTrack("m_t3_04", "Fading Polaroid", "Parallel Youth", "B-Sides", 197_000, "USMOCK000034")
        val t3Lantern = mockTrack("m_t3_05", "Lantern Glow", "Sable & Pine", "Autumn Set", 221_000, "USMOCK000035")
        val t3Copper = mockTrack("m_t3_06", "Copper Wires", "Kestrel & Co.", "Workshop", 212_000, "USMOCK000036")
        val t3Cloud = mockTrack("m_t3_07", "Cloudburst", "Nora Solis", "Monsoon", 184_000, "USMOCK000037")
        val t3Harbor = mockTrack("m_t3_08", "Harbor Bells", "The Harborlines", "Dock 7", 253_000, "USMOCK000038")
        val t3Prism = mockTrack("m_t3_09", "Prism Alley", "Vespera", "Side Streets", 203_000, "USMOCK000039")

        val generatedTier3 = generateSyntheticTracks(tierNumber = 3, startSeq = 10, count = 341)
        tier3 = mutableListOf(
            t3MidnightSingle, t3SunburstLocal, t3VelvetLive,
            t3Fading, t3Lantern, t3Copper, t3Cloud, t3Harbor, t3Prism,
        ).apply { addAll(generatedTier3) }

        // Flagship Tier 4 (6 handcrafted + 294 generated = 300 tracks -> base 1000)
        // Total unique tiered tracks = 100 + 250 + 350 + 300 = 1,000 tracks!
        val generatedTier4 = generateSyntheticTracks(tierNumber = 4, startSeq = 7, count = 294)
        tier4 = mutableListOf(
            mockTrack("m_t4_01", "Distant Freight", "Parallel Youth", "Outtakes", 230_000, "USMOCK000041"),
            mockTrack("m_t4_02", "Rain on Vinyl", "Glass Harbor", "Lo-Fi Tapes", 178_000, "USMOCK000042"),
            mockTrack("m_t4_03", "Quiet Terminal", "Solaris Drive", "Layover", 242_000, "USMOCK000043"),
            mockTrack("m_t4_04", "Tarmac Mirage", "Tidal Circuit", "Desert Run", 211_000, "USMOCK000044"),
            mockTrack("m_t4_05", "Silver Compass", "Maren Vale", "Northbound", 199_000, "USMOCK000045"),
            mockTrack("m_t4_06", "Last Ferry Home", "The Harborlines", "Midnight Pier", 246_000, "USMOCK000046"),
        ).apply { addAll(generatedTier4) }

        // Extra orphan tracks sitting in Cumulative playlists (not in any source tier)
        val extraTrack1 = mockTrack("m_extra_01", "Ghost Frequency", "Static Loom", "Lost Tape", 215_000, "USMOCK000091")
        val extraTrack3 = mockTrack("m_extra_03", "Old Cassette", "Analog Drift", "1998", 227_000, "USMOCK000093")

        // Cumulative 1-2: missing t1Starlight & t2Quartz; has orphan extraTrack1 + misplaced Tier 3 track t3Lantern
        cumulative12 = (tier1 + tier2)
            .distinctBy { it.id }
            .filterNot { it.id == t1Starlight.id || it.id == t2Quartz.id }
            .toMutableList()
            .apply {
                add(extraTrack1)
                add(t3Lantern) // Misplaced: in Cumulative 1-2 while living in Tier 3 (tests Move to Tier 2 vs Remove)
            }

        // Cumulative 1-3: missing t2Quartz & t3Prism; has orphan extraTrack3 + misplaced Tier 4 track tier4[0]
        cumulative13 = (tier1 + tier2 + tier3)
            .distinctBy { it.id }
            .filterNot { it.id == t2Quartz.id || it.id == t3Prism.id }
            .toMutableList()
            .apply {
                add(extraTrack3)
                add(tier4.first()) // Misplaced: in Cumulative 1-3 while living in Tier 4 (tests Move to Tier 3 vs Remove)
            }

        // Liked Songs: missing t2Subway and t3SunburstLocal (tests disabled Add for local file!)
        likedSongs = (tier1 + tier2 + tier3 + tier4)
            .distinctBy { it.id }
            .filterNot { it.id == t2Subway.id || it.id == t3SunburstLocal.id }
            .toMutableList()

        // Un-tiered modifier track (tests skipped un-tiered counter in SeedSummary)
        val unTieredTrack1 = mockTrack("m_untiered_01", "Unreleased Sketch", "Mystery Artist", "Demos", 180_000, "USMOCK000098")
        val unTieredTrack2 = mockTrack("m_untiered_02", "Forgotten B-Side", "Mystery Artist", "Demos", 190_000, "USMOCK000099")

        // 5 Modifier Playlists testing additive stacking & NOT-in-Tier-1 guards (+ realistic sprinkle across 1,000 tracks)
        modPromote = listOf(t1Emerald, t2Neon, t2Amber, t3Fading, unTieredTrack1) +
            generatedTier2.take(15) + generatedTier3.take(10)
        modRankTodo = listOf(
            t1Velvet, // Ignored because it's in Tier 1!
            t2Glass, t2Signal, t3Copper, unTieredTrack2,
        ) + generatedTier2.drop(15).take(12) + generatedTier3.drop(10).take(12)
        modHistoric = listOf(
            t1Midnight, // Ignored because it's in Tier 1!
            t2Neon,     // Stacks additively with Promote? (+75 + +40 = +115!)
            t3Lantern,
        ) + generatedTier2.drop(27).take(10) + generatedTier3.drop(22).take(10)
        modListenMore = (
            listOf(t1Drift, t2Breeze, t3Cloud) +
                generatedTier1.take(4) + generatedTier3.drop(32).take(6)
            ).toMutableList()
        modDemote = listOf(t1Cinder, t2Monochrome, t3Harbor) +
            generatedTier1.drop(80).take(6) + generatedTier2.drop(200).take(10)

        // Effective Score Rotation mock playlist: starts partially populated & slightly out-of-order
        // plus 2 un-tiered extras so Mock Dev Mode exercises removals, batch additions, and LIS moves.
        effectiveRotation = mutableListOf(
            t1Obsidian,
            t1Midnight,
            unTieredTrack1,
            t1Emerald,
            t1Velvet,
            t2Neon,
            t1PaperPlanes,
            t1Golden,
            unTieredTrack2,
        ).apply {
            addAll(generatedTier1.take(20))
            addAll(generatedTier2.take(15))
        }

        // Mock Favorite Albums & Favorite Artists playlists (realistic subset with distinct rep tracks)
        favoriteAlbums = mutableListOf(
            t1Midnight,
            t1Velvet,
            t1Obsidian,
            t1PaperPlanes,
            t1Emerald,
            t1Golden,
        )
        favoriteArtists = mutableListOf(
            t2Quartz,   // Solaris Drive (different track from t1Midnight to exercise cross-playlist variety)
            t1Drift,    // Sable & Pine
            t2Glass,    // Maren Vale
            t2Neon,     // Tidal Circuit
            t1Cobalt,   // Nora Solis
            t1Starlight, // Vespera
        )
    }

    private fun generateSyntheticTracks(
        tierNumber: Int,
        startSeq: Int,
        count: Int,
    ): List<NormalizedTrack> = List(count) { offset ->
        val seq = startSeq + offset
        val globalSeed = tierNumber * 1000 + seq
        val adj = TITLE_ADJECTIVES[(globalSeed * 7 + offset) % TITLE_ADJECTIVES.size]
        val noun = TITLE_NOUNS[(globalSeed * 13 + offset * 3) % TITLE_NOUNS.size]
        val suffix = if (offset >= TITLE_ADJECTIVES.size) " Pt. ${(offset / TITLE_ADJECTIVES.size) + 1}" else ""
        val artist = SYNTHETIC_ARTISTS[(globalSeed * 5 + offset) % SYNTHETIC_ARTISTS.size]
        val album = ALBUM_NAMES[(globalSeed * 11 + offset) % ALBUM_NAMES.size]
        val durationMs = 155_000L + ((globalSeed * 1931L) % 145_000L)
        val id = String.format(Locale.US, "m_t%d_%04d", tierNumber, seq)
        val isrc = String.format(Locale.US, "USM%d%08d", tierNumber, seq)

        mockTrack(
            id = id,
            name = "$adj $noun$suffix",
            artists = artist,
            albumName = album,
            durationMs = durationMs,
            isrc = isrc,
        )
    }

    private fun mockTrack(
        id: String,
        name: String,
        artists: String,
        albumName: String,
        durationMs: Long,
        isrc: String?,
    ): NormalizedTrack {
        val albumHash = (albumName.lowercase(Locale.US).hashCode() and 0x7fffffff)
        val totalTracks = 8 + (albumHash % 7) // Realistic 8..14 track LPs
        return NormalizedTrack(
            id = id,
            isrc = isrc,
            durationMs = durationMs,
            isLocal = false,
            name = name,
            artists = artists,
            albumName = albumName,
            albumId = "mock_alb_${albumHash % 10000}",
            albumTotalTracks = totalTracks,
            albumImageUrl = null,
            spotifyUrl = "https://open.spotify.com/track/$id",
            uri = "spotify:track:$id",
        )
    }

    companion object {
        const val TARGET_UNIQUE_TIERED_TRACKS = 1000

        const val MOCK_TIER_1_ID = "mock_tier_1"
        const val MOCK_TIER_2_ID = "mock_tier_2"
        const val MOCK_TIER_3_ID = "mock_tier_3"
        const val MOCK_TIER_4_ID = "mock_tier_4"
        const val MOCK_CUM_12_ID = "mock_cum_12"
        const val MOCK_CUM_13_ID = "mock_cum_13"

        const val MOCK_MOD_PROMOTE_ID = "mock_mod_promote"
        const val MOCK_MOD_RANK_TODO_ID = "mock_mod_rank_todo"
        const val MOCK_MOD_HISTORIC_ID = "mock_mod_historic"
        const val MOCK_MOD_LISTEN_MORE_ID = "mock_mod_listen_more"
        const val MOCK_MOD_DEMOTE_ID = "mock_mod_demote"

        /**
         * Fills blank playlist IDs with stable internal mock IDs ONLY for Offline Mock Dev Mode
         * so fresh installs with empty user settings can immediately test mock audits and seeding.
         */
        fun resolveMockPlaylistConfig(config: PlaylistConfig): PlaylistConfig {
            val clean = config.sanitized()
            return clean.copy(
                tier1Id = clean.tier1Id.ifBlank { MOCK_TIER_1_ID },
                tier2Id = clean.tier2Id.ifBlank { MOCK_TIER_2_ID },
                tier3Id = clean.tier3Id.ifBlank { MOCK_TIER_3_ID },
                tier4Id = clean.tier4Id.ifBlank { MOCK_TIER_4_ID },
                cumulative12Id = clean.cumulative12Id.ifBlank { MOCK_CUM_12_ID },
                cumulative13Id = clean.cumulative13Id.ifBlank { MOCK_CUM_13_ID },
            )
        }

        fun resolveMockModifierPlaylistId(ruleId: String, configuredId: String): String {
            if (configuredId.isNotBlank()) return configuredId
            return when (ruleId.trim().lowercase(Locale.US)) {
                "promote" -> MOCK_MOD_PROMOTE_ID
                "rank_todo" -> MOCK_MOD_RANK_TODO_ID
                "historic_favorites" -> MOCK_MOD_HISTORIC_ID
                "listen_more" -> MOCK_MOD_LISTEN_MORE_ID
                "demote" -> MOCK_MOD_DEMOTE_ID
                else -> ""
            }
        }

        private val TITLE_ADJECTIVES = listOf(
            "Amber", "Arctic", "Astral", "Autumn", "Broken", "Cedar", "Cinder", "Cobalt",
            "Copper", "Crimson", "Crystal", "Distant", "Drifting", "Electric", "Emerald", "Fading",
            "Flicker", "Frozen", "Gilded", "Glass", "Golden", "Hollow", "Indigo", "Iron",
            "Ivory", "Kinetic", "Lantern", "Lunar", "Magnetic", "Midnight", "Misty", "Monochrome",
            "Neon", "Northern", "Obsidian", "Opal", "Pacific", "Pale", "Paper", "Parallel",
            "Phantom", "Polar", "Prism", "Quartz", "Quiet", "Radiant", "Rustic", "Saffron",
            "Saltwater", "Scarlet", "Shadow", "Silent", "Silver", "Solar", "Sonic", "Southern",
            "Starlit", "Static", "Subway", "Summer", "Velvet", "Verdant", "Violet", "Winter",
        )

        private val TITLE_NOUNS = listOf(
            "Alley", "Anthem", "Atrium", "Avenue", "Beacon", "Bells", "Boulevard", "Bridge",
            "Cadence", "Canyon", "Carousel", "Cascade", "Channel", "Chorus", "Circuit", "Coastline",
            "Compass", "Corridor", "Current", "Daybreak", "Drift", "Echo", "Elevator", "Ember",
            "Engine", "Ferry", "Frequency", "Garden", "Glow", "Harbor", "Highway", "Horizon",
            "Interlude", "Junction", "Labyrinth", "Lighthouse", "Line", "Meadow", "Mirage", "Motel",
            "Nocturne", "Orbit", "Overpass", "Passage", "Pier", "Polaroid", "Pulse", "Radio",
            "Rain", "Refraction", "Relay", "Reverie", "River", "Shoreline", "Signal", "Skyline",
            "Sonata", "Station", "Streetlight", "Sunset", "Terminal", "Tide", "Tower", "Transit",
            "Valley", "Vesper", "Voyage", "Waveform", "Window", "Wires",
        )

        private val SYNTHETIC_ARTISTS = listOf(
            "Solaris Drive", "Glass Harbor", "Kestrel & Co.", "Maren Vale", "Tidal Circuit",
            "The Harborlines", "Sable & Pine", "Nora Solis", "Vespera", "Parallel Youth",
            "Static Loom", "Analog Drift", "Cinder Club", "Northbound Tape", "Redwood Telemetry",
            "Opal Transit", "Monolith Choir", "Juniper Signal", "Halcyon Bay", "Lumen Atlas",
            "Velvet Telemetry", "Mariner Nine", "Cedar & Brass", "Nightshift Orchestra",
            "Echo Park Sound", "Boreal Arcade", "Silverline Express", "Cobalt Syndicate",
            "Kite & Compass", "Driftwood Ensemble", "Vespera Quartet", "Aurelia Pulse",
        )

        private val ALBUM_NAMES = listOf(
            "Nocturne Sessions", "Afterglow Vol. I", "Mono Bloom", "Low Orbit", "Subterranean",
            "Commuter Tape", "Coastal FM", "Blue Hour", "Highway 9", "Night Shift",
            "Waveforms", "Atrium Acoustics", "Relay Tower", "Late Return", "Still Frames",
            "Low Tide", "Line 4 Express", "Refraction Studies", "Autumn Set", "Workshop Tapes",
            "Monsoon Postcards", "Dock 7", "Side Streets", "Outtakes & Sketches", "Lo-Fi Archive",
            "Layover", "Desert Run", "Northbound", "Midnight Pier", "Glass Architecture",
        )
    }
}
