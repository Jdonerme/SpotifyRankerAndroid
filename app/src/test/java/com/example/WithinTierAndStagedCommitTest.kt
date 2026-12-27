package com.example

import com.example.data.api.NormalizedTrack
import com.example.data.db.TrackEloEntity
import com.example.data.store.StagedAuditAction
import com.example.data.store.StagedEditOp
import com.example.data.store.StagedTrackOp
import com.example.domain.MatchupBucket
import com.example.domain.PairwiseMatchmaker
import com.example.domain.StagedAuditCommitEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WithinTierAndStagedCommitTest {

    private fun makeEloTrack(
        id: String,
        tier: Int,
        elo: Double,
        rd: Double = 160.0,
        matches: Int = 2,
    ): TrackEloEntity = TrackEloEntity(
        trackId = id,
        uri = "spotify:track:$id",
        title = "Track $id",
        artist = "Artist $id",
        albumArtUrl = null,
        baseElo = elo,
        elo = elo,
        ratingDeviation = rd,
        matchCount = matches,
        currentTier = tier,
        tier1Position = if (tier == 1) 0 else null,
        updatedAt = 1_700_000_000_000L,
    )

    private fun makeNormalizedTrack(
        id: String,
        isLocal: Boolean = false,
    ): NormalizedTrack = NormalizedTrack(
        id = id,
        linkedFromId = null,
        isrc = null,
        durationMs = 200_000L,
        isLocal = isLocal,
        name = "Song $id",
        artists = "Artist $id",
        albumName = "Album",
        albumImageUrl = null,
        spotifyUrl = null,
        uri = if (isLocal) "spotify:local:Artist:Album:Song:$id" else "spotify:track:$id",
    )

    @Test
    fun quickCompare_sameTierOnly_neverPairsAcrossDifferentTiers() {
        val tracks = listOf(
            makeEloTrack("t1a", tier = 1, elo = 1880.0, rd = 190.0),
            makeEloTrack("t1b", tier = 1, elo = 1830.0, rd = 180.0),
            makeEloTrack("t1c", tier = 1, elo = 1720.0, rd = 90.0, matches = 12),
            makeEloTrack("t2a", tier = 2, elo = 1620.0, rd = 200.0),
            makeEloTrack("t2b", tier = 2, elo = 1580.0, rd = 175.0),
            makeEloTrack("t2c", tier = 2, elo = 1490.0, rd = 85.0, matches = 14),
            // Singleton tier 3 track should be ignored when sameTierOnly = true
            makeEloTrack("t3solo", tier = 3, elo = 1350.0, rd = 250.0),
        )

        val seen = mutableSetOf<String>()
        var sawSpreadBucket = false
        for (slot in 0 until 20) {
            val matchup = PairwiseMatchmaker.pickNextQuickCompare(
                allTracks = tracks,
                tierFilter = null,
                recentLogs = emptyList(),
                sessionSeenPairKeys = seen,
                slotIndex = slot,
                sameTierOnly = true,
            )
            assertNotNull("Expected matchup for slot $slot", matchup)
            val m = matchup!!
            assertEquals(
                "Expected same-tier matchup on slot $slot",
                m.trackA.currentTier,
                m.trackB.currentTier,
            )
            assertNotEquals("Singleton tier 3 track should not be matched", 3, m.trackA.currentTier)
            assertNotEquals(
                "Same-tier mode should never show Cross-Tier Bridge label",
                MatchupBucket.CROSS_CLUSTER_BRIDGE,
                m.bucket,
            )
            if (m.bucket == MatchupBucket.WITHIN_TIER_SPREAD) {
                sawSpreadBucket = true
            }
            seen.add(m.pairKey)
        }
        assertTrue("Expected Within-Tier Spread calibration slots", sawSpreadBucket)
    }

    @Test
    fun quickCompare_specificTierFilter_usesWithinTierSpreadAndStaysInTier() {
        val tracks = listOf(
            makeEloTrack("t1a", tier = 1, elo = 1850.0),
            makeEloTrack("t1b", tier = 1, elo = 1820.0),
            makeEloTrack("t3a", tier = 3, elo = 1480.0, rd = 190.0),
            makeEloTrack("t3b", tier = 3, elo = 1430.0, rd = 180.0),
            makeEloTrack("t3c", tier = 3, elo = 1220.0, rd = 170.0),
        )

        // Slot 3 is the bridge/spread slot in 70/20/10 schedule
        val matchup = PairwiseMatchmaker.pickNextQuickCompare(
            allTracks = tracks,
            tierFilter = 3,
            recentLogs = emptyList(),
            sessionSeenPairKeys = emptySet(),
            slotIndex = 3,
        )
        assertNotNull(matchup)
        assertEquals(3, matchup!!.trackA.currentTier)
        assertEquals(3, matchup.trackB.currentTier)
        assertEquals(MatchupBucket.WITHIN_TIER_SPREAD, matchup.bucket)
    }

    @Test
    fun stagedCommitPlan_cancelsOppositeOpsAndDeduplicatesRepeats() {
        val songA = makeNormalizedTrack("a")
        val songB = makeNormalizedTrack("b")

        val actions = listOf(
            StagedAuditAction(
                id = "1",
                summary = "Add A to Tier 2",
                operations = listOf(
                    StagedTrackOp(StagedEditOp.ADD_TO_PLAYLIST, "pl_t2", "Tier 2 (Heavy)", songA),
                ),
            ),
            StagedAuditAction(
                id = "2",
                summary = "Remove A from Tier 2",
                operations = listOf(
                    StagedTrackOp(StagedEditOp.REMOVE_FROM_PLAYLIST, "pl_t2", "Tier 2 (Heavy)", songA),
                ),
            ),
            StagedAuditAction(
                id = "3",
                summary = "Add B to Tier 2 (first)",
                operations = listOf(
                    StagedTrackOp(StagedEditOp.ADD_TO_PLAYLIST, "pl_t2", "Tier 2 (Heavy)", songB),
                ),
            ),
            StagedAuditAction(
                id = "4",
                summary = "Add B to Tier 2 (duplicate)",
                operations = listOf(
                    StagedTrackOp(StagedEditOp.ADD_TO_PLAYLIST, "pl_t2", "Tier 2 (Heavy)", songB),
                ),
            ),
        )

        val plan = StagedAuditCommitEngine.buildCommitPlan(actions)
        assertEquals(4, plan.rawActionCount)
        assertEquals(1, plan.totalNetOps)
        assertEquals(1, plan.estimatedApiCalls)
        assertEquals(1, plan.playlistAdds.size)
        assertEquals(listOf("b"), plan.playlistAdds.first().tracks.map { it.id })
        assertTrue(plan.playlistRemoves.isEmpty())
    }

    @Test
    fun stagedCommitPlan_batchesPlaylist100AndLiked40AndSeparatesMoves() {
        val actions = buildList {
            // 150 adds to Tier 2 -> 2 batched playlist API calls (100 + 50)
            for (i in 1..150) {
                val track = makeNormalizedTrack("add_$i")
                add(
                    StagedAuditAction(
                        id = "add_$i",
                        summary = "Add $i",
                        operations = listOf(
                            StagedTrackOp(StagedEditOp.ADD_TO_PLAYLIST, "pl_t2", "Tier 2 (Heavy)", track),
                        ),
                    ),
                )
            }
            // 45 saves to Liked Songs -> 2 batched Liked Songs API calls (40 + 5)
            for (i in 1..45) {
                val track = makeNormalizedTrack("liked_$i")
                add(
                    StagedAuditAction(
                        id = "liked_$i",
                        summary = "Like $i",
                        operations = listOf(
                            StagedTrackOp(StagedEditOp.ADD_TO_LIKED_SONGS, null, "Liked Songs", track),
                        ),
                    ),
                )
            }
            // 1 Move from Tier 3 to Tier 2 -> adds to Tier 2 (still within 151 -> 2 calls) + 1 remove from Tier 3 (1 call)
            val movedTrack = makeNormalizedTrack("moved_1")
            add(
                StagedAuditAction(
                    id = "move_1",
                    summary = "Move 1",
                    operations = listOf(
                        StagedTrackOp(StagedEditOp.ADD_TO_PLAYLIST, "pl_t2", "Tier 2 (Heavy)", movedTrack),
                        StagedTrackOp(StagedEditOp.REMOVE_FROM_PLAYLIST, "pl_t3", "Tier 3 (Solid)", movedTrack),
                    ),
                ),
            )
            // Local file add should be ignored (Spotify forbids Web API local adds), local remove kept (1 call)
            val localTrack = makeNormalizedTrack("local_1", isLocal = true)
            add(
                StagedAuditAction(
                    id = "local_add",
                    summary = "Local add",
                    operations = listOf(
                        StagedTrackOp(StagedEditOp.ADD_TO_PLAYLIST, "pl_t2", "Tier 2 (Heavy)", localTrack),
                    ),
                ),
            )
            add(
                StagedAuditAction(
                    id = "local_remove",
                    summary = "Local remove",
                    operations = listOf(
                        StagedTrackOp(StagedEditOp.REMOVE_FROM_PLAYLIST, "pl_t3", "Tier 3 (Solid)", localTrack),
                    ),
                ),
            )
        }

        val plan = StagedAuditCommitEngine.buildCommitPlan(actions)
        // Tier 2 adds: 151 (2 calls) | Liked adds: 45 (2 calls) | Tier 3 removes: 1 spotify (1 call) + 1 local (1 call) = 6 calls
        assertEquals(151, plan.playlistAdds.single().tracks.size)
        assertEquals(45, plan.likedSongsAdds.size)
        assertEquals(2, plan.playlistRemoves.single().tracks.size)
        assertEquals(151 + 45 + 2, plan.totalNetOps)
        assertEquals(6, plan.estimatedApiCalls)
        assertEquals(3, plan.affectedTargetCount)
    }

    @Test
    fun stagedCommitPlan_handlesRemoveFromLikedSongsAndCancelsOppositeLikeOps() {
        val songA = makeNormalizedTrack("like_cancel")
        val songB = makeNormalizedTrack("like_remove")

        val actions = listOf(
            StagedAuditAction(
                id = "1",
                summary = "Save A",
                operations = listOf(
                    StagedTrackOp(StagedEditOp.ADD_TO_LIKED_SONGS, null, "Liked Songs", songA),
                ),
            ),
            StagedAuditAction(
                id = "2",
                summary = "Unsave A",
                operations = listOf(
                    StagedTrackOp(StagedEditOp.REMOVE_FROM_LIKED_SONGS, null, "Liked Songs", songA),
                ),
            ),
            StagedAuditAction(
                id = "3",
                summary = "Unsave B",
                operations = listOf(
                    StagedTrackOp(StagedEditOp.REMOVE_FROM_LIKED_SONGS, null, "Liked Songs", songB),
                ),
            ),
        )

        val plan = StagedAuditCommitEngine.buildCommitPlan(actions)
        assertTrue(plan.likedSongsAdds.isEmpty())
        assertEquals(listOf("like_remove"), plan.likedSongsRemoves.map { it.id })
        assertEquals(1, plan.totalNetOps)
        assertEquals(1, plan.estimatedApiCalls)
        assertTrue(plan.hasAnyWork)
    }

    @Test
    fun tierSync_buildStagedOperations_addsTargetFirstAndHandlesCumulativeBoundaries() {
        val config = com.example.data.store.PlaylistConfig(
            tier1Id = "pl_t1",
            tier2Id = "pl_t2",
            tier3Id = "pl_t3",
            tier4Id = "pl_t4",
            cumulative12Id = "pl_c12",
            cumulative13Id = "pl_c13",
        )
        val promo = com.example.domain.TierSyncSuggestion(
            track = makeEloTrack("promo_1", tier = 3, elo = 1750.0, rd = 90.0, matches = 10),
            fromTier = 3,
            toTier = 2,
            direction = com.example.domain.TierSyncDirection.PROMOTE,
            boundaryElo = 1650.0,
            marginPastBoundaryElo = 100.0,
            affectedCumulativeLabels = listOf("+Cum 1–2"),
            isLocalTrack = false,
        )
        val promoOps = com.example.domain.TierSyncEngine.buildStagedOperations(promo, config)
        assertEquals(3, promoOps.size)
        // Destination tier ADD must come before source tier REMOVE
        assertEquals(StagedEditOp.ADD_TO_PLAYLIST, promoOps[0].op)
        assertEquals("pl_t2", promoOps[0].targetPlaylistId)
        assertEquals(StagedEditOp.REMOVE_FROM_PLAYLIST, promoOps[1].op)
        assertEquals("pl_t3", promoOps[1].targetPlaylistId)
        assertEquals(StagedEditOp.ADD_TO_PLAYLIST, promoOps[2].op)
        assertEquals("pl_c12", promoOps[2].targetPlaylistId)

        val demo = com.example.domain.TierSyncSuggestion(
            track = makeEloTrack("demo_1", tier = 3, elo = 1150.0, rd = 90.0, matches = 10),
            fromTier = 3,
            toTier = 4,
            direction = com.example.domain.TierSyncDirection.DEMOTE,
            boundaryElo = 1250.0,
            marginPastBoundaryElo = 100.0,
            affectedCumulativeLabels = listOf("−Cum 1–3"),
            isLocalTrack = false,
        )
        val demoOps = com.example.domain.TierSyncEngine.buildStagedOperations(demo, config)
        assertEquals(3, demoOps.size)
        assertEquals(StagedEditOp.ADD_TO_PLAYLIST, demoOps[0].op)
        assertEquals("pl_t4", demoOps[0].targetPlaylistId)
        assertEquals(StagedEditOp.REMOVE_FROM_PLAYLIST, demoOps[1].op)
        assertEquals("pl_t3", demoOps[1].targetPlaylistId)
        assertEquals(StagedEditOp.REMOVE_FROM_PLAYLIST, demoOps[2].op)
        assertEquals("pl_c13", demoOps[2].targetPlaylistId)

        val plan = StagedAuditCommitEngine.buildCommitPlan(
            listOf(
                StagedAuditAction(
                    id = "a1",
                    summary = "Promote promo_1",
                    operations = promoOps,
                    tierUpdates = listOf(com.example.data.store.TrackTierChangeSpec("promo_1", 2, 3)),
                ),
                StagedAuditAction(
                    id = "a2",
                    summary = "Demote demo_1",
                    operations = demoOps,
                    tierUpdates = listOf(com.example.data.store.TrackTierChangeSpec("demo_1", 4, 3)),
                ),
            ),
        )
        assertTrue(plan.hasAnyWork)
        assertEquals(6, plan.totalNetOps)
        assertEquals(2, plan.playlistRemoves.first { it.playlistId == "pl_t3" }.tracks.size)
    }
}
