package com.example.domain

import com.example.data.db.ComparisonLogEntity
import com.example.data.db.TrackEloEntity
import kotlin.math.abs
import kotlin.math.sqrt

enum class FormStatus(val label: String) {
    BUILDING("Building"),
    STEADY("Steady"),
    RISING("Rising"),
    COOLING("Cooling"),
}

data class TrackRecentForm(
    val trackId: String,
    val wins: Int,
    val losses: Int,
    val ties: Int,
    val lastComparedAtMs: Long?,
    val storedRd: Double,
    val effectiveRd: Double,
) {
    val totalRecentMatches: Int
        get() = wins + losses + ties

    val netForm: Int
        get() = wins - losses

    val driftAdded: Double
        get() = (effectiveRd - storedRd).coerceAtLeast(0.0)

    val status: FormStatus
        get() = when {
            totalRecentMatches < TrackFormCalculator.MIN_MATCHES_FOR_FORM_LABEL -> FormStatus.BUILDING
            netForm >= TrackFormCalculator.FORM_TREND_THRESHOLD -> FormStatus.RISING
            netForm <= -TrackFormCalculator.FORM_TREND_THRESHOLD -> FormStatus.COOLING
            else -> FormStatus.STEADY
        }

    val recordSummary: String
        get() = if (ties > 0) "${wins}W · ${losses}L · ${ties}T" else "${wins}W · ${losses}L"
}

/**
 * Pure calculator for evolving Elo signals derived from `comparison_log` (single source of truth):
 * - Lazy Glicko-2-inspired Rating Deviation (RD) drift after inactivity (>= 1 day idle)
 * - Uncalibrated opponent reliability ramp (0.40x at 0 matches -> 1.00x at 5+ matches)
 * - Bounded same-direction momentum multiplier from net count (`wins - losses`) of the last 10 comparisons
 */
object TrackFormCalculator {

    const val RECENT_FORM_WINDOW = 10
    const val MIN_MATCHES_FOR_FORM_LABEL = 3
    const val FORM_TREND_THRESHOLD = 3

    const val MOMENTUM_PER_NET_MATCH = 0.05
    const val MAX_MOMENTUM_MULTIPLIER = 1.50

    const val RD_DRIFT_C = 5.0
    const val RD_CALIBRATED_DRIFT_CAP = 135.0
    const val RD_MAX_DRIFT_CAP = TrackEloEntity.DEFAULT_RATING_DEVIATION
    const val MS_PER_DAY = 24L * 60L * 60L * 1000L

    const val UNCALIBRATED_OPPONENT_MATCHES = 5
    const val MIN_OPPONENT_RELIABILITY = 0.40
    const val RELIABILITY_STEP_PER_MATCH = 0.12

    /**
     * Computes lazy idle RD drift from the track's last actual comparison timestamp.
     * - Idle < 1 full day: returns [storedRd] unchanged.
     * - Idle >= 1 day: `sqrt(storedRd^2 + C^2 * elapsedDays)` capped at `135.0` for previously
     *   calibrated tracks (`storedRd <= 135` or `matchCount >= 5`) and `200.0` overall.
     * - Never shrinks a track's existing RD.
     */
    fun computeEffectiveRd(
        storedRd: Double,
        matchCount: Int,
        lastComparedAtMs: Long?,
        nowMs: Long = System.currentTimeMillis(),
    ): Double {
        if (lastComparedAtMs == null) return storedRd
        val elapsedMs = (nowMs - lastComparedAtMs).coerceAtLeast(0L)
        if (elapsedMs < MS_PER_DAY) return storedRd

        val elapsedDays = elapsedMs.toDouble() / MS_PER_DAY.toDouble()
        val targetCap = if (storedRd <= RD_CALIBRATED_DRIFT_CAP || matchCount >= UNCALIBRATED_OPPONENT_MATCHES) {
            RD_CALIBRATED_DRIFT_CAP
        } else {
            RD_MAX_DRIFT_CAP
        }
        val cap = maxOf(storedRd, targetCap)
        val drifted = sqrt(storedRd * storedRd + RD_DRIFT_C * RD_DRIFT_C * elapsedDays)
        return drifted.coerceIn(storedRd, cap)
    }

    /**
     * Reliability factor applied to a loser's negative Elo shift when losing to an opponent
     * with fewer than [UNCALIBRATED_OPPONENT_MATCHES] (5) rankings:
     * 0 -> 0.40x, 1 -> 0.52x, 2 -> 0.64x, 3 -> 0.76x, 4 -> 0.88x, 5+ -> 1.00x.
     */
    fun opponentReliabilityFor(opponentMatchCount: Int): Double {
        if (opponentMatchCount >= UNCALIBRATED_OPPONENT_MATCHES) return 1.0
        return (MIN_OPPONENT_RELIABILITY + RELIABILITY_STEP_PER_MATCH * opponentMatchCount.coerceAtLeast(0))
            .coerceIn(MIN_OPPONENT_RELIABILITY, 1.0)
    }

    /**
     * Bounded directional momentum multiplier derived from net count (`wins - losses`) of the
     * last 10 comparisons (never raw win percent, so 1 win != 10 straight wins):
     * - Same direction as [netForm]: `1.00x + 0.05x * |netForm|`, capped at `1.50x`.
     * - Opposite direction or neutral: `1.00x` (avoids harsh whiplash on a single upset).
     */
    fun momentumMultiplierFor(netForm: Int, delta: Double): Double {
        if (netForm == 0 || delta == 0.0) return 1.0
        val sameDirection = (netForm > 0 && delta > 0.0) || (netForm < 0 && delta < 0.0)
        if (!sameDirection) return 1.0
        val magnitude = abs(netForm).coerceAtMost(RECENT_FORM_WINDOW)
        return (1.0 + MOMENTUM_PER_NET_MATCH * magnitude).coerceAtMost(MAX_MOMENTUM_MULTIPLIER)
    }

    /**
     * Builds [TrackRecentForm] from comparison logs involving [track], taking only the most recent
     * [window] rows sorted newest-first.
     */
    fun fromLogs(
        track: TrackEloEntity,
        logsForTrack: List<ComparisonLogEntity>,
        nowMs: Long = System.currentTimeMillis(),
        window: Int = RECENT_FORM_WINDOW,
    ): TrackRecentForm {
        val relevant = logsForTrack
            .filter {
                it.sessionId != BinarySearchRankEngine.BINARY_SEARCH_LOG_TAG &&
                    (it.winnerTrackId == track.trackId || it.loserTrackId == track.trackId)
            }
            .sortedWith(compareByDescending<ComparisonLogEntity> { it.createdAt }.thenByDescending { it.id })
            .take(window)

        var wins = 0
        var losses = 0
        var ties = 0
        var lastComparedAt: Long? = null

        for (log in relevant) {
            if (lastComparedAt == null || log.createdAt > lastComparedAt) {
                lastComparedAt = log.createdAt
            }
            when {
                log.isTie -> ties++
                log.winnerTrackId == track.trackId -> wins++
                log.loserTrackId == track.trackId -> losses++
            }
        }

        val effectiveRd = computeEffectiveRd(
            storedRd = track.ratingDeviation,
            matchCount = track.matchCount,
            lastComparedAtMs = lastComparedAt,
            nowMs = nowMs,
        )

        return TrackRecentForm(
            trackId = track.trackId,
            wins = wins,
            losses = losses,
            ties = ties,
            lastComparedAtMs = lastComparedAt,
            storedRd = track.ratingDeviation,
            effectiveRd = effectiveRd,
        )
    }
}
