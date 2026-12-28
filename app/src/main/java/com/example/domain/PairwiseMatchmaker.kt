package com.example.domain

import com.example.data.db.ComparisonLogEntity
import com.example.data.db.TrackEloEntity
import kotlin.math.abs
import kotlin.random.Random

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
 * 1. Session Burst Generator (min 6 matchups, scaling to >= 1 comparison per distinct session track):
 *    - Enforces per-track cooldown (15 comparisons) with graceful fallback on small playlists
 *    - Guarantees every distinct session track appears in at least 1 matchup whenever slots allow
 *    - Tier 1: Close in-session pairs (<= 150 Elo)
 *    - Tier 2: Least-recently-shown nearby library anchors (<= 200 Elo, O(N) minWithOrNull scan)
 *    - Tier 3: Progressive in-session widening (<= 250 -> <= 400 -> any) + widened anchor fallback
 * 2. Free-Play "Quick Compare" Generator (Unlimited, 0 API calls):
 *    - Enforces 70 / 20 / 10 global mix (70% High-Uncertainty Local, 20% Cross-Cluster Bridges
 *      across 120..220 Elo to eliminate locally sorted streaks, 10% Local Anchor Calibration).
 *    - Enforces a 15-comparison per-track cooldown so no song reappears until at least 15 other
 *      comparisons have passed (gracefully maximizing spacing on small playlists).
 *    - 10% Anchor Calibration picks a least-recently-shown calibrated anchor within +-200 Elo of
 *      the candidate track rather than locking onto the #1 or highest-matchCount track globally.
 */
object PairwiseMatchmaker {

    const val CLOSE_WINDOW_ELO = 150.0
    const val ANCHOR_ELO_WINDOW = 200.0
    const val WIDENED_WINDOW_1_ELO = 250.0
    const val WIDENED_WINDOW_2_ELO = 400.0
    const val BRIDGE_MIN_ELO = 120.0
    const val BRIDGE_MAX_ELO = 220.0
    const val BRIDGE_TARGET_ELO = 160.0
    const val COOLDOWN_DAYS_MS = 7L * 24L * 60L * 60L * 1000L
    const val TRACK_COOLDOWN_COMPARISONS = 15
    const val UNDER_RANKED_MATCH_THRESHOLD = 5
    const val RANDOM_CANDIDATE_BAND_SIZE = 6
    const val ANCHOR_CALIBRATED_MAX_RD = 145.0
    const val ANCHOR_CALIBRATED_MIN_MATCHES = 5
    const val MIN_CALIBRATED_ANCHOR_POOL = 10
    const val CLUSTERED_SESSION_STD_DEV_ELO = 75.0
    const val CLUSTER_PROBE_MIN_ELO = 180.0
    const val CLUSTER_PROBE_MAX_ELO = 360.0
    const val CLUSTER_PROBE_TARGET_ELO = 260.0
    const val MIN_SESSION_BURST_COMPARISONS = 6
    const val MAX_SESSION_BURST_COMPARISONS = 35

    /**
     * Computes the target comparison count for a listening session:
     * keeps at least [MIN_SESSION_BURST_COMPARISONS] (6) for short sessions and scales up
     * to at least 1 comparison per distinct session track (capped at [maxBurstComparisons]).
     */
    fun recommendedSessionBurstCount(
        sessionTrackCount: Int,
        maxBurstComparisons: Int = MAX_SESSION_BURST_COMPARISONS,
    ): Int {
        val effectiveMax = maxBurstComparisons.coerceAtLeast(MIN_SESSION_BURST_COMPARISONS)
        if (sessionTrackCount <= 0) return MIN_SESSION_BURST_COMPARISONS
        return sessionTrackCount.coerceIn(MIN_SESSION_BURST_COMPARISONS, effectiveMax)
    }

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
     * Maps each `trackId` to the number of other comparisons that have passed since it last appeared:
     * - `0` = appeared in the immediately preceding comparison (0 other comparisons since)
     * - `14` = 14 other comparisons have passed (still inside the 15-comparison cooldown)
     * - `>= 15` (or absent -> [Int.MAX_VALUE]) = eligible to reappear.
     */
    fun buildTrackRecencyMap(
        recentLogs: List<ComparisonLogEntity>,
        sessionHistoryNewestFirst: List<Pair<String, String>> = emptyList(),
    ): Map<String, Int> {
        val map = HashMap<String, Int>((sessionHistoryNewestFirst.size + recentLogs.size) * 2)
        var age = 0
        for ((idA, idB) in sessionHistoryNewestFirst) {
            map.putIfAbsent(idA, age)
            map.putIfAbsent(idB, age)
            age++
        }
        val orderedLogs = recentLogs.sortedWith(
            compareByDescending<ComparisonLogEntity> { it.createdAt }
                .thenByDescending { it.id },
        )
        for (log in orderedLogs) {
            map.putIfAbsent(log.winnerTrackId, age)
            map.putIfAbsent(log.loserTrackId, age)
            age++
        }
        return map
    }

    fun buildTrackRecencyMapFromHistory(
        historyNewestFirst: List<Pair<String, String>>,
    ): Map<String, Int> {
        val map = HashMap<String, Int>(historyNewestFirst.size * 2)
        for ((age, pair) in historyNewestFirst.withIndex()) {
            map.putIfAbsent(pair.first, age)
            map.putIfAbsent(pair.second, age)
        }
        return map
    }

    private fun isCalibratedAnchor(track: TrackEloEntity): Boolean =
        track.ratingDeviation <= ANCHOR_CALIBRATED_MAX_RD ||
            track.matchCount >= ANCHOR_CALIBRATED_MIN_MATCHES

    private fun isUnderRanked(track: TrackEloEntity): Boolean =
        track.matchCount < UNDER_RANKED_MATCH_THRESHOLD

    /**
     * Population standard deviation of Pure Elo across [tracks].
     * Used to detect tightly clustered listening sessions (e.g., an all-top-tier or all-bottom-tier
     * playlist) purely from Elo distribution without ever referencing tiers.
     */
    fun computeEloStdDev(tracks: List<TrackEloEntity>): Double {
        if (tracks.size < 2) return 0.0
        val mean = tracks.sumOf { it.elo } / tracks.size.toDouble()
        val variance = tracks.sumOf { t ->
            val d = t.elo - mean
            d * d
        } / tracks.size.toDouble()
        return kotlin.math.sqrt(variance)
    }

    /**
     * Picks 1 or 2 tier-blind library reference anchors for Order Session so tightly clustered
     * sessions can calibrate up or down against the global Elo ladder without modifying the
     * anchor tracks' own Elo, matchCount, RD, or Recent Form.
     *
     * - 1 anchor: targets the session's median Elo.
     * - 2 anchors: brackets the session (1 upper-side anchor near `max(median + 80, Q75)`,
     *   1 lower-side anchor near `min(median - 80, Q25)`).
     * - Rotates least-recently-shown candidates and only restricts preference to calibrated tracks
     *   when at least [MIN_CALIBRATED_ANCHOR_POOL] calibrated tracks exist in the band, avoiding
     *   over-representing a small subset of songs.
     */
    fun selectOrderSessionAnchors(
        sessionTracks: List<TrackEloEntity>,
        allTracks: List<TrackEloEntity>,
        recentLogs: List<ComparisonLogEntity> = emptyList(),
        desiredCount: Int = 1,
        nowMs: Long = System.currentTimeMillis(),
        trackCooldownComparisons: Int = TRACK_COOLDOWN_COMPARISONS,
    ): List<TrackEloEntity> {
        val count = desiredCount.coerceIn(0, 2)
        if (count == 0 || sessionTracks.isEmpty()) return emptyList()

        val sessionIdSet = sessionTracks.mapTo(HashSet(sessionTracks.size)) { it.trackId }
        val candidates = allTracks
            .distinctBy { it.trackId }
            .filter { it.trackId !in sessionIdSet }
        if (candidates.isEmpty()) return emptyList()

        val sortedSessionElos = sessionTracks.map { it.elo }.sorted()
        val medianElo = if (sortedSessionElos.size % 2 == 1) {
            sortedSessionElos[sortedSessionElos.size / 2]
        } else {
            (sortedSessionElos[sortedSessionElos.size / 2 - 1] + sortedSessionElos[sortedSessionElos.size / 2]) / 2.0
        }
        val q25Elo = sortedSessionElos[(sortedSessionElos.size - 1) / 4]
        val q75Elo = sortedSessionElos[((sortedSessionElos.size - 1) * 3) / 4]

        val recency = buildTrackRecencyMap(recentLogs)
        fun ageOf(trackId: String): Int = recency[trackId] ?: Int.MAX_VALUE
        fun onCooldown(trackId: String): Boolean = ageOf(trackId) < trackCooldownComparisons

        val picked = mutableListOf<TrackEloEntity>()
        val pickedIds = HashSet<String>()

        fun pickNear(
            targetElo: Double,
            bandWindow: Double,
            directionFilter: ((TrackEloEntity) -> Boolean)? = null,
        ): TrackEloEntity? {
            val windows = listOf(bandWindow, bandWindow * 1.75, Double.MAX_VALUE)
            for (window in windows) {
                val basePool = candidates.filter { c ->
                    c.trackId !in pickedIds &&
                        abs(c.elo - targetElo) <= window &&
                        (directionFilter == null || window == Double.MAX_VALUE || directionFilter(c))
                }
                if (basePool.isEmpty()) continue
                val calibratedCount = basePool.count { isCalibratedAnchor(it) }
                val preferCalibrated = calibratedCount >= MIN_CALIBRATED_ANCHOR_POOL
                val chosen = basePool.minWithOrNull(
                    compareBy<TrackEloEntity> { onCooldown(it.trackId) }
                        .thenBy { if (preferCalibrated) !isCalibratedAnchor(it) else false }
                        .thenByDescending { ageOf(it.trackId) }
                        .thenBy { abs(it.elo - targetElo) },
                )
                if (chosen != null) return chosen
            }
            return null
        }

        if (count == 1) {
            pickNear(targetElo = medianElo, bandWindow = ANCHOR_ELO_WINDOW)?.let {
                picked.add(it)
                pickedIds.add(it.trackId)
            }
        } else {
            val upperTarget = maxOf(medianElo + 80.0, q75Elo)
            val lowerTarget = minOf(medianElo - 80.0, q25Elo)
            pickNear(
                targetElo = upperTarget,
                bandWindow = ANCHOR_ELO_WINDOW,
                directionFilter = { it.elo >= medianElo - 10.0 },
            )?.let {
                picked.add(it)
                pickedIds.add(it.trackId)
            }
            pickNear(
                targetElo = lowerTarget,
                bandWindow = ANCHOR_ELO_WINDOW,
                directionFilter = { it.elo <= medianElo + 10.0 },
            )?.let {
                picked.add(it)
                pickedIds.add(it.trackId)
            }
            // Fallback if library had only one side of median
            if (picked.size < count) {
                pickNear(targetElo = medianElo, bandWindow = ANCHOR_ELO_WINDOW)?.let {
                    picked.add(it)
                    pickedIds.add(it.trackId)
                }
            }
        }

        return picked.sortedByDescending { it.elo }
    }

    /**
     * Generates a blended matchup burst for a listening session (minimum 6 for short sessions,
     * scaling to at least 1 comparison per distinct session track) while respecting the
     * 15-comparison per-track cooldown (with graceful spacing fallback on small sessions)
     * and rotating least-recently-shown local anchors within ±200 Elo.
     */
    fun generateSessionBurst(
        sessionTracks: List<TrackEloEntity>,
        allTracks: List<TrackEloEntity>,
        recentLogs: List<ComparisonLogEntity> = emptyList(),
        targetCount: Int = MIN_SESSION_BURST_COMPARISONS,
        maxCount: Int = maxOf(8, targetCount),
        nowMs: Long = System.currentTimeMillis(),
        trackCooldownComparisons: Int = TRACK_COOLDOWN_COMPARISONS,
    ): List<PairwiseMatchup> {
        val distinctSession = sessionTracks.distinctBy { it.trackId }
        val distinctAll = allTracks.distinctBy { it.trackId }
        if (distinctSession.isEmpty() || distinctAll.size < 2) return emptyList()

        val effectiveMax = maxOf(targetCount, maxCount).coerceAtLeast(1)
        val desiredCount = targetCount.coerceIn(1, effectiveMax)
        val cooldown = buildCooldownSet(recentLogs, nowMs)
        val initialRecency = buildTrackRecencyMap(recentLogs)

        // Clock-based O(1) recency tracking across both prior history and matchups added to this burst.
        // At currentClock = 0, a track with initialRecency = age has lastSeenAt = -1 - age,
        // so otherComparisonsPassed = currentClock - lastSeenAt - 1 == age.
        val lastSeenClock = HashMap<String, Int>(initialRecency.size + effectiveMax * 2)
        for ((trackId, age) in initialRecency) {
            lastSeenClock[trackId] = -1 - age
        }
        var currentClock = 0

        fun trackAge(trackId: String): Int {
            val seen = lastSeenClock[trackId] ?: return Int.MAX_VALUE
            return (currentClock - seen - 1).coerceAtLeast(0)
        }

        fun isOnTrackCooldown(trackId: String): Boolean = trackAge(trackId) < trackCooldownComparisons

        val pickedKeys = mutableSetOf<String>()
        val result = mutableListOf<PairwiseMatchup>()
        val pairedSessionIds = mutableSetOf<String>()
        val sessionIdSet = distinctSession.mapTo(HashSet(distinctSession.size)) { it.trackId }

        fun alreadyPairedCount(a: TrackEloEntity, b: TrackEloEntity): Int =
            (if (a.trackId in pairedSessionIds) 1 else 0) + (if (b.trackId in pairedSessionIds) 1 else 0)

        fun tryAdd(a: TrackEloEntity, b: TrackEloEntity, bucket: MatchupBucket): Boolean {
            if (a.trackId == b.trackId) return false
            val key = canonicalPairKey(a.trackId, b.trackId)
            if (!pickedKeys.add(key)) return false
            result.add(PairwiseMatchup(a, b, bucket))
            if (a.trackId in sessionIdSet) pairedSessionIds.add(a.trackId)
            if (b.trackId in sessionIdSet) pairedSessionIds.add(b.trackId)
            lastSeenClock[a.trackId] = currentClock
            lastSeenClock[b.trackId] = currentClock
            currentClock += 1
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

        // Detect tightly clustered sessions (e.g., all-high-Elo or all-low-Elo playlists) purely
        // from Elo spread so external anchors get extra weight and directional probes.
        val isTightlyClustered = distinctSession.size >= 3 &&
            computeEloStdDev(distinctSession) <= CLUSTERED_SESSION_STD_DEV_ELO
        val sessionMeanElo = distinctSession.sumOf { it.elo } / distinctSession.size.toDouble()

        // Step 1: Close In-Session Pairs (<= 150 Elo).
        // Normally capped at ~half the burst; when a session is tightly clustered, cap at ~1/3
        // so external anchors carry ~2/3 and keep the cluster anchored to the global ladder.
        val maxCloseInSession = if (isTightlyClustered) {
            (desiredCount / 3).coerceAtLeast(1)
        } else {
            (desiredCount / 2).coerceAtLeast(2)
        }
        val remainingClose = inSessionPairs
            .filter { (a, b) -> abs(a.elo - b.elo) <= CLOSE_WINDOW_ELO }
            .toMutableList()
        while (result.size < maxCloseInSession && result.size < desiredCount && remainingClose.isNotEmpty()) {
            val nextPair = remainingClose
                .asSequence()
                .filter { (a, b) ->
                    val key = canonicalPairKey(a.trackId, b.trackId)
                    key !in pickedKeys && key !in cooldown
                }
                .minWithOrNull(
                    compareBy<Pair<TrackEloEntity, TrackEloEntity>> { (a, b) ->
                        alreadyPairedCount(a, b)
                    }.thenBy { (a, b) ->
                        isOnTrackCooldown(a.trackId) || isOnTrackCooldown(b.trackId)
                    }.thenByDescending { (a, b) ->
                        (if (isUnderRanked(a)) 1 else 0) + (if (isUnderRanked(b)) 1 else 0)
                    }.thenByDescending { (a, b) ->
                        minOf(trackAge(a.trackId), trackAge(b.trackId))
                    }.thenByDescending { (a, b) ->
                        a.ratingDeviation + b.ratingDeviation
                    }.thenBy { (a, b) ->
                        abs(a.elo - b.elo)
                    },
                ) ?: break
            remainingClose.remove(nextPair)
            tryAdd(nextPair.first, nextPair.second, MatchupBucket.IN_SESSION_CLOSE)
        }

        // Step 2: External library anchors — guard against over-representing a small calibrated set
        // by only preferring calibrated tracks when >= MIN_CALIBRATED_ANCHOR_POOL exist in-band.
        val libraryNonSession = distinctAll.filter { it.trackId !in sessionIdSet }
        fun findLibraryAnchorInPool(
            sessionTrack: TrackEloEntity,
            pool: List<TrackEloEntity>,
            targetElo: Double = sessionTrack.elo,
        ): TrackEloEntity? {
            if (pool.isEmpty()) return null
            val preferCalibrated = pool.count { isCalibratedAnchor(it) } >= MIN_CALIBRATED_ANCHOR_POOL
            val anchorComparator = compareBy<TrackEloEntity> {
                canonicalPairKey(sessionTrack.trackId, it.trackId) in cooldown
            }.thenBy { isOnTrackCooldown(it.trackId) }
                .thenBy { if (preferCalibrated) !isCalibratedAnchor(it) else false }
                .thenByDescending { trackAge(it.trackId) }
                .thenBy { abs(it.elo - targetElo) }

            return pool.minWithOrNull(anchorComparator)
        }

        fun findNearbyLibraryAnchor(sessionTrack: TrackEloEntity): TrackEloEntity? {
            val inBand = libraryNonSession.filter { candidate ->
                abs(candidate.elo - sessionTrack.elo) <= ANCHOR_ELO_WINDOW &&
                    canonicalPairKey(sessionTrack.trackId, candidate.trackId) !in pickedKeys
            }
            return findLibraryAnchorInPool(sessionTrack, inBand, targetElo = sessionTrack.elo)
        }

        // Step 2-Cluster: For tightly clustered sessions, inject up to 2 directional probes
        // (1 upward +180..+360 Elo, 1 downward -180..-360 Elo from session mean) so the entire
        // cluster can drift upward or downward naturally if taste for that playlist shifted.
        if (isTightlyClustered && result.size < desiredCount && libraryNonSession.isNotEmpty()) {
            val probeCandidates = distinctSession.sortedWith(
                compareBy<TrackEloEntity> { it.trackId in pairedSessionIds }
                    .thenBy { isOnTrackCooldown(it.trackId) }
                    .thenByDescending { trackAge(it.trackId) }
                    .thenByDescending { it.ratingDeviation },
            )
            val usedProbeSessionIds = HashSet<String>()

            fun tryAddDirectionalProbe(upward: Boolean) {
                if (result.size >= desiredCount) return
                val sessionTrack = probeCandidates.firstOrNull { it.trackId !in usedProbeSessionIds }
                    ?: probeCandidates.firstOrNull()
                    ?: return
                val targetElo = if (upward) {
                    sessionMeanElo + CLUSTER_PROBE_TARGET_ELO
                } else {
                    sessionMeanElo - CLUSTER_PROBE_TARGET_ELO
                }
                val probePool = libraryNonSession.filter { candidate ->
                    val diff = if (upward) candidate.elo - sessionMeanElo else sessionMeanElo - candidate.elo
                    diff in CLUSTER_PROBE_MIN_ELO..CLUSTER_PROBE_MAX_ELO &&
                        canonicalPairKey(sessionTrack.trackId, candidate.trackId) !in pickedKeys
                }
                val anchor = findLibraryAnchorInPool(sessionTrack, probePool, targetElo = targetElo)
                if (anchor != null && tryAdd(sessionTrack, anchor, MatchupBucket.LIBRARY_ANCHOR)) {
                    usedProbeSessionIds.add(sessionTrack.trackId)
                }
            }

            tryAddDirectionalProbe(upward = true)
            tryAddDirectionalProbe(upward = false)
        }

        val uncoveredForNearbyAnchors = distinctSession
            .filter { it.trackId !in pairedSessionIds }
            .sortedWith(
                compareBy<TrackEloEntity> { isOnTrackCooldown(it.trackId) }
                    .thenBy { !isUnderRanked(it) }
                    .thenByDescending { trackAge(it.trackId) }
                    .thenByDescending { it.ratingDeviation },
            )
        for (sessionTrack in uncoveredForNearbyAnchors) {
            if (result.size >= desiredCount) break
            if (sessionTrack.trackId in pairedSessionIds) continue
            val anchor = findNearbyLibraryAnchor(sessionTrack)
            if (anchor != null) {
                tryAdd(sessionTrack, anchor, MatchupBucket.LIBRARY_ANCHOR)
            }
        }

        // Step 2b: Guarantee every remaining uncovered session track gets at least 1 matchup (even Elo outliers
        // that lacked a <=150 in-session match and <=200 library anchor) before giving extra matchups to covered tracks.
        if (result.size < desiredCount) {
            val stillUncovered = distinctSession
                .filter { it.trackId !in pairedSessionIds }
                .sortedWith(
                    compareBy<TrackEloEntity> { isOnTrackCooldown(it.trackId) }
                        .thenByDescending { trackAge(it.trackId) }
                        .thenByDescending { it.ratingDeviation },
                )
            for (sessionTrack in stillUncovered) {
                if (result.size >= desiredCount) break
                if (sessionTrack.trackId in pairedSessionIds) continue
                val opponent = distinctAll
                    .asSequence()
                    .filter { candidate ->
                        candidate.trackId != sessionTrack.trackId &&
                            canonicalPairKey(sessionTrack.trackId, candidate.trackId) !in pickedKeys
                    }
                    .minWithOrNull(
                        compareBy<TrackEloEntity> { candidate ->
                            canonicalPairKey(sessionTrack.trackId, candidate.trackId) in cooldown
                        }.thenBy { candidate ->
                            // Prefer pairing two uncovered session tracks together if reasonably close,
                            // otherwise pick the closest non-cooldown opponent.
                            !(candidate.trackId in sessionIdSet && candidate.trackId !in pairedSessionIds &&
                                abs(candidate.elo - sessionTrack.elo) <= WIDENED_WINDOW_2_ELO)
                        }.thenBy { isOnTrackCooldown(it.trackId) }
                            .thenBy { abs(it.elo - sessionTrack.elo) }
                            .thenByDescending { trackAge(it.trackId) },
                    )
                if (opponent != null) {
                    val bucket = if (opponent.trackId in sessionIdSet) {
                        MatchupBucket.IN_SESSION_WIDENED
                    } else {
                        MatchupBucket.LIBRARY_ANCHOR
                    }
                    tryAdd(sessionTrack, opponent, bucket)
                }
            }
        }

        // Step 2c: Fill remaining slots with least-recently-shown nearby library anchors (<= 200 Elo) for covered tracks
        if (result.size < desiredCount) {
            val coveredForAnchors = distinctSession.sortedWith(
                compareBy<TrackEloEntity> { isOnTrackCooldown(it.trackId) }
                    .thenByDescending { trackAge(it.trackId) }
                    .thenByDescending { it.ratingDeviation },
            )
            for (sessionTrack in coveredForAnchors) {
                if (result.size >= desiredCount) break
                val anchor = findNearbyLibraryAnchor(sessionTrack)
                if (anchor != null) {
                    tryAdd(sessionTrack, anchor, MatchupBucket.LIBRARY_ANCHOR)
                }
            }
        }

        // Step 3: Progressive In-Session Window Widening (±250 -> ±400 -> any remaining pair)
        val wideningWindows = listOf(WIDENED_WINDOW_1_ELO, WIDENED_WINDOW_2_ELO, Double.MAX_VALUE)
        for (window in wideningWindows) {
            if (result.size >= desiredCount) break
            while (result.size < desiredCount) {
                val nextPair = inSessionPairs
                    .asSequence()
                    .filter { (a, b) ->
                        val gap = abs(a.elo - b.elo)
                        gap <= window && canonicalPairKey(a.trackId, b.trackId) !in pickedKeys
                    }
                    .minWithOrNull(
                        compareBy<Pair<TrackEloEntity, TrackEloEntity>> { (a, b) ->
                            canonicalPairKey(a.trackId, b.trackId) in cooldown
                        }.thenBy { (a, b) ->
                            alreadyPairedCount(a, b)
                        }.thenBy { (a, b) ->
                            isOnTrackCooldown(a.trackId) || isOnTrackCooldown(b.trackId)
                        }.thenByDescending { (a, b) ->
                            minOf(trackAge(a.trackId), trackAge(b.trackId))
                        }.thenBy { (a, b) ->
                            abs(a.elo - b.elo)
                        }.thenByDescending { (a, b) ->
                            a.ratingDeviation + b.ratingDeviation
                        },
                    ) ?: break
                if (!tryAdd(nextPair.first, nextPair.second, MatchupBucket.IN_SESSION_WIDENED)) break
            }
        }

        // Step 4: If session was tiny (1-2 tracks) or still below desiredCount, fill remaining slots via O(N) widened anchor scans
        if (result.size < desiredCount && libraryNonSession.isNotEmpty()) {
            var guard = 0
            while (result.size < desiredCount && guard < desiredCount * 2) {
                guard++
                var addedAny = false
                val sessionOrder = distinctSession.sortedWith(
                    compareBy<TrackEloEntity> { it.trackId in pairedSessionIds }
                        .thenByDescending { trackAge(it.trackId) },
                )
                for (sessionTrack in sessionOrder) {
                    if (result.size >= desiredCount) break
                    val widenedComparator = compareBy<TrackEloEntity> {
                        canonicalPairKey(sessionTrack.trackId, it.trackId) in cooldown
                    }.thenBy { isOnTrackCooldown(it.trackId) }
                        .thenBy { abs(it.elo - sessionTrack.elo) > ANCHOR_ELO_WINDOW }
                        .thenByDescending { trackAge(it.trackId) }
                        .thenBy { abs(it.elo - sessionTrack.elo) }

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
        trackCooldownComparisons: Int = TRACK_COOLDOWN_COMPARISONS,
        random: Random = Random.Default,
    ): PairwiseMatchup? {
        val pool = allTracks
            .distinctBy { it.trackId }
            .filter { tierFilter == null || it.currentTier == tierFilter }
        if (pool.size < 2) return null

        val cooldown = buildCooldownSet(recentLogs, nowMs)
        val trackRecency = buildTrackRecencyMap(recentLogs)
        return pickNextQuickCompareFromPool(
            pool = pool,
            cooldownPairKeys = cooldown,
            sessionSeenPairKeys = sessionSeenPairKeys,
            slotIndex = slotIndex,
            recentPlaysByTrack = recentPlaysByTrack,
            overplayThreshold = overplayThreshold,
            sameTierOnly = sameTierOnly || tierFilter != null,
            trackRecency = trackRecency,
            trackCooldownComparisons = trackCooldownComparisons,
            random = random,
        )
    }

    /**
     * Optimized Quick Compare selector operating directly on a pre-filtered pool, prebuilt pair
     * cooldown set, and per-track recency map.
     *
     * - Prioritizes under-ranked tracks (`matchCount < 5`) before repeatedly testing calibrated
     *   anchors, preferring to match them against each other on close/mid-range slots.
     * - Enforces a per-track cooldown ([trackCooldownComparisons], default 15) so a song cannot
     *   reappear until at least 15 other comparisons have passed (falling back gracefully on small
     *   playlists by prioritizing the longest-resting tracks).
     * - Uses a tighter mid-range band (120–220 Elo, centered at 160 Elo) for `CROSS_CLUSTER_BRIDGE`
     *   and `WITHIN_TIER_SPREAD` slots so upsets occur naturally instead of lopsided 280+ blowouts.
     * - Adds light randomness across the top eligible candidates (respecting cooldowns and fatigue)
     *   so matchups stay fresh instead of repeating deterministically.
     * - For the 10% [MatchupBucket.ANCHOR_CALIBRATION] slot, selects a least-recently-shown
     *   calibrated anchor within ±200 Elo of the candidate track rather than locking onto the
     *   globally #1 or highest-matchCount song.
     */
    fun pickNextQuickCompareFromPool(
        pool: List<TrackEloEntity>,
        cooldownPairKeys: Set<String>,
        sessionSeenPairKeys: Set<String>,
        slotIndex: Int,
        recentPlaysByTrack: Map<String, Int> = emptyMap(),
        overplayThreshold: Int = 5,
        sameTierOnly: Boolean = false,
        trackRecency: Map<String, Int> = emptyMap(),
        trackCooldownComparisons: Int = TRACK_COOLDOWN_COMPARISONS,
        random: Random = Random.Default,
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

        fun lastSeenAge(track: TrackEloEntity): Int =
            trackRecency[track.trackId] ?: Int.MAX_VALUE

        fun isTrackCoolingDown(track: TrackEloEntity): Boolean =
            lastSeenAge(track) < trackCooldownComparisons

        val rawBucket = bucketForQuickCompareSlot(slotIndex)
        val bucket = if (isSingleTierPool && rawBucket == MatchupBucket.CROSS_CLUSTER_BRIDGE) {
            MatchupBucket.WITHIN_TIER_SPREAD
        } else {
            rawBucket
        }

        val strictUncertainOrdered: List<TrackEloEntity> by lazy {
            effectivePool
                .filter { !isTrackCoolingDown(it) }
                .sortedWith(
                    compareBy<TrackEloEntity> { isFatigued(it) }
                        .thenBy { !isUnderRanked(it) }
                        .thenBy { if (isUnderRanked(it)) it.matchCount else 0 }
                        .thenByDescending { it.ratingDeviation }
                        .thenByDescending { lastSeenAge(it) }
                        .thenBy { it.matchCount }
                        .thenBy { it.trackId },
                )
        }

        // Small-playlist graceful fallback order: prioritize tracks shown longest ago and
        // under-ranked (< 5 matches) tracks so songs climb toward calibration without back-to-back repeats.
        val relaxedRecencyOrdered: List<TrackEloEntity> by lazy {
            effectivePool.sortedWith(
                compareBy<TrackEloEntity> { isFatigued(it) }
                    .thenByDescending { lastSeenAge(it) }
                    .thenBy { !isUnderRanked(it) }
                    .thenBy { if (isUnderRanked(it)) it.matchCount else 0 }
                    .thenByDescending { it.ratingDeviation }
                    .thenBy { it.matchCount }
                    .thenBy { it.trackId },
            )
        }

        fun primarySequence(enforceTrackCooldown: Boolean): Sequence<TrackEloEntity> {
            val ordered = if (enforceTrackCooldown) strictUncertainOrdered else relaxedRecencyOrdered
            if (ordered.isEmpty()) return emptySequence()
            if (!enforceTrackCooldown) return ordered.asSequence()

            val nonFatiguedCount = ordered.count { !isFatigued(it) }
            val bandPoolSize = if (nonFatiguedCount >= 2) nonFatiguedCount else ordered.size
            val hasUnderRanked = isUnderRanked(ordered.first())
            val priorityBandCount = if (hasUnderRanked) {
                ordered.take(bandPoolSize).count { isUnderRanked(it) }
            } else {
                val topRd = ordered.first().ratingDeviation
                ordered.take(bandPoolSize).count { it.ratingDeviation >= topRd - 30.0 }
            }
            val bandSize = priorityBandCount.coerceIn(1, bandPoolSize.coerceAtMost(64))
            val rotatedBand = ordered.take(bandSize).shuffled(random)

            return sequence {
                for (item in rotatedBand) {
                    yield(item)
                }
                for (idx in bandSize until ordered.size) {
                    yield(ordered[idx])
                }
            }
        }

        fun pickFromTopBand(
            candidates: List<TrackEloEntity>,
            comparator: Comparator<TrackEloEntity>,
            bandLimit: Int = RANDOM_CANDIDATE_BAND_SIZE,
        ): TrackEloEntity? {
            if (candidates.isEmpty()) return null
            if (candidates.size == 1) return candidates[0]
            val sorted = candidates.sortedWith(comparator)
            val limit = minOf(bandLimit, sorted.size)
            return sorted[random.nextInt(limit)]
        }

        fun isFresh(
            a: TrackEloEntity,
            b: TrackEloEntity,
            enforce7DayPairCooldown: Boolean,
            enforceSessionPairUnique: Boolean,
            enforceTrackCooldown: Boolean,
        ): Boolean {
            if (a.trackId == b.trackId) return false
            if (sameTierOnly && a.currentTier != b.currentTier) return false
            if (enforceTrackCooldown && (isTrackCoolingDown(a) || isTrackCoolingDown(b))) return false
            val key = canonicalPairKey(a.trackId, b.trackId)
            if (enforceSessionPairUnique && key in sessionSeenPairKeys) return false
            if (enforce7DayPairCooldown && key in cooldownPairKeys) return false
            return true
        }

        fun pickFor(
            enforce7DayPairCooldown: Boolean,
            enforceSessionPairUnique: Boolean,
            enforceTrackCooldown: Boolean,
        ): PairwiseMatchup? {
            val primaries = primarySequence(enforceTrackCooldown)
            return when (bucket) {
                MatchupBucket.HIGH_RD_LOCAL -> {
                    for (primary in primaries) {
                        val closeCandidates = effectivePool.filter {
                            isFresh(
                                a = primary,
                                b = it,
                                enforce7DayPairCooldown = enforce7DayPairCooldown,
                                enforceSessionPairUnique = enforceSessionPairUnique,
                                enforceTrackCooldown = enforceTrackCooldown,
                            )
                        }
                        if (closeCandidates.isEmpty()) continue
                        val inCloseWindow = closeCandidates.filter { abs(it.elo - primary.elo) <= CLOSE_WINDOW_ELO }
                        val poolToRank = if (inCloseWindow.isNotEmpty()) inCloseWindow else closeCandidates

                        val nonFatiguedPool = poolToRank.filter { !isFatigued(it) }.ifEmpty { poolToRank }
                        val prioritizedPool = if (isUnderRanked(primary)) {
                            nonFatiguedPool.filter { isUnderRanked(it) }.ifEmpty { nonFatiguedPool }
                        } else {
                            nonFatiguedPool
                        }

                        val opponentComparator = compareBy<TrackEloEntity> { !enforceTrackCooldown && isTrackCoolingDown(it) }
                            .thenBy { abs(it.elo - primary.elo) }
                            .thenByDescending { if (!enforceTrackCooldown) lastSeenAge(it) else 0 }
                            .thenByDescending { it.ratingDeviation }
                            .thenByDescending { lastSeenAge(it) }

                        val opponent = pickFromTopBand(prioritizedPool, opponentComparator)
                        if (opponent != null) {
                            return PairwiseMatchup(primary, opponent, MatchupBucket.HIGH_RD_LOCAL)
                        }
                    }
                    null
                }

                MatchupBucket.CROSS_CLUSTER_BRIDGE, MatchupBucket.WITHIN_TIER_SPREAD -> {
                    for (primary in primaries) {
                        val eligible = effectivePool.filter {
                            isFresh(
                                a = primary,
                                b = it,
                                enforce7DayPairCooldown = enforce7DayPairCooldown,
                                enforceSessionPairUnique = enforceSessionPairUnique,
                                enforceTrackCooldown = enforceTrackCooldown,
                            )
                        }
                        if (eligible.isEmpty()) continue

                        // Prefer mid-range 120–220 Elo (sweet spot ~160 Elo) so upsets happen meaningfully.
                        val midRangeComparator = compareBy<TrackEloEntity> { !enforceTrackCooldown && isTrackCoolingDown(it) }
                            .thenByDescending { if (!isSingleTierPool) it.currentTier != primary.currentTier else false }
                            .thenBy { abs(abs(it.elo - primary.elo) - BRIDGE_TARGET_ELO) }
                            .thenByDescending { it.ratingDeviation }
                            .thenByDescending { lastSeenAge(it) }

                        val inMidRange = eligible.filter { abs(it.elo - primary.elo) in BRIDGE_MIN_ELO..BRIDGE_MAX_ELO }
                        if (inMidRange.isNotEmpty()) {
                            val nonFatiguedMid = inMidRange.filter { !isFatigued(it) }.ifEmpty { inMidRange }
                            val prioritizedMid = if (isUnderRanked(primary)) {
                                nonFatiguedMid.filter { isUnderRanked(it) }.ifEmpty { nonFatiguedMid }
                            } else {
                                nonFatiguedMid
                            }
                            val opponent = pickFromTopBand(prioritizedMid, midRangeComparator)
                            if (opponent != null) {
                                return PairwiseMatchup(primary, opponent, bucket)
                            }
                        }
                    }
                    // Fallback for narrow tiers: pick closest to the mid-range floor (120 Elo) instead of
                    // the widest possible top-vs-bottom gap so matchups stay competitive.
                    for (primary in primaries) {
                        val eligible = effectivePool.filter {
                            isFresh(
                                a = primary,
                                b = it,
                                enforce7DayPairCooldown = enforce7DayPairCooldown,
                                enforceSessionPairUnique = enforceSessionPairUnique,
                                enforceTrackCooldown = enforceTrackCooldown,
                            )
                        }
                        if (eligible.isEmpty()) continue
                        val nonFatiguedEligible = eligible.filter { !isFatigued(it) }.ifEmpty { eligible }
                        val prioritizedEligible = if (isUnderRanked(primary)) {
                            nonFatiguedEligible.filter { isUnderRanked(it) }.ifEmpty { nonFatiguedEligible }
                        } else {
                            nonFatiguedEligible
                        }
                        val fallbackComparator = compareBy<TrackEloEntity> { !enforceTrackCooldown && isTrackCoolingDown(it) }
                            .thenByDescending { if (!enforceTrackCooldown) lastSeenAge(it) else 0 }
                            .thenBy { abs(abs(it.elo - primary.elo) - BRIDGE_MIN_ELO) }
                            .thenByDescending { lastSeenAge(it) }
                        val opponent = pickFromTopBand(prioritizedEligible, fallbackComparator)
                        if (opponent != null) {
                            return PairwiseMatchup(primary, opponent, bucket)
                        }
                    }
                    null
                }

                MatchupBucket.ANCHOR_CALIBRATION -> {
                    // Pass 1: Select a least-recently-shown calibrated anchor within ±200 Elo of primary
                    // (never locking onto the global #1 song or highest matchCount track).
                    for (primary in primaries) {
                        val localCalibratedComparator = compareBy<TrackEloEntity> { isFatigued(it) }
                            .thenByDescending { lastSeenAge(it) }
                            .thenBy { abs(it.elo - primary.elo) }
                            .thenBy { it.trackId }

                        val localAnchor = effectivePool
                            .asSequence()
                            .filter {
                                abs(it.elo - primary.elo) <= ANCHOR_ELO_WINDOW &&
                                    isCalibratedAnchor(it) &&
                                    isFresh(
                                        a = primary,
                                        b = it,
                                        enforce7DayPairCooldown = enforce7DayPairCooldown,
                                        enforceSessionPairUnique = enforceSessionPairUnique,
                                        enforceTrackCooldown = enforceTrackCooldown,
                                    )
                            }
                            .minWithOrNull(localCalibratedComparator)
                        if (localAnchor != null) {
                            return PairwiseMatchup(primary, localAnchor, MatchupBucket.ANCHOR_CALIBRATION)
                        }
                    }

                    // Pass 2 (fallback when no calibrated anchor exists within ±200 Elo):
                    // still prefer tracks within ±200 Elo and least-recently-shown.
                    for (primary in primaries) {
                        val fallbackComparator = compareBy<TrackEloEntity> { isFatigued(it) }
                            .thenBy { abs(it.elo - primary.elo) > ANCHOR_ELO_WINDOW }
                            .thenBy { !isCalibratedAnchor(it) }
                            .thenByDescending { lastSeenAge(it) }
                            .thenBy { abs(it.elo - primary.elo) }

                        val anchor = effectivePool
                            .asSequence()
                            .filter {
                                isFresh(
                                    a = primary,
                                    b = it,
                                    enforce7DayPairCooldown = enforce7DayPairCooldown,
                                    enforceSessionPairUnique = enforceSessionPairUnique,
                                    enforceTrackCooldown = enforceTrackCooldown,
                                )
                            }
                            .minWithOrNull(fallbackComparator)
                        if (anchor != null) {
                            return PairwiseMatchup(primary, anchor, MatchupBucket.ANCHOR_CALIBRATION)
                        }
                    }
                    null
                }

                else -> null
            }
        }

        // Priority cascade:
        // 1. Enforce 15-comparison track cooldown + session uniqueness + 7-day pair cooldown
        // 2. Relax 7-day pair cooldown while keeping 15-comparison track cooldown & session uniqueness
        // 3. Relax session pair uniqueness while keeping 15-comparison track cooldown
        // 4. Small-playlist graceful fallback: relax 15-comparison track cooldown (maximizes spacing)
        // 5. Tiny-playlist fallback: relax all cooldowns while still picking longest-resting tracks
        val lastResortPair = run {
            val ordered = relaxedRecencyOrdered
            val firstTrack = ordered.first()
            val mate = ordered.firstOrNull {
                it.trackId != firstTrack.trackId && (!sameTierOnly || it.currentTier == firstTrack.currentTier)
            }
            if (mate != null) PairwiseMatchup(firstTrack, mate, bucket) else null
        }

        return pickFor(enforce7DayPairCooldown = true, enforceSessionPairUnique = true, enforceTrackCooldown = true)
            ?: pickFor(enforce7DayPairCooldown = false, enforceSessionPairUnique = true, enforceTrackCooldown = true)
            ?: pickFor(enforce7DayPairCooldown = false, enforceSessionPairUnique = false, enforceTrackCooldown = true)
            ?: pickFor(enforce7DayPairCooldown = false, enforceSessionPairUnique = true, enforceTrackCooldown = false)
            ?: pickFor(enforce7DayPairCooldown = false, enforceSessionPairUnique = false, enforceTrackCooldown = false)
            ?: lastResortPair
    }
}
