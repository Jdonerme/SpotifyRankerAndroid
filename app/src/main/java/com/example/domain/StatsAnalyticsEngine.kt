package com.example.domain

import com.example.data.db.ComparisonLogEntity
import com.example.data.db.PlayEventEntity
import com.example.data.db.RankingSessionEntity
import com.example.data.db.TrackEloEntity
import com.example.data.store.Phase3TuningConfig
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import kotlin.math.ln
import kotlin.math.roundToInt

enum class GenreSortMode(val label: String) {
    GENRE_SCORE("Genre Score"),
    AVG_ELO("Avg Elo"),
    SONG_COUNT("Most Songs"),
}

data class GenreStatsRow(
    val genreName: String,
    val genreScore: Double,
    val avgElo: Double,
    val smoothedAvgElo: Double,
    val depthBonus: Double,
    val songCount: Int,
    val librarySharePct: Double,
    val tierCounts: Map<Int, Int>,
    val topTracks: List<TrackEloEntity>,
    val topArtists: List<String>,
) {
    val roundedScore: Int get() = genreScore.roundToInt()
    val roundedAvgElo: Int get() = avgElo.roundToInt()
}

enum class CreditSortMode(val label: String) {
    CREDIT_SCORE("Writer Score"),
    AVG_ELO("Avg Elo"),
    SONG_COUNT("Most Songs"),
    ARTIST_REACH("Most Artists"),
}

enum class CreditRoleFilter(val label: String) {
    SONGWRITERS("Songwriters"),
    PRODUCERS("Producers"),
    ALL_CREDITS("All Credits"),
}

data class CreditStatsRow(
    val personName: String,
    val creditScore: Double,
    val avgElo: Double,
    val smoothedAvgElo: Double,
    val depthBonus: Double,
    val songCount: Int,
    val writtenCount: Int,
    val producedCount: Int,
    val distinctArtistCount: Int,
    val collaboratorArtists: List<String>,
    val topTracks: List<TrackEloEntity>,
) {
    val roundedScore: Int get() = creditScore.roundToInt()
    val roundedAvgElo: Int get() = avgElo.roundToInt()
    val rolesLabel: String
        get() = when {
            writtenCount > 0 && producedCount > 0 -> "Writer · Producer"
            writtenCount > 0 -> "Writer"
            else -> "Producer"
        }
}

data class EloHistogramBucket(
    val minElo: Int,
    val maxElo: Int,
    val totalCount: Int,
    val sharePct: Double,
    val dominantTier: Int,
    val tierCounts: Map<Int, Int>,
)

enum class TasteQuadrant(val label: String, val subtitle: String) {
    HIDDEN_GEMS("Hidden Gems", "High Elo · Fewer plays"),
    CROWN_JEWELS("Crown Jewels", "High Elo · Heavy rotation"),
    COMFORT_LOOPS("Overplayed", "Lower Elo · Heavy rotation"),
    DEEP_CUTS("Deep Cuts", "Lower Elo · Fewer plays"),
}

data class QuadrantTrackPoint(
    val track: TrackEloEntity,
    val globalRank: Int,
    val playCount: Int,
    val elo: Double,
    val quadrant: TasteQuadrant,
)

data class PeakTrackRecord(
    val track: TrackEloEntity,
    val currentRank: Int,
    val peakElo: Double,
    val peakEloAt: Long?,
    val peakRank: Int?,
    val peakRankAt: Long?,
    val dropFromPeakElo: Double,
    val gainFromBaseElo: Double,
    val isAtPeak: Boolean,
)

enum class MoverTimeWindow(val label: String, val days: Int?) {
    LAST_30D("30d", 30),
    LAST_90D("90d", 90),
    ALL_TIME("All-Time", null),
}

data class TrackMoverRecord(
    val track: TrackEloEntity,
    val currentRank: Int,
    val netDeltaElo: Double,
    val startElo: Double,
    val endElo: Double,
    val matchesInWindow: Int,
    val isAtPeak: Boolean,
)

data class WindowedMovers(
    val risers: List<TrackMoverRecord> = emptyList(),
    val fallers: List<TrackMoverRecord> = emptyList(),
)

data class EraStatsRow(
    val decadeStart: Int,
    val label: String,
    val songCount: Int,
    val librarySharePct: Double,
    val avgElo: Double,
    val eraScore: Double,
    val isGoldenEra: Boolean,
    val topTracks: List<TrackEloEntity>,
) {
    val roundedAvgElo: Int get() = avgElo.roundToInt()
    val roundedEraScore: Int get() = eraScore.roundToInt()
}

data class WeeklyActivityBucket(
    val weekStartMs: Long,
    val label: String,
    val comparisonsCount: Int,
    val playsCount: Int,
)

data class UpsetHighlight(
    val winnerTrack: TrackEloEntity,
    val loserTrack: TrackEloEntity,
    val winnerGain: Double,
    val upsetStrengthRatio: Double,
    val createdAt: Long,
)

data class ActivityAndUpsetStats(
    val totalLifetimeComparisons: Int = 0,
    val totalSessionsCompleted: Int = 0,
    val totalPlaysLogged: Int = 0,
    val upsetRatePct: Double? = null,
    val upsetCount: Int = 0,
    val decisiveMatchesEvaluated: Int = 0,
    val tieRatePct: Double? = null,
    val avgRatingDeviation: Double = 0.0,
    val settledTracksCount: Int = 0,
    val provisionalTracksCount: Int = 0,
    val currentStreakDays: Int = 0,
    val biggestUpset: UpsetHighlight? = null,
    val weeklyActivity: List<WeeklyActivityBucket> = emptyList(),
)

data class LibraryStatsSnapshot(
    val totalTracks: Int = 0,
    val rankedTracksCount: Int = 0,
    val taggedTracksCount: Int = 0,
    val creditsTaggedTracksCount: Int = 0,
    val creditsCheckedTracksCount: Int = 0,
    val releaseYearTracksCount: Int = 0,
    val meanElo: Double = 0.0,
    val medianElo: Double = 0.0,
    val topGenre: GenreStatsRow? = null,
    val topSongwriter: CreditStatsRow? = null,
    val goldenEra: EraStatsRow? = null,
    val genreRows: List<GenreStatsRow> = emptyList(),
    val songwriterRows: List<CreditStatsRow> = emptyList(),
    val behindTheScenesSongwriterRows: List<CreditStatsRow> = emptyList(),
    val producerRows: List<CreditStatsRow> = emptyList(),
    val behindTheScenesProducerRows: List<CreditStatsRow> = emptyList(),
    val allCreditRows: List<CreditStatsRow> = emptyList(),
    val behindTheScenesAllCreditRows: List<CreditStatsRow> = emptyList(),
    val histogramBuckets: List<EloHistogramBucket> = emptyList(),
    val tierCutoffs: List<Int> = emptyList(),
    val scatterPoints: List<QuadrantTrackPoint> = emptyList(),
    val scatterMedianElo: Double = 1400.0,
    val scatterMedianPlays: Double = 3.0,
    val hiddenGems: List<QuadrantTrackPoint> = emptyList(),
    val crownJewels: List<QuadrantTrackPoint> = emptyList(),
    val comfortLoops: List<QuadrantTrackPoint> = emptyList(),
    val deepCuts: List<QuadrantTrackPoint> = emptyList(),
    val hallOfFamePeaks: List<PeakTrackRecord> = emptyList(),
    val biggestFallers: List<PeakTrackRecord> = emptyList(),
    val biggestClimbers: List<PeakTrackRecord> = emptyList(),
    val moversByWindow: Map<MoverTimeWindow, WindowedMovers> = emptyMap(),
    val eraRows: List<EraStatsRow> = emptyList(),
    val activityStats: ActivityAndUpsetStats = ActivityAndUpsetStats(),
)

/**
 * Pure, deterministic analytics engine powering the Stats tab.
 * All aggregations run off the main thread from local Room data and work 100% offline.
 */
object StatsAnalyticsEngine {
    const val GENRE_PRIOR_WEIGHT = 8.0
    const val GENRE_PRIOR_ELO = 1300.0
    const val GENRE_DEPTH_K = 95.0
    const val GENRE_DEPTH_SCALE = 8.0

    const val ERA_PRIOR_WEIGHT = 6.0
    const val ERA_PRIOR_ELO = 1300.0
    const val ERA_DEPTH_K = 70.0
    const val ERA_DEPTH_SCALE = 10.0

    const val CREDIT_PRIOR_WEIGHT = 4.0
    const val CREDIT_PRIOR_ELO = 1320.0
    const val CREDIT_DEPTH_K = 85.0
    const val CREDIT_DEPTH_SCALE = 5.0

    const val CALIBRATION_MATCHES_SKIPPED = 5
    const val MIN_MOVER_DELTA_ELO = 8.0

    private const val PLACEMENT_SESSION_BINARY = "__binary_search_placement__"
    private const val PLACEMENT_SESSION_DRAG = "__drag_reorder__"
    private const val DAY_MS = 86_400_000L
    private const val WEEK_MS = 7L * DAY_MS

    fun computeCreditScore(
        songCount: Int,
        avgElo: Double,
    ): Triple<Double, Double, Double> {
        if (songCount <= 0) return Triple(EntityScoreCalculator.BASELINE_ELO, EntityScoreCalculator.BASELINE_ELO, 0.0)
        val k = songCount.toDouble()
        val smoothedAvg = (avgElo * k + CREDIT_PRIOR_WEIGHT * CREDIT_PRIOR_ELO) / (k + CREDIT_PRIOR_WEIGHT)
        val qualityFactor = ((smoothedAvg - EntityScoreCalculator.BASELINE_ELO) / 600.0).coerceIn(0.25, 1.15)
        val depthBonus = (CREDIT_DEPTH_K * ln(1.0 + k / CREDIT_DEPTH_SCALE)) * qualityFactor
        val score = (smoothedAvg + depthBonus).coerceIn(
            EntityScoreCalculator.MIN_SCORE_ELO,
            EntityScoreCalculator.ARTIST_MAX_SCORE_ELO,
        )
        return Triple(score, smoothedAvg, depthBonus)
    }

    fun computeGenreScore(
        songCount: Int,
        avgElo: Double,
    ): Triple<Double, Double, Double> {
        if (songCount <= 0) return Triple(EntityScoreCalculator.BASELINE_ELO, EntityScoreCalculator.BASELINE_ELO, 0.0)
        val k = songCount.toDouble()
        val smoothedAvg = (avgElo * k + GENRE_PRIOR_WEIGHT * GENRE_PRIOR_ELO) / (k + GENRE_PRIOR_WEIGHT)
        val qualityFactor = ((smoothedAvg - EntityScoreCalculator.BASELINE_ELO) / 600.0).coerceIn(0.25, 1.15)
        val depthBonus = (GENRE_DEPTH_K * ln(1.0 + k / GENRE_DEPTH_SCALE)) * qualityFactor
        val score = (smoothedAvg + depthBonus).coerceIn(
            EntityScoreCalculator.MIN_SCORE_ELO,
            EntityScoreCalculator.ARTIST_MAX_SCORE_ELO,
        )
        return Triple(score, smoothedAvg, depthBonus)
    }

    fun computeEraScore(songCount: Int, avgElo: Double): Double {
        if (songCount <= 0) return EntityScoreCalculator.BASELINE_ELO
        val k = songCount.toDouble()
        val smoothedAvg = (avgElo * k + ERA_PRIOR_WEIGHT * ERA_PRIOR_ELO) / (k + ERA_PRIOR_WEIGHT)
        val qualityFactor = ((smoothedAvg - EntityScoreCalculator.BASELINE_ELO) / 600.0).coerceIn(0.25, 1.15)
        val depthBonus = (ERA_DEPTH_K * ln(1.0 + k / ERA_DEPTH_SCALE)) * qualityFactor
        return (smoothedAvg + depthBonus).coerceIn(
            EntityScoreCalculator.MIN_SCORE_ELO,
            EntityScoreCalculator.ARTIST_MAX_SCORE_ELO,
        )
    }

    fun computeSnapshot(
        tracks: List<TrackEloEntity>,
        playEvents: List<PlayEventEntity>,
        comparisonLogs: List<ComparisonLogEntity>,
        sessions: List<RankingSessionEntity>,
        phase3Config: Phase3TuningConfig,
        tierCount: Int,
        isSinglePlaylistMode: Boolean,
        prunedSongComparisonsCount: Int = 0,
        nowMs: Long = System.currentTimeMillis(),
    ): LibraryStatsSnapshot {
        if (tracks.isEmpty()) return LibraryStatsSnapshot()

        val sortedTracks = tracks.sortedWith(
            compareByDescending<TrackEloEntity> { it.elo }
                .thenBy { it.tier1Position ?: Int.MAX_VALUE }
                .thenBy { it.title.lowercase(Locale.US) },
        )
        val rankById = HashMap<String, Int>(sortedTracks.size)
        val trackById = HashMap<String, TrackEloEntity>(sortedTracks.size)
        sortedTracks.forEachIndexed { idx, track ->
            rankById[track.trackId] = idx + 1
            trackById[track.trackId] = track
        }

        val elosAsc = sortedTracks.map { it.elo }.reversed()
        val meanElo = elosAsc.average()
        val medianElo = medianOfSorted(elosAsc)
        val rankedTracksCount = sortedTracks.count { it.matchCount > 0 }
        val taggedTracksCount = sortedTracks.count { it.parsedGenres().isNotEmpty() }
        val creditsTaggedTracksCount = sortedTracks.count { it.parsedAllCredits().isNotEmpty() }
        val creditsCheckedTracksCount = sortedTracks.count { it.creditsEnrichedAt != null }
        val releaseYearTracksCount = sortedTracks.count { it.releaseYear != null }

        // 1. Genre & Songwriter/Producer Leaderboards
        val genreRows = buildGenreRows(sortedTracks)
        val topGenre = genreRows.firstOrNull()
        val songwriterRows = buildCreditRows(sortedTracks, CreditRoleFilter.SONGWRITERS, behindTheScenesOnly = false)
        val btsSongwriterRows = buildCreditRows(sortedTracks, CreditRoleFilter.SONGWRITERS, behindTheScenesOnly = true)
        val producerRows = buildCreditRows(sortedTracks, CreditRoleFilter.PRODUCERS, behindTheScenesOnly = false)
        val btsProducerRows = buildCreditRows(sortedTracks, CreditRoleFilter.PRODUCERS, behindTheScenesOnly = true)
        val allCreditRows = buildCreditRows(sortedTracks, CreditRoleFilter.ALL_CREDITS, behindTheScenesOnly = false)
        val btsAllCreditRows = buildCreditRows(sortedTracks, CreditRoleFilter.ALL_CREDITS, behindTheScenesOnly = true)
        val topSongwriter = btsSongwriterRows.firstOrNull() ?: songwriterRows.firstOrNull()

        // 2. Elo Distribution Histogram
        val histogramBuckets = buildEloHistogram(sortedTracks)
        val tierCutoffs = if (isSinglePlaylistMode) {
            emptyList()
        } else {
            buildList {
                if (tierCount >= 2) add(phase3Config.tier1Boundary.roundToInt())
                if (tierCount >= 3) add(phase3Config.tier2Boundary.roundToInt())
                if (tierCount >= 4) add(phase3Config.tier3Boundary.roundToInt())
            }
        }

        // 3. Hidden Gems vs Overplayed Quadrant Analysis
        val playCountByTrack = HashMap<String, Int>(sortedTracks.size)
        for (event in playEvents) {
            playCountByTrack[event.trackId] = (playCountByTrack[event.trackId] ?: 0) + 1
        }
        val effectivePlaysByTrack = sortedTracks.associate { track ->
            val logged = playCountByTrack[track.trackId] ?: 0
            track.trackId to maxOf(track.playCount, logged)
        }
        val nonZeroPlays = effectivePlaysByTrack.values.filter { it > 0 }.sorted().map { it.toDouble() }
        val medianPlays = if (nonZeroPlays.isNotEmpty()) {
            medianOfSorted(nonZeroPlays).coerceAtLeast(2.0)
        } else {
            3.0
        }

        val scatterPoints = sortedTracks.map { track ->
            val plays = effectivePlaysByTrack[track.trackId] ?: 0
            val highElo = track.elo >= medianElo
            val highPlays = plays >= medianPlays
            val quadrant = when {
                highElo && highPlays -> TasteQuadrant.CROWN_JEWELS
                highElo && !highPlays -> TasteQuadrant.HIDDEN_GEMS
                !highElo && highPlays -> TasteQuadrant.COMFORT_LOOPS
                else -> TasteQuadrant.DEEP_CUTS
            }
            QuadrantTrackPoint(
                track = track,
                globalRank = rankById.getValue(track.trackId),
                playCount = plays,
                elo = track.elo,
                quadrant = quadrant,
            )
        }

        val hiddenGems = scatterPoints
            .filter { it.quadrant == TasteQuadrant.HIDDEN_GEMS }
            .sortedWith(
                compareByDescending<QuadrantTrackPoint> { it.elo - (it.playCount * 12.0) }
                    .thenBy { it.playCount },
            )
            .take(15)
        val crownJewels = scatterPoints
            .filter { it.quadrant == TasteQuadrant.CROWN_JEWELS }
            .sortedByDescending { it.elo + (ln(1.0 + it.playCount) * 28.0) }
            .take(15)
        val comfortLoops = scatterPoints
            .filter { it.quadrant == TasteQuadrant.COMFORT_LOOPS }
            .sortedByDescending { it.playCount * 10.0 + (medianElo - it.elo) }
            .take(15)
        val deepCuts = scatterPoints
            .filter { it.quadrant == TasteQuadrant.DEEP_CUTS }
            .sortedBy { it.elo }
            .take(15)

        // 4. All-Time Peaks, Fallers & Climbers
        val peakRecords = sortedTracks.map { track ->
            val peak = track.effectivePeakElo
            val drop = (peak - track.elo).coerceAtLeast(0.0)
            val history = TrackPeakTracker.parseHistory(track.eloHistorySerialized)
            val baseline = history.firstOrNull()?.elo ?: track.baseElo
            val gain = track.elo - baseline
            PeakTrackRecord(
                track = track,
                currentRank = rankById.getValue(track.trackId),
                peakElo = peak,
                peakEloAt = track.peakEloAt,
                peakRank = track.peakRank,
                peakRankAt = track.peakRankAt,
                dropFromPeakElo = drop,
                gainFromBaseElo = gain,
                isAtPeak = drop < 1.0 && track.matchCount > 0,
            )
        }
        val hallOfFame = peakRecords
            .sortedWith(compareByDescending<PeakTrackRecord> { it.peakElo }.thenBy { it.currentRank })
            .take(20)
        val biggestFallers = peakRecords
            .filter { it.dropFromPeakElo >= 10.0 }
            .sortedByDescending { it.dropFromPeakElo }
            .take(15)
        val biggestClimbers = peakRecords
            .filter { it.gainFromBaseElo >= 10.0 }
            .sortedByDescending { it.gainFromBaseElo }
            .take(15)

        val moversByWindow = buildWindowedMovers(
            sortedTracks = sortedTracks,
            rankById = rankById,
            comparisonLogs = comparisonLogs,
            nowMs = nowMs,
        )

        // 5. Release Decade / Era Breakdown
        val eraRows = buildEraRows(sortedTracks)
        val goldenEra = eraRows.firstOrNull { it.isGoldenEra }

        // 6. Activity Trends & Upset / Consistency Stats
        val activityStats = buildActivityAndUpsetStats(
            tracks = sortedTracks,
            trackById = trackById,
            playEvents = playEvents,
            comparisonLogs = comparisonLogs,
            sessions = sessions,
            prunedSongComparisonsCount = prunedSongComparisonsCount,
            nowMs = nowMs,
        )

        return LibraryStatsSnapshot(
            totalTracks = sortedTracks.size,
            rankedTracksCount = rankedTracksCount,
            taggedTracksCount = taggedTracksCount,
            creditsTaggedTracksCount = creditsTaggedTracksCount,
            creditsCheckedTracksCount = creditsCheckedTracksCount,
            releaseYearTracksCount = releaseYearTracksCount,
            meanElo = meanElo,
            medianElo = medianElo,
            topGenre = topGenre,
            topSongwriter = topSongwriter,
            goldenEra = goldenEra,
            genreRows = genreRows,
            songwriterRows = songwriterRows,
            behindTheScenesSongwriterRows = btsSongwriterRows,
            producerRows = producerRows,
            behindTheScenesProducerRows = btsProducerRows,
            allCreditRows = allCreditRows,
            behindTheScenesAllCreditRows = btsAllCreditRows,
            histogramBuckets = histogramBuckets,
            tierCutoffs = tierCutoffs,
            scatterPoints = scatterPoints,
            scatterMedianElo = medianElo,
            scatterMedianPlays = medianPlays,
            hiddenGems = hiddenGems,
            crownJewels = crownJewels,
            comfortLoops = comfortLoops,
            deepCuts = deepCuts,
            hallOfFamePeaks = hallOfFame,
            biggestFallers = biggestFallers,
            biggestClimbers = biggestClimbers,
            moversByWindow = moversByWindow,
            eraRows = eraRows,
            activityStats = activityStats,
        )
    }

    /**
     * Computes Rising & Falling movers over 30d, 90d, and All-Time from regular matchups ONLY,
     * excluding Binary Search placement jumps and each non-pre-calibrated song's initial
     * [CALIBRATION_MATCHES_SKIPPED] calibration matches so newly added songs calibrating from
     * seed baseline don't drown out genuine taste shifts.
     */
    private fun buildWindowedMovers(
        sortedTracks: List<TrackEloEntity>,
        rankById: Map<String, Int>,
        comparisonLogs: List<ComparisonLogEntity>,
        nowMs: Long,
    ): Map<MoverTimeWindow, WindowedMovers> {
        if (sortedTracks.isEmpty() || comparisonLogs.isEmpty()) {
            return MoverTimeWindow.entries.associateWith { WindowedMovers() }
        }

        val trackById = HashMap<String, TrackEloEntity>(sortedTracks.size)
        for (t in sortedTracks) trackById[t.trackId] = t

        val regularLogsByTrack = HashMap<String, MutableList<Pair<Long, Double>>>()
        val orderedLogs = comparisonLogs.sortedWith(compareBy<ComparisonLogEntity> { it.createdAt }.thenBy { it.id })
        for (log in orderedLogs) {
            // Skip Binary Search placement & legacy one-sided placement logs (initial positioning)
            if (log.sessionId == PLACEMENT_SESSION_BINARY) continue
            val isLegacyOneSided = log.sessionId == null && !log.isTie &&
                (log.winnerEloDelta == 0.0 || log.loserEloDelta == 0.0)
            if (isLegacyOneSided) continue

            if (log.winnerEloDelta != 0.0 && log.winnerTrackId in trackById) {
                regularLogsByTrack.getOrPut(log.winnerTrackId) { mutableListOf() }
                    .add(log.createdAt to log.winnerEloDelta)
            }
            if (log.loserEloDelta != 0.0 && log.loserTrackId in trackById) {
                regularLogsByTrack.getOrPut(log.loserTrackId) { mutableListOf() }
                    .add(log.createdAt to log.loserEloDelta)
            }
        }

        // Strip each non-Tier-1 track's initial calibration matches (accounting for any already-pruned earlier matches)
        val postCalibrationEventsByTrack = HashMap<String, List<Pair<Long, Double>>>()
        for ((trackId, events) in regularLogsByTrack) {
            val track = trackById[trackId] ?: continue
            val isPreCalibrated = track.tier1Position != null
            val postCalEvents = if (isPreCalibrated) {
                events
            } else {
                val priorPrunedMatches = (track.matchCount - events.size).coerceAtLeast(0)
                val skipRemaining = (CALIBRATION_MATCHES_SKIPPED - priorPrunedMatches).coerceAtLeast(0)
                if (skipRemaining >= events.size) emptyList() else events.drop(skipRemaining)
            }
            if (postCalEvents.isNotEmpty()) {
                postCalibrationEventsByTrack[trackId] = postCalEvents
            }
        }

        return MoverTimeWindow.entries.associateWith { window ->
            val cutoffMs = window.days?.let { nowMs - it.toLong() * DAY_MS } ?: Long.MIN_VALUE
            val risers = ArrayList<TrackMoverRecord>()
            val fallers = ArrayList<TrackMoverRecord>()

            for ((trackId, events) in postCalibrationEventsByTrack) {
                val track = trackById[trackId] ?: continue
                var netDelta = 0.0
                var matchCount = 0
                for ((ts, delta) in events) {
                    if (ts >= cutoffMs) {
                        netDelta += delta
                        matchCount++
                    }
                }
                if (matchCount == 0) continue
                if (netDelta >= MIN_MOVER_DELTA_ELO) {
                    risers.add(
                        TrackMoverRecord(
                            track = track,
                            currentRank = rankById.getValue(trackId),
                            netDeltaElo = netDelta,
                            startElo = track.elo - netDelta,
                            endElo = track.elo,
                            matchesInWindow = matchCount,
                            isAtPeak = (track.effectivePeakElo - track.elo) < 1.0,
                        ),
                    )
                } else if (netDelta <= -MIN_MOVER_DELTA_ELO) {
                    fallers.add(
                        TrackMoverRecord(
                            track = track,
                            currentRank = rankById.getValue(trackId),
                            netDeltaElo = netDelta,
                            startElo = track.elo - netDelta,
                            endElo = track.elo,
                            matchesInWindow = matchCount,
                            isAtPeak = false,
                        ),
                    )
                }
            }

            WindowedMovers(
                risers = risers.sortedByDescending { it.netDeltaElo }.take(15),
                fallers = fallers.sortedBy { it.netDeltaElo }.take(15),
            )
        }
    }

    private fun buildGenreRows(sortedTracks: List<TrackEloEntity>): List<GenreStatsRow> {
        val byGenre = LinkedHashMap<String, MutableList<TrackEloEntity>>()
        val canonicalDisplay = HashMap<String, String>()
        for (track in sortedTracks) {
            val genres = track.parsedGenres()
            val seenForTrack = HashSet<String>(genres.size)
            for (g in genres) {
                val key = g.lowercase(Locale.US)
                if (seenForTrack.add(key)) {
                    canonicalDisplay.putIfAbsent(key, g)
                    byGenre.getOrPut(key) { mutableListOf() }.add(track)
                }
            }
        }
        val totalTagged = sortedTracks.count { it.parsedGenres().isNotEmpty() }.coerceAtLeast(1)
        return byGenre.entries.map { (key, genreTracks) ->
            val avg = genreTracks.map { it.elo }.average()
            val (score, smoothed, bonus) = computeGenreScore(genreTracks.size, avg)
            val tierCounts = genreTracks.groupingBy { it.currentTier }.eachCount()
            val artistScores = HashMap<String, MutableList<Double>>()
            for (t in genreTracks) {
                val primary = FavoriteEntityNormalizer.extractCreditedArtists(t).firstOrNull() ?: t.artist
                artistScores.getOrPut(primary) { mutableListOf() }.add(t.elo)
            }
            val topArtists = artistScores.entries
                .sortedWith(compareByDescending<Map.Entry<String, MutableList<Double>>> { it.value.size }.thenByDescending { it.value.average() })
                .take(4)
                .map { it.key }
            GenreStatsRow(
                genreName = canonicalDisplay.getValue(key),
                genreScore = score,
                avgElo = avg,
                smoothedAvgElo = smoothed,
                depthBonus = bonus,
                songCount = genreTracks.size,
                librarySharePct = (genreTracks.size.toDouble() / totalTagged.toDouble()) * 100.0,
                tierCounts = tierCounts,
                topTracks = genreTracks,
                topArtists = topArtists,
            )
        }.sortedWith(compareByDescending<GenreStatsRow> { it.genreScore }.thenByDescending { it.songCount })
    }

    internal fun buildCreditRows(
        sortedTracks: List<TrackEloEntity>,
        roleFilter: CreditRoleFilter,
        behindTheScenesOnly: Boolean,
    ): List<CreditStatsRow> {
        data class PersonAcc(
            val displayName: String,
            val tracks: MutableList<TrackEloEntity> = mutableListOf(),
            val seenTrackIds: MutableSet<String> = HashSet(),
            var writtenCount: Int = 0,
            var producedCount: Int = 0,
        )

        val byPerson = LinkedHashMap<String, PersonAcc>()

        for (track in sortedTracks) {
            val writers = track.parsedSongwriters()
            val producers = track.parsedProducers()
            if (writers.isEmpty() && producers.isEmpty()) continue

            val performerKeys: Set<String> = if (behindTheScenesOnly) {
                FavoriteEntityNormalizer.extractCreditedArtists(track)
                    .mapTo(HashSet()) { SongwriterMetadataResolver.normalizeForMatch(it) }
                    .apply { add(SongwriterMetadataResolver.normalizeForMatch(track.artist)) }
            } else {
                emptySet()
            }

            fun matchesPerformer(personNorm: String): Boolean {
                if (!behindTheScenesOnly || personNorm.isBlank()) return false
                return performerKeys.any { perf ->
                    perf == personNorm ||
                        (personNorm.length >= 5 && perf.contains(personNorm)) ||
                        (perf.length >= 5 && personNorm.contains(perf))
                }
            }

            val includeWriters = roleFilter == CreditRoleFilter.SONGWRITERS || roleFilter == CreditRoleFilter.ALL_CREDITS
            val includeProducers = roleFilter == CreditRoleFilter.PRODUCERS || roleFilter == CreditRoleFilter.ALL_CREDITS

            val trackWritersNorm = HashSet<String>()
            if (includeWriters) {
                for (writer in writers) {
                    val key = SongwriterMetadataResolver.normalizeForMatch(writer)
                    if (key.isBlank() || matchesPerformer(key)) continue
                    if (trackWritersNorm.add(key)) {
                        val acc = byPerson.getOrPut(key) { PersonAcc(displayName = writer) }
                        if (acc.seenTrackIds.add(track.trackId)) {
                            acc.tracks.add(track)
                        }
                        acc.writtenCount++
                    }
                }
            }

            val trackProducersNorm = HashSet<String>()
            if (includeProducers) {
                for (producer in producers) {
                    val key = SongwriterMetadataResolver.normalizeForMatch(producer)
                    if (key.isBlank() || matchesPerformer(key)) continue
                    if (trackProducersNorm.add(key)) {
                        val acc = byPerson.getOrPut(key) { PersonAcc(displayName = producer) }
                        if (acc.seenTrackIds.add(track.trackId)) {
                            acc.tracks.add(track)
                        }
                        acc.producedCount++
                    }
                }
            }
        }

        return byPerson.values.map { acc ->
            val avg = acc.tracks.map { it.elo }.average()
            val (score, smoothed, bonus) = computeCreditScore(acc.tracks.size, avg)
            val artistScores = HashMap<String, MutableList<Double>>()
            val artistDisplay = HashMap<String, String>()
            for (t in acc.tracks) {
                val primary = FavoriteEntityNormalizer.extractCreditedArtists(t).firstOrNull() ?: t.artist
                val aKey = FavoriteEntityNormalizer.canonicalArtistKey(primary)
                artistDisplay.putIfAbsent(aKey, primary)
                artistScores.getOrPut(aKey) { mutableListOf() }.add(t.elo)
            }
            val topCollaborators = artistScores.entries
                .sortedWith(
                    compareByDescending<Map.Entry<String, MutableList<Double>>> { it.value.size }
                        .thenByDescending { it.value.average() },
                )
                .take(4)
                .map { artistDisplay.getValue(it.key) }

            CreditStatsRow(
                personName = acc.displayName,
                creditScore = score,
                avgElo = avg,
                smoothedAvgElo = smoothed,
                depthBonus = bonus,
                songCount = acc.tracks.size,
                writtenCount = acc.writtenCount,
                producedCount = acc.producedCount,
                distinctArtistCount = artistScores.size,
                collaboratorArtists = topCollaborators,
                topTracks = acc.tracks,
            )
        }.sortedWith(
            compareByDescending<CreditStatsRow> { it.creditScore }
                .thenByDescending { it.songCount }
                .thenBy { it.personName.lowercase(Locale.US) },
        )
    }

    private fun buildEloHistogram(sortedTracks: List<TrackEloEntity>): List<EloHistogramBucket> {
        if (sortedTracks.isEmpty()) return emptyList()
        val rawMin = sortedTracks.minOf { it.elo }
        val rawMax = sortedTracks.maxOf { it.elo }
        val binWidth = 50
        val startBin = ((rawMin / binWidth).toInt() * binWidth).coerceAtMost(1100)
        val endBin = (((rawMax / binWidth).toInt() + 1) * binWidth).coerceAtLeast(startBin + binWidth)

        val buckets = LinkedHashMap<Int, MutableList<TrackEloEntity>>()
        var b = startBin
        while (b < endBin) {
            buckets[b] = mutableListOf()
            b += binWidth
        }
        for (track in sortedTracks) {
            val idx = (((track.elo - startBin) / binWidth).toInt() * binWidth + startBin)
                .coerceIn(startBin, endBin - binWidth)
            buckets.getOrPut(idx) { mutableListOf() }.add(track)
        }

        // Trim empty outer tails so the chart fills horizontally cleanly
        val orderedKeys = buckets.keys.sorted()
        val firstNonEmpty = orderedKeys.indexOfFirst { buckets.getValue(it).isNotEmpty() }.coerceAtLeast(0)
        val lastNonEmpty = orderedKeys.indexOfLast { buckets.getValue(it).isNotEmpty() }.coerceAtLeast(firstNonEmpty)
        val trimmedKeys = orderedKeys.subList(firstNonEmpty, lastNonEmpty + 1)
        val total = sortedTracks.size.toDouble().coerceAtLeast(1.0)

        return trimmedKeys.map { minElo ->
            val list = buckets.getValue(minElo)
            val tierCounts = list.groupingBy { it.currentTier }.eachCount()
            val dominantTier = tierCounts.maxByOrNull { it.value }?.key ?: 2
            EloHistogramBucket(
                minElo = minElo,
                maxElo = minElo + binWidth,
                totalCount = list.size,
                sharePct = (list.size.toDouble() / total) * 100.0,
                dominantTier = dominantTier,
                tierCounts = tierCounts,
            )
        }
    }

    private fun buildEraRows(sortedTracks: List<TrackEloEntity>): List<EraStatsRow> {
        val withYear = sortedTracks.filter { it.releaseYear != null }
        if (withYear.isEmpty()) return emptyList()
        val grouped = withYear.groupBy { ((it.releaseYear!! / 10) * 10) }
        val total = withYear.size.toDouble()

        val rawRows = grouped.entries.map { (decade, list) ->
            val avg = list.map { it.elo }.average()
            val score = computeEraScore(list.size, avg)
            EraStatsRow(
                decadeStart = decade,
                label = "${decade}s",
                songCount = list.size,
                librarySharePct = (list.size.toDouble() / total) * 100.0,
                avgElo = avg,
                eraScore = score,
                isGoldenEra = false,
                topTracks = list,
            )
        }.sortedBy { it.decadeStart }

        val goldenCandidate = rawRows
            .filter { it.songCount >= 3 }
            .maxByOrNull { it.eraScore }
            ?: rawRows.maxByOrNull { it.eraScore }

        return rawRows.map { row ->
            row.copy(isGoldenEra = goldenCandidate != null && row.decadeStart == goldenCandidate.decadeStart)
        }
    }

    private fun buildActivityAndUpsetStats(
        tracks: List<TrackEloEntity>,
        trackById: Map<String, TrackEloEntity>,
        playEvents: List<PlayEventEntity>,
        comparisonLogs: List<ComparisonLogEntity>,
        sessions: List<RankingSessionEntity>,
        prunedSongComparisonsCount: Int,
        nowMs: Long,
    ): ActivityAndUpsetStats {
        val realLogs = comparisonLogs.filter { log ->
            log.sessionId != PLACEMENT_SESSION_BINARY && log.sessionId != PLACEMENT_SESSION_DRAG
        }
        val totalComparisons = comparisonLogs.size + prunedSongComparisonsCount.coerceAtLeast(0)
        val completedSessions = sessions.count { it.status == RankingSessionEntity.STATUS_COMPLETED }
        val totalPlays = maxOf(playEvents.size, tracks.sumOf { it.playCount })

        val tieCount = realLogs.count { it.isTie }
        val decisiveLogs = realLogs.filter { !it.isTie && it.kFactor > 0.5 && it.winnerEloDelta > 0.0 }
        val tieRatePct = if (realLogs.isNotEmpty()) (tieCount.toDouble() / realLogs.size.toDouble()) * 100.0 else null

        var upsetCount = 0
        var bestUpsetLog: ComparisonLogEntity? = null
        var bestUpsetRatio = 0.0
        for (log in decisiveLogs) {
            // In EloMath, dW = K * (1 - expectedWinner) * upsetMultiplier.
            // Whenever the lower-Elo underdog wins, expectedWinner < 0.5 so dW / K > 0.53.
            val ratio = log.winnerEloDelta / log.kFactor
            if (ratio >= 0.55) {
                upsetCount++
                if (ratio > bestUpsetRatio &&
                    log.winnerTrackId in trackById &&
                    log.loserTrackId in trackById
                ) {
                    bestUpsetRatio = ratio
                    bestUpsetLog = log
                }
            }
        }
        val upsetRatePct = if (decisiveLogs.isNotEmpty()) {
            (upsetCount.toDouble() / decisiveLogs.size.toDouble()) * 100.0
        } else {
            null
        }
        val biggestUpset = bestUpsetLog?.let { log ->
            val w = trackById[log.winnerTrackId]
            val l = trackById[log.loserTrackId]
            if (w != null && l != null) {
                UpsetHighlight(
                    winnerTrack = w,
                    loserTrack = l,
                    winnerGain = log.winnerEloDelta,
                    upsetStrengthRatio = bestUpsetRatio,
                    createdAt = log.createdAt,
                )
            } else {
                null
            }
        }

        val avgRd = tracks.map { it.ratingDeviation }.average()
        val settledCount = tracks.count { it.ratingDeviation <= 85.0 }
        val provisionalCount = tracks.count { it.ratingDeviation >= 160.0 }

        // Weekly buckets (last 8 weeks)
        val numWeeks = 8
        val endCal = Calendar.getInstance().apply {
            timeInMillis = nowMs
            set(Calendar.HOUR_OF_DAY, 23)
            set(Calendar.MINUTE, 59)
            set(Calendar.SECOND, 59)
            set(Calendar.MILLISECOND, 999)
        }
        val endWindowMs = endCal.timeInMillis
        val firstWeekStartMs = endWindowMs - (numWeeks.toLong() * WEEK_MS) + 1L
        val compPerWeek = IntArray(numWeeks)
        val playsPerWeek = IntArray(numWeeks)

        for (log in comparisonLogs) {
            if (log.createdAt in firstWeekStartMs..endWindowMs) {
                val idx = ((log.createdAt - firstWeekStartMs) / WEEK_MS).toInt().coerceIn(0, numWeeks - 1)
                compPerWeek[idx]++
            }
        }
        for (ev in playEvents) {
            if (ev.playedAt in firstWeekStartMs..endWindowMs) {
                val idx = ((ev.playedAt - firstWeekStartMs) / WEEK_MS).toInt().coerceIn(0, numWeeks - 1)
                playsPerWeek[idx]++
            }
        }
        val shortFmt = SimpleDateFormat("M/d", Locale.US)
        val weekly = (0 until numWeeks).map { i ->
            val start = firstWeekStartMs + (i.toLong() * WEEK_MS)
            WeeklyActivityBucket(
                weekStartMs = start,
                label = shortFmt.format(Date(start)),
                comparisonsCount = compPerWeek[i],
                playsCount = playsPerWeek[i],
            )
        }

        // Consecutive active ranking days streak
        val activeDayBuckets = comparisonLogs.mapTo(HashSet()) { it.createdAt / DAY_MS }
        val todayBucket = nowMs / DAY_MS
        var streak = 0
        var checkDay = if (todayBucket in activeDayBuckets) todayBucket else todayBucket - 1L
        while (checkDay in activeDayBuckets) {
            streak++
            checkDay--
        }

        return ActivityAndUpsetStats(
            totalLifetimeComparisons = totalComparisons,
            totalSessionsCompleted = completedSessions,
            totalPlaysLogged = totalPlays,
            upsetRatePct = upsetRatePct,
            upsetCount = upsetCount,
            decisiveMatchesEvaluated = decisiveLogs.size,
            tieRatePct = tieRatePct,
            avgRatingDeviation = avgRd,
            settledTracksCount = settledCount,
            provisionalTracksCount = provisionalCount,
            currentStreakDays = streak,
            biggestUpset = biggestUpset,
            weeklyActivity = weekly,
        )
    }

    private fun medianOfSorted(sorted: List<Double>): Double {
        if (sorted.isEmpty()) return 0.0
        val mid = sorted.size / 2
        return if (sorted.size % 2 == 1) sorted[mid] else (sorted[mid - 1] + sorted[mid]) / 2.0
    }
}
