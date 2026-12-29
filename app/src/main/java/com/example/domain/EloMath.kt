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
    val trackALossDampened: Boolean = false,
    val trackBLossDampened: Boolean = false,
)

data class OrderedRankingResult(
    val updatedTracks: List<TrackEloEntity>,
    val deltasByTrackId: Map<String, Double>,
    val logs: List<ComparisonLogEntity>,
)

/**
 * Dynamic Chess Elo + Glicko-2-inspired Rating Deviation (RD) math engine:
 * - Dynamic K-factors: K=28 (<10 matches), K=18 (10-25 matches or RD <= 85), K=12 (>25 matches or RD <= 60)
 * - Lazy Time-Based RD Drift: when a track rests >= 1 day without comparisons, its effective RD
 *   gently drifts up via `TrackFormCalculator` so long-term tastes can evolve without replaying history.
 * - Asymmetric Uncalibrated Loss Dampening: on upsets, winners keep their full match-count-decayed
 *   upset multiplier so sleepers climb quickly, while losers against uncalibrated opponents
 *   (`matchCount < 5`) have their negative shift softened by opponent reliability (`0.40x..0.88x`)
 *   without stacking their own upset penalty.
 * - Bounded Same-Direction Momentum: derives net count (`wins - losses`) over the track's last 10
 *   comparisons (`1.00x..1.80x`, same direction only).
 * - Streak-Aware RD Contraction: pauses RD contraction while a track is on a Rising/Cooling streak
 *   (`|netForm| >= 3`) continuing in the same direction against peers or upsets, while resuming
 *   normal 1-step contraction (`0.90x` vs calibrated / `0.93x` vs fresh) on mixed results, ties,
 *   or expected mismatches (`expected >= 0.70` on wins / `<= 0.30` on losses).
 * - Supports decisive wins (1.0 / 0.0) and Too Close to Call ties (0.5 / 0.5)
 * - Asymmetric Overplay Loss Shield: final safeguard dampening negative deltas during ear fatigue.
 * - Contracts effective RD toward 45.0 with each comparison.
 */
object EloMath {

    const val K_EARLY = 28.0
    const val K_MATURE = 18.0
    const val K_STABLE = 12.0
    const val RD_MATURE_CAP = 85.0
    const val RD_STABLE_CAP = 60.0

    const val RD_DECAY_VS_CALIBRATED = 0.90
    const val RD_DECAY_VS_UNCALIBRATED = 0.93
    const val STREAK_RD_PAUSE_THRESHOLD = TrackFormCalculator.FORM_TREND_THRESHOLD
    const val EXPECTED_MISMATCH_WIN_THRESHOLD = 0.70
    const val EXPECTED_MISMATCH_LOSS_THRESHOLD = 0.30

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
     * Smooth Glicko-2-inspired uncertainty contraction with streak-aware pausing:
     * - Facing a confident low-RD anchor contracts RD slightly faster (`0.90x`) than facing another
     *   uncertain track (`0.93x`), always floored at `MIN_RATING_DEVIATION` (45.0).
     * - While on an active Rising/Cooling streak (`|netForm| >= 3`) continuing in the same direction
     *   on a non-tie matchup against a peer or upset (not an expected mismatch), RD contraction
     *   pauses so the track remains visibly uncalibrated until it hits its ceiling or floor.
     * - Once results mix (a loss on a hot streak, a win on a cold streak, a tie, or an expected
     *   mismatch like a #1 favorite beating a far weaker track), RD resumes contracting by 1 normal
     *   step without retroactive catch-up.
     */
    fun nextRatingDeviation(
        currentRd: Double,
        opponentRd: Double,
        netForm: Int = 0,
        delta: Double = 0.0,
        expectedScore: Double = 0.5,
        isTie: Boolean = false,
    ): Double {
        if (!isTie) {
            val sameDirectionStreak =
                (netForm >= STREAK_RD_PAUSE_THRESHOLD && delta > 0.0) ||
                    (netForm <= -STREAK_RD_PAUSE_THRESHOLD && delta < 0.0)
            val isExpectedMismatch =
                (delta > 0.0 && expectedScore >= EXPECTED_MISMATCH_WIN_THRESHOLD) ||
                    (delta < 0.0 && expectedScore <= EXPECTED_MISMATCH_LOSS_THRESHOLD)
            if (sameDirectionStreak && !isExpectedMismatch) {
                return max(TrackEloEntity.MIN_RATING_DEVIATION, currentRd)
            }
        }
        val factor = if (opponentRd <= 110.0) RD_DECAY_VS_CALIBRATED else RD_DECAY_VS_UNCALIBRATED
        return max(TrackEloEntity.MIN_RATING_DEVIATION, currentRd * factor)
    }

    data class PairwiseOutcomeMath(
        val deltaA: Double,
        val deltaB: Double,
        val nextRdA: Double,
        val nextRdB: Double,
        val effectiveK: Double,
        val lossDampenedA: Boolean,
        val lossDampenedB: Boolean,
        val lossShieldedA: Boolean,
        val lossShieldedB: Boolean,
    )

    /**
     * Single shared pairwise Elo/Glicko evaluation core used by Songs (`evaluateMatchup`) and
     * Favorite Albums / Artists (`FavoriteEntityMatchmaker.evaluateMatchup`).
     *
     * Runs the full pipeline in order: lazy idle RD drift -> dynamic K -> asymmetric uncalibrated
     * loss dampening / upset boost -> bounded same-direction momentum -> optional ear-fatigue
     * overplay shield -> streak-aware RD contraction.
     */
    fun computePairwiseOutcome(
        eloA: Double,
        rdA: Double,
        matchCountA: Int,
        eloB: Double,
        rdB: Double,
        matchCountB: Int,
        outcome: ComparisonOutcome,
        recentFormA: TrackRecentForm? = null,
        recentFormB: TrackRecentForm? = null,
        minRd: Double = TrackEloEntity.MIN_RATING_DEVIATION,
        recentPlaysA: Int = 0,
        recentPlaysB: Int = 0,
        overplayThreshold: Int = 5,
        overplayLossShieldPct: Double = 0.0,
    ): PairwiseOutcomeMath {
        val scoreA = when (outcome) {
            ComparisonOutcome.WINNER_A -> 1.0
            ComparisonOutcome.WINNER_B -> 0.0
            ComparisonOutcome.TIE -> 0.5
        }
        val scoreB = 1.0 - scoreA

        val effRdA = recentFormA?.effectiveRd ?: rdA
        val effRdB = recentFormB?.effectiveRd ?: rdB

        val expectedA = expectedScore(eloA, eloB)
        val expectedB = 1.0 - expectedA

        val kA = kFactorFor(matchCountA, effRdA)
        val kB = kFactorFor(matchCountB, effRdB)

        val baseDeltaA = kA * (scoreA - expectedA)
        val baseDeltaB = kB * (scoreB - expectedB)

        val upsetGap = when (outcome) {
            ComparisonOutcome.WINNER_A -> (eloB - eloA).coerceAtLeast(0.0)
            ComparisonOutcome.WINNER_B -> (eloA - eloB).coerceAtLeast(0.0)
            ComparisonOutcome.TIE -> abs(eloA - eloB)
        }

        // Upset boost on winner/tie; soften losses against uncalibrated opponents (< 5 matches)
        // without stacking the loser's own upset penalty.
        val oppBReliability = TrackFormCalculator.opponentReliabilityFor(matchCountB)
        val oppAReliability = TrackFormCalculator.opponentReliabilityFor(matchCountA)

        val lossDampenedA = baseDeltaA < 0.0 && oppBReliability < 1.0
        val lossDampenedB = baseDeltaB < 0.0 && oppAReliability < 1.0

        val adjustedA = if (lossDampenedA) {
            baseDeltaA * oppBReliability
        } else {
            baseDeltaA * upsetMultiplierFor(upsetGap, matchCountA)
        }
        val adjustedB = if (lossDampenedB) {
            baseDeltaB * oppAReliability
        } else {
            baseDeltaB * upsetMultiplierFor(upsetGap, matchCountB)
        }

        // Bounded same-direction momentum from net count of the last 10 comparisons.
        val momentumMultA = TrackFormCalculator.momentumMultiplierFor(recentFormA?.netForm ?: 0, adjustedA)
        val momentumMultB = TrackFormCalculator.momentumMultiplierFor(recentFormB?.netForm ?: 0, adjustedB)

        val rawDeltaA = adjustedA * momentumMultA
        val rawDeltaB = adjustedB * momentumMultB

        // Optional overplay loss shield runs last as final safeguard against ear fatigue (Songs only).
        val clampedShield = overplayLossShieldPct.coerceIn(0.0, 90.0)
        val shieldMultiplier = 1.0 - (clampedShield / 100.0)
        val shieldActiveA = clampedShield > 0.0 && recentPlaysA > overplayThreshold && rawDeltaA < 0.0
        val shieldActiveB = clampedShield > 0.0 && recentPlaysB > overplayThreshold && rawDeltaB < 0.0

        val deltaA = if (shieldActiveA) rawDeltaA * shieldMultiplier else rawDeltaA
        val deltaB = if (shieldActiveB) rawDeltaB * shieldMultiplier else rawDeltaB

        val isTie = outcome == ComparisonOutcome.TIE
        val nextRdA = max(
            minRd,
            nextRatingDeviation(
                currentRd = effRdA,
                opponentRd = effRdB,
                netForm = recentFormA?.netForm ?: 0,
                delta = deltaA,
                expectedScore = expectedA,
                isTie = isTie,
            ),
        )
        val nextRdB = max(
            minRd,
            nextRatingDeviation(
                currentRd = effRdB,
                opponentRd = effRdA,
                netForm = recentFormB?.netForm ?: 0,
                delta = deltaB,
                expectedScore = expectedB,
                isTie = isTie,
            ),
        )

        return PairwiseOutcomeMath(
            deltaA = deltaA,
            deltaB = deltaB,
            nextRdA = nextRdA,
            nextRdB = nextRdB,
            effectiveK = (kA + kB) / 2.0,
            lossDampenedA = lossDampenedA,
            lossDampenedB = lossDampenedB,
            lossShieldedA = shieldActiveA,
            lossShieldedB = shieldActiveB,
        )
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
        recentFormA: TrackRecentForm? = null,
        recentFormB: TrackRecentForm? = null,
    ): ComparisonUpdateResult {
        val math = computePairwiseOutcome(
            eloA = trackA.elo,
            rdA = trackA.ratingDeviation,
            matchCountA = trackA.matchCount,
            eloB = trackB.elo,
            rdB = trackB.ratingDeviation,
            matchCountB = trackB.matchCount,
            outcome = outcome,
            recentFormA = recentFormA,
            recentFormB = recentFormB,
            minRd = TrackEloEntity.MIN_RATING_DEVIATION,
            recentPlaysA = recentPlaysA,
            recentPlaysB = recentPlaysB,
            overplayThreshold = overplayThreshold,
            overplayLossShieldPct = overplayLossShieldPct,
        )

        val updatedA = trackA.copy(
            elo = trackA.elo + math.deltaA,
            ratingDeviation = math.nextRdA,
            matchCount = trackA.matchCount + 1,
            updatedAt = nowMs,
        )
        val updatedB = trackB.copy(
            elo = trackB.elo + math.deltaB,
            ratingDeviation = math.nextRdB,
            matchCount = trackB.matchCount + 1,
            updatedAt = nowMs,
        )

        val winnerId: String
        val loserId: String
        val winnerDelta: Double
        val loserDelta: Double

        if (outcome == ComparisonOutcome.WINNER_B) {
            winnerId = trackB.trackId
            loserId = trackA.trackId
            winnerDelta = math.deltaB
            loserDelta = math.deltaA
        } else {
            winnerId = trackA.trackId
            loserId = trackB.trackId
            winnerDelta = math.deltaA
            loserDelta = math.deltaB
        }

        val log = ComparisonLogEntity(
            sessionId = sessionId,
            winnerTrackId = winnerId,
            loserTrackId = loserId,
            isTie = outcome == ComparisonOutcome.TIE,
            winnerEloDelta = winnerDelta,
            loserEloDelta = loserDelta,
            kFactor = math.effectiveK,
            createdAt = nowMs,
        )

        return ComparisonUpdateResult(
            updatedTrackA = updatedA,
            updatedTrackB = updatedB,
            deltaA = math.deltaA,
            deltaB = math.deltaB,
            effectiveK = math.effectiveK,
            log = log,
            trackALossShielded = math.lossShieldedA,
            trackBLossShielded = math.lossShieldedB,
            trackALossDampened = math.lossDampenedA,
            trackBLossDampened = math.lossDampenedB,
        )
    }

    /**
     * Converts a ranked ordering of tracks into balanced pairwise Elo updates.
     * Scales each track's pairwise K-factor by `1 / activePairsForTrack` so ordering a full session
     * has the same rating magnitude as a single high-signal comparison per track without over-inflating ratings.
     *
     * Any track IDs listed in [readOnlyAnchorIds] act as fixed reference pins: session tracks gain/lose
     * Elo relative to them, while anchors keep their exact Elo, RD, matchCount, and Recent Form untouched
     * (and are omitted from [OrderedRankingResult.updatedTracks]).
     */
    fun evaluateOrderedList(
        orderedTracks: List<TrackEloEntity>,
        sessionId: String,
        nowMs: Long = System.currentTimeMillis(),
        recentPlaysByTrack: Map<String, Int> = emptyMap(),
        overplayThreshold: Int = 5,
        overplayLossShieldPct: Double = 0.0,
        recentFormsByTrackId: Map<String, TrackRecentForm> = emptyMap(),
        readOnlyAnchorIds: Set<String> = emptySet(),
    ): OrderedRankingResult {
        val n = orderedTracks.size
        if (n < 2) {
            return OrderedRankingResult(emptyList(), emptyMap(), emptyList())
        }

        val clampedShield = overplayLossShieldPct.coerceIn(0.0, 90.0)
        val shieldMultiplier = 1.0 - (clampedShield / 100.0)
        val pairCountByTrack = HashMap<String, Int>(n)
        val rdSumByTrack = HashMap<String, Double>(n)
        val expectedSumByTrack = HashMap<String, Double>(n)

        fun effectiveRdFor(track: TrackEloEntity): Double =
            recentFormsByTrackId[track.trackId]?.effectiveRd ?: track.ratingDeviation

        for (i in 0 until n) {
            val winner = orderedTracks[i]
            val winnerIsAnchor = winner.trackId in readOnlyAnchorIds
            for (j in (i + 1) until n) {
                val loser = orderedTracks[j]
                val loserIsAnchor = loser.trackId in readOnlyAnchorIds
                if (winnerIsAnchor && loserIsAnchor) continue
                val expW = expectedScore(winner.elo, loser.elo)
                val expL = 1.0 - expW
                if (!winnerIsAnchor) {
                    pairCountByTrack[winner.trackId] = (pairCountByTrack[winner.trackId] ?: 0) + 1
                    rdSumByTrack[winner.trackId] = (rdSumByTrack[winner.trackId] ?: 0.0) + effectiveRdFor(loser)
                    expectedSumByTrack[winner.trackId] = (expectedSumByTrack[winner.trackId] ?: 0.0) + expW
                }
                if (!loserIsAnchor) {
                    pairCountByTrack[loser.trackId] = (pairCountByTrack[loser.trackId] ?: 0) + 1
                    rdSumByTrack[loser.trackId] = (rdSumByTrack[loser.trackId] ?: 0.0) + effectiveRdFor(winner)
                    expectedSumByTrack[loser.trackId] = (expectedSumByTrack[loser.trackId] ?: 0.0) + expL
                }
            }
        }

        val deltaAccum = LinkedHashMap<String, Double>()
        for (track in orderedTracks) {
            if (track.trackId !in readOnlyAnchorIds && (pairCountByTrack[track.trackId] ?: 0) > 0) {
                deltaAccum[track.trackId] = 0.0
            }
        }
        val logs = mutableListOf<ComparisonLogEntity>()

        for (i in 0 until n) {
            val winner = orderedTracks[i]
            val winnerIsAnchor = winner.trackId in readOnlyAnchorIds
            for (j in (i + 1) until n) {
                val loser = orderedTracks[j]
                val loserIsAnchor = loser.trackId in readOnlyAnchorIds
                if (winnerIsAnchor && loserIsAnchor) continue

                val expWinner = expectedScore(winner.elo, loser.elo)
                val expLoser = 1.0 - expWinner
                val upsetGap = (loser.elo - winner.elo).coerceAtLeast(0.0)

                val kW = if (winnerIsAnchor) {
                    0.0
                } else {
                    kFactorFor(winner.matchCount, effectiveRdFor(winner)) /
                        (pairCountByTrack[winner.trackId] ?: (n - 1)).toDouble()
                }
                val kL = if (loserIsAnchor) {
                    0.0
                } else {
                    kFactorFor(loser.matchCount, effectiveRdFor(loser)) /
                        (pairCountByTrack[loser.trackId] ?: (n - 1)).toDouble()
                }

                val dW = if (winnerIsAnchor) {
                    0.0
                } else {
                    val adjDW = kW * (1.0 - expWinner) * upsetMultiplierFor(upsetGap, winner.matchCount)
                    adjDW * TrackFormCalculator.momentumMultiplierFor(
                        netForm = recentFormsByTrackId[winner.trackId]?.netForm ?: 0,
                        delta = adjDW,
                    )
                }

                val dL = if (loserIsAnchor) {
                    0.0
                } else {
                    val winnerReliability = TrackFormCalculator.opponentReliabilityFor(winner.matchCount)
                    val adjDL = if (winnerReliability < 1.0) {
                        kL * (0.0 - expLoser) * winnerReliability
                    } else {
                        kL * (0.0 - expLoser) * upsetMultiplierFor(upsetGap, loser.matchCount)
                    }
                    val rawDL = adjDL * TrackFormCalculator.momentumMultiplierFor(
                        netForm = recentFormsByTrackId[loser.trackId]?.netForm ?: 0,
                        delta = adjDL,
                    )
                    val loserPlays = recentPlaysByTrack[loser.trackId] ?: 0
                    if (clampedShield > 0.0 && loserPlays > overplayThreshold && rawDL < 0.0) {
                        rawDL * shieldMultiplier
                    } else {
                        rawDL
                    }
                }

                if (!winnerIsAnchor) {
                    deltaAccum[winner.trackId] = (deltaAccum[winner.trackId] ?: 0.0) + dW
                }
                if (!loserIsAnchor) {
                    deltaAccum[loser.trackId] = (deltaAccum[loser.trackId] ?: 0.0) + dL
                }

                val kEff = when {
                    winnerIsAnchor -> kL
                    loserIsAnchor -> kW
                    else -> (kW + kL) / 2.0
                }

                logs.add(
                    ComparisonLogEntity(
                        sessionId = sessionId,
                        winnerTrackId = winner.trackId,
                        loserTrackId = loser.trackId,
                        isTie = false,
                        winnerEloDelta = dW,
                        loserEloDelta = dL,
                        kFactor = kEff,
                        createdAt = nowMs,
                    ),
                )
            }
        }

        val updated = orderedTracks.mapNotNull { track ->
            if (track.trackId in readOnlyAnchorIds) return@mapNotNull null
            val pairCount = pairCountByTrack[track.trackId] ?: return@mapNotNull null
            val delta = deltaAccum[track.trackId] ?: 0.0
            val avgOpponentRd = (rdSumByTrack[track.trackId] ?: (effectiveRdFor(track) * pairCount)) / pairCount.toDouble()
            val avgExpected = (expectedSumByTrack[track.trackId] ?: (0.5 * pairCount)) / pairCount.toDouble()
            track.copy(
                elo = track.elo + delta,
                ratingDeviation = nextRatingDeviation(
                    currentRd = effectiveRdFor(track),
                    opponentRd = avgOpponentRd,
                    netForm = recentFormsByTrackId[track.trackId]?.netForm ?: 0,
                    delta = delta,
                    expectedScore = avgExpected,
                ),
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
