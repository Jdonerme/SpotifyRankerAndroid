package com.example.domain

import com.example.data.db.ComparisonLogEntity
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
) {
    val isComplete: Boolean
        get() = lowPos >= highPos

    val currentMidIndex: Int?
        get() = if (isComplete || sortedOthers.isEmpty()) {
            null
        } else {
            ((lowPos + highPos - 1) / 2).coerceIn(0, sortedOthers.lastIndex)
        }

    val currentChallenger: TrackEloEntity?
        get() = currentMidIndex?.let { sortedOthers[it] }

    val currentChallengerRank: Int?
        get() = currentMidIndex?.let { it + 1 }

    /** 1-based upper (better) rank bound of the active search bracket. */
    val bracketRankLow: Int
        get() = lowPos + 1

    /** 1-based lower (worse) rank bound of the active search bracket. */
    val bracketRankHigh: Int
        get() = highPos + 1

    val estimatedRemainingSteps: Int
        get() {
            val span = (highPos - lowPos).coerceAtLeast(0)
            if (span <= 0) return 0
            return ceil(ln((span + 1).toDouble()) / ln(2.0)).toInt().coerceAtLeast(1)
        }

    val progressText: String
        get() = when {
            isComplete -> "Placed at #${lowPos + 1}"
            isGallopingUp -> "Expanding upward · testing #${(currentChallengerRank ?: (lowPos + 1))} (above #$bracketRankHigh)…"
            isGallopingDown -> "Expanding downward · testing #${(currentChallengerRank ?: (highPos))} (below #$bracketRankLow)…"
            bracketRankLow == bracketRankHigh -> "Confirming rank #$bracketRankLow…"
            else -> "Narrowing between #$bracketRankLow and #$bracketRankHigh…"
        }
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

/**
 * Pure Beli-style Windowed Binary Search Insertion engine.
 *
 * 1. Seeds an initial bracket of tracks within `±250 Elo` of the target song's current Elo
 *    (capped to a centered 64-track window if a flat freshly-seeded tier has >64 songs within
 *    ±250 Elo so narrowing stays snappy in ~4–6 comparisons).
 * 2. Compares the target song against the midpoint of `[lowPos, highPos)`.
 * 3. If the target beats the top of the bracket while higher tracks remain (`canExpandUp`), or
 *    loses to the bottom while lower tracks remain (`canExpandDown`), expands the window outward
 *    exponentially (galloping search) until bracketed, then narrows to the exact insertion slot.
 * 4. On convergence, places the target at the exact midpoint Elo of its final immediate neighbors
 *    (or `topNeighbor + 10` / `bottomNeighbor - 10` at boundaries), contracts `RD` for every
 *    comparison cast, increments `matchCount`, and logs every comparison to `ComparisonLogEntity`.
 */
object BinarySearchRankEngine {

    const val INITIAL_WINDOW_ELO = 250.0
    const val MAX_INITIAL_BRACKET_TRACKS = 64
    const val MIN_INITIAL_BRACKET_TRACKS = 8
    const val INITIAL_GALLOP_STRIDE = 8
    const val BOUNDARY_MARGIN_ELO = 10.0
    private const val MIN_SEPARATION_EPSILON = 0.05
    private const val DEFAULT_TIE_BREAK_STEP = 1.0

    /**
     * Initializes a windowed binary search session for [target] against [allTracks].
     * Returns `null` if fewer than 2 tracks exist in the library.
     */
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

        val m = sortedOthers.size
        // Locate all indices within ±initialWindowElo of target.elo
        var firstInWindow = -1
        var lastInWindow = -1
        for (i in sortedOthers.indices) {
            if (abs(sortedOthers[i].elo - target.elo) <= initialWindowElo) {
                if (firstInWindow == -1) firstInWindow = i
                lastInWindow = i
            }
        }

        // Insertion anchor where target currently sits in sortedOthers (0..m)
        val anchorIdx = sortedOthers.indexOfFirst { it.elo < target.elo }
            .let { if (it == -1) m else it }

        val (rawLow, rawHigh) = if (firstInWindow != -1 && lastInWindow != -1) {
            val count = lastInWindow - firstInWindow + 1
            if (count > MAX_INITIAL_BRACKET_TRACKS) {
                // Center a crisp 64-track window around target's current Elo rank so narrowing takes ~6 votes
                val half = MAX_INITIAL_BRACKET_TRACKS / 2
                val clampedCenter = anchorIdx.coerceIn(firstInWindow, lastInWindow)
                val lo = (clampedCenter - half).coerceIn(firstInWindow, (lastInWindow + 1 - MAX_INITIAL_BRACKET_TRACKS).coerceAtLeast(firstInWindow))
                val hi = (lo + MAX_INITIAL_BRACKET_TRACKS).coerceAtMost(lastInWindow + 1)
                lo to hi
            } else {
                firstInWindow to (lastInWindow + 1)
            }
        } else {
            // No tracks within ±250 Elo (outlier track): seed a small bracket around nearest neighbors
            val half = MIN_INITIAL_BRACKET_TRACKS / 2
            val lo = (anchorIdx - half).coerceIn(0, (m - 1).coerceAtLeast(0))
            val hi = (lo + MIN_INITIAL_BRACKET_TRACKS).coerceAtMost(m)
            val adjustedLo = (hi - MIN_INITIAL_BRACKET_TRACKS).coerceAtLeast(0)
            adjustedLo to hi
        }

        val lowPos = rawLow.coerceIn(0, m - 1)
        val highPos = rawHigh.coerceIn(lowPos + 1, m)

        return BinarySearchSessionState(
            target = target,
            initialGlobalRank = initialGlobalRank,
            sortedOthers = sortedOthers,
            lowPos = lowPos,
            highPos = highPos,
            canExpandUp = lowPos > 0,
            canExpandDown = highPos < m,
            upStride = INITIAL_GALLOP_STRIDE,
            downStride = INITIAL_GALLOP_STRIDE,
            isGallopingUp = false,
            isGallopingDown = false,
            steps = emptyList(),
        )
    }

    /**
     * Advances the binary search state by one user vote.
     */
    fun applyVote(
        state: BinarySearchSessionState,
        vote: BinarySearchVote,
    ): BinarySearchSessionState {
        if (state.isComplete) return state
        val midIdx = state.currentMidIndex ?: return state
        val opponent = state.sortedOthers[midIdx]
        val m = state.sortedOthers.size
        val nextSteps = state.steps + BinarySearchStepRecord(
            opponent = opponent,
            opponentRank = midIdx + 1,
            vote = vote,
        )

        return when (vote) {
            BinarySearchVote.TIE -> {
                // Target is virtually tied with opponent: place immediately adjacent to opponent
                // (slot midIdx + 1 sits right below opponent; slot midIdx sits right above).
                val finalPos = (midIdx + 1).coerceIn(0, m)
                state.copy(
                    lowPos = finalPos,
                    highPos = finalPos,
                    canExpandUp = false,
                    canExpandDown = false,
                    isGallopingUp = false,
                    isGallopingDown = false,
                    steps = nextSteps,
                )
            }

            BinarySearchVote.PREFER_TARGET -> {
                // Target beats sortedOthers[midIdx] -> insertion slot is <= midIdx.
                // Bottom is now bounded; cannot gallop downward anymore.
                val beatTopOfBracket = (midIdx == state.lowPos)
                if (beatTopOfBracket && state.canExpandUp && state.lowPos > 0) {
                    // Galloping search upward: expand bracket exponentially above midIdx
                    val step = state.upStride.coerceAtLeast(INITIAL_GALLOP_STRIDE)
                    val expandedLow = (state.lowPos - step).coerceAtLeast(0)
                    state.copy(
                        lowPos = expandedLow,
                        highPos = midIdx,
                        canExpandUp = expandedLow > 0,
                        canExpandDown = false,
                        upStride = (step * 2).coerceAtMost(m.coerceAtLeast(INITIAL_GALLOP_STRIDE)),
                        isGallopingUp = true,
                        isGallopingDown = false,
                        steps = nextSteps,
                    )
                } else {
                    state.copy(
                        lowPos = state.lowPos,
                        highPos = midIdx,
                        canExpandDown = false,
                        isGallopingUp = false,
                        isGallopingDown = false,
                        steps = nextSteps,
                    )
                }
            }

            BinarySearchVote.PREFER_CHALLENGER -> {
                // Target loses to sortedOthers[midIdx] -> insertion slot is >= midIdx + 1.
                // Top is now bounded; cannot gallop upward anymore.
                val lostToBottomOfBracket = (midIdx + 1 == state.highPos)
                if (lostToBottomOfBracket && state.canExpandDown && state.highPos < m) {
                    // Galloping search downward: expand bracket exponentially below midIdx
                    val step = state.downStride.coerceAtLeast(INITIAL_GALLOP_STRIDE)
                    val expandedHigh = (state.highPos + step).coerceAtMost(m)
                    state.copy(
                        lowPos = midIdx + 1,
                        highPos = expandedHigh,
                        canExpandUp = false,
                        canExpandDown = expandedHigh < m,
                        downStride = (step * 2).coerceAtMost(m.coerceAtLeast(INITIAL_GALLOP_STRIDE)),
                        isGallopingUp = false,
                        isGallopingDown = true,
                        steps = nextSteps,
                    )
                } else {
                    state.copy(
                        lowPos = midIdx + 1,
                        highPos = state.highPos,
                        canExpandUp = false,
                        isGallopingUp = false,
                        isGallopingDown = false,
                        steps = nextSteps,
                    )
                }
            }
        }
    }

    /**
     * Finalizes a converged [BinarySearchSessionState] into atomic Room updates and
     * [ComparisonLogEntity] entries.
     */
    fun finalizePlacement(
        state: BinarySearchSessionState,
        nowMs: Long = System.currentTimeMillis(),
    ): BinarySearchRankResult {
        require(state.isComplete) { "Cannot finalize an incomplete binary search session." }
        val target = state.target
        val others = state.sortedOthers
        val insertPos = state.lowPos.coerceIn(0, others.size)

        val rawUpper = others.getOrNull(insertPos - 1)
        val rawLower = others.getOrNull(insertPos)
        val outerAboveUpper = others.getOrNull(insertPos - 2)
        val outerBelowLower = others.getOrNull(insertPos + 1)

        val previousById = linkedMapOf<String, TrackEloEntity>()
        val extraUpdatesById = linkedMapOf<String, TrackEloEntity>()
        previousById[target.trackId] = target

        var upperAfter = rawUpper
        var lowerAfter = rawLower

        // Handle identical/tied immediate neighbors (e.g., flat freshly-seeded tier) with
        // minimal outer-neighbor-safe separation so SQL ORDER BY elo DESC places target cleanly
        // between upperAfter and lowerAfter.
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

            val nextUpperElo = upperAfter.elo + maxOf(upShift, MIN_SEPARATION_EPSILON * 2.0)
            val nextLowerElo = lowerAfter.elo - maxOf(downShift, MIN_SEPARATION_EPSILON * 2.0)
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

        val targetElo = when {
            upperAfter != null && lowerAfter != null -> (upperAfter.elo + lowerAfter.elo) / 2.0
            upperAfter == null && lowerAfter != null -> lowerAfter.elo + BOUNDARY_MARGIN_ELO
            upperAfter != null && lowerAfter == null -> upperAfter.elo - BOUNDARY_MARGIN_ELO
            else -> target.elo
        }

        // Strict neighbor ordering check before persisting to Room
        if (upperAfter != null) {
            check(upperAfter.elo >= targetElo - 1e-6) {
                "Binary search placement violation: upper (${upperAfter.elo}) < target ($targetElo)"
            }
        }
        if (lowerAfter != null) {
            check(targetElo >= lowerAfter.elo - 1e-6) {
                "Binary search placement violation: target ($targetElo) < lower (${lowerAfter.elo})"
            }
        }

        val deltaElo = targetElo - target.elo

        // Contract RD across every head-to-head comparison made in this binary search
        var nextRd = target.ratingDeviation
        for (step in state.steps) {
            nextRd = EloMath.nextRatingDeviation(nextRd, step.opponent.ratingDeviation)
        }

        val updatedTarget = target.copy(
            elo = targetElo,
            ratingDeviation = nextRd,
            matchCount = target.matchCount + state.steps.size,
            updatedAt = nowMs,
        )

        val perStepDelta = if (state.steps.isNotEmpty()) {
            deltaElo / state.steps.size.toDouble()
        } else {
            0.0
        }
        val logs = state.steps.mapIndexed { idx, step ->
            val kEff = (EloMath.kFactorFor(target.matchCount + idx, target.ratingDeviation) + EloMath.kFactorFor(step.opponent.matchCount, step.opponent.ratingDeviation)) / 2.0
            when (step.vote) {
                BinarySearchVote.PREFER_TARGET -> ComparisonLogEntity(
                    sessionId = null,
                    winnerTrackId = target.trackId,
                    loserTrackId = step.opponent.trackId,
                    isTie = false,
                    winnerEloDelta = perStepDelta,
                    loserEloDelta = 0.0,
                    kFactor = kEff,
                    createdAt = nowMs + idx,
                )
                BinarySearchVote.PREFER_CHALLENGER -> ComparisonLogEntity(
                    sessionId = null,
                    winnerTrackId = step.opponent.trackId,
                    loserTrackId = target.trackId,
                    isTie = false,
                    winnerEloDelta = 0.0,
                    loserEloDelta = perStepDelta,
                    kFactor = kEff,
                    createdAt = nowMs + idx,
                )
                BinarySearchVote.TIE -> ComparisonLogEntity(
                    sessionId = null,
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

        val updatedTracks = buildList(1 + extraUpdatesById.size) {
            add(updatedTarget)
            addAll(extraUpdatesById.values)
        }

        return BinarySearchRankResult(
            targetBefore = target,
            targetAfter = updatedTarget,
            oldRank = state.initialGlobalRank,
            newRank = insertPos + 1,
            deltaElo = deltaElo,
            comparisonsCount = state.steps.size,
            updatedTracks = updatedTracks,
            previousTracks = previousById.values.toList(),
            logs = logs,
        )
    }
}
