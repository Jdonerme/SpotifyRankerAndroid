package com.example.domain

import com.example.data.db.TrackEloEntity
import com.example.data.store.Phase3TuningConfig
import kotlin.math.ln
import kotlin.math.min

data class EffectiveScoreBreakdown(
    val pureElo: Double,
    val momentumBoost: Double,
    val effectiveScore: Double,
    val recentPlays: Int,
    val isOverplayed: Boolean = false,
) {
    val netDynamicDelta: Double
        get() = momentumBoost
}

/**
 * Dynamic Effective Sort Score & separate Discovery Gap calculator.
 *
 * - **Effective Sort Score** (`pureElo + RecentPlayBoost`): strictly reflects pure Elo plus
 *   a capped logarithmic lift from recent plays (caps at 6 plays, never penalizes overplay,
 *   and never mixes in rediscovery boosts).
 * - **Discovery Gap** (`computeDiscoveryGap`): a completely separate metric measuring the gap
 *   between how much you value a song (`elo`) and how little you have played it recently.
 *   Used strictly on the Suggestions tab for music rediscovery.
 */
object EffectiveScoreEngine {
    const val RECENT_BOOST_CAP_PLAYS = 6
    private const val MS_PER_DAY = 86_400_000L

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

        val cappedPlays = min(safePlays, RECENT_BOOST_CAP_PLAYS)
        val momentumBoost = if (cappedPlays > 0 && w1 > 0.0) {
            w1 * ln(1.0 + cappedPlays.toDouble())
        } else {
            0.0
        }

        val effective = pureElo + momentumBoost
        return EffectiveScoreBreakdown(
            pureElo = pureElo,
            momentumBoost = momentumBoost,
            effectiveScore = effective,
            recentPlays = safePlays,
            isOverplayed = safePlays > tuning.overplayThresholdPlays,
        )
    }

    /**
     * Computes a standalone Discovery Gap score quantifying the gap between a song's taste rating
     * (`pureElo`) and its recent listening frequency (`recentPlays` + time since last play).
     *
     * Higher Elo + fewer recent plays + longer silence => larger Discovery Gap.
     * Songs below `minEloThreshold` return `0.0`.
     */
    fun computeDiscoveryGap(
        pureElo: Double,
        recentPlays: Int,
        lastPlayedAtMs: Long?,
        minEloThreshold: Double,
        lookbackDays: Int,
        nowMs: Long = System.currentTimeMillis(),
    ): Double {
        if (pureElo < minEloThreshold) return 0.0
        val safePlays = recentPlays.coerceAtLeast(0)
        val safeWindow = lookbackDays.coerceAtLeast(1)

        // Taste strength above floor (1400 at 1400 min => 10.0, 1600 => 30.0, 1800 => 50.0)
        val ratingStrength = ((pureElo - (minEloThreshold - 100.0)) / 10.0).coerceAtLeast(1.0)

        // Sharp attenuation as recent play count rises (0 -> 1.0, 1 -> 0.40, 2 -> 0.25, 4 -> 0.14)
        val playDampener = 1.0 / (1.0 + safePlays * 1.5)

        // Gentle staleness bonus when unplayed in the lookback window
        val stalenessMultiplier = if (safePlays == 0) {
            if (lastPlayedAtMs == null) {
                1.25
            } else {
                val daysSince = ((nowMs - lastPlayedAtMs).coerceAtLeast(0L) / MS_PER_DAY).toDouble()
                1.0 + (daysSince / safeWindow.toDouble()).coerceIn(0.0, 1.0) * 0.25
            }
        } else {
            1.0
        }

        return ratingStrength * playDampener * stalenessMultiplier
    }

    fun windowStartMs(
        recencyWindowDays: Int,
        nowMs: Long = System.currentTimeMillis(),
    ): Long {
        val clampedDays = recencyWindowDays.coerceIn(1, 3650)
        return nowMs - clampedDays.toLong() * MS_PER_DAY
    }
}
