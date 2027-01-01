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
import com.example.domain.VersionDuplicateDetector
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

    @Test
    fun `waterfall FIND YOU tagged as album matches Revelation LP while real LP title track does not match Deluxe`() {
        // Spotify auto-tags 7-10 track waterfall single releases as album_type = "album"
        val findYouWaterfall = normalized(
            id = "1cSuF35MfG123mcf2CNrmK",
            name = "FIND YOU",
            artists = "G.E.M.",
            albumId = "waterfall_find_you",
            albumName = "FIND YOU",
            albumType = "album",
            albumTotalTracks = 10,
            isrc = null,
            durationMs = 256_000L,
        )
        val revelationTrack = normalized(
            id = "lp_find_you",
            name = "FIND YOU",
            artists = "G.E.M.",
            albumId = "4uO5m2nHREvFrTeR7rOCDx",
            albumName = "啓示錄",
            albumType = "album",
            albumTotalTracks = 14,
            isrc = null,
            durationMs = 256_000L,
        )

        assertTrue(SingleToAlbumUpgradeEngine.isCandidateSingleOrWaterfall(findYouWaterfall))
        val matchBasis = SingleToAlbumUpgradeEngine.matchSingleToAlbumTrack(findYouWaterfall, revelationTrack)
        assertEquals(SingleToAlbumMatchBasis.TITLE_DURATION, matchBasis)

        // Real LP title track (9 tracks) must NOT match its own Deluxe Edition (14 tracks)
        val purpleRainLp = normalized(
            id = "pr_std",
            name = "Purple Rain",
            artists = "Prince",
            albumId = "pr_alb_std",
            albumName = "Purple Rain",
            albumType = "album",
            albumTotalTracks = 9,
            isrc = "USWB18400001",
            durationMs = 520_000L,
        )
        val purpleRainDeluxe = normalized(
            id = "pr_dlx",
            name = "Purple Rain",
            artists = "Prince",
            albumId = "pr_alb_dlx",
            albumName = "Purple Rain (Deluxe Edition)",
            albumType = "album",
            albumTotalTracks = 14,
            isrc = "USWB18400001",
            durationMs = 520_000L,
        )
        assertNull(SingleToAlbumUpgradeEngine.matchSingleToAlbumTrack(purpleRainLp, purpleRainDeluxe))
    }

    @Test
    fun `buildSearchQueries keeps queries lean and short-circuits fallback when hits exist`() {
        val findYou = normalized(
            id = "1cSuF35MfG123mcf2CNrmK",
            name = "FIND YOU",
            artists = "G.E.M.",
            albumName = "FIND YOU",
            albumType = "single",
            albumTotalTracks = 1,
            isrc = null,
        )
        val gemQueries = SingleToAlbumUpgradeEngine.buildSearchQueries(findYou)
        assertEquals(listOf("FIND YOU G.E.M.", "FIND YOU GEM"), gemQueries)

        val cleanArtistTrack = normalized(
            id = "ts_1",
            name = "Cruel Summer",
            artists = "Taylor Swift",
            albumName = "Cruel Summer",
            albumType = "single",
            albumTotalTracks = 1,
            isrc = "USUG11901472",
        )
        val tsQueries = SingleToAlbumUpgradeEngine.buildSearchQueries(cleanArtistTrack)
        assertEquals(listOf("isrc:USUG11901472", "Cruel Summer Taylor Swift"), tsQueries)

        // Short-circuit: stop after 1 API call whenever Spotify already returned hits
        assertFalse(SingleToAlbumUpgradeEngine.shouldTryNextFallbackQuery(queryIndex = 0, previousHitCount = 4))
        assertFalse(SingleToAlbumUpgradeEngine.shouldTryNextFallbackQuery(queryIndex = 1, previousHitCount = 1))
        // Only fall back when the previous query returned 0 hits
        assertTrue(SingleToAlbumUpgradeEngine.shouldTryNextFallbackQuery(queryIndex = 0, previousHitCount = 0))
        assertTrue(SingleToAlbumUpgradeEngine.shouldTryNextFallbackQuery(queryIndex = 1, previousHitCount = 0))
        assertFalse(SingleToAlbumUpgradeEngine.shouldTryNextFallbackQuery(queryIndex = 2, previousHitCount = 0))
    }

    @Test
    fun `chooseBestAlbumCandidate prefers album already in user library on tie`() {
        val findYouSingle = normalized(
            id = "1cSuF35MfG123mcf2CNrmK",
            name = "FIND YOU",
            artists = "G.E.M.",
            albumName = "FIND YOU",
            albumType = "single",
            albumTotalTracks = 1,
            isrc = null,
            durationMs = 256_000L,
        )
        val spanishEdition = normalized(
            id = "es_find_you",
            name = "FIND YOU",
            artists = "G.E.M.",
            albumId = "alb_revelacion",
            albumName = "Revelación",
            albumType = "album",
            albumTotalTracks = 14,
            isrc = null,
            durationMs = 256_000L,
        )
        val mandarinEdition = normalized(
            id = "zh_find_you",
            name = "FIND YOU",
            artists = "G.E.M.",
            albumId = "4uO5m2nHREvFrTeR7rOCDx",
            albumName = "啓示錄",
            albumType = "album",
            albumTotalTracks = 14,
            isrc = null,
            durationMs = 256_000L,
        )
        val preferredKey = FavoriteEntityNormalizer.canonicalAlbumKey("G.E.M.", "啓示錄")!!
        val chosen = SingleToAlbumUpgradeEngine.chooseBestAlbumCandidate(
            single = findYouSingle,
            pool = listOf(spanishEdition, mandarinEdition),
            preferredAlbumKeys = setOf(preferredKey),
        )
        assertNotNull(chosen)
        assertEquals("4uO5m2nHREvFrTeR7rOCDx", chosen!!.first.albumId)
    }

    @Test
    fun `mergeTrackWithDbMetadata restores missing albumType and totalTracks from DB`() {
        val staleCached = normalized(
            id = "1cSuF35MfG123mcf2CNrmK",
            name = "FIND YOU",
            artists = "G.E.M.",
            albumId = null,
            albumName = "FIND YOU",
            albumType = "",
            albumTotalTracks = null,
            isrc = null,
            durationMs = null,
        )
        val dbRow = trackEntity(
            id = "1cSuF35MfG123mcf2CNrmK",
            title = "FIND YOU",
            artist = "G.E.M.",
            albumName = "FIND YOU",
            albumType = "single",
            albumTotalTracks = 1,
            isrc = "HKA972201000",
            durationMs = 256_000L,
        )
        val merged = SingleToAlbumUpgradeEngine.mergeTrackWithDbMetadata(staleCached, dbRow)
        assertEquals("single", merged.albumType)
        assertEquals(1, merged.albumTotalTracks)
        assertEquals("HKA972201000", merged.isrc)
        assertEquals(256_000L, merged.durationMs)
    }

    @Test
    fun `AlbumUpgradeStore clearUnmatchedChecked keeps matched and dismissed singles cached`() =
        kotlinx.coroutines.runBlocking {
            val tmpFile = java.io.File.createTempFile("album_upgrade_store_test", ".json")
            tmpFile.deleteOnExit()
            tmpFile.delete()
            val store = com.example.data.store.AlbumUpgradeStore(
                cacheFile = tmpFile,
                moshi = com.squareup.moshi.Moshi.Builder().build(),
            )
            val matchedSingle = normalized(id = "s_matched", name = "FIND YOU")
            val albumTrack = normalized(
                id = "lp_matched",
                name = "FIND YOU",
                albumId = "4uO5m2nHREvFrTeR7rOCDx",
                albumName = "啓示錄",
                albumType = "album",
                albumTotalTracks = 14,
            )
            val candidate = com.example.data.store.SingleToAlbumCandidate(
                id = "s_matched:tier1:lp_matched",
                singleTrack = matchedSingle,
                albumTrack = albumTrack,
                matchBasis = SingleToAlbumMatchBasis.TITLE_DURATION,
                tierKey = "tier1",
                tierLabel = "Tier 1",
                targetAlbumCanonicalKey = "album:g e m::啓示錄",
            )
            store.saveScanResult(
                candidates = listOf(candidate),
                newlyCheckedSingleIds = setOf("s_matched", "s_dismissed", "s_unmatched_1", "s_unmatched_2"),
            )
            store.setDismissed("s_dismissed", true)

            val afterClear = store.clearUnmatchedChecked()
            assertEquals(setOf("s_matched", "s_dismissed"), afterClear.checkedSingleIds.toSet())
            assertEquals(1, afterClear.candidates.size)
        }

    @Test
    fun `dismissed album upgrades stay cached in checkedSingleIds and isolate to Dismissed view`() =
        kotlinx.coroutines.runBlocking {
            val tmpFile = java.io.File.createTempFile("album_upgrade_dismiss_test", ".json")
            tmpFile.deleteOnExit()
            tmpFile.delete()
            val store = com.example.data.store.AlbumUpgradeStore(
                cacheFile = tmpFile,
                moshi = com.squareup.moshi.Moshi.Builder().build(),
            )
            val s1 = normalized(id = "s_keep", name = "FIND YOU")
            val s2 = normalized(id = "s_dismiss", name = "GLORIA")
            val album = normalized(
                id = "lp_1",
                name = "FIND YOU",
                albumId = "4uO5m2nHREvFrTeR7rOCDx",
                albumName = "啓示錄",
                albumType = "album",
                albumTotalTracks = 14,
            )
            val c1 = com.example.data.store.SingleToAlbumCandidate(
                id = "s_keep:tier1:lp_1",
                singleTrack = s1,
                albumTrack = album,
                matchBasis = SingleToAlbumMatchBasis.TITLE_DURATION,
                tierKey = "tier1",
                tierLabel = "Tier 1",
                targetAlbumCanonicalKey = "album:g e m::啓示錄",
            )
            val c2 = c1.copy(
                id = "s_dismiss:tier1:lp_2",
                singleTrack = s2,
                albumTrack = album.copy(id = "lp_2", name = "GLORIA"),
            )
            store.saveScanResult(candidates = listOf(c1, c2), newlyCheckedSingleIds = emptySet())

            val afterDismiss = store.setDismissed("s_dismiss", true)
            assertTrue("s_dismiss" in afterDismiss.checkedSingleIds)
            assertTrue("s_dismiss" in afterDismiss.dismissedSingleIds)

            // Active view shows only non-dismissed; Dismissed view shows only dismissed
            val activeState = com.example.ui.audit.AlbumUpgradeUiState(
                candidates = afterDismiss.candidates,
                showDismissed = false,
            )
            val dismissedState = activeState.copy(showDismissed = true)
            assertEquals(listOf("s_keep"), activeState.visibleGroups("", emptySet()).flatMap { it.candidates }.map { it.singleTrack.id })
            assertEquals(listOf("s_dismiss"), dismissedState.visibleGroups("", emptySet()).flatMap { it.candidates }.map { it.singleTrack.id })

            // Staging a swap hides its card from the list; cancelling restores it
            assertTrue(activeState.visibleGroups("", setOf("s_keep")).isEmpty())
            assertEquals(0, activeState.unstagedActiveSingleCount(setOf("s_keep")))
            assertEquals(1, activeState.stagedMatchingSingleCount(setOf("s_keep")))
            assertEquals(listOf("s_keep"), activeState.visibleGroups("", emptySet()).flatMap { it.candidates }.map { it.singleTrack.id })

            // Subsequent scan preserves dismissed flag and checked status
            val afterNextScan = store.saveScanResult(
                candidates = listOf(c1, c2.copy(isDismissed = false)),
                newlyCheckedSingleIds = setOf("s_keep"),
            )
            assertTrue(afterNextScan.candidates.first { it.singleTrack.id == "s_dismiss" }.isDismissed)
            assertTrue("s_dismiss" in afterNextScan.checkedSingleIds)
        }

    @Test
    fun `matchSingleToAlbumTrack rejects same-album duplicates with null or equal track counts like Under Caffeine`() {
        val single = normalized(
            id = "uc_single",
            name = "Under Caffeine",
            artists = "Stella Jang",
            albumId = "uc_alb_1",
            albumName = "Under Caffeine",
            albumType = "single",
            albumTotalTracks = 1,
            isrc = "KRA381900001",
            durationMs = 192_000L,
        )
        val sameTitleNullTracks = normalized(
            id = "uc_dup_null",
            name = "Under Caffeine",
            artists = "Stella Jang",
            albumId = "uc_alb_2",
            albumName = "Under Caffeine",
            albumType = "album",
            albumTotalTracks = null,
            isrc = "KRA381900001",
            durationMs = 192_000L,
        )
        val sameTitleOneTrack = sameTitleNullTracks.copy(id = "uc_dup_1", albumTotalTracks = 1)
        val sameTitleThreeTracks = sameTitleNullTracks.copy(id = "uc_dup_3", albumTotalTracks = 3)
        val sameAlbumId = sameTitleNullTracks.copy(id = "uc_same_id", albumId = "uc_alb_1", albumTotalTracks = 10)
        val trueSelfTitledLp = sameTitleNullTracks.copy(id = "uc_real_lp", albumTotalTracks = 10)

        assertNull(SingleToAlbumUpgradeEngine.matchSingleToAlbumTrack(single, sameTitleNullTracks))
        assertNull(SingleToAlbumUpgradeEngine.matchSingleToAlbumTrack(single, sameTitleOneTrack))
        assertNull(SingleToAlbumUpgradeEngine.matchSingleToAlbumTrack(single, sameTitleThreeTracks))
        assertNull(SingleToAlbumUpgradeEngine.matchSingleToAlbumTrack(single, sameAlbumId))
        assertEquals(
            SingleToAlbumMatchBasis.ISRC,
            SingleToAlbumUpgradeEngine.matchSingleToAlbumTrack(single, trueSelfTitledLp),
        )
    }

    @Test
    fun `filterEligibleCandidates requires at least one other distinct song from the target album in library`() {
        val singleA = normalized(
            id = "s_a",
            name = "FIND YOU",
            artists = "G.E.M.",
            albumId = "s_a_alb",
            albumName = "FIND YOU",
            albumType = "single",
            albumTotalTracks = 1,
            isrc = "HKA972201001",
            durationMs = 256_000L,
        )
        val albumA = normalized(
            id = "lp_a",
            name = "FIND YOU",
            artists = "G.E.M.",
            albumId = "revelation_lp",
            albumName = "啓示錄",
            albumType = "album",
            albumTotalTracks = 14,
            isrc = "HKA972201001",
            durationMs = 256_000L,
        )
        val singleB = singleA.copy(
            id = "s_b",
            name = "GLORIA",
            albumId = "s_b_alb",
            albumName = "GLORIA",
            isrc = "HKA972201002",
        )
        val albumB = albumA.copy(
            id = "lp_b",
            name = "GLORIA",
            isrc = "HKA972201002",
        )
        val otherSongOnAlbum = trackEntity(
            id = "lp_other",
            title = "少年與海",
            artist = "G.E.M.",
            albumName = "啓示錄",
            albumType = "album",
            albumTotalTracks = 14,
        ).copy(albumId = "revelation_lp")

        val candA_t1 = com.example.data.store.SingleToAlbumCandidate(
            id = "s_a:tier1:lp_a",
            singleTrack = singleA,
            albumTrack = albumA,
            matchBasis = SingleToAlbumMatchBasis.ISRC,
            tierKey = "tier1",
            tierLabel = "Tier 1",
            targetAlbumCanonicalKey = FavoriteEntityNormalizer.canonicalAlbumKey("G.E.M.", "啓示錄")!!,
        )
        val candA_t2 = candA_t1.copy(id = "s_a:tier2:lp_a", tierKey = "tier2", tierLabel = "Tier 2")
        val candB = candA_t1.copy(id = "s_b:tier1:lp_b", singleTrack = singleB, albumTrack = albumB)

        // Same single appearing in Tier 1 & Tier 2 is NOT two distinct songs
        assertTrue(SingleToAlbumUpgradeEngine.filterEligibleCandidates(listOf(candA_t1, candA_t2), emptyList()).isEmpty())

        // Same song already present as its own album version (lp_a) does NOT count as "another song"
        val sameSongOnLp = trackEntity(
            id = "lp_a",
            title = "FIND YOU",
            artist = "G.E.M.",
            albumName = "啓示錄",
            albumType = "album",
            albumTotalTracks = 14,
        ).copy(albumId = "revelation_lp")
        assertTrue(SingleToAlbumUpgradeEngine.filterEligibleCandidates(listOf(candA_t1), listOf(sameSongOnLp)).isEmpty())

        // Eligible when another actual album song is in library
        assertEquals(
            listOf("s_a"),
            SingleToAlbumUpgradeEngine.filterEligibleCandidates(listOf(candA_t1), listOf(otherSongOnAlbum))
                .map { it.singleTrack.id },
        )

        // Eligible when another distinct single candidate maps to the same target album
        assertEquals(
            listOf("s_a", "s_b"),
            SingleToAlbumUpgradeEngine.filterEligibleCandidates(listOf(candA_t1, candB), emptyList())
                .map { it.singleTrack.id },
        )

        // Invalid cached same-album duplicate is filtered out immediately even with another album song
        val badCached = candA_t1.copy(
            albumTrack = albumA.copy(albumName = "FIND YOU", albumTotalTracks = null),
        )
        assertTrue(
            SingleToAlbumUpgradeEngine.filterEligibleCandidates(listOf(badCached), listOf(otherSongOnAlbum))
                .isEmpty(),
        )
    }

    @Test
    fun `isrc search falls through to title artist and tight duration matches alternate-ISRC EP folds`() {
        // An isrc: search returning 1 hit (only the single/EP itself) must fall through to "Title Artist"
        assertTrue(
            SingleToAlbumUpgradeEngine.shouldTryNextFallbackQuery(
                queryIndex = 0,
                previousHitCount = 1,
                wasIsrcQuery = true,
            ),
        )
        // Non-ISRC search returning hits still short-circuits
        assertFalse(
            SingleToAlbumUpgradeEngine.shouldTryNextFallbackQuery(
                queryIndex = 0,
                previousHitCount = 2,
                wasIsrcQuery = false,
            ),
        )

        // 6-track mini-album/EP track folded into a 13-track studio LP under a different ISRC (±1s duration)
        val epTrack = normalized(
            id = "ep_touch",
            name = "Touch",
            artists = "miss A",
            albumId = "ep_touch_alb",
            albumName = "Touch",
            albumType = "album",
            albumTotalTracks = 6,
            isrc = "US5TA1200001",
            durationMs = 238_000L,
        )
        val lpTrackSameMaster = normalized(
            id = "lp_hush_touch",
            name = "Touch",
            artists = "miss A",
            albumId = "lp_hush_alb",
            albumName = "Hush",
            albumType = "album",
            albumTotalTracks = 13,
            isrc = "US5TA1300099",
            durationMs = 239_200L,
        )
        val lpTrackDifferentMaster = lpTrackSameMaster.copy(
            id = "lp_hush_alt",
            durationMs = 243_000L, // 5s apart with conflicting ISRC -> still rejected
        )

        assertTrue(SingleToAlbumUpgradeEngine.isSmallReleaseCandidateForLocalPass(epTrack))
        assertEquals(
            SingleToAlbumMatchBasis.TITLE_DURATION,
            SingleToAlbumUpgradeEngine.matchSingleToAlbumTrack(epTrack, lpTrackSameMaster),
        )
        assertNull(SingleToAlbumUpgradeEngine.matchSingleToAlbumTrack(epTrack, lpTrackDifferentMaster))

        // 0-API local pass links the 6-track mini-album track directly into the 13-track studio LP
        val occ = SingleToAlbumUpgradeEngine.TierTrackEntry(
            tierKey = "tier1",
            tierLabel = "Tier 1",
            tierPlaylistId = "pl_t1",
            track = epTrack,
        )
        val localMatches = SingleToAlbumUpgradeEngine.findUpgradesLocalPass(
            singleOccurrences = listOf(occ),
            studioAlbumPool = listOf(lpTrackSameMaster),
            trackIdsByTierKey = mapOf("tier1" to setOf("ep_touch")),
        )
        assertEquals(1, localMatches.size)
        assertEquals("lp_hush_touch", localMatches.first().albumTrack.id)
    }

    @Test
    fun `chooseStandardEditionAlbum picks non-deluxe LP and verifies tracks on standard tracklist`() {
        val deluxe = com.example.data.api.NormalizedAlbum(
            id = "alb_dlx_29",
            name = "Songs About Jane: 10th Anniversary Edition",
            albumArtist = "Maroon 5",
            albumType = "album",
            totalTracks = 29,
        )
        val standard12 = com.example.data.api.NormalizedAlbum(
            id = "alb_std_12",
            name = "Songs About Jane",
            albumArtist = "Maroon 5",
            albumType = "album",
            totalTracks = 12,
        )
        val compilation = com.example.data.api.NormalizedAlbum(
            id = "alb_comp",
            name = "Songs About Jane",
            albumArtist = "Maroon 5",
            albumType = "compilation",
            totalTracks = 12,
        )
        val ep = com.example.data.api.NormalizedAlbum(
            id = "alb_ep",
            name = "Songs About Jane",
            albumArtist = "Maroon 5",
            albumType = "single",
            totalTracks = 3,
        )

        val chosen = SingleToAlbumUpgradeEngine.chooseStandardEditionAlbum(
            baseAlbumName = "Songs About Jane",
            albumArtist = "Maroon 5",
            deluxeTrackCount = 29,
            candidates = listOf(deluxe, compilation, ep, standard12),
        )
        assertNotNull(chosen)
        assertEquals("alb_std_12", chosen!!.id)
        assertEquals(12, chosen.totalTracks)

        val savedCoreTrack = normalized(
            id = "t_this_love",
            name = "This Love",
            artists = "Maroon 5",
            albumId = "alb_dlx_29",
            albumName = "Songs About Jane: 10th Anniversary Edition",
            albumType = "album",
            albumTotalTracks = 29,
            isrc = "USOCT0200001",
            durationMs = 206_000L,
        )
        val savedBonusDemo = normalized(
            id = "t_demo",
            name = "This Love - Demo",
            artists = "Maroon 5",
            albumId = "alb_dlx_29",
            albumName = "Songs About Jane: 10th Anniversary Edition",
            albumType = "album",
            albumTotalTracks = 29,
            isrc = "USOCT1200099",
            durationMs = 195_000L,
        )
        val stdTrack = normalized(
            id = "std_this_love",
            name = "This Love",
            artists = "Maroon 5",
            albumId = "alb_std_12",
            albumName = "Songs About Jane",
            albumType = "album",
            albumTotalTracks = 12,
            isrc = "USOCT0200001",
            durationMs = 206_200L,
        )

        assertTrue(SingleToAlbumUpgradeEngine.matchTrackOnStandardEdition(savedCoreTrack, stdTrack))
        assertFalse(SingleToAlbumUpgradeEngine.matchTrackOnStandardEdition(savedBonusDemo, stdTrack))
    }

    @Test
    fun `matchLiveVersionCandidate finds alternate live album upload and rejects same albumId or compilations`() {
        val olderUpload = normalized(
            id = "old_shoebox_tr",
            name = "Happen Ending",
            artists = "Epik High",
            albumId = "old_shoebox_alb",
            albumName = "Shoebox",
            albumType = "album",
            albumTotalTracks = 12,
            isrc = "KRA381400101",
            durationMs = 264_000L,
        )
        val currentLiveUpload = olderUpload.copy(
            id = "live_shoebox_tr",
            albumId = "live_shoebox_alb",
        )
        val sameAlbumId = olderUpload.copy(id = "dup_same_alb")
        val compilation = currentLiveUpload.copy(
            id = "comp_tr",
            albumId = "comp_alb",
            albumName = "Best of Epik High",
            albumType = "compilation",
        )
        val remix = currentLiveUpload.copy(
            id = "remix_tr",
            name = "Happen Ending (Club Remix)",
        )

        assertEquals(
            SingleToAlbumMatchBasis.ISRC,
            SingleToAlbumUpgradeEngine.matchLiveVersionCandidate(olderUpload, currentLiveUpload),
        )
        assertNull(SingleToAlbumUpgradeEngine.matchLiveVersionCandidate(olderUpload, sameAlbumId))
        assertNull(SingleToAlbumUpgradeEngine.matchLiveVersionCandidate(olderUpload, compilation))
        assertNull(SingleToAlbumUpgradeEngine.matchLiveVersionCandidate(olderUpload, remix))
    }

    @Test
    fun `bilingual parenthetical titles match across scripts while rejecting distinct language versions`() {
        assertTrue(VersionDuplicateDetector.titlesMatch("Touch", "Touch (터치)"))
        assertTrue(VersionDuplicateDetector.titlesMatch("터치 (Touch)", "Touch"))
        assertTrue(VersionDuplicateDetector.titlesMatch("Touch", "Touch (Original Version)"))
        assertTrue(VersionDuplicateDetector.titlesMatch("Hush", "Hush (허쉬)"))

        // Explicit language versions are distinct recordings and must never match
        assertFalse(VersionDuplicateDetector.titlesMatch("Touch", "Touch (Chinese Ver.)"))
        assertFalse(VersionDuplicateDetector.titlesMatch("Touch", "Touch (Japanese Version)"))
        assertFalse(VersionDuplicateDetector.titlesMatch("Touch", "Touch (English Ver.)"))
        // Distinct recording variants must never match
        assertFalse(VersionDuplicateDetector.titlesMatch("Touch", "Touch (Acoustic Ver.)"))
        assertFalse(VersionDuplicateDetector.titlesMatch("Touch", "Touch (Remix)"))

        // Targeted album matching with bilingual title + missing duration (from legacy cached track)
        val epTrack = normalized(
            id = "ep_touch",
            name = "Touch (터치)",
            artists = "miss A",
            albumId = "alb_touch_ep",
            albumName = "Touch",
            albumType = "album",
            albumTotalTracks = 7,
            isrc = null,
            durationMs = null,
        )
        val lpTrack = normalized(
            id = "lp_touch",
            name = "Touch",
            artists = "miss A",
            albumId = "alb_hush_lp",
            albumName = "Hush",
            albumType = "album",
            albumTotalTracks = 13,
            isrc = null,
            durationMs = 238_000L,
        )
        val lpChineseTrack = lpTrack.copy(id = "lp_touch_zh", name = "Touch (Chinese Ver.)")

        // Strict mode without duration rejects, while targeted album pass with allowMissingDuration matches
        assertNull(SingleToAlbumUpgradeEngine.matchSingleToAlbumTrack(epTrack, lpTrack, allowMissingDuration = false))
        assertEquals(
            SingleToAlbumMatchBasis.TITLE_DURATION,
            SingleToAlbumUpgradeEngine.matchSingleToAlbumTrack(epTrack, lpTrack, allowMissingDuration = true),
        )
        assertNull(
            SingleToAlbumUpgradeEngine.matchSingleToAlbumTrack(epTrack, lpChineseTrack, allowMissingDuration = true),
        )

        // When both durations exist and diverge beyond tolerance, allowMissingDuration still rejects
        val wrongDurationEp = epTrack.copy(durationMs = 180_000L)
        assertNull(
            SingleToAlbumUpgradeEngine.matchSingleToAlbumTrack(wrongDurationEp, lpTrack, allowMissingDuration = true),
        )

        // Audit candidate validation must retain missing-duration targeted matches while rejecting invalid ones
        val hushKey = FavoriteEntityNormalizer.canonicalAlbumKey("miss A", "Hush")!!
        val validMissingDurationCand = com.example.data.store.SingleToAlbumCandidate(
            id = "ep_touch:tier1:lp_touch",
            singleTrack = epTrack,
            albumTrack = lpTrack,
            matchBasis = SingleToAlbumMatchBasis.TITLE_DURATION,
            tierKey = "tier1",
            tierLabel = "Tier 1",
            targetAlbumCanonicalKey = hushKey,
        )
        val invalidLanguageCand = validMissingDurationCand.copy(
            id = "ep_touch:tier1:lp_touch_zh",
            albumTrack = lpChineseTrack,
        )
        val invalidDurationCand = validMissingDurationCand.copy(
            id = "ep_touch_bad:tier1:lp_touch",
            singleTrack = wrongDurationEp,
        )
        assertTrue(SingleToAlbumUpgradeEngine.isValidUpgradeCandidate(validMissingDurationCand))
        assertFalse(SingleToAlbumUpgradeEngine.isValidUpgradeCandidate(invalidLanguageCand))
        assertFalse(SingleToAlbumUpgradeEngine.isValidUpgradeCandidate(invalidDurationCand))
    }

    @Test
    fun `targeted album matcher stays aligned with live-version lookup while rejecting same-album deluxe swaps`() {
        // Cross-album track from a release with >= tracks (e.g. repackage/compilation or equal track count)
        val sourceTrack = normalized(
            id = "src_touch",
            name = "Touch",
            artists = "miss A",
            albumId = "alb_touch_special",
            albumName = "Touch Special Edition",
            albumType = "album",
            albumTotalTracks = 14,
            isrc = "US5TA1200001",
            durationMs = 238_000L,
        )
        val targetAlbumTrack = normalized(
            id = "lp_hush_touch",
            name = "Touch",
            artists = "miss A",
            albumId = "alb_hush",
            albumName = "Hush",
            albumType = "album",
            albumTotalTracks = 13,
            isrc = "US5TA1200001",
            durationMs = 238_000L,
        )

        // Global automatic scan rejects candTotal <= srcTotal, while targeted album & live-version matchers both match
        assertNull(SingleToAlbumUpgradeEngine.matchSingleToAlbumTrack(sourceTrack, targetAlbumTrack))
        assertEquals(
            SingleToAlbumMatchBasis.ISRC,
            SingleToAlbumUpgradeEngine.matchLiveVersionCandidate(sourceTrack, targetAlbumTrack),
        )
        assertEquals(
            SingleToAlbumMatchBasis.ISRC,
            SingleToAlbumUpgradeEngine.matchTargetedAlbumCandidate(sourceTrack, targetAlbumTrack),
        )

        // Audit candidate validation retains this cross-album targeted candidate
        val hushKey = FavoriteEntityNormalizer.canonicalAlbumKey("miss A", "Hush")
        val targetedCand = com.example.data.store.SingleToAlbumCandidate(
            id = "src_touch:tier1:lp_hush_touch",
            singleTrack = sourceTrack,
            albumTrack = targetAlbumTrack,
            matchBasis = SingleToAlbumMatchBasis.ISRC,
            tierKey = "tier1",
            tierLabel = "Tier 1",
            targetAlbumCanonicalKey = hushKey,
        )
        assertTrue(SingleToAlbumUpgradeEngine.isValidUpgradeCandidate(targetedCand))

        // Same-album deluxe swap (Purple Rain 9 -> Purple Rain Deluxe 14) remains strictly rejected by Audit
        val purpleStd = normalized(
            id = "pr_std",
            name = "Purple Rain",
            artists = "Prince",
            albumId = "pr_alb_std",
            albumName = "Purple Rain",
            albumType = "album",
            albumTotalTracks = 9,
            isrc = "USWB18400001",
            durationMs = 520_000L,
        )
        val purpleDlx = purpleStd.copy(
            id = "pr_dlx",
            albumId = "pr_alb_dlx",
            albumName = "Purple Rain (Deluxe Edition)",
            albumTotalTracks = 14,
        )
        val sameAlbumDeluxeCand = targetedCand.copy(
            id = "pr_std:tier1:pr_dlx",
            singleTrack = purpleStd,
            albumTrack = purpleDlx,
            targetAlbumCanonicalKey = FavoriteEntityNormalizer.canonicalAlbumKey("Prince", "Purple Rain"),
        )
        assertFalse(SingleToAlbumUpgradeEngine.isValidUpgradeCandidate(sameAlbumDeluxeCand))
    }
}



