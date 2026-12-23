package com.example.domain

import com.example.data.db.ComparisonLogEntity
import com.example.data.db.TrackEloEntity
import kotlin.math.abs
import kotlin.math.sqrt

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
 * Hybrid Midpoint + Soft Neighbor Nudge model:
 * 1. Applies a gentle, capped pairwise Elo nudge (scaled by `1 / sqrt(passedCount)`, max ±8 Elo)
 *    to up to 15 closest passed tracks in the visible list, recording synthetic comparison logs
 *    and contracting Rating Deviation (RD).
 * 2. Places the dragged track's Elo at the exact midpoint of its post-nudge upper and lower
 *    neighbors (or ±15 Elo at the top/bottom extremes), ensuring it visually lands strictly where
 *    dropped in both filtered searches (e.g., single-artist views) and the full Leaderboard.
 */
object DragRankEloEngine {

    const val MAX_NUDGED_PASSED_TRACKS = 15
    const val MAX_PASSED_NUDGE_ELO = 8.0
    const val MIN_PASSED_NUDGE_ELO = 0.5
    const val EXTREME_MARGIN_ELO = 15.0
    private const val SOFT_NUDGE_K_SCALE = 0.45
    private const val TIE_BREAK_SEPARATION_ELO = 1.0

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

        // Tracks strictly between old and new slot that the dragged track passed over.
        val allPassed = if (movedUp) {
            // Dragged moved up: beat tracks at [toIndex .. fromIndex - 1].
            // Closest to landing slot are at the start (toIndex, toIndex+1, ...).
            visibleTracks.subList(toIndex, fromIndex)
        } else {
            // Dragged moved down: lost to tracks at [fromIndex + 1 .. toIndex].
            // Closest to landing slot are at the end (toIndex, toIndex-1, ...).
            visibleTracks.subList(fromIndex + 1, toIndex + 1).asReversed()
        }

        val nudgedCandidates = allPassed.take(MAX_NUDGED_PASSED_TRACKS)
        val nudgedById = linkedMapOf<String, TrackEloEntity>()
        val previousById = linkedMapOf<String, TrackEloEntity>()
        val logs = mutableListOf<ComparisonLogEntity>()

        previousById[dragged.trackId] = dragged

        if (nudgedCandidates.isNotEmpty()) {
            val scale = 1.0 / sqrt(nudgedCandidates.size.toDouble())
            for (passed in nudgedCandidates) {
                previousById[passed.trackId] = passed

                val expPassed = EloMath.expectedScore(passed.elo, dragged.elo)
                val scorePassed = if (movedUp) 0.0 else 1.0
                val effectiveK = EloMath.kFactorFor(passed.matchCount) * SOFT_NUDGE_K_SCALE * scale
                val rawDelta = effectiveK * (scorePassed - expPassed)

                val clampedMagnitude = abs(rawDelta).coerceIn(MIN_PASSED_NUDGE_ELO, MAX_PASSED_NUDGE_ELO)
                val signedDelta = if (movedUp) -clampedMagnitude else clampedMagnitude

                val updatedPassed = passed.copy(
                    elo = passed.elo + signedDelta,
                    ratingDeviation = EloMath.nextRatingDeviation(passed.ratingDeviation, dragged.ratingDeviation),
                    matchCount = passed.matchCount + 1,
                    updatedAt = nowMs,
                )
                nudgedById[passed.trackId] = updatedPassed
            }
        }

        // Build post-removal neighbor list to locate exact upper/lower landing neighbors.
        val remaining = ArrayList<TrackEloEntity>(visibleTracks.size - 1)
        for (i in visibleTracks.indices) {
            if (i != fromIndex) remaining.add(visibleTracks[i])
        }

        val rawUpper = remaining.getOrNull(toIndex - 1)
        val rawLower = remaining.getOrNull(toIndex)

        var upperAfter = rawUpper?.let { nudgedById[it.trackId] ?: it }
        var lowerAfter = rawLower?.let { nudgedById[it.trackId] ?: it }

        // Ensure strict separation if upper and lower neighbors share identical (or inverted) Elo
        // so the dragged track lands strictly between them in Room SQL ORDER BY elo DESC.
        if (upperAfter != null && lowerAfter != null && upperAfter.elo <= lowerAfter.elo + 0.04) {
            val midTie = (upperAfter.elo + lowerAfter.elo) / 2.0
            val nudgedUpper = upperAfter.copy(
                elo = midTie + TIE_BREAK_SEPARATION_ELO,
                updatedAt = nowMs,
            )
            val nudgedLower = lowerAfter.copy(
                elo = midTie - TIE_BREAK_SEPARATION_ELO,
                updatedAt = nowMs,
            )
            previousById.putIfAbsent(rawUpper!!.trackId, rawUpper)
            previousById.putIfAbsent(rawLower!!.trackId, rawLower)
            nudgedById[nudgedUpper.trackId] = nudgedUpper
            nudgedById[nudgedLower.trackId] = nudgedLower
            upperAfter = nudgedUpper
            lowerAfter = nudgedLower
        }

        val targetElo = when {
            upperAfter != null && lowerAfter != null -> (upperAfter.elo + lowerAfter.elo) / 2.0
            lowerAfter != null -> lowerAfter.elo + EXTREME_MARGIN_ELO
            upperAfter != null -> upperAfter.elo - EXTREME_MARGIN_ELO
            else -> dragged.elo
        }

        val draggedDelta = targetElo - dragged.elo
        val avgOpponentRd = if (nudgedCandidates.isNotEmpty()) {
            nudgedCandidates.map { it.ratingDeviation }.average()
        } else {
            dragged.ratingDeviation
        }

        val updatedDragged = dragged.copy(
            elo = targetElo,
            ratingDeviation = EloMath.nextRatingDeviation(dragged.ratingDeviation, avgOpponentRd),
            matchCount = dragged.matchCount + 1,
            updatedAt = nowMs,
        )

        // Emit synthetic pairwise comparison logs for each nudged passed track.
        val perLogDraggedShare = if (nudgedCandidates.isNotEmpty()) {
            draggedDelta / nudgedCandidates.size.toDouble()
        } else {
            0.0
        }
        val kScale = if (nudgedCandidates.isNotEmpty()) {
            SOFT_NUDGE_K_SCALE / sqrt(nudgedCandidates.size.toDouble())
        } else {
            SOFT_NUDGE_K_SCALE
        }
        for (passed in nudgedCandidates) {
            val updatedPassed = nudgedById[passed.trackId] ?: continue
            val passedDelta = updatedPassed.elo - passed.elo
            val kEff = ((EloMath.kFactorFor(dragged.matchCount) + EloMath.kFactorFor(passed.matchCount)) / 2.0) * kScale
            logs.add(
                if (movedUp) {
                    ComparisonLogEntity(
                        sessionId = null,
                        winnerTrackId = dragged.trackId,
                        loserTrackId = passed.trackId,
                        isTie = false,
                        winnerEloDelta = perLogDraggedShare,
                        loserEloDelta = passedDelta,
                        kFactor = kEff,
                        createdAt = nowMs,
                    )
                } else {
                    ComparisonLogEntity(
                        sessionId = null,
                        winnerTrackId = passed.trackId,
                        loserTrackId = dragged.trackId,
                        isTie = false,
                        winnerEloDelta = passedDelta,
                        loserEloDelta = perLogDraggedShare,
                        kFactor = kEff,
                        createdAt = nowMs,
                    )
                },
            )
        }

        val updatedTracks = buildList(1 + nudgedById.size) {
            add(updatedDragged)
            addAll(nudgedById.values)
        }

        return DragRankResult(
            movedTrackBefore = dragged,
            movedTrackAfter = updatedDragged,
            movedDeltaElo = draggedDelta,
            updatedTracks = updatedTracks,
            previousTracks = previousById.values.toList(),
            logs = logs,
            movedUp = movedUp,
            nudgedPassedCount = nudgedCandidates.size,
        )
    }
}
