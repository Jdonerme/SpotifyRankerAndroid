package com.example.domain

import com.example.data.db.ComparisonLogEntity
import com.example.data.db.TrackEloEntity
import kotlin.math.abs

enum class MatchupBucket(val label: String) {
    IN_SESSION_CLOSE("In-Session Close"),
    LIBRARY_ANCHOR("Library Anchor"),
    IN_SESSION_WIDENED("Upset Check"),
    HIGH_RD_LOCAL("Close Match"),
    CROSS_CLUSTER_BRIDGE("Cross-Tier Bridge"),
    WITHIN_TIER_SPREAD("Within-Tier Spread"),
    ANCHOR_CALIBRATION("Anchor Check"),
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
 * Phase 2 Hybrid Pairwise Matchmaker (optimized for 12,000+ track libraries):
 * 1. Session Burst Generator (5-8 matchups):
 *    - Tier 1: Close in-session pairs (<= 150 Elo)
 *    - Tier 2: Nearby library anchors (<= 150 Elo, O(N) minWithOrNull scan)
 *    - Tier 3: Progressive in-session widening (<= 250 -> <= 400 -> any) + cross-cluster fallback
 * 2. Free-Play "Quick Compare" Generator (Unlimited, 0 API calls):
 *    - Enforces 70 / 20 / 10 global mix (70% High-Uncertainty Local, 20% Cross-Cluster Bridges
 *      across +-200..400 Elo to eliminate locally sorted streaks, 10% Anchor Calibration).
 *    - Uses O(N) opponent scans (`minWithOrNull`) and avoids unnecessary full-library sorts.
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
        val set = HashSet<String>(recentLogs.size)
        for (log in recentLogs) {
            if (log.createdAt >= cutoff) {
                set.add(canonicalPairKey(log.winnerTrackId, log.loserTrackId))
            }
        }
        return set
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
        val sessionIdSet = distinctSession.mapTo(HashSet(distinctSession.size)) { it.trackId }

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

        // Step 2: Nearby Library Anchors (<= 150 Elo) — O(N) minWithOrNull scan per session track
        val libraryNonSession = distinctAll.filter { it.trackId !in sessionIdSet }
        val orderedSessionForAnchors = distinctSession.sortedWith(
            compareBy<TrackEloEntity> { it.trackId in pairedSessionIds }
                .thenByDescending { it.ratingDeviation },
        )
        for (sessionTrack in orderedSessionForAnchors) {
            if (result.size >= desiredCount) break
            val anchorComparator = compareBy<TrackEloEntity> {
                canonicalPairKey(sessionTrack.trackId, it.trackId) in cooldown
            }.thenBy { it.ratingDeviation }
                .thenByDescending { it.matchCount }
                .thenBy { abs(it.elo - sessionTrack.elo) }

            val anchor = libraryNonSession
                .asSequence()
                .filter { candidate ->
                    abs(candidate.elo - sessionTrack.elo) <= CLOSE_WINDOW_ELO &&
                        canonicalPairKey(sessionTrack.trackId, candidate.trackId) !in pickedKeys
                }
                .minWithOrNull(anchorComparator)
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

        // Step 4: If session was tiny (1-2 tracks), fill remaining slots via O(N) widened anchor scans
        if (result.size < desiredCount && libraryNonSession.isNotEmpty()) {
            var guard = 0
            while (result.size < desiredCount && guard < desiredCount * 2) {
                guard++
                var addedAny = false
                for (sessionTrack in distinctSession) {
                    if (result.size >= desiredCount) break
                    val widenedComparator = compareBy<TrackEloEntity> {
                        canonicalPairKey(sessionTrack.trackId, it.trackId) in cooldown
                    }.thenBy { abs(it.elo - sessionTrack.elo) }
                        .thenBy { it.ratingDeviation }

                    val best = libraryNonSession
                        .asSequence()
                        .filter { canonicalPairKey(sessionTrack.trackId, it.trackId) !in pickedKeys }
                        .minWithOrNull(widenedComparator)
                    if (best != null && tryAdd(sessionTrack, best, MatchupBucket.LIBRARY_ANCHOR)) {
                        addedAny = true
                    }
                }
                if (!addedAny) break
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
        recentPlaysByTrack: Map<String, Int> = emptyMap(),
        overplayThreshold: Int = 5,
        sameTierOnly: Boolean = false,
    ): PairwiseMatchup? {
        val pool = allTracks
            .distinctBy { it.trackId }
            .filter { tierFilter == null || it.currentTier == tierFilter }
        if (pool.size < 2) return null

        val cooldown = buildCooldownSet(recentLogs, nowMs)
        return pickNextQuickCompareFromPool(
            pool = pool,
            cooldownPairKeys = cooldown,
            sessionSeenPairKeys = sessionSeenPairKeys,
            slotIndex = slotIndex,
            recentPlaysByTrack = recentPlaysByTrack,
            overplayThreshold = overplayThreshold,
            sameTierOnly = sameTierOnly || tierFilter != null,
        )
    }

    /**
     * Optimized Quick Compare selector operating directly on a pre-filtered pool & prebuilt cooldown set.
     * Uses single-pass O(N) opponent selection (`minWithOrNull`) and lazy anchor filtering so each tap
     * completes in a few milliseconds even on a 12,000-track library.
     *
     * Deprioritizes tracks played more than `overplayThreshold` times in the recent window so
     * Quick Compare lets overplayed songs rest before asking you to rank them again.
     */
    fun pickNextQuickCompareFromPool(
        pool: List<TrackEloEntity>,
        cooldownPairKeys: Set<String>,
        sessionSeenPairKeys: Set<String>,
        slotIndex: Int,
        recentPlaysByTrack: Map<String, Int> = emptyMap(),
        overplayThreshold: Int = 5,
        sameTierOnly: Boolean = false,
    ): PairwiseMatchup? {
        if (pool.size < 2) return null

        val tierCountsInPool = if (sameTierOnly) {
            pool.groupingBy { it.currentTier }.eachCount()
        } else {
            emptyMap()
        }
        val effectivePool = if (sameTierOnly) {
            pool.filter { (tierCountsInPool[it.currentTier] ?: 0) >= 2 }
        } else {
            pool
        }
        if (effectivePool.size < 2) return null

        val isSingleTierPool = sameTierOnly || effectivePool.all { it.currentTier == effectivePool.first().currentTier }

        fun isFatigued(track: TrackEloEntity): Boolean =
            (recentPlaysByTrack[track.trackId] ?: 0) > overplayThreshold

        val rawBucket = bucketForQuickCompareSlot(slotIndex)
        val bucket = if (isSingleTierPool && rawBucket == MatchupBucket.CROSS_CLUSTER_BRIDGE) {
            MatchupBucket.WITHIN_TIER_SPREAD
        } else {
            rawBucket
        }
        val uncertainOrdered = effectivePool.sortedWith(
            compareBy<TrackEloEntity> { isFatigued(it) }
                .thenByDescending { it.ratingDeviation }
                .thenBy { it.matchCount }
                .thenBy { it.trackId },
        )

        // Focus primary rotation over the highest-uncertainty non-fatigued band (up to 64 tracks)
        // so high-RD fresh songs converge quickly while overplayed songs naturally cool down.
        val nonFatiguedCount = uncertainOrdered.count { !isFatigued(it) }
        val bandPoolSize = if (nonFatiguedCount >= 2) nonFatiguedCount else uncertainOrdered.size
        val highRdBandSize = bandPoolSize.coerceAtMost(64)
        val rotation = if (highRdBandSize > 1) {
            (slotIndex * 3) % highRdBandSize
        } else {
            0
        }

        fun primarySequence(): Sequence<TrackEloEntity> = sequence {
            for (offset in 0 until highRdBandSize) {
                yield(uncertainOrdered[(rotation + offset) % highRdBandSize])
            }
            for (idx in highRdBandSize until uncertainOrdered.size) {
                yield(uncertainOrdered[idx])
            }
        }

        fun isFresh(a: TrackEloEntity, b: TrackEloEntity, enforceCooldown: Boolean): Boolean {
            if (a.trackId == b.trackId) return false
            if (sameTierOnly && a.currentTier != b.currentTier) return false
            val key = canonicalPairKey(a.trackId, b.trackId)
            if (key in sessionSeenPairKeys) return false
            if (enforceCooldown && key in cooldownPairKeys) return false
            return true
        }

        // Only compute anchor candidates on the 10% ANCHOR_CALIBRATION slots
        val anchorCandidates: List<TrackEloEntity> by lazy {
            val anchorCount = (effectivePool.size / 3).coerceIn(2, 400)
            effectivePool.sortedWith(
                compareBy<TrackEloEntity> { isFatigued(it) }
                    .thenBy { it.ratingDeviation }
                    .thenByDescending { it.matchCount }
                    .thenBy { it.trackId },
            ).take(anchorCount)
        }

        fun pickFor(enforceCooldown: Boolean): PairwiseMatchup? {
            return when (bucket) {
                MatchupBucket.HIGH_RD_LOCAL -> {
                    for (primary in primarySequence()) {
                        val opponentComparator = compareBy<TrackEloEntity> { isFatigued(it) }
                            .thenBy { abs(it.elo - primary.elo) > CLOSE_WINDOW_ELO }
                            .thenBy { abs(it.elo - primary.elo) }
                            .thenByDescending { it.ratingDeviation }

                        val opponent = effectivePool
                            .asSequence()
                            .filter { isFresh(primary, it, enforceCooldown) }
                            .minWithOrNull(opponentComparator)
                        if (opponent != null) {
                            return PairwiseMatchup(primary, opponent, MatchupBucket.HIGH_RD_LOCAL)
                        }
                    }
                    null
                }

                MatchupBucket.CROSS_CLUSTER_BRIDGE, MatchupBucket.WITHIN_TIER_SPREAD -> {
                    for (primary in primarySequence()) {
                        val bridgeComparator = compareBy<TrackEloEntity> { isFatigued(it) }
                            .thenByDescending { it.currentTier != primary.currentTier }
                            .thenByDescending { it.ratingDeviation }
                            .thenBy { abs(abs(it.elo - primary.elo) - 280.0) }

                        val inBridgeRange = effectivePool
                            .asSequence()
                            .filter { isFresh(primary, it, enforceCooldown) }
                            .filter { abs(it.elo - primary.elo) in BRIDGE_MIN_ELO..BRIDGE_MAX_ELO }
                            .minWithOrNull(bridgeComparator)
                        if (inBridgeRange != null) {
                            return PairwiseMatchup(primary, inBridgeRange, bucket)
                        }
                    }
                    // Fallback when filtered to a single narrow tier: pick largest available Elo gap
                    for (primary in primarySequence()) {
                        val widestComparator = compareBy<TrackEloEntity> { isFatigued(it) }
                            .thenByDescending { abs(it.elo - primary.elo) }
                        val widest = effectivePool
                            .asSequence()
                            .filter { isFresh(primary, it, enforceCooldown) }
                            .minWithOrNull(widestComparator)
                        if (widest != null) {
                            return PairwiseMatchup(primary, widest, bucket)
                        }
                    }
                    null
                }

                MatchupBucket.ANCHOR_CALIBRATION -> {
                    val topAnchors = anchorCandidates
                    for (primary in primarySequence()) {
                        val anchorComparator = compareBy<TrackEloEntity> { isFatigued(it) }
                            .thenBy { abs(it.elo - primary.elo) > WIDENED_WINDOW_1_ELO }
                            .thenBy { it.ratingDeviation }
                            .thenBy { abs(it.elo - primary.elo) }

                        val anchor = topAnchors
                            .asSequence()
                            .filter { isFresh(primary, it, enforceCooldown) }
                            .minWithOrNull(anchorComparator)
                        if (anchor != null) {
                            return PairwiseMatchup(primary, anchor, MatchupBucket.ANCHOR_CALIBRATION)
                        }
                    }
                    // If top anchors didn't contain a same-tier partner, fall back to lowest-RD track in same tier
                    if (sameTierOnly) {
                        for (primary in primarySequence()) {
                            val fallbackComparator = compareBy<TrackEloEntity> { isFatigued(it) }
                                .thenBy { it.ratingDeviation }
                                .thenByDescending { it.matchCount }
                                .thenBy { abs(it.elo - primary.elo) }
                            val anchor = effectivePool
                                .asSequence()
                                .filter { isFresh(primary, it, enforceCooldown) }
                                .minWithOrNull(fallbackComparator)
                            if (anchor != null) {
                                return PairwiseMatchup(primary, anchor, MatchupBucket.ANCHOR_CALIBRATION)
                            }
                        }
                    }
                    null
                }

                else -> null
            }
        }

        // First try enforcing both session uniqueness & 7-day cooldown; then relax 7-day cooldown;
        // finally allow repeating an earlier session pair so Quick Compare never dead-ends.
        val fallbackPair = if (sameTierOnly) {
            val firstTrack = effectivePool.first()
            val mate = effectivePool.firstOrNull { it.trackId != firstTrack.trackId && it.currentTier == firstTrack.currentTier }
            if (mate != null) PairwiseMatchup(firstTrack, mate, bucket) else null
        } else {
            PairwiseMatchup(effectivePool[0], effectivePool[1], bucket)
        }
        return pickFor(enforceCooldown = true)
            ?: pickFor(enforceCooldown = false)
            ?: fallbackPair
    }
}
