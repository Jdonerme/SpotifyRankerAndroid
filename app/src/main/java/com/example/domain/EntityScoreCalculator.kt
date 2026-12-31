package com.example.domain

import com.example.data.db.FavoriteEntityElo
import com.example.data.db.FavoriteEntityType
import com.example.data.db.TrackEloEntity
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Live-computed composite intelligence metrics for a Favorite Album or Favorite Artist.
 * Kept on the familiar 1000..2000 Elo scale so scores compare intuitively against ranked Elo.
 */
data class EntityScoreMetrics(
    val score: Double,
    val avgSongElo: Double,
    val rankedSongCount: Int,
    val totalAlbumTracks: Int? = null,
    val presencePercent: Double? = null,
    val bonusTrackCount: Int = 0,
    val smoothedAvgElo: Double? = null,
    val depthBonus: Double? = null,
) {
    val hasLibrarySongs: Boolean
        get() = rankedSongCount > 0

    val roundedScore: Int
        get() = score.roundToInt()

    val roundedAvgSongElo: Int
        get() = avgSongElo.roundToInt()

    val roundedPresencePercent: Int?
        get() = presencePercent?.roundToInt()?.coerceIn(0, 100)

    /**
     * Compact fraction + percentage label for Album UI surfaces, e.g. "8/10 (80%)",
     * "10/10 (100%) +7 bonus", or "4 songs".
     */
    fun formatAlbumPresenceLabel(): String {
        val total = totalAlbumTracks
        val pct = roundedPresencePercent
        return if (total != null && total > 0 && pct != null) {
            if (bonusTrackCount > 0) {
                "$total/$total (100%) +$bonusTrackCount bonus"
            } else {
                "$rankedSongCount/$total ($pct%)"
            }
        } else if (rankedSongCount > 0) {
            "$rankedSongCount ${if (rankedSongCount == 1) "song" else "songs"}"
        } else {
            "0 songs"
        }
    }

    /**
     * Concise pill text for Leaderboard Secondary Stats row.
     */
    fun formatSecondaryPill(type: FavoriteEntityType): String = when (type) {
        FavoriteEntityType.ALBUM -> {
            val pct = roundedPresencePercent
            if (pct != null) {
                if (bonusTrackCount > 0) {
                    "Album Score $roundedScore · 100% +$bonusTrackCount"
                } else {
                    "Album Score $roundedScore · $pct%"
                }
            } else {
                "Album Score $roundedScore"
            }
        }
        FavoriteEntityType.ARTIST -> "Artist Score $roundedScore"
    }

    /**
     * Short primary score pill label for comparison cards, e.g. "Artist Score 1682".
     */
    fun formatCompareScoreBadge(type: FavoriteEntityType): String = when (type) {
        FavoriteEntityType.ALBUM -> "Album Score $roundedScore"
        FavoriteEntityType.ARTIST -> "Artist Score $roundedScore"
    }

    /**
     * Compact song-count + average-song-Elo detail shown beside/below the score pill
     * so neither song count nor average song Elo ever clips on narrow phone screens.
     */
    fun formatCompareSongDetail(type: FavoriteEntityType): String = when (type) {
        FavoriteEntityType.ALBUM -> "${formatAlbumPresenceLabel()} · avg $roundedAvgSongElo"
        FavoriteEntityType.ARTIST -> {
            val songLabel = if (rankedSongCount == 1) "song" else "songs"
            "$rankedSongCount $songLabel · avg $roundedAvgSongElo"
        }
    }

    /**
     * Rich one-line summary for Quick Compare & Binary Search comparison cards.
     */
    fun formatCompareSummary(type: FavoriteEntityType): String {
        if (!hasLibrarySongs) return "No ranked library songs yet"
        return "${formatCompareScoreBadge(type)} · ${formatCompareSongDetail(type)}"
    }
}

/**
 * Pure, deterministic calculator for Album Score and Artist Score.
 *
 * - **Album Score** (Canonical Core + Bonus-Safe Presence):
 *   Deduplicates cross-edition duplicate songs by normalized title, resolves the canonical core LP
 *   track count (preferring the smallest non-deluxe LP edition even when saved bonus tracks exceed
 *   it, with a 14-track standard-LP cap when every saved track comes from an expanded/deluxe
 *   edition), applies a 6-track EP floor, and averages the top `coreTotal` tracks when bonus
 *   tracks exceed the core track count so demos/B-sides never drag down a 100% album:
 *     `effRatio = (uniqueSongs / max(coreTotal, 6)).coerceIn(0.0, 1.0)`
 *     `albumScore = 1000 + effRatio * (coreAvgSongElo - 1000)`
 *
 * - **Artist Score** (Bayesian Quality + Smooth Quality-Weighted Shifted-Log Depth):
 *   Applies Bayesian smoothing toward a neutral 1300 prior (`m = 5` songs) to damp small-catalog
 *   outliers, then adds a smooth, uncapped shifted-logarithmic catalog depth bonus scaled by
 *   smoothed quality above baseline. Using `ln(1 + k / 4)` keeps catalogs under 10 songs gently
 *   restrained, matches the prior strength across 30–50 songs, and continues rewarding 80+ song
 *   catalogs with natural diminishing returns and no hard cutoff:
 *     `smoothedAvg = (sumSongElo + 5 * 1300) / (k + 5)`
 *     `qualityFactor = ((smoothedAvg - 1000) / 600).coerceIn(0.25, 1.15)`
 *     `depthBonus = (110 * ln(1 + k / 4)) * qualityFactor`
 *     `artistScore = (smoothedAvg + depthBonus).coerceIn(1000, 2400)`
 */
object EntityScoreCalculator {
    const val BASELINE_ELO = 1000.0
    const val MIN_SCORE_ELO = 1000.0
    const val MAX_SCORE_ELO = 2000.0
    const val ARTIST_MAX_SCORE_ELO = 2400.0

    const val ALBUM_EP_FLOOR_TRACKS = 6
    const val ALBUM_FALLBACK_DENOMINATOR = 10
    const val ALBUM_DELUXE_CORE_CAP_TRACKS = 14

    const val ARTIST_PRIOR_WEIGHT = 5.0
    const val ARTIST_PRIOR_ELO = 1300.0
    const val ARTIST_DEPTH_K = 110.0
    const val ARTIST_DEPTH_SCALE = 4.0

    private data class AlbumEditionCandidate(
        val totalTracks: Int,
        val isExpanded: Boolean,
        val isSingleOrEp: Boolean,
    )

    /**
     * Deduplicates tracks within an edition-merged album bucket by normalized song title,
     * keeping the highest-Elo copy if the same song was saved on both Standard and Deluxe.
     */
    fun deduplicateAlbumTracks(tracks: List<TrackEloEntity>): List<TrackEloEntity> {
        if (tracks.size <= 1) return tracks
        val bestByTitle = LinkedHashMap<String, TrackEloEntity>(tracks.size)
        for (track in tracks) {
            val titleKey = FavoriteEntityNormalizer.normalizeTrackTitleKey(track.title)
            val existing = bestByTitle[titleKey]
            if (existing == null ||
                track.elo > existing.elo ||
                (track.elo == existing.elo && track.matchCount > existing.matchCount)
            ) {
                bestByTitle[titleKey] = track
            }
        }
        return bestByTitle.values.toList()
    }

    /**
     * Resolves the canonical core LP `totalAlbumTracks` for an edition-merged album bucket.
     *
     * Rules:
     * 1. Inspect all editions present in the bucket (ignoring `< 6`-track singles or explicitly
     *    tagged Single/EP releases whenever an LP-sized edition exists).
     * 2. Prefer the smallest non-expanded LP edition — even when `savedTracks > standardTotal`
     *    (e.g., 10 Standard tracks + 7 Deluxe bonus tracks still resolves to core `10`, never `36`).
     * 3. If every LP edition in the bucket is explicitly tagged Deluxe/Expanded/Anniversary/etc.,
     *    cap the core denominator at [ALBUM_DELUXE_CORE_CAP_TRACKS] (14) so deluxe-only listeners
     *    aren't penalized by bloated 36-track reissues while genuine untagged double LPs keep their
     *    true track count.
     */
    fun resolveTotalAlbumTracks(
        tracks: List<TrackEloEntity>,
        fallbackTotalTracks: Int? = null,
    ): Int? {
        val editions = buildList {
            for (t in tracks) {
                val total = FavoriteEntityNormalizer.effectiveAlbumTotalTracks(t) ?: continue
                val effName = FavoriteEntityNormalizer.effectiveAlbumName(t)
                add(
                    AlbumEditionCandidate(
                        totalTracks = total,
                        isExpanded = FavoriteEntityNormalizer.isExpandedEditionTitle(effName),
                        isSingleOrEp = FavoriteEntityNormalizer.isSingleOrEpTitle(effName),
                    ),
                )
            }
            if (isEmpty()) {
                fallbackTotalTracks?.takeIf { it > 0 }?.let { total ->
                    add(
                        AlbumEditionCandidate(
                            totalTracks = total,
                            isExpanded = false,
                            isSingleOrEp = false,
                        ),
                    )
                }
            }
        }
        if (editions.isEmpty()) return null

        val lpEditions = editions.filter { it.totalTracks >= ALBUM_EP_FLOOR_TRACKS && !it.isSingleOrEp }
        if (lpEditions.isNotEmpty()) {
            val minAnyLp = lpEditions.minOf { it.totalTracks }
            val standardLps = lpEditions.filter { !it.isExpanded }
            if (standardLps.isNotEmpty()) {
                return min(standardLps.minOf { it.totalTracks }, minAnyLp)
            }
            return min(minAnyLp, ALBUM_DELUXE_CORE_CAP_TRACKS)
        }
        return editions.maxOf { it.totalTracks }
    }

    fun computeAlbumMetrics(
        rankedSongCount: Int,
        avgSongElo: Double,
        totalAlbumTracks: Int?,
    ): EntityScoreMetrics {
        val validTotal = totalAlbumTracks?.takeIf { it > 0 }
        if (rankedSongCount <= 0) {
            return EntityScoreMetrics(
                score = BASELINE_ELO,
                avgSongElo = 0.0,
                rankedSongCount = 0,
                totalAlbumTracks = validTotal,
                presencePercent = if (validTotal != null) 0.0 else null,
                bonusTrackCount = 0,
            )
        }

        val bonusCount = if (validTotal != null && rankedSongCount > validTotal) {
            rankedSongCount - validTotal
        } else {
            0
        }
        val rawPresenceRatio = validTotal?.let {
            (rankedSongCount.toDouble() / it.toDouble()).coerceIn(0.0, 1.0)
        }
        val effectiveDenom = if (validTotal != null) {
            max(validTotal, ALBUM_EP_FLOOR_TRACKS)
        } else {
            max(rankedSongCount, ALBUM_FALLBACK_DENOMINATOR)
        }
        val effectiveRatio = (rankedSongCount.toDouble() / effectiveDenom.toDouble()).coerceIn(0.0, 1.0)

        val lift = avgSongElo - BASELINE_ELO
        val rawScore = if (lift >= 0.0) {
            BASELINE_ELO + effectiveRatio * lift
        } else {
            BASELINE_ELO + lift
        }

        return EntityScoreMetrics(
            score = rawScore.coerceIn(MIN_SCORE_ELO, MAX_SCORE_ELO),
            avgSongElo = avgSongElo,
            rankedSongCount = rankedSongCount,
            totalAlbumTracks = validTotal,
            presencePercent = rawPresenceRatio?.times(100.0),
            bonusTrackCount = bonusCount,
        )
    }

    fun computeAlbumMetrics(
        tracks: List<TrackEloEntity>,
        fallbackTotalTracks: Int? = null,
    ): EntityScoreMetrics {
        val resolvedCoreTotal = resolveTotalAlbumTracks(tracks, fallbackTotalTracks)
        if (tracks.isEmpty()) {
            return computeAlbumMetrics(
                rankedSongCount = 0,
                avgSongElo = 0.0,
                totalAlbumTracks = resolvedCoreTotal,
            )
        }
        val uniqueTracks = deduplicateAlbumTracks(tracks)
        val uniqueCount = uniqueTracks.size
        // When saved bonus/deluxe tracks exceed the canonical core track count, average the top
        // `coreTotal` tracks so demos/B-sides never drag down a 100% album while elite bonus tracks
        // can still lift it.
        val qualityTracks = if (resolvedCoreTotal != null && uniqueCount > resolvedCoreTotal) {
            uniqueTracks.sortedByDescending { it.elo }.take(resolvedCoreTotal)
        } else {
            uniqueTracks
        }
        val avg = qualityTracks.map { it.elo }.average()
        return computeAlbumMetrics(
            rankedSongCount = uniqueCount,
            avgSongElo = avg,
            totalAlbumTracks = resolvedCoreTotal,
        )
    }

    fun computeArtistMetrics(
        rankedSongCount: Int,
        avgSongElo: Double,
    ): EntityScoreMetrics {
        if (rankedSongCount <= 0) {
            return EntityScoreMetrics(
                score = BASELINE_ELO,
                avgSongElo = 0.0,
                rankedSongCount = 0,
                smoothedAvgElo = null,
                depthBonus = null,
            )
        }

        val k = rankedSongCount.toDouble()
        val smoothedAvg = (avgSongElo * k + ARTIST_PRIOR_WEIGHT * ARTIST_PRIOR_ELO) / (k + ARTIST_PRIOR_WEIGHT)
        val qualityFactor = ((smoothedAvg - BASELINE_ELO) / 600.0).coerceIn(0.25, 1.15)
        val depthBonus = (ARTIST_DEPTH_K * ln(1.0 + k / ARTIST_DEPTH_SCALE)) * qualityFactor
        val rawScore = smoothedAvg + depthBonus

        return EntityScoreMetrics(
            score = rawScore.coerceIn(MIN_SCORE_ELO, ARTIST_MAX_SCORE_ELO),
            avgSongElo = avgSongElo,
            rankedSongCount = rankedSongCount,
            smoothedAvgElo = smoothedAvg,
            depthBonus = depthBonus,
        )
    }

    fun computeArtistMetrics(tracks: List<TrackEloEntity>): EntityScoreMetrics {
        if (tracks.isEmpty()) return computeArtistMetrics(rankedSongCount = 0, avgSongElo = 0.0)
        return computeArtistMetrics(
            rankedSongCount = tracks.size,
            avgSongElo = tracks.map { it.elo }.average(),
        )
    }

    /**
     * Computes live Album Score metrics keyed by canonical album `entityKey`, falling back to
     * each persisted `FavoriteEntityElo`'s cached `totalAlbumTracks` / `avgSongElo` if needed.
     */
    fun computeLiveAlbumMetricsByKey(
        libraryTracks: List<TrackEloEntity>,
        albums: List<FavoriteEntityElo>,
    ): Map<String, EntityScoreMetrics> {
        val buckets = HashMap<String, MutableList<TrackEloEntity>>()
        for (track in libraryTracks) {
            val key = FavoriteEntityNormalizer.canonicalAlbumKeyForTrack(track) ?: continue
            buckets.getOrPut(key) { mutableListOf() }.add(track)
        }

        val result = HashMap<String, EntityScoreMetrics>(max(albums.size, buckets.size))
        for ((key, tracks) in buckets) {
            result[key] = computeAlbumMetrics(tracks = tracks)
        }
        for (album in albums) {
            val tracks = buckets[album.entityKey]
            if (tracks != null) {
                result[album.entityKey] = computeAlbumMetrics(
                    tracks = tracks,
                    fallbackTotalTracks = album.totalAlbumTracks,
                )
            } else {
                result[album.entityKey] = computeAlbumMetrics(
                    rankedSongCount = album.rankedSongCount,
                    avgSongElo = album.avgSongElo,
                    totalAlbumTracks = album.totalAlbumTracks,
                )
            }
        }
        return result
    }

    /**
     * Computes live Artist Score metrics keyed by canonical artist `entityKey` across all credited
     * artists (including features).
     */
    fun computeLiveArtistMetricsByKey(
        libraryTracks: List<TrackEloEntity>,
        artists: List<FavoriteEntityElo>,
    ): Map<String, EntityScoreMetrics> {
        val buckets = HashMap<String, MutableList<TrackEloEntity>>()
        for (track in libraryTracks) {
            val credited = FavoriteEntityNormalizer.extractCreditedArtists(track)
            val seenForTrack = HashSet<String>(credited.size)
            for (name in credited) {
                val key = FavoriteEntityNormalizer.canonicalArtistKey(name)
                if (seenForTrack.add(key)) {
                    buckets.getOrPut(key) { mutableListOf() }.add(track)
                }
            }
        }

        val result = HashMap<String, EntityScoreMetrics>(max(artists.size, buckets.size))
        for ((key, tracks) in buckets) {
            result[key] = computeArtistMetrics(tracks = tracks)
        }
        for (artist in artists) {
            if (artist.entityKey !in result) {
                result[artist.entityKey] = computeArtistMetrics(
                    rankedSongCount = artist.rankedSongCount,
                    avgSongElo = artist.avgSongElo,
                )
            }
        }
        return result
    }
}
