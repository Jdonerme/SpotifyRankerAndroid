package com.example.domain

import com.example.data.db.ComparisonLogEntity
import com.example.data.db.EntityComparisonLogEntity
import com.example.data.db.FavoriteEntityElo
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

    const val MOMENTUM_PER_NET_MATCH = 0.08
    const val MAX_MOMENTUM_MULTIPLIER = 1.80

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
     * - Same direction as [netForm]: `1.00x + 0.08x * |netForm|`, capped at `1.80x`.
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
     * Returns true when a comparison log row is a structural placement / manual drag-reorder entry
     * rather than an organic Head-to-Head or listening-session ranking match.
     *
     * Also retroactively identifies legacy Leaderboard drag-reorder rows persisted before
     * [DragRankEloEngine.DRAG_REORDER_LOG_TAG] (`sessionId == null`, `!isTie`, and `0.0` delta on
     * either side — impossible in real non-tie 1v1 matches since overplay shield caps at 90%).
     */
    fun isExcludedPlacementLog(log: ComparisonLogEntity): Boolean {
        if (log.sessionId == BinarySearchRankEngine.BINARY_SEARCH_LOG_TAG) return true
        if (log.sessionId == DragRankEloEngine.DRAG_REORDER_LOG_TAG) return true
        if (log.sessionId == null && !log.isTie && (log.winnerEloDelta == 0.0 || log.loserEloDelta == 0.0)) {
            return true
        }
        return false
    }

    private enum class EventOutcome { WIN, LOSS, TIE }

    private data class FormEvent(
        val createdAt: Long,
        val sortId: Long,
        val outcome: EventOutcome,
    )

    /**
     * Builds [TrackRecentForm] from comparison logs involving [track], excluding placement/drag logs,
     * collapsing multi-pair batch session/reorder writes (shared non-null `sessionId` + `createdAt`)
     * into 1 net match event, and taking the most recent [window] events sorted newest-first.
     */
    fun fromLogs(
        track: TrackEloEntity,
        logsForTrack: List<ComparisonLogEntity>,
        nowMs: Long = System.currentTimeMillis(),
        window: Int = RECENT_FORM_WINDOW,
    ): TrackRecentForm {
        val eligible = logsForTrack.filter { log ->
            if (isExcludedPlacementLog(log)) return@filter false
            val isWinner = log.winnerTrackId == track.trackId
            val isLoser = log.loserTrackId == track.trackId
            if (!isWinner && !isLoser) return@filter false
            // Read-only reference anchors in Order Session have 0.0 Elo delta on their side;
            // skip them so reference pins never accumulate Recent Form or RD resets.
            val isReadOnlyAnchorSide = !log.isTie &&
                ((isWinner && log.winnerEloDelta == 0.0) || (isLoser && log.loserEloDelta == 0.0))
            !isReadOnlyAnchorSide
        }

        val events = ArrayList<FormEvent>(eligible.size)
        val sessionBatches = LinkedHashMap<Pair<String, Long>, MutableList<ComparisonLogEntity>>()

        for (log in eligible) {
            val sid = log.sessionId
            if (sid != null) {
                sessionBatches.getOrPut(sid to log.createdAt) { mutableListOf() }.add(log)
            } else {
                val outcome = when {
                    log.isTie -> EventOutcome.TIE
                    log.winnerTrackId == track.trackId -> EventOutcome.WIN
                    else -> EventOutcome.LOSS
                }
                events.add(FormEvent(createdAt = log.createdAt, sortId = log.id, outcome = outcome))
            }
        }

        for ((key, batchLogs) in sessionBatches) {
            val (_, createdAt) = key
            var batchWins = 0
            var batchLosses = 0
            var maxId = Long.MIN_VALUE
            for (log in batchLogs) {
                if (log.id > maxId) maxId = log.id
                when {
                    log.isTie -> Unit
                    log.winnerTrackId == track.trackId -> batchWins++
                    log.loserTrackId == track.trackId -> batchLosses++
                }
            }
            val netOutcome = when {
                batchWins > batchLosses -> EventOutcome.WIN
                batchLosses > batchWins -> EventOutcome.LOSS
                else -> EventOutcome.TIE
            }
            events.add(FormEvent(createdAt = createdAt, sortId = maxId, outcome = netOutcome))
        }

        val recentEvents = events
            .sortedWith(compareByDescending<FormEvent> { it.createdAt }.thenByDescending { it.sortId })
            .take(window)

        var wins = 0
        var losses = 0
        var ties = 0
        var lastComparedAt: Long? = null

        for (event in recentEvents) {
            if (lastComparedAt == null || event.createdAt > lastComparedAt) {
                lastComparedAt = event.createdAt
            }
            when (event.outcome) {
                EventOutcome.WIN -> wins++
                EventOutcome.LOSS -> losses++
                EventOutcome.TIE -> ties++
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

    /**
     * Returns true when an album/artist comparison log row represents a drag-reorder or
     * binary-search placement (where only one side received an Elo delta) rather than a real
     * head-to-head match.
     */
    fun isExcludedEntityPlacementLog(log: EntityComparisonLogEntity): Boolean {
        if (!log.isTie && (log.winnerEloDelta == 0.0 || log.loserEloDelta == 0.0)) return true
        if (log.isTie && ((log.winnerEloDelta == 0.0) != (log.loserEloDelta == 0.0))) return true
        return false
    }

    /**
     * Builds [TrackRecentForm] for a Favorite Album or Favorite Artist from its head-to-head
     * [EntityComparisonLogEntity] history, excluding drag-reorder and binary-search placement logs.
     */
    fun fromEntityLogs(
        entity: FavoriteEntityElo,
        logsForEntity: List<EntityComparisonLogEntity>,
        nowMs: Long = System.currentTimeMillis(),
        window: Int = RECENT_FORM_WINDOW,
    ): TrackRecentForm {
        val events = ArrayList<FormEvent>(logsForEntity.size)
        for (log in logsForEntity) {
            if (isExcludedEntityPlacementLog(log)) continue
            val isWinner = log.winnerEntityKey == entity.entityKey
            val isLoser = log.loserEntityKey == entity.entityKey
            if (!isWinner && !isLoser) continue
            val outcome = when {
                log.isTie -> EventOutcome.TIE
                isWinner -> EventOutcome.WIN
                else -> EventOutcome.LOSS
            }
            events.add(FormEvent(createdAt = log.createdAt, sortId = log.id, outcome = outcome))
        }

        val recentEvents = events
            .sortedWith(compareByDescending<FormEvent> { it.createdAt }.thenByDescending { it.sortId })
            .take(window)

        var wins = 0
        var losses = 0
        var ties = 0
        var lastComparedAt: Long? = null

        for (event in recentEvents) {
            if (lastComparedAt == null || event.createdAt > lastComparedAt) {
                lastComparedAt = event.createdAt
            }
            when (event.outcome) {
                EventOutcome.WIN -> wins++
                EventOutcome.LOSS -> losses++
                EventOutcome.TIE -> ties++
            }
        }

        val effectiveRd = computeEffectiveRd(
            storedRd = entity.ratingDeviation,
            matchCount = entity.matchCount,
            lastComparedAtMs = lastComparedAt,
            nowMs = nowMs,
        )

        return TrackRecentForm(
            trackId = entity.entityKey,
            wins = wins,
            losses = losses,
            ties = ties,
            lastComparedAtMs = lastComparedAt,
            storedRd = entity.ratingDeviation,
            effectiveRd = effectiveRd,
        )
    }
}
