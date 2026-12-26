package com.example

import com.example.data.api.NormalizedTrack
import com.example.data.db.TrackEloEntity
import com.example.data.store.SingleToAlbumMatchBasis
import com.example.data.store.StagedAuditAction
import com.example.data.store.StagedEditOp
import com.example.data.store.StagedTrackOp
import com.example.data.store.TrackIdMigrationSpec
import com.example.domain.EntityScoreCalculator
import com.example.domain.FavoriteEntityNormalizer
import com.example.domain.SingleToAlbumUpgradeEngine
import com.example.domain.StagedAuditCommitEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SingleToAlbumUpgradeTest {

    private fun normalized(
        id: String,
        name: String,
        artists: String = "G.E.M.",
        albumId: String? = "alb_$id",
        albumName: String = "Single",
        albumArtist: String = artists,
        albumType: String = "single",
        albumTotalTracks: Int? = 1,
        isrc: String? = null,
        durationMs: Long? = 240_000L,
    ) = NormalizedTrack(
        id = id,
        uri = "spotify:track:$id",
        name = name,
        artists = artists,
        artistNames = listOf(artists),
        albumName = albumName,
        albumArtist = albumArtist,
        albumId = albumId,
        albumTotalTracks = albumTotalTracks,
        albumType = albumType,
        albumImageUrl = "https://img.example/$albumId.jpg",
        isrc = isrc,
        durationMs = durationMs,
    )

    private fun trackEntity(
        id: String,
        title: String,
        artist: String = "G.E.M.",
        albumName: String? = "GLORIA - Single",
        albumType: String? = "single",
        albumTotalTracks: Int? = 1,
        isrc: String? = null,
        durationMs: Long? = 240_000L,
        resolvedAlbumId: String? = null,
        resolvedAlbumName: String? = null,
        resolvedAlbumArtist: String? = null,
        resolvedAlbumTotalTracks: Int? = null,
        elo: Double = 1650.0,
    ) = TrackEloEntity(
        trackId = id,
        uri = "spotify:track:$id",
        title = title,
        artist = artist,
        albumName = albumName,
        albumArtist = artist,
        albumId = "alb_$id",
        albumTotalTracks = albumTotalTracks,
        isrc = isrc,
        albumType = albumType,
        durationMs = durationMs,
        resolvedAlbumId = resolvedAlbumId,
        resolvedAlbumName = resolvedAlbumName,
        resolvedAlbumArtist = resolvedAlbumArtist,
        resolvedAlbumTotalTracks = resolvedAlbumTotalTracks,
        currentTier = 1,
        elo = elo,
        ratingDeviation = 90.0,
        baseElo = elo,
        matchCount = 12,
        playCount = 24,
        lastPlayedAt = 1_750_000_000_000L,
        updatedAt = 1_750_000_000_000L,
    )

    @Test
    fun `isSingleTrack classifies singles accurately without flagging albums or compilations`() {
        assertTrue(SingleToAlbumUpgradeEngine.isSingleTrack("single", 1, "GLORIA"))
        assertTrue(SingleToAlbumUpgradeEngine.isSingleTrack("", 2, "Some EP"))
        assertTrue(SingleToAlbumUpgradeEngine.isSingleTrack("", null, "GLORIA - Single"))
        assertFalse(SingleToAlbumUpgradeEngine.isSingleTrack("album", 14, "啟示錄"))
        assertFalse(SingleToAlbumUpgradeEngine.isSingleTrack("compilation", 2, "Best Hits"))
    }

    @Test
    fun `matchSingleToAlbumTrack prioritizes ISRC and rejects conflicting ISRCs`() {
        val single = normalized(
            id = "single_gloria",
            name = "GLORIA",
            albumName = "GLORIA - Single",
            isrc = "HKG012200001",
            durationMs = 245_000L,
        )
        val albumMatch = normalized(
            id = "album_gloria",
            name = "GLORIA (Album Version)",
            albumId = "revelation_lp",
            albumName = "啟示錄",
            albumType = "album",
            albumTotalTracks = 14,
            isrc = "hkg012200001",
            durationMs = 248_000L,
        )
        val conflict = albumMatch.copy(id = "other_recording", isrc = "HKG012299999")

        assertEquals(
            SingleToAlbumMatchBasis.ISRC,
            SingleToAlbumUpgradeEngine.matchSingleToAlbumTrack(single, albumMatch),
        )
        assertNull(SingleToAlbumUpgradeEngine.matchSingleToAlbumTrack(single, conflict))
    }

    @Test
    fun `matchSingleToAlbumTrack supports title artist duration fallback including CJK titles`() {
        val single = normalized(
            id = "single_cjk",
            name = "受難曲",
            albumName = "受難曲 - Single",
            isrc = null,
            durationMs = 212_000L,
        )
        val albumTrack = normalized(
            id = "album_cjk",
            name = "受難曲",
            albumId = "revelation_lp",
            albumName = "啟示錄",
            albumType = "album",
            albumTotalTracks = 14,
            isrc = null,
            durationMs = 215_500L,
        )
        val tooLong = albumTrack.copy(id = "too_long", durationMs = 225_000L)

        assertEquals(
            SingleToAlbumMatchBasis.TITLE_DURATION,
            SingleToAlbumUpgradeEngine.matchSingleToAlbumTrack(single, albumTrack),
        )
        assertNull(SingleToAlbumUpgradeEngine.matchSingleToAlbumTrack(single, tooLong))
    }

    @Test
    fun `matchSingleToAlbumTrack rejects compilations singles and variant mismatches`() {
        val single = normalized(
            id = "s1",
            name = "GLORIA",
            albumName = "GLORIA - Single",
            isrc = null,
            durationMs = 240_000L,
        )
        val compilation = normalized(
            id = "c1",
            name = "GLORIA",
            albumName = "Greatest Hits",
            albumType = "compilation",
            albumTotalTracks = 20,
            durationMs = 240_000L,
        )
        val cjkComp = compilation.copy(id = "c2", albumName = "鄧紫棋 精選合輯", albumType = "album")
        val variousArtists = compilation.copy(
            id = "c3",
            albumName = "Mandopop Anthems",
            albumType = "album",
            albumArtist = "Various Artists",
        )
        val liveVersion = normalized(
            id = "l1",
            name = "GLORIA (Live)",
            albumName = "啟示錄 Live",
            albumType = "album",
            albumTotalTracks = 14,
            durationMs = 240_000L,
        )
        val remixVersion = liveVersion.copy(id = "r1", name = "GLORIA - Club Remix", albumName = "啟示錄")
        val anotherSingle = liveVersion.copy(id = "s2", name = "GLORIA", albumName = "GLORIA", albumType = "single", albumTotalTracks = 1)

        assertNull(SingleToAlbumUpgradeEngine.matchSingleToAlbumTrack(single, compilation))
        assertNull(SingleToAlbumUpgradeEngine.matchSingleToAlbumTrack(single, cjkComp))
        assertNull(SingleToAlbumUpgradeEngine.matchSingleToAlbumTrack(single, variousArtists))
        assertNull(SingleToAlbumUpgradeEngine.matchSingleToAlbumTrack(single, liveVersion))
        assertNull(SingleToAlbumUpgradeEngine.matchSingleToAlbumTrack(single, remixVersion))
        assertNull(SingleToAlbumUpgradeEngine.matchSingleToAlbumTrack(single, anotherSingle))
    }

    @Test
    fun `chooseBestAlbumCandidate prefers ISRC and standard edition over deluxe`() {
        val single = normalized(id = "s1", name = "Gloria", isrc = "USABC01", durationMs = 200_000L)
        val heuristicStd = normalized(
            id = "a1",
            name = "Gloria",
            albumName = "Revelation",
            albumType = "album",
            albumTotalTracks = 14,
            isrc = null,
            durationMs = 200_000L,
        )
        val isrcDeluxe = heuristicStd.copy(
            id = "a2",
            albumName = "Revelation (Deluxe Edition)",
            albumTotalTracks = 18,
            isrc = "USABC01",
        )
        val isrcStd = isrcDeluxe.copy(
            id = "a3",
            albumName = "Revelation",
            albumTotalTracks = 14,
        )

        val picked = SingleToAlbumUpgradeEngine.chooseBestAlbumCandidate(
            single,
            listOf(heuristicStd, isrcDeluxe, isrcStd),
        )
        assertNotNull(picked)
        assertEquals("a3", picked!!.first.id)
        assertEquals(SingleToAlbumMatchBasis.ISRC, picked.second)
    }

    @Test
    fun `resolvedAlbum fields unify singles into one parent album key and total track count`() {
        val single1 = trackEntity(
            id = "s1",
            title = "GLORIA",
            albumName = "GLORIA - Single",
            albumTotalTracks = 1,
            resolvedAlbumId = "rev_lp",
            resolvedAlbumName = "啟示錄",
            resolvedAlbumArtist = "G.E.M.",
            resolvedAlbumTotalTracks = 14,
        )
        val single2 = trackEntity(
            id = "s2",
            title = "受難曲",
            albumName = "受難曲 - Single",
            albumTotalTracks = 1,
            resolvedAlbumId = "rev_lp",
            resolvedAlbumName = "啟示錄",
            resolvedAlbumArtist = "G.E.M.",
            resolvedAlbumTotalTracks = 14,
        )
        val albumKey1 = FavoriteEntityNormalizer.canonicalAlbumKeyForTrack(single1)
        val albumKey2 = FavoriteEntityNormalizer.canonicalAlbumKeyForTrack(single2)

        assertNotNull(albumKey1)
        assertEquals(albumKey1, albumKey2)
        assertEquals(14, EntityScoreCalculator.resolveTotalAlbumTracks(listOf(single1, single2)))
    }

    @Test
    fun `backfillTrackMetadataFromSnapshots fills missing fields without overwriting Elo`() {
        val existing = trackEntity(
            id = "t1",
            title = "GLORIA",
            isrc = null,
            albumType = null,
            durationMs = null,
            elo = 1789.5,
        )
        val snap = normalized(
            id = "t1",
            name = "GLORIA",
            isrc = "hkg012200001",
            albumType = "single",
            durationMs = 245_000L,
        )

        val updated = SingleToAlbumUpgradeEngine.backfillTrackMetadataFromSnapshots(
            dbTracks = listOf(existing),
            snapshotTracks = listOf(snap),
        )
        assertEquals(1, updated.size)
        assertEquals("HKG012200001", updated[0].isrc)
        assertEquals("single", updated[0].albumType)
        assertEquals(245_000L, updated[0].durationMs)
        assertEquals(1789.5, updated[0].elo, 0.001)
    }

    @Test
    fun `findUpgradesLocalPass marks duplicate-in-same-playlist upgrades accurately`() {
        val single = normalized(id = "s_gloria", name = "GLORIA", isrc = "HKG012200001")
        val album = normalized(
            id = "lp_gloria",
            name = "GLORIA",
            albumId = "rev_lp",
            albumName = "啟示錄",
            albumType = "album",
            albumTotalTracks = 14,
            isrc = "HKG012200001",
        )
        val occ = SingleToAlbumUpgradeEngine.TierTrackEntry(
            tierKey = "tier1",
            tierLabel = "Tier 1",
            tierPlaylistId = "pl_t1",
            track = single,
        )

        val withDup = SingleToAlbumUpgradeEngine.findUpgradesLocalPass(
            singleOccurrences = listOf(occ),
            studioAlbumPool = listOf(album),
            trackIdsByTierKey = mapOf("tier1" to setOf("s_gloria", "lp_gloria")),
        )
        assertEquals(1, withDup.size)
        assertTrue(withDup[0].isAlbumTrackAlreadyInPlaylist)

        val withoutDup = SingleToAlbumUpgradeEngine.findUpgradesLocalPass(
            singleOccurrences = listOf(occ),
            studioAlbumPool = listOf(album),
            trackIdsByTierKey = mapOf("tier1" to setOf("s_gloria")),
        )
        assertEquals(1, withoutDup.size)
        assertFalse(withoutDup[0].isAlbumTrackAlreadyInPlaylist)
    }

    @Test
    fun `StagedAuditCommitEngine plans swap add-before-remove and preserves migration specs`() {
        val single = normalized(id = "s_gloria", name = "GLORIA", isrc = "HKG012200001")
        val album = normalized(
            id = "lp_gloria",
            name = "GLORIA",
            albumId = "rev_lp",
            albumName = "啟示錄",
            albumType = "album",
            albumTotalTracks = 14,
            isrc = "HKG012200001",
        )
        val action = StagedAuditAction(
            id = "act_1",
            summary = "Swap GLORIA",
            operations = listOf(
                StagedTrackOp(StagedEditOp.ADD_TO_PLAYLIST, "pl_t1", "Tier 1", album),
                StagedTrackOp(StagedEditOp.REMOVE_FROM_PLAYLIST, "pl_t1", "Tier 1", single),
            ),
            trackMigrations = listOf(TrackIdMigrationSpec(single.id, album)),
        )

        val plan = StagedAuditCommitEngine.buildCommitPlan(listOf(action))
        assertEquals(1, plan.playlistAdds.size)
        assertEquals(1, plan.playlistRemoves.size)
        assertEquals("lp_gloria", plan.playlistAdds.first().tracks.first().id)
        assertEquals("s_gloria", plan.playlistRemoves.first().tracks.first().id)
        assertEquals(1, action.trackMigrations.size)
        assertEquals("s_gloria", action.trackMigrations.first().oldTrackId)
    }

    @Test
    fun `StagedAuditCommitEngine plans conditional Liked Songs swaps with dedup and local exclusion`() {
        val single = normalized(id = "s_gloria", name = "GLORIA", isrc = "HKG012200001")
        val album = normalized(
            id = "lp_gloria",
            name = "GLORIA",
            albumId = "rev_lp",
            albumName = "啟示錄",
            albumType = "album",
            albumTotalTracks = 14,
            isrc = "HKG012200001",
        )
        val localSingle = single.copy(
            id = "local_1",
            uri = "spotify:local:Artist:Album:GLORIA:240",
            isLocal = true,
        )

        val actions = listOf(
            StagedAuditAction(
                id = "act_tier1",
                summary = "Swap GLORIA in Tier 1 & Cumulative",
                operations = listOf(
                    StagedTrackOp(StagedEditOp.ADD_TO_PLAYLIST, "pl_t1", "Tier 1", album),
                    StagedTrackOp(StagedEditOp.REMOVE_FROM_PLAYLIST, "pl_t1", "Tier 1", single),
                    StagedTrackOp(StagedEditOp.ADD_TO_PLAYLIST, "pl_c12", "Tier 1+2", album),
                    StagedTrackOp(StagedEditOp.REMOVE_FROM_PLAYLIST, "pl_c12", "Tier 1+2", single),
                ),
                trackMigrations = listOf(
                    TrackIdMigrationSpec(
                        oldTrackId = single.id,
                        newTrack = album,
                        oldTrack = single,
                        swapInLikedSongsIfPresent = true,
                    ),
                ),
            ),
            // Duplicate swap for same single (e.g. staged from another tier) + local single swap
            StagedAuditAction(
                id = "act_dup",
                summary = "Swap duplicate & local",
                operations = emptyList(),
                trackMigrations = listOf(
                    TrackIdMigrationSpec(
                        oldTrackId = single.id,
                        newTrack = album,
                        oldTrack = single,
                        swapInLikedSongsIfPresent = true,
                    ),
                    TrackIdMigrationSpec(
                        oldTrackId = localSingle.id,
                        newTrack = album,
                        oldTrack = localSingle,
                        swapInLikedSongsIfPresent = true,
                    ),
                ),
            ),
        )

        val plan = StagedAuditCommitEngine.buildCommitPlan(actions)
        assertTrue(plan.hasAnyWork)
        assertEquals(2, plan.playlistAdds.size)
        assertEquals(2, plan.playlistRemoves.size)
        // Deduplicated by oldTrackId and local single excluded
        assertEquals(1, plan.conditionalLikedSwaps.size)
        assertEquals(single.id, plan.conditionalLikedSwaps.first().oldTrackId)
        assertEquals(album.id, plan.conditionalLikedSwaps.first().newTrack.id)
        // 2 playlist adds + 2 playlist removes + 1 Liked contains check + up to 1 add + 1 remove = 7 estimated calls
        assertEquals(7, plan.estimatedApiCalls)
    }

    @Test
    fun `StagedAuditCommitEngine hasAnyWork is true when only conditional Liked swaps exist`() {
        val single = normalized(id = "s_only", name = "Solo")
        val album = normalized(id = "a_only", name = "Solo", albumType = "album", albumTotalTracks = 10)
        val action = StagedAuditAction(
            id = "act_liked_only",
            summary = "Swap in Liked Songs only",
            operations = emptyList(),
            trackMigrations = listOf(
                TrackIdMigrationSpec(
                    oldTrackId = single.id,
                    newTrack = album,
                    oldTrack = single,
                    swapInLikedSongsIfPresent = true,
                ),
            ),
        )

        val plan = StagedAuditCommitEngine.buildCommitPlan(listOf(action))
        assertEquals(0, plan.totalNetOps)
        assertTrue(plan.hasAnyWork)
        assertEquals(1, plan.conditionalLikedSwaps.size)
    }

    @Test
    fun `buildLikedSongsContainsUrl encodes comma-separated Spotify track URIs`() {
        val client = com.example.data.api.SpotifyApiClient(
            okHttpClient = okhttp3.OkHttpClient(),
            moshi = com.squareup.moshi.Moshi.Builder().build(),
        )
        val url = client.buildLikedSongsContainsUrl(
            listOf("spotify:track:aaa", "spotify:track:bbb"),
        )
        assertEquals(
            "https://api.spotify.com/v1/me/library/contains?uris=spotify%3Atrack%3Aaaa,spotify%3Atrack%3Abbb",
            url,
        )
    }
}
