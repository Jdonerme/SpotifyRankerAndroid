package com.example.domain

import com.example.data.db.TrackEloEntity
import com.example.data.store.Phase3TuningConfig
import kotlin.math.ln
import kotlin.math.sqrt

data class EffectiveScoreBreakdown(
    val pureElo: Double,
    val momentumBoost: Double,
    val effectiveScore: Double,
    val recentPlays: Int,
    val fatiguePlays: Int = recentPlays,
    val isOverplayed: Boolean = false,
) {
    val netDynamicDelta: Double
        get() = momentumBoost
}

/**
 * Dynamic Effective Sort Score & separate Discovery Gap calculator.
 *
 * - **Effective Sort Score** (`pureElo + RecentPlayBoost`): strictly reflects pure Elo plus
 *   an uncapped, configurable lift from recent plays computed dynamically over
 *   `recentBoostWindowDays` (default 180d):
 *   - `LOG` (default): `weight * ln(1 + plays)` (gentle uncapped diminishing returns)
 *   - `SQRT`: `weight * sqrt(plays)`
 *   - `LINEAR`: `weight * plays`
 *   Never penalizes overplay and never mixes in rediscovery boosts.
 * - **Ear Fatigue Flag** (`isOverplayed`): computed independently from plays within
 *   `earFatigueWindowDays` (default 60d) against `overplayThresholdPlays`.
 * - **Discovery Gap** (`computeDiscoveryGap`): standalone metric used strictly on the
 *   Suggestions tab for music rediscovery.
 */
object EffectiveScoreEngine {
    private const val MS_PER_DAY = 86_400_000L

    fun compute(
        track: TrackEloEntity,
        recentPlays: Int,
        tuning: Phase3TuningConfig,
        fatiguePlays: Int = recentPlays,
    ): EffectiveScoreBreakdown = compute(
        pureElo = track.elo,
        recentPlays = recentPlays,
        tuning = tuning,
        fatiguePlays = fatiguePlays,
    )

    fun compute(
        pureElo: Double,
        recentPlays: Int,
        tuning: Phase3TuningConfig,
        fatiguePlays: Int = recentPlays,
    ): EffectiveScoreBreakdown {
        val safeBoostPlays = recentPlays.coerceAtLeast(0)
        val safeFatiguePlays = fatiguePlays.coerceAtLeast(0)
        val w1 = tuning.momentumWeightW1.coerceAtLeast(0.0)

        val momentumBoost = computeBoostPoints(
            plays = safeBoostPlays,
            weight = w1,
            curveType = tuning.boostCurveType,
        )

        val effective = pureElo + momentumBoost
        return EffectiveScoreBreakdown(
            pureElo = pureElo,
            momentumBoost = momentumBoost,
            effectiveScore = effective,
            recentPlays = safeBoostPlays,
            fatiguePlays = safeFatiguePlays,
            isOverplayed = safeFatiguePlays > tuning.overplayThresholdPlays,
        )
    }

    fun computeBoostPoints(
        plays: Int,
        weight: Double,
        curveType: String = Phase3TuningConfig.BOOST_CURVE_LOGARITHMIC,
    ): Double {
        val safePlays = plays.coerceAtLeast(0)
        val safeWeight = weight.coerceAtLeast(0.0)
        if (safePlays == 0 || safeWeight == 0.0) return 0.0
        return when (Phase3TuningConfig.normalizeBoostCurve(curveType)) {
            Phase3TuningConfig.BOOST_CURVE_SQRT -> safeWeight * sqrt(safePlays.toDouble())
            Phase3TuningConfig.BOOST_CURVE_LINEAR -> safeWeight * safePlays.toDouble()
            else -> safeWeight * ln(1.0 + safePlays.toDouble())
        }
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
        windowDays: Int,
        nowMs: Long = System.currentTimeMillis(),
    ): Long {
        val clampedDays = windowDays.coerceIn(1, 3650)
        return nowMs - clampedDays.toLong() * MS_PER_DAY
    }
}

/**
 * Display-only cap for per-track play counts across the UI.
 * Underlying play counts remain uncapped for Effective Score and Ear Fatigue calculations.
 */
const val PLAY_COUNT_DISPLAY_CAP = 10

fun formatCappedPlayCount(count: Int): String {
    val safe = count.coerceAtLeast(0)
    return if (safe >= PLAY_COUNT_DISPLAY_CAP) "${PLAY_COUNT_DISPLAY_CAP}+" else safe.toString()
}

fun formatCappedPlaysLabel(count: Int, recent: Boolean = false): String {
    val safe = count.coerceAtLeast(0)
    val num = formatCappedPlayCount(safe)
    val word = if (safe == 1) "play" else "plays"
    return if (recent) "$num recent $word" else "$num $word"
}

