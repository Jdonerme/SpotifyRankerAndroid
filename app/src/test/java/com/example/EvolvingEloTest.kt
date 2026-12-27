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
        // 1 win / 0 losses (net +1) -> 1.05x, far smaller than 10 wins / 0 losses (net +10) -> 1.50x
        assertEquals(1.05, TrackFormCalculator.momentumMultiplierFor(netForm = 1, delta = 10.0), 0.001)
        assertEquals(1.50, TrackFormCalculator.momentumMultiplierFor(netForm = 10, delta = 10.0), 0.001)
        // Clamped past 10
        assertEquals(1.50, TrackFormCalculator.momentumMultiplierFor(netForm = 14, delta = 10.0), 0.001)
        // 5W / 5L (net 0) -> neutral
        assertEquals(1.00, TrackFormCalculator.momentumMultiplierFor(netForm = 0, delta = 10.0), 0.001)
        // Counter-streak loss during hot streak stays 1.00x (no harsh whiplash)
        assertEquals(1.00, TrackFormCalculator.momentumMultiplierFor(netForm = 8, delta = -10.0), 0.001)
        // Counter-streak win during cold streak stays 1.00x
        assertEquals(1.00, TrackFormCalculator.momentumMultiplierFor(netForm = -6, delta = 10.0), 0.001)
        // Same-direction loss during cold streak scales up to 1.30x
        assertEquals(1.30, TrackFormCalculator.momentumMultiplierFor(netForm = -6, delta = -10.0), 0.001)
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

        // Cold track: 0W / 8L -> netForm = -8 -> 1.40x on loss
        val coldForm = TrackRecentForm("cold", wins = 0, losses = 8, ties = 0, lastComparedAtMs = now, storedRd = 100.0, effectiveRd = 100.0)
        val neutralForm = TrackRecentForm("opp", wins = 4, losses = 4, ties = 0, lastComparedAtMs = now, storedRd = 100.0, effectiveRd = 100.0)

        // Equal Elo, K=18 -> base loss = -9.0 -> momentum 1.40x = -12.6 -> 50% overplay shield = -6.3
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
        assertEquals(-6.3, res.deltaA, 0.05)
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
        assertEquals(baseGain * 1.50, hotGain, 0.05)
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
}
