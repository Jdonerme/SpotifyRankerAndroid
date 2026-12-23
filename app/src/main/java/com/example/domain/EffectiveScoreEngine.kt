package com.example.domain

import com.example.data.db.TrackEloEntity
import com.example.data.store.Phase3TuningConfig
import kotlin.math.ln
import kotlin.math.min

data class EffectiveScoreBreakdown(
    val pureElo: Double,
    val momentumBoost: Double,
    val rediscoveryBoost: Double,
    val effectiveScore: Double,
    val recentPlays: Int,
    val isOverplayed: Boolean = false,
) {
    val netDynamicDelta: Double
        get() = momentumBoost + rediscoveryBoost
}

/**
 * Dynamic Effective Sort Score calculator.
 * Computed strictly on read from stored pure `elo` + dynamic `recentPlays` over `PlayEvent`
 * within `recencyWindowDays`, so tuning weights retroactively updates sort order without ever
 * corrupting long-term taste ratings.
 *
 * - Never penalizes overplayed songs (ear fatigue is instead protected via the asymmetric
 *   Overplay Loss Shield in EloMath and fatigue deprioritization in Quick Compare).
 * - Recent Play Boost plateaus smoothly at `RECENT_BOOST_CAP_PLAYS` (6 plays).
 * - Rediscovery Boost gently lifts high-Elo favorites (`elo >= tier2Boundary`) with 0 plays
 *   inside the lookback window.
 */
object EffectiveScoreEngine {
    const val RECENT_BOOST_CAP_PLAYS = 6

    fun compute(
        track: TrackEloEntity,
        recentPlays: Int,
        tuning: Phase3TuningConfig,
    ): EffectiveScoreBreakdown = compute(
        pureElo = track.elo,
        recentPlays = recentPlays,
        tuning = tuning,
    )

    fun compute(
        pureElo: Double,
        recentPlays: Int,
        tuning: Phase3TuningConfig,
    ): EffectiveScoreBreakdown {
        val safePlays = recentPlays.coerceAtLeast(0)
        val w1 = tuning.momentumWeightW1.coerceAtLeast(0.0)
        val rediscoveryWeight = tuning.rediscoveryBoostWeight.coerceAtLeast(0.0)

        val cappedPlays = min(safePlays, RECENT_BOOST_CAP_PLAYS)
        val momentumBoost = if (cappedPlays > 0 && w1 > 0.0) {
            w1 * ln(1.0 + cappedPlays.toDouble())
        } else {
            0.0
        }

        val rediscoveryBoost = if (safePlays == 0 && pureElo >= tuning.tier2Boundary && rediscoveryWeight > 0.0) {
            rediscoveryWeight
        } else {
            0.0
        }

        val effective = pureElo + momentumBoost + rediscoveryBoost
        return EffectiveScoreBreakdown(
            pureElo = pureElo,
            momentumBoost = momentumBoost,
            rediscoveryBoost = rediscoveryBoost,
            effectiveScore = effective,
            recentPlays = safePlays,
            isOverplayed = safePlays > tuning.overplayThresholdPlays,
        )
    }

    fun windowStartMs(
        recencyWindowDays: Int,
        nowMs: Long = System.currentTimeMillis(),
    ): Long {
        val clampedDays = recencyWindowDays.coerceIn(1, 365)
        return nowMs - clampedDays.toLong() * 24L * 60L * 60L * 1000L
    }
}
