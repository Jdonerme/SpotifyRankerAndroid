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
import com.example.domain.EntityScoreCalculator
import com.example.domain.FavoriteEntityMatchmaker
import com.example.domain.FavoriteEntityNormalizer
import com.example.domain.FavoriteEntitySeedingEngine
import com.example.domain.FavoriteEntitySyncEngine
import com.example.domain.FavoriteSuggestionAction
import com.example.domain.IndexedPlaylistItem
import com.example.domain.LibrarySyncEngine
import com.example.domain.Tier1ReorderEngine
import com.example.domain.VersionDuplicateDetector
import com.example.ui.favorites.EntityLeaderboardSortMode
import com.example.ui.favorites.FavoriteEntitiesUiState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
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
        albumTotalTracks: Int? = null,
    ): TrackEloEntity = TrackEloEntity(
        trackId = id,
        uri = if (isLocal) "spotify:local:artist:album:$id:180" else "spotify:track:$id",
        title = title,
        artist = artists.joinToString(", "),
        albumArtUrl = artUrl,
        albumName = albumName,
        albumArtist = albumArtist,
        albumTotalTracks = albumTotalTracks,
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

    @Test
    fun albumScoreNormalizesPresenceAboveBaselineAppliesEpFloorAndHandlesDeluxeMerge() {
        val fullClassic = EntityScoreCalculator.computeAlbumMetrics(
            rankedSongCount = 10,
            avgSongElo = 1720.0,
            totalAlbumTracks = 10,
        )
        assertEquals(1720.0, fullClassic.score, 0.01)
        assertEquals(100.0, fullClassic.presencePercent!!, 0.01)

        val strongPartial = EntityScoreCalculator.computeAlbumMetrics(
            rankedSongCount = 8,
            avgSongElo = 1680.0,
            totalAlbumTracks = 10,
        )
        assertEquals(1544.0, strongPartial.score, 0.01)
        assertEquals(80.0, strongPartial.presencePercent!!, 0.01)

        // 2/10 album with very high avg Elo only earns 20% of its lift above the 1000 baseline
        val twoHitWonder = EntityScoreCalculator.computeAlbumMetrics(
            rankedSongCount = 2,
            avgSongElo = 1850.0,
            totalAlbumTracks = 10,
        )
        assertEquals(1170.0, twoHitWonder.score, 0.01)
        assertEquals(20.0, twoHitWonder.presencePercent!!, 0.01)

        // 4/4 EP displays 100% raw presence, while 6-track EP floor keeps score at 1500
        val shortEp = EntityScoreCalculator.computeAlbumMetrics(
            rankedSongCount = 4,
            avgSongElo = 1750.0,
            totalAlbumTracks = 4,
        )
        assertEquals(1500.0, shortEp.score, 0.01)
        assertEquals(100.0, shortEp.presencePercent!!, 0.01)
        assertTrue(fullClassic.score > shortEp.score)

        // Deluxe edition merge: 8 standard tracks (10-track LP) + 1 Super Deluxe track (32 tracks) -> resolves to 10
        val mergedTracks = (1..8).map { i ->
            makeTrack("std_$i", "Track $i", listOf("Band"), "Classic LP", elo = 1700.0, albumTotalTracks = 10)
        } + makeTrack("dlx_9", "Track 9", listOf("Band"), "Classic LP (Super Deluxe Edition)", elo = 1700.0, albumTotalTracks = 32)
        val mergedMetrics = EntityScoreCalculator.computeAlbumMetrics(mergedTracks)
        assertEquals(10, mergedMetrics.totalAlbumTracks)
        assertEquals(90.0, mergedMetrics.presencePercent!!, 0.01)
        assertEquals(1630.0, mergedMetrics.score, 0.01)

        // Missing totalAlbumTracks offline fallback stays bounded and reports null presence
        val offlineMetrics = EntityScoreCalculator.computeAlbumMetrics(
            rankedSongCount = 4,
            avgSongElo = 1700.0,
            totalAlbumTracks = null,
        )
        assertNull(offlineMetrics.totalAlbumTracks)
        assertNull(offlineMetrics.presencePercent)
        assertEquals(1280.0, offlineMetrics.score, 0.01)
    }

    @Test
    fun albumScoreCanonicalCoreProtectsBonusTracksHandlesSplitEditionsDedupAndDeluxeOnly() {
        // 1. Pinkerton case: 10/10 Standard (@1750) + 7 lower-Elo Deluxe B-sides/demos (@1450)
        // Must stay 10/10 (100%) +7 bonus and NOT drop avgSongElo below the top 10 core tracks!
        val pinkertonStandard = (1..10).map { i ->
            makeTrack("std_$i", "Core Song $i", listOf("Weezer"), "Pinkerton", elo = 1750.0, albumTotalTracks = 10)
        }
        val pinkertonDeluxeBonus = (1..7).map { i ->
            makeTrack("dlx_$i", "Bonus Demo $i", listOf("Weezer"), "Pinkerton (Deluxe Edition)", elo = 1450.0, albumTotalTracks = 36)
        }
        val pinkertonMetrics = EntityScoreCalculator.computeAlbumMetrics(pinkertonStandard + pinkertonDeluxeBonus)
        assertEquals(10, pinkertonMetrics.totalAlbumTracks)
        assertEquals(17, pinkertonMetrics.rankedSongCount)
        assertEquals(7, pinkertonMetrics.bonusTrackCount)
        assertEquals(100.0, pinkertonMetrics.presencePercent!!, 0.01)
        assertEquals(1750.0, pinkertonMetrics.avgSongElo, 0.01)
        assertEquals(1750.0, pinkertonMetrics.score, 0.01)
        assertEquals("10/10 (100%) +7 bonus", pinkertonMetrics.formatAlbumPresenceLabel())

        // Adding an elite bonus track (1850) lifts the top-10 core avg instead of being ignored
        val withEliteBonus = EntityScoreCalculator.computeAlbumMetrics(
            pinkertonStandard + pinkertonDeluxeBonus + makeTrack(
                "dlx_gem",
                "Devotion",
                listOf("Weezer"),
                "Pinkerton (Deluxe Edition)",
                elo = 1850.0,
                albumTotalTracks = 36,
            ),
        )
        assertEquals(1760.0, withEliteBonus.avgSongElo, 0.01)
        assertEquals(1760.0, withEliteBonus.score, 0.01)

        // 2. Split-edition case: 6 from Standard (10) + 4 different songs from Deluxe (36) -> 10/10 (100%)
        val splitTracks = (1..6).map { i ->
            makeTrack("s_$i", "Song $i", listOf("Weezer"), "Pinkerton", elo = 1700.0, albumTotalTracks = 10)
        } + (7..10).map { i ->
            makeTrack("d_$i", "Song $i", listOf("Weezer"), "Pinkerton (Deluxe Edition)", elo = 1700.0, albumTotalTracks = 36)
        }
        val splitMetrics = EntityScoreCalculator.computeAlbumMetrics(splitTracks)
        assertEquals(10, splitMetrics.totalAlbumTracks)
        assertEquals(10, splitMetrics.rankedSongCount)
        assertEquals(0, splitMetrics.bonusTrackCount)
        assertEquals(100.0, splitMetrics.presencePercent!!, 0.01)
        assertEquals(1700.0, splitMetrics.score, 0.01)

        // 3. Duplicate song saved on both Standard & Deluxe counts once (keeps higher Elo)
        val duplicatedTracks = (1..5).map { i ->
            makeTrack("std_dup_$i", "Song $i", listOf("Weezer"), "Pinkerton", elo = 1600.0, albumTotalTracks = 10)
        } + (1..5).map { i ->
            makeTrack("dlx_dup_$i", "Song $i (2010 Remaster)", listOf("Weezer"), "Pinkerton (Deluxe Edition)", elo = 1700.0, albumTotalTracks = 36)
        }
        val dedupMetrics = EntityScoreCalculator.computeAlbumMetrics(duplicatedTracks)
        assertEquals(10, dedupMetrics.totalAlbumTracks)
        assertEquals(5, dedupMetrics.rankedSongCount)
        assertEquals(50.0, dedupMetrics.presencePercent!!, 0.01)
        assertEquals(1700.0, dedupMetrics.avgSongElo, 0.01)

        // 4. Deluxe-only library (17/36 all from Deluxe, 0 from Standard) caps core at 14 -> 100% +3 bonus
        val deluxeOnly17 = (1..17).map { i ->
            makeTrack("only_dlx_$i", "Track $i", listOf("Weezer"), "Pinkerton (Deluxe Edition)", elo = 1720.0, albumTotalTracks = 36)
        }
        val deluxeOnlyMetrics = EntityScoreCalculator.computeAlbumMetrics(deluxeOnly17)
        assertEquals(14, deluxeOnlyMetrics.totalAlbumTracks)
        assertEquals(17, deluxeOnlyMetrics.rankedSongCount)
        assertEquals(3, deluxeOnlyMetrics.bonusTrackCount)
        assertEquals(100.0, deluxeOnlyMetrics.presencePercent!!, 0.01)
        assertEquals("14/14 (100%) +3 bonus", deluxeOnlyMetrics.formatAlbumPresenceLabel())

        // Genuine untagged 26-track double album keeps its true 26-track denominator
        val doubleLpTracks = (1..13).map { i ->
            makeTrack("wall_$i", "Brick $i", listOf("Pink Floyd"), "The Wall", elo = 1700.0, albumTotalTracks = 26)
        }
        val doubleLpMetrics = EntityScoreCalculator.computeAlbumMetrics(doubleLpTracks)
        assertEquals(26, doubleLpMetrics.totalAlbumTracks)
        assertEquals(50.0, doubleLpMetrics.presencePercent!!, 0.01)
    }

    @Test
    fun artistScoreRewardsQualityAndCatalogDepthWithoutLettingMediocreVolumeWin() {
        val staple = EntityScoreCalculator.computeArtistMetrics(rankedSongCount = 18, avgSongElo = 1700.0)
        val focusedFav = EntityScoreCalculator.computeArtistMetrics(rankedSongCount = 8, avgSongElo = 1750.0)
        val deepMixedTiers = EntityScoreCalculator.computeArtistMetrics(rankedSongCount = 30, avgSongElo = 1550.0)
        val smallElite = EntityScoreCalculator.computeArtistMetrics(rankedSongCount = 5, avgSongElo = 1750.0)
        val emerging = EntityScoreCalculator.computeArtistMetrics(rankedSongCount = 3, avgSongElo = 1800.0)
        val prolificMid = EntityScoreCalculator.computeArtistMetrics(rankedSongCount = 30, avgSongElo = 1220.0)
        val catalog40 = EntityScoreCalculator.computeArtistMetrics(rankedSongCount = 40, avgSongElo = 1680.0)
        val catalog80 = EntityScoreCalculator.computeArtistMetrics(rankedSongCount = 80, avgSongElo = 1680.0)
        val catalog120 = EntityScoreCalculator.computeArtistMetrics(rankedSongCount = 120, avgSongElo = 1680.0)
        val catalog180 = EntityScoreCalculator.computeArtistMetrics(rankedSongCount = 180, avgSongElo = 1680.0)

        assertTrue("Staple artist (${staple.score}) should outrank deep mixed-tier (${deepMixedTiers.score})", staple.score > deepMixedTiers.score)
        assertTrue("30-song deep catalog (${deepMixedTiers.score}) should outrank 8-song focused favorite (${focusedFav.score})", deepMixedTiers.score > focusedFav.score)
        assertTrue("8-song focused favorite (${focusedFav.score}) should outrank 5-song elite (${smallElite.score})", focusedFav.score > smallElite.score)
        assertTrue("5-song elite (${smallElite.score}) should outrank 3-song emerging (${emerging.score})", smallElite.score > emerging.score)
        assertTrue("3-song elite (${emerging.score}) should outrank 30-song mediocre (${prolificMid.score})", emerging.score > prolificMid.score)
        assertEquals(1805, staple.roundedScore)
        assertEquals(1716, deepMixedTiers.roundedScore)
        assertEquals(1693, focusedFav.roundedScore)
        assertEquals(1603, smallElite.roundedScore)
        assertEquals(1538, emerging.roundedScore)
        assertEquals(1322, prolificMid.roundedScore)

        // Smooth shifted-log curve continues rewarding catalogs past 40 and 80 songs with no hard cutoff
        assertTrue(catalog80.score > catalog40.score)
        assertTrue(catalog120.score > catalog80.score)
        assertTrue(catalog180.score > catalog120.score)
        // Diminishing returns: going 80->120 (+40 songs) adds less than 40->80 (+40 songs)
        assertTrue((catalog120.score - catalog80.score) < (catalog80.score - catalog40.score))
        assertEquals(1918, catalog40.roundedScore)
        assertEquals(2025, catalog80.roundedScore)
        assertEquals(2083, catalog120.roundedScore)
        assertEquals(2140, catalog180.roundedScore)
    }

    @Test
    fun seedingKeepsPlaylistDominantWhileSurfacingStrongCandidatesInContenderBand() {
        val config = FavoriteEntitiesConfig(minSongsForAlbum = 2, minSongsForArtist = 3)

        val playlistTracks = (0 until 6).map { idx ->
            makePlaylistTrack("pl_$idx", "Fav Track $idx", listOf("Fav Band $idx"), "Fav Album $idx")
        }
        val libraryTracks = mutableListOf<TrackEloEntity>()
        // Give playlist albums moderate library representation
        for (idx in 0 until 6) {
            for (s in 0 until 6) {
                libraryTracks.add(
                    makeTrack(
                        id = "pl_${idx}_$s",
                        title = "Song $s",
                        artists = listOf("Fav Band $idx"),
                        albumName = "Fav Album $idx",
                        elo = 1650.0,
                        albumTotalTracks = 10,
                    ),
                )
            }
        }
        // Candidate 1: Front-to-back classic LP (10/10 @ 1750 -> Album Score 1750)
        for (s in 0 until 10) {
            libraryTracks.add(
                makeTrack("cand_full_$s", "Classic $s", listOf("New Legend"), "Full Classic LP", elo = 1750.0, albumTotalTracks = 10),
            )
        }
        // Candidate 2: Two-hit-wonder LP (2/10 @ 1850 -> Album Score 1170)
        for (s in 0 until 2) {
            libraryTracks.add(
                makeTrack("cand_two_$s", "Hit $s", listOf("Two Hit"), "Two Hit LP", elo = 1850.0, albumTotalTracks = 10),
            )
        }

        val (albums, _) = FavoriteEntitySeedingEngine.computeSeededEntities(
            libraryTracks = libraryTracks,
            favoriteAlbumPlaylistTracks = playlistTracks,
            favoriteArtistPlaylistTracks = emptyList(),
            config = config,
            nowMs = 9000L,
        )

        val topPlaylistAlbum = albums.first { it.displayName == "Fav Album 0" }
        val bottomPlaylistAlbum = albums.first { it.displayName == "Fav Album 5" }
        val fullCandidate = albums.first { it.displayName == "Full Classic LP" }
        val twoHitCandidate = albums.first { it.displayName == "Two Hit LP" }

        // Playlist #1 stays solidly at the top, far above even an elite candidate
        assertTrue(topPlaylistAlbum.elo > fullCandidate.elo)
        assertTrue(fullCandidate.elo <= FavoriteEntitySeedingEngine.CANDIDATE_MAX_ELO)
        // Full 10/10 classic pops up above bottom of playlist as an exciting contender
        assertTrue(fullCandidate.elo > bottomPlaylistAlbum.elo)
        // Two-hit-wonder (2/10) stays well below both the full classic candidate and the playlist
        assertTrue(twoHitCandidate.elo < bottomPlaylistAlbum.elo - 250.0)
        assertEquals(10, fullCandidate.totalAlbumTracks)
        assertEquals(10, twoHitCandidate.totalAlbumTracks)
    }

    @Test
    fun leaderboardSortModeSwitchesBetweenPureEloAndEntityScoreForAlbumsAndArtists() {
        val highEloTwoHitAlbum = FavoriteEntityElo(
            entityKey = "album_high_elo",
            entityType = FavoriteEntityType.ALBUM.dbValue,
            displayName = "High Elo Two-Hit",
            subtitle = "Band A",
            inPlaylist = true,
            elo = 1850.0,
            baseElo = 1850.0,
            rankedSongCount = 2,
            totalAlbumTracks = 10,
            avgSongElo = 1750.0,
            updatedAt = 1L,
        )
        val highScoreClassicAlbum = FavoriteEntityElo(
            entityKey = "album_high_score",
            entityType = FavoriteEntityType.ALBUM.dbValue,
            displayName = "Classic Full LP",
            subtitle = "Band B",
            inPlaylist = false,
            elo = 1600.0,
            baseElo = 1600.0,
            rankedSongCount = 10,
            totalAlbumTracks = 10,
            avgSongElo = 1780.0,
            updatedAt = 1L,
        )
        val zeroSongLegacyAlbum = FavoriteEntityElo(
            entityKey = "album_zero_songs",
            entityType = FavoriteEntityType.ALBUM.dbValue,
            displayName = "Legacy External LP",
            subtitle = "Band C",
            inPlaylist = true,
            elo = 1720.0,
            baseElo = 1720.0,
            rankedSongCount = 0,
            totalAlbumTracks = 10,
            avgSongElo = 1500.0,
            updatedAt = 1L,
        )

        val highEloArtist = FavoriteEntityElo(
            entityKey = "artist_high_elo",
            entityType = FavoriteEntityType.ARTIST.dbValue,
            displayName = "Legacy Favorite",
            inPlaylist = true,
            elo = 1820.0,
            baseElo = 1820.0,
            rankedSongCount = 4,
            avgSongElo = 1580.0,
            updatedAt = 1L,
        )
        val highScoreArtist = FavoriteEntityElo(
            entityKey = "artist_high_score",
            entityType = FavoriteEntityType.ARTIST.dbValue,
            displayName = "Deep Catalog Star",
            inPlaylist = false,
            elo = 1640.0,
            baseElo = 1640.0,
            rankedSongCount = 20,
            avgSongElo = 1740.0,
            updatedAt = 1L,
        )

        val pureState = FavoriteEntitiesUiState(
            albums = listOf(highScoreClassicAlbum, zeroSongLegacyAlbum, highEloTwoHitAlbum),
            artists = listOf(highScoreArtist, highEloArtist),
            leaderboardSortMode = EntityLeaderboardSortMode.PURE_ELO,
        )
        val pureAlbums = pureState.filteredLeaderboardRows(FavoriteEntityType.ALBUM)
        assertEquals(
            listOf("album_high_elo", "album_zero_songs", "album_high_score"),
            pureAlbums.map { it.entity.entityKey },
        )
        assertEquals(listOf(1, 2, 3), pureAlbums.map { it.globalRank })

        val scoreState = pureState.copy(leaderboardSortMode = EntityLeaderboardSortMode.ENTITY_SCORE)
        val scoreAlbums = scoreState.filteredLeaderboardRows(FavoriteEntityType.ALBUM)
        assertEquals(
            listOf("album_high_score", "album_high_elo", "album_zero_songs"),
            scoreAlbums.map { it.entity.entityKey },
        )
        assertEquals(listOf(1, 2, 3), scoreAlbums.map { it.globalRank })

        val pureArtists = pureState.filteredLeaderboardRows(FavoriteEntityType.ARTIST)
        assertEquals(listOf("artist_high_elo", "artist_high_score"), pureArtists.map { it.entity.entityKey })

        val scoreArtists = scoreState.filteredLeaderboardRows(FavoriteEntityType.ARTIST)
        assertEquals(listOf("artist_high_score", "artist_high_elo"), scoreArtists.map { it.entity.entityKey })
        assertEquals("Album Score", EntityLeaderboardSortMode.ENTITY_SCORE.labelFor(FavoriteEntityType.ALBUM))
        assertEquals("Artist Score", EntityLeaderboardSortMode.ENTITY_SCORE.labelFor(FavoriteEntityType.ARTIST))
    }

    @Test
    fun librarySyncDiffDiscoversNewCandidateAlbumsArtistsAndGuardsRemovals() {
        val config = FavoriteEntitiesConfig(minSongsForAlbum = 3, minSongsForArtist = 3)

        // Existing library:
        // - Rising Band / New Classic has 2 tracks (just below threshold 3)
        // - Fading Band / Fading LP has 3 tracks (existing candidate, 1 track will be removed -> drops to 2)
        // - Playlist Legend / Immortal LP has 1 track (inPlaylist = true -> must NEVER be proposed for removal even at 0 songs)
        val existingTracks = listOf(
            makeTrack("r1", "Rise 1", listOf("Rising Band"), "New Classic", elo = 1750.0, albumTotalTracks = 10),
            makeTrack("r2", "Rise 2", listOf("Rising Band"), "New Classic", elo = 1720.0, albumTotalTracks = 10),
            makeTrack("f1", "Fade 1", listOf("Fading Band"), "Fading LP", elo = 1520.0, albumTotalTracks = 10),
            makeTrack("f2", "Fade 2", listOf("Fading Band"), "Fading LP", elo = 1510.0, albumTotalTracks = 10),
            makeTrack("f3", "Fade 3", listOf("Fading Band"), "Fading LP", elo = 1500.0, albumTotalTracks = 10),
            makeTrack("p1", "Legend 1", listOf("Playlist Legend"), "Immortal LP", elo = 1800.0, albumTotalTracks = 10),
        )

        val fadingAlbumKey = FavoriteEntityNormalizer.canonicalAlbumKey("Fading Band", "Fading LP")
        val fadingArtistKey = FavoriteEntityNormalizer.canonicalArtistKey("Fading Band")
        val playlistAlbumKey = FavoriteEntityNormalizer.canonicalAlbumKey("Playlist Legend", "Immortal LP")
        val risingAlbumKey = FavoriteEntityNormalizer.canonicalAlbumKey("Rising Band", "New Classic")
        val risingArtistKey = FavoriteEntityNormalizer.canonicalArtistKey("Rising Band")

        val existingFavorites = listOf(
            FavoriteEntityElo(
                entityKey = fadingAlbumKey,
                entityType = FavoriteEntityType.ALBUM.dbValue,
                displayName = "Fading LP",
                subtitle = "Fading Band",
                inPlaylist = false,
                elo = 1480.0,
                baseElo = 1480.0,
                matchCount = 2,
                rankedSongCount = 3,
                totalAlbumTracks = 10,
                avgSongElo = 1510.0,
                updatedAt = 1L,
            ),
            FavoriteEntityElo(
                entityKey = fadingArtistKey,
                entityType = FavoriteEntityType.ARTIST.dbValue,
                displayName = "Fading Band",
                inPlaylist = false,
                elo = 1510.0,
                baseElo = 1510.0,
                matchCount = 1,
                rankedSongCount = 3,
                avgSongElo = 1510.0,
                updatedAt = 1L,
            ),
            FavoriteEntityElo(
                entityKey = playlistAlbumKey,
                entityType = FavoriteEntityType.ALBUM.dbValue,
                displayName = "Immortal LP",
                subtitle = "Playlist Legend",
                inPlaylist = true,
                playlistPosition = 0,
                representativeTrackId = "p1",
                elo = 1800.0,
                baseElo = 1800.0,
                rankedSongCount = 1,
                totalAlbumTracks = 10,
                avgSongElo = 1800.0,
                updatedAt = 1L,
            ),
        )

        // Post-sync Tier 1 adds r3 (pushing Rising Band / New Classic to 3 songs!) and removes f3 & p1
        val syncedTier1 = listOf(
            makePlaylistTrack("r1", "Rise 1", listOf("Rising Band"), "New Classic"),
            makePlaylistTrack("r2", "Rise 2", listOf("Rising Band"), "New Classic"),
            makePlaylistTrack("r3", "Rise 3", listOf("Rising Band"), "New Classic"),
            makePlaylistTrack("f1", "Fade 1", listOf("Fading Band"), "Fading LP"),
            makePlaylistTrack("f2", "Fade 2", listOf("Fading Band"), "Fading LP"),
        )

        val diff = LibrarySyncEngine.computeDiff(
            tierTracksByNumber = mapOf(1 to syncedTier1),
            existingTracks = existingTracks,
            existingFavoriteEntities = existingFavorites,
            favoriteEntitiesConfig = config,
            nowMs = 5000L,
        )

        val addedKeys = diff.addedCandidateEntities.map { it.entityKey }.toSet()
        assertTrue(risingAlbumKey in addedKeys)
        assertTrue(risingArtistKey in addedKeys)
        val addedRisingAlbum = diff.addedCandidateEntities.first { it.entityKey == risingAlbumKey }
        assertFalse(addedRisingAlbum.inPlaylist)
        assertEquals(FavoriteEntityElo.CANDIDATE_RATING_DEVIATION, addedRisingAlbum.ratingDeviation, 0.01)
        assertEquals(3, addedRisingAlbum.rankedSongCount)

        // Fading Band album & artist dropped to 2 songs (< 3) -> proposed for confirmation-gated removal
        val removableKeys = diff.removableCandidateEntities.map { it.entityKey }.toSet()
        assertTrue(fadingAlbumKey in removableKeys)
        assertTrue(fadingArtistKey in removableKeys)
        assertEquals(2, diff.removableCandidateEntities.first { it.entityKey == fadingAlbumKey }.rankedSongCount)
        // Playlist favorite Immortal LP dropped to 0 songs -> must NEVER be proposed for removal!
        assertFalse(playlistAlbumKey in removableKeys)

        // Partial fetch safety guard blocks candidate removals while still allowing additions
        val blockedDiff = LibrarySyncEngine.computeDiff(
            tierTracksByNumber = mapOf(1 to syncedTier1),
            existingTracks = existingTracks,
            removalsBlockedReason = "Tier 2 failed to fetch",
            existingFavoriteEntities = existingFavorites,
            favoriteEntitiesConfig = config,
            nowMs = 5000L,
        )
        assertTrue(blockedDiff.removableCandidateEntities.isEmpty())
        assertTrue(risingAlbumKey in blockedDiff.addedCandidateEntities.map { it.entityKey })

        // Unseeded Favorites (empty existing list) produces no candidate mutations
        val unseededDiff = LibrarySyncEngine.computeDiff(
            tierTracksByNumber = mapOf(1 to syncedTier1),
            existingTracks = existingTracks,
            existingFavoriteEntities = emptyList(),
            favoriteEntitiesConfig = config,
            nowMs = 5000L,
        )
        assertTrue(unseededDiff.addedCandidateEntities.isEmpty())
        assertTrue(unseededDiff.removableCandidateEntities.isEmpty())
    }

    @Test
    fun unicodeAndCjkAlbumsArtistsAndTracksStayDistinctWhileEditionsAndDiacriticsMerge() {
        // G.E.M.'s Chinese-titled albums must NOT collapse to album:g e m::untitled
        val cityZooKey = FavoriteEntityNormalizer.canonicalAlbumKey("G.E.M.", "摩天動物園")
        val gloriaKey = FavoriteEntityNormalizer.canonicalAlbumKey("G.E.M.", "啟示錄")
        val newHeartbeatKey = FavoriteEntityNormalizer.canonicalAlbumKey("G.E.M.", "新的心跳")

        assertEquals("album:g e m::摩天動物園", cityZooKey)
        assertEquals("album:g e m::啟示錄", gloriaKey)
        assertEquals("album:g e m::新的心跳", newHeartbeatKey)
        assertEquals(3, setOf(cityZooKey, gloriaKey, newHeartbeatKey).size)

        // Deluxe/remaster editions with ASCII or fullwidth brackets still merge into the base Chinese album
        assertEquals(
            cityZooKey,
            FavoriteEntityNormalizer.canonicalAlbumKey("G.E.M.", "摩天動物園 (Deluxe Edition)"),
        )
        assertEquals(
            cityZooKey,
            FavoriteEntityNormalizer.canonicalAlbumKey("G.E.M.", "摩天動物園（Deluxe Edition）"),
        )

        // Distinct CJK artists (Chinese, Japanese, Korean) stay distinct, and Japanese dakuten is preserved
        val jayChou = FavoriteEntityNormalizer.canonicalArtistKey("周杰倫")
        val utada = FavoriteEntityNormalizer.canonicalArtistKey("宇多田ヒカル")
        val iu = FavoriteEntityNormalizer.canonicalArtistKey("아이유")
        assertEquals("artist:周杰倫", jayChou)
        assertEquals("artist:宇多田ヒカル", utada)
        assertEquals("artist:아이유", iu)
        assertNotEquals(
            FavoriteEntityNormalizer.canonicalAlbumKey("宇多田ヒカル", "ガ"),
            FavoriteEntityNormalizer.canonicalAlbumKey("宇多田ヒカル", "カ"),
        )

        // Latin diacritics still fold identically
        assertEquals(
            FavoriteEntityNormalizer.canonicalArtistKey("Beyoncé"),
            FavoriteEntityNormalizer.canonicalArtistKey("Beyonce"),
        )

        // VersionDuplicateDetector also preserves CJK characters so distinct Chinese tracks do not collide
        assertNotEquals(
            VersionDuplicateDetector.normalizeBaseTitle("光年之外"),
            VersionDuplicateDetector.normalizeBaseTitle("句號"),
        )
        assertEquals("光年之外", VersionDuplicateDetector.normalizeBaseTitle("光年之外 - 2023 Remaster"))
        assertEquals("周杰倫", VersionDuplicateDetector.normalizePrimaryArtist("周杰倫"))
    }

    @Test
    fun legacyUntitledCjkAlbumRowSelfHealsToRealAlbumPreservingEloAndPlaylistMembership() {
        // Legacy pre-Unicode row where CJK albums collapsed into album:g e m::untitled:
        // shortest title "倒數" won displayName while "GLORIA" from Favorite Albums playlist
        // was stored as representativeTrack with stale 1/1 presence.
        val legacyRow = FavoriteEntityElo(
            entityKey = "album:g e m::untitled",
            entityType = FavoriteEntityType.ALBUM.dbValue,
            displayName = "倒數",
            subtitle = "G.E.M.",
            artworkUrl = "https://img.example/old.jpg",
            elo = 1765.0,
            ratingDeviation = 120.0,
            baseElo = 1620.0,
            matchCount = 9,
            inPlaylist = true,
            playlistPosition = 3,
            representativeTrackId = "tr_gloria",
            representativeTrackUri = "spotify:track:tr_gloria",
            representativeTrackTitle = "GLORIA",
            rankedSongCount = 1,
            totalAlbumTracks = 1,
            avgSongElo = 1710.0,
            updatedAt = 1000L,
        )
        val gloriaTrack = TrackEloEntity(
            trackId = "tr_gloria",
            uri = "spotify:track:tr_gloria",
            title = "GLORIA",
            artist = "G.E.M.",
            albumName = "啓示錄",
            albumArtist = "G.E.M.",
            albumId = "4uO5m2nHREvFrTeR7rOCDx",
            albumTotalTracks = 14,
            albumType = "album",
            albumArtUrl = "https://img.example/revelation.jpg",
            currentTier = 1,
            elo = 1780.0,
            ratingDeviation = 140.0,
            baseElo = 1700.0,
            matchCount = 12,
            updatedAt = 1000L,
        )
        val findYouTrack = gloriaTrack.copy(
            trackId = "1cSuF35MfG123mcf2CNrmK",
            uri = "spotify:track:1cSuF35MfG123mcf2CNrmK",
            title = "FIND YOU",
            albumName = "FIND YOU",
            albumId = "waterfall_find_you",
            albumTotalTracks = 10,
            resolvedAlbumId = "4uO5m2nHREvFrTeR7rOCDx",
            resolvedAlbumName = "啓示錄",
            resolvedAlbumArtist = "G.E.M.",
            resolvedAlbumTotalTracks = 14,
            elo = 1740.0,
        )

        val plan = FavoriteEntitySeedingEngine.buildLegacyUntitledRepairPlan(
            existingFavorites = listOf(legacyRow),
            libraryTracks = listOf(gloriaTrack, findYouTrack),
            nowMs = 9999L,
        )

        val expectedKey = FavoriteEntityNormalizer.canonicalAlbumKey("G.E.M.", "啓示錄")!!
        assertEquals(mapOf("album:g e m::untitled" to expectedKey), plan.keyMigrations)
        assertEquals(listOf("album:g e m::untitled"), plan.keysToDelete)
        assertEquals(1, plan.entitiesToUpsert.size)

        val repaired = plan.entitiesToUpsert.first()
        assertEquals(expectedKey, repaired.entityKey)
        assertEquals("啓示錄", repaired.displayName)
        assertEquals("G.E.M.", repaired.subtitle)
        assertEquals(1765.0, repaired.elo, 0.001)
        assertEquals(120.0, repaired.ratingDeviation, 0.001)
        assertEquals(9, repaired.matchCount)
        assertTrue(repaired.inPlaylist)
        assertEquals(3, repaired.playlistPosition)
        assertEquals(2, repaired.rankedSongCount)
        assertEquals(14, repaired.totalAlbumTracks)
    }

    @Test
    fun playlistAlbumsSeedStrictlyInPlaylistOrderWithoutAlbumScoreReshuffling() {
        val config = FavoriteEntitiesConfig(minSongsForAlbum = 2, minSongsForArtist = 3)
        // 88-album playlist where Playlist #1 has a LOWER Album Score than Playlist #2/#3/#4
        val playlistTracks = (0 until 88).map { idx ->
            makePlaylistTrack("pl_$idx", "Track $idx", listOf("Artist $idx"), "Album $idx")
        }
        val libraryTracks = mutableListOf<TrackEloEntity>()
        // Playlist #1: only 2/10 songs @ 1500 (low Album Score)
        for (s in 0 until 2) {
            libraryTracks.add(makeTrack("p0_$s", "Song $s", listOf("Artist 0"), "Album 0", elo = 1500.0, albumTotalTracks = 10))
        }
        // Playlist #2..#4: 10/10 songs @ 1780 (very high Album Score)
        for (idx in 1..3) {
            for (s in 0 until 10) {
                libraryTracks.add(makeTrack("p${idx}_$s", "Song $s", listOf("Artist $idx"), "Album $idx", elo = 1780.0, albumTotalTracks = 10))
            }
        }

        val (albums, _) = FavoriteEntitySeedingEngine.computeSeededEntities(
            libraryTracks = libraryTracks,
            favoriteAlbumPlaylistTracks = playlistTracks,
            favoriteArtistPlaylistTracks = emptyList(),
            config = config,
            nowMs = 10_000L,
        )

        val inPlaylistSorted = albums.filter { it.inPlaylist }
        assertEquals("Album 0", inPlaylistSorted[0].displayName)
        assertEquals("Album 1", inPlaylistSorted[1].displayName)
        assertEquals("Album 2", inPlaylistSorted[2].displayName)
        assertEquals("Album 3", inPlaylistSorted[3].displayName)
        assertEquals(1800.0, inPlaylistSorted[0].elo, 0.001)
        assertTrue(inPlaylistSorted[0].elo > inPlaylistSorted[1].elo)
        assertTrue(inPlaylistSorted[1].elo > inPlaylistSorted[2].elo)
        assertTrue(inPlaylistSorted[2].elo > inPlaylistSorted[3].elo)
    }

    @Test
    fun redDeluxePlusTaylorsVersionResolvesExpandedCoreInsteadOf30TrackPenalty() {
        // 14 tracks from Red (Deluxe Edition) (22 tracks) + 7 Vault tracks from Red (Taylor's Version) (30 tracks)
        val deluxeTracks = (1..14).map { i ->
            makeTrack(
                id = "red_dlx_$i",
                title = "Red Track $i",
                artists = listOf("Taylor Swift"),
                albumName = "Red (Deluxe Edition)",
                elo = 1560.0,
                albumTotalTracks = 22,
            )
        }
        val tvVaultTracks = (15..21).map { i ->
            makeTrack(
                id = "red_tv_$i",
                title = "Vault Track $i (Taylor's Version) (From The Vault)",
                artists = listOf("Taylor Swift"),
                albumName = "Red (Taylor's Version)",
                elo = 1555.0,
                albumTotalTracks = 30,
            )
        }

        assertTrue(FavoriteEntityNormalizer.isExpandedEditionTitle("Red (Taylor's Version)"))
        assertTrue(FavoriteEntityNormalizer.isExpandedEditionTitle("Red (Deluxe Edition)"))

        val metrics = EntityScoreCalculator.computeAlbumMetrics(deluxeTracks + tvVaultTracks)
        // Both editions are expanded -> caps core denominator at 14 -> 14/14 (100%) +7 bonus (NOT 21/30 = 70%)
        assertEquals(14, metrics.totalAlbumTracks)
        assertEquals(21, metrics.rankedSongCount)
        assertEquals(7, metrics.bonusTrackCount)
        assertEquals(100.0, metrics.presencePercent!!, 0.01)
        assertEquals("14/14 (100%) +7 bonus", metrics.formatAlbumPresenceLabel())
    }

    @Test
    fun albumRecentFormExcludesPlacementLogsAndAppliesMomentumAndRdPause() {
        val now = 1_750_000_000_000L
        val albumA = FavoriteEntityElo(
            entityKey = "album:artist a::lp a",
            entityType = FavoriteEntityType.ALBUM.dbValue,
            displayName = "LP A",
            subtitle = "Artist A",
            inPlaylist = true,
            elo = 1650.0,
            ratingDeviation = 140.0,
            baseElo = 1650.0,
            matchCount = 6,
            updatedAt = now,
        )
        val albumB = albumA.copy(
            entityKey = "album:artist b::lp b",
            displayName = "LP B",
            subtitle = "Artist B",
        )

        // 4 real wins + 1 drag placement log (loserEloDelta == 0.0 -> excluded!)
        val logs = listOf(
            com.example.data.db.EntityComparisonLogEntity(
                id = 1L,
                entityType = FavoriteEntityType.ALBUM.dbValue,
                winnerEntityKey = albumA.entityKey,
                loserEntityKey = "opp_1",
                winnerEloDelta = 15.0,
                loserEloDelta = -15.0,
                kFactor = 30.0,
                createdAt = now - 4_000L,
            ),
            com.example.data.db.EntityComparisonLogEntity(
                id = 2L,
                entityType = FavoriteEntityType.ALBUM.dbValue,
                winnerEntityKey = albumA.entityKey,
                loserEntityKey = "opp_2",
                winnerEloDelta = 15.0,
                loserEloDelta = -15.0,
                kFactor = 30.0,
                createdAt = now - 3_000L,
            ),
            com.example.data.db.EntityComparisonLogEntity(
                id = 3L,
                entityType = FavoriteEntityType.ALBUM.dbValue,
                winnerEntityKey = albumA.entityKey,
                loserEntityKey = "opp_3",
                winnerEloDelta = 15.0,
                loserEloDelta = -15.0,
                kFactor = 30.0,
                createdAt = now - 2_000L,
            ),
            com.example.data.db.EntityComparisonLogEntity(
                id = 4L,
                entityType = FavoriteEntityType.ALBUM.dbValue,
                winnerEntityKey = albumA.entityKey,
                loserEntityKey = "opp_4",
                winnerEloDelta = 15.0,
                loserEloDelta = -15.0,
                kFactor = 30.0,
                createdAt = now - 1_000L,
            ),
            // Drag placement log (loserEloDelta == 0.0) should NOT affect Recent Form
            com.example.data.db.EntityComparisonLogEntity(
                id = 5L,
                entityType = FavoriteEntityType.ALBUM.dbValue,
                winnerEntityKey = "opp_drag",
                loserEntityKey = albumA.entityKey,
                winnerEloDelta = 0.0,
                loserEloDelta = -20.0,
                kFactor = 14.0,
                createdAt = now - 500L,
            ),
        )

        val formA = com.example.domain.TrackFormCalculator.fromEntityLogs(albumA, logs, nowMs = now)
        assertEquals(4, formA.wins)
        assertEquals(0, formA.losses)
        assertEquals(com.example.domain.FormStatus.RISING, formA.status)
        assertEquals("4W · 0L", formA.recordSummary)

        val evalNoForm = FavoriteEntityMatchmaker.evaluateMatchup(albumA, albumB, ComparisonOutcome.WINNER_A, nowMs = now)
        val evalWithForm = FavoriteEntityMatchmaker.evaluateMatchup(
            entityA = albumA,
            entityB = albumB,
            outcome = ComparisonOutcome.WINNER_A,
            nowMs = now,
            recentFormA = formA,
        )
        // Hot-streak momentum gives a larger gain and pauses RD decay while winning peer matchups
        assertTrue(evalWithForm.deltaA > evalNoForm.deltaA)
        assertEquals(albumA.ratingDeviation, evalWithForm.updatedA.ratingDeviation, 0.001)
    }

    @Test
    fun colonDelimitedExpandedEditionStripsCleanlyAndResolvesFairTrackCount() {
        // Colon-separated anniversary/deluxe suffixes normalize & flag as expanded editions
        assertEquals(
            "Songs About Jane",
            FavoriteEntityNormalizer.stripEditionSuffixes("Songs About Jane: 10th Anniversary Edition"),
        )
        assertTrue(FavoriteEntityNormalizer.isExpandedEditionTitle("Songs About Jane: 10th Anniversary Edition"))
        assertEquals(
            FavoriteEntityNormalizer.canonicalAlbumKey("Maroon 5", "Songs About Jane"),
            FavoriteEntityNormalizer.canonicalAlbumKey("Maroon 5", "Songs About Jane: 10th Anniversary Edition"),
        )

        // Non-edition colon subtitles & substring-adjacent words (Episode, Deep) must NOT be stripped or misclassified
        assertEquals(
            "Star Wars: Episode IV",
            FavoriteEntityNormalizer.stripEditionSuffixes("Star Wars: Episode IV"),
        )
        assertFalse(FavoriteEntityNormalizer.isExpandedEditionTitle("Star Wars: Episode IV"))
        assertEquals(
            "2001: A Space Odyssey",
            FavoriteEntityNormalizer.stripEditionSuffixes("2001: A Space Odyssey"),
        )
        assertEquals(
            "Deep Cuts",
            FavoriteEntityNormalizer.stripEditionSuffixes("Deep Cuts"),
        )

        // Deluxe-only 29-track anniversary album caps fairly to standard core cap (14) instead of 29
        val deluxeOnly = (1..4).map { idx ->
            makeTrack(
                id = "saj_dlx_$idx",
                title = "Track $idx",
                artists = listOf("Maroon 5"),
                albumName = "Songs About Jane: 10th Anniversary Edition",
                albumTotalTracks = 29,
            )
        }
        assertEquals(
            EntityScoreCalculator.ALBUM_DELUXE_CORE_CAP_TRACKS,
            EntityScoreCalculator.resolveTotalAlbumTracks(deluxeOnly),
        )

        // Once resolved to the 12-track standard edition via resolvedAlbum fields, presence denominator becomes 12
        val resolvedToStandard = deluxeOnly.map {
            it.copy(
                resolvedAlbumId = "std_saj_12",
                resolvedAlbumName = "Songs About Jane",
                resolvedAlbumArtist = "Maroon 5",
                resolvedAlbumTotalTracks = 12,
            )
        }
        assertEquals(12, EntityScoreCalculator.resolveTotalAlbumTracks(resolvedToStandard))
    }

    @Test
    fun favoritePlaylistSyncPreservesEloAcrossAdditionsRemovalsReordersAndNullPlaylists() {
        val config = FavoriteEntitiesConfig(minSongsForAlbum = 2, minSongsForArtist = 2)
        val keptKey = FavoriteEntityNormalizer.canonicalAlbumKey("Band A", "Alpha LP")
        val movedKey = FavoriteEntityNormalizer.canonicalAlbumKey("Band B", "Beta LP")
        val removedWithSongsKey = FavoriteEntityNormalizer.canonicalAlbumKey("Band C", "Gamma LP")
        val removedZeroKey = FavoriteEntityNormalizer.canonicalAlbumKey("Band D", "Delta LP")
        val promotedCandidateKey = FavoriteEntityNormalizer.canonicalAlbumKey("Band E", "Epsilon LP")
        val brandNewKey = FavoriteEntityNormalizer.canonicalAlbumKey("Band F", "Zeta LP")

        val keptArtistKey = FavoriteEntityNormalizer.canonicalArtistKey("Band A")
        val removedArtistKey = FavoriteEntityNormalizer.canonicalArtistKey("Band D")

        val existingEntities = listOf(
            FavoriteEntityElo(
                entityKey = keptKey,
                entityType = FavoriteEntityType.ALBUM.dbValue,
                displayName = "Alpha LP",
                subtitle = "Band A",
                inPlaylist = true,
                playlistPosition = 0,
                representativeTrackId = "a1",
                elo = 1842.5,
                ratingDeviation = 95.0,
                baseElo = 1800.0,
                matchCount = 14,
                rankedSongCount = 2,
                totalAlbumTracks = 10,
                avgSongElo = 1710.0,
                updatedAt = 100L,
            ),
            FavoriteEntityElo(
                entityKey = movedKey,
                entityType = FavoriteEntityType.ALBUM.dbValue,
                displayName = "Beta LP",
                subtitle = "Band B",
                inPlaylist = true,
                playlistPosition = 1,
                representativeTrackId = "b1",
                elo = 1765.0,
                ratingDeviation = 110.0,
                baseElo = 1750.0,
                matchCount = 8,
                rankedSongCount = 2,
                totalAlbumTracks = 10,
                avgSongElo = 1650.0,
                updatedAt = 100L,
            ),
            FavoriteEntityElo(
                entityKey = removedWithSongsKey,
                entityType = FavoriteEntityType.ALBUM.dbValue,
                displayName = "Gamma LP",
                subtitle = "Band C",
                inPlaylist = true,
                playlistPosition = 2,
                representativeTrackId = "c1",
                elo = 1690.0,
                ratingDeviation = 125.0,
                baseElo = 1700.0,
                matchCount = 5,
                rankedSongCount = 2,
                totalAlbumTracks = 10,
                avgSongElo = 1600.0,
                updatedAt = 100L,
            ),
            FavoriteEntityElo(
                entityKey = removedZeroKey,
                entityType = FavoriteEntityType.ALBUM.dbValue,
                displayName = "Delta LP",
                subtitle = "Band D",
                inPlaylist = true,
                playlistPosition = 3,
                representativeTrackId = "d1",
                elo = 1600.0,
                ratingDeviation = 150.0,
                baseElo = 1600.0,
                matchCount = 0,
                rankedSongCount = 0,
                totalAlbumTracks = 10,
                avgSongElo = 1600.0,
                updatedAt = 100L,
            ),
            FavoriteEntityElo(
                entityKey = promotedCandidateKey,
                entityType = FavoriteEntityType.ALBUM.dbValue,
                displayName = "Epsilon LP",
                subtitle = "Band E",
                inPlaylist = false,
                playlistPosition = null,
                elo = 1599.0,
                ratingDeviation = 140.0,
                baseElo = 1520.0,
                matchCount = 6,
                rankedSongCount = 2,
                totalAlbumTracks = 10,
                avgSongElo = 1620.0,
                updatedAt = 100L,
            ),
            FavoriteEntityElo(
                entityKey = keptArtistKey,
                entityType = FavoriteEntityType.ARTIST.dbValue,
                displayName = "Band A",
                inPlaylist = true,
                playlistPosition = 0,
                representativeTrackId = "a1",
                elo = 1888.0,
                ratingDeviation = 88.0,
                baseElo = 1800.0,
                matchCount = 20,
                rankedSongCount = 2,
                avgSongElo = 1710.0,
                updatedAt = 100L,
            ),
            FavoriteEntityElo(
                entityKey = removedArtistKey,
                entityType = FavoriteEntityType.ARTIST.dbValue,
                displayName = "Band D",
                inPlaylist = true,
                playlistPosition = 1,
                representativeTrackId = "d1",
                elo = 1650.0,
                ratingDeviation = 150.0,
                baseElo = 1650.0,
                matchCount = 0,
                rankedSongCount = 0,
                avgSongElo = 1650.0,
                updatedAt = 100L,
            ),
        )

        val libraryTracks = listOf(
            makeTrack("a1", "A1", listOf("Band A"), "Alpha LP", elo = 1720.0, albumTotalTracks = 10),
            makeTrack("a2", "A2", listOf("Band A"), "Alpha LP", elo = 1700.0, albumTotalTracks = 10),
            makeTrack("b1", "B1", listOf("Band B"), "Beta LP", elo = 1660.0, albumTotalTracks = 10),
            makeTrack("b2", "B2", listOf("Band B"), "Beta LP", elo = 1640.0, albumTotalTracks = 10),
            makeTrack("c1", "C1", listOf("Band C"), "Gamma LP", elo = 1610.0, albumTotalTracks = 10),
            makeTrack("c2", "C2", listOf("Band C"), "Gamma LP", elo = 1590.0, albumTotalTracks = 10),
            makeTrack("e1", "E1", listOf("Band E"), "Epsilon LP", elo = 1630.0, albumTotalTracks = 10),
            makeTrack("e2", "E2", listOf("Band E"), "Epsilon LP", elo = 1610.0, albumTotalTracks = 10),
        )

        // New Favorite Albums playlist: Beta moved to #0, Alpha moved to #1, Epsilon promoted to #2, Zeta newly added at #3.
        // Gamma & Delta were removed from the playlist.
        val updatedAlbumPlaylist = listOf(
            makePlaylistTrack("b2", "B2", listOf("Band B"), "Beta LP"),
            makePlaylistTrack("a1", "A1", listOf("Band A"), "Alpha LP"),
            makePlaylistTrack("e1", "E1", listOf("Band E"), "Epsilon LP"),
            makePlaylistTrack("f1", "F1", listOf("Band F"), "Zeta LP"),
        )

        // Pass null for favoriteArtistPlaylistTracks -> existing in-playlist artists must NOT be demoted or deleted!
        val plan = FavoriteEntitySeedingEngine.computeFavoritePlaylistSync(
            existingEntities = existingEntities,
            libraryTracks = libraryTracks,
            favoriteAlbumPlaylistTracks = updatedAlbumPlaylist,
            favoriteArtistPlaylistTracks = null,
            config = config,
            nowMs = 9999L,
        )

        val upsertedByKey = plan.toUpsert.associateBy { it.entityKey }

        // Alpha & Beta moved positions -> exact Elo, RD, baseElo, and matchCount preserved!
        val alpha = upsertedByKey[keptKey]!!
        assertEquals(1842.5, alpha.elo, 0.001)
        assertEquals(95.0, alpha.ratingDeviation, 0.001)
        assertEquals(1800.0, alpha.baseElo, 0.001)
        assertEquals(14, alpha.matchCount)
        assertTrue(alpha.inPlaylist)
        assertEquals(1, alpha.playlistPosition)

        val beta = upsertedByKey[movedKey]!!
        assertEquals(1765.0, beta.elo, 0.001)
        assertEquals(110.0, beta.ratingDeviation, 0.001)
        assertEquals(8, beta.matchCount)
        assertEquals(0, beta.playlistPosition)
        assertEquals("b2", beta.representativeTrackId)

        // Epsilon promoted from Candidate -> inPlaylist = true, exact Elo & matchCount preserved!
        val epsilon = upsertedByKey[promotedCandidateKey]!!
        assertTrue(epsilon.inPlaylist)
        assertEquals(2, epsilon.playlistPosition)
        assertEquals(1599.0, epsilon.elo, 0.001)
        assertEquals(140.0, epsilon.ratingDeviation, 0.001)
        assertEquals(6, epsilon.matchCount)

        // Zeta is brand new -> added inPlaylist = true at position 3
        val zeta = upsertedByKey[brandNewKey]!!
        assertTrue(zeta.inPlaylist)
        assertEquals(3, zeta.playlistPosition)
        assertEquals(0, zeta.matchCount)

        // Gamma removed from playlist but has library songs & matches -> demoted with Elo preserved!
        val gamma = upsertedByKey[removedWithSongsKey]!!
        assertFalse(gamma.inPlaylist)
        assertNull(gamma.playlistPosition)
        assertEquals(1690.0, gamma.elo, 0.001)
        assertEquals(125.0, gamma.ratingDeviation, 0.001)
        assertEquals(5, gamma.matchCount)

        // Delta removed from playlist with 0 songs & 0 matches -> queued for deletion
        assertTrue(removedZeroKey in plan.keysToDelete)
        assertFalse(removedWithSongsKey in plan.keysToDelete)

        // Artists playlist was null -> Band D (0 songs, 0 matches) must NOT be deleted or demoted!
        assertFalse(removedArtistKey in plan.keysToDelete)
        assertFalse(keptArtistKey in plan.keysToDelete)

        assertEquals(2, plan.addedToPlaylist) // Epsilon promoted + Zeta new
        assertEquals(2, plan.removedFromPlaylist) // Gamma + Delta
        assertEquals(2, plan.positionsUpdated) // Alpha + Beta
    }

    @Test
    fun favoritePlaylistSyncScopedByTargetTypeLeavesOtherEntityTypeUntouched() {
        val config = FavoriteEntitiesConfig(minSongsForAlbum = 2, minSongsForArtist = 2)
        val albumAKey = FavoriteEntityNormalizer.canonicalAlbumKey("Band A", "Alpha LP")
        val albumBKey = FavoriteEntityNormalizer.canonicalAlbumKey("Band B", "Beta LP")
        val artistAKey = FavoriteEntityNormalizer.canonicalArtistKey("Band A")
        val artistBKey = FavoriteEntityNormalizer.canonicalArtistKey("Band B")
        val artistNewKey = FavoriteEntityNormalizer.canonicalArtistKey("Band C")

        val existingEntities = listOf(
            FavoriteEntityElo(
                entityKey = albumAKey,
                entityType = FavoriteEntityType.ALBUM.dbValue,
                displayName = "Alpha LP",
                subtitle = "Band A",
                inPlaylist = true,
                playlistPosition = 0,
                representativeTrackId = "a1",
                elo = 1800.0,
                baseElo = 1800.0,
                matchCount = 4,
                rankedSongCount = 2,
                totalAlbumTracks = 10,
                avgSongElo = 1700.0,
                updatedAt = 100L,
            ),
            FavoriteEntityElo(
                entityKey = artistAKey,
                entityType = FavoriteEntityType.ARTIST.dbValue,
                displayName = "Band A",
                inPlaylist = true,
                playlistPosition = 0,
                representativeTrackId = "a1",
                elo = 1820.0,
                baseElo = 1800.0,
                matchCount = 5,
                rankedSongCount = 2,
                avgSongElo = 1700.0,
                updatedAt = 100L,
            ),
            FavoriteEntityElo(
                entityKey = artistBKey,
                entityType = FavoriteEntityType.ARTIST.dbValue,
                displayName = "Band B",
                inPlaylist = true,
                playlistPosition = 1,
                representativeTrackId = "b1",
                elo = 1650.0,
                baseElo = 1650.0,
                matchCount = 0,
                rankedSongCount = 0,
                avgSongElo = 1650.0,
                updatedAt = 100L,
            ),
        )

        val libraryTracks = listOf(
            makeTrack("a1", "A1", listOf("Band A"), "Alpha LP", elo = 1710.0, albumTotalTracks = 10),
            makeTrack("a2", "A2", listOf("Band A"), "Alpha LP", elo = 1690.0, albumTotalTracks = 10),
            makeTrack("b1", "B1", listOf("Band B"), "Beta LP", elo = 1660.0, albumTotalTracks = 10),
            makeTrack("b2", "B2", listOf("Band B"), "Beta LP", elo = 1640.0, albumTotalTracks = 10),
            makeTrack("c1", "C1", listOf("Band C"), "Gamma LP", elo = 1620.0, albumTotalTracks = 10),
            makeTrack("c2", "C2", listOf("Band C"), "Gamma LP", elo = 1600.0, albumTotalTracks = 10),
        )

        // Album-only sync: even if artist playlist tracks & new artist candidates exist, zero ARTIST rows are touched.
        val albumOnlyPlan = FavoriteEntitySeedingEngine.computeFavoritePlaylistSync(
            existingEntities = existingEntities,
            libraryTracks = libraryTracks,
            favoriteAlbumPlaylistTracks = listOf(
                makePlaylistTrack("a1", "A1", listOf("Band A"), "Alpha LP"),
                makePlaylistTrack("b1", "B1", listOf("Band B"), "Beta LP"),
            ),
            favoriteArtistPlaylistTracks = listOf(
                makePlaylistTrack("c1", "C1", listOf("Band C"), "Gamma LP"),
            ),
            config = config,
            nowMs = 5000L,
            targetType = FavoriteEntityType.ALBUM,
        )
        assertTrue(albumOnlyPlan.toUpsert.all { it.entityType == FavoriteEntityType.ALBUM.dbValue })
        assertTrue(albumOnlyPlan.keysToDelete.none { it.startsWith("artist:") })
        assertTrue(albumOnlyPlan.toUpsert.any { it.entityKey == albumBKey && it.inPlaylist })
        assertEquals(1, albumOnlyPlan.addedToPlaylist)
        assertEquals(0, albumOnlyPlan.removedFromPlaylist)

        // Artist-only sync: even if album playlist tracks & new album candidates exist, zero ALBUM rows are touched.
        val artistOnlyPlan = FavoriteEntitySeedingEngine.computeFavoritePlaylistSync(
            existingEntities = existingEntities,
            libraryTracks = libraryTracks,
            favoriteAlbumPlaylistTracks = listOf(
                makePlaylistTrack("b1", "B1", listOf("Band B"), "Beta LP"),
            ),
            favoriteArtistPlaylistTracks = listOf(
                makePlaylistTrack("a1", "A1", listOf("Band A"), "Alpha LP"),
                makePlaylistTrack("c1", "C1", listOf("Band C"), "Gamma LP"),
            ),
            config = config,
            nowMs = 5000L,
            targetType = FavoriteEntityType.ARTIST,
        )
        assertTrue(artistOnlyPlan.toUpsert.all { it.entityType == FavoriteEntityType.ARTIST.dbValue })
        assertTrue(artistOnlyPlan.keysToDelete.none { it.startsWith("album:") })
        assertTrue(artistOnlyPlan.toUpsert.any { it.entityKey == artistNewKey && it.inPlaylist })
        assertFalse(artistOnlyPlan.toUpsert.any { it.entityKey == albumBKey })
        assertEquals(1, artistOnlyPlan.addedToPlaylist)
        // Artist B had 2 library songs so it gets demoted rather than deleted, and counts as removed from playlist
        assertEquals(1, artistOnlyPlan.removedFromPlaylist)
    }
}


