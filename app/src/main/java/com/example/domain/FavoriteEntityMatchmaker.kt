package com.example.domain

import com.example.data.db.EntityComparisonLogEntity
import com.example.data.db.FavoriteEntityElo
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.sqrt

enum class EntityCompareScope(val label: String) {
    ALL_ELIGIBLE("All Eligible"),
    IN_PLAYLIST_ONLY("In Playlist Only"),
    CANDIDATES_VS_PLAYLIST("Candidates vs Playlist"),
}

data class EntityMatchup(
    val entityA: FavoriteEntityElo,
    val entityB: FavoriteEntityElo,
    val bucket: MatchupBucket,
) {
    val pairKey: String
        get() = PairwiseMatchmaker.canonicalPairKey(entityA.entityKey, entityB.entityKey)

    val eloGap: Double
        get() = abs(entityA.elo - entityB.elo)
}

data class EntityComparisonResult(
    val updatedA: FavoriteEntityElo,
    val updatedB: FavoriteEntityElo,
    val deltaA: Double,
    val deltaB: Double,
    val effectiveK: Double,
    val log: EntityComparisonLogEntity,
)

data class EntityDragRankResult(
    val movedBefore: FavoriteEntityElo,
    val movedAfter: FavoriteEntityElo,
    val movedDeltaElo: Double,
    val updatedEntities: List<FavoriteEntityElo>,
    val previousEntities: List<FavoriteEntityElo>,
    val logs: List<EntityComparisonLogEntity>,
    val movedUp: Boolean,
    val nudgedPassedCount: Int,
)

/**
 * Unified Pairwise Matchmaker, Glicko/Elo evaluator, and Drag-to-Rank math for Favorite Albums & Artists.
 */
object FavoriteEntityMatchmaker {

    private const val SOFT_NUDGE_K_SCALE = 0.45
    private const val TIE_BREAK_SEPARATION_ELO = 1.0

    fun buildCooldownSet(
        recentLogs: List<EntityComparisonLogEntity>,
        nowMs: Long = System.currentTimeMillis(),
    ): Set<String> {
        val cutoff = nowMs - PairwiseMatchmaker.COOLDOWN_DAYS_MS
        val set = HashSet<String>(recentLogs.size)
        for (log in recentLogs) {
            if (log.createdAt >= cutoff) {
                set.add(PairwiseMatchmaker.canonicalPairKey(log.winnerEntityKey, log.loserEntityKey))
            }
        }
        return set
    }

    fun evaluateMatchup(
        entityA: FavoriteEntityElo,
        entityB: FavoriteEntityElo,
        outcome: ComparisonOutcome,
        nowMs: Long = System.currentTimeMillis(),
        recentFormA: TrackRecentForm? = null,
        recentFormB: TrackRecentForm? = null,
    ): EntityComparisonResult {
        val scoreA = when (outcome) {
            ComparisonOutcome.WINNER_A -> 1.0
            ComparisonOutcome.WINNER_B -> 0.0
            ComparisonOutcome.TIE -> 0.5
        }
        val scoreB = 1.0 - scoreA

        val effRdA = recentFormA?.effectiveRd ?: entityA.ratingDeviation
        val effRdB = recentFormB?.effectiveRd ?: entityB.ratingDeviation

        val expectedA = EloMath.expectedScore(entityA.elo, entityB.elo)
        val expectedB = 1.0 - expectedA

        val kA = EloMath.kFactorFor(entityA.matchCount, effRdA)
        val kB = EloMath.kFactorFor(entityB.matchCount, effRdB)

        val baseDeltaA = kA * (scoreA - expectedA)
        val baseDeltaB = kB * (scoreB - expectedB)
        val upsetGap = when (outcome) {
            ComparisonOutcome.WINNER_A -> (entityB.elo - entityA.elo).coerceAtLeast(0.0)
            ComparisonOutcome.WINNER_B -> (entityA.elo - entityB.elo).coerceAtLeast(0.0)
            ComparisonOutcome.TIE -> abs(entityA.elo - entityB.elo)
        }

        val oppBReliability = TrackFormCalculator.opponentReliabilityFor(entityB.matchCount)
        val oppAReliability = TrackFormCalculator.opponentReliabilityFor(entityA.matchCount)
        val adjustedA = if (baseDeltaA < 0.0 && oppBReliability < 1.0) {
            baseDeltaA * oppBReliability
        } else {
            baseDeltaA * EloMath.upsetMultiplierFor(upsetGap, entityA.matchCount)
        }
        val adjustedB = if (baseDeltaB < 0.0 && oppAReliability < 1.0) {
            baseDeltaB * oppAReliability
        } else {
            baseDeltaB * EloMath.upsetMultiplierFor(upsetGap, entityB.matchCount)
        }

        val deltaA = adjustedA * TrackFormCalculator.momentumMultiplierFor(recentFormA?.netForm ?: 0, adjustedA)
        val deltaB = adjustedB * TrackFormCalculator.momentumMultiplierFor(recentFormB?.netForm ?: 0, adjustedB)
        val isTie = outcome == ComparisonOutcome.TIE

        val nextRdA = max(
            FavoriteEntityElo.MIN_RATING_DEVIATION,
            EloMath.nextRatingDeviation(
                currentRd = effRdA,
                opponentRd = effRdB,
                netForm = recentFormA?.netForm ?: 0,
                delta = deltaA,
                expectedScore = expectedA,
                isTie = isTie,
            ),
        )
        val nextRdB = max(
            FavoriteEntityElo.MIN_RATING_DEVIATION,
            EloMath.nextRatingDeviation(
                currentRd = effRdB,
                opponentRd = effRdA,
                netForm = recentFormB?.netForm ?: 0,
                delta = deltaB,
                expectedScore = expectedB,
                isTie = isTie,
            ),
        )

        val updatedA = entityA.copy(
            elo = entityA.elo + deltaA,
            ratingDeviation = nextRdA,
            matchCount = entityA.matchCount + 1,
            updatedAt = nowMs,
        )
        val updatedB = entityB.copy(
            elo = entityB.elo + deltaB,
            ratingDeviation = nextRdB,
            matchCount = entityB.matchCount + 1,
            updatedAt = nowMs,
        )

        val winnerKey: String
        val loserKey: String
        val winnerDelta: Double
        val loserDelta: Double
        if (outcome == ComparisonOutcome.WINNER_B) {
            winnerKey = entityB.entityKey
            loserKey = entityA.entityKey
            winnerDelta = deltaB
            loserDelta = deltaA
        } else {
            winnerKey = entityA.entityKey
            loserKey = entityB.entityKey
            winnerDelta = deltaA
            loserDelta = deltaB
        }

        val effectiveK = (kA + kB) / 2.0
        val log = EntityComparisonLogEntity(
            entityType = entityA.entityType,
            winnerEntityKey = winnerKey,
            loserEntityKey = loserKey,
            isTie = outcome == ComparisonOutcome.TIE,
            winnerEloDelta = winnerDelta,
            loserEloDelta = loserDelta,
            kFactor = effectiveK,
            createdAt = nowMs,
        )

        return EntityComparisonResult(
            updatedA = updatedA,
            updatedB = updatedB,
            deltaA = deltaA,
            deltaB = deltaB,
            effectiveK = effectiveK,
            log = log,
        )
    }

    /**
     * Picks the next high-signal matchup for Albums or Artists using the 70 / 20 / 10 schedule
     * with scope support (All Eligible, In Playlist Only, or Candidates vs. Playlist).
     */
    fun pickNextMatchup(
        allEntities: List<FavoriteEntityElo>,
        scope: EntityCompareScope,
        cooldownPairKeys: Set<String>,
        sessionSeenPairKeys: Set<String>,
        slotIndex: Int,
    ): EntityMatchup? {
        val pool = when (scope) {
            EntityCompareScope.ALL_ELIGIBLE -> allEntities
            EntityCompareScope.IN_PLAYLIST_ONLY -> allEntities.filter { it.inPlaylist }
            EntityCompareScope.CANDIDATES_VS_PLAYLIST -> allEntities
        }.distinctBy { it.entityKey }

        if (pool.size < 2) return null

        val requireCrossMembership = scope == EntityCompareScope.CANDIDATES_VS_PLAYLIST &&
            pool.any { it.inPlaylist } && pool.any { !it.inPlaylist }

        val bucket = PairwiseMatchmaker.bucketForQuickCompareSlot(slotIndex)
        val uncertainOrdered = pool.sortedWith(
            compareByDescending<FavoriteEntityElo> { it.ratingDeviation }
                .thenBy { it.matchCount }
                .thenBy { it.entityKey },
        )
        val highRdBand = uncertainOrdered.size.coerceAtMost(48)
        val rotation = if (highRdBand > 1) (slotIndex * 3) % highRdBand else 0

        fun primarySequence(): Sequence<FavoriteEntityElo> = sequence {
            for (offset in 0 until highRdBand) {
                yield(uncertainOrdered[(rotation + offset) % highRdBand])
            }
            for (idx in highRdBand until uncertainOrdered.size) {
                yield(uncertainOrdered[idx])
            }
        }

        fun isFresh(a: FavoriteEntityElo, b: FavoriteEntityElo, enforceCooldown: Boolean): Boolean {
            if (a.entityKey == b.entityKey) return false
            if (requireCrossMembership && a.inPlaylist == b.inPlaylist) return false
            val key = PairwiseMatchmaker.canonicalPairKey(a.entityKey, b.entityKey)
            if (key in sessionSeenPairKeys) return false
            if (enforceCooldown && key in cooldownPairKeys) return false
            return true
        }

        fun pickFor(enforceCooldown: Boolean): EntityMatchup? {
            return when (bucket) {
                MatchupBucket.HIGH_RD_LOCAL -> {
                    for (primary in primarySequence()) {
                        val comp = compareBy<FavoriteEntityElo> { abs(it.elo - primary.elo) > PairwiseMatchmaker.CLOSE_WINDOW_ELO }
                            .thenBy { abs(it.elo - primary.elo) }
                            .thenByDescending { it.ratingDeviation }
                        val opponent = pool.asSequence()
                            .filter { isFresh(primary, it, enforceCooldown) }
                            .minWithOrNull(comp)
                        if (opponent != null) return EntityMatchup(primary, opponent, MatchupBucket.HIGH_RD_LOCAL)
                    }
                    null
                }
                MatchupBucket.CROSS_CLUSTER_BRIDGE -> {
                    for (primary in primarySequence()) {
                        val comp = compareByDescending<FavoriteEntityElo> { it.inPlaylist != primary.inPlaylist }
                            .thenByDescending { it.ratingDeviation }
                            .thenBy { abs(abs(it.elo - primary.elo) - 260.0) }
                        val opponent = pool.asSequence()
                            .filter { isFresh(primary, it, enforceCooldown) }
                            .filter { abs(it.elo - primary.elo) in 160.0..420.0 }
                            .minWithOrNull(comp)
                        if (opponent != null) return EntityMatchup(primary, opponent, MatchupBucket.CROSS_CLUSTER_BRIDGE)
                    }
                    for (primary in primarySequence()) {
                        val widest = pool.asSequence()
                            .filter { isFresh(primary, it, enforceCooldown) }
                            .maxByOrNull { abs(it.elo - primary.elo) }
                        if (widest != null) return EntityMatchup(primary, widest, MatchupBucket.CROSS_CLUSTER_BRIDGE)
                    }
                    null
                }
                MatchupBucket.ANCHOR_CALIBRATION -> {
                    val anchors = pool.sortedWith(
                        compareBy<FavoriteEntityElo> { it.ratingDeviation }
                            .thenByDescending { it.matchCount },
                    ).take((pool.size / 3).coerceIn(2, 100))
                    for (primary in primarySequence()) {
                        val comp = compareBy<FavoriteEntityElo> { abs(it.elo - primary.elo) > PairwiseMatchmaker.WIDENED_WINDOW_1_ELO }
                            .thenBy { it.ratingDeviation }
                            .thenBy { abs(it.elo - primary.elo) }
                        val anchor = anchors.asSequence()
                            .filter { isFresh(primary, it, enforceCooldown) }
                            .minWithOrNull(comp)
                        if (anchor != null) return EntityMatchup(primary, anchor, MatchupBucket.ANCHOR_CALIBRATION)
                    }
                    null
                }
                else -> null
            }
        }

        val fallback = if (requireCrossMembership) {
            val p = pool.first { it.inPlaylist }
            val c = pool.first { !it.inPlaylist }
            EntityMatchup(p, c, bucket)
        } else {
            EntityMatchup(pool[0], pool[1], bucket)
        }

        return pickFor(enforceCooldown = true)
            ?: pickFor(enforceCooldown = false)
            ?: fallback
    }

    /**
     * Clean exact-midpoint drag-to-rank Elo update for Favorite Albums & Artists Leaderboard.
     * Computes the dropped entity's Elo strictly as the midpoint of its new immediate neighbors
     * (or +10 / -10 at list boundaries) and asserts monotonic order before saving to Room.
     */
    fun computeDragReorder(
        visibleEntities: List<FavoriteEntityElo>,
        fromIndex: Int,
        toIndex: Int,
        nowMs: Long = System.currentTimeMillis(),
    ): EntityDragRankResult? {
        if (visibleEntities.size < 2) return null
        if (fromIndex !in visibleEntities.indices || toIndex !in visibleEntities.indices) return null
        if (fromIndex == toIndex) return null

        val dragged = visibleEntities[fromIndex]
        val movedUp = toIndex < fromIndex

        val remaining = ArrayList<FavoriteEntityElo>(visibleEntities.size - 1)
        for (i in visibleEntities.indices) {
            if (i != fromIndex) remaining.add(visibleEntities[i])
        }

        val rawUpper = remaining.getOrNull(toIndex - 1)
        val rawLower = remaining.getOrNull(toIndex)
        val outerAboveUpper = remaining.getOrNull(toIndex - 2)
        val outerBelowLower = remaining.getOrNull(toIndex + 1)

        val previousByKey = linkedMapOf<String, FavoriteEntityElo>()
        val extraUpdatesByKey = linkedMapOf<String, FavoriteEntityElo>()
        previousByKey[dragged.entityKey] = dragged

        var upperAfter = rawUpper
        var lowerAfter = rawLower
        val minEps = 0.05

        if (upperAfter != null && lowerAfter != null && upperAfter.elo <= lowerAfter.elo + minEps) {
            val upperHeadroom = outerAboveUpper?.let { (it.elo - upperAfter.elo).coerceAtLeast(0.0) }
            val lowerHeadroom = outerBelowLower?.let { (lowerAfter.elo - it.elo).coerceAtLeast(0.0) }
            val upShift = if (upperHeadroom != null) minOf(TIE_BREAK_SEPARATION_ELO, upperHeadroom * 0.4) else TIE_BREAK_SEPARATION_ELO
            val downShift = if (lowerHeadroom != null) minOf(TIE_BREAK_SEPARATION_ELO, lowerHeadroom * 0.4) else TIE_BREAK_SEPARATION_ELO

            if (movedUp) {
                val baseAnchor = maxOf(upperAfter.elo, dragged.elo)
                val nextUpperElo = baseAnchor + maxOf(upShift, minEps * 2.0)
                val nextLowerElo = minOf(lowerAfter.elo, baseAnchor) - downShift
                if (abs(nextUpperElo - upperAfter.elo) > 1e-6) {
                    val u = upperAfter.copy(elo = nextUpperElo, updatedAt = nowMs)
                    previousByKey.putIfAbsent(upperAfter.entityKey, upperAfter)
                    extraUpdatesByKey[u.entityKey] = u
                    upperAfter = u
                }
                if (abs(nextLowerElo - lowerAfter.elo) > 1e-6) {
                    val l = lowerAfter.copy(elo = nextLowerElo, updatedAt = nowMs)
                    previousByKey.putIfAbsent(lowerAfter.entityKey, lowerAfter)
                    extraUpdatesByKey[l.entityKey] = l
                    lowerAfter = l
                }
            } else {
                val baseAnchor = minOf(lowerAfter.elo, dragged.elo)
                val nextUpperElo = maxOf(upperAfter.elo, baseAnchor) + upShift
                val nextLowerElo = baseAnchor - maxOf(downShift, minEps * 2.0)
                if (abs(nextUpperElo - upperAfter.elo) > 1e-6) {
                    val u = upperAfter.copy(elo = nextUpperElo, updatedAt = nowMs)
                    previousByKey.putIfAbsent(upperAfter.entityKey, upperAfter)
                    extraUpdatesByKey[u.entityKey] = u
                    upperAfter = u
                }
                if (abs(nextLowerElo - lowerAfter.elo) > 1e-6) {
                    val l = lowerAfter.copy(elo = nextLowerElo, updatedAt = nowMs)
                    previousByKey.putIfAbsent(lowerAfter.entityKey, lowerAfter)
                    extraUpdatesByKey[l.entityKey] = l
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
            upperAfter == null && lowerAfter != null ->
                maxOf(lowerAfter.elo, dragged.elo) + DragRankEloEngine.EXTREME_MARGIN_ELO
            upperAfter != null && lowerAfter == null ->
                minOf(upperAfter.elo, dragged.elo) - DragRankEloEngine.EXTREME_MARGIN_ELO
            else -> dragged.elo
        }

        if (movedUp) {
            check(targetElo >= dragged.elo - 1e-6) {
                "Monotonic violation: dragging entity up lowered Elo from ${dragged.elo} to $targetElo"
            }
        } else {
            check(targetElo <= dragged.elo + 1e-6) {
                "Monotonic violation: dragging entity down raised Elo from ${dragged.elo} to $targetElo"
            }
        }
        if (upperAfter != null) {
            check(upperAfter.elo >= targetElo - 1e-6) {
                "Monotonic violation: upper entity (${upperAfter.elo}) < target ($targetElo)"
            }
        }
        if (lowerAfter != null) {
            check(targetElo >= lowerAfter.elo - 1e-6) {
                "Monotonic violation: target ($targetElo) < lower entity (${lowerAfter.elo})"
            }
        }

        val draggedDelta = targetElo - dragged.elo
        val allPassed = if (movedUp) {
            visibleEntities.subList(toIndex, fromIndex)
        } else {
            visibleEntities.subList(fromIndex + 1, toIndex + 1).asReversed()
        }
        val loggedPassed = allPassed.take(DragRankEloEngine.MAX_NUDGED_PASSED_TRACKS)
        val avgOppRd = if (loggedPassed.isNotEmpty()) {
            loggedPassed.map { it.ratingDeviation }.average()
        } else {
            dragged.ratingDeviation
        }

        val updatedDragged = dragged.copy(
            elo = targetElo,
            ratingDeviation = EloMath.nextRatingDeviation(dragged.ratingDeviation, avgOppRd),
            matchCount = dragged.matchCount + 1,
            updatedAt = nowMs,
        )

        val logs = mutableListOf<EntityComparisonLogEntity>()
        val perLogShare = if (loggedPassed.isNotEmpty()) draggedDelta / loggedPassed.size.toDouble() else 0.0
        for (passed in loggedPassed) {
            val kEff = ((EloMath.kFactorFor(dragged.matchCount, dragged.ratingDeviation) + EloMath.kFactorFor(passed.matchCount, passed.ratingDeviation)) / 2.0) * SOFT_NUDGE_K_SCALE
            logs.add(
                if (movedUp) {
                    EntityComparisonLogEntity(
                        entityType = dragged.entityType,
                        winnerEntityKey = dragged.entityKey,
                        loserEntityKey = passed.entityKey,
                        isTie = false,
                        winnerEloDelta = perLogShare,
                        loserEloDelta = 0.0,
                        kFactor = kEff,
                        createdAt = nowMs,
                    )
                } else {
                    EntityComparisonLogEntity(
                        entityType = dragged.entityType,
                        winnerEntityKey = passed.entityKey,
                        loserEntityKey = dragged.entityKey,
                        isTie = false,
                        winnerEloDelta = 0.0,
                        loserEloDelta = perLogShare,
                        kFactor = kEff,
                        createdAt = nowMs,
                    )
                },
            )
        }

        val updatedEntities = buildList(1 + extraUpdatesByKey.size) {
            add(updatedDragged)
            addAll(extraUpdatesByKey.values)
        }

        return EntityDragRankResult(
            movedBefore = dragged,
            movedAfter = updatedDragged,
            movedDeltaElo = draggedDelta,
            updatedEntities = updatedEntities,
            previousEntities = previousByKey.values.toList(),
            logs = logs,
            movedUp = movedUp,
            nudgedPassedCount = 0,
        )
    }
}
