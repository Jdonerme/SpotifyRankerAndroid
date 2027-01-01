package com.example

import com.example.data.db.EntityComparisonLogEntity
import com.example.data.db.FavoriteEntityElo
import com.example.data.db.FavoriteEntityType
import com.example.data.db.TrackEloEntity
import com.example.domain.EntityStatsHistoryBuilder
import com.example.domain.FavoriteEntityNormalizer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EntityStatsHistoryBuilderTest {

    private fun sampleAlbum(
        key: String = "album:radiohead::in rainbows",
        displayName: String = "In Rainbows",
        subtitle: String = "Radiohead",
        elo: Double = 1710.0,
        baseElo: Double = 1650.0,
    ) = FavoriteEntityElo(
        entityKey = key,
        entityType = FavoriteEntityType.ALBUM.dbValue,
        displayName = displayName,
        subtitle = subtitle,
        artworkUrl = null,
        elo = elo,
        baseElo = baseElo,
        ratingDeviation = 82.0,
        matchCount = 4,
        inPlaylist = true,
        playlistPosition = 0,
        updatedAt = 5_000_000_000L,
    )

    private fun sampleArtist(
        key: String = FavoriteEntityNormalizer.canonicalArtistKey("Radiohead"),
        displayName: String = "Radiohead",
        elo: Double = 1820.0,
        baseElo: Double = 1820.0,
    ) = FavoriteEntityElo(
        entityKey = key,
        entityType = FavoriteEntityType.ARTIST.dbValue,
        displayName = displayName,
        subtitle = "",
        artworkUrl = null,
        elo = elo,
        baseElo = baseElo,
        ratingDeviation = 70.0,
        matchCount = 6,
        inPlaylist = true,
        playlistPosition = 1,
        updatedAt = 5_000_000_000L,
    )

    private fun sampleTrack(
        id: String,
        title: String,
        artist: String = "Radiohead",
        albumName: String? = "In Rainbows",
        elo: Double = 1700.0,
        genres: String? = null,
        releaseYear: Int? = 2007,
    ) = TrackEloEntity(
        trackId = id,
        uri = "spotify:track:$id",
        title = title,
        artist = artist,
        albumName = albumName,
        albumArtist = artist,
        albumArtUrl = null,
        currentTier = 1,
        tier1Position = 0,
        elo = elo,
        baseElo = elo,
        ratingDeviation = 90.0,
        matchCount = 5,
        playCount = 12,
        lastPlayedAt = null,
        updatedAt = 5_000_000_000L,
        genresSerialized = genres,
        releaseYear = releaseYear,
    )

    @Test
    fun `buildHistory replays wins and losses backwards and identifies historical peak`() {
        val album = sampleAlbum(elo = 1710.0)
        // Start: 1680 -> +40 (1720) -> +30 (1750 peak!) -> -40 (1710 current)
        val logs = listOf(
            EntityComparisonLogEntity(
                id = 1,
                entityType = FavoriteEntityType.ALBUM.dbValue,
                winnerEntityKey = album.entityKey,
                loserEntityKey = "album:other::a",
                winnerEloDelta = 40.0,
                loserEloDelta = -40.0,
                kFactor = 32.0,
                createdAt = 1_000_000_000L,
            ),
            EntityComparisonLogEntity(
                id = 2,
                entityType = FavoriteEntityType.ALBUM.dbValue,
                winnerEntityKey = album.entityKey,
                loserEntityKey = "album:other::b",
                winnerEloDelta = 30.0,
                loserEloDelta = -30.0,
                kFactor = 32.0,
                createdAt = 2_000_000_000L,
            ),
            // Zero-delta anchor log should be ignored
            EntityComparisonLogEntity(
                id = 3,
                entityType = FavoriteEntityType.ALBUM.dbValue,
                winnerEntityKey = "album:other::c",
                loserEntityKey = album.entityKey,
                winnerEloDelta = 15.0,
                loserEloDelta = 0.0,
                kFactor = 32.0,
                createdAt = 2_500_000_000L,
            ),
            EntityComparisonLogEntity(
                id = 4,
                entityType = FavoriteEntityType.ALBUM.dbValue,
                winnerEntityKey = "album:other::d",
                loserEntityKey = album.entityKey,
                winnerEloDelta = 40.0,
                loserEloDelta = -40.0,
                kFactor = 32.0,
                createdAt = 3_000_000_000L,
            ),
        )

        val summary = EntityStatsHistoryBuilder.buildHistory(album, logs)

        assertEquals(1680.0, summary.startingElo, 0.01)
        assertEquals(1750.0, summary.peakElo, 0.01)
        assertEquals(2_000_000_000L, summary.peakEloAt)
        assertEquals(4, summary.points.size)
        assertEquals(1680.0, summary.points[0].elo, 0.01)
        assertEquals(1720.0, summary.points[1].elo, 0.01)
        assertEquals(1750.0, summary.points[2].elo, 0.01)
        assertEquals(1710.0, summary.points[3].elo, 0.01)
    }

    @Test
    fun `buildHistory falls back to baseElo anchor when logs are empty`() {
        val album = sampleAlbum(elo = 1710.0, baseElo = 1650.0)
        val summary = EntityStatsHistoryBuilder.buildHistory(album, emptyList())

        assertEquals(2, summary.points.size)
        assertEquals(1650.0, summary.points.first().elo, 0.01)
        assertEquals(1710.0, summary.points.last().elo, 0.01)
        assertEquals(1710.0, summary.peakElo, 0.01)
    }

    @Test
    fun `tracksForEntity deduplicates cross-edition album tracks and aggregates genres and release spans`() {
        val track1 = sampleTrack(id = "t1", title = "Weird Fishes", elo = 1900.0, genres = "Alternative\nArt Rock", releaseYear = 2007)
        val track2 = sampleTrack(id = "t2", title = "Reckoner", elo = 1850.0, genres = "Alternative\nIndie Rock", releaseYear = 2007)
        val track3 = sampleTrack(id = "t3", title = "Weird Fishes (Remastered)", albumName = "In Rainbows (Deluxe)", elo = 1700.0, genres = "Alternative", releaseYear = 2007)
        val track4 = sampleTrack(id = "t4", title = "Paranoid Android", albumName = "OK Computer", elo = 1950.0, genres = "Alternative\nRock", releaseYear = 1997)

        val albumKey = FavoriteEntityNormalizer.canonicalAlbumKeyForTrack(track1)!!
        val album = sampleAlbum(key = albumKey)
        val artist = sampleArtist()

        val albumTracks = EntityStatsHistoryBuilder.tracksForEntity(album, listOf(track1, track2, track3, track4))
        assertEquals(2, albumTracks.size)
        assertEquals("t1", albumTracks[0].trackId)
        assertEquals("t2", albumTracks[1].trackId)
        assertEquals("2007", EntityStatsHistoryBuilder.releaseYearLabel(albumTracks, isAlbum = true))

        val artistTracks = EntityStatsHistoryBuilder.tracksForEntity(artist, listOf(track1, track2, track4))
        assertEquals(3, artistTracks.size)
        assertEquals("1997–2007", EntityStatsHistoryBuilder.releaseYearLabel(artistTracks, isAlbum = false))

        val genres = EntityStatsHistoryBuilder.aggregateTopGenres(artistTracks, limit = 4)
        assertEquals("Alternative", genres.first())
    }

    @Test
    fun `matchesEntityQuery supports plain text and album artist genre tags`() {
        val album = sampleAlbum(displayName = "Hush", subtitle = "The Marías")
        val artist = sampleArtist(displayName = "The Marías")

        assertTrue(EntityStatsHistoryBuilder.matchesEntityQuery(album, "hush"))
        assertTrue(EntityStatsHistoryBuilder.matchesEntityQuery(album, "album:hush"))
        assertTrue(EntityStatsHistoryBuilder.matchesEntityQuery(album, "artist:marías"))
        assertTrue(EntityStatsHistoryBuilder.matchesEntityQuery(album, "genre:indie", listOf("Indie Pop", "Dream Pop")))
        assertFalse(EntityStatsHistoryBuilder.matchesEntityQuery(album, "title:hush"))

        assertTrue(EntityStatsHistoryBuilder.matchesEntityQuery(artist, "marías"))
        assertTrue(EntityStatsHistoryBuilder.matchesEntityQuery(artist, "artist:marías"))
        assertFalse(EntityStatsHistoryBuilder.matchesEntityQuery(artist, "album:hush"))
        assertTrue(EntityStatsHistoryBuilder.matchesEntityQuery(artist, "genre:dream", listOf("Dream Pop")))
    }
}
