package com.example.domain

import com.example.data.db.ComparisonLogEntity
import com.example.data.db.TrackEloEntity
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
)

data class OrderedRankingResult(
    val updatedTracks: List<TrackEloEntity>,
    val deltasByTrackId: Map<String, Double>,
    val logs: List<ComparisonLogEntity>,
)

/**
 * Phase 2 Dynamic Chess Elo + Glicko-2-inspired Rating Deviation (RD) math engine:
 * - Dynamic K-factors: K=40 (<10 matches), K=24 (10-25 matches), K=16 (>25 matches)
 * - Supports decisive wins (1.0 / 0.0) and Too Close to Call ties (0.5 / 0.5)
 * - Shrinks per-track ratingDeviation from 200.0 toward 45.0 with each comparison
 * - Never touches listening telemetry (playCount / lastPlayedAt)
 */
object EloMath {

    fun kFactorFor(matchCount: Int): Double = when {
        matchCount < 10 -> 40.0
        matchCount <= 25 -> 24.0
        else -> 16.0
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
    ): ComparisonUpdateResult {
        val scoreA = when (outcome) {
            ComparisonOutcome.WINNER_A -> 1.0
            ComparisonOutcome.WINNER_B -> 0.0
            ComparisonOutcome.TIE -> 0.5
        }
        val scoreB = 1.0 - scoreA

        val expectedA = expectedScore(trackA.elo, trackB.elo)
        val expectedB = 1.0 - expectedA

        val kA = kFactorFor(trackA.matchCount)
        val kB = kFactorFor(trackB.matchCount)

        val deltaA = kA * (scoreA - expectedA)
        val deltaB = kB * (scoreB - expectedB)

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
        )
    }

    /**
     * Converts a drag-and-drop ranked ordering of 3-7 tracks into balanced pairwise Elo updates.
     * Scales each pairwise K-factor by 1/(n-1) so ordering a full session has the same rating
     * magnitude as a single high-signal comparison per track without over-inflating ratings.
     */
    fun evaluateOrderedList(
        orderedTracks: List<TrackEloEntity>,
        sessionId: String,
        nowMs: Long = System.currentTimeMillis(),
    ): OrderedRankingResult {
        val n = orderedTracks.size
        if (n < 2) {
            return OrderedRankingResult(orderedTracks, emptyMap(), emptyList())
        }

        val scale = 1.0 / (n - 1).toDouble()
        val deltaAccum = orderedTracks.associate { it.trackId to 0.0 }.toMutableMap()
        val logs = mutableListOf<ComparisonLogEntity>()

        for (i in 0 until n) {
            for (j in (i + 1) until n) {
                val winner = orderedTracks[i]
                val loser = orderedTracks[j]
                val expWinner = expectedScore(winner.elo, loser.elo)
                val expLoser = 1.0 - expWinner

                val kW = kFactorFor(winner.matchCount) * scale
                val kL = kFactorFor(loser.matchCount) * scale
                val dW = kW * (1.0 - expWinner)
                val dL = kL * (0.0 - expLoser)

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
