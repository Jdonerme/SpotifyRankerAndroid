package com.example

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.api.NormalizedTrack
import com.example.data.api.SpotifyApiClient
import com.example.data.db.SpotifyRankerDatabase
import com.example.data.db.TrackEloEntity
import com.example.data.mock.OfflineMockDataProvider
import com.example.data.store.EloModifierRule
import com.example.data.store.Phase3TuningConfig
import com.example.data.store.PlaylistCacheStore
import com.example.data.store.PlaylistConfig
import com.example.data.store.PlaylistSnapshotCache
import com.example.domain.EloSeedingEngine
import com.example.domain.IndexedPlaylistItem
import com.example.domain.LibrarySyncEngine
import com.example.domain.OfflinePlayMatcher
import com.example.domain.PlaybackMetadata
import com.example.domain.PlaylistAuditor
import com.example.domain.Tier1ReorderEngine
import com.example.domain.TierOption
import com.example.domain.VersionDuplicateDetector
import com.example.domain.VersionMatchReason
import com.squareup.moshi.Moshi
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class LocalDuplicateHandlingTest {

    private lateinit var tempDir: File
    private lateinit var db: SpotifyRankerDatabase
    private lateinit var moshi: Moshi
    private lateinit var cacheStore: PlaylistCacheStore
    private lateinit var snapshotCache: PlaylistSnapshotCache
    private val mockDataProvider = OfflineMockDataProvider()

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        tempDir = Files.createTempDirectory("local_dup_handling_test").toFile()
        moshi = Moshi.Builder().build()
        db = Room.inMemoryDatabaseBuilder(context, SpotifyRankerDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        cacheStore = PlaylistCacheStore(File(tempDir, "cache"), moshi)
        snapshotCache = PlaylistSnapshotCache(db.rankerDao(), File(tempDir, "snapshots"), moshi)
    }

    @After
    fun tearDown() {
        db.close()
        tempDir.deleteRecursively()
    }

    private fun spotifyTrack(
        id: String,
        name: String,
        artists: String,
        durationMs: Long = 200_000L,
        isrc: String? = null,
    ) = NormalizedTrack(
        id = id,
        isLocal = false,
        isrc = isrc,
        durationMs = durationMs,
        name = name,
        artists = artists,
        albumName = "Album $id",
        uri = "spotify:track:$id",
    )

    private fun localTrack(
        id: String,
        name: String,
        artists: String,
        durationMs: Long? = 235_000L, // Deliberately 35s longer than Spotify version!
    ) = NormalizedTrack(
        id = id,
        isLocal = true,
        isrc = null,
        durationMs = durationMs,
        name = name,
        artists = artists,
        albumName = "",
        uri = id,
    )

    private fun entity(
        id: String,
        title: String,
        artist: String,
        tier: Int = 1,
        elo: Double = 1750.0,
        isLocal: Boolean = false,
        matchCount: Int = 4,
    ) = TrackEloEntity(
        trackId = id,
        uri = if (isLocal) id else "spotify:track:$id",
        title = title,
        artist = artist,
        albumArtUrl = null,
        albumName = if (isLocal) null else "Album $id",
        albumArtist = artist.substringBefore(","),
        currentTier = tier,
        tier1Position = if (tier == 1) 0 else null,
        elo = elo,
        baseElo = elo,
        ratingDeviation = 120.0,
        matchCount = matchCount,
        playCount = 3,
        updatedAt = 1_700_000_000_000L,
    )

    @Test
    fun versionDuplicateDetector_ignoresLocalMirrorEvenWhenDurationDiffersWidely() {
        val tier1 = TierOption("tier1", "Tier 1", "p1")
        val tier2 = TierOption("tier2", "Tier 2", "p2")

        val nonLocal = spotifyTrack(
            id = "sp_1",
            name = "Lost Song (2019 Remaster)",
            artists = "The Echoes, Guest Artist",
            durationMs = 195_000L,
        )
        val localReplacement = localTrack(
            id = "spotify:local:Echoes::Lost+Song:240",
            name = "Lost Song",
            artists = "Echoes",
            durationMs = 240_000L, // 45s duration gap!
        )
        val nonLocalCollab = spotifyTrack(
            id = "sp_2",
            name = "Together",
            artists = "Artist A, Artist B",
            durationMs = 210_000L,
        )
        val localCollabAmp = localTrack(
            id = "spotify:local:Artist+A+%26+Artist+B::Together:180",
            name = "Together",
            artists = "Artist A & Artist B",
            durationMs = 180_000L, // 30s shorter!
        )
        // Non-local missing-ISRC duplicate should still be detected!
        val spNoIsrcA = spotifyTrack("sp_3a", "Echo", "Solo Act", durationMs = 200_000L, isrc = null)
        val spNoIsrcB = spotifyTrack("sp_3b", "Echo (Deluxe)", "Solo Act", durationMs = 201_000L, isrc = null)

        val groups = VersionDuplicateDetector.detect(
            listOf(
                VersionDuplicateDetector.TierTrackEntry(tier1, nonLocal),
                VersionDuplicateDetector.TierTrackEntry(tier1, localReplacement),
                VersionDuplicateDetector.TierTrackEntry(tier1, nonLocalCollab),
                VersionDuplicateDetector.TierTrackEntry(tier2, localCollabAmp),
                VersionDuplicateDetector.TierTrackEntry(tier1, spNoIsrcA),
                VersionDuplicateDetector.TierTrackEntry(tier2, spNoIsrcB),
            ),
        )

        assertEquals(1, groups.size)
        assertEquals(VersionMatchReason.TITLE_DURATION, groups.single().reason)
        assertEquals(setOf("sp_3a", "sp_3b"), groups.single().occurrences.map { it.track.id }.toSet())
    }

    @Test
    fun librarySyncEngine_prefersNonLocalRegardlessOfOrderOrTierAndMigratesOrCleansLegacyLocal() {
        val nonLocalT2 = spotifyTrack("sp_song", "Rare Track (Remastered)", "The Band", durationMs = 190_000L)
        val localT1 = localTrack("spotify:local:Band::Rare+Track:230", "Rare Track", "Band", durationMs = 230_000L)
        val standaloneLocal = localTrack("spotify:local:Solo::Only+Local:185", "Only Local", "Solo", durationMs = 185_000L)
        val otherT1 = spotifyTrack("sp_other", "Other Song", "Other Artist", durationMs = 200_000L)

        // Case 1: Local is in Tier 1 (ahead of non-local in Tier 2); DB already has BOTH legacy local and non-local
        val existingBoth = listOf(
            entity("sp_other", "Other Song", "Other Artist", tier = 1, elo = 1900.0),
            entity("sp_song", "Rare Track (Remastered)", "The Band", tier = 2, elo = 1510.0),
            entity("spotify:local:Band::Rare+Track:230", "Rare Track", "Band", tier = 1, elo = 1750.0, isLocal = true),
            entity("spotify:local:Solo::Only+Local:185", "Only Local", "Solo", tier = 1, elo = 1650.0, isLocal = true),
        )

        val diffBoth = LibrarySyncEngine.computeDiff(
            tierTracksByNumber = mapOf(
                1 to listOf(localT1, otherT1, standaloneLocal),
                2 to listOf(nonLocalT2),
            ),
            existingTracks = existingBoth,
        )

        assertTrue("Local mirror should not be added", diffBoth.addedTracks.isEmpty())
        assertTrue("No false cross-tier duplicate for local mirror", diffBoth.crossTierDuplicates.isEmpty())
        assertEquals(
            "Pre-existing duplicate local row should be offered for removal",
            listOf("spotify:local:Band::Rare+Track:230"),
            diffBoth.removedTracks.map { it.trackId },
        )

        // Case 2: DB previously ONLY had the local file -> migrates to non-local Spotify ID preserving Elo & history!
        val existingOnlyLocal = listOf(
            entity("sp_other", "Other Song", "Other Artist", tier = 1, elo = 1900.0),
            entity("spotify:local:Band::Rare+Track:230", "Rare Track", "Band", tier = 1, elo = 1825.0, isLocal = true, matchCount = 9),
        )
        val diffMigrate = LibrarySyncEngine.computeDiff(
            tierTracksByNumber = mapOf(
                1 to listOf(localT1, otherT1, nonLocalT2),
            ),
            existingTracks = existingOnlyLocal,
        )
        assertTrue(diffMigrate.addedTracks.isEmpty())
        assertTrue(diffMigrate.removedTracks.isEmpty())
        assertEquals("sp_song", diffMigrate.trackIdMigrations["spotify:local:Band::Rare+Track:230"])
        val migrated = diffMigrate.metadataUpdatedTracks.first { it.trackId == "sp_song" }
        assertEquals(1825.0, migrated.elo, 0.001)
        assertEquals(9, migrated.matchCount)
        assertEquals(3, migrated.playCount)
    }

    @Test
    fun librarySyncEngine_appliesModifierWhenLocalMirrorIsInModifierPlaylist() {
        val nonLocal = spotifyTrack("sp_new", "Hidden Gem", "Band Name", durationMs = 200_000L)
        val localMod = localTrack("spotify:local:Band+Name::Hidden+Gem:240", "Hidden Gem", "Band Name", durationMs = 240_000L)
        val existing = listOf(entity("sp_old", "Existing", "Artist", tier = 1, elo = 1800.0))
        val rule = EloModifierRule(id = "m1", name = "Boost", playlistId = "pl_mod", eloDelta = 50.0, excludeTier1 = false)

        val diff = LibrarySyncEngine.computeDiff(
            tierTracksByNumber = mapOf(1 to listOf(spotifyTrack("sp_old", "Existing", "Artist"), nonLocal, localMod)),
            existingTracks = existing,
            modifierTracksByRule = listOf(rule to listOf(localMod)),
        )

        assertEquals(1, diff.addedTracks.size)
        assertEquals("sp_new", diff.addedTracks.single().baseEntity.trackId)
        assertEquals(50.0, diff.addedTracks.single().modifierDelta, 0.001)
    }

    @Test
    fun playlistAuditor_ignoresLocalMirrorAcrossMissingExtraDuplicatesAndVersionChecks() = runBlocking {
        val nonLocal = spotifyTrack("sp_unavail", "Unavailable Song", "The Artist", durationMs = 200_000L)
        val localMirror = localTrack("spotify:local:Artist::Unavailable+Song:245", "Unavailable Song", "Artist", durationMs = 245_000L)
        val normalT2 = spotifyTrack("sp_t2", "Regular Song", "Other Artist", durationMs = 210_000L)

        cacheStore.put(
            com.example.data.store.CachedPlaylistEntry(
                cacheKey = cacheStore.playlistKey("pl_t1"),
                playlistName = "Tier 1",
                tracks = listOf(nonLocal, localMirror),
                pagesFetched = 1,
                cachedAtMs = 100L,
            ),
        )
        cacheStore.put(
            com.example.data.store.CachedPlaylistEntry(
                cacheKey = cacheStore.playlistKey("pl_t2"),
                playlistName = "Tier 2",
                tracks = listOf(normalT2, localMirror),
                pagesFetched = 1,
                cachedAtMs = 100L,
            ),
        )
        cacheStore.put(
            com.example.data.store.CachedPlaylistEntry(
                cacheKey = cacheStore.playlistKey("pl_c12"),
                playlistName = "Cum 1-2",
                tracks = listOf(nonLocal, normalT2),
                pagesFetched = 1,
                cachedAtMs = 100L,
            ),
        )
        cacheStore.put(
            com.example.data.store.CachedPlaylistEntry(
                cacheKey = cacheStore.likedKey(),
                playlistName = "Liked Songs",
                tracks = listOf(nonLocal, normalT2),
                pagesFetched = 1,
                cachedAtMs = 100L,
            ),
        )

        val dummyClient = SpotifyApiClient(
            okHttpClient = OkHttpClient.Builder().addInterceptor { chain ->
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(404)
                    .message("Offline")
                    .body("{}".toResponseBody("application/json".toMediaType()))
                    .build()
            }.build(),
            moshi = moshi,
        )
        val auditor = PlaylistAuditor(dummyClient, cacheStore, snapshotCache, mockDataProvider)
        val outcome = auditor.runAudit(
            accessToken = null,
            config = PlaylistConfig(tier1Id = "pl_t1", tier2Id = "pl_t2", cumulative12Id = "pl_c12"),
            tierCount = 2,
            cacheModeEnabled = true,
            onProgress = {},
        )
        val result = outcome.result
        assertNotNull(result)
        result!!
        assertTrue("Local mirror must not be flagged missing from Cum/Liked", result.missingFromCumulative.isEmpty())
        assertTrue("Local mirror must not be flagged extra in Cum", result.extraInCumulative.isEmpty())
        assertTrue("Local mirror must not be flagged cross-tier exact dup", result.duplicateAcrossTiers.isEmpty())
        assertTrue("Local mirror must not be flagged version dup", result.versionDuplicates.isEmpty())
    }

    @Test
    fun eloSeedingEngine_ignoresLocalMirrorAcrossTiersInMockSeed() = runBlocking {
        val dummyClient = SpotifyApiClient(OkHttpClient(), moshi)
        val seeder = EloSeedingEngine(dummyClient, cacheStore, snapshotCache, mockDataProvider, db.rankerDao())
        val summary = seeder.seedDatabase(
            accessToken = null,
            playlistConfig = PlaylistConfig(),
            cacheModeEnabled = false,
            mockDevModeEnabled = true,
            wipeHistory = true,
            onProgress = {},
        )
        val seeded = db.rankerDao().getAllTracksOnce()
        // Mock Tier 3's local "Sunburst" mirrors Tier 2's Spotify "Sunburst (2021 Remaster)" -> ignored!
        // Mock Dev Mode resolves all 4 active tiers (100 + 250 + 350 + 300 - 1 ignored local = 999).
        assertFalse(seeded.any { it.trackId == "spotify:local:Echoes::Sunburst:200" })
        assertTrue(seeded.any { it.trackId == "m_t2_02" })
        assertEquals(999, summary.totalSeededTracks)
    }

    @Test
    fun tier1ReorderEngine_sortsLocalMirrorUsingNonLocalCounterpartScoreInsteadOfNegativeInfinity() {
        val tracksById = mapOf(
            "sp_top" to entity("sp_top", "Top Song", "Artist A", tier = 1, elo = 1950.0),
            "sp_mid" to entity("sp_mid", "Unavailable Gem (Remaster)", "The Echoes", tier = 1, elo = 1850.0),
            "sp_low" to entity("sp_low", "Low Song", "Artist C", tier = 1, elo = 1650.0),
        )
        val items = listOf(
            IndexedPlaylistItem(0, "sp_low", "spotify:track:sp_low", "Low Song", "Artist C", false),
            IndexedPlaylistItem(1, "spotify:local:Echoes::Unavailable+Gem:240", "spotify:local:Echoes::Unavailable+Gem:240", "Unavailable Gem", "Echoes", true),
            IndexedPlaylistItem(2, "sp_mid", "spotify:track:sp_mid", "Unavailable Gem (Remaster)", "The Echoes", false),
            IndexedPlaylistItem(3, "sp_top", "spotify:track:sp_top", "Top Song", "Artist A", false),
        )

        val target = Tier1ReorderEngine.computeTargetOrder(
            currentItems = items,
            tracksById = tracksById,
            recentPlaysByTrack = emptyMap(),
            tuning = Phase3TuningConfig(),
            useEffectiveScore = false,
        )

        assertEquals(
            listOf("sp_top", "sp_mid", "spotify:local:Echoes::Unavailable+Gem:240", "sp_low"),
            target.map { it.trackId },
        )
    }

    @Test
    fun offlinePlayMatcher_prefersNonLocalTrackOverLocalDuplicateAndMatchesNormalizedArtist() {
        val nonLocal = entity("sp_gem", "Sunburst (2021 Remaster)", "The Echoes", tier = 2, elo = 1500.0, matchCount = 1)
        val legacyLocal = entity("spotify:local:Echoes::Sunburst:240", "Sunburst", "Echoes", tier = 2, elo = 1550.0, isLocal = true, matchCount = 5)

        val matched = OfflinePlayMatcher.matchTrack(
            metadata = PlaybackMetadata(
                rawId = "spotify:local:Echoes::Sunburst:240",
                title = "Sunburst",
                artist = "Echoes",
                durationMs = 240_000L,
            ),
            catalog = listOf(legacyLocal, nonLocal),
        )

        assertNotNull(matched)
        assertEquals("sp_gem", matched!!.trackId)
    }
}
