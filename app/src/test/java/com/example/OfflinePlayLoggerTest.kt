package com.example

import com.example.data.db.PlayEventEntity
import com.example.data.db.RankingSessionEntity
import com.example.data.db.TrackEloEntity
import com.example.domain.ListeningHistorySyncer
import com.example.domain.OfflinePlayMatcher
import com.example.domain.PlaybackMetadata
import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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

    @Test
    fun `deduplicateIncomingPlays reconciles delayed Spotify API plays against NotificationListener without double counting`() {
        val t0 = 1_750_000_000_000L
        val min = 60_000L
        val existingLocal = listOf(
            // Local logger saved at +30s and missed its finish-time update (e.g., Spotify Connect / pause)
            PlayEventEntity(
                id = 42L,
                trackId = "song_1",
                playedAt = t0 + 30_000L,
                sessionId = "sess_1",
                source = PlayEventEntity.SOURCE_NOTIFICATION_LISTENER,
            ),
        )

        // Spotify API syncs 4m30s later with finish timestamp -> matched 1-to-1 & reconciled, zero new plays
        val singleSync = ListeningHistorySyncer.deduplicateIncomingPlays(
            incomingPlays = listOf("song_1" to (t0 + 5 * min)),
            incomingSource = PlayEventEntity.SOURCE_SPOTIFY_API,
            existingEvents = existingLocal,
        )
        assertTrue(singleSync.newPlays.isEmpty())
        assertEquals(1, singleSync.reconciledLocalPlays.size)
        assertEquals(42L, singleSync.reconciledLocalPlays.first().eventId)
        assertEquals(t0 + 5 * min, singleSync.reconciledLocalPlays.first().apiPlayedAtMs)

        // 1-to-1 matching: 1 local spin + 2 API spins (phone spin + laptop replay 4m later) keeps the 2nd spin
        val twoSpinsSync = ListeningHistorySyncer.deduplicateIncomingPlays(
            incomingPlays = listOf(
                "song_1" to (t0 + 3 * min),
                "song_1" to (t0 + 7 * min),
            ),
            incomingSource = PlayEventEntity.SOURCE_SPOTIFY_API,
            existingEvents = existingLocal,
        )
        assertEquals(1, twoSpinsSync.reconciledLocalPlays.size)
        assertEquals(t0 + 3 * min, twoSpinsSync.reconciledLocalPlays.first().apiPlayedAtMs)
        assertEquals(listOf("song_1" to (t0 + 7 * min)), twoSpinsSync.newPlays)

        // Same-source back-to-back API plays 3 minutes apart are NOT suppressed (> 45s),
        // while plays within 45s ARE suppressed.
        val existingApi = listOf(
            PlayEventEntity(
                id = 50L,
                trackId = "song_1",
                playedAt = t0 + 3 * min,
                sessionId = "sess_1",
                source = PlayEventEntity.SOURCE_SPOTIFY_API,
            ),
        )
        val sameSourceSync = ListeningHistorySyncer.deduplicateIncomingPlays(
            incomingPlays = listOf(
                "song_1" to (t0 + 3 * min + 20_000L), // duplicate within 45s
                "song_1" to (t0 + 6 * min), // genuine repeat 3m later
            ),
            incomingSource = PlayEventEntity.SOURCE_SPOTIFY_API,
            existingEvents = existingApi,
        )
        assertEquals(listOf("song_1" to (t0 + 6 * min)), sameSourceSync.newPlays)
        assertTrue(sameSourceSync.reconciledLocalPlays.isEmpty())

        // Reverse order: if Spotify API already synced first, a delayed local notification within 10m is dropped
        val lateLocal = ListeningHistorySyncer.deduplicateIncomingPlays(
            incomingPlays = listOf("song_1" to (t0 + 1 * min)),
            incomingSource = PlayEventEntity.SOURCE_NOTIFICATION_LISTENER,
            existingEvents = existingApi,
        )
        assertTrue(lateLocal.newPlays.isEmpty())
    }

    @Test
    fun `groupPlaysIntoSessions enforces 1-hour per-song cooldown across sessions while keeping play events`() {
        val t0 = 1_750_000_000_000L
        val min = 60_000L

        // Existing completed session already contains song_repeat at t0
        val existingEvents = listOf(
            PlayEventEntity(
                id = 1L,
                trackId = "song_repeat",
                playedAt = t0,
                sessionId = "sess_done",
                source = PlayEventEntity.SOURCE_SPOTIFY_API,
                isRanked = true,
            ),
        )

        // 25 minutes later: song_repeat is replayed alone -> logged with sessionId = null, NO new session card
        val soloRepeat = ListeningHistorySyncer.groupPlaysIntoSessions(
            newPlays = listOf("song_repeat" to (t0 + 25 * min)),
            existingPendingSessions = emptyList(),
            existingEvents = existingEvents,
            minBatchTracks = 1,
            maxBatchTracks = 20,
        )
        assertTrue(soloRepeat.sessionsToUpsert.isEmpty())
        assertEquals(1, soloRepeat.eventsToInsert.size)
        assertNull(soloRepeat.eventsToInsert.first().sessionId)

        // 30 minutes later: song_new + song_repeat arrive -> only song_new goes into the new session
        val mixedRepeat = ListeningHistorySyncer.groupPlaysIntoSessions(
            newPlays = listOf(
                "song_new" to (t0 + 30 * min),
                "song_repeat" to (t0 + 33 * min),
            ),
            existingPendingSessions = emptyList(),
            existingEvents = existingEvents,
            minBatchTracks = 1,
            maxBatchTracks = 20,
        )
        assertEquals(1, mixedRepeat.sessionsToUpsert.size)
        val createdSession = mixedRepeat.sessionsToUpsert.first()
        assertEquals(1, createdSession.trackCount)
        val newEvent = mixedRepeat.eventsToInsert.first { it.trackId == "song_new" }
        val repeatEvent = mixedRepeat.eventsToInsert.first { it.trackId == "song_repeat" }
        assertEquals(createdSession.sessionId, newEvent.sessionId)
        assertNull(repeatEvent.sessionId)

        // Existing full pending session (cap = 2) contains song_repeat at t0;
        // 20 minutes later song_repeat + song_3 arrive -> song_repeat is NOT duplicated into session 2
        val fullSession = RankingSessionEntity(
            sessionId = "sess_full",
            startedAt = t0,
            endedAt = t0 + 3 * min,
            status = RankingSessionEntity.STATUS_PENDING,
            trackCount = 2,
            comparisonsDone = 0,
        )
        val fullEvents = listOf(
            PlayEventEntity(id = 10L, trackId = "song_repeat", playedAt = t0, sessionId = "sess_full"),
            PlayEventEntity(id = 11L, trackId = "song_2", playedAt = t0 + 3 * min, sessionId = "sess_full"),
        )
        val overflowRepeat = ListeningHistorySyncer.groupPlaysIntoSessions(
            newPlays = listOf(
                "song_repeat" to (t0 + 20 * min),
                "song_3" to (t0 + 23 * min),
            ),
            existingPendingSessions = listOf(fullSession),
            existingEvents = fullEvents,
            minBatchTracks = 1,
            maxBatchTracks = 2,
        )
        assertEquals(1, overflowRepeat.sessionsToUpsert.size)
        val secondSession = overflowRepeat.sessionsToUpsert.first()
        assertFalse(secondSession.sessionId == "sess_full")
        assertEquals(1, secondSession.trackCount)
        assertNull(overflowRepeat.eventsToInsert.first { it.trackId == "song_repeat" }.sessionId)
        assertEquals(secondSession.sessionId, overflowRepeat.eventsToInsert.first { it.trackId == "song_3" }.sessionId)

        // 65 minutes later (> 1 hour): song_repeat IS eligible for a new session card again!
        val afterCooldown = ListeningHistorySyncer.groupPlaysIntoSessions(
            newPlays = listOf("song_repeat" to (t0 + 65 * min)),
            existingPendingSessions = emptyList(),
            existingEvents = existingEvents,
            minBatchTracks = 1,
            maxBatchTracks = 20,
        )
        assertEquals(1, afterCooldown.sessionsToUpsert.size)
        assertEquals(afterCooldown.sessionsToUpsert.first().sessionId, afterCooldown.eventsToInsert.first().sessionId)
    }
}
