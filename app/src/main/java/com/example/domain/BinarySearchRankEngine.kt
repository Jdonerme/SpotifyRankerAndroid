package com.example.domain

import com.example.data.db.ComparisonLogEntity
import com.example.data.db.EntityComparisonLogEntity
import com.example.data.db.FavoriteEntityElo
import com.example.data.db.TrackEloEntity
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.ln

enum class BinarySearchVote {
    PREFER_TARGET,
    PREFER_CHALLENGER,
    TIE,
}

data class BinarySearchStepRecord(
    val opponent: TrackEloEntity,
    val opponentRank: Int,
    val vote: BinarySearchVote,
)

data class EntityBinarySearchStepRecord(
    val opponent: FavoriteEntityElo,
    val opponentRank: Int,
    val vote: BinarySearchVote,
)

/**
 * Immutable snapshot of an in-progress windowed binary search (galloping + binary narrowing)
 * for inserting a single target track into its exact Elo rank.
 *
 * `sortedOthers` is sorted descending by raw Elo (index 0 = #1 highest Elo, index M-1 = #M lowest).
 * Candidate insertion positions live in `[lowPos, highPos]` where `0 <= lowPos <= highPos <= sortedOthers.size`.
 * When `lowPos == highPos`, the search has converged on insertion slot `lowPos` (1-based rank `lowPos + 1`).
 */
data class BinarySearchSessionState(
    val target: TrackEloEntity,
    val initialGlobalRank: Int,
    val sortedOthers: List<TrackEloEntity>,
    val lowPos: Int,
    val highPos: Int,
    val canExpandUp: Boolean,
    val canExpandDown: Boolean,
    val upStride: Int,
    val downStride: Int,
    val isGallopingUp: Boolean = false,
    val isGallopingDown: Boolean = false,
    val steps: List<BinarySearchStepRecord> = emptyList(),
    val skippedIndices: Set<Int> = emptySet(),
) {
    val isComplete: Boolean
        get() = lowPos >= highPos

    val currentMidIndex: Int?
        get() = if (isComplete || sortedOthers.isEmpty()) {
            null
        } else {
            BinarySearchBracketMath.selectChallengerIndex(
                lowPos = lowPos,
                highPos = highPos,
                totalOthers = sortedOthers.size,
                skippedIndices = skippedIndices,
            )
        }

    val canSkipChallenger: Boolean
        get() = BinarySearchBracketMath.canSkipChallenger(
            isComplete = isComplete,
            lowPos = lowPos,
            highPos = highPos,
            totalOthers = sortedOthers.size,
            skippedIndices = skippedIndices,
        )

    val currentChallenger: TrackEloEntity?
        get() = currentMidIndex?.let { sortedOthers[it] }

    val currentChallengerRank: Int?
        get() = currentMidIndex?.let { it + 1 }

    val bracketRankLow: Int
        get() = lowPos + 1

    val bracketRankHigh: Int
        get() = highPos + 1

    val estimatedRemainingSteps: Int
        get() = BinarySearchBracketMath.estimateRemainingSteps(lowPos, highPos)

    val progressText: String
        get() = BinarySearchBracketMath.formatProgressText(
            isComplete = isComplete,
            lowPos = lowPos,
            highPos = highPos,
            currentChallengerRank = currentChallengerRank,
            isGallopingUp = isGallopingUp,
            isGallopingDown = isGallopingDown,
        )
}

/**
 * Identical windowed binary search session state for Favorite Albums & Favorite Artists.
 */
data class EntityBinarySearchSessionState(
    val target: FavoriteEntityElo,
    val initialGlobalRank: Int,
    val sortedOthers: List<FavoriteEntityElo>,
    val lowPos: Int,
    val highPos: Int,
    val canExpandUp: Boolean,
    val canExpandDown: Boolean,
    val upStride: Int,
    val downStride: Int,
    val isGallopingUp: Boolean = false,
    val isGallopingDown: Boolean = false,
    val steps: List<EntityBinarySearchStepRecord> = emptyList(),
    val skippedIndices: Set<Int> = emptySet(),
) {
    val isComplete: Boolean
        get() = lowPos >= highPos

    val currentMidIndex: Int?
        get() = if (isComplete || sortedOthers.isEmpty()) {
            null
        } else {
            BinarySearchBracketMath.selectChallengerIndex(
                lowPos = lowPos,
                highPos = highPos,
                totalOthers = sortedOthers.size,
                skippedIndices = skippedIndices,
            )
        }

    val canSkipChallenger: Boolean
        get() = BinarySearchBracketMath.canSkipChallenger(
            isComplete = isComplete,
            lowPos = lowPos,
            highPos = highPos,
            totalOthers = sortedOthers.size,
            skippedIndices = skippedIndices,
        )

    val currentChallenger: FavoriteEntityElo?
        get() = currentMidIndex?.let { sortedOthers[it] }

    val currentChallengerRank: Int?
        get() = currentMidIndex?.let { it + 1 }

    val bracketRankLow: Int
        get() = lowPos + 1

    val bracketRankHigh: Int
        get() = highPos + 1

    val estimatedRemainingSteps: Int
        get() = BinarySearchBracketMath.estimateRemainingSteps(lowPos, highPos)

    val progressText: String
        get() = BinarySearchBracketMath.formatProgressText(
            isComplete = isComplete,
            lowPos = lowPos,
            highPos = highPos,
            currentChallengerRank = currentChallengerRank,
            isGallopingUp = isGallopingUp,
            isGallopingDown = isGallopingDown,
        )
}

data class BinarySearchRankResult(
    val targetBefore: TrackEloEntity,
    val targetAfter: TrackEloEntity,
    val oldRank: Int,
    val newRank: Int,
    val deltaElo: Double,
    val comparisonsCount: Int,
    val updatedTracks: List<TrackEloEntity>,
    val previousTracks: List<TrackEloEntity>,
    val logs: List<ComparisonLogEntity>,
)

data class EntityBinarySearchRankResult(
    val targetBefore: FavoriteEntityElo,
    val targetAfter: FavoriteEntityElo,
    val oldRank: Int,
    val newRank: Int,
    val deltaElo: Double,
    val comparisonsCount: Int,
    val updatedEntities: List<FavoriteEntityElo>,
    val previousEntities: List<FavoriteEntityElo>,
    val logs: List<EntityComparisonLogEntity>,
)

/**
 * Shared pure windowed-binary-search + galloping + neighbor-midpoint math used identically by
 * Songs ([BinarySearchRankEngine]) and Albums/Artists ([EntityBinarySearchRankEngine]).
 */
internal object BinarySearchBracketMath {

    data class BracketWindow(
        val lowPos: Int,
        val highPos: Int,
        val canExpandUp: Boolean,
        val canExpandDown: Boolean,
        val upStride: Int,
        val downStride: Int,
        val isGallopingUp: Boolean = false,
        val isGallopingDown: Boolean = false,
    )

    data class PlacementEloPlan(
        val targetElo: Double,
        val adjustedUpperElo: Double?,
        val adjustedLowerElo: Double?,
        val nextRd: Double,
    )

    fun estimateRemainingSteps(lowPos: Int, highPos: Int): Int {
        val span = (highPos - lowPos).coerceAtLeast(0)
        if (span <= 0) return 0
        return ceil(ln((span + 1).toDouble()) / ln(2.0)).toInt().coerceAtLeast(1)
    }

    /**
     * Picks the closest unskipped benchmark index inside `[lowPos, highPos)` starting from the
     * ideal midpoint and alternating outward (`+1, -1, +2, -2, ...`). Falls back to the midpoint
     * if every candidate in the bracket has been skipped.
     */
    fun selectChallengerIndex(
        lowPos: Int,
        highPos: Int,
        totalOthers: Int,
        skippedIndices: Set<Int>,
    ): Int? {
        if (totalOthers <= 0 || lowPos >= highPos) return null
        val safeLow = lowPos.coerceIn(0, totalOthers - 1)
        val safeHighExclusive = highPos.coerceIn(safeLow + 1, totalOthers)
        val idealMid = ((safeLow + safeHighExclusive - 1) / 2).coerceIn(safeLow, safeHighExclusive - 1)
        if (idealMid !in skippedIndices) return idealMid

        val maxOffset = maxOf(idealMid - safeLow, (safeHighExclusive - 1) - idealMid)
        for (offset in 1..maxOffset) {
            val right = idealMid + offset
            if (right < safeHighExclusive && right !in skippedIndices) return right
            val left = idealMid - offset
            if (left >= safeLow && left !in skippedIndices) return left
        }
        return idealMid
    }

    fun canSkipChallenger(
        isComplete: Boolean,
        lowPos: Int,
        highPos: Int,
        totalOthers: Int,
        skippedIndices: Set<Int>,
    ): Boolean {
        if (isComplete || totalOthers <= 0 || lowPos >= highPos) return false
        val safeLow = lowPos.coerceIn(0, totalOthers - 1)
        val safeHighExclusive = highPos.coerceIn(safeLow + 1, totalOthers)
        val unskippedCount = (safeLow until safeHighExclusive).count { it !in skippedIndices }
        return unskippedCount > 1
    }

    fun formatProgressText(
        isComplete: Boolean,
        lowPos: Int,
        highPos: Int,
        currentChallengerRank: Int?,
        isGallopingUp: Boolean,
        isGallopingDown: Boolean,
    ): String {
        val bracketRankLow = lowPos + 1
        val bracketRankHigh = highPos + 1
        return when {
            isComplete -> "Placed at #$bracketRankLow"
            isGallopingUp -> "Expanding upward · testing #${currentChallengerRank ?: bracketRankLow} (above #$bracketRankHigh)…"
            isGallopingDown -> "Expanding downward · testing #${currentChallengerRank ?: highPos} (below #$bracketRankLow)…"
            bracketRankLow == bracketRankHigh -> "Confirming rank #$bracketRankLow…"
            else -> "Narrowing between #$bracketRankLow and #$bracketRankHigh…"
        }
    }

    fun computeInitialBracket(
        targetElo: Double,
        sortedOtherElos: List<Double>,
        initialWindowElo: Double,
    ): BracketWindow {
        val m = sortedOtherElos.size
        var firstInWindow = -1
        var lastInWindow = -1
        for (i in sortedOtherElos.indices) {
            if (abs(sortedOtherElos[i] - targetElo) <= initialWindowElo) {
                if (firstInWindow == -1) firstInWindow = i
                lastInWindow = i
            }
        }

        val anchorIdx = sortedOtherElos.indexOfFirst { it < targetElo }
            .let { if (it == -1) m else it }

        val (rawLow, rawHigh) = if (firstInWindow != -1 && lastInWindow != -1) {
            val count = lastInWindow - firstInWindow + 1
            if (count > BinarySearchRankEngine.MAX_INITIAL_BRACKET_TRACKS) {
                val half = BinarySearchRankEngine.MAX_INITIAL_BRACKET_TRACKS / 2
                val clampedCenter = anchorIdx.coerceIn(firstInWindow, lastInWindow)
                val maxLo = (lastInWindow + 1 - BinarySearchRankEngine.MAX_INITIAL_BRACKET_TRACKS)
                    .coerceAtLeast(firstInWindow)
                val lo = (clampedCenter - half).coerceIn(firstInWindow, maxLo)
                val hi = (lo + BinarySearchRankEngine.MAX_INITIAL_BRACKET_TRACKS)
                    .coerceAtMost(lastInWindow + 1)
                lo to hi
            } else {
                firstInWindow to (lastInWindow + 1)
            }
        } else {
            val half = BinarySearchRankEngine.MIN_INITIAL_BRACKET_TRACKS / 2
            val lo = (anchorIdx - half).coerceIn(0, (m - 1).coerceAtLeast(0))
            val hi = (lo + BinarySearchRankEngine.MIN_INITIAL_BRACKET_TRACKS).coerceAtMost(m)
            val adjustedLo = (hi - BinarySearchRankEngine.MIN_INITIAL_BRACKET_TRACKS).coerceAtLeast(0)
            adjustedLo to hi
        }

        val lowPos = rawLow.coerceIn(0, m - 1)
        val highPos = rawHigh.coerceIn(lowPos + 1, m)

        return BracketWindow(
            lowPos = lowPos,
            highPos = highPos,
            canExpandUp = lowPos > 0,
            canExpandDown = highPos < m,
            upStride = BinarySearchRankEngine.INITIAL_GALLOP_STRIDE,
            downStride = BinarySearchRankEngine.INITIAL_GALLOP_STRIDE,
        )
    }

    fun advanceBracket(
        current: BracketWindow,
        midIdx: Int,
        totalOthers: Int,
        vote: BinarySearchVote,
    ): BracketWindow = when (vote) {
        BinarySearchVote.TIE -> {
            val finalPos = (midIdx + 1).coerceIn(0, totalOthers)
            current.copy(
                lowPos = finalPos,
                highPos = finalPos,
                canExpandUp = false,
                canExpandDown = false,
                isGallopingUp = false,
                isGallopingDown = false,
            )
        }

        BinarySearchVote.PREFER_TARGET -> {
            val beatTopOfBracket = (midIdx == current.lowPos)
            if (beatTopOfBracket && current.canExpandUp && current.lowPos > 0) {
                val step = current.upStride.coerceAtLeast(BinarySearchRankEngine.INITIAL_GALLOP_STRIDE)
                val expandedLow = (current.lowPos - step).coerceAtLeast(0)
                current.copy(
                    lowPos = expandedLow,
                    highPos = midIdx,
                    canExpandUp = expandedLow > 0,
                    canExpandDown = false,
                    upStride = (step * 2).coerceAtMost(totalOthers.coerceAtLeast(BinarySearchRankEngine.INITIAL_GALLOP_STRIDE)),
                    isGallopingUp = true,
                    isGallopingDown = false,
                )
            } else {
                current.copy(
                    lowPos = current.lowPos,
                    highPos = midIdx,
                    canExpandDown = false,
                    isGallopingUp = false,
                    isGallopingDown = false,
                )
            }
        }

        BinarySearchVote.PREFER_CHALLENGER -> {
            val lostToBottomOfBracket = (midIdx + 1 == current.highPos)
            if (lostToBottomOfBracket && current.canExpandDown && current.highPos < totalOthers) {
                val step = current.downStride.coerceAtLeast(BinarySearchRankEngine.INITIAL_GALLOP_STRIDE)
                val expandedHigh = (current.highPos + step).coerceAtMost(totalOthers)
                current.copy(
                    lowPos = midIdx + 1,
                    highPos = expandedHigh,
                    canExpandUp = false,
                    canExpandDown = expandedHigh < totalOthers,
                    downStride = (step * 2).coerceAtMost(totalOthers.coerceAtLeast(BinarySearchRankEngine.INITIAL_GALLOP_STRIDE)),
                    isGallopingUp = false,
                    isGallopingDown = true,
                )
            } else {
                current.copy(
                    lowPos = midIdx + 1,
                    highPos = current.highPos,
                    canExpandUp = false,
                    isGallopingUp = false,
                    isGallopingDown = false,
                )
            }
        }
    }

    fun computePlacementEloPlan(
        insertPos: Int,
        targetElo: Double,
        targetRd: Double,
        sortedOtherElos: List<Double>,
        stepOpponentRds: List<Double>,
    ): PlacementEloPlan {
        val rawUpper = sortedOtherElos.getOrNull(insertPos - 1)
        val rawLower = sortedOtherElos.getOrNull(insertPos)
        val outerAboveUpper = sortedOtherElos.getOrNull(insertPos - 2)
        val outerBelowLower = sortedOtherElos.getOrNull(insertPos + 1)

        var upperElo = rawUpper
        var lowerElo = rawLower
        var adjustedUpper: Double? = null
        var adjustedLower: Double? = null

        if (upperElo != null && lowerElo != null && upperElo <= lowerElo + MIN_SEPARATION_EPSILON) {
            val upperHeadroom = outerAboveUpper?.let { (it - upperElo).coerceAtLeast(0.0) }
            val lowerHeadroom = outerBelowLower?.let { (lowerElo - it).coerceAtLeast(0.0) }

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

            val nextUpperElo = upperElo + maxOf(upShift, MIN_SEPARATION_EPSILON * 2.0)
            val nextLowerElo = lowerElo - maxOf(downShift, MIN_SEPARATION_EPSILON * 2.0)
            if (abs(nextUpperElo - upperElo) > 1e-6) {
                adjustedUpper = nextUpperElo
                upperElo = nextUpperElo
            }
            if (abs(nextLowerElo - lowerElo) > 1e-6) {
                adjustedLower = nextLowerElo
                lowerElo = nextLowerElo
            }
        }

        val finalTargetElo = when {
            upperElo != null && lowerElo != null -> (upperElo + lowerElo) / 2.0
            upperElo == null && lowerElo != null -> lowerElo + BinarySearchRankEngine.BOUNDARY_MARGIN_ELO
            upperElo != null && lowerElo == null -> upperElo - BinarySearchRankEngine.BOUNDARY_MARGIN_ELO
            else -> targetElo
        }

        if (upperElo != null) {
            check(upperElo >= finalTargetElo - 1e-6) {
                "Binary search placement violation: upper ($upperElo) < target ($finalTargetElo)"
            }
        }
        if (lowerElo != null) {
            check(finalTargetElo >= lowerElo - 1e-6) {
                "Binary search placement violation: target ($finalTargetElo) < lower ($lowerElo)"
            }
        }

        var nextRd = targetRd
        for (oppRd in stepOpponentRds) {
            nextRd = EloMath.nextRatingDeviation(nextRd, oppRd)
        }

        return PlacementEloPlan(
            targetElo = finalTargetElo,
            adjustedUpperElo = adjustedUpper,
            adjustedLowerElo = adjustedLower,
            nextRd = nextRd,
        )
    }

    private const val MIN_SEPARATION_EPSILON = 0.05
    private const val DEFAULT_TIE_BREAK_STEP = 1.0
}

/**
 * Pure Beli-style Windowed Binary Search Insertion engine for Songs.
 */
object BinarySearchRankEngine {

    const val INITIAL_WINDOW_ELO = 250.0
    const val MAX_INITIAL_BRACKET_TRACKS = 64
    const val MIN_INITIAL_BRACKET_TRACKS = 8
    const val INITIAL_GALLOP_STRIDE = 8
    const val BOUNDARY_MARGIN_ELO = 10.0
    const val BINARY_SEARCH_LOG_TAG = "__binary_search_placement__"

    fun startSession(
        target: TrackEloEntity,
        allTracks: List<TrackEloEntity>,
        initialWindowElo: Double = INITIAL_WINDOW_ELO,
    ): BinarySearchSessionState? {
        val sortedAll = allTracks.sortedWith(
            compareByDescending<TrackEloEntity> { it.elo }.thenBy { it.trackId },
        )
        val initialGlobalRank = (sortedAll.indexOfFirst { it.trackId == target.trackId } + 1)
            .coerceAtLeast(1)
        val sortedOthers = sortedAll.filterNot { it.trackId == target.trackId }
        if (sortedOthers.isEmpty()) return null

        val bracket = BinarySearchBracketMath.computeInitialBracket(
            targetElo = target.elo,
            sortedOtherElos = sortedOthers.map { it.elo },
            initialWindowElo = initialWindowElo,
        )

        return BinarySearchSessionState(
            target = target,
            initialGlobalRank = initialGlobalRank,
            sortedOthers = sortedOthers,
            lowPos = bracket.lowPos,
            highPos = bracket.highPos,
            canExpandUp = bracket.canExpandUp,
            canExpandDown = bracket.canExpandDown,
            upStride = bracket.upStride,
            downStride = bracket.downStride,
            isGallopingUp = bracket.isGallopingUp,
            isGallopingDown = bracket.isGallopingDown,
            steps = emptyList(),
        )
    }

    fun skipCurrentChallenger(state: BinarySearchSessionState): BinarySearchSessionState {
        if (!state.canSkipChallenger) return state
        val currentIdx = state.currentMidIndex ?: return state
        return state.copy(skippedIndices = state.skippedIndices + currentIdx)
    }

    fun applyVote(
        state: BinarySearchSessionState,
        vote: BinarySearchVote,
    ): BinarySearchSessionState {
        if (state.isComplete) return state
        val midIdx = state.currentMidIndex ?: return state
        val opponent = state.sortedOthers[midIdx]
        val nextSteps = state.steps + BinarySearchStepRecord(
            opponent = opponent,
            opponentRank = midIdx + 1,
            vote = vote,
        )
        val nextBracket = BinarySearchBracketMath.advanceBracket(
            current = BinarySearchBracketMath.BracketWindow(
                lowPos = state.lowPos,
                highPos = state.highPos,
                canExpandUp = state.canExpandUp,
                canExpandDown = state.canExpandDown,
                upStride = state.upStride,
                downStride = state.downStride,
                isGallopingUp = state.isGallopingUp,
                isGallopingDown = state.isGallopingDown,
            ),
            midIdx = midIdx,
            totalOthers = state.sortedOthers.size,
            vote = vote,
        )
        return state.copy(
            lowPos = nextBracket.lowPos,
            highPos = nextBracket.highPos,
            canExpandUp = nextBracket.canExpandUp,
            canExpandDown = nextBracket.canExpandDown,
            upStride = nextBracket.upStride,
            downStride = nextBracket.downStride,
            isGallopingUp = nextBracket.isGallopingUp,
            isGallopingDown = nextBracket.isGallopingDown,
            steps = nextSteps,
        )
    }

    fun finalizePlacement(
        state: BinarySearchSessionState,
        nowMs: Long = System.currentTimeMillis(),
    ): BinarySearchRankResult {
        require(state.isComplete) { "Cannot finalize an incomplete binary search session." }
        val target = state.target
        val others = state.sortedOthers
        val insertPos = state.lowPos.coerceIn(0, others.size)

        val plan = BinarySearchBracketMath.computePlacementEloPlan(
            insertPos = insertPos,
            targetElo = target.elo,
            targetRd = target.ratingDeviation,
            sortedOtherElos = others.map { it.elo },
            stepOpponentRds = state.steps.map { it.opponent.ratingDeviation },
        )

        val previousById = linkedMapOf<String, TrackEloEntity>()
        val extraUpdatesById = linkedMapOf<String, TrackEloEntity>()
        previousById[target.trackId] = target

        val rawUpper = others.getOrNull(insertPos - 1)
        val rawLower = others.getOrNull(insertPos)
        if (rawUpper != null && plan.adjustedUpperElo != null) {
            previousById.putIfAbsent(rawUpper.trackId, rawUpper)
            extraUpdatesById[rawUpper.trackId] = rawUpper.copy(elo = plan.adjustedUpperElo, updatedAt = nowMs)
        }
        if (rawLower != null && plan.adjustedLowerElo != null) {
            previousById.putIfAbsent(rawLower.trackId, rawLower)
            extraUpdatesById[rawLower.trackId] = rawLower.copy(elo = plan.adjustedLowerElo, updatedAt = nowMs)
        }

        val deltaElo = plan.targetElo - target.elo
        val updatedTarget = target.copy(
            elo = plan.targetElo,
            ratingDeviation = plan.nextRd,
            matchCount = target.matchCount + state.steps.size,
            updatedAt = nowMs,
        )

        val perStepDelta = if (state.steps.isNotEmpty()) deltaElo / state.steps.size.toDouble() else 0.0
        val logs = state.steps.mapIndexed { idx, step ->
            val kEff = (
                EloMath.kFactorFor(target.matchCount + idx, target.ratingDeviation) +
                    EloMath.kFactorFor(step.opponent.matchCount, step.opponent.ratingDeviation)
                ) / 2.0
            when (step.vote) {
                BinarySearchVote.PREFER_TARGET -> ComparisonLogEntity(
                    sessionId = BINARY_SEARCH_LOG_TAG,
                    winnerTrackId = target.trackId,
                    loserTrackId = step.opponent.trackId,
                    isTie = false,
                    winnerEloDelta = perStepDelta,
                    loserEloDelta = 0.0,
                    kFactor = kEff,
                    createdAt = nowMs + idx,
                )
                BinarySearchVote.PREFER_CHALLENGER -> ComparisonLogEntity(
                    sessionId = BINARY_SEARCH_LOG_TAG,
                    winnerTrackId = step.opponent.trackId,
                    loserTrackId = target.trackId,
                    isTie = false,
                    winnerEloDelta = 0.0,
                    loserEloDelta = perStepDelta,
                    kFactor = kEff,
                    createdAt = nowMs + idx,
                )
                BinarySearchVote.TIE -> ComparisonLogEntity(
                    sessionId = BINARY_SEARCH_LOG_TAG,
                    winnerTrackId = target.trackId,
                    loserTrackId = step.opponent.trackId,
                    isTie = true,
                    winnerEloDelta = perStepDelta,
                    loserEloDelta = 0.0,
                    kFactor = kEff,
                    createdAt = nowMs + idx,
                )
            }
        }

        return BinarySearchRankResult(
            targetBefore = target,
            targetAfter = updatedTarget,
            oldRank = state.initialGlobalRank,
            newRank = insertPos + 1,
            deltaElo = deltaElo,
            comparisonsCount = state.steps.size,
            updatedTracks = listOf(updatedTarget) + extraUpdatesById.values,
            previousTracks = previousById.values.toList(),
            logs = logs,
        )
    }
}

/**
 * Pure Beli-style Windowed Binary Search Insertion engine for Favorite Albums & Favorite Artists,
 * sharing the exact same bracket, galloping, midpoint, and RD contraction math as Songs.
 */
object EntityBinarySearchRankEngine {

    fun startSession(
        target: FavoriteEntityElo,
        allEntities: List<FavoriteEntityElo>,
        initialWindowElo: Double = BinarySearchRankEngine.INITIAL_WINDOW_ELO,
    ): EntityBinarySearchSessionState? {
        val sameType = allEntities.filter { it.entityType == target.entityType }
        val sortedAll = sameType.sortedWith(
            compareByDescending<FavoriteEntityElo> { it.elo }.thenBy { it.entityKey },
        )
        val initialGlobalRank = (sortedAll.indexOfFirst { it.entityKey == target.entityKey } + 1)
            .coerceAtLeast(1)
        val sortedOthers = sortedAll.filterNot { it.entityKey == target.entityKey }
        if (sortedOthers.isEmpty()) return null

        val bracket = BinarySearchBracketMath.computeInitialBracket(
            targetElo = target.elo,
            sortedOtherElos = sortedOthers.map { it.elo },
            initialWindowElo = initialWindowElo,
        )

        return EntityBinarySearchSessionState(
            target = target,
            initialGlobalRank = initialGlobalRank,
            sortedOthers = sortedOthers,
            lowPos = bracket.lowPos,
            highPos = bracket.highPos,
            canExpandUp = bracket.canExpandUp,
            canExpandDown = bracket.canExpandDown,
            upStride = bracket.upStride,
            downStride = bracket.downStride,
            isGallopingUp = bracket.isGallopingUp,
            isGallopingDown = bracket.isGallopingDown,
            steps = emptyList(),
        )
    }

    fun skipCurrentChallenger(state: EntityBinarySearchSessionState): EntityBinarySearchSessionState {
        if (!state.canSkipChallenger) return state
        val currentIdx = state.currentMidIndex ?: return state
        return state.copy(skippedIndices = state.skippedIndices + currentIdx)
    }

    fun applyVote(
        state: EntityBinarySearchSessionState,
        vote: BinarySearchVote,
    ): EntityBinarySearchSessionState {
        if (state.isComplete) return state
        val midIdx = state.currentMidIndex ?: return state
        val opponent = state.sortedOthers[midIdx]
        val nextSteps = state.steps + EntityBinarySearchStepRecord(
            opponent = opponent,
            opponentRank = midIdx + 1,
            vote = vote,
        )
        val nextBracket = BinarySearchBracketMath.advanceBracket(
            current = BinarySearchBracketMath.BracketWindow(
                lowPos = state.lowPos,
                highPos = state.highPos,
                canExpandUp = state.canExpandUp,
                canExpandDown = state.canExpandDown,
                upStride = state.upStride,
                downStride = state.downStride,
                isGallopingUp = state.isGallopingUp,
                isGallopingDown = state.isGallopingDown,
            ),
            midIdx = midIdx,
            totalOthers = state.sortedOthers.size,
            vote = vote,
        )
        return state.copy(
            lowPos = nextBracket.lowPos,
            highPos = nextBracket.highPos,
            canExpandUp = nextBracket.canExpandUp,
            canExpandDown = nextBracket.canExpandDown,
            upStride = nextBracket.upStride,
            downStride = nextBracket.downStride,
            isGallopingUp = nextBracket.isGallopingUp,
            isGallopingDown = nextBracket.isGallopingDown,
            steps = nextSteps,
        )
    }

    fun finalizePlacement(
        state: EntityBinarySearchSessionState,
        nowMs: Long = System.currentTimeMillis(),
    ): EntityBinarySearchRankResult {
        require(state.isComplete) { "Cannot finalize an incomplete entity binary search session." }
        val target = state.target
        val others = state.sortedOthers
        val insertPos = state.lowPos.coerceIn(0, others.size)

        val plan = BinarySearchBracketMath.computePlacementEloPlan(
            insertPos = insertPos,
            targetElo = target.elo,
            targetRd = target.ratingDeviation,
            sortedOtherElos = others.map { it.elo },
            stepOpponentRds = state.steps.map { it.opponent.ratingDeviation },
        )

        val previousByKey = linkedMapOf<String, FavoriteEntityElo>()
        val extraUpdatesByKey = linkedMapOf<String, FavoriteEntityElo>()
        previousByKey[target.entityKey] = target

        val rawUpper = others.getOrNull(insertPos - 1)
        val rawLower = others.getOrNull(insertPos)
        if (rawUpper != null && plan.adjustedUpperElo != null) {
            previousByKey.putIfAbsent(rawUpper.entityKey, rawUpper)
            extraUpdatesByKey[rawUpper.entityKey] = rawUpper.copy(elo = plan.adjustedUpperElo, updatedAt = nowMs)
        }
        if (rawLower != null && plan.adjustedLowerElo != null) {
            previousByKey.putIfAbsent(rawLower.entityKey, rawLower)
            extraUpdatesByKey[rawLower.entityKey] = rawLower.copy(elo = plan.adjustedLowerElo, updatedAt = nowMs)
        }

        val deltaElo = plan.targetElo - target.elo
        val updatedTarget = target.copy(
            elo = plan.targetElo,
            ratingDeviation = plan.nextRd,
            matchCount = target.matchCount + state.steps.size,
            updatedAt = nowMs,
        )

        val perStepDelta = if (state.steps.isNotEmpty()) deltaElo / state.steps.size.toDouble() else 0.0
        val logs = state.steps.mapIndexed { idx, step ->
            val kEff = (
                EloMath.kFactorFor(target.matchCount + idx, target.ratingDeviation) +
                    EloMath.kFactorFor(step.opponent.matchCount, step.opponent.ratingDeviation)
                ) / 2.0
            when (step.vote) {
                BinarySearchVote.PREFER_TARGET -> EntityComparisonLogEntity(
                    entityType = target.entityType,
                    winnerEntityKey = target.entityKey,
                    loserEntityKey = step.opponent.entityKey,
                    isTie = false,
                    winnerEloDelta = perStepDelta,
                    loserEloDelta = 0.0,
                    kFactor = kEff,
                    createdAt = nowMs + idx,
                )
                BinarySearchVote.PREFER_CHALLENGER -> EntityComparisonLogEntity(
                    entityType = target.entityType,
                    winnerEntityKey = step.opponent.entityKey,
                    loserEntityKey = target.entityKey,
                    isTie = false,
                    winnerEloDelta = 0.0,
                    loserEloDelta = perStepDelta,
                    kFactor = kEff,
                    createdAt = nowMs + idx,
                )
                BinarySearchVote.TIE -> EntityComparisonLogEntity(
                    entityType = target.entityType,
                    winnerEntityKey = target.entityKey,
                    loserEntityKey = step.opponent.entityKey,
                    isTie = true,
                    winnerEloDelta = perStepDelta,
                    loserEloDelta = 0.0,
                    kFactor = kEff,
                    createdAt = nowMs + idx,
                )
            }
        }

        return EntityBinarySearchRankResult(
            targetBefore = target,
            targetAfter = updatedTarget,
            oldRank = state.initialGlobalRank,
            newRank = insertPos + 1,
            deltaElo = deltaElo,
            comparisonsCount = state.steps.size,
            updatedEntities = listOf(updatedTarget) + extraUpdatesByKey.values,
            previousEntities = previousByKey.values.toList(),
            logs = logs,
        )
    }
}
