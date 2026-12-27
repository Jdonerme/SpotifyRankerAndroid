package com.example

import com.example.data.db.TrackEloEntity
import com.example.domain.MatchupBucket
import com.example.domain.PairwiseMatchmaker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class PairwiseMatchmakerTuningTest {

    private fun makeTrack(
        id: String,
        elo: Double,
        rd: Double = 160.0,
        matches: Int = 2,
        tier: Int = 2,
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

    @Test
    fun quickCompare_highRdLocal_prioritizesUnderRankedOverCalibratedAnchors() {
        val underRanked = listOf(
            makeTrack("u1", elo = 1500.0, rd = 220.0, matches = 1),
            makeTrack("u2", elo = 1540.0, rd = 190.0, matches = 4),
        )
        val calibrated = (1..10).map { i ->
            // Closer in Elo than u2 to prove under-ranked priority beats pure Elo closeness
            makeTrack("c$i", elo = 1500.0 + i * 2.0, rd = 90.0, matches = 12)
        }
        val pool = underRanked + calibrated

        for (seed in 0 until 20) {
            val matchup = PairwiseMatchmaker.pickNextQuickCompare(
                allTracks = pool,
                tierFilter = null,
                recentLogs = emptyList(),
                sessionSeenPairKeys = emptySet(),
                slotIndex = 0, // HIGH_RD_LOCAL
                random = Random(seed),
            )
            assertNotNull("Expected matchup for seed $seed", matchup)
            val ids = setOf(matchup!!.trackA.trackId, matchup.trackB.trackId)
            assertEquals("Expected both under-ranked tracks paired on seed $seed", setOf("u1", "u2"), ids)
        }
    }

    @Test
    fun quickCompare_bridgeSlot_prefersUnderRankedAndMidRangeBand() {
        val pool = listOf(
            makeTrack("u1", elo = 1500.0, rd = 220.0, matches = 0, tier = 2),
            makeTrack("u2", elo = 1660.0, rd = 185.0, matches = 2, tier = 3),
            makeTrack("c_mid", elo = 1660.0, rd = 80.0, matches = 12, tier = 3),
            makeTrack("c_wide", elo = 1840.0, rd = 80.0, matches = 12, tier = 1),
            makeTrack("c_close", elo = 1510.0, rd = 80.0, matches = 12, tier = 2),
        )

        for (seed in 0 until 20) {
            val matchup = PairwiseMatchmaker.pickNextQuickCompare(
                allTracks = pool,
                tierFilter = null,
                recentLogs = emptyList(),
                sessionSeenPairKeys = emptySet(),
                slotIndex = 3, // CROSS_CLUSTER_BRIDGE
                random = Random(seed),
            )
            assertNotNull("Expected bridge matchup for seed $seed", matchup)
            val m = matchup!!
            assertEquals(MatchupBucket.CROSS_CLUSTER_BRIDGE, m.bucket)
            assertEquals("Expected under-ranked pair in mid-range band on seed $seed", setOf("u1", "u2"), setOf(m.trackA.trackId, m.trackB.trackId))
            assertTrue(
                "Expected Elo gap inside ${PairwiseMatchmaker.BRIDGE_MIN_ELO}..${PairwiseMatchmaker.BRIDGE_MAX_ELO}, got ${m.eloGap}",
                m.eloGap in PairwiseMatchmaker.BRIDGE_MIN_ELO..PairwiseMatchmaker.BRIDGE_MAX_ELO,
            )
        }
    }

    @Test
    fun quickCompare_bridgeSlot_usesTightened120To220WindowForCalibratedPool() {
        val primary = makeTrack("p", elo = 1500.0, rd = 170.0, matches = 6, tier = 2)
        val midCandidates = (1..7).map { i ->
            makeTrack("mid$i", elo = 1650.0 + i * 3.0, rd = 90.0, matches = 10, tier = 3)
        }
        val oldWideCandidates = (1..3).map { i ->
            makeTrack("wide$i", elo = 1800.0 + i * 20.0, rd = 90.0, matches = 10, tier = 1)
        }
        val pool = listOf(primary) + midCandidates + oldWideCandidates

        for (seed in 0 until 25) {
            val matchup = PairwiseMatchmaker.pickNextQuickCompare(
                allTracks = pool,
                tierFilter = null,
                recentLogs = emptyList(),
                sessionSeenPairKeys = emptySet(),
                slotIndex = 3, // CROSS_CLUSTER_BRIDGE
                random = Random(seed),
            )
            assertNotNull(matchup)
            val m = matchup!!
            assertEquals("p", m.trackA.trackId)
            assertTrue(
                "Expected mid-range gap in 120..220 instead of old 280+ gap, got ${m.eloGap} (${m.trackB.trackId})",
                m.eloGap in PairwiseMatchmaker.BRIDGE_MIN_ELO..PairwiseMatchmaker.BRIDGE_MAX_ELO,
            )
        }
    }

    @Test
    fun quickCompare_withinTierFallback_picksClosestTo120InsteadOfWidestGap() {
        val primary = makeTrack("p", elo = 1500.0, rd = 180.0, matches = 6, tier = 2)
        // All below 120 Elo or above 220 Elo so mid-range filter is empty and fallback triggers.
        val nearFloor = (1..7).map { i ->
            makeTrack("near$i", elo = 1595.0 + i * 2.0, rd = 90.0, matches = 10, tier = 2) // 97..109 gap
        }
        val blowout = makeTrack("blowout", elo = 1900.0, rd = 90.0, matches = 10, tier = 2) // 400 gap
        val pool = listOf(primary) + nearFloor + blowout

        for (seed in 0 until 25) {
            val matchup = PairwiseMatchmaker.pickNextQuickCompare(
                allTracks = pool,
                tierFilter = 2,
                recentLogs = emptyList(),
                sessionSeenPairKeys = emptySet(),
                slotIndex = 3, // WITHIN_TIER_SPREAD
                random = Random(seed),
            )
            assertNotNull(matchup)
            val m = matchup!!
            assertEquals(MatchupBucket.WITHIN_TIER_SPREAD, m.bucket)
            assertNotEquals("Fallback should exclude 400-Elo blowout", "blowout", m.trackB.trackId)
            assertTrue("Expected gap near 120 Elo floor, got ${m.eloGap}", m.eloGap <= 115.0)
        }
    }

    @Test
    fun quickCompare_seededRandom_producesVarietyWithinTopBand() {
        val pool = (1..12).map { i ->
            makeTrack("t$i", elo = 1500.0 + i * 6.0, rd = 200.0, matches = 1, tier = 2)
        }

        val distinctPairs = (0 until 30).mapNotNull { seed ->
            PairwiseMatchmaker.pickNextQuickCompare(
                allTracks = pool,
                tierFilter = null,
                recentLogs = emptyList(),
                sessionSeenPairKeys = emptySet(),
                slotIndex = 0, // HIGH_RD_LOCAL
                random = Random(seed),
            )?.pairKey
        }.toSet()

        assertTrue("Expected varied matchups across seeds, got $distinctPairs", distinctPairs.size >= 4)
    }

    @Test
    fun sessionBurst_prioritizesUnderRankedPairsFirst() {
        val u1 = makeTrack("u1", elo = 1500.0, rd = 160.0, matches = 1)
        val u2 = makeTrack("u2", elo = 1560.0, rd = 160.0, matches = 3)
        val c1 = makeTrack("c1", elo = 1500.0, rd = 200.0, matches = 10)
        val c2 = makeTrack("c2", elo = 1510.0, rd = 200.0, matches = 12)
        val session = listOf(c1, c2, u1, u2)

        val burst = PairwiseMatchmaker.generateSessionBurst(
            sessionTracks = session,
            allTracks = session,
            targetCount = 2,
        )

        assertTrue("Expected non-empty burst", burst.isNotEmpty())
        val firstPairIds = setOf(burst.first().trackA.trackId, burst.first().trackB.trackId)
        assertEquals(
            "Expected first close in-session pair to prioritize under-ranked tracks",
            setOf("u1", "u2"),
            firstPairIds,
        )
    }

    @Test
    fun sessionBurst_respectsSevenDayPairCooldownAcrossRepeatedPlaylists() {
        val now = 1_800_000_000_000L
        val dayMs = 24L * 60L * 60L * 1000L
        val s1 = makeTrack("s1", elo = 1500.0, rd = 150.0, matches = 2)
        val s2 = makeTrack("s2", elo = 1505.0, rd = 150.0, matches = 2)
        val freshAnchor1 = makeTrack("a1", elo = 1510.0, rd = 70.0, matches = 15)
        val freshAnchor2 = makeTrack("a2", elo = 1495.0, rd = 70.0, matches = 15)

        val day1Log = com.example.data.db.ComparisonLogEntity(
            sessionId = "day1",
            winnerTrackId = "s1",
            loserTrackId = "s2",
            isTie = false,
            winnerEloDelta = 12.0,
            loserEloDelta = -12.0,
            kFactor = 24.0,
            createdAt = now - dayMs,
        )

        // Day 2: same playlist played again -> s1|s2 is inside the 7-day cooldown so fresh anchors are chosen first.
        val day2Burst = PairwiseMatchmaker.generateSessionBurst(
            sessionTracks = listOf(s1, s2),
            allTracks = listOf(s1, s2, freshAnchor1, freshAnchor2),
            recentLogs = listOf(day1Log),
            targetCount = 2,
            maxCount = 2,
            nowMs = now,
        )
        assertEquals(2, day2Burst.size)
        assertTrue(
            "Expected s1|s2 to be skipped while within 7-day cooldown, got ${day2Burst.map { it.pairKey }}",
            day2Burst.none { it.pairKey == PairwiseMatchmaker.canonicalPairKey("s1", "s2") },
        )

        // Day 9: cooldown expired -> s1|s2 is eligible again as the close in-session pair.
        val day9Burst = PairwiseMatchmaker.generateSessionBurst(
            sessionTracks = listOf(s1, s2),
            allTracks = listOf(s1, s2, freshAnchor1, freshAnchor2),
            recentLogs = listOf(day1Log),
            targetCount = 2,
            maxCount = 2,
            nowMs = now + 7 * dayMs,
        )
        assertTrue(
            "Expected s1|s2 to be eligible again after 7 days, got ${day9Burst.map { it.pairKey }}",
            day9Burst.any { it.pairKey == PairwiseMatchmaker.canonicalPairKey("s1", "s2") },
        )
    }
}
