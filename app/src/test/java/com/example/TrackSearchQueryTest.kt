package com.example

import com.example.data.db.TrackEloEntity
import com.example.domain.TrackSearchQuery
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TrackSearchQueryTest {

    private fun track(
        id: String,
        title: String,
        artist: String,
        albumName: String? = null,
        resolvedAlbumName: String? = null,
        genres: String? = null,
        releaseYear: Int? = null,
    ) = TrackEloEntity(
        trackId = id,
        uri = "spotify:track:$id",
        title = title,
        artist = artist,
        albumName = albumName,
        resolvedAlbumName = resolvedAlbumName,
        currentTier = 1,
        elo = 1600.0,
        baseElo = 1600.0,
        updatedAt = 0L,
        genresSerialized = genres,
        releaseYear = releaseYear,
    )

    @Test
    fun plainQueryMatchesTitleArtistAndAlbumIncludingResolvedAlbum() {
        val hushSong = track(id = "1", title = "Hush", artist = "Deep Purple", albumName = "Shades of Deep Purple")
        val hushAlbumSong = track(id = "2", title = "Opening Track", artist = "The Marías", albumName = "Hush")
        val resolvedAlbumSong = track(
            id = "3",
            title = "Single Version",
            artist = "The Marías",
            albumName = "Single EP",
            resolvedAlbumName = "Hush (Deluxe)",
        )
        val unrelated = track(id = "4", title = "Pyramids", artist = "Frank Ocean", albumName = "Channel Orange")

        val query = TrackSearchQuery.parse("hush")
        assertTrue(query.matches(hushSong))
        assertTrue(query.matches(hushAlbumSong))
        assertTrue(query.matches(resolvedAlbumSong))
        assertFalse(query.matches(unrelated))
    }

    @Test
    fun albumTagRestrictsSearchToAlbumFieldsOnly() {
        val hushSongOtherAlbum = track(id = "1", title = "Hush", artist = "Deep Purple", albumName = "Shades of Deep Purple")
        val hushAlbumSong = track(id = "2", title = "Cariño", artist = "The Marías", albumName = "Hush")
        val resolvedHushSong = track(
            id = "3",
            title = "Only in My Dreams",
            artist = "The Marías",
            albumName = "Only in My Dreams - Single",
            resolvedAlbumName = "Hush",
        )

        val query = TrackSearchQuery.parse("album:Hush")
        assertFalse("album:Hush should NOT match a song merely titled Hush", query.matches(hushSongOtherAlbum))
        assertTrue(query.matches(hushAlbumSong))
        assertTrue(query.matches(resolvedHushSong))
    }

    @Test
    fun unquotedAndQuotedMultiWordTagValuesAndCombinedFiltersWork() {
        val pyramids = track(
            id = "1",
            title = "Pyramids",
            artist = "Frank Ocean",
            albumName = "Channel Orange",
            genres = "R&B\nAlternative R&B",
            releaseYear = 2012,
        )
        val thinkingAboutYou = track(
            id = "2",
            title = "Thinkin Bout You",
            artist = "Frank Ocean",
            albumName = "Channel Orange",
            genres = "R&B",
            releaseYear = 2012,
        )
        val nights = track(
            id = "3",
            title = "Nights",
            artist = "Frank Ocean",
            albumName = "Blonde",
            genres = "R&B",
            releaseYear = 2016,
        )

        val unquotedAlbum = TrackSearchQuery.parse("album:Channel Orange")
        assertTrue(unquotedAlbum.matches(pyramids))
        assertTrue(unquotedAlbum.matches(thinkingAboutYou))
        assertFalse(unquotedAlbum.matches(nights))

        val combinedTags = TrackSearchQuery.parse("album:Channel Orange artist:Frank Ocean title:Pyramids")
        assertTrue(combinedTags.matches(pyramids))
        assertFalse(combinedTags.matches(thinkingAboutYou))
        assertFalse(combinedTags.matches(nights))

        val quotedWithFreeText = TrackSearchQuery.parse("album:\"Channel Orange\" pyramids")
        assertTrue(quotedWithFreeText.matches(pyramids))
        assertFalse(quotedWithFreeText.matches(thinkingAboutYou))

        val freeTextAcrossFields = TrackSearchQuery.parse("frank pyramids")
        assertTrue(freeTextAcrossFields.matches(pyramids))
        assertFalse(freeTextAcrossFields.matches(nights))
    }

    @Test
    fun genreYearDecadeIncompleteTagAndColonsInTitlesAreHandledGracefully() {
        val pinkertonTrack = track(
            id = "1",
            title = "Across The Sea",
            artist = "Weezer",
            albumName = "Pinkerton",
            genres = "Alternative Rock\nEmo",
            releaseYear = 1996,
        )
        val colonTitleTrack = track(
            id = "2",
            title = "24:7",
            artist = "Kehlani",
            albumName = "SweetSexySavage",
            releaseYear = 2017,
        )

        assertTrue(TrackSearchQuery.parse("genre:emo year:1990s").matches(pinkertonTrack))
        assertTrue(TrackSearchQuery.parse("year:90s").matches(pinkertonTrack))
        assertFalse(TrackSearchQuery.parse("year:2000s").matches(pinkertonTrack))

        // Mid-typing empty tag does not wipe out results
        assertTrue(TrackSearchQuery.parse("album:").matches(pinkertonTrack))

        // Literal colon in a non-tag word matches song title
        assertTrue(TrackSearchQuery.parse("24:7").matches(colonTitleTrack))
        assertFalse(TrackSearchQuery.parse("24:7").matches(pinkertonTrack))
    }
}
