package com.example

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.api.NormalizedTrack
import com.example.data.api.SpotifyApiClient
import com.example.data.db.SpotifyRankerDatabase
import com.example.data.db.TrackEloEntity
import com.example.data.mock.OfflineMockDataProvider
import com.example.data.store.AppSettings
import com.example.data.store.CachedPlaylistEntry
import com.example.data.store.EloModifierRule
import com.example.data.store.PlaylistCacheStore
import com.example.data.store.PlaylistConfig
import com.example.data.store.PlaylistSnapshotCache
import com.example.data.store.StagedAuditAction
import com.example.data.store.StagedAuditCommitStore
import com.example.data.store.StagedEditOp
import com.example.data.store.StagedTrackOp
import com.example.domain.AuditCompleteness
import com.example.domain.LibrarySyncEngine
import com.example.domain.PlaylistAuditor
import com.example.domain.PlaylistFetchStatus
import com.example.domain.PlaylistRole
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
class TierOnlySyncAuditTest {

    private lateinit var tempDir: File
    private lateinit var db: SpotifyRankerDatabase
    private lateinit var moshi: Moshi
    private lateinit var cacheStore: PlaylistCacheStore
    private lateinit var snapshotCache: PlaylistSnapshotCache
    private val mockDataProvider = OfflineMockDataProvider()

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        tempDir = Files.createTempDirectory("tier_only_sync_test").toFile()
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

    private fun trackJson(id: String, name: String): String = """
        {
          "item": {
            "id": "$id",
            "name": "$name",
            "uri": "spotify:track:$id",
            "is_local": false,
            "duration_ms": 200000,
            "artists": [{"name": "Artist $id"}],
            "album": {"id": "alb_$id", "name": "Album $id", "album_type": "album", "total_tracks": 10, "images": []}
          }
        }
    """.trimIndent()

    private fun makeNormalized(id: String, name: String = "Track $id") = NormalizedTrack(
        id = id,
        name = name,
        artists = "Artist $id",
        albumName = "Album $id",
        albumImageUrl = null,
        uri = "spotify:track:$id",
    )

    private fun makeEntity(id: String, tier: Int, elo: Double = 1600.0) = TrackEloEntity(
        trackId = id,
        uri = "spotify:track:$id",
        title = "Track $id",
        artist = "Artist $id",
        albumArtUrl = null,
        albumName = "Album $id",
        albumArtist = "Artist $id",
        artistNamesSerialized = com.example.domain.FavoriteEntityNormalizer.serializeArtistNames(listOf("Artist $id")),
        currentTier = tier,
        tier1Position = if (tier == 1) 0 else null,
        elo = elo,
        baseElo = elo,
        ratingDeviation = 150.0,
        matchCount = 0,
        updatedAt = 1_700_000_000_000L,
    )

    private data class RemotePlaylist(
        val name: String,
        val snapshotId: String,
        val tracks: List<Pair<String, String>>,
    )

    private fun buildFakeSpotifyClient(
        remotePlaylists: Map<String, RemotePlaylist>,
        requestedPaths: MutableList<String>,
    ): SpotifyApiClient {
        val jsonMedia = "application/json".toMediaType()
        val okHttp = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val url = chain.request().url
                val path = url.encodedPath
                val query = url.encodedQuery.orEmpty()
                requestedPaths.add(if (query.isNotEmpty()) "$path?$query" else path)

                val playlistMatch = Regex("/v1/playlists/([^/]+)(?:/items)?$").find(path)
                val pid = playlistMatch?.groupValues?.get(1)
                val remote = pid?.let { remotePlaylists[it] }
                val body = when {
                    remote != null && path.endsWith("/items") -> {
                        val itemsJson = remote.tracks.joinToString(",") { (id, name) -> trackJson(id, name) }
                        """{"items":[$itemsJson],"total":${remote.tracks.size},"next":null}"""
                    }
                    remote != null -> {
                        """{"name":"${remote.name}","snapshot_id":"${remote.snapshotId}"}"""
                    }
                    else -> """{"error":{"status":404,"message":"Not found"}}"""
                }
                val code = if (remote != null) 200 else 404
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(code)
                    .message(if (code == 200) "OK" else "Not Found")
                    .body(body.toResponseBody(jsonMedia))
                    .build()
            }
            .build()
        return SpotifyApiClient(okHttpClient = okHttp, moshi = moshi)
    }

    @Test
    fun auditCompleteness_distinguishesTierOnlyFromPartialFailure() {
        val tierOnly = AuditCompleteness(
            activeTierCount = 3,
            tier1 = true,
            tier2 = true,
            tier3 = true,
            tier4Configured = false,
            cumulative12Configured = true,
            cumulative12 = false,
            cumulative13Configured = true,
            cumulative13 = false,
            cumulativeSkipped = true,
            likedSongsSkipped = true,
            likedSongs = false,
        )
        assertTrue(tierOnly.allActiveTiersComplete)
        assertTrue(tierOnly.isTierOnlyAudit)
        assertFalse(tierOnly.isFullAudit)

        val brokenTier = tierOnly.copy(tier2 = false)
        assertFalse(brokenTier.allActiveTiersComplete)
        assertFalse(brokenTier.isTierOnlyAudit)
    }

    @Test
    fun collectProtectedPlaylistIds_extractsOnlyPlaylistIdsIgnoringLikedSongs() {
        val song = makeNormalized("s1")
        val actions = listOf(
            StagedAuditAction(
                id = "a1",
                summary = "Add to T2 and Liked",
                operations = listOf(
                    StagedTrackOp(StagedEditOp.ADD_TO_PLAYLIST, "pl_t2", "Tier 2", song),
                    StagedTrackOp(StagedEditOp.ADD_TO_LIKED_SONGS, null, "Liked Songs", song),
                ),
            ),
            StagedAuditAction(
                id = "a2",
                summary = "Remove from Cum 1-2",
                operations = listOf(
                    StagedTrackOp(StagedEditOp.REMOVE_FROM_PLAYLIST, "pl_c12", "Cum 1-2", song),
                ),
            ),
        )
        assertEquals(setOf("pl_t2", "pl_c12"), StagedAuditCommitStore.collectProtectedPlaylistIds(actions))
    }

    @Test
    fun playlistAuditor_tiersOnly_skipsCumulativeAndLikedWithoutIncompleteWarnings() = runBlocking {
        val requestedPaths = mutableListOf<String>()
        val remote = mapOf(
            "pl_t1" to RemotePlaylist("Tier One", "s1", listOf("dup1" to "Shared Song", "u1" to "Unique 1")),
            "pl_t2" to RemotePlaylist("Tier Two", "s2", listOf("dup1" to "Shared Song", "u2" to "Unique 2")),
            "pl_c12" to RemotePlaylist("Cum 1-2", "sc12", listOf("u1" to "Unique 1")),
        )
        val auditor = PlaylistAuditor(
            apiClient = buildFakeSpotifyClient(remote, requestedPaths),
            cacheStore = cacheStore,
            snapshotCache = snapshotCache,
            mockDataProvider = mockDataProvider,
        )
        val outcome = auditor.runAudit(
            accessToken = "tok",
            config = PlaylistConfig(tier1Id = "pl_t1", tier2Id = "pl_t2", cumulative12Id = "pl_c12"),
            tierCount = 2,
            cacheModeEnabled = false,
            auditTiersOnly = true,
            onProgress = {},
        )
        val result = outcome.result
        assertNotNull(result)
        result!!
        assertTrue(result.completeness.isTierOnlyAudit)
        assertTrue("Expected zero incomplete playlists on intentional Tier-only run", result.incompletePlaylists.isEmpty())
        assertEquals(1, result.duplicateAcrossTiers.size)
        assertEquals("dup1", result.duplicateAcrossTiers.single().track.id)
        assertTrue(requestedPaths.none { it.contains("pl_c12") || it.contains("/me/tracks") })
        val cumManifest = result.manifest.first { it.roleKey == PlaylistRole.CUMULATIVE_12.key }
        assertEquals(PlaylistFetchStatus.SKIPPED_UNCONFIGURED, cumManifest.status)
        assertEquals("skipped (Tier-only)", cumManifest.statusNote)
        val md = PlaylistAuditor.buildMarkdownReport(result)
        assertTrue(md.contains("Tier-Only Audit"))
    }

    @Test
    fun playlistAuditor_cacheModeChecksUnprotectedTierSnapshotAndProtectsStagedTier() = runBlocking {
        val requestedPaths = mutableListOf<String>()
        val remote = mapOf(
            "pl_t1" to RemotePlaylist("Tier One", "snap_new", listOf("t1_old" to "Old T1", "t1_new" to "New T1")),
            "pl_t2" to RemotePlaylist("Tier Two", "snap_remote_t2", listOf("t2_remote" to "Remote T2")),
            "pl_c12" to RemotePlaylist("Cum 1-2", "snap_c12", listOf("c_remote" to "Remote Cum")),
        )
        // Seed old caches
        cacheStore.put(CachedPlaylistEntry(cacheStore.playlistKey("pl_t1"), "Tier One", listOf(makeNormalized("t1_old")), 1, 100L))
        snapshotCache.save("pl_t1", "snap_old", "Tier One", listOf(makeNormalized("t1_old")))
        cacheStore.put(CachedPlaylistEntry(cacheStore.playlistKey("pl_t2"), "Tier Two", listOf(makeNormalized("t2_staged")), 1, 100L))
        cacheStore.put(CachedPlaylistEntry(cacheStore.playlistKey("pl_c12"), "Cum 1-2", listOf(makeNormalized("c_cached")), 1, 100L))

        val auditor = PlaylistAuditor(
            apiClient = buildFakeSpotifyClient(remote, requestedPaths),
            cacheStore = cacheStore,
            snapshotCache = snapshotCache,
            mockDataProvider = mockDataProvider,
        )
        val outcome = auditor.runAudit(
            accessToken = "tok",
            config = PlaylistConfig(tier1Id = "pl_t1", tier2Id = "pl_t2", cumulative12Id = "pl_c12"),
            tierCount = 2,
            cacheModeEnabled = true,
            skipLikedSongsAudit = true,
            protectedPlaylistIds = setOf("pl_t2"),
            onProgress = {},
        )
        val result = outcome.result!!
        // Unprotected T1 fetched live & wrote through to cacheStore
        assertTrue(requestedPaths.any { it.contains("pl_t1") && it.contains("/items") })
        assertEquals(setOf("t1_old", "t1_new"), cacheStore.get(cacheStore.playlistKey("pl_t1"))!!.tracks.map { it.id }.toSet())
        // Staged-dirty T2 and Cumulative 1-2 were never requested remotely
        assertTrue(requestedPaths.none { it.contains("pl_t2") })
        assertTrue(requestedPaths.none { it.contains("pl_c12") })
        assertEquals(listOf("t2_staged"), cacheStore.get(cacheStore.playlistKey("pl_t2"))!!.tracks.map { it.id })
        assertEquals("staged edits kept local", result.manifest.first { it.roleKey == PlaylistRole.TIER_2.key }.statusNote)
    }

    @Test
    fun librarySyncEngine_cacheModeDetectsNewSongViaSnapshotProtectsStagedTierAndLazyModifiers() = runBlocking {
        db.rankerDao().upsertTracks(listOf(makeEntity("t1_old", tier = 1), makeEntity("t2_staged", tier = 2)))
        cacheStore.put(CachedPlaylistEntry(cacheStore.playlistKey("pl_t1"), "Tier One", listOf(makeNormalized("t1_old")), 1, 100L))
        snapshotCache.save("pl_t1", "snap_v1", "Tier One", listOf(makeNormalized("t1_old")))
        cacheStore.put(CachedPlaylistEntry(cacheStore.playlistKey("pl_t2"), "Tier Two", listOf(makeNormalized("t2_staged")), 1, 100L))

        val requestedPaths = mutableListOf<String>()
        val remote = mutableMapOf(
            "pl_t1" to RemotePlaylist("Tier One", "snap_v1", listOf("t1_old" to "Old T1")),
            "pl_t2" to RemotePlaylist("Tier Two", "snap_t2_remote", listOf("t2_other" to "Other")),
            "pl_mod" to RemotePlaylist("Mod", "snap_mod", listOf("t1_new" to "New T1")),
            "pl_c12" to RemotePlaylist("Cum 1-2", "snap_c12", listOf("c1" to "Cum")),
        )
        val settings = AppSettings(
            tierCount = 2,
            cacheModeEnabled = true,
            playlistConfig = PlaylistConfig(tier1Id = "pl_t1", tier2Id = "pl_t2", cumulative12Id = "pl_c12"),
            modifierRules = listOf(EloModifierRule(id = "m1", name = "Boost", playlistId = "pl_mod", eloDelta = 50.0, excludeTier1 = false)),
        )
        val engine = LibrarySyncEngine(
            apiClient = buildFakeSpotifyClient(remote, requestedPaths),
            cacheStore = cacheStore,
            snapshotCache = snapshotCache,
            mockDataProvider = mockDataProvider,
            rankerDao = db.rankerDao(),
        )

        // Run 1: T1 snapshot unchanged -> 0 new tracks -> modifier & cumulative NEVER fetched; T2 protected
        val diff1 = engine.computeDiffLiveOrCached(
            accessToken = "tok",
            settings = settings,
            protectedPlaylistIds = setOf("pl_t2"),
        )
        assertFalse(diff1.hasAnyChanges)
        assertEquals(0, diff1.liveFetchedTierCount)
        assertEquals(1, diff1.snapshotHitTierCount)
        assertEquals(listOf("Tier 2"), diff1.protectedTierLabels)
        assertTrue(requestedPaths.none { it.contains("pl_t1") && it.contains("/items") })
        assertTrue(requestedPaths.none { it.contains("pl_t2") })
        assertTrue(requestedPaths.none { it.contains("pl_mod") })
        assertTrue(requestedPaths.none { it.contains("pl_c12") })

        // Run 2: T1 snapshot changes and adds t1_new -> fetches T1 & lazy modifier, still protects T2 & skips Cum 1-2
        requestedPaths.clear()
        remote["pl_t1"] = RemotePlaylist("Tier One", "snap_v2", listOf("t1_old" to "Old T1", "t1_new" to "New T1"))
        val diff2 = engine.computeDiffLiveOrCached(
            accessToken = "tok",
            settings = settings,
            protectedPlaylistIds = setOf("pl_t2"),
        )
        assertEquals(1, diff2.addedTracks.size)
        assertEquals("t1_new", diff2.addedTracks.single().baseEntity.trackId)
        assertEquals(50.0, diff2.addedTracks.single().modifierDelta, 0.001)
        assertEquals(1, diff2.liveFetchedTierCount)
        assertEquals(listOf("Tier 2"), diff2.protectedTierLabels)
        assertTrue(requestedPaths.any { it.contains("pl_mod") })
        assertTrue(requestedPaths.none { it.contains("pl_t2") })
        assertTrue(requestedPaths.none { it.contains("pl_c12") })
    }
}
