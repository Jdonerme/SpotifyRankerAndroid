package com.example.domain

import com.example.data.db.ComparisonLogEntity
import com.example.data.db.TrackEloEntity

data class SessionPairVote(
    val winnerTrackId: String,
    val loserTrackId: String,
    val isTie: Boolean,
)

data class SessionReorderDraftStats(
    val crossedPairsCount: Int = 0,
    val freshSwapsCount: Int = 0,
    val agreedSkippedCount: Int = 0,
    val reversedCardFlipsCount: Int = 0,
    val tieBrokenCount: Int = 0,
    val flippedTrackIds: Set<String> = emptySet(),
    val positionDeltaByTrackId: Map<String, Int> = emptyMap(),
) {
    val activeUpdatesCount: Int
        get() = freshSwapsCount + reversedCardFlipsCount + tieBrokenCount

    val hasChanges: Boolean
        get() = crossedPairsCount > 0
}

data class PostSessionOrderResult(
    val updatedTracks: List<TrackEloEntity>,
    val previousTracks: List<TrackEloEntity>,
    val deltasByTrackId: Map<String, Double>,
    val logs: List<ComparisonLogEntity>,
    val stats: SessionReorderDraftStats,
)

/**
 * Pure scoring engine for the optional post-session drag-to-order step after card comparisons.
 *
 * Design principles:
 * 1. **Zero polarization**: Uncrossed pairs left in their initial Elo order receive 0 updates
 *    and generate 0 log rows. Submitting an unchanged list is a true no-op.
 * 2. **No double-counting**: Crossed pairs whose final order agrees with a prior non-tie card
 *    vote from this session are skipped (`0.0×`).
 * 3. **Gentle cycle resolution**: Crossed pairs that reverse a prior non-tie card vote (or break
 *    a prior tie) apply a `0.5×` correction toward the holistic final list order.
 * 4. **Fresh crossed pairs**: Crossed pairs not compared in the session cards apply full `1.0×`
 *    base weight.
 * 5. **Per-track normalization**: Each track's pairwise K-factor is scaled by
 *    `1 / activePairsForTrack` so dragging one song past many others feels like ~1 high-signal
 *    comparison instead of exploding Elo ratings.
 */
object PostSessionReorderEngine {

    const val FRESH_SWAP_WEIGHT = 1.0
    const val REVERSAL_WEIGHT = 0.5
    const val TIE_BREAK_WEIGHT = 0.5

    fun pairKey(trackIdA: String, trackIdB: String): String =
        if (trackIdA <= trackIdB) "$trackIdA|$trackIdB" else "$trackIdB|$trackIdA"

    /**
     * Builds an unordered-pair lookup of the latest card vote outcome recorded in a session.
     * Input logs should be ordered chronologically (`createdAt ASC, id ASC`) so later votes win.
     */
    fun buildSessionVoteMap(sessionLogs: List<ComparisonLogEntity>): Map<String, SessionPairVote> {
        if (sessionLogs.isEmpty()) return emptyMap()
        val sorted = sessionLogs.sortedWith(compareBy<ComparisonLogEntity> { it.createdAt }.thenBy { it.id })
        val map = LinkedHashMap<String, SessionPairVote>(sorted.size)
        for (log in sorted) {
            if (log.winnerTrackId == log.loserTrackId) continue
            map[pairKey(log.winnerTrackId, log.loserTrackId)] = SessionPairVote(
                winnerTrackId = log.winnerTrackId,
                loserTrackId = log.loserTrackId,
                isTie = log.isTie,
            )
        }
        return map
    }

    private data class ActiveCrossedPair(
        val winner: TrackEloEntity,
        val loser: TrackEloEntity,
        val weightMultiplier: Double,
    )

    fun analyzeDraft(
        initialTracks: List<TrackEloEntity>,
        finalTracks: List<TrackEloEntity>,
        sessionVotes: Map<String, SessionPairVote>,
        readOnlyAnchorIds: Set<String> = emptySet(),
    ): SessionReorderDraftStats {
        if (initialTracks.size < 2 || finalTracks.size < 2) return SessionReorderDraftStats()

        val initialIndex = HashMap<String, Int>(initialTracks.size)
        initialTracks.forEachIndexed { idx, track -> initialIndex[track.trackId] = idx }

        val posDeltas = HashMap<String, Int>(finalTracks.size)
        finalTracks.forEachIndexed { idx, track ->
            val initIdx = initialIndex[track.trackId]
            if (initIdx != null) {
                posDeltas[track.trackId] = initIdx - idx
            }
        }

        var crossed = 0
        var fresh = 0
        var agreedSkipped = 0
        var reversed = 0
        var tieBroken = 0
        val flippedIds = mutableSetOf<String>()

        for (i in 0 until finalTracks.size) {
            val winnerId = finalTracks[i].trackId
            val winnerInit = initialIndex[winnerId] ?: continue
            val winnerIsAnchor = winnerId in readOnlyAnchorIds
            for (j in (i + 1) until finalTracks.size) {
                val loserId = finalTracks[j].trackId
                val loserInit = initialIndex[loserId] ?: continue
                val loserIsAnchor = loserId in readOnlyAnchorIds
                if (winnerIsAnchor && loserIsAnchor) continue

                // Only evaluate pairs whose relative order flipped vs. the initial Elo-sorted list
                if (winnerInit <= loserInit) continue
                crossed += 1

                val prior = sessionVotes[pairKey(winnerId, loserId)]
                when {
                    prior == null -> fresh += 1
                    prior.isTie -> tieBroken += 1
                    prior.winnerTrackId == winnerId -> agreedSkipped += 1
                    else -> {
                        reversed += 1
                        if (!winnerIsAnchor) flippedIds.add(winnerId)
                        if (!loserIsAnchor) flippedIds.add(loserId)
                    }
                }
            }
        }

        return SessionReorderDraftStats(
            crossedPairsCount = crossed,
            freshSwapsCount = fresh,
            agreedSkippedCount = agreedSkipped,
            reversedCardFlipsCount = reversed,
            tieBrokenCount = tieBroken,
            flippedTrackIds = flippedIds,
            positionDeltaByTrackId = posDeltas,
        )
    }

    fun evaluatePostSessionOrder(
        initialTracks: List<TrackEloEntity>,
        finalTracks: List<TrackEloEntity>,
        sessionId: String,
        sessionLogs: List<ComparisonLogEntity>,
        nowMs: Long = System.currentTimeMillis(),
        recentPlaysByTrack: Map<String, Int> = emptyMap(),
        overplayThreshold: Int = 5,
        overplayLossShieldPct: Double = 0.0,
        readOnlyAnchorIds: Set<String> = emptySet(),
    ): PostSessionOrderResult {
        val voteMap = buildSessionVoteMap(sessionLogs)
        val stats = analyzeDraft(initialTracks, finalTracks, voteMap, readOnlyAnchorIds = readOnlyAnchorIds)
        if (!stats.hasChanges) {
            return PostSessionOrderResult(
                updatedTracks = emptyList(),
                previousTracks = emptyList(),
                deltasByTrackId = emptyMap(),
                logs = emptyList(),
                stats = stats,
            )
        }

        val initialIndex = HashMap<String, Int>(initialTracks.size)
        initialTracks.forEachIndexed { idx, track -> initialIndex[track.trackId] = idx }

        val activePairs = mutableListOf<ActiveCrossedPair>()
        val activePairCountByTrack = HashMap<String, Int>()
        val rdSumByTrack = HashMap<String, Double>()

        for (i in 0 until finalTracks.size) {
            val winner = finalTracks[i]
            val winnerInit = initialIndex[winner.trackId] ?: continue
            val winnerIsAnchor = winner.trackId in readOnlyAnchorIds
            for (j in (i + 1) until finalTracks.size) {
                val loser = finalTracks[j]
                val loserInit = initialIndex[loser.trackId] ?: continue
                val loserIsAnchor = loser.trackId in readOnlyAnchorIds
                if (winnerIsAnchor && loserIsAnchor) continue
                if (winnerInit <= loserInit) continue

                val prior = voteMap[pairKey(winner.trackId, loser.trackId)]
                val weight = when {
                    prior == null -> FRESH_SWAP_WEIGHT
                    prior.isTie -> TIE_BREAK_WEIGHT
                    prior.winnerTrackId == winner.trackId -> 0.0 // Already agreed in cards -> skip
                    else -> REVERSAL_WEIGHT // Cycle/context reversal -> gentle correction
                }
                if (weight <= 0.0) continue

                activePairs.add(ActiveCrossedPair(winner = winner, loser = loser, weightMultiplier = weight))
                if (!winnerIsAnchor) {
                    activePairCountByTrack[winner.trackId] = (activePairCountByTrack[winner.trackId] ?: 0) + 1
                    rdSumByTrack[winner.trackId] = (rdSumByTrack[winner.trackId] ?: 0.0) + loser.ratingDeviation
                }
                if (!loserIsAnchor) {
                    activePairCountByTrack[loser.trackId] = (activePairCountByTrack[loser.trackId] ?: 0) + 1
                    rdSumByTrack[loser.trackId] = (rdSumByTrack[loser.trackId] ?: 0.0) + winner.ratingDeviation
                }
            }
        }

        if (activePairs.isEmpty()) {
            return PostSessionOrderResult(
                updatedTracks = emptyList(),
                previousTracks = emptyList(),
                deltasByTrackId = emptyMap(),
                logs = emptyList(),
                stats = stats,
            )
        }

        val clampedShield = overplayLossShieldPct.coerceIn(0.0, 90.0)
        val shieldMultiplier = 1.0 - (clampedShield / 100.0)
        val deltaAccum = LinkedHashMap<String, Double>()
        val logs = ArrayList<ComparisonLogEntity>(activePairs.size)

        for (pair in activePairs) {
            val winner = pair.winner
            val loser = pair.loser
            val winnerIsAnchor = winner.trackId in readOnlyAnchorIds
            val loserIsAnchor = loser.trackId in readOnlyAnchorIds
            val expWinner = EloMath.expectedScore(winner.elo, loser.elo)
            val expLoser = 1.0 - expWinner
            val upsetGap = (loser.elo - winner.elo).coerceAtLeast(0.0)

            val kW = if (winnerIsAnchor) {
                0.0
            } else {
                val winnerScale = pair.weightMultiplier / (activePairCountByTrack[winner.trackId] ?: 1).toDouble()
                EloMath.kFactorFor(winner.matchCount, winner.ratingDeviation) * winnerScale
            }
            val kL = if (loserIsAnchor) {
                0.0
            } else {
                val loserScale = pair.weightMultiplier / (activePairCountByTrack[loser.trackId] ?: 1).toDouble()
                EloMath.kFactorFor(loser.matchCount, loser.ratingDeviation) * loserScale
            }

            val dW = if (winnerIsAnchor) {
                0.0
            } else {
                kW * (1.0 - expWinner) * EloMath.upsetMultiplierFor(upsetGap, winner.matchCount)
            }
            val dL = if (loserIsAnchor) {
                0.0
            } else {
                val rawDL = kL * (0.0 - expLoser) * EloMath.upsetMultiplierFor(upsetGap, loser.matchCount)
                val loserPlays = recentPlaysByTrack[loser.trackId] ?: 0
                if (clampedShield > 0.0 && loserPlays > overplayThreshold && rawDL < 0.0) {
                    rawDL * shieldMultiplier
                } else {
                    rawDL
                }
            }

            if (!winnerIsAnchor) {
                deltaAccum[winner.trackId] = (deltaAccum[winner.trackId] ?: 0.0) + dW
            }
            if (!loserIsAnchor) {
                deltaAccum[loser.trackId] = (deltaAccum[loser.trackId] ?: 0.0) + dL
            }

            val kEff = when {
                winnerIsAnchor -> kL
                loserIsAnchor -> kW
                else -> (kW + kL) / 2.0
            }

            logs.add(
                ComparisonLogEntity(
                    sessionId = sessionId,
                    winnerTrackId = winner.trackId,
                    loserTrackId = loser.trackId,
                    isTie = false,
                    winnerEloDelta = dW,
                    loserEloDelta = dL,
                    kFactor = kEff,
                    createdAt = nowMs,
                ),
            )
        }

        val previousTracks = mutableListOf<TrackEloEntity>()
        val updatedTracks = mutableListOf<TrackEloEntity>()
        for (track in finalTracks) {
            if (track.trackId in readOnlyAnchorIds) continue
            val count = activePairCountByTrack[track.trackId] ?: continue
            val delta = deltaAccum[track.trackId] ?: 0.0
            val avgOpponentRd = (rdSumByTrack[track.trackId] ?: (track.ratingDeviation * count)) / count.toDouble()
            previousTracks.add(track)
            updatedTracks.add(
                track.copy(
                    elo = track.elo + delta,
                    ratingDeviation = EloMath.nextRatingDeviation(track.ratingDeviation, avgOpponentRd),
                    matchCount = track.matchCount + 1,
                    updatedAt = nowMs,
                ),
            )
        }

        return PostSessionOrderResult(
            updatedTracks = updatedTracks,
            previousTracks = previousTracks,
            deltasByTrackId = deltaAccum,
            logs = logs,
            stats = stats,
        )
    }
}
