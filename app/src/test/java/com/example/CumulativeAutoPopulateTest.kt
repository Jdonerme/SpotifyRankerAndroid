package com.example

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.api.NormalizedTrack
import com.example.data.api.SpotifyApiClient
import com.example.data.db.SpotifyRankerDatabase
import com.example.data.mock.OfflineMockDataProvider
import com.example.data.store.AppSettings
import com.example.data.store.AppSettingsStore
import com.example.data.store.EffectiveRotationConfig
import com.example.data.store.EloModifierRule
import com.example.data.store.FavoriteEntitiesConfig
import com.example.data.store.ListenMoreConfig
import com.example.data.store.ModifierPlaylistConfig
import com.example.data.store.PlaylistCacheStore
import com.example.data.store.PlaylistConfig
import com.example.data.store.PlaylistSnapshotCache
import com.example.domain.CumulativeLocalActionType
import com.example.domain.CumulativeSyncEngine
import com.example.domain.PlaylistAuditor
import com.example.domain.PlaylistRole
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
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class CumulativeAutoPopulateTest {

    private lateinit var db: SpotifyRankerDatabase
    private lateinit var tempDir: File
    private lateinit var moshi: Moshi
    private lateinit var cacheStore: PlaylistCacheStore
    private lateinit var snapshotCache: PlaylistSnapshotCache
    private lateinit var mockProvider: OfflineMockDataProvider
    private lateinit var settingsStore: AppSettingsStore

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        moshi = Moshi.Builder().build()
        tempDir = File(context.cacheDir, "cum_autopop_test_${System.nanoTime()}").apply { mkdirs() }
        db = Room.inMemoryDatabaseBuilder(context, SpotifyRankerDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        cacheStore = PlaylistCacheStore(File(tempDir, "playlist_cache"), moshi)
        snapshotCache = PlaylistSnapshotCache(db.rankerDao(), File(tempDir, "snapshots"), moshi)
        mockProvider = OfflineMockDataProvider()
        settingsStore = AppSettingsStore(context, moshi)
    }

    @After
    fun tearDown() {
        db.close()
        tempDir.deleteRecursively()
    }

    @Test
    fun `fresh install playlist defaults are all blank across every config`() {
        val playlists = PlaylistConfig()
        assertEquals("", playlists.tier1Id)
        assertEquals("", playlists.tier2Id)
        assertEquals("", playlists.tier3Id)
        assertEquals("", playlists.tier4Id)
        assertEquals("", playlists.cumulative12Id)
        assertEquals("", playlists.cumulative13Id)

        val modifiers = ModifierPlaylistConfig()
        assertEquals("", modifiers.promoteId)
        assertEquals("", modifiers.rankTodoId)
        assertEquals("", modifiers.historicFavoritesId)
        assertEquals("", modifiers.listenMoreId)
        assertEquals("", modifiers.demoteId)

        val rules = EloModifierRule.defaultRules()
        assertTrue(rules.all { it.playlistId.isEmpty() })

        assertEquals("", ListenMoreConfig().targetPlaylistId)
        assertEquals("", EffectiveRotationConfig().targetPlaylistId)
        assertEquals("", FavoriteEntitiesConfig().favoriteAlbumsPlaylistId)
        assertEquals("", FavoriteEntitiesConfig().favoriteArtistsPlaylistId)

        val settings = AppSettings()
        assertEquals("", settings.singlePlaylistId)
        assertEquals("", settings.playlistConfig.tier1Id)
        assertEquals("", settings.playlistConfig.cumulative12Id)
        assertEquals("", settings.playlistConfig.cumulative13Id)
        assertEquals("", settings.listenMoreConfig.targetPlaylistId)
        assertEquals("", settings.effectiveRotationConfig.targetPlaylistId)
        assertEquals("", settings.favoriteEntitiesConfig.favoriteAlbumsPlaylistId)
        assertEquals("", settings.favoriteEntitiesConfig.favoriteArtistsPlaylistId)
    }

    @Test
    fun `autoPopulate creates missing cumulative playlists, persists IDs to settings, populates from tiers, and reports standalone local files`() = runBlocking {
        val requests = CopyOnWriteArrayList<Pair<String, String>>()
        val createdBodies = CopyOnWriteArrayList<String>()
        val addedByPlaylist = linkedMapOf<String, MutableList<String>>()
        val removedByPlaylist = linkedMapOf<String, MutableList<String>>()

        // Fake Spotify HTTP server handling tier fetches, /me/playlists creation (1st succeeds, 2nd falls back to /users/{id}/playlists), and batched adds
        var createCalls = 0
        val interceptor = Interceptor { chain ->
            val req = chain.request()
            val path = req.url.encodedPath
            val method = req.method
            val bodyStr = req.body?.let { body ->
                val buf = Buffer()
                body.writeTo(buf)
                buf.readUtf8()
            }.orEmpty()
            requests.add("$method $path" to bodyStr)

            fun jsonResp(code: Int, json: String): Response = Response.Builder()
                .request(req)
                .protocol(Protocol.HTTP_1_1)
                .code(code)
                .message(if (code in 200..299) "OK" else "ERR")
                .body(json.toResponseBody("application/json".toMediaType()))
                .build()

            when {
                method == "GET" && path == "/v1/me" ->
                    jsonResp(200, """{"id":"user_test_42","display_name":"Tester"}""")

                method == "GET" && path == "/v1/playlists/t1_id" ->
                    jsonResp(200, """{"name":"Tier 1 Live","snapshot_id":"snap_t1"}""")

                method == "GET" && path == "/v1/playlists/t1_id/items" ->
                    jsonResp(
                        200,
                        """
                        {
                          "items": [
                            {"item":{"id":"sp_1","uri":"spotify:track:sp_1","name":"Song One","is_local":false,"artists":[{"name":"Artist A"}],"album":{"name":"Alb A"}}},
                            {"item":{"id":"loc_mirror","uri":"spotify:local:Artist+A::Song+One:200","name":"Song One","is_local":true,"artists":[{"name":"Artist A"}],"album":{"name":"Local"}}},
                            {"item":{"id":"loc_only_t1","uri":"spotify:local:Indie+Band::Unreleased+Demo:185","name":"Unreleased Demo","is_local":true,"artists":[{"name":"Indie Band"}],"album":{"name":"Demos"}}}
                          ],
                          "next": null,
                          "total": 3
                        }
                        """.trimIndent(),
                    )

                method == "GET" && path == "/v1/playlists/t2_id" ->
                    jsonResp(200, """{"name":"Tier 2 Live","snapshot_id":"snap_t2"}""")

                method == "GET" && path == "/v1/playlists/t2_id/items" ->
                    jsonResp(
                        200,
                        """
                        {
                          "items": [
                            {"item":{"id":"sp_2","uri":"spotify:track:sp_2","name":"Song Two","is_local":false,"artists":[{"name":"Artist B"}],"album":{"name":"Alb B"}}}
                          ],
                          "next": null,
                          "total": 1
                        }
                        """.trimIndent(),
                    )

                method == "GET" && path == "/v1/playlists/t3_id" ->
                    jsonResp(200, """{"name":"Tier 3 Live","snapshot_id":"snap_t3"}""")

                method == "GET" && path == "/v1/playlists/t3_id/items" ->
                    jsonResp(
                        200,
                        """
                        {
                          "items": [
                            {"item":{"id":"sp_3","uri":"spotify:track:sp_3","name":"Song Three","is_local":false,"artists":[{"name":"Artist C"}],"album":{"name":"Alb C"}}}
                          ],
                          "next": null,
                          "total": 1
                        }
                        """.trimIndent(),
                    )

                method == "POST" && path == "/v1/me/playlists" -> {
                    createCalls += 1
                    createdBodies.add(bodyStr)
                    if (createCalls == 1) {
                        jsonResp(201, """{"id":"created_cum_12","name":"Cumulative 1-2","snapshot_id":"snap_c12_0"}""")
                    } else {
                        // Trigger fallback to /v1/users/{id}/playlists for second creation
                        jsonResp(404, """{"error":{"status":404,"message":"Not found"}}""")
                    }
                }

                method == "POST" && path == "/v1/users/user_test_42/playlists" -> {
                    createdBodies.add(bodyStr)
                    jsonResp(201, """{"id":"created_cum_13","name":"Cumulative 1-3","snapshot_id":"snap_c13_0"}""")
                }

                method == "POST" && path.endsWith("/items") -> {
                    val pid = path.removePrefix("/v1/playlists/").removeSuffix("/items")
                    addedByPlaylist.getOrPut(pid) { mutableListOf() }.add(bodyStr)
                    jsonResp(201, """{"snapshot_id":"snap_${pid}_added"}""")
                }

                method == "DELETE" && path.endsWith("/items") -> {
                    val pid = path.removePrefix("/v1/playlists/").removeSuffix("/items")
                    removedByPlaylist.getOrPut(pid) { mutableListOf() }.add(bodyStr)
                    jsonResp(200, """{"snapshot_id":"snap_${pid}_removed"}""")
                }

                else -> error("Unexpected HTTP request in test: $method $path")
            }
        }

        val okHttp = OkHttpClient.Builder().addInterceptor(interceptor).build()
        val apiClient = SpotifyApiClient(okHttp, moshi)
        val engine = CumulativeSyncEngine(
            apiClient = apiClient,
            cacheStore = cacheStore,
            snapshotCache = snapshotCache,
            mockDataProvider = mockProvider,
            settingsStore = settingsStore,
        )

        val initialConfig = PlaylistConfig(
            tier1Id = "t1_id",
            tier2Id = "t2_id",
            tier3Id = "t3_id",
            cumulative12Id = "",
            cumulative13Id = "",
        )
        settingsStore.updatePlaylistConfig(initialConfig)

        val report = engine.autoPopulate(
            accessToken = "fake_token",
            settings = AppSettings(
                tierCount = 3,
                playlistConfig = initialConfig,
                mockDevModeEnabled = false,
            ),
        )

        // Both missing cumulative playlists were created & saved to AppSettingsStore
        assertEquals(2, report.createdCount)
        assertFalse(report.hasErrors)
        assertEquals("created_cum_12", report.updatedPlaylistConfig.cumulative12Id)
        assertEquals("created_cum_13", report.updatedPlaylistConfig.cumulative13Id)

        val persisted = settingsStore.current().playlistConfig
        assertEquals("created_cum_12", persisted.cumulative12Id)
        assertEquals("created_cum_13", persisted.cumulative13Id)

        // Non-local tracks added to created playlists (sp_1 + sp_2 to Cum 1-2; sp_1 + sp_2 + sp_3 to Cum 1-3)
        val cum12Item = report.items.first { it.role == PlaylistRole.CUMULATIVE_12 }
        val cum13Item = report.items.first { it.role == PlaylistRole.CUMULATIVE_13 }
        assertTrue(cum12Item.wasCreated)
        assertEquals(2, cum12Item.addedCount)
        assertEquals(0, cum12Item.removedCount)
        assertTrue(cum13Item.wasCreated)
        assertEquals(3, cum13Item.addedCount)
        assertEquals(0, cum13Item.removedCount)

        // Verify local mirror ("Song One" local) was IGNORED, while standalone local ("Unreleased Demo") IS reported!
        assertEquals(1, cum12Item.localFilesToAdd.size)
        assertEquals("Unreleased Demo", cum12Item.localFilesToAdd.first().track.name)
        assertEquals(CumulativeLocalActionType.ADD_MANUALLY, cum12Item.localFilesToAdd.first().actionType)
        assertEquals(1, cum13Item.localFilesToAdd.size)
        assertEquals("Unreleased Demo", cum13Item.localFilesToAdd.first().track.name)

        // Verify local URIs were NEVER sent to Spotify add endpoint
        val cum12Payloads = addedByPlaylist["created_cum_12"].orEmpty().joinToString(" ")
        assertTrue(cum12Payloads.contains("spotify:track:sp_1"))
        assertTrue(cum12Payloads.contains("spotify:track:sp_2"))
        assertFalse(cum12Payloads.contains("spotify:local:"))

        // Plain-text report includes both created status and manual local files section
        val text = report.buildPlainTextReport()
        assertTrue(text.contains("Local Files Requiring Manual Action"))
        assertTrue(text.contains("Unreleased Demo"))
    }

    @Test
    fun `computeReconcileDiff adds missing, removes extra, ignores local mirrors, and reports standalone local adds and removals`() {
        val sp1 = track("sp1", "Alpha", "Band One")
        val sp2 = track("sp2", "Beta", "Band Two")
        val spExtra = track("sp_extra", "Stale Track", "Old Band")
        val locMirror = localTrack("loc_m", "Alpha", "Band One") // mirrors sp1 -> must be ignored!
        val locAdd = localTrack("loc_add", "Basement Tape", "Solo Act")
        val locRemove = localTrack("loc_rem", "Orphan Local", "Ghost Artist")

        val sourceKeys = com.example.domain.VersionDuplicateDetector.collectNonLocalMirrorKeys(listOf(sp1, sp2))
        val targetEntries = CumulativeSyncEngine.buildOrderedSourceTruth(
            sources = listOf(
                "Tier 1" to listOf(sp1, locMirror, locAdd),
                "Tier 2" to listOf(sp2),
            ),
            nonLocalMirrorKeys = sourceKeys,
        )

        val diff = CumulativeSyncEngine.computeReconcileDiff(
            role = PlaylistRole.CUMULATIVE_12,
            playlistLabel = "Cumulative 1-2",
            playlistId = "cum12",
            targetEntries = targetEntries,
            currentTracks = listOf(sp1, spExtra, locRemove),
            sourceNonLocalMirrorKeys = sourceKeys,
        )

        assertEquals(listOf("sp2"), diff.tracksToAdd.map { it.id })
        assertEquals(listOf("sp_extra"), diff.tracksToRemove.map { it.id })
        assertEquals(listOf("Basement Tape"), diff.localFilesToAdd.map { it.track.name })
        assertEquals("Tier 1", diff.localFilesToAdd.first().sourceTierLabel)
        assertEquals(listOf("Orphan Local"), diff.localFilesToRemove.map { it.track.name })
        assertEquals(CumulativeLocalActionType.REMOVE_MANUALLY, diff.localFilesToRemove.first().actionType)
    }

    @Test
    fun `mock dev mode works out of the box with empty fresh-install defaults for audit and cumulative auto-populate`() = runBlocking {
        val okHttp = OkHttpClient.Builder().build()
        val apiClient = SpotifyApiClient(okHttp, moshi)
        val auditor = PlaylistAuditor(apiClient, cacheStore, snapshotCache, mockProvider)

        // Fresh install defaults (all blank IDs) still run Mock Audit cleanly
        val auditOutcome = auditor.runAudit(
            accessToken = null,
            config = PlaylistConfig(),
            tierCount = 3,
            cacheModeEnabled = false,
            mockDevModeEnabled = true,
            onProgress = {},
        )
        val auditResult = requireNotNull(auditOutcome.result)
        assertTrue(auditResult.manifest.isNotEmpty())
        assertTrue(auditResult.completeness.allActiveTiersComplete)

        // Auto-Populate in Mock Dev Mode creates missing cumulative playlists & saves generated IDs to Settings
        val cumEngine = CumulativeSyncEngine(apiClient, cacheStore, snapshotCache, mockProvider, settingsStore)
        settingsStore.updatePlaylistConfig(PlaylistConfig())
        val report = cumEngine.autoPopulate(
            accessToken = null,
            settings = AppSettings(
                tierCount = 3,
                playlistConfig = PlaylistConfig(),
                mockDevModeEnabled = true,
            ),
        )
        assertTrue(report.usedMockData)
        assertEquals(2, report.createdCount)
        assertTrue(report.updatedPlaylistConfig.cumulative12Id.isNotBlank())
        assertTrue(report.updatedPlaylistConfig.cumulative13Id.isNotBlank())
        assertTrue(report.totalAdded > 0)
        assertEquals(report.updatedPlaylistConfig.cumulative12Id, settingsStore.current().playlistConfig.cumulative12Id)
        assertEquals(report.updatedPlaylistConfig.cumulative13Id, settingsStore.current().playlistConfig.cumulative13Id)
    }

    private fun track(id: String, name: String, artist: String): NormalizedTrack = NormalizedTrack(
        id = id,
        name = name,
        artists = artist,
        artistNames = listOf(artist),
        albumName = "Album $name",
        uri = "spotify:track:$id",
        isLocal = false,
    )

    private fun localTrack(id: String, name: String, artist: String): NormalizedTrack = NormalizedTrack(
        id = id,
        name = name,
        artists = artist,
        artistNames = listOf(artist),
        albumName = "Local Album",
        uri = "spotify:local:${artist.replace(' ', '+')}::${name.replace(' ', '+')}:200",
        isLocal = true,
    )
}
