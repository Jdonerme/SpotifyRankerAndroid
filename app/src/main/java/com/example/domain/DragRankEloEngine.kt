package com.example.domain

import com.example.data.db.ComparisonLogEntity
import com.example.data.db.TrackEloEntity
import kotlin.math.abs

data class DragRankResult(
    val movedTrackBefore: TrackEloEntity,
    val movedTrackAfter: TrackEloEntity,
    val movedDeltaElo: Double,
    val updatedTracks: List<TrackEloEntity>,
    val previousTracks: List<TrackEloEntity>,
    val logs: List<ComparisonLogEntity>,
    val movedUp: Boolean,
    val nudgedPassedCount: Int,
)

/**
 * Pure Elo math engine for direct drag-to-rank reordering on the Leaderboard.
 *
 * Clean Exact-Midpoint model:
 * 1. Edit/Drag mode operates strictly on raw `elo` (never Effective Score).
 * 2. Computes the dropped track's new `elo` cleanly as the exact midpoint of its new immediate
 *    neighbors after the move (or `topNeighbor + 10.0` / `bottomNeighbor - 10.0` at list
 *    boundaries), preserving all other tracks' Elos unless the immediate landing neighbors are
 *    tied (in which case a tiny, outer-neighbor-safe separation keeps SQL ORDER BY elo DESC strict).
 * 3. Asserts strict monotonic ordering before returning updates to Room so dragging up can never
 *    lower a track's Elo and dragging down can never raise it.
 */
object DragRankEloEngine {

    /**
     * Sentinel `sessionId` tag for synthetic Leaderboard drag-reorder comparison logs.
     * Excluded from Recent Form / Momentum calculations (mirroring [BinarySearchRankEngine.BINARY_SEARCH_LOG_TAG])
     * so manual midpoint placements never fabricate win/loss streaks on the dragged or passed tracks.
     */
    const val DRAG_REORDER_LOG_TAG = "__drag_reorder__"

    const val MAX_NUDGED_PASSED_TRACKS = 15
    const val EXTREME_MARGIN_ELO = 10.0
    private const val SOFT_LOG_K_SCALE = 0.45
    private const val MIN_SEPARATION_EPSILON = 0.05
    private const val DEFAULT_TIE_BREAK_STEP = 1.0

    fun computeDragReorder(
        visibleTracks: List<TrackEloEntity>,
        fromIndex: Int,
        toIndex: Int,
        nowMs: Long = System.currentTimeMillis(),
    ): DragRankResult? {
        if (visibleTracks.size < 2) return null
        if (fromIndex !in visibleTracks.indices || toIndex !in visibleTracks.indices) return null
        if (fromIndex == toIndex) return null

        val dragged = visibleTracks[fromIndex]
        val movedUp = toIndex < fromIndex

        // Build post-removal list sorted by the current raw-Elo visible order to inspect
        // the exact new immediate neighbors around `toIndex`.
        val remaining = ArrayList<TrackEloEntity>(visibleTracks.size - 1)
        for (i in visibleTracks.indices) {
            if (i != fromIndex) remaining.add(visibleTracks[i])
        }

        val rawUpper = remaining.getOrNull(toIndex - 1)
        val rawLower = remaining.getOrNull(toIndex)
        val outerAboveUpper = remaining.getOrNull(toIndex - 2)
        val outerBelowLower = remaining.getOrNull(toIndex + 1)

        val previousById = linkedMapOf<String, TrackEloEntity>()
        val extraUpdatesById = linkedMapOf<String, TrackEloEntity>()
        previousById[dragged.trackId] = dragged

        var upperAfter = rawUpper
        var lowerAfter = rawLower

        // Handle identical/tied immediate neighbors (e.g., flat freshly-seeded tier plateau)
        // with minimal outer-neighbor-safe separation so `upper > targetElo > lower` is strict
        // without lowering a moved-up track or raising a moved-down track.
        if (upperAfter != null && lowerAfter != null && upperAfter.elo <= lowerAfter.elo + MIN_SEPARATION_EPSILON) {
            val upperHeadroom = outerAboveUpper?.let { (it.elo - upperAfter.elo).coerceAtLeast(0.0) }
            val lowerHeadroom = outerBelowLower?.let { (lowerAfter.elo - it.elo).coerceAtLeast(0.0) }

            val upShift = if (upperHeadroom != null) {
                minOf(DEFAULT_TIE_BREAK_STEP, upperHeadroom * 0.4)
            } else {
                DEFAULT_TIE_BREAK_STEP
            }
            val downShift = if (lowerHeadroom != null) {
                minOf(DEFAULT_TIE_BREAK_STEP, lowerHeadroom * 0.4)
            } else {
                DEFAULT_TIE_BREAK_STEP
            }

            if (movedUp) {
                // Anchor target at or above dragged.elo; nudge upper up and/or lower down safely.
                val baseAnchor = maxOf(upperAfter.elo, dragged.elo)
                val nextUpperElo = baseAnchor + maxOf(upShift, MIN_SEPARATION_EPSILON * 2.0)
                val nextLowerElo = minOf(lowerAfter.elo, baseAnchor) - downShift
                if (abs(nextUpperElo - upperAfter.elo) > 1e-6) {
                    val u = upperAfter.copy(elo = nextUpperElo, updatedAt = nowMs)
                    previousById.putIfAbsent(upperAfter.trackId, upperAfter)
                    extraUpdatesById[u.trackId] = u
                    upperAfter = u
                }
                if (abs(nextLowerElo - lowerAfter.elo) > 1e-6) {
                    val l = lowerAfter.copy(elo = nextLowerElo, updatedAt = nowMs)
                    previousById.putIfAbsent(lowerAfter.trackId, lowerAfter)
                    extraUpdatesById[l.trackId] = l
                    lowerAfter = l
                }
            } else {
                // Anchor target at or below dragged.elo; nudge lower down and/or upper up safely.
                val baseAnchor = minOf(lowerAfter.elo, dragged.elo)
                val nextUpperElo = maxOf(upperAfter.elo, baseAnchor) + upShift
                val nextLowerElo = baseAnchor - maxOf(downShift, MIN_SEPARATION_EPSILON * 2.0)
                if (abs(nextUpperElo - upperAfter.elo) > 1e-6) {
                    val u = upperAfter.copy(elo = nextUpperElo, updatedAt = nowMs)
                    previousById.putIfAbsent(upperAfter.trackId, upperAfter)
                    extraUpdatesById[u.trackId] = u
                    upperAfter = u
                }
                if (abs(nextLowerElo - lowerAfter.elo) > 1e-6) {
                    val l = lowerAfter.copy(elo = nextLowerElo, updatedAt = nowMs)
                    previousById.putIfAbsent(lowerAfter.trackId, lowerAfter)
                    extraUpdatesById[l.trackId] = l
                    lowerAfter = l
                }
            }
        }

        val targetElo = when {
            upperAfter != null && lowerAfter != null -> {
                val rawMidpoint = (upperAfter.elo + lowerAfter.elo) / 2.0
                if (movedUp) {
                    when {
                        rawMidpoint >= dragged.elo -> rawMidpoint
                        upperAfter.elo > dragged.elo -> (upperAfter.elo + dragged.elo) / 2.0
                        else -> dragged.elo
                    }
                } else {
                    when {
                        rawMidpoint <= dragged.elo -> rawMidpoint
                        lowerAfter.elo < dragged.elo -> (dragged.elo + lowerAfter.elo) / 2.0
                        else -> dragged.elo
                    }
                }
            }
            upperAfter == null && lowerAfter != null -> {
                // Moved to top boundary: topNeighbor + 10
                maxOf(lowerAfter.elo, dragged.elo) + EXTREME_MARGIN_ELO
            }
            upperAfter != null && lowerAfter == null -> {
                // Moved to bottom boundary: bottomNeighbor - 10
                minOf(upperAfter.elo, dragged.elo) - EXTREME_MARGIN_ELO
            }
            else -> dragged.elo
        }

        // Strict monotonic order assertion before saving to Room:
        // 1. Moving up must never lower Elo; moving down must never raise Elo.
        if (movedUp) {
            check(targetElo >= dragged.elo - 1e-6) {
                "Monotonic violation: dragging up lowered Elo from ${dragged.elo} to $targetElo"
            }
        } else {
            check(targetElo <= dragged.elo + 1e-6) {
                "Monotonic violation: dragging down raised Elo from ${dragged.elo} to $targetElo"
            }
        }
        // 2. New Elo must respect immediate neighbor ordering (`upper >= target >= lower`).
        if (upperAfter != null) {
            check(upperAfter.elo >= targetElo - 1e-6) {
                "Monotonic violation: upper neighbor (${upperAfter.elo}) < target ($targetElo)"
            }
        }
        if (lowerAfter != null) {
            check(targetElo >= lowerAfter.elo - 1e-6) {
                "Monotonic violation: target ($targetElo) < lower neighbor (${lowerAfter.elo})"
            }
        }

        val draggedDelta = targetElo - dragged.elo

        // Record synthetic comparison log entries against passed tracks (capped at 15) for audit/RD history
        // while keeping passed tracks' Elos untouched for clean midpoint predictability.
        val allPassed = if (movedUp) {
            visibleTracks.subList(toIndex, fromIndex)
        } else {
            visibleTracks.subList(fromIndex + 1, toIndex + 1).asReversed()
        }
        val loggedPassed = allPassed.take(MAX_NUDGED_PASSED_TRACKS)
        val avgOpponentRd = if (loggedPassed.isNotEmpty()) {
            loggedPassed.map { it.ratingDeviation }.average()
        } else {
            dragged.ratingDeviation
        }

        val updatedDragged = dragged.copy(
            elo = targetElo,
            ratingDeviation = EloMath.nextRatingDeviation(dragged.ratingDeviation, avgOpponentRd),
            matchCount = dragged.matchCount + 1,
            updatedAt = nowMs,
        )

        val logs = mutableListOf<ComparisonLogEntity>()
        val perLogDraggedShare = if (loggedPassed.isNotEmpty()) {
            draggedDelta / loggedPassed.size.toDouble()
        } else {
            0.0
        }
        for (passed in loggedPassed) {
            val kEff = ((EloMath.kFactorFor(dragged.matchCount, dragged.ratingDeviation) + EloMath.kFactorFor(passed.matchCount, passed.ratingDeviation)) / 2.0) * SOFT_LOG_K_SCALE
            logs.add(
                if (movedUp) {
                    ComparisonLogEntity(
                        sessionId = DRAG_REORDER_LOG_TAG,
                        winnerTrackId = dragged.trackId,
                        loserTrackId = passed.trackId,
                        isTie = false,
                        winnerEloDelta = perLogDraggedShare,
                        loserEloDelta = 0.0,
                        kFactor = kEff,
                        createdAt = nowMs,
                    )
                } else {
                    ComparisonLogEntity(
                        sessionId = DRAG_REORDER_LOG_TAG,
                        winnerTrackId = passed.trackId,
                        loserTrackId = dragged.trackId,
                        isTie = false,
                        winnerEloDelta = 0.0,
                        loserEloDelta = perLogDraggedShare,
                        kFactor = kEff,
                        createdAt = nowMs,
                    )
                },
            )
        }

        val updatedTracks = buildList(1 + extraUpdatesById.size) {
            add(updatedDragged)
            addAll(extraUpdatesById.values)
        }

        return DragRankResult(
            movedTrackBefore = dragged,
            movedTrackAfter = updatedDragged,
            movedDeltaElo = draggedDelta,
            updatedTracks = updatedTracks,
            previousTracks = previousById.values.toList(),
            logs = logs,
            movedUp = movedUp,
            nudgedPassedCount = 0,
        )
    }
}
