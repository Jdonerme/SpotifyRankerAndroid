package com.example

import com.example.data.api.NormalizedTrack
import com.example.data.db.FavoriteEntityElo
import com.example.data.db.FavoriteEntityType
import com.example.data.db.TrackEloEntity
import com.example.data.store.FavoriteEntitiesConfig
import com.example.domain.BinarySearchVote
import com.example.domain.ComparisonOutcome
import com.example.domain.EntityBinarySearchRankEngine
import com.example.domain.EntityCompareScope
import com.example.domain.FavoriteEntityMatchmaker
import com.example.domain.FavoriteEntityNormalizer
import com.example.domain.FavoriteEntitySeedingEngine
import com.example.domain.FavoriteEntitySyncEngine
import com.example.domain.FavoriteSuggestionAction
import com.example.domain.IndexedPlaylistItem
import com.example.domain.Tier1ReorderEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FavoriteEntitiesTest {

    private fun makeTrack(
        id: String,
        title: String,
        artists: List<String>,
        albumName: String,
        albumArtist: String = artists.first(),
        elo: Double = 1500.0,
        artUrl: String? = "https://img.test/$id.jpg",
        isLocal: Boolean = false,
    ): TrackEloEntity = TrackEloEntity(
        trackId = id,
        uri = if (isLocal) "spotify:local:artist:album:$id:180" else "spotify:track:$id",
        title = title,
        artist = artists.joinToString(", "),
        albumArtUrl = artUrl,
        albumName = albumName,
        albumArtist = albumArtist,
        artistNamesSerialized = FavoriteEntityNormalizer.serializeArtistNames(artists),
        currentTier = 1,
        elo = elo,
        baseElo = elo,
        updatedAt = 1000L,
    )

    private fun makePlaylistTrack(
        id: String,
        title: String,
        artists: List<String>,
        albumName: String,
        albumArtist: String = artists.first(),
        artUrl: String? = "https://img.test/$id.jpg",
    ): NormalizedTrack = NormalizedTrack(
        id = id,
        name = title,
        artists = artists.joinToString(", "),
        artistNames = artists,
        albumName = albumName,
        albumArtist = albumArtist,
        albumImageUrl = artUrl,
        uri = "spotify:track:$id",
    )

    @Test
    fun albumEditionsMergeAndCommaArtistsStayIntact() {
        val standard = FavoriteEntityNormalizer.canonicalAlbumKey("Daft Punk", "Random Access Memories")
        val deluxe = FavoriteEntityNormalizer.canonicalAlbumKey("Daft Punk", "Random Access Memories (10th Anniversary Edition)")
        val remaster = FavoriteEntityNormalizer.canonicalAlbumKey("Daft Punk", "Random Access Memories (2023 Remaster)")
        val expanded = FavoriteEntityNormalizer.canonicalAlbumKey("Daft Punk", "Random Access Memories [Expanded Edition]")

        assertEquals(standard, deluxe)
        assertEquals(standard, remaster)
        assertEquals(standard, expanded)
        assertEquals(
            "Random Access Memories",
            FavoriteEntityNormalizer.stripEditionSuffixes("Random Access Memories (Deluxe Edition)"),
        )

        val split = FavoriteEntityNormalizer.splitLegacyArtistString("Tyler, The Creator, Kali Uchis, Earth, Wind & Fire")
        assertEquals(
            listOf("Tyler, The Creator", "Kali Uchis", "Earth, Wind & Fire"),
            split,
        )
    }

    @Test
    fun seedingAnchorsPlaylistsCountsFeatureCreditsAndRespectsThresholds() {
        val config = FavoriteEntitiesConfig(
            minSongsForAlbum = 3,
            minSongsForArtist = 5,
        )

        val library = listOf(
            // Album A (3 songs across Standard + Deluxe -> qualifies as album candidate)
            makeTrack("t1", "Song 1", listOf("Artist Alpha"), "Masterpiece", elo = 1620.0),
            makeTrack("t2", "Song 2", listOf("Artist Alpha", "Feat Star"), "Masterpiece (Deluxe Edition)", albumArtist = "Artist Alpha", elo = 1600.0),
            makeTrack("t3", "Song 3", listOf("Artist Alpha"), "Masterpiece (2024 Remaster)", elo = 1580.0),
            // Album B (only 2 songs -> should NOT qualify as candidate, but IS in Favorite Albums playlist so must be kept!)
            makeTrack("t4", "Classic 1", listOf("Artist Beta"), "Rare Gem", elo = 1550.0),
            makeTrack("t5", "Classic 2", listOf("Artist Beta", "Feat Star"), "Rare Gem", albumArtist = "Artist Beta", elo = 1530.0),
            // Extra features for Feat Star so Feat Star reaches 5 credited songs total (t2, t5, t6, t7, t8)
            makeTrack("t6", "Collab 3", listOf("Other One", "Feat Star"), "Other Album 1", elo = 1510.0),
            makeTrack("t7", "Collab 4", listOf("Other Two", "Feat Star"), "Other Album 2", elo = 1520.0),
            makeTrack("t8", "Collab 5", listOf("Feat Star"), "Solo EP", elo = 1590.0),
        )

        val favAlbumsPlaylist = listOf(
            makePlaylistTrack("t4", "Classic 1", listOf("Artist Beta"), "Rare Gem"),
            makePlaylistTrack("t99", "External Hit", listOf("Legacy Band"), "Legacy LP"),
        )
        val favArtistsPlaylist = listOf(
            makePlaylistTrack("t1", "Song 1", listOf("Artist Alpha"), "Masterpiece"),
        )

        val (albums, artists) = FavoriteEntitySeedingEngine.computeSeededEntities(
            libraryTracks = library,
            favoriteAlbumPlaylistTracks = favAlbumsPlaylist,
            favoriteArtistPlaylistTracks = favArtistsPlaylist,
            config = config,
            nowMs = 5000L,
        )

        // Playlist albums anchored 1800 -> 1550 and retained even with < 3 library songs
        val rareGem = albums.firstOrNull { it.displayName == "Rare Gem" }
        val legacyLp = albums.firstOrNull { it.displayName == "Legacy LP" }
        val masterpiece = albums.firstOrNull { it.displayName == "Masterpiece" }

        assertNotNull(rareGem)
        assertNotNull(legacyLp)
        assertNotNull(masterpiece)
        assertTrue(rareGem!!.inPlaylist)
        assertEquals(1800.0, rareGem.elo, 0.01)
        assertEquals("t4", rareGem.representativeTrackId)
        assertEquals(1550.0, legacyLp!!.elo, 0.01)
        assertEquals(0, legacyLp.rankedSongCount)

        // Merged edition candidate album qualifies with 3 songs and elevated candidate RD (220)
        assertFalse(masterpiece!!.inPlaylist)
        assertEquals(3, masterpiece.rankedSongCount)
        assertEquals(FavoriteEntityElo.CANDIDATE_RATING_DEVIATION, masterpiece.ratingDeviation, 0.01)
        assertEquals(1600.0, masterpiece.avgSongElo, 0.01)

        // Feat Star reached 5 credited songs (including features) and qualifies as artist candidate
        val featStar = artists.firstOrNull { it.displayName == "Feat Star" }
        assertNotNull(featStar)
        assertFalse(featStar!!.inPlaylist)
        assertEquals(5, featStar.rankedSongCount)

        // Artist Beta only has 2 songs and is NOT in Favorite Artists playlist -> should not qualify
        assertNull(artists.firstOrNull { it.displayName == "Artist Beta" })
    }

    @Test
    fun dynamicArtistArtworkUsesHighestRankedAlbumAndUpdatesWhenAlbumRankingFlips() {
        val tracks = listOf(
            makeTrack("s1", "Track A", listOf("Kanye"), "Album Old", elo = 1700.0, artUrl = "https://img/old.jpg"),
            makeTrack("s2", "Track B", listOf("Kanye"), "Album New", elo = 1600.0, artUrl = "https://img/new.jpg"),
        )
        val albumOld = FavoriteEntityElo(
            entityKey = FavoriteEntityNormalizer.canonicalAlbumKey("Kanye", "Album Old"),
            entityType = FavoriteEntityType.ALBUM.dbValue,
            displayName = "Album Old",
            subtitle = "Kanye",
            artworkUrl = "https://img/old.jpg",
            elo = 1750.0,
            baseElo = 1750.0,
            updatedAt = 1L,
        )
        val albumNew = FavoriteEntityElo(
            entityKey = FavoriteEntityNormalizer.canonicalAlbumKey("Kanye", "Album New"),
            entityType = FavoriteEntityType.ALBUM.dbValue,
            displayName = "Album New",
            subtitle = "Kanye",
            artworkUrl = "https://img/new.jpg",
            elo = 1650.0,
            baseElo = 1650.0,
            updatedAt = 1L,
        )

        val artistKey = FavoriteEntityNormalizer.canonicalArtistKey("Kanye")
        val initialArt = FavoriteEntitySeedingEngine.computeBestArtistArtworkMap(listOf(albumOld, albumNew), tracks)
        assertEquals("https://img/old.jpg", initialArt[artistKey])

        // Album New surpasses Album Old in Elo -> Artist UI artwork flips dynamically
        val flippedArt = FavoriteEntitySeedingEngine.computeBestArtistArtworkMap(
            listOf(albumOld.copy(elo = 1640.0), albumNew.copy(elo = 1790.0)),
            tracks,
        )
        assertEquals("https://img/new.jpg", flippedArt[artistKey])
    }

    @Test
    fun representativeTrackPickerAvoidsDuplicatesAcrossBothPlaylistsAndSkipsLocalFiles() {
        val artistEntity = FavoriteEntityElo(
            entityKey = FavoriteEntityNormalizer.canonicalArtistKey("Frank Ocean"),
            entityType = FavoriteEntityType.ARTIST.dbValue,
            displayName = "Frank Ocean",
            elo = 1720.0,
            baseElo = 1700.0,
            updatedAt = 1L,
        )

        val tracks = listOf(
            makeTrack("local1", "Endless Rip", listOf("Frank Ocean"), "Endless", elo = 1900.0, isLocal = true),
            makeTrack("trk1", "Nights", listOf("Frank Ocean"), "Blonde", elo = 1820.0),
            makeTrack("trk2", "Pyramids", listOf("Frank Ocean"), "channel ORANGE", elo = 1780.0),
            makeTrack("trk3", "Self Control", listOf("Frank Ocean"), "Blonde", elo = 1750.0),
        )

        // Suppose "Nights" (trk1) is ALREADY in Favorite Albums, and "Pyramids" (trk2) is staged
        val occupiedAcrossBoth = setOf("trk1", "trk2")
        val pick = FavoriteEntitySyncEngine.pickRepresentativeTrack(
            entity = artistEntity,
            libraryTracks = tracks,
            occupiedTrackIdsAcrossBothPlaylists = occupiedAcrossBoth,
        )

        assertNotNull(pick)
        assertEquals("trk3", pick!!.track.trackId)
        assertEquals(3, pick.rankAmongEntitySongs)
        assertEquals(listOf("Nights", "Pyramids"), pick.skippedDuplicateTitles)
    }

    @Test
    fun suggestionsRespectHysteresisAndCrossPlaylistDuplicateAvoidance() {
        val config = FavoriteEntitiesConfig(
            minMatchesForSuggestion = 3,
            suggestionHysteresisElo = 25.0,
        )

        val incumbentAlbum = FavoriteEntityElo(
            entityKey = FavoriteEntityNormalizer.canonicalAlbumKey("Band A", "Old Fav"),
            entityType = FavoriteEntityType.ALBUM.dbValue,
            displayName = "Old Fav",
            subtitle = "Band A",
            inPlaylist = true,
            playlistPosition = 0,
            representativeTrackId = "a1",
            representativeTrackUri = "spotify:track:a1",
            representativeTrackTitle = "Old Track",
            elo = 1520.0,
            baseElo = 1600.0,
            matchCount = 4,
            updatedAt = 1L,
        )
        val risingCandidateAlbum = FavoriteEntityElo(
            entityKey = FavoriteEntityNormalizer.canonicalAlbumKey("Band B", "Rising Star"),
            entityType = FavoriteEntityType.ALBUM.dbValue,
            displayName = "Rising Star",
            subtitle = "Band B",
            inPlaylist = false,
            elo = 1610.0, // +90 above incumbent floor (1520) >= 25 hysteresis
            baseElo = 1550.0,
            matchCount = 4,
            rankedSongCount = 4,
            updatedAt = 1L,
        )
        // Meanwhile Band B's #1 song "b1" is ALREADY pinned in Favorite Artists!
        val artistUsingB1 = FavoriteEntityElo(
            entityKey = FavoriteEntityNormalizer.canonicalArtistKey("Band B"),
            entityType = FavoriteEntityType.ARTIST.dbValue,
            displayName = "Band B",
            inPlaylist = true,
            representativeTrackId = "b1",
            representativeTrackUri = "spotify:track:b1",
            representativeTrackTitle = "Top Single",
            elo = 1700.0,
            baseElo = 1700.0,
            updatedAt = 1L,
        )
        val tracks = listOf(
            makeTrack("b1", "Top Single", listOf("Band B"), "Rising Star", elo = 1750.0),
            makeTrack("b2", "Deep Cut", listOf("Band B"), "Rising Star", elo = 1690.0),
        )

        val suggestions = FavoriteEntitySyncEngine.evaluateSuggestions(
            entityType = FavoriteEntityType.ALBUM,
            entitiesOfType = listOf(incumbentAlbum, risingCandidateAlbum),
            allFavoriteEntitiesAcrossBothTypes = listOf(incumbentAlbum, risingCandidateAlbum, artistUsingB1),
            libraryTracks = tracks,
            config = config,
        )

        val addSug = suggestions.firstOrNull { it.action == FavoriteSuggestionAction.ADD_TO_PLAYLIST }
        val remSug = suggestions.firstOrNull { it.action == FavoriteSuggestionAction.REMOVE_FROM_PLAYLIST }

        assertNotNull(addSug)
        assertNotNull(remSug)
        assertEquals(risingCandidateAlbum.entityKey, addSug!!.entity.entityKey)
        // Must pick #2 song ("b2") because "b1" is already in Favorite Artists!
        assertEquals("b2", addSug.representativePick?.track?.trackId)
        assertEquals(2, addSug.representativePick?.rankAmongEntitySongs)
        assertEquals(incumbentAlbum.entityKey, remSug!!.entity.entityKey)
    }

    @Test
    fun matchmakerScopesDragReorderAndLisMinimalMovesWorkDeterministically() {
        val e1 = FavoriteEntityElo("k1", "ALBUM", "Alb 1", "A", inPlaylist = true, elo = 1700.0, baseElo = 1700.0, updatedAt = 1L)
        val e2 = FavoriteEntityElo("k2", "ALBUM", "Alb 2", "B", inPlaylist = true, elo = 1620.0, baseElo = 1620.0, updatedAt = 1L)
        val e3 = FavoriteEntityElo("k3", "ALBUM", "Alb 3", "C", inPlaylist = false, elo = 1580.0, baseElo = 1580.0, updatedAt = 1L)

        // Candidates vs Playlist scope must pair one inPlaylist with one candidate
        val crossMatch = FavoriteEntityMatchmaker.pickNextMatchup(
            allEntities = listOf(e1, e2, e3),
            scope = EntityCompareScope.CANDIDATES_VS_PLAYLIST,
            cooldownPairKeys = emptySet(),
            sessionSeenPairKeys = emptySet(),
            slotIndex = 0,
        )
        assertNotNull(crossMatch)
        assertTrue(crossMatch!!.entityA.inPlaylist != crossMatch.entityB.inPlaylist)

        // Pairwise vote updates winner up and loser down
        val eval = FavoriteEntityMatchmaker.evaluateMatchup(e2, e1, ComparisonOutcome.WINNER_A)
        assertTrue(eval.deltaA > 0.0)
        assertTrue(eval.deltaB < 0.0)
        assertEquals(1, eval.updatedA.matchCount)

        // Drag reorder places e3 strictly between e1 and e2
        val drag = FavoriteEntityMatchmaker.computeDragReorder(listOf(e1, e2, e3), fromIndex = 2, toIndex = 1)
        assertNotNull(drag)
        val updatedByKey = drag!!.updatedEntities.associateBy { it.entityKey }
        val e1Final = updatedByKey["k1"] ?: e1
        val e2Final = updatedByKey["k2"] ?: e2
        val e3Final = updatedByKey["k3"] ?: e3
        assertTrue(e3Final.elo < e1Final.elo && e3Final.elo > e2Final.elo)

        // LIS minimal moves preserves stationary tracks and reaches exact Elo order
        val current = listOf(
            IndexedPlaylistItem(0, "t1", "spotify:track:t1", "Alb 1", "A", false),
            IndexedPlaylistItem(1, "t2", "spotify:track:t2", "Alb 2", "B", false),
            IndexedPlaylistItem(2, "t3", "spotify:track:t3", "Alb 3", "C", false),
        )
        val target = listOf(current[2], current[0], current[1])
        val (lisKept, moves) = Tier1ReorderEngine.planMinimalMoves(current, target)
        assertEquals(2, lisKept)
        assertEquals(1, moves.size)
        val simulated = Tier1ReorderEngine.simulateMoves(current, moves)
        assertEquals(target.map { it.trackId }, simulated.map { it.trackId })
    }

    @Test
    fun entityBinarySearchPlacesAlbumBetweenNeighborsAndSupportsGallopAndTie() {
        val albums = (0 until 15).map { idx ->
            FavoriteEntityElo(
                entityKey = "album_$idx",
                entityType = FavoriteEntityType.ALBUM.dbValue,
                displayName = "Album $idx",
                subtitle = "Artist $idx",
                inPlaylist = idx < 8,
                elo = 1900.0 - idx * 30.0,
                baseElo = 1900.0 - idx * 30.0,
                ratingDeviation = 180.0,
                matchCount = 1,
                updatedAt = 1L,
            )
        }

        // Start ranking the bottom album (index 14) and vote PREFER_TARGET until it reaches #1
        var session = EntityBinarySearchRankEngine.startSession(albums.last(), albums)
        assertNotNull(session)
        var guard = 0
        while (!session!!.isComplete && guard < 25) {
            session = EntityBinarySearchRankEngine.applyVote(session, BinarySearchVote.PREFER_TARGET)
            guard++
        }
        assertTrue(session.isComplete)
        val topResult = EntityBinarySearchRankEngine.finalizePlacement(session)
        assertEquals(1, topResult.newRank)
        assertTrue(topResult.targetAfter.elo > albums.first().elo)
        assertTrue(topResult.targetAfter.ratingDeviation < albums.last().ratingDeviation)
        assertTrue(topResult.logs.isNotEmpty())
        assertTrue(topResult.logs.all { it.entityType == FavoriteEntityType.ALBUM.dbValue })

        // Tie vote resolves immediately directly below the challenger at the midpoint to its next neighbor
        val tieSession = EntityBinarySearchRankEngine.startSession(albums[7], albums)!!
        val challengerIdx = tieSession.currentMidIndex!!
        val challengerElo = tieSession.currentChallenger!!.elo
        val belowChallengerElo = tieSession.sortedOthers[challengerIdx + 1].elo
        val tied = EntityBinarySearchRankEngine.applyVote(tieSession, BinarySearchVote.TIE)
        assertTrue(tied.isComplete)
        val tieResult = EntityBinarySearchRankEngine.finalizePlacement(tied)
        assertEquals(1, tieResult.comparisonsCount)
        assertEquals(challengerIdx + 2, tieResult.newRank)
        assertEquals((challengerElo + belowChallengerElo) / 2.0, tieResult.targetAfter.elo, 0.01)
    }
}
