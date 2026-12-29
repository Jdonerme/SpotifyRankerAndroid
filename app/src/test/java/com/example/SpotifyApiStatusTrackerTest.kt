package com.example

import com.example.data.api.NormalizedTrack
import com.example.data.api.SpotifyApiClient
import com.example.data.api.SpotifyApiException
import com.example.data.api.SpotifyApiIssue
import com.example.data.api.SpotifyApiStatusTracker
import com.example.data.api.SpotifyEndpointGroup
import com.example.data.api.SpotifyRateLimitException
import com.squareup.moshi.Moshi
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SpotifyApiStatusTrackerTest {

    private val moshi = Moshi.Builder().build()
    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()

    private fun buildClient(
        tracker: SpotifyApiStatusTracker,
        callCount: AtomicInteger,
        responder: (Request) -> Response,
    ): SpotifyApiClient {
        val okHttp = OkHttpClient.Builder()
            .addInterceptor(
                Interceptor { chain ->
                    callCount.incrementAndGet()
                    responder(chain.request())
                },
            )
            .build()
        return SpotifyApiClient(
            okHttpClient = okHttp,
            moshi = moshi,
            statusTracker = tracker,
        )
    }

    private fun jsonResponse(
        request: Request,
        code: Int,
        body: String = "{}",
        retryAfter: String? = null,
    ): Response {
        val builder = Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message(if (code in 200..299) "OK" else "Error")
            .body(body.toResponseBody(jsonMediaType))
        if (retryAfter != null) {
            builder.header("Retry-After", retryAfter)
        }
        return builder.build()
    }

    @Test
    fun rateLimitOnPlaylistsPausesOnlyPlaylistsWhileOtherEndpointsKeepWorking() = runBlocking {
        val fakeNow = AtomicLong(1_700_000_000_000L)
        val tracker = SpotifyApiStatusTracker(prefs = null, nowProvider = { fakeNow.get() })
        val httpCalls = AtomicInteger(0)
        var playlistShould429 = true

        val client = buildClient(tracker, httpCalls) { req ->
            when {
                req.url.encodedPath.contains("/playlists/") && playlistShould429 -> jsonResponse(
                    request = req,
                    code = 429,
                    body = """{"error":{"status":429,"reason":"QUOTA_EXCEEDED","message":"Quota exceeded"}}""",
                    retryAfter = "120",
                )
                req.url.encodedPath.contains("/playlists/") -> jsonResponse(
                    request = req,
                    code = 200,
                    body = """{"items":[],"total":0,"next":null}""",
                )
                req.url.encodedPath.contains("/me/player/recently-played") -> jsonResponse(
                    request = req,
                    code = 200,
                    body = """{"items":[]}""",
                )
                else -> jsonResponse(request = req, code = 200, body = """{"tracks":{"items":[]}}""")
            }
        }

        // 1. Playlists hits 429 QUOTA_EXCEEDED
        val firstErr = runCatching {
            client.fetchAllPlaylistTracks(accessToken = "tok", playlistId = "pl_1")
        }.exceptionOrNull()
        assertTrue(firstErr is SpotifyRateLimitException)
        assertEquals(1, httpCalls.get())
        assertTrue(tracker.state.value.endpointIssues[SpotifyEndpointGroup.PLAYLISTS] is SpotifyApiIssue.RateLimited)
        assertFalse(SpotifyEndpointGroup.PLAYLISTS in tracker.state.value.workingCoreGroups)
        assertTrue(SpotifyEndpointGroup.RECENTLY_PLAYED in tracker.state.value.workingCoreGroups)
        assertTrue(SpotifyEndpointGroup.SEARCH in tracker.state.value.workingCoreGroups)

        // 2. Retrying Playlists during cooldown is paused locally (0 extra HTTP calls)
        tracker.dismissOrCollapse()
        assertTrue(tracker.state.value.isCollapsed)
        val blockedPlaylistErr = runCatching {
            client.fetchAllPlaylistTracks(accessToken = "tok", playlistId = "pl_2")
        }.exceptionOrNull()
        assertTrue(blockedPlaylistErr is SpotifyRateLimitException)
        assertEquals("Same endpoint should be paused during cooldown", 1, httpCalls.get())
        assertFalse("Blocked retry should re-expand collapsed status banner", tracker.state.value.isCollapsed)

        // 3. OTHER endpoints (Recently Played & Search) MUST still work normally!
        val recent = client.fetchRecentlyPlayed(accessToken = "tok")
        assertTrue(recent.items.isEmpty())
        val search = client.searchTracks(accessToken = "tok", query = "test")
        assertTrue(search.isEmpty())
        assertEquals("Unaffected endpoints must still hit network", 3, httpCalls.get())
        // Playlists stays paused until its own cooldown expires
        assertTrue(tracker.state.value.endpointIssues[SpotifyEndpointGroup.PLAYLISTS] is SpotifyApiIssue.RateLimited)

        // 4. Advance clock past 120s -> Playlists unblocks and succeeds
        playlistShould429 = false
        fakeNow.addAndGet(121_000L)
        val plPage = client.fetchAllPlaylistTracks(accessToken = "tok", playlistId = "pl_1")
        assertTrue(plPage.tracks.isEmpty())
        assertEquals(4, httpCalls.get())
        assertFalse(tracker.state.value.hasAnyIssue)
    }

    @Test
    fun multiplePausedEndpointsTrackAndOverrideIndependently() = runBlocking {
        val fakeNow = AtomicLong(1_700_000_000_000L)
        val tracker = SpotifyApiStatusTracker(prefs = null, nowProvider = { fakeNow.get() })
        val httpCalls = AtomicInteger(0)
        var searchShould429 = true

        val client = buildClient(tracker, httpCalls) { req ->
            when {
                req.url.encodedPath.contains("/playlists/") -> jsonResponse(
                    request = req,
                    code = 429,
                    body = """{"error":{"status":429,"message":"Too many requests"}}""",
                    retryAfter = "600",
                )
                req.url.encodedPath.contains("/search") && searchShould429 -> jsonResponse(
                    request = req,
                    code = 429,
                    body = """{"error":{"status":429,"message":"Too many requests"}}""",
                    retryAfter = "300",
                )
                else -> jsonResponse(request = req, code = 200, body = """{"tracks":{"items":[]}}""")
            }
        }

        // Both Playlists and Search hit long 429s
        assertTrue(runCatching { client.fetchAllPlaylistTracks("tok", "pl_1") }.isFailure)
        assertTrue(runCatching { client.searchTracks("tok", "hello") }.isFailure)
        assertEquals(2, httpCalls.get())
        assertEquals(2, tracker.state.value.activeRateLimits.size)
        assertEquals(
            listOf(SpotifyEndpointGroup.RECENTLY_PLAYED, SpotifyEndpointGroup.LIKED_SONGS, SpotifyEndpointGroup.CATALOG),
            tracker.state.value.workingCoreGroups,
        )

        // User taps "Try Now" on Search ONLY -> Search works, Playlists remains paused
        searchShould429 = false
        tracker.clearRateLimitOverride(SpotifyEndpointGroup.SEARCH)
        assertEquals(1, tracker.state.value.activeRateLimits.size)
        assertTrue(SpotifyEndpointGroup.SEARCH in tracker.state.value.workingCoreGroups)
        assertFalse(SpotifyEndpointGroup.PLAYLISTS in tracker.state.value.workingCoreGroups)

        val searchRes = client.searchTracks("tok", "hello")
        assertTrue(searchRes.isEmpty())
        assertEquals(3, httpCalls.get())

        // Playlists still paused with 0 extra calls
        assertTrue(runCatching { client.fetchAllPlaylistTracks("tok", "pl_1") }.isFailure)
        assertEquals(3, httpCalls.get())
    }

    @Test
    fun writeAccessDenied403IsScopedToItsEndpointGroupUntilReconnected() = runBlocking {
        val fakeNow = AtomicLong(1_700_000_000_000L)
        val tracker = SpotifyApiStatusTracker(prefs = null, nowProvider = { fakeNow.get() })
        val httpCalls = AtomicInteger(0)
        val client = buildClient(tracker, httpCalls) { req ->
            if (req.url.encodedPath.contains("/playlists/") && req.method == "POST") {
                jsonResponse(request = req, code = 403, body = """{"error":{"status":403,"message":"Insufficient client scope"}}""")
            } else {
                jsonResponse(request = req, code = 200, body = """{"items":[]}""")
            }
        }

        val sampleTrack = NormalizedTrack(
            id = "t1",
            name = "Test Song",
            artists = "Test Artist",
            uri = "spotify:track:t1",
        )

        // Playlists write hits 403
        val writeErr = runCatching { client.addTrackToPlaylist("tok", "pl_1", sampleTrack) }.exceptionOrNull()
        assertTrue(writeErr is SpotifyApiException && writeErr.status == 403)
        assertEquals(1, httpCalls.get())

        // Another Playlists write is blocked locally
        val writeErr2 = runCatching { client.addTrackToPlaylist("tok", "pl_2", sampleTrack) }.exceptionOrNull()
        assertTrue(writeErr2 is SpotifyApiException && writeErr2.status == 403)
        assertEquals(1, httpCalls.get())

        // Liked Songs write & Recently Played read STILL WORK!
        client.addTrackToLikedSongs("tok", sampleTrack)
        val recent = client.fetchRecentlyPlayed("tok")
        assertTrue(recent.items.isEmpty())
        assertEquals(3, httpCalls.get())
        assertTrue(tracker.state.value.endpointIssues[SpotifyEndpointGroup.PLAYLISTS] is SpotifyApiIssue.AccessDenied)

        // Reconnect clears it
        tracker.clearAuthIssues()
        assertFalse(tracker.state.value.hasAnyIssue)
    }

    @Test
    fun nonBlocking502OnSearchClearsOnlyWhenSearchSucceedsOrIsDismissed() = runBlocking {
        val fakeNow = AtomicLong(1_700_000_000_000L)
        val tracker = SpotifyApiStatusTracker(prefs = null, nowProvider = { fakeNow.get() })
        val httpCalls = AtomicInteger(0)
        var searchFails = true

        val client = buildClient(tracker, httpCalls) { req ->
            if (req.url.encodedPath.contains("/search") && searchFails) {
                jsonResponse(request = req, code = 502, body = """{"error":{"status":502,"message":"Bad Gateway"}}""")
            } else {
                jsonResponse(request = req, code = 200, body = """{"items":[],"tracks":{"items":[]}}""")
            }
        }

        // Search returns 502
        val err = runCatching { client.searchTracks("tok", "query") }.exceptionOrNull()
        assertTrue(err is SpotifyApiException && err.status == 502)
        val endpointIssue = tracker.state.value.endpointIssues[SpotifyEndpointGroup.SEARCH] as? SpotifyApiIssue.EndpointError
        assertTrue(endpointIssue != null && endpointIssue.status == 502)

        // Recently Played succeeds, leaving Search's HTTP 502 status visible until Search recovers or is dismissed
        client.fetchRecentlyPlayed("tok")
        assertTrue(tracker.state.value.endpointIssues[SpotifyEndpointGroup.SEARCH] is SpotifyApiIssue.EndpointError)

        // Search succeeds -> clears Search's error automatically
        searchFails = false
        client.searchTracks("tok", "query")
        assertNull(tracker.state.value.endpointIssues[SpotifyEndpointGroup.SEARCH])
        assertFalse(tracker.state.value.hasAnyIssue)
    }

    @Test
    fun playlistItems404FallbackToTracksDoesNotFlashError() = runBlocking {
        val fakeNow = AtomicLong(1_700_000_000_000L)
        val tracker = SpotifyApiStatusTracker(prefs = null, nowProvider = { fakeNow.get() })
        val httpCalls = AtomicInteger(0)
        val client = buildClient(tracker, httpCalls) { req ->
            if (req.url.encodedPath.endsWith("/items")) {
                jsonResponse(request = req, code = 404, body = """{"error":{"status":404,"message":"Not found"}}""")
            } else {
                jsonResponse(request = req, code = 200, body = """{"items":[],"total":0,"next":null}""")
            }
        }

        val page = client.fetchAllPlaylistTracks(accessToken = "tok", playlistId = "legacy_pl")
        assertTrue(page.tracks.isEmpty())
        assertEquals(2, httpCalls.get())
        assertFalse(tracker.state.value.hasAnyIssue)
    }
}
