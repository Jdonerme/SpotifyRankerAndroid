package com.example.domain

import com.example.data.db.ComparisonLogEntity
import com.example.data.db.TrackEloEntity
import kotlin.math.abs

enum class MatchupBucket(val label: String) {
    IN_SESSION_CLOSE("In-Session ±150"),
    LIBRARY_ANCHOR("Library Anchor"),
    IN_SESSION_WIDENED("Upset Calibration"),
    HIGH_RD_LOCAL("70% High-RD Local"),
    CROSS_CLUSTER_BRIDGE("20% Cross-Cluster Bridge"),
    ANCHOR_CALIBRATION("10% Anchor Calibration"),
}

data class PairwiseMatchup(
    val trackA: TrackEloEntity,
    val trackB: TrackEloEntity,
    val bucket: MatchupBucket,
) {
    val pairKey: String
        get() = PairwiseMatchmaker.canonicalPairKey(trackA.trackId, trackB.trackId)

    val eloGap: Double
        get() = abs(trackA.elo - trackB.elo)
}

/**
 * Phase 2 Hybrid Pairwise Matchmaker:
 * 1. Session Burst Generator (5-8 matchups):
 *    - Tier 1: Close in-session pairs (<= 150 Elo)
 *    - Tier 2: Nearby library anchors (<= 150 Elo, preferring low-RD / high-matchCount anchors)
 *    - Tier 3: Progressive in-session widening (<= 250 -> <= 400 -> any) + cross-cluster fallback
 * 2. Free-Play "Quick Compare" Generator (Unlimited, 0 API calls):
 *    - Enforces 70 / 20 / 10 global mix (70% High-Uncertainty Local, 20% Cross-Cluster Bridges
 *      across +-200..400 Elo to eliminate locally sorted streaks, 10% Anchor Calibration).
 *    - Respects 7-day cooldown from ComparisonLog and active-session deduplication.
 */
object PairwiseMatchmaker {

    const val CLOSE_WINDOW_ELO = 150.0
    const val WIDENED_WINDOW_1_ELO = 250.0
    const val WIDENED_WINDOW_2_ELO = 400.0
    const val BRIDGE_MIN_ELO = 200.0
    const val BRIDGE_MAX_ELO = 400.0
    const val COOLDOWN_DAYS_MS = 7L * 24L * 60L * 60L * 1000L

    fun canonicalPairKey(idA: String, idB: String): String =
        if (idA <= idB) "$idA|$idB" else "$idB|$idA"

    fun buildCooldownSet(
        recentLogs: List<ComparisonLogEntity>,
        nowMs: Long = System.currentTimeMillis(),
    ): Set<String> {
        val cutoff = nowMs - COOLDOWN_DAYS_MS
        return recentLogs
            .asSequence()
            .filter { it.createdAt >= cutoff }
            .map { canonicalPairKey(it.winnerTrackId, it.loserTrackId) }
            .toSet()
    }

    /**
     * Generates a blended 5-8 matchup burst for a listening session.
     */
    fun generateSessionBurst(
        sessionTracks: List<TrackEloEntity>,
        allTracks: List<TrackEloEntity>,
        recentLogs: List<ComparisonLogEntity> = emptyList(),
        targetCount: Int = 6,
        maxCount: Int = 8,
        nowMs: Long = System.currentTimeMillis(),
    ): List<PairwiseMatchup> {
        val distinctSession = sessionTracks.distinctBy { it.trackId }
        val distinctAll = allTracks.distinctBy { it.trackId }
        if (distinctSession.isEmpty() || distinctAll.size < 2) return emptyList()

        val desiredCount = targetCount.coerceIn(1, maxCount)
        val cooldown = buildCooldownSet(recentLogs, nowMs)
        val pickedKeys = mutableSetOf<String>()
        val result = mutableListOf<PairwiseMatchup>()
        val pairedSessionIds = mutableSetOf<String>()
        val sessionIdSet = distinctSession.map { it.trackId }.toSet()

        fun tryAdd(a: TrackEloEntity, b: TrackEloEntity, bucket: MatchupBucket): Boolean {
            if (a.trackId == b.trackId) return false
            val key = canonicalPairKey(a.trackId, b.trackId)
            if (!pickedKeys.add(key)) return false
            result.add(PairwiseMatchup(a, b, bucket))
            if (a.trackId in sessionIdSet) pairedSessionIds.add(a.trackId)
            if (b.trackId in sessionIdSet) pairedSessionIds.add(b.trackId)
            return true
        }

        // Collect all distinct in-session pairs once
        val inSessionPairs = buildList {
            for (i in distinctSession.indices) {
                for (j in (i + 1) until distinctSession.size) {
                    add(distinctSession[i] to distinctSession[j])
                }
            }
        }

        // Step 1: Close In-Session Pairs (<= 150 Elo), max ~half the burst so anchors get room too
        val maxCloseInSession = (desiredCount / 2).coerceAtLeast(2)
        val closePairs = inSessionPairs
            .filter { (a, b) -> abs(a.elo - b.elo) <= CLOSE_WINDOW_ELO }
            .sortedWith(
                compareBy<Pair<TrackEloEntity, TrackEloEntity>> {
                    canonicalPairKey(it.first.trackId, it.second.trackId) in cooldown
                }.thenByDescending { it.first.ratingDeviation + it.second.ratingDeviation }
                    .thenBy { abs(it.first.elo - it.second.elo) },
            )
        for ((a, b) in closePairs) {
            if (result.size >= maxCloseInSession || result.size >= desiredCount) break
            tryAdd(a, b, MatchupBucket.IN_SESSION_CLOSE)
        }

        // Step 2: Nearby Library Anchors (<= 150 Elo) — prioritize unpaired session tracks first
        val libraryNonSession = distinctAll.filter { it.trackId !in sessionIdSet }
        val orderedSessionForAnchors = distinctSession.sortedWith(
            compareBy<TrackEloEntity> { it.trackId in pairedSessionIds }
                .thenByDescending { it.ratingDeviation },
        )
        for (sessionTrack in orderedSessionForAnchors) {
            if (result.size >= desiredCount) break
            val anchor = libraryNonSession
                .asSequence()
                .filter { candidate ->
                    abs(candidate.elo - sessionTrack.elo) <= CLOSE_WINDOW_ELO &&
                        canonicalPairKey(sessionTrack.trackId, candidate.trackId) !in pickedKeys
                }
                .sortedWith(
                    compareBy<TrackEloEntity> {
                        canonicalPairKey(sessionTrack.trackId, it.trackId) in cooldown
                    }.thenBy { it.ratingDeviation } // lower RD = more reliable anchor
                        .thenByDescending { it.matchCount }
                        .thenBy { abs(it.elo - sessionTrack.elo) },
                )
                .firstOrNull()
            if (anchor != null) {
                tryAdd(sessionTrack, anchor, MatchupBucket.LIBRARY_ANCHOR)
            }
        }

        // Step 3: Progressive In-Session Window Widening (±250 -> ±400 -> any remaining pair)
        val wideningWindows = listOf(WIDENED_WINDOW_1_ELO, WIDENED_WINDOW_2_ELO, Double.MAX_VALUE)
        for (window in wideningWindows) {
            if (result.size >= desiredCount) break
            val candidates = inSessionPairs
                .filter { (a, b) ->
                    val gap = abs(a.elo - b.elo)
                    gap <= window && canonicalPairKey(a.trackId, b.trackId) !in pickedKeys
                }
                .sortedWith(
                    compareBy<Pair<TrackEloEntity, TrackEloEntity>> {
                        canonicalPairKey(it.first.trackId, it.second.trackId) in cooldown
                    }.thenBy { abs(it.first.elo - it.second.elo) }
                        .thenByDescending { it.first.ratingDeviation + it.second.ratingDeviation },
                )
            for ((a, b) in candidates) {
                if (result.size >= desiredCount) break
                tryAdd(a, b, MatchupBucket.IN_SESSION_WIDENED)
            }
        }

        // Step 4: If session was tiny (1-2 tracks), fill remaining slots with widened library anchors
        if (result.size < desiredCount && libraryNonSession.isNotEmpty()) {
            for (sessionTrack in distinctSession) {
                val widenedAnchors = libraryNonSession
                    .filter { canonicalPairKey(sessionTrack.trackId, it.trackId) !in pickedKeys }
                    .sortedWith(
                        compareBy<TrackEloEntity> {
                            canonicalPairKey(sessionTrack.trackId, it.trackId) in cooldown
                        }.thenBy { abs(it.elo - sessionTrack.elo) }
                            .thenBy { it.ratingDeviation },
                    )
                for (anchor in widenedAnchors) {
                    if (result.size >= desiredCount) break
                    tryAdd(sessionTrack, anchor, MatchupBucket.LIBRARY_ANCHOR)
                }
            }
        }

        return result.take(maxCount)
    }

    /**
     * Deterministic 70 / 20 / 10 bucket schedule for Free-Play "Quick Compare":
     * - 7 of 10 slots -> HIGH_RD_LOCAL (70%)
     * - 2 of 10 slots -> CROSS_CLUSTER_BRIDGE (20%)
     * - 1 of 10 slots -> ANCHOR_CALIBRATION (10%)
     */
    fun bucketForQuickCompareSlot(slotIndex: Int): MatchupBucket {
        val mod = ((slotIndex % 10) + 10) % 10
        return when (mod) {
            3, 6 -> MatchupBucket.CROSS_CLUSTER_BRIDGE
            9 -> MatchupBucket.ANCHOR_CALIBRATION
            else -> MatchupBucket.HIGH_RD_LOCAL
        }
    }

    /**
     * Picks the next high-signal matchup for Free-Play "Quick Compare" (zero API calls).
     */
    fun pickNextQuickCompare(
        allTracks: List<TrackEloEntity>,
        tierFilter: Int?,
        recentLogs: List<ComparisonLogEntity>,
        sessionSeenPairKeys: Set<String>,
        slotIndex: Int,
        nowMs: Long = System.currentTimeMillis(),
    ): PairwiseMatchup? {
        val pool = allTracks
            .distinctBy { it.trackId }
            .filter { tierFilter == null || it.currentTier == tierFilter }
        if (pool.size < 2) return null

        val cooldown = buildCooldownSet(recentLogs, nowMs)
        val bucket = bucketForQuickCompareSlot(slotIndex)

        fun isFresh(a: TrackEloEntity, b: TrackEloEntity, enforceCooldown: Boolean): Boolean {
            if (a.trackId == b.trackId) return false
            val key = canonicalPairKey(a.trackId, b.trackId)
            if (key in sessionSeenPairKeys) return false
            if (enforceCooldown && key in cooldown) return false
            return true
        }

        fun pickFor(enforceCooldown: Boolean): PairwiseMatchup? {
            // Sort pool by highest uncertainty (RD) first, rotating deterministically by slotIndex
            // so the same #1 track isn't pinned for every consecutive matchup.
            val uncertainOrdered = pool.sortedWith(
                compareByDescending<TrackEloEntity> { it.ratingDeviation }
                    .thenBy { it.matchCount }
                    .thenBy { it.trackId },
            )
            val anchorOrdered = pool.sortedWith(
                compareBy<TrackEloEntity> { it.ratingDeviation }
                    .thenByDescending { it.matchCount }
                    .thenBy { it.trackId },
            )
            val rotation = if (uncertainOrdered.size > 1) {
                (slotIndex * 3) % uncertainOrdered.size
            } else {
                0
            }
            val rotatedPrimary = uncertainOrdered.drop(rotation) + uncertainOrdered.take(rotation)

            return when (bucket) {
                MatchupBucket.HIGH_RD_LOCAL -> {
                    for (primary in rotatedPrimary) {
                        val opponent = pool
                            .asSequence()
                            .filter { isFresh(primary, it, enforceCooldown) }
                            .sortedWith(
                                compareBy<TrackEloEntity> { abs(it.elo - primary.elo) > CLOSE_WINDOW_ELO }
                                    .thenBy { abs(it.elo - primary.elo) }
                                    .thenByDescending { it.ratingDeviation },
                            )
                            .firstOrNull()
                        if (opponent != null) {
                            return PairwiseMatchup(primary, opponent, MatchupBucket.HIGH_RD_LOCAL)
                        }
                    }
                    null
                }

                MatchupBucket.CROSS_CLUSTER_BRIDGE -> {
                    for (primary in rotatedPrimary) {
                        val inBridgeRange = pool
                            .asSequence()
                            .filter { isFresh(primary, it, enforceCooldown) }
                            .filter { abs(it.elo - primary.elo) in BRIDGE_MIN_ELO..BRIDGE_MAX_ELO }
                            .sortedWith(
                                compareByDescending<TrackEloEntity> { it.currentTier != primary.currentTier }
                                    .thenByDescending { it.ratingDeviation }
                                    .thenBy { abs(abs(it.elo - primary.elo) - 280.0) },
                            )
                            .firstOrNull()
                        if (inBridgeRange != null) {
                            return PairwiseMatchup(primary, inBridgeRange, MatchupBucket.CROSS_CLUSTER_BRIDGE)
                        }
                    }
                    // Fallback when filtered to a single narrow tier: pick largest available Elo gap
                    for (primary in rotatedPrimary) {
                        val widest = pool
                            .asSequence()
                            .filter { isFresh(primary, it, enforceCooldown) }
                            .maxByOrNull { abs(it.elo - primary.elo) }
                        if (widest != null) {
                            return PairwiseMatchup(primary, widest, MatchupBucket.CROSS_CLUSTER_BRIDGE)
                        }
                    }
                    null
                }

                MatchupBucket.ANCHOR_CALIBRATION -> {
                    val topAnchors = anchorOrdered.take((pool.size / 3).coerceAtLeast(2))
                    for (primary in rotatedPrimary) {
                        val anchor = topAnchors
                            .asSequence()
                            .filter { isFresh(primary, it, enforceCooldown) }
                            .sortedWith(
                                compareBy<TrackEloEntity> { abs(it.elo - primary.elo) > WIDENED_WINDOW_1_ELO }
                                    .thenBy { it.ratingDeviation }
                                    .thenBy { abs(it.elo - primary.elo) },
                            )
                            .firstOrNull()
                        if (anchor != null) {
                            return PairwiseMatchup(primary, anchor, MatchupBucket.ANCHOR_CALIBRATION)
                        }
                    }
                    null
                }

                else -> null
            }
        }

        // First try enforcing both session uniqueness & 7-day cooldown; then relax 7-day cooldown;
        // finally allow repeating an earlier session pair so Quick Compare never dead-ends.
        return pickFor(enforceCooldown = true)
            ?: pickFor(enforceCooldown = false)
            ?: PairwiseMatchup(pool[0], pool[1], bucket)
    }
}
