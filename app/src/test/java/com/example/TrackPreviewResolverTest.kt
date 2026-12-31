package com.example

import com.example.data.api.TrackPreviewResolver
import com.example.data.db.TrackEloEntity
import com.example.ui.components.SnippetPlaybackState
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class TrackPreviewResolverTest {

    @Test
    fun `parseDeezerIsrcPreviewUrl returns valid https preview and rejects errors or non-https`() {
        val validJson = """
            {
              "id": 3135556,
              "title": "Harder, Better, Faster, Stronger",
              "preview": "https://cdns-preview-d.dzcdn.net/stream/c-example.mp3"
            }
        """.trimIndent()
        assertEquals(
            "https://cdns-preview-d.dzcdn.net/stream/c-example.mp3",
            TrackPreviewResolver.parseDeezerIsrcPreviewUrl(validJson),
        )

        val errorJson = """
            {
              "error": { "type": "DataException", "message": "no data", "code": 800 }
            }
        """.trimIndent()
        assertNull(TrackPreviewResolver.parseDeezerIsrcPreviewUrl(errorJson))

        val httpOnlyJson = """
            {
              "id": 123,
              "preview": "http://insecure.example.com/clip.mp3"
            }
        """.trimIndent()
        assertNull(TrackPreviewResolver.parseDeezerIsrcPreviewUrl(httpOnlyJson))

        val emptyPreviewJson = """{ "id": 123, "preview": "" }"""
        assertNull(TrackPreviewResolver.parseDeezerIsrcPreviewUrl(emptyPreviewJson))
    }

    @Test
    fun `selectBestItunesPreviewUrl matches remastered titles and prefers studio version over live variant`() {
        val json = """
            {
              "resultCount": 2,
              "results": [
                {
                  "trackName": "Dreams (Live at The Forum)",
                  "artistName": "Fleetwood Mac",
                  "collectionName": "Live",
                  "trackTimeMillis": 280000,
                  "previewUrl": "https://audio-ssl.itunes.apple.com/live.m4a"
                },
                {
                  "trackName": "Dreams (2004 Remaster)",
                  "artistName": "Fleetwood Mac",
                  "collectionName": "Rumours",
                  "trackTimeMillis": 257800,
                  "previewUrl": "https://audio-ssl.itunes.apple.com/studio.m4a"
                }
              ]
            }
        """.trimIndent()

        val selected = TrackPreviewResolver.selectBestItunesPreviewUrl(
            json = json,
            targetTitle = "Dreams - 2004 Remaster",
            targetArtist = "Fleetwood Mac",
            targetAlbum = "Rumours",
            targetDurationMs = 257800L,
        )
        assertEquals("https://audio-ssl.itunes.apple.com/studio.m4a", selected)
    }

    @Test
    fun `selectBestItunesPreviewUrl rejects unrelated artist or title`() {
        val json = """
            {
              "resultCount": 1,
              "results": [
                {
                  "trackName": "Completely Different Song",
                  "artistName": "Other Band",
                  "collectionName": "Other Album",
                  "trackTimeMillis": 200000,
                  "previewUrl": "https://audio-ssl.itunes.apple.com/wrong.m4a"
                }
              ]
            }
        """.trimIndent()

        val selected = TrackPreviewResolver.selectBestItunesPreviewUrl(
            json = json,
            targetTitle = "Nights",
            targetArtist = "Frank Ocean",
            targetAlbum = "Blonde",
            targetDurationMs = 307000L,
        )
        assertNull(selected)
    }

    @Test
    fun `selectBestDeezerSearchPreviewUrl returns confident match and ignores wrong artist`() {
        val json = """
            {
              "data": [
                {
                  "title": "Nights",
                  "duration": 210,
                  "preview": "https://cdns-preview-1.dzcdn.net/wrong-artist.mp3",
                  "artist": { "name": "Cover Tribute" },
                  "album": { "title": "Piano Covers" }
                },
                {
                  "title": "Nights",
                  "duration": 307,
                  "preview": "https://cdns-preview-2.dzcdn.net/frank-nights.mp3",
                  "artist": { "name": "Frank Ocean" },
                  "album": { "title": "Blonde" }
                }
              ]
            }
        """.trimIndent()

        val selected = TrackPreviewResolver.selectBestDeezerSearchPreviewUrl(
            json = json,
            targetTitle = "Nights",
            targetArtist = "Frank Ocean",
            targetDurationMs = 307_000L,
        )
        assertEquals("https://cdns-preview-2.dzcdn.net/frank-nights.mp3", selected)
    }

    @Test
    fun `isLocalTrack detects spotify local uris and local ids`() {
        val resolver = TrackPreviewResolver(OkHttpClient())

        val normalTrack = sampleTrack(id = "4uLU6hMCjMI75M1A2tKUQC", uri = "spotify:track:4uLU6hMCjMI75M1A2tKUQC")
        val localUriTrack = sampleTrack(id = "abc", uri = "spotify:local:Artist:Album:Title:180")
        val localIdTrack = sampleTrack(id = "local:my_demo_1", uri = "spotify:track:abc")

        assertFalse(resolver.isLocalTrack(normalTrack))
        assertTrue(resolver.isLocalTrack(localUriTrack))
        assertTrue(resolver.isLocalTrack(localIdTrack))
    }

    @Test
    fun `SnippetPlaybackState helpers scope status strictly to matching trackId`() {
        val state = SnippetPlaybackState(
            activeTrackId = "track_a",
            isLoading = false,
            isPlaying = true,
            progress = 0.42f,
            readyTrackIds = setOf("track_a"),
            unavailableTrackIds = setOf("track_c"),
        )

        assertTrue(state.isTrackPlaying("track_a"))
        assertFalse(state.isTrackPlaying("track_b"))
        assertEquals(0.42f, state.progressFor("track_a"), 0.0001f)
        assertEquals(0f, state.progressFor("track_b"), 0.0001f)
        assertTrue(state.isTrackUnavailable("track_c"))
        assertFalse(state.isTrackUnavailable("track_a"))
    }

    private fun sampleTrack(id: String, uri: String) = TrackEloEntity(
        trackId = id,
        uri = uri,
        title = "Sample Track",
        artist = "Sample Artist",
        currentTier = 1,
        baseElo = 1600.0,
        elo = 1600.0,
        ratingDeviation = 120.0,
        matchCount = 5,
        updatedAt = 0L,
    )
}
