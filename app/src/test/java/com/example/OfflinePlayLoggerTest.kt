package com.example

import com.example.data.db.PlayEventEntity
import com.example.data.db.TrackEloEntity
import com.example.domain.ListeningHistorySyncer
import com.example.domain.OfflinePlayMatcher
import com.example.domain.PlaybackMetadata
import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OfflinePlayLoggerTest {

    private fun track(
        id: String,
        title: String,
        artist: String,
        album: String? = null,
        elo: Double = 1500.0,
        matches: Int = 0,
    ) = TrackEloEntity(
        trackId = id,
        title = title,
        artist = artist,
        uri = "spotify:track:$id",
        currentTier = 2,
        elo = elo,
        ratingDeviation = 120.0,
        baseElo = elo,
        matchCount = matches,
        albumName = album,
        updatedAt = 1_750_000_000_000L,
    )

    @Test
    fun `matchTrack prefers exact Spotify URI id, then Unicode-safe title, artist, and album disambiguation`() {
        val catalog = listOf(
            track("1111111111111111111111", "Gloria", "G.E.M.", album = "City Zoo", matches = 3),
            track("2222222222222222222222", "摩天動物園", "G.E.M.", album = "City Zoo", matches = 8),
            track("3333333333333333333333", "Track A (2011 Remaster)", "Daft Punk", album = "Discovery", matches = 2),
            track("4444444444444444444444", "Track A", "Daft Punk", album = "Alive 2007", matches = 5),
            track("5555555555555555555555", "My Song", "Tyler, The Creator, Frank Ocean", album = "Flower Boy", matches = 1),
        )

        val byId = OfflinePlayMatcher.matchTrack(
            PlaybackMetadata(
                rawId = "spotify:track:1111111111111111111111",
                title = "Different Display Title",
                artist = "Unknown",
            ),
            catalog,
        )
        assertEquals("1111111111111111111111", byId?.trackId)

        val byCjk = OfflinePlayMatcher.matchTrack(
            PlaybackMetadata(
                rawId = null,
                title = "摩天動物園",
                artist = "G.E.M.",
            ),
            catalog,
        )
        assertEquals("2222222222222222222222", byCjk?.trackId)

        val byAlbum = OfflinePlayMatcher.matchTrack(
            PlaybackMetadata(
                rawId = "spotify:local:Daft+Punk:Discovery:Track+A:210",
                title = "Track A",
                artist = "Daft Punk",
                album = "Discovery (Deluxe Edition)",
            ),
            catalog,
        )
        assertEquals("3333333333333333333333", byAlbum?.trackId)

        val commaArtist = OfflinePlayMatcher.matchTrack(
            PlaybackMetadata(
                title = "My Song",
                artist = "Tyler, The Creator",
            ),
            catalog,
        )
        assertEquals("5555555555555555555555", commaArtist?.trackId)

        assertNull(
            OfflinePlayMatcher.matchTrack(
                PlaybackMetadata(title = "Not In Library", artist = "Nobody"),
                catalog,
            ),
        )
    }

    @Test
    fun `playbackSessionTracker enforces threshold, short-track 50pct rule, pause-resume, and finalizes end timestamp for Spotify dedup`() {
        val tracker = OfflinePlayMatcher.PlaybackSessionTracker()
        val t0 = 1_750_000_000_000L

        val songA = PlaybackMetadata(
            rawId = "spotify:track:AAAAAAAAAAAAAAAAAAAAAA",
            title = "Song A",
            artist = "Artist A",
            durationMs = 210_000L, // 3m30s song
        )
        val songShort = PlaybackMetadata(
            rawId = "spotify:track:BBBBBBBBBBBBBBBBBBBBBB",
            title = "Interlude",
            artist = "Artist B",
            durationMs = 40_000L, // 50% threshold = 20s
        )

        // Skip after 12s -> NOT logged
        assertNull(tracker.onMetadataChanged(songA, t0).qualifiedPlay)
        assertNull(tracker.onPlaybackStateChanged(playing = true, positionMs = 0L, eventAtMs = t0).qualifiedPlay)
        assertNull(tracker.onMetadataChanged(songShort, t0 + 12_000L).qualifiedPlay)

        // Short track played 10s, paused 30s, resumed 11s -> 21s >= 20s -> LOGGED!
        assertNull(tracker.onPlaybackStateChanged(playing = true, positionMs = 0L, eventAtMs = t0 + 12_000L).qualifiedPlay)
        assertNull(tracker.onPlaybackStateChanged(playing = false, positionMs = 10_000L, eventAtMs = t0 + 22_000L).qualifiedPlay)
        assertNull(tracker.onPlaybackStateChanged(playing = true, positionMs = 10_000L, eventAtMs = t0 + 52_000L).qualifiedPlay)
        val qualifiedShort = tracker.flushNow(t0 + 63_000L)
        assertNotNull(qualifiedShort)
        assertEquals(songShort.stableKey, qualifiedShort?.metadata?.stableKey)

        // Flushing again without restarting does NOT double-log the same spin
        assertNull(tracker.flushNow(t0 + 90_000L))

        // Seeking back to start (<10s after >10s) finalizes first spin & re-arms for repeat plays
        val restartStep = tracker.onPlaybackStateChanged(playing = true, positionMs = 0L, eventAtMs = t0 + 95_000L)
        assertEquals(t0 + 63_000L, restartStep.finalizedTimestamp?.originalPlayedAtMs)
        assertEquals(t0 + 95_000L, restartStep.finalizedTimestamp?.finishedAtMs)

        val repeatSpin = tracker.flushNow(t0 + 116_000L)
        assertNotNull(repeatSpin)
        assertEquals(songShort.stableKey, repeatSpin?.metadata?.stableKey)

        // 3m30s song qualifies at +30s, then transitions to next song at +210s -> finalized timestamp aligns with Spotify played_at!
        val songStart = t0 + 120_000L
        assertNull(tracker.onMetadataChanged(songA, songStart).qualifiedPlay)
        assertNull(tracker.onPlaybackStateChanged(playing = true, positionMs = 0L, eventAtMs = songStart).qualifiedPlay)
        val earlySave = tracker.flushNow(songStart + 30_000L)
        assertNotNull(earlySave)
        assertEquals(songStart + 30_000L, earlySave?.playedAtMs)

        val transitionStep = tracker.onMetadataChanged(songShort, songStart + 210_000L)
        assertNull(transitionStep.qualifiedPlay)
        assertNotNull(transitionStep.finalizedTimestamp)
        assertEquals(songStart + 30_000L, transitionStep.finalizedTimestamp?.originalPlayedAtMs)
        assertEquals(songStart + 210_000L, transitionStep.finalizedTimestamp?.finishedAtMs)

        // Spotify /recently-played returns played_at ~1s after track end -> cleanly inside +-45s dedup window!
        val spotifyPlayedAt = songStart + 211_000L
        assertTrue(abs(spotifyPlayedAt - transitionStep.finalizedTimestamp!!.finishedAtMs) <= ListeningHistorySyncer.DEDUP_WINDOW_MS)
    }

    @Test
    fun `groupPlaysIntoSessions preserves SOURCE_NOTIFICATION_LISTENER on offline events`() {
        val t0 = 1_750_000_000_000L
        val grouped = ListeningHistorySyncer.groupPlaysIntoSessions(
            newPlays = listOf("track_1" to t0),
            existingPendingSessions = emptyList(),
            existingEvents = emptyList(),
            source = PlayEventEntity.SOURCE_NOTIFICATION_LISTENER,
        )
        assertEquals(1, grouped.eventsToInsert.size)
        assertEquals(PlayEventEntity.SOURCE_NOTIFICATION_LISTENER, grouped.eventsToInsert.first().source)
        assertTrue(grouped.sessionsToUpsert.isNotEmpty())
    }
}
