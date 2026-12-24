package com.example.domain

import com.example.data.db.ComparisonLogEntity
import com.example.data.db.TrackEloEntity
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.pow

enum class ComparisonOutcome {
    WINNER_A,
    WINNER_B,
    TIE,
}

data class ComparisonUpdateResult(
    val updatedTrackA: TrackEloEntity,
    val updatedTrackB: TrackEloEntity,
    val deltaA: Double,
    val deltaB: Double,
    val effectiveK: Double,
    val log: ComparisonLogEntity,
    val trackALossShielded: Boolean = false,
    val trackBLossShielded: Boolean = false,
)

data class OrderedRankingResult(
    val updatedTracks: List<TrackEloEntity>,
    val deltasByTrackId: Map<String, Double>,
    val logs: List<ComparisonLogEntity>,
)

/**
 * Dynamic Chess Elo + Glicko-2-inspired Rating Deviation (RD) math engine:
 * - Dynamic K-factors: K=28 (<10 matches), K=18 (10-25 matches or RD <= 125), K=12 (>25 matches or RD <= 75)
 * - Match-Count-Decayed Upset Multiplier: on upsets (lower-Elo track beating or tying a higher-Elo
 *   track), Elo movement scales with the Elo gap — e.g. within Tier 1 (0 matches, K=18): ~±9 on
 *   equal Elo, ~±39 on a 200-Elo upset, ~±54 on a 300-Elo upset; in Tiers 2-4 (0 matches, K=28):
 *   ±14 on equal Elo and ~±61 on a 200-Elo upset for faster initial tier calibration. Each track's
 *   multiplier decays smoothly with its own matchCount down to 1.0x at 15+ matches so battle-tested
 *   songs stay rock-solid even when upset by an unranked track.
 * - Supports decisive wins (1.0 / 0.0) and Too Close to Call ties (0.5 / 0.5)
 * - Asymmetric Overplay Loss Shield: when a track has been played heavily within the Ear Fatigue
 *   window (`recentPlays > overplayThreshold`), negative Elo deltas are dampened by
 *   `overplayLossShieldPct` to protect against temporary ear fatigue while wins remain 100%
 * - Shrinks per-track ratingDeviation toward 45.0 with each comparison
 */
object EloMath {

    const val K_EARLY = 28.0
    const val K_MATURE = 18.0
    const val K_STABLE = 12.0
    const val RD_MATURE_CAP = 125.0
    const val RD_STABLE_CAP = 75.0

    const val UPSET_GAP_UNIT_ELO = 200.0
    const val UPSET_EXTRA_PER_200_ELO = 1.85
    const val MAX_UPSET_MULTIPLIER = 3.50
    const val UPSET_DECAY_MATCHES = 15

    fun kFactorFor(
        matchCount: Int,
        ratingDeviation: Double = TrackEloEntity.DEFAULT_RATING_DEVIATION,
    ): Double {
        val byMatches = when {
            matchCount < 10 -> K_EARLY
            matchCount <= 25 -> K_MATURE
            else -> K_STABLE
        }
        val byRd = when {
            ratingDeviation <= RD_STABLE_CAP -> K_STABLE
            ratingDeviation <= RD_MATURE_CAP -> K_MATURE
            else -> K_EARLY
        }
        return minOf(byMatches, byRd)
    }

    /**
     * Computes an upset multiplier >= 1.0 for a track participating in an upset of [upsetGapElo] points.
     *
     * - Returns `1.0` for 0-gap matches, expected favorite wins (`upsetGapElo <= 0`), or mature
     *   tracks (`matchCount >= 15`).
     * - Driven by [matchCount] (not pre-penalized by Tier 1's starting RD=120) so unranked Tier 1
     *   200-Elo upsets move ~±39 (vs ~±9 on equal Elo), while decaying smoothly to 1.0x as matches
     *   accumulate.
     */
    fun upsetMultiplierFor(
        upsetGapElo: Double,
        matchCount: Int,
    ): Double {
        if (upsetGapElo <= 0.0) return 1.0
        val matchFactor = ((UPSET_DECAY_MATCHES - matchCount).coerceAtLeast(0).toDouble() /
            UPSET_DECAY_MATCHES.toDouble())
        if (matchFactor <= 0.0) return 1.0

        val gapRatio = (upsetGapElo / UPSET_GAP_UNIT_ELO).coerceAtLeast(0.0)
        return (1.0 + gapRatio * UPSET_EXTRA_PER_200_ELO * matchFactor)
            .coerceAtMost(MAX_UPSET_MULTIPLIER)
    }

    fun expectedScore(ratingA: Double, ratingB: Double): Double {
        return 1.0 / (1.0 + 10.0.pow((ratingB - ratingA) / 400.0))
    }

    /**
     * Smooth Glicko-2-inspired uncertainty contraction:
     * Facing a confident low-RD anchor contracts RD slightly faster than facing another uncertain track.
     */
    fun nextRatingDeviation(currentRd: Double, opponentRd: Double): Double {
        val factor = if (opponentRd <= 110.0) 0.86 else 0.90
        return max(TrackEloEntity.MIN_RATING_DEVIATION, currentRd * factor)
    }

    fun evaluateMatchup(
        trackA: TrackEloEntity,
        trackB: TrackEloEntity,
        outcome: ComparisonOutcome,
        sessionId: String?,
        nowMs: Long = System.currentTimeMillis(),
        recentPlaysA: Int = 0,
        recentPlaysB: Int = 0,
        overplayThreshold: Int = 5,
        overplayLossShieldPct: Double = 0.0,
    ): ComparisonUpdateResult {
        val scoreA = when (outcome) {
            ComparisonOutcome.WINNER_A -> 1.0
            ComparisonOutcome.WINNER_B -> 0.0
            ComparisonOutcome.TIE -> 0.5
        }
        val scoreB = 1.0 - scoreA

        val expectedA = expectedScore(trackA.elo, trackB.elo)
        val expectedB = 1.0 - expectedA

        val kA = kFactorFor(trackA.matchCount, trackA.ratingDeviation)
        val kB = kFactorFor(trackB.matchCount, trackB.ratingDeviation)

        val baseDeltaA = kA * (scoreA - expectedA)
        val baseDeltaB = kB * (scoreB - expectedB)

        val upsetGap = when (outcome) {
            ComparisonOutcome.WINNER_A -> (trackB.elo - trackA.elo).coerceAtLeast(0.0)
            ComparisonOutcome.WINNER_B -> (trackA.elo - trackB.elo).coerceAtLeast(0.0)
            ComparisonOutcome.TIE -> abs(trackA.elo - trackB.elo)
        }
        val upsetMultA = upsetMultiplierFor(upsetGap, trackA.matchCount)
        val upsetMultB = upsetMultiplierFor(upsetGap, trackB.matchCount)

        val rawDeltaA = baseDeltaA * upsetMultA
        val rawDeltaB = baseDeltaB * upsetMultB

        val clampedShield = overplayLossShieldPct.coerceIn(0.0, 90.0)
        val shieldMultiplier = 1.0 - (clampedShield / 100.0)
        val shieldActiveA = clampedShield > 0.0 && recentPlaysA > overplayThreshold && rawDeltaA < 0.0
        val shieldActiveB = clampedShield > 0.0 && recentPlaysB > overplayThreshold && rawDeltaB < 0.0

        val deltaA = if (shieldActiveA) rawDeltaA * shieldMultiplier else rawDeltaA
        val deltaB = if (shieldActiveB) rawDeltaB * shieldMultiplier else rawDeltaB

        val updatedA = trackA.copy(
            elo = trackA.elo + deltaA,
            ratingDeviation = nextRatingDeviation(trackA.ratingDeviation, trackB.ratingDeviation),
            matchCount = trackA.matchCount + 1,
            updatedAt = nowMs,
        )
        val updatedB = trackB.copy(
            elo = trackB.elo + deltaB,
            ratingDeviation = nextRatingDeviation(trackB.ratingDeviation, trackA.ratingDeviation),
            matchCount = trackB.matchCount + 1,
            updatedAt = nowMs,
        )

        val isTie = outcome == ComparisonOutcome.TIE
        val winnerId: String
        val loserId: String
        val winnerDelta: Double
        val loserDelta: Double

        if (outcome == ComparisonOutcome.WINNER_B) {
            winnerId = trackB.trackId
            loserId = trackA.trackId
            winnerDelta = deltaB
            loserDelta = deltaA
        } else {
            winnerId = trackA.trackId
            loserId = trackB.trackId
            winnerDelta = deltaA
            loserDelta = deltaB
        }

        val effectiveK = (kA + kB) / 2.0
        val log = ComparisonLogEntity(
            sessionId = sessionId,
            winnerTrackId = winnerId,
            loserTrackId = loserId,
            isTie = isTie,
            winnerEloDelta = winnerDelta,
            loserEloDelta = loserDelta,
            kFactor = effectiveK,
            createdAt = nowMs,
        )

        return ComparisonUpdateResult(
            updatedTrackA = updatedA,
            updatedTrackB = updatedB,
            deltaA = deltaA,
            deltaB = deltaB,
            effectiveK = effectiveK,
            log = log,
            trackALossShielded = shieldActiveA,
            trackBLossShielded = shieldActiveB,
        )
    }

    /**
     * Converts a ranked ordering of 3-7 tracks into balanced pairwise Elo updates.
     * Scales each pairwise K-factor by 1/(n-1) so ordering a full session has the same rating
     * magnitude as a single high-signal comparison per track without over-inflating ratings.
     */
    fun evaluateOrderedList(
        orderedTracks: List<TrackEloEntity>,
        sessionId: String,
        nowMs: Long = System.currentTimeMillis(),
        recentPlaysByTrack: Map<String, Int> = emptyMap(),
        overplayThreshold: Int = 5,
        overplayLossShieldPct: Double = 0.0,
    ): OrderedRankingResult {
        val n = orderedTracks.size
        if (n < 2) {
            return OrderedRankingResult(orderedTracks, emptyMap(), emptyList())
        }

        val clampedShield = overplayLossShieldPct.coerceIn(0.0, 90.0)
        val shieldMultiplier = 1.0 - (clampedShield / 100.0)
        val scale = 1.0 / (n - 1).toDouble()
        val deltaAccum = orderedTracks.associate { it.trackId to 0.0 }.toMutableMap()
        val logs = mutableListOf<ComparisonLogEntity>()

        for (i in 0 until n) {
            for (j in (i + 1) until n) {
                val winner = orderedTracks[i]
                val loser = orderedTracks[j]
                val expWinner = expectedScore(winner.elo, loser.elo)
                val expLoser = 1.0 - expWinner

                val kW = kFactorFor(winner.matchCount, winner.ratingDeviation) * scale
                val kL = kFactorFor(loser.matchCount, loser.ratingDeviation) * scale
                val upsetGap = (loser.elo - winner.elo).coerceAtLeast(0.0)
                val dW = kW * (1.0 - expWinner) * upsetMultiplierFor(upsetGap, winner.matchCount)
                val rawDL = kL * (0.0 - expLoser) * upsetMultiplierFor(upsetGap, loser.matchCount)
                val loserPlays = recentPlaysByTrack[loser.trackId] ?: 0
                val dL = if (clampedShield > 0.0 && loserPlays > overplayThreshold && rawDL < 0.0) {
                    rawDL * shieldMultiplier
                } else {
                    rawDL
                }

                deltaAccum[winner.trackId] = (deltaAccum[winner.trackId] ?: 0.0) + dW
                deltaAccum[loser.trackId] = (deltaAccum[loser.trackId] ?: 0.0) + dL

                logs.add(
                    ComparisonLogEntity(
                        sessionId = sessionId,
                        winnerTrackId = winner.trackId,
                        loserTrackId = loser.trackId,
                        isTie = false,
                        winnerEloDelta = dW,
                        loserEloDelta = dL,
                        kFactor = (kW + kL) / 2.0,
                        createdAt = nowMs,
                    ),
                )
            }
        }

        val avgOpponentRd = orderedTracks.map { it.ratingDeviation }.average()
        val updated = orderedTracks.map { track ->
            val delta = deltaAccum[track.trackId] ?: 0.0
            track.copy(
                elo = track.elo + delta,
                ratingDeviation = nextRatingDeviation(track.ratingDeviation, avgOpponentRd),
                matchCount = track.matchCount + 1,
                updatedAt = nowMs,
            )
        }

        return OrderedRankingResult(
            updatedTracks = updated,
            deltasByTrackId = deltaAccum,
            logs = logs,
        )
    }
}
