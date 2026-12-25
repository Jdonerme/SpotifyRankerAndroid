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
     * Compact fraction + percentage label for Album UI surfaces, e.g. "8/10 (80%)" or "4 songs".
     */
    fun formatAlbumPresenceLabel(): String {
        val total = totalAlbumTracks
        val pct = roundedPresencePercent
        return if (total != null && total > 0 && pct != null) {
            "$rankedSongCount/$total ($pct%)"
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
                "Album Score $roundedScore · $pct%"
            } else {
                "Album Score $roundedScore"
            }
        }
        FavoriteEntityType.ARTIST -> "Artist Score $roundedScore"
    }

    /**
     * Rich one-line summary for Quick Compare & Binary Search comparison cards.
     */
    fun formatCompareSummary(type: FavoriteEntityType): String {
        if (!hasLibrarySongs) return "No ranked library songs yet"
        return when (type) {
            FavoriteEntityType.ALBUM -> {
                "Album Score $roundedScore · ${formatAlbumPresenceLabel()} · avg $roundedAvgSongElo"
            }
            FavoriteEntityType.ARTIST -> {
                val songLabel = if (rankedSongCount == 1) "song" else "songs"
                "Artist Score $roundedScore · $rankedSongCount $songLabel · avg $roundedAvgSongElo"
            }
        }
    }
}

/**
 * Pure, deterministic calculator for Album Score and Artist Score.
 *
 * - **Album Score** (Baseline-Scaled Presence):
 *   Scales the album's Elo lift above the 1000 Tier-4 baseline by its library presence ratio,
 *   using a gentle 6-track EP confidence floor so 2–4 track singles/EPs do not dominate full LPs:
 *     `effRatio = (rankedSongs / max(totalAlbumTracks, 6)).coerceIn(0.0, 1.0)`
 *     `albumScore = 1000 + effRatio * (avgSongElo - 1000)`
 *
 * - **Artist Score** (Bayesian Quality + Quality-Weighted Logarithmic Depth):
 *   Applies Bayesian smoothing toward a neutral 1300 prior (`m = 3` songs) to damp 2-song flukes,
 *   then adds a diminishing-returns catalog depth bonus scaled by smoothed quality above baseline
 *   so large mediocre catalogs never outrank elite catalogs:
 *     `smoothedAvg = (sumSongElo + 3 * 1300) / (k + 3)`
 *     `qualityFactor = ((smoothedAvg - 1000) / 600).coerceIn(0.25, 1.15)`
 *     `depthBonus = min(150, 45 * ln(1 + k)) * qualityFactor`
 *     `artistScore = (smoothedAvg + depthBonus).coerceIn(1000, 2000)`
 */
object EntityScoreCalculator {
    const val BASELINE_ELO = 1000.0
    const val MIN_SCORE_ELO = 1000.0
    const val MAX_SCORE_ELO = 2000.0

    const val ALBUM_EP_FLOOR_TRACKS = 6
    const val ALBUM_FALLBACK_DENOMINATOR = 10

    const val ARTIST_PRIOR_WEIGHT = 3.0
    const val ARTIST_PRIOR_ELO = 1300.0
    const val ARTIST_DEPTH_K = 45.0
    const val ARTIST_MAX_DEPTH_BONUS = 150.0

    /**
     * Resolves the canonical `totalAlbumTracks` for an edition-merged album bucket.
     *
     * Because Standard and Deluxe/Remaster variants merge under one base album key, picking the
     * minimum valid `totalTracks >= rankedSongCount` avoids penalizing a 10-track standard LP
     * when one saved track happens to come from a 32-track Super Deluxe reissue.
     */
    fun resolveTotalAlbumTracks(
        tracks: List<TrackEloEntity>,
        fallbackTotalTracks: Int? = null,
    ): Int? {
        val rankedCount = tracks.size
        val candidates = buildList {
            for (t in tracks) {
                t.albumTotalTracks?.takeIf { it > 0 }?.let { add(it) }
            }
            fallbackTotalTracks?.takeIf { it > 0 }?.let { add(it) }
        }
        if (candidates.isEmpty()) return null
        return candidates.filter { it >= rankedCount }.minOrNull()
            ?: candidates.max()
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
            )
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
        )
    }

    fun computeAlbumMetrics(
        tracks: List<TrackEloEntity>,
        fallbackTotalTracks: Int? = null,
    ): EntityScoreMetrics {
        val resolvedTotal = resolveTotalAlbumTracks(tracks, fallbackTotalTracks)
        if (tracks.isEmpty()) {
            return computeAlbumMetrics(
                rankedSongCount = 0,
                avgSongElo = 0.0,
                totalAlbumTracks = resolvedTotal,
            )
        }
        val avg = tracks.map { it.elo }.average()
        return computeAlbumMetrics(
            rankedSongCount = tracks.size,
            avgSongElo = avg,
            totalAlbumTracks = resolvedTotal,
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
        val depthBonus = min(ARTIST_MAX_DEPTH_BONUS, ARTIST_DEPTH_K * ln(1.0 + k)) * qualityFactor
        val rawScore = smoothedAvg + depthBonus

        return EntityScoreMetrics(
            score = rawScore.coerceIn(MIN_SCORE_ELO, MAX_SCORE_ELO),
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
