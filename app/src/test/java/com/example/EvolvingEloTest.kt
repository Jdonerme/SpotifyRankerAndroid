package com.example

import com.example.data.db.ComparisonLogEntity
import com.example.data.db.TrackEloEntity
import com.example.domain.ComparisonOutcome
import com.example.domain.EloMath
import com.example.domain.FormStatus
import com.example.domain.TrackFormCalculator
import com.example.domain.TrackRecentForm
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EvolvingEloTest {

    private fun makeTrack(
        id: String,
        elo: Double = 1500.0,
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

    private fun makeLog(
        id: Long,
        winnerId: String,
        loserId: String,
        createdAt: Long,
        isTie: Boolean = false,
    ): ComparisonLogEntity = ComparisonLogEntity(
        id = id,
        sessionId = null,
        winnerTrackId = winnerId,
        loserTrackId = loserId,
        isTie = isTie,
        winnerEloDelta = 10.0,
        loserEloDelta = -10.0,
        kFactor = 18.0,
        createdAt = createdAt,
    )

    @Test
    fun rdDrift_growsSlowlyOverInactivityAndRespectsCaps() {
        val now = 1_800_000_000_000L
        val dayMs = TrackFormCalculator.MS_PER_DAY

        // Under 1 day idle -> no drift
        assertEquals(
            45.0,
            TrackFormCalculator.computeEffectiveRd(45.0, 20, now - (dayMs / 2), now),
            0.001,
        )
        // Null timestamp -> no drift
        assertEquals(
            45.0,
            TrackFormCalculator.computeEffectiveRd(45.0, 20, null, now),
            0.001,
        )
        // 90 days idle -> sqrt(45^2 + 25*90) ~= 65.4
        val after90 = TrackFormCalculator.computeEffectiveRd(45.0, 20, now - 90 * dayMs, now)
        assertTrue("Expected ~65.4 after 90 days, got $after90", after90 in 64.5..66.5)

        // 180 days idle -> sqrt(45^2 + 25*180) ~= 80.8
        val after180 = TrackFormCalculator.computeEffectiveRd(45.0, 20, now - 180 * dayMs, now)
        assertTrue("Expected ~80.8 after 180 days, got $after180", after180 in 79.5..82.0)

        // 365 days idle -> sqrt(45^2 + 25*365) ~= 105.6
        val after365 = TrackFormCalculator.computeEffectiveRd(45.0, 20, now - 365 * dayMs, now)
        assertTrue("Expected ~105.6 after 365 days, got $after365", after365 in 104.0..107.0)

        // Multi-year idle for calibrated track caps cleanly at 135.0
        val after5Years = TrackFormCalculator.computeEffectiveRd(45.0, 20, now - 5L * 365 * dayMs, now)
        assertEquals(135.0, after5Years, 0.001)

        // Never shrinks an uncalibrated 200.0 track
        assertEquals(
            200.0,
            TrackFormCalculator.computeEffectiveRd(200.0, 0, now - 10 * dayMs, now),
            0.001,
        )
    }

    @Test
    fun momentumMultiplier_usesNetCountNotPercentageAndIsSameDirectionOnly() {
        // 1 win / 0 losses (net +1) -> 1.08x, far smaller than 10 wins / 0 losses (net +10) -> 1.80x
        assertEquals(1.08, TrackFormCalculator.momentumMultiplierFor(netForm = 1, delta = 10.0), 0.001)
        assertEquals(1.80, TrackFormCalculator.momentumMultiplierFor(netForm = 10, delta = 10.0), 0.001)
        // Clamped past 10
        assertEquals(1.80, TrackFormCalculator.momentumMultiplierFor(netForm = 14, delta = 10.0), 0.001)
        // 5W / 5L (net 0) -> neutral
        assertEquals(1.00, TrackFormCalculator.momentumMultiplierFor(netForm = 0, delta = 10.0), 0.001)
        // Counter-streak loss during hot streak stays 1.00x (no harsh whiplash)
        assertEquals(1.00, TrackFormCalculator.momentumMultiplierFor(netForm = 8, delta = -10.0), 0.001)
        // Counter-streak win during cold streak stays 1.00x
        assertEquals(1.00, TrackFormCalculator.momentumMultiplierFor(netForm = -6, delta = 10.0), 0.001)
        // Same-direction loss during cold streak scales up to 1.48x
        assertEquals(1.48, TrackFormCalculator.momentumMultiplierFor(netForm = -6, delta = -10.0), 0.001)
    }

    @Test
    fun uncalibratedOpponent_dampensEarlyLoserWhilePreservingWinnerClimb() {
        val now = 1_800_000_000_000L
        val sleeper = makeTrack("sleeper", elo = 1500.0, rd = 200.0, matches = 0)
        val earlyVictim = makeTrack("victim", elo = 1700.0, rd = 200.0, matches = 1)

        val res = EloMath.evaluateMatchup(sleeper, earlyVictim, ComparisonOutcome.WINNER_A, null, now)
        assertFalse(res.trackALossDampened)
        assertTrue(res.trackBLossDampened)
        assertTrue("Winner should still climb aggressively, got ${res.deltaA}", res.deltaA > 55.0)
        assertTrue("Early loser should be softened (~-8.5), got ${res.deltaB}", res.deltaB > -12.0)

        // Once the winner reaches 5+ matches, losses are no longer dampened
        val provenWinner = sleeper.copy(matchCount = 5, ratingDeviation = 150.0)
        val resProven = EloMath.evaluateMatchup(provenWinner, earlyVictim, ComparisonOutcome.WINNER_A, null, now)
        assertFalse(resProven.trackBLossDampened)
        assertTrue("Loss against calibrated winner should be full strength, got ${resProven.deltaB}", resProven.deltaB < -20.0)
    }

    @Test
    fun momentumAndOverplayShield_applyInDocumentedOrder() {
        val now = 1_800_000_000_000L
        val coldTrack = makeTrack("cold", elo = 1600.0, rd = 100.0, matches = 10)
        val opponent = makeTrack("opp", elo = 1600.0, rd = 100.0, matches = 10)

        // Cold track: 0W / 8L -> netForm = -8 -> 1.64x on loss
        val coldForm = TrackRecentForm("cold", wins = 0, losses = 8, ties = 0, lastComparedAtMs = now, storedRd = 100.0, effectiveRd = 100.0)
        val neutralForm = TrackRecentForm("opp", wins = 4, losses = 4, ties = 0, lastComparedAtMs = now, storedRd = 100.0, effectiveRd = 100.0)

        // Equal Elo, K=18 -> base loss = -9.0 -> momentum 1.64x = -14.76 -> 50% overplay shield = -7.38
        val res = EloMath.evaluateMatchup(
            trackA = coldTrack,
            trackB = opponent,
            outcome = ComparisonOutcome.WINNER_B,
            sessionId = null,
            nowMs = now,
            recentPlaysA = 10,
            overplayThreshold = 5,
            overplayLossShieldPct = 50.0,
            recentFormA = coldForm,
            recentFormB = neutralForm,
        )
        assertTrue(res.trackALossShielded)
        assertEquals(-7.38, res.deltaA, 0.05)
        assertEquals(9.0, res.deltaB, 0.05)
    }

    @Test
    fun fromLogs_capsAtLast10AndComputesQuietFormStatus() {
        val now = 1_800_000_000_000L
        val track = makeTrack("t", elo = 1500.0, rd = 45.0, matches = 12)

        // Zero logs -> Building, no drift
        val empty = TrackFormCalculator.fromLogs(track, emptyList(), now)
        assertEquals(FormStatus.BUILDING, empty.status)
        assertEquals("0W · 0L", empty.recordSummary)
        assertEquals(0.0, empty.driftAdded, 0.001)

        // 12 logs: 2 oldest are losses, 10 newest are 7 wins + 2 losses + 1 tie
        val logs = buildList {
            add(makeLog(1, "other", "t", createdAt = now - 12 * 1000L))
            add(makeLog(2, "other", "t", createdAt = now - 11 * 1000L))
            for (i in 3L..9L) {
                add(makeLog(i, "t", "other", createdAt = now - (13 - i) * 1000L))
            }
            add(makeLog(10, "other", "t", createdAt = now - 3 * 1000L))
            add(makeLog(11, "other", "t", createdAt = now - 2 * 1000L))
            add(makeLog(12, "t", "other", createdAt = now - 1 * 1000L, isTie = true))
        }
        val form = TrackFormCalculator.fromLogs(track, logs, now)
        assertEquals(7, form.wins)
        assertEquals(2, form.losses)
        assertEquals(1, form.ties)
        assertEquals(5, form.netForm)
        assertEquals(FormStatus.RISING, form.status)
        assertEquals("7W · 2L · 1T", form.recordSummary)
    }

    @Test
    fun evaluateOrderedList_respectsDriftedRdAndMomentum() {
        val now = 1_800_000_000_000L
        val hotWinner = makeTrack("hot", elo = 1500.0, rd = 100.0, matches = 10)
        val neutralLoser = makeTrack("neu", elo = 1500.0, rd = 100.0, matches = 10)
        val hotForm = TrackRecentForm("hot", wins = 10, losses = 0, ties = 0, lastComparedAtMs = now, storedRd = 100.0, effectiveRd = 100.0)
        val neutralForm = TrackRecentForm("neu", wins = 5, losses = 5, ties = 0, lastComparedAtMs = now, storedRd = 100.0, effectiveRd = 100.0)

        val baseline = EloMath.evaluateOrderedList(
            orderedTracks = listOf(hotWinner, neutralLoser),
            sessionId = "s_base",
            nowMs = now,
        )
        val boosted = EloMath.evaluateOrderedList(
            orderedTracks = listOf(hotWinner, neutralLoser),
            sessionId = "s_hot",
            nowMs = now,
            recentFormsByTrackId = mapOf("hot" to hotForm, "neu" to neutralForm),
        )
        val baseGain = baseline.deltasByTrackId["hot"]!!
        val hotGain = boosted.deltasByTrackId["hot"]!!
        assertEquals(baseGain * 1.80, hotGain, 0.05)
        // Hot winner (netForm +10) against an equal-Elo peer pauses RD contraction in ordered list too
        val updatedHot = boosted.updatedTracks.first { it.trackId == "hot" }
        assertEquals(hotWinner.ratingDeviation, updatedHot.ratingDeviation, 0.001)
    }

    @Test
    fun binarySearchLogs_excludedFromRecentFormForTargetAndOpponents() {
        val now = 1_800_000_000_000L
        val target = makeTrack("target", elo = 1500.0, rd = 140.0, matches = 2)
        val benchA = makeTrack("bench_a", elo = 1550.0, rd = 80.0, matches = 15)
        val benchB = makeTrack("bench_b", elo = 1480.0, rd = 80.0, matches = 15)

        var session = com.example.domain.BinarySearchRankEngine.startSession(
            target = target,
            allTracks = listOf(target, benchA, benchB),
        )!!
        while (!session.isComplete) {
            session = com.example.domain.BinarySearchRankEngine.applyVote(
                session,
                com.example.domain.BinarySearchVote.PREFER_TARGET,
            )
        }
        val result = com.example.domain.BinarySearchRankEngine.finalizePlacement(session, nowMs = now)

        assertTrue(result.logs.isNotEmpty())
        assertTrue(
            result.logs.all { it.sessionId == com.example.domain.BinarySearchRankEngine.BINARY_SEARCH_LOG_TAG },
        )
        assertEquals(target.matchCount + result.comparisonsCount, result.targetAfter.matchCount)
        assertTrue(result.targetAfter.ratingDeviation < target.ratingDeviation)

        val priorTargetWin = makeLog(1, "target", "old_opp", createdAt = now - 5 * TrackFormCalculator.MS_PER_DAY)
        val targetForm = TrackFormCalculator.fromLogs(
            track = result.targetAfter,
            logsForTrack = result.logs + priorTargetWin,
            nowMs = now,
        )
        assertEquals(1, targetForm.wins)
        assertEquals(0, targetForm.losses)
        assertEquals(0, targetForm.ties)
        assertEquals(now - 5 * TrackFormCalculator.MS_PER_DAY, targetForm.lastComparedAtMs)

        val priorBenchWin = makeLog(2, "bench_a", "old_opp", createdAt = now - 10 * TrackFormCalculator.MS_PER_DAY)
        val benchForm = TrackFormCalculator.fromLogs(
            track = benchA,
            logsForTrack = result.logs + priorBenchWin,
            nowMs = now,
        )
        assertEquals(1, benchForm.wins)
        assertEquals(0, benchForm.losses)
        assertEquals(0, benchForm.ties)
        assertEquals(now - 10 * TrackFormCalculator.MS_PER_DAY, benchForm.lastComparedAtMs)
    }

    @Test
    fun dragReorderLogs_taggedAndLegacy_excludedFromRecentFormForDraggedAndPassedTracks() {
        val now = 1_800_000_000_000L
        val tracks = (0 until 12).map { i ->
            makeTrack("t_$i", elo = 2100.0 - i * 10.0, rd = 120.0, matches = 0, tier = 1)
        }

        // 1. New DragRankEloEngine logs carry DRAG_REORDER_LOG_TAG and must never create form streaks
        val drag = com.example.domain.DragRankEloEngine.computeDragReorder(
            visibleTracks = tracks,
            fromIndex = 11,
            toIndex = 0,
            nowMs = now,
        )!!
        assertEquals(11, drag.logs.size)
        assertTrue(drag.logs.all { it.sessionId == com.example.domain.DragRankEloEngine.DRAG_REORDER_LOG_TAG })

        val draggedForm = TrackFormCalculator.fromLogs(
            track = drag.movedTrackAfter,
            logsForTrack = drag.logs,
            nowMs = now,
        )
        assertEquals(0, draggedForm.wins)
        assertEquals(0, draggedForm.losses)
        assertEquals(FormStatus.BUILDING, draggedForm.status)

        val passedTopTrackForm = TrackFormCalculator.fromLogs(
            track = tracks.first(),
            logsForTrack = drag.logs,
            nowMs = now,
        )
        assertEquals(0, passedTopTrackForm.wins)
        assertEquals(0, passedTopTrackForm.losses)
        assertEquals(FormStatus.BUILDING, passedTopTrackForm.status)

        // 2. Legacy drag rows already in DB (sessionId = null, !isTie, one side delta == 0.0) are also excluded,
        // while a genuine 1v1 Quick Match row (both deltas non-zero) is preserved.
        val legacyDragLogs = (1L..10L).map { idx ->
            ComparisonLogEntity(
                id = idx,
                sessionId = null,
                winnerTrackId = if (idx <= 8L) "t_0" else "other_$idx",
                loserTrackId = if (idx <= 8L) "other_$idx" else "t_0",
                isTie = false,
                winnerEloDelta = if (idx <= 8L) 5.0 else 0.0,
                loserEloDelta = if (idx <= 8L) 0.0 else -5.0,
                kFactor = 12.0,
                createdAt = now - idx * 1000L,
            )
        }
        val realQuickMatch = makeLog(99L, "t_0", "real_opp", createdAt = now - 60_000L)
        val retroForm = TrackFormCalculator.fromLogs(
            track = tracks.first().copy(matchCount = 1),
            logsForTrack = legacyDragLogs + realQuickMatch,
            nowMs = now,
        )
        assertEquals(1, retroForm.wins)
        assertEquals(0, retroForm.losses)
        assertEquals(FormStatus.BUILDING, retroForm.status)
    }

    @Test
    fun orderedSessionBatch_collapsesToSingleFormEvent_whileSeparateSession1v1sCountIndividually() {
        val now = 1_800_000_000_000L
        // 11-track ordered session where "hero" finishes 3rd -> 8 pairwise wins + 2 pairwise losses in 1 batch
        val ordered = (0 until 11).map { i ->
            val id = if (i == 2) "hero" else "s_$i"
            makeTrack(id, elo = 1600.0 - i * 5.0, rd = 120.0, matches = 0, tier = 1)
        }
        val batchResult = EloMath.evaluateOrderedList(
            orderedTracks = ordered,
            sessionId = "sess_batch_1",
            nowMs = now,
        )
        val updatedHero = batchResult.updatedTracks.first { it.trackId == "hero" }
        assertEquals(1, updatedHero.matchCount)
        val heroBatchRows = batchResult.logs.filter { it.winnerTrackId == "hero" || it.loserTrackId == "hero" }
        assertEquals(10, heroBatchRows.size)

        // Must collapse all 10 simultaneous batch rows into 1 net Win (Building, NOT 8W · 2L Rising!)
        val batchForm = TrackFormCalculator.fromLogs(
            track = updatedHero,
            logsForTrack = heroBatchRows,
            nowMs = now,
        )
        assertEquals(1, batchForm.wins)
        assertEquals(0, batchForm.losses)
        assertEquals(0, batchForm.ties)
        assertEquals(FormStatus.BUILDING, batchForm.status)

        // Meanwhile, 4 separate 1v1 Session Burst matchups in the same session (distinct timestamps) count as 4
        val burstLogs = (1L..4L).map { idx ->
            ComparisonLogEntity(
                id = 500L + idx,
                sessionId = "sess_burst_2",
                winnerTrackId = "hero",
                loserTrackId = "opp_$idx",
                isTie = false,
                winnerEloDelta = 12.0,
                loserEloDelta = -12.0,
                kFactor = 20.0,
                createdAt = now + idx * 5_000L,
            )
        }
        val combinedForm = TrackFormCalculator.fromLogs(
            track = updatedHero.copy(matchCount = 5),
            logsForTrack = heroBatchRows + burstLogs,
            nowMs = now + 30_000L,
        )
        assertEquals(5, combinedForm.wins)
        assertEquals(0, combinedForm.losses)
        assertEquals(FormStatus.RISING, combinedForm.status)
    }

    @Test
    fun streakRdPause_pausesAtNet3ResumesBySingleStepOnBreakOrTieAndContractsOnExpectedMismatches() {
        val now = 1_800_000_000_000L
        val (initRd, initMatches) = com.example.domain.EloSeedingEngine.initialMaturityForTier(1)

        var track = makeTrack("streak", elo = 1600.0, rd = initRd, matches = initMatches, tier = 1)
        val logs = mutableListOf<ComparisonLogEntity>()
        val rdAfterMatch = mutableListOf<Double>()

        // 1. Run 10 straight wins against equal-Elo calibrated peers (RD = 90)
        for (i in 0 until 10) {
            val t = now + i * 1_000L
            val form = TrackFormCalculator.fromLogs(track, logs, t)
            val opp = makeTrack("opp_$i", elo = track.elo, rd = 90.0, matches = 10, tier = 1)
            val res = EloMath.evaluateMatchup(
                trackA = track,
                trackB = opp,
                outcome = ComparisonOutcome.WINNER_A,
                sessionId = null,
                nowMs = t,
                recentFormA = form,
            )
            track = res.updatedTrackA
            logs.add(res.log.copy(id = (i + 1).toLong()))
            rdAfterMatch.add(track.ratingDeviation)
        }

        // First 3 wins (prior netForm 0, +1, +2) contract RD normally (0.90x each step)
        assertTrue(rdAfterMatch[0] < initRd)
        assertTrue(rdAfterMatch[1] < rdAfterMatch[0])
        assertTrue(rdAfterMatch[2] < rdAfterMatch[1])
        val pausedRd = rdAfterMatch[2]

        // Wins 4..10 (prior netForm +3..+9) pause RD contraction cleanly at the exact same value
        for (idx in 3 until 10) {
            assertEquals("Expected RD to stay paused on win #${idx + 1}", pausedRd, rdAfterMatch[idx], 0.001)
        }

        // 2. Taking a counter-streak loss resumes RD contraction by exactly 1 normal step (no retroactive catch-up)
        val hotForm = TrackFormCalculator.fromLogs(track, logs, now + 20_000L)
        val peerOpp = makeTrack("peer_loss", elo = track.elo, rd = 90.0, matches = 10, tier = 1)
        val lossRes = EloMath.evaluateMatchup(
            trackA = track,
            trackB = peerOpp,
            outcome = ComparisonOutcome.WINNER_B,
            sessionId = null,
            nowMs = now + 20_000L,
            recentFormA = hotForm,
        )
        assertEquals(pausedRd * EloMath.RD_DECAY_VS_CALIBRATED, lossRes.updatedTrackA.ratingDeviation, 0.001)

        // 3. A tie during a hot streak also contracts RD by exactly 1 normal step (even if delta > 0 vs higher Elo)
        val higherOpp = makeTrack("higher_tie", elo = track.elo + 80.0, rd = 90.0, matches = 10, tier = 1)
        val tieRes = EloMath.evaluateMatchup(
            trackA = track,
            trackB = higherOpp,
            outcome = ComparisonOutcome.TIE,
            sessionId = null,
            nowMs = now + 21_000L,
            recentFormA = hotForm,
        )
        assertEquals(pausedRd * EloMath.RD_DECAY_VS_CALIBRATED, tieRes.updatedTrackA.ratingDeviation, 0.001)

        // 4. Expected-mismatch safeguard: a #1 favorite (2000 Elo) on a hot streak beating a 1800 Elo track
        //    (expectedScore ~= 0.76 >= 0.70) still contracts RD normally so #1 never gets stuck at high RD
        val kingTrack = makeTrack("king", elo = 2000.0, rd = 110.0, matches = 10, tier = 1)
        val weakerOpp = makeTrack("weak", elo = 1800.0, rd = 90.0, matches = 10, tier = 1)
        val kingForm = TrackRecentForm("king", wins = 8, losses = 0, ties = 0, lastComparedAtMs = now, storedRd = 110.0, effectiveRd = 110.0)
        val kingWin = EloMath.evaluateMatchup(
            trackA = kingTrack,
            trackB = weakerOpp,
            outcome = ComparisonOutcome.WINNER_A,
            sessionId = null,
            nowMs = now + 22_000L,
            recentFormA = kingForm,
        )
        assertEquals(110.0 * EloMath.RD_DECAY_VS_CALIBRATED, kingWin.updatedTrackA.ratingDeviation, 0.001)

        // 5. Cold streak symmetry: losing to a peer pauses RD, while losing an expected mismatch (last-place track)
        //    or bouncing back with a win contracts RD by 1 normal step
        val coldTrack = makeTrack("cold_streak", elo = 1400.0, rd = 110.0, matches = 8, tier = 2)
        val coldForm = TrackRecentForm("cold_streak", wins = 0, losses = 5, ties = 0, lastComparedAtMs = now, storedRd = 110.0, effectiveRd = 110.0)
        val coldPeerLoss = EloMath.evaluateMatchup(
            trackA = coldTrack,
            trackB = makeTrack("cold_peer", elo = 1400.0, rd = 90.0, matches = 10, tier = 2),
            outcome = ComparisonOutcome.WINNER_B,
            sessionId = null,
            nowMs = now + 23_000L,
            recentFormA = coldForm,
        )
        assertEquals(110.0, coldPeerLoss.updatedTrackA.ratingDeviation, 0.001)

        val coldMismatchLoss = EloMath.evaluateMatchup(
            trackA = coldTrack,
            trackB = makeTrack("much_stronger", elo = 1650.0, rd = 90.0, matches = 10, tier = 1),
            outcome = ComparisonOutcome.WINNER_B,
            sessionId = null,
            nowMs = now + 24_000L,
            recentFormA = coldForm,
        )
        assertEquals(110.0 * EloMath.RD_DECAY_VS_CALIBRATED, coldMismatchLoss.updatedTrackA.ratingDeviation, 0.001)

        val coldBounceWin = EloMath.evaluateMatchup(
            trackA = coldTrack,
            trackB = makeTrack("cold_peer_win", elo = 1400.0, rd = 90.0, matches = 10, tier = 2),
            outcome = ComparisonOutcome.WINNER_A,
            sessionId = null,
            nowMs = now + 25_000L,
            recentFormA = coldForm,
        )
        assertEquals(110.0 * EloMath.RD_DECAY_VS_CALIBRATED, coldBounceWin.updatedTrackA.ratingDeviation, 0.001)
    }
}
