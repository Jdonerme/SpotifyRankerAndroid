package com.example

import com.example.data.db.ComparisonLogEntity
import com.example.data.db.TrackEloEntity
import com.example.domain.EloMath
import com.example.domain.FormStatus
import com.example.domain.MatchupBucket
import com.example.domain.PairwiseMatchmaker
import com.example.domain.PostSessionReorderEngine
import com.example.domain.TrackFormCalculator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionAnchorCalibrationTest {

    private fun makeTrack(
        id: String,
        elo: Double,
        rd: Double = 120.0,
        matches: Int = 5,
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
    fun tightlyClusteredSessionBurst_shiftsHeavierToExternalAnchorsAndIncludesDirectionalProbes() {
        val now = 1_800_000_000_000L
        // 6 session tracks tightly clustered around 1400 Elo (stdDev ~ 8.5 <= 75)
        val session = (0 until 6).map { i ->
            makeTrack("sess_$i", elo = 1390.0 + i * 4.0, rd = 150.0, matches = 2)
        }
        val nearbyAnchors = (0 until 12).map { i ->
            makeTrack("near_$i", elo = 1350.0 + i * 10.0, rd = 80.0, matches = 12)
        }
        val upperProbeCandidates = (0 until 4).map { i ->
            makeTrack("high_$i", elo = 1630.0 + i * 20.0, rd = 75.0, matches = 15, tier = 1)
        }
        val lowerProbeCandidates = (0 until 4).map { i ->
            makeTrack("low_$i", elo = 1120.0 + i * 20.0, rd = 85.0, matches = 10, tier = 4)
        }
        val allTracks = session + nearbyAnchors + upperProbeCandidates + lowerProbeCandidates

        val burst = PairwiseMatchmaker.generateSessionBurst(
            sessionTracks = session,
            allTracks = allTracks,
            recentLogs = emptyList(),
            targetCount = 6,
            maxCount = 6,
            nowMs = now,
        )

        assertEquals(6, burst.size)
        val externalAnchorMatchups = burst.filter { it.bucket == MatchupBucket.LIBRARY_ANCHOR }
        val inSessionCloseMatchups = burst.filter { it.bucket == MatchupBucket.IN_SESSION_CLOSE }

        // Tight cluster caps in-session close at desiredCount/3 = 2, leaving 4 external anchors
        assertTrue("Expected <= 2 close in-session pairs, got ${inSessionCloseMatchups.size}", inSessionCloseMatchups.size <= 2)
        assertTrue("Expected >= 4 external anchors, got ${externalAnchorMatchups.size}", externalAnchorMatchups.size >= 4)

        val externalOpponents = externalAnchorMatchups.map { m ->
            if (m.trackA.trackId.startsWith("sess_")) m.trackB else m.trackA
        }
        assertTrue(
            "Expected at least one upward directional probe (+180..+360 Elo)",
            externalOpponents.any { it.trackId.startsWith("high_") },
        )
        assertTrue(
            "Expected at least one downward directional probe (-180..-360 Elo)",
            externalOpponents.any { it.trackId.startsWith("low_") },
        )
    }

    @Test
    fun selectOrderSessionAnchors_bracketsSessionAndAvoidsOverRepresentingTinyCalibratedSubset() {
        val now = 1_800_000_000_000L
        val session = listOf(
            makeTrack("s1", elo = 1420.0, rd = 180.0, matches = 1),
            makeTrack("s2", elo = 1400.0, rd = 180.0, matches = 1),
            makeTrack("s3", elo = 1380.0, rd = 180.0, matches = 1),
        )

        // Only 2 calibrated tracks in band (< MIN_CALIBRATED_ANCHOR_POOL = 10), plus 12 uncalibrated tracks.
        val tinyCalibrated = listOf(
            makeTrack("cal_1", elo = 1405.0, rd = 80.0, matches = 10),
            makeTrack("cal_2", elo = 1395.0, rd = 80.0, matches = 10),
        )
        val uncalibratedBand = (0 until 12).map { i ->
            makeTrack("unc_$i", elo = 1280.0 + i * 25.0, rd = 190.0, matches = 1)
        }
        val allTracks = session + tinyCalibrated + uncalibratedBand

        // Both calibrated tracks were recently seen (age 0 and 1); uncalibrated tracks have never been seen.
        val recentLogs = listOf(
            ComparisonLogEntity(1, null, "cal_1", "other_a", false, 10.0, -10.0, 18.0, now - 1_000L),
            ComparisonLogEntity(2, null, "cal_2", "other_b", false, 10.0, -10.0, 18.0, now - 2_000L),
        )

        val oneAnchor = PairwiseMatchmaker.selectOrderSessionAnchors(
            sessionTracks = session,
            allTracks = allTracks,
            recentLogs = recentLogs,
            desiredCount = 1,
            nowMs = now,
        )
        assertEquals(1, oneAnchor.size)
        assertFalse(
            "Should rotate to fresher in-band track instead of hammering tiny calibrated subset",
            oneAnchor.first().trackId.startsWith("cal_"),
        )

        // With 2 anchors requested, should bracket median (1 above ~1400, 1 below ~1400)
        val twoAnchors = PairwiseMatchmaker.selectOrderSessionAnchors(
            sessionTracks = session,
            allTracks = allTracks,
            recentLogs = recentLogs,
            desiredCount = 2,
            nowMs = now,
        )
        assertEquals(2, twoAnchors.size)
        assertTrue(twoAnchors[0].elo >= 1400.0)
        assertTrue(twoAnchors[1].elo <= 1400.0)
        assertTrue(twoAnchors.none { it.trackId.startsWith("s") })
    }

    @Test
    fun evaluateOrderedList_readOnlyAnchorCalibratesSessionUpwardWithoutTouchingAnchorStatsOrForm() {
        val now = 1_800_000_000_000L
        val anchor = makeTrack("anchor_hi", elo = 1650.0, rd = 70.0, matches = 20, tier = 1)
        val sessionTracks = listOf(
            makeTrack("s1", elo = 1220.0, rd = 180.0, matches = 1, tier = 3),
            makeTrack("s2", elo = 1210.0, rd = 180.0, matches = 1, tier = 3),
            makeTrack("s3", elo = 1200.0, rd = 180.0, matches = 1, tier = 3),
            makeTrack("s4", elo = 1190.0, rd = 180.0, matches = 1, tier = 3),
        )
        // User places ALL 4 low-Elo session songs above the 1650-Elo anchor
        val finalOrder = sessionTracks + anchor
        val anchorIds = setOf(anchor.trackId)

        val result = EloMath.evaluateOrderedList(
            orderedTracks = finalOrder,
            sessionId = "sess_anchored_1",
            nowMs = now,
            readOnlyAnchorIds = anchorIds,
        )

        // Anchor must NOT be in updatedTracks or deltasByTrackId
        assertEquals(4, result.updatedTracks.size)
        assertTrue(result.updatedTracks.none { it.trackId == anchor.trackId })
        assertFalse(anchor.trackId in result.deltasByTrackId)

        // Because every session song beat a 1650-Elo anchor, even the #4 session song lifts net positive (or much higher than pure zero-sum)
        val s1Delta = result.deltasByTrackId["s1"]!!
        val s4Delta = result.deltasByTrackId["s4"]!!
        assertTrue("Top session song should gain substantial Elo, got $s1Delta", s1Delta > 20.0)
        val totalSessionDelta = result.deltasByTrackId.values.sum()
        assertTrue("Net session Elo should rise above zero-sum when beating higher anchor, got $totalSessionDelta", totalSessionDelta > 40.0)

        // Every log row involving anchor has 0.0 delta on anchor's side
        val anchorLogs = result.logs.filter { it.winnerTrackId == anchor.trackId || it.loserTrackId == anchor.trackId }
        assertEquals(4, anchorLogs.size)
        assertTrue(anchorLogs.all { it.loserTrackId == anchor.trackId && it.loserEloDelta == 0.0 && it.winnerEloDelta > 0.0 })

        // Anchor Recent Form must ignore all read-only anchor rows (0W · 0L, Building, null lastComparedAtMs)
        val anchorForm = TrackFormCalculator.fromLogs(anchor, result.logs, nowMs = now)
        assertEquals(0, anchorForm.wins)
        assertEquals(0, anchorForm.losses)
        assertEquals(FormStatus.BUILDING, anchorForm.status)
        assertNull(anchorForm.lastComparedAtMs)

        // Session track Recent Form still collapses its batch into 1 net match
        val s1Updated = result.updatedTracks.first { it.trackId == "s1" }
        val s1Form = TrackFormCalculator.fromLogs(s1Updated, result.logs, nowMs = now)
        assertEquals(1, s1Form.wins)
        assertEquals(0, s1Form.losses)
        assertEquals(FormStatus.BUILDING, s1Form.status)
    }

    @Test
    fun postSessionReorder_readOnlyAnchorsIgnoreAnchorSwapsAndNeverMutateAnchor() {
        val now = 1_800_000_000_000L
        val anchorTop = makeTrack("anc_top", elo = 1700.0, rd = 65.0, matches = 25, tier = 1)
        val anchorBot = makeTrack("anc_bot", elo = 1300.0, rd = 65.0, matches = 25, tier = 3)
        val s1 = makeTrack("s1", elo = 1520.0, rd = 140.0, matches = 3, tier = 2)
        val s2 = makeTrack("s2", elo = 1480.0, rd = 140.0, matches = 3, tier = 2)
        val anchorIds = setOf(anchorTop.trackId, anchorBot.trackId)

        val initial = listOf(anchorTop, s1, s2, anchorBot)

        // 1. Only inverting the two anchors (if someone dragged them past each other without moving session tracks across)
        val onlyAnchorsSwapped = listOf(anchorBot, s1, s2, anchorTop)
        // Session tracks crossed both anchors, so test pure adjacent anchor-anchor swap:
        val adjacentAnchorsInitial = listOf(anchorTop, anchorBot, s1, s2)
        val adjacentAnchorsSwapped = listOf(anchorBot, anchorTop, s1, s2)
        val anchorOnlyStats = PostSessionReorderEngine.analyzeDraft(
            initialTracks = adjacentAnchorsInitial,
            finalTracks = adjacentAnchorsSwapped,
            sessionVotes = emptyMap(),
            readOnlyAnchorIds = anchorIds,
        )
        assertFalse("Swapping two anchors must not count as a draft change", anchorOnlyStats.hasChanges)

        // 2. Dragging s1 above anchorTop updates ONLY s1 and leaves anchorTop untouched
        val finalOrder = listOf(s1, anchorTop, s2, anchorBot)
        val result = PostSessionReorderEngine.evaluatePostSessionOrder(
            initialTracks = initial,
            finalTracks = finalOrder,
            sessionId = "sess_post_anchor",
            sessionLogs = emptyList(),
            nowMs = now,
            readOnlyAnchorIds = anchorIds,
        )

        assertEquals(1, result.updatedTracks.size)
        assertEquals("s1", result.updatedTracks.first().trackId)
        assertTrue(result.updatedTracks.first().elo > s1.elo)
        assertEquals(s1.matchCount + 1, result.updatedTracks.first().matchCount)
        assertFalse(anchorTop.trackId in result.deltasByTrackId)

        // Anchor's Recent Form remains completely untouched
        val anchorForm = TrackFormCalculator.fromLogs(anchorTop, result.logs, nowMs = now)
        assertEquals(0, anchorForm.wins)
        assertEquals(0, anchorForm.losses)
        assertNull(anchorForm.lastComparedAtMs)
    }
}
