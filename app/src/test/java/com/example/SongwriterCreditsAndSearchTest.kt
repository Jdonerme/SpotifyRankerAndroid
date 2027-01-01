package com.example

import com.example.data.db.FavoriteEntityElo
import com.example.data.db.FavoriteEntityType
import com.example.data.db.TrackEloEntity
import com.example.data.store.Phase3TuningConfig
import com.example.domain.EntityStatsHistoryBuilder
import com.example.domain.SongwriterMetadataResolver
import com.example.domain.StatsAnalyticsEngine
import com.example.domain.TrackSearchQuery
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class SongwriterCreditsAndSearchTest {

    private fun makeTrack(
        id: String,
        title: String,
        artist: String,
        album: String? = null,
        elo: Double = 1500.0,
        genres: List<String> = emptyList(),
        writers: List<String> = emptyList(),
        producers: List<String> = emptyList(),
        releaseYear: Int? = null,
    ): TrackEloEntity = TrackEloEntity(
        trackId = id,
        uri = "spotify:track:$id",
        title = title,
        artist = artist,
        albumName = album,
        currentTier = 1,
        elo = elo,
        baseElo = 1400.0,
        updatedAt = 1_000L,
        genresSerialized = TrackEloEntity.encodeGenres(genres),
        songwritersSerialized = TrackEloEntity.encodeCredits(writers),
        producersSerialized = TrackEloEntity.encodeCredits(producers),
        creditsEnrichedAt = if (writers.isNotEmpty() || producers.isNotEmpty()) 2_000L else null,
        releaseYear = releaseYear,
    )

    @Test
    fun parseIsrcCreditsJson_extractsWorkWritersAndRecordingProducers() {
        val payload = """
            {
              "isrc": "USUG11904206",
              "recordings": [
                {
                  "id": "rec-1",
                  "title": "Blinding Lights",
                  "relations": [
                    {
                      "type": "producer",
                      "target-type": "artist",
                      "artist": { "name": "Max Martin" }
                    },
                    {
                      "type": "co-producer",
                      "target-type": "artist",
                      "artist": { "name": "Oscar Holter" }
                    },
                    {
                      "type": "vocal",
                      "target-type": "artist",
                      "artist": { "name": "The Weeknd" }
                    },
                    {
                      "type": "performance",
                      "target-type": "work",
                      "work": {
                        "id": "work-1",
                        "title": "Blinding Lights",
                        "relations": [
                          {
                            "type": "writer",
                            "target-type": "artist",
                            "artist": { "name": "Max Martin" }
                          },
                          {
                            "type": "composer",
                            "target-type": "artist",
                            "artist": { "name": "Abel Tesfaye" }
                          },
                          {
                            "type": "lyricist",
                            "target-type": "artist",
                            "artist": { "name": "Ahmad Balshe" }
                          },
                          {
                            "type": "writer",
                            "target-type": "artist",
                            "artist": { "name": "[unknown]" }
                          }
                        ]
                      }
                    }
                  ]
                }
              ]
            }
        """.trimIndent()

        val credits = SongwriterMetadataResolver.parseIsrcCreditsJson(payload, expectedTitle = "Blinding Lights")
        assertEquals(listOf("Max Martin", "Abel Tesfaye", "Ahmad Balshe"), credits.songwriters)
        assertEquals(listOf("Max Martin", "Oscar Holter"), credits.producers)
    }

    @Test
    fun parseReleaseCreditsJson_hydratesMultipleAlbumTracksAndMatchesParentheticalTitles() {
        val payload = """
            {
              "id": "rel-1",
              "title": "GUTS",
              "media": [
                {
                  "tracks": [
                    {
                      "title": "vampire",
                      "recording": {
                        "title": "vampire",
                        "relations": [
                          {
                            "type": "producer",
                            "target-type": "artist",
                            "artist": { "name": "Dan Nigro" }
                          },
                          {
                            "type": "performance",
                            "target-type": "work",
                            "work": {
                              "relations": [
                                { "type": "writer", "target-type": "artist", "artist": { "name": "Olivia Rodrigo" } },
                                { "type": "writer", "target-type": "artist", "artist": { "name": "Dan Nigro" } }
                              ]
                            }
                          }
                        ]
                      }
                    },
                    {
                      "title": "bad idea right?",
                      "recording": {
                        "title": "bad idea right?",
                        "relations": [
                          {
                            "type": "producer",
                            "target-type": "artist",
                            "artist": { "name": "Dan Nigro" }
                          },
                          {
                            "type": "performance",
                            "target-type": "work",
                            "work": {
                              "relations": [
                                { "type": "writer", "target-type": "artist", "artist": { "name": "Dan Nigro" } }
                              ]
                            }
                          }
                        ]
                      }
                    }
                  ]
                }
              ]
            }
        """.trimIndent()

        val map = SongwriterMetadataResolver.parseReleaseCreditsJson(payload)
        val track = makeTrack(id = "t1", title = "vampire (Explicit)", artist = "Olivia Rodrigo")
        val hit = SongwriterMetadataResolver.matchTrackInReleaseMap(track, map)
        assertNotNull(hit)
        assertTrue("Dan Nigro" in hit!!.songwriters)
        assertTrue("Dan Nigro" in hit.producers)
    }

    @Test
    fun statsAnalytics_behindTheScenesSurfacesNonPerformingSongwritersAcrossArtists() {
        val tracks = listOf(
            makeTrack(
                id = "t1",
                title = "Style",
                artist = "Taylor Swift",
                elo = 1720.0,
                writers = listOf("Taylor Swift", "Max Martin", "Shellback"),
                producers = listOf("Max Martin", "Shellback"),
            ),
            makeTrack(
                id = "t2",
                title = "Blinding Lights",
                artist = "The Weeknd",
                elo = 1700.0,
                writers = listOf("Max Martin", "The Weeknd"),
                producers = listOf("Max Martin"),
            ),
            makeTrack(
                id = "t3",
                title = "Into You",
                artist = "Ariana Grande",
                elo = 1690.0,
                writers = listOf("Max Martin", "Ariana Grande"),
                producers = listOf("Max Martin"),
            ),
            makeTrack(
                id = "t4",
                title = "Good Luck, Babe!",
                artist = "Chappell Roan",
                elo = 1740.0,
                writers = listOf("Chappell Roan", "Dan Nigro"),
                producers = listOf("Dan Nigro"),
            ),
            makeTrack(
                id = "t5",
                title = "vampire",
                artist = "Olivia Rodrigo",
                elo = 1710.0,
                writers = listOf("Olivia Rodrigo", "Dan Nigro"),
                producers = listOf("Dan Nigro"),
            ),
            makeTrack(
                id = "t6",
                title = "All Too Well",
                artist = "Taylor Swift",
                elo = 1780.0,
                writers = listOf("Taylor Swift", "Liz Rose"),
            ),
            makeTrack(
                id = "t7",
                title = "Cruel Summer",
                artist = "Taylor Swift",
                elo = 1760.0,
                writers = listOf("Taylor Swift", "Jack Antonoff"),
                producers = listOf("Jack Antonoff"),
            ),
        )

        val snapshot = StatsAnalyticsEngine.computeSnapshot(
            tracks = tracks,
            playEvents = emptyList(),
            comparisonLogs = emptyList(),
            sessions = emptyList(),
            phase3Config = Phase3TuningConfig(),
            tierCount = 3,
            isSinglePlaylistMode = false,
        )

        assertEquals(7, snapshot.creditsTaggedTracksCount)
        assertEquals(7, snapshot.creditsCheckedTracksCount)

        // All writers includes Taylor Swift (3 songs), Max Martin (3 songs), Dan Nigro (2 songs)
        assertTrue(snapshot.songwriterRows.any { it.personName == "Taylor Swift" })

        // Behind the Scenes excludes Taylor Swift, Olivia Rodrigo, Chappell Roan on their own songs,
        // surfacing Max Martin (#1 with 3 songs across 3 artists) and Dan Nigro (2 songs across 2 artists)
        val btsWriters = snapshot.behindTheScenesSongwriterRows
        assertFalse(btsWriters.any { it.personName == "Taylor Swift" })
        assertEquals("Max Martin", btsWriters.first().personName)
        assertEquals(3, btsWriters.first().distinctArtistCount)

        val danNigro = btsWriters.firstOrNull { it.personName == "Dan Nigro" }
        assertNotNull(danNigro)
        assertEquals(2, danNigro!!.songCount)
        assertEquals(2, danNigro.distinctArtistCount)
    }

    @Test
    fun trackSearchQuery_supportsGenreWriterProducerCreditAndFreeText() {
        val track = makeTrack(
            id = "t1",
            title = "Good Luck, Babe!",
            artist = "Chappell Roan",
            album = "Good Luck, Babe!",
            genres = listOf("Synth-Pop", "Pop"),
            writers = listOf("Chappell Roan", "Dan Nigro", "Justin Tranter"),
            producers = listOf("Dan Nigro"),
            releaseYear = 2024,
        )
        val otherTrack = makeTrack(
            id = "t2",
            title = "Paranoid Android",
            artist = "Radiohead",
            album = "OK Computer",
            genres = listOf("Alternative Rock"),
            writers = listOf("Thom Yorke", "Jonny Greenwood"),
            producers = listOf("Nigel Godrich"),
            releaseYear = 1997,
        )

        assertTrue(TrackSearchQuery.parse("genre:pop").matches(track))
        assertFalse(TrackSearchQuery.parse("genre:pop").matches(otherTrack))

        assertTrue(TrackSearchQuery.parse("writer:\"Dan Nigro\"").matches(track))
        assertFalse(TrackSearchQuery.parse("writer:\"Dan Nigro\"").matches(otherTrack))

        assertTrue(TrackSearchQuery.parse("songwriter:Tranter genre:synth").matches(track))
        assertTrue(TrackSearchQuery.parse("producer:\"Dan Nigro\"").matches(track))
        assertTrue(TrackSearchQuery.parse("prod:Godrich").matches(otherTrack))
        assertTrue(TrackSearchQuery.parse("credit:Nigro year:2020s").matches(track))
        assertFalse(TrackSearchQuery.parse("credit:Nigro year:2010s").matches(track))

        // Plain free-text matches songwriter/producer too
        assertTrue(TrackSearchQuery.parse("Dan Nigro").matches(track))
        assertFalse(TrackSearchQuery.parse("Dan Nigro").matches(otherTrack))
    }

    @Test
    fun entityQueryMatcher_supportsGenreWriterProducerCreditAndYearOnAlbumsAndArtists() {
        val album = FavoriteEntityElo(
            entityKey = "album:1989",
            entityType = FavoriteEntityType.ALBUM.dbValue,
            displayName = "1989",
            subtitle = "Taylor Swift",
            inPlaylist = true,
            elo = 1650.0,
            baseElo = 1500.0,
            updatedAt = 1_000L,
        )
        val artist = FavoriteEntityElo(
            entityKey = "artist:chappellroan",
            entityType = FavoriteEntityType.ARTIST.dbValue,
            displayName = "Chappell Roan",
            subtitle = "",
            inPlaylist = true,
            elo = 1620.0,
            baseElo = 1500.0,
            updatedAt = 1_000L,
        )

        assertTrue(
            EntityStatsHistoryBuilder.matchesEntityQuery(
                entity = album,
                rawQuery = "genre:pop writer:\"Max Martin\" year:2010s",
                entityGenres = listOf("Pop", "Synth-Pop"),
                entityWriters = listOf("Taylor Swift", "Max Martin", "Shellback"),
                entityProducers = listOf("Max Martin"),
                entityYears = setOf(2014),
            ),
        )
        assertFalse(
            EntityStatsHistoryBuilder.matchesEntityQuery(
                entity = album,
                rawQuery = "writer:\"Dan Nigro\"",
                entityGenres = listOf("Pop"),
                entityWriters = listOf("Taylor Swift", "Max Martin"),
                entityProducers = listOf("Max Martin"),
                entityYears = setOf(2014),
            ),
        )
        assertTrue(
            EntityStatsHistoryBuilder.matchesEntityQuery(
                entity = artist,
                rawQuery = "producer:\"Dan Nigro\" genre:synth-pop",
                entityGenres = listOf("Synth-Pop", "Pop"),
                entityWriters = listOf("Chappell Roan", "Dan Nigro"),
                entityProducers = listOf("Dan Nigro"),
                entityYears = setOf(2023, 2024),
            ),
        )
    }
}
