package com.example

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.api.NormalizedTrack
import com.example.data.api.SpotifyApiClient
import com.example.data.db.SpotifyRankerDatabase
import com.example.data.db.TrackEloEntity
import com.example.data.mock.OfflineMockDataProvider
import com.example.data.store.AlbumUpgradeStore
import com.example.data.store.AppSettings
import com.example.data.store.CachedPlaylistEntry
import com.example.data.store.EloModifierRule
import com.example.data.store.FavoriteEntitiesConfig
import com.example.data.store.PlaylistCacheStore
import com.example.data.store.PlaylistConfig
import com.example.data.store.PlaylistSnapshotCache
import com.example.data.store.SingleToAlbumCandidate
import com.example.data.store.SingleToAlbumMatchBasis
import com.example.data.store.StagedAuditCommitStore
import com.example.data.store.StagedEditOp
import com.example.domain.AlbumSwapPlanner
import com.example.domain.IndexedPlaylistItem
import com.example.domain.LisReorderMove
import com.example.domain.PlaylistAuditor
import com.example.domain.StagedAuditCommitEngine
import com.example.domain.Tier1ReorderEngine
import com.example.domain.Tier1ReorderPlan
import com.squareup.moshi.Moshi
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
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
@Config(sdk = [33])
class AlbumSwapAndCacheSyncTest {

    private lateinit var db: SpotifyRankerDatabase
    private lateinit var tempDir: File
    private lateinit var moshi: Moshi
    private lateinit var cacheStore: PlaylistCacheStore
    private lateinit var snapshotCache: PlaylistSnapshotCache
    private lateinit var stagedStore: StagedAuditCommitStore
    private lateinit var albumUpgradeStore: AlbumUpgradeStore
    private lateinit var mockProvider: OfflineMockDataProvider

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        moshi = Moshi.Builder().build()
        tempDir = File(context.cacheDir, "album_swap_cache_test_${System.nanoTime()}").apply { mkdirs() }
        db = Room.inMemoryDatabaseBuilder(context, SpotifyRankerDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        cacheStore = PlaylistCacheStore(File(tempDir, "playlist_cache"), moshi)
        snapshotCache = PlaylistSnapshotCache(db.rankerDao(), File(tempDir, "snapshots"), moshi)
        stagedStore = StagedAuditCommitStore(File(tempDir, "staged.json"), moshi)
        albumUpgradeStore = AlbumUpgradeStore(File(tempDir, "upgrades.json"), moshi)
        mockProvider = OfflineMockDataProvider()
    }

    @After
    fun tearDown() {
        db.close()
        tempDir.deleteRecursively()
    }

    private fun track(
        id: String,
        name: String = "Track $id",
        artist: String = "Artist",
        albumName: String = "Single",
        albumType: String = "single",
        linkedFromId: String? = null,
    ) = NormalizedTrack(
        id = id,
        uri = "spotify:track:$id",
        name = name,
        artists = artist,
        artistNames = listOf(artist),
        albumName = albumName,
        albumArtist = artist,
        albumType = albumType,
        albumTotalTracks = if (albumType == "album") 12 else 1,
        linkedFromId = linkedFromId,
    )

    private fun apiClientWith(interceptor: Interceptor): SpotifyApiClient {
        val okHttp = OkHttpClient.Builder().addInterceptor(interceptor).build()
        return SpotifyApiClient(okHttpClient = okHttp, moshi = moshi)
    }

    private fun jsonResp(req: okhttp3.Request, code: Int, json: String): Response = Response.Builder()
        .request(req)
        .protocol(Protocol.HTTP_1_1)
        .code(code)
        .message(if (code in 200..299) "OK" else "ERR")
        .body(json.toResponseBody("application/json".toMediaType()))
        .build()

    @Test
    fun `album swap covers Tier, both Cumulatives, Modifier (relinked), Favorites, and Liked Songs then updates caches with server snapshot_ids`() = runBlocking {
        val single1 = track("s1", "Glow", albumName = "Glow - Single", albumType = "single")
        val album1 = track("a1", "Glow", albumName = "Full LP", albumType = "album")
        val single2 = track("s2", "Spark", albumName = "Spark - Single", albumType = "single")
        val album2 = track("a2", "Spark", albumName = "Full LP", albumType = "album")
        val keep = track("k1", "Keep", albumName = "Other LP", albumType = "album")

        // Pre-populate DB row so TrackIdMigration runs cleanly too
        db.rankerDao().upsertTracks(
            listOf(
                TrackEloEntity(
                    trackId = single1.id,
                    uri = single1.uri,
                    title = single1.name,
                    artist = single1.artists,
                    currentTier = 2,
                    elo = 1520.0,
                    ratingDeviation = 120.0,
                    baseElo = 1500.0,
                    matchCount = 4,
                    playCount = 10,
                    updatedAt = 1000L,
                ),
            ),
        )

        // Only Cum 1-2 is cached locally beforehand; Tier 2, Cum 1-3, Modifier, Favorite Albums
        // were invalidated / never cached yet!
        snapshotCache.save("cum12_id", "snap_cum12_v1", "Cumulative 1-2", listOf(single1, single2, keep))
        cacheStore.put(
            CachedPlaylistEntry(
                cacheKey = cacheStore.playlistKey("cum12_id"),
                playlistName = "Cumulative 1-2",
                tracks = listOf(single1, single2, keep),
                pagesFetched = 1,
                cachedAtMs = System.currentTimeMillis(),
            ),
        )
        cacheStore.put(
            CachedPlaylistEntry(
                cacheKey = cacheStore.likedKey(),
                playlistName = "Liked Songs",
                tracks = listOf(single1, keep),
                pagesFetched = 1,
                cachedAtMs = System.currentTimeMillis(),
            ),
        )

        val requests = CopyOnWriteArrayList<Pair<String, String>>()
        var writeCounter = 0

        val apiClient = apiClientWith { chain ->
            val req = chain.request()
            val path = req.url.encodedPath
            val method = req.method
            val bodyStr = req.body?.let { b -> Buffer().also { b.writeTo(it) }.readUtf8() }.orEmpty()
            requests.add("$method $path" to bodyStr)

            when {
                method == "GET" && path == "/v1/playlists/t1_id" ->
                    jsonResp(req, 200, """{"name":"Tier 1","snapshot_id":"snap_t1_v1"}""")
                method == "GET" && path == "/v1/playlists/t1_id/items" ->
                    jsonResp(req, 200, """{"items":[{"item":{"id":"k1","uri":"spotify:track:k1","name":"Keep","is_local":false,"artists":[{"name":"Artist"}],"album":{"name":"Other LP","album_type":"album","total_tracks":12}}}],"next":null,"total":1}""")

                method == "GET" && path == "/v1/playlists/t2_id" ->
                    jsonResp(req, 200, """{"name":"Tier 2","snapshot_id":"snap_t2_v1"}""")
                method == "GET" && path == "/v1/playlists/t2_id/items" ->
                    jsonResp(
                        req,
                        200,
                        """{"items":[
                            {"item":{"id":"s1","uri":"spotify:track:s1","name":"Glow","is_local":false,"artists":[{"name":"Artist"}],"album":{"name":"Glow - Single","album_type":"single","total_tracks":1}}},
                            {"item":{"id":"s2","uri":"spotify:track:s2","name":"Spark","is_local":false,"artists":[{"name":"Artist"}],"album":{"name":"Spark - Single","album_type":"single","total_tracks":1}}}
                        ],"next":null,"total":2}""",
                    )

                method == "GET" && path == "/v1/playlists/t3_id" ->
                    jsonResp(req, 200, """{"name":"Tier 3","snapshot_id":"snap_t3_v1"}""")
                method == "GET" && path == "/v1/playlists/t3_id/items" ->
                    jsonResp(req, 200, """{"items":[],"next":null,"total":0}""")

                method == "GET" && path == "/v1/playlists/cum13_id" ->
                    jsonResp(req, 200, """{"name":"Cumulative 1-3","snapshot_id":"snap_cum13_v1"}""")
                method == "GET" && path == "/v1/playlists/cum13_id/items" ->
                    jsonResp(
                        req,
                        200,
                        """{"items":[
                            {"item":{"id":"s1","uri":"spotify:track:s1","name":"Glow","is_local":false,"artists":[{"name":"Artist"}],"album":{"name":"Glow - Single","album_type":"single","total_tracks":1}}},
                            {"item":{"id":"s2","uri":"spotify:track:s2","name":"Spark","is_local":false,"artists":[{"name":"Artist"}],"album":{"name":"Spark - Single","album_type":"single","total_tracks":1}}},
                            {"item":{"id":"k1","uri":"spotify:track:k1","name":"Keep","is_local":false,"artists":[{"name":"Artist"}],"album":{"name":"Other LP","album_type":"album","total_tracks":12}}}
                        ],"next":null,"total":3}""",
                    )

                // Modifier playlist holds a RELINKED copy of s1 (id = s1_relink, linked_from.id = s1)
                method == "GET" && path == "/v1/playlists/mod_id" ->
                    jsonResp(req, 200, """{"name":"Boost","snapshot_id":"snap_mod_v1"}""")
                method == "GET" && path == "/v1/playlists/mod_id/items" ->
                    jsonResp(
                        req,
                        200,
                        """{"items":[
                            {"item":{"id":"s1_relink","uri":"spotify:track:s1_relink","name":"Glow","is_local":false,"artists":[{"name":"Artist"}],"album":{"name":"Glow - Single","album_type":"single","total_tracks":1},"linked_from":{"id":"s1","uri":"spotify:track:s1"}}}
                        ],"next":null,"total":1}""",
                    )

                method == "GET" && path == "/v1/playlists/fav_alb_id" ->
                    jsonResp(req, 200, """{"name":"Favorite Albums","snapshot_id":"snap_fav_v1"}""")
                method == "GET" && path == "/v1/playlists/fav_alb_id/items" ->
                    jsonResp(
                        req,
                        200,
                        """{"items":[
                            {"item":{"id":"s1","uri":"spotify:track:s1","name":"Glow","is_local":false,"artists":[{"name":"Artist"}],"album":{"name":"Glow - Single","album_type":"single","total_tracks":1}}}
                        ],"next":null,"total":1}""",
                    )

                method == "POST" && path.endsWith("/items") -> {
                    writeCounter += 1
                    jsonResp(req, 201, """{"snapshot_id":"snap_post_$writeCounter"}""")
                }
                method == "DELETE" && path.endsWith("/items") -> {
                    writeCounter += 1
                    jsonResp(req, 200, """{"snapshot_id":"snap_del_$writeCounter"}""")
                }
                method == "GET" && path == "/v1/me/library/contains" ->
                    jsonResp(req, 200, "[true,false]")
                method == "PUT" && path == "/v1/me/library" ->
                    jsonResp(req, 200, "")
                method == "DELETE" && path == "/v1/me/library" ->
                    jsonResp(req, 200, "")
                else -> error("Unexpected request: $method $path")
            }
        }

        val settings = AppSettings(
            tierCount = 3,
            cacheModeEnabled = false,
            mockDevModeEnabled = false,
            playlistConfig = PlaylistConfig(
                tier1Id = "t1_id",
                tier2Id = "t2_id",
                tier3Id = "t3_id",
                cumulative12Id = "cum12_id",
                cumulative13Id = "cum13_id",
            ),
            modifierRules = listOf(
                EloModifierRule(id = "r1", name = "Boost", playlistId = "mod_id", eloDelta = 15.0),
            ),
            favoriteEntitiesConfig = FavoriteEntitiesConfig(favoriteAlbumsPlaylistId = "fav_alb_id"),
        )

        // Deliberately pass tierPlaylistId = null (legacy/stale candidate) to verify resolution still finds Tier 2!
        val candidate1 = SingleToAlbumCandidate(
            id = "s1:tier2:a1",
            singleTrack = single1,
            albumTrack = album1,
            matchBasis = SingleToAlbumMatchBasis.ISRC,
            tierKey = "tier2",
            tierLabel = "Tier 2",
            tierPlaylistId = null,
            targetAlbumCanonicalKey = "album:artist::full lp",
        )

        val planner = AlbumSwapPlanner(apiClient, cacheStore, snapshotCache, mockProvider, db.rankerDao())
        val plan = planner.buildSwapAction(
            candidates = listOf(candidate1),
            label = "Swap Glow",
            settings = settings,
            accessToken = "tok",
        )
        assertNotNull(plan)
        plan!!

        // Must NOT have mutated local cacheStore at staging time in live mode!
        assertFalse(plan.action.appliedToLocalCache)
        val cum12BeforeCommit = cacheStore.get(cacheStore.playlistKey("cum12_id"))!!.tracks.map { it.id }
        assertTrue("s1" in cum12BeforeCommit)
        assertFalse("a1" in cum12BeforeCommit)

        // Must target ALL 5 playlists containing s1: Tier 2, Cum 1-2, Cum 1-3, Modifier, Favorite Albums!
        assertEquals(
            setOf("t2_id", "cum12_id", "cum13_id", "mod_id", "fav_alb_id"),
            plan.touchedPlaylistIds,
        )
        // Verify Modifier removal targets the ACTUAL relinked URI stored in mod_id!
        val modRemove = plan.action.operations.first {
            it.targetPlaylistId == "mod_id" && it.op == StagedEditOp.REMOVE_FROM_PLAYLIST
        }
        assertEquals("spotify:track:s1_relink", modRemove.track.uri)

        // Enqueue and commit to Spotify
        stagedStore.enqueue(plan.action)
        val commitEngine = StagedAuditCommitEngine(
            apiClient = apiClient,
            cacheStore = cacheStore,
            snapshotCache = snapshotCache,
            stagedStore = stagedStore,
            rankerDao = db.rankerDao(),
            albumUpgradeStore = albumUpgradeStore,
        )
        val outcome = commitEngine.commitAllStaged(accessToken = "tok")
        assertTrue(outcome.isFullSuccess)
        assertEquals(1, outcome.likedSongsSwappedCount)
        assertEquals(1, outcome.migratedTrackCount)

        // Verify ALL 5 playlists were updated in snapshotCache with their new post-delete snapshot_ids!
        for (pid in listOf("t2_id", "cum12_id", "cum13_id", "mod_id", "fav_alb_id")) {
            val snap = snapshotCache.getLatestCached(pid)
            assertNotNull("Expected snapshot retained for $pid", snap)
            assertTrue("Expected server-confirmed snapshot_id for $pid", snap!!.snapshotId.startsWith("snap_del_"))
            val ids = snap.tracks.map { it.id }
            assertTrue("Expected album track a1 in $pid, got $ids", "a1" in ids)
            assertFalse("Expected single s1 removed from $pid, got $ids", "s1" in ids)
            assertFalse("Expected relinked s1_relink removed from $pid, got $ids", "s1_relink" in ids)
        }
        // Verify cacheStore for cum12_id and Liked Songs also updated after 2xx!
        val cum12After = cacheStore.get(cacheStore.playlistKey("cum12_id"))!!.tracks.map { it.id }
        assertTrue("a1" in cum12After)
        assertFalse("s1" in cum12After)
        val likedAfter = cacheStore.get(cacheStore.likedKey())!!.tracks.map { it.id }
        assertTrue("a1" in likedAfter)
        assertFalse("s1" in likedAfter)

        // Immediately plan a SECOND swap (s2 -> a2): snapshots are fresh (< 60s) & NOT invalidated,
        // so it finds Tier 2 + Cum 1-2 + Cum 1-3 with ZERO extra network calls!
        val requestsBeforeSecondSwap = requests.size
        val candidate2 = SingleToAlbumCandidate(
            id = "s2:tier2:a2",
            singleTrack = single2,
            albumTrack = album2,
            matchBasis = SingleToAlbumMatchBasis.ISRC,
            tierKey = "tier2",
            tierLabel = "Tier 2",
            tierPlaylistId = "t2_id",
            targetAlbumCanonicalKey = "album:artist::full lp",
        )
        val plan2 = planner.buildSwapAction(
            candidates = listOf(candidate2),
            label = "Swap Spark",
            settings = settings,
            accessToken = "tok",
        )
        assertNotNull(plan2)
        assertEquals(requestsBeforeSecondSwap, requests.size)
        assertEquals(setOf("t2_id", "cum12_id", "cum13_id"), plan2!!.touchedPlaylistIds)
    }

    @Test
    fun `failed Spotify write does NOT mutate snapshotCache or cacheStore`() = runBlocking {
        val single1 = track("s1", "Glow")
        val album1 = track("a1", "Glow", albumName = "Full LP", albumType = "album")
        snapshotCache.save("t1_id", "snap_orig", "Tier 1", listOf(single1))
        cacheStore.put(
            CachedPlaylistEntry(
                cacheKey = cacheStore.playlistKey("t1_id"),
                playlistName = "Tier 1",
                tracks = listOf(single1),
                pagesFetched = 1,
                cachedAtMs = System.currentTimeMillis(),
            ),
        )

        val apiClient = apiClientWith { chain ->
            jsonResp(chain.request(), 500, """{"error":{"status":500,"message":"Internal Server Error"}}""")
        }

        val settings = AppSettings(
            tierCount = 2,
            cacheModeEnabled = false,
            mockDevModeEnabled = false,
            playlistConfig = PlaylistConfig(tier1Id = "t1_id"),
        )
        val candidate = SingleToAlbumCandidate(
            id = "s1:tier1:a1",
            singleTrack = single1,
            albumTrack = album1,
            matchBasis = SingleToAlbumMatchBasis.ISRC,
            tierKey = "tier1",
            tierLabel = "Tier 1",
            tierPlaylistId = "t1_id",
            targetAlbumCanonicalKey = "album:artist::full lp",
        )

        val planner = AlbumSwapPlanner(apiClient, cacheStore, snapshotCache, mockProvider, db.rankerDao())
        val plan = planner.buildSwapAction(listOf(candidate), "Swap Glow", settings, "tok")!!
        stagedStore.enqueue(plan.action)

        val commitEngine = StagedAuditCommitEngine(apiClient, cacheStore, snapshotCache, stagedStore)
        val outcome = commitEngine.commitAllStaged(accessToken = "tok")
        assertFalse(outcome.isFullSuccess)
        assertEquals(1, outcome.remainingActionsCount)

        // Both caches must remain completely untouched after HTTP 500
        val snap = snapshotCache.getLatestCached("t1_id")!!
        assertEquals("snap_orig", snap.snapshotId)
        assertEquals(listOf("s1"), snap.tracks.map { it.id })
        assertEquals(listOf("s1"), cacheStore.get(cacheStore.playlistKey("t1_id"))!!.tracks.map { it.id })
    }

    @Test
    fun `audit remote change updates BOTH snapshotCache and stale cacheStore entries even when Cache Mode is OFF`() = runBlocking {
        val oldTrack = track("old_1", "Old Song")
        val newTrack = track("new_1", "New Remote Song")

        // Seed stale cacheStore & old snapshotCache entries
        snapshotCache.save("t1_id", "snap_old", "Tier 1", listOf(oldTrack))
        cacheStore.put(
            CachedPlaylistEntry(
                cacheKey = cacheStore.playlistKey("t1_id"),
                playlistName = "Tier 1",
                tracks = listOf(oldTrack),
                pagesFetched = 1,
                cachedAtMs = 1000L,
            ),
        )
        snapshotCache.save("t2_id", "snap_t2_same", "Tier 2", listOf(oldTrack))
        cacheStore.put(
            CachedPlaylistEntry(
                cacheKey = cacheStore.playlistKey("t2_id"),
                playlistName = "Tier 2",
                tracks = listOf(oldTrack),
                pagesFetched = 1,
                cachedAtMs = 1000L,
            ),
        )

        val itemFetches = CopyOnWriteArrayList<String>()
        val apiClient = apiClientWith { chain ->
            val req = chain.request()
            val path = req.url.encodedPath
            when {
                path == "/v1/playlists/t1_id" ->
                    jsonResp(req, 200, """{"name":"Tier 1","snapshot_id":"snap_new_remote"}""")
                path == "/v1/playlists/t1_id/items" -> {
                    itemFetches.add("t1_id")
                    jsonResp(
                        req,
                        200,
                        """{"items":[{"item":{"id":"new_1","uri":"spotify:track:new_1","name":"New Remote Song","is_local":false,"artists":[{"name":"Artist"}],"album":{"name":"LP","album_type":"album","total_tracks":10}}}],"next":null,"total":1}""",
                    )
                }
                path == "/v1/playlists/t2_id" ->
                    jsonResp(req, 200, """{"name":"Tier 2","snapshot_id":"snap_t2_same"}""")
                else -> error("Unexpected path: $path")
            }
        }

        val auditor = PlaylistAuditor(apiClient, cacheStore, snapshotCache, mockProvider)
        val config = PlaylistConfig(tier1Id = "t1_id", tier2Id = "t2_id")

        val run1 = auditor.runAudit(
            accessToken = "tok",
            config = config,
            tierCount = 2,
            cacheModeEnabled = false,
            skipLikedSongsAudit = true,
            auditTiersOnly = true,
            onProgress = {},
        )
        assertNotNull(run1.result)
        assertEquals(listOf("t1_id"), itemFetches)

        // BOTH snapshotCache and stale cacheStore must now match Spotify's new remote track list!
        val updatedSnap = snapshotCache.getIfSnapshotMatches("t1_id", "snap_new_remote")
        assertNotNull(updatedSnap)
        assertEquals(listOf(newTrack.id), updatedSnap!!.tracks.map { it.id })
        val updatedCache = cacheStore.get(cacheStore.playlistKey("t1_id"))
        assertNotNull(updatedCache)
        assertEquals(listOf(newTrack.id), updatedCache!!.tracks.map { it.id })

        // Second Audit with unchanged snapshot_id fetches 0 item pages!
        itemFetches.clear()
        val run2 = auditor.runAudit(
            accessToken = "tok",
            config = config,
            tierCount = 2,
            cacheModeEnabled = false,
            skipLikedSongsAudit = true,
            auditTiersOnly = true,
            onProgress = {},
        )
        assertNotNull(run2.result)
        assertTrue(itemFetches.isEmpty())
    }

    @Test
    fun `Tier1ReorderEngine updates only Tier 1 cache with new order and snapshot_id without clearing other playlists`() = runBlocking {
        val tA = track("a", "Alpha")
        val tB = track("b", "Beta")
        val cumTrack = track("c", "Gamma")

        snapshotCache.save("t1_id", "snap_t1_1", "Tier 1", listOf(tA, tB))
        cacheStore.put(
            CachedPlaylistEntry(
                cacheKey = cacheStore.playlistKey("t1_id"),
                playlistName = "Tier 1",
                tracks = listOf(tA, tB),
                pagesFetched = 1,
                cachedAtMs = System.currentTimeMillis(),
            ),
        )
        snapshotCache.save("cum12_id", "snap_c12_1", "Cumulative 1-2", listOf(tA, tB, cumTrack))
        cacheStore.put(
            CachedPlaylistEntry(
                cacheKey = cacheStore.playlistKey("cum12_id"),
                playlistName = "Cumulative 1-2",
                tracks = listOf(tA, tB, cumTrack),
                pagesFetched = 1,
                cachedAtMs = System.currentTimeMillis(),
            ),
        )

        val apiClient = apiClientWith { chain ->
            jsonResp(chain.request(), 200, """{"snapshot_id":"snap_t1_reordered"}""")
        }

        val itemA = IndexedPlaylistItem(0, "a", tA.uri, tA.name, tA.artists, false)
        val itemB = IndexedPlaylistItem(1, "b", tB.uri, tB.name, tB.artists, false)
        val plan = Tier1ReorderPlan(
            playlistId = "t1_id",
            initialSnapshotId = "snap_t1_1",
            totalTracks = 2,
            lisKeptCount = 1,
            moves = listOf(
                LisReorderMove(
                    stepNumber = 1,
                    item = itemB,
                    rangeStart = 1,
                    insertBefore = 0,
                    rangeLength = 1,
                    targetRank = 1,
                ),
            ),
            targetOrder = listOf(itemB, itemA),
            usedEffectiveScore = false,
            usedMockData = false,
        )

        val engine = Tier1ReorderEngine(apiClient, cacheStore, snapshotCache, mockProvider, db.rankerDao())
        val result = engine.executePlan(plan, accessToken = "tok")
        assertEquals(1, result.appliedMoves)

        // Tier 1 updated in place with new order & snapshot_id
        val t1Snap = snapshotCache.getIfSnapshotMatches("t1_id", "snap_t1_reordered")
        assertNotNull(t1Snap)
        assertEquals(listOf("b", "a"), t1Snap!!.tracks.map { it.id })
        assertEquals(listOf("b", "a"), cacheStore.get(cacheStore.playlistKey("t1_id"))!!.tracks.map { it.id })

        // Unrelated Cumulative 1-2 cache MUST NOT have been wiped!
        assertNotNull(snapshotCache.getIfSnapshotMatches("cum12_id", "snap_c12_1"))
        assertEquals(listOf("a", "b", "c"), cacheStore.get(cacheStore.playlistKey("cum12_id"))!!.tracks.map { it.id })
    }
}
