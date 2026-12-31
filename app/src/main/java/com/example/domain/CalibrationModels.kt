package com.example.domain

import com.example.data.db.CalibrationConvergenceSnapshotEntity
import com.example.data.db.CalibrationMatchupSnapshotEntity
import com.example.data.store.Phase3TuningConfig
import com.squareup.moshi.JsonClass

/**
 * Intrinsic, point-in-time feature vector frozen for an Artist right before a comparison update.
 * Stored as versioned JSON so new candidate predictors can be added without Room schema migrations.
 */
@JsonClass(generateAdapter = true)
data class ArtistCalibrationFeatures(
    val artistScore: Double,
    val avgSongElo: Double,
    val smoothedAvgElo: Double? = null,
    val depthBonus: Double? = null,
    val rankedSongCount: Int,
    val top1SongElo: Double? = null,
    val top3AvgElo: Double? = null,
    val top5AvgElo: Double? = null,
    val top10AvgElo: Double? = null,
    val medianSongElo: Double? = null,
    val p25SongElo: Double? = null,
    val p75SongElo: Double? = null,
    val eloStdDev: Double? = null,
    val tier1Count: Int = 0,
    val tier2Count: Int = 0,
    val tier3Count: Int = 0,
    val tier4Count: Int = 0,
    val distinctAlbumCount: Int = 0,
    val peakSongEloAvg: Double? = null,
    val primaryGenres: List<String> = emptyList(),
    val meanSongRd: Double? = null,
    val calibratedSongRatio: Double? = null,
    val meanSongMatches: Double? = null,
    val totalPlayCount: Int = 0,
    val playsLast30d: Int = 0,
    val playsLast90d: Int = 0,
    val entityElo: Double,
    val entityRd: Double,
    val entityEffectiveRd: Double,
    val entityMatchCount: Int,
    val inPlaylist: Boolean,
    val recentNetForm: Int = 0,
    val eloDelta30d: Double = 0.0,
)

/**
 * Intrinsic, point-in-time feature vector frozen for an Album right before a comparison update.
 */
@JsonClass(generateAdapter = true)
data class AlbumCalibrationFeatures(
    val albumScore: Double,
    val avgSongElo: Double,
    val rankedSongCount: Int,
    val totalAlbumTracks: Int? = null,
    val presencePercent: Double? = null,
    val bonusTrackCount: Int = 0,
    val top1SongElo: Double? = null,
    val top3AvgElo: Double? = null,
    val medianSongElo: Double? = null,
    val minSongElo: Double? = null,
    val eloStdDev: Double? = null,
    val tier1Count: Int = 0,
    val tier2Count: Int = 0,
    val highEloShare: Double? = null,
    val peakSongEloAvg: Double? = null,
    val releaseYear: Int? = null,
    val meanSongRd: Double? = null,
    val calibratedSongRatio: Double? = null,
    val meanSongMatches: Double? = null,
    val totalPlayCount: Int = 0,
    val playsLast30d: Int = 0,
    val playsLast90d: Int = 0,
    val entityElo: Double,
    val entityRd: Double,
    val entityEffectiveRd: Double,
    val entityMatchCount: Int,
    val inPlaylist: Boolean,
    val recentNetForm: Int = 0,
    val eloDelta30d: Double = 0.0,
)

/**
 * Point-in-time feature vector frozen for a Song right before a comparison update.
 */
@JsonClass(generateAdapter = true)
data class SongCalibrationFeatures(
    val elo: Double,
    val baseElo: Double,
    val modifierDelta: Double,
    val ratingDeviation: Double,
    val effectiveRd: Double,
    val matchCount: Int,
    val currentTier: Int,
    val tier1Position: Int? = null,
    val peakElo: Double,
    val dropFromPeak: Double,
    val playCount: Int,
    val playsLast30d: Int = 0,
    val playsLast90d: Int = 0,
    val daysSinceLastPlayed: Double? = null,
    val daysSinceLastCompared: Double? = null,
    val recentWins: Int = 0,
    val recentLosses: Int = 0,
    val recentTies: Int = 0,
    val netForm: Int = 0,
    val appliedMomentumMultiplier: Double = 1.0,
    val appliedOpponentReliability: Double = 1.0,
    val releaseYear: Int? = null,
    val genres: List<String> = emptyList(),
)

@JsonClass(generateAdapter = true)
data class BottleneckEntry(
    val domain: String,
    val key: String,
    val label: String,
    val elo: Double,
    val rd: Double,
    val matchCount: Int,
    val netForm: Int,
    val rankPosition: Int,
    val neighborKey: String,
    val neighborLabel: String,
    val neighborElo: Double,
    val neighborRd: Double,
    val neighborNetForm: Int,
    val eloGapToNeighbor: Double,
)

@JsonClass(generateAdapter = true)
data class ConvergenceBottleneckPayload(
    val songs: List<BottleneckEntry> = emptyList(),
    val albums: List<BottleneckEntry> = emptyList(),
    val artists: List<BottleneckEntry> = emptyList(),
)

@JsonClass(generateAdapter = true)
data class LiveEntityCalibrationRow(
    val domain: String,
    val entityKey: String,
    val displayName: String,
    val subtitle: String,
    val inPlaylist: Boolean,
    val playlistPosition: Int? = null,
    val entityElo: Double,
    val entityRd: Double,
    val entityMatchCount: Int,
    val computedScore: Double,
    val artistFeatures: ArtistCalibrationFeatures? = null,
    val albumFeatures: AlbumCalibrationFeatures? = null,
)

@JsonClass(generateAdapter = true)
data class ActiveFormulaConstants(
    val artistPriorWeight: Double = EntityScoreCalculator.ARTIST_PRIOR_WEIGHT,
    val artistPriorElo: Double = EntityScoreCalculator.ARTIST_PRIOR_ELO,
    val artistDepthK: Double = EntityScoreCalculator.ARTIST_DEPTH_K,
    val artistDepthScale: Double = EntityScoreCalculator.ARTIST_DEPTH_SCALE,
    val albumEpFloorTracks: Int = EntityScoreCalculator.ALBUM_EP_FLOOR_TRACKS,
    val albumDeluxeCoreCapTracks: Int = EntityScoreCalculator.ALBUM_DELUXE_CORE_CAP_TRACKS,
    val momentumPerNetMatch: Double = TrackFormCalculator.MOMENTUM_PER_NET_MATCH,
    val maxMomentumMultiplier: Double = TrackFormCalculator.MAX_MOMENTUM_MULTIPLIER,
    val rdDriftC: Double = TrackFormCalculator.RD_DRIFT_C,
    val rdCalibratedDriftCap: Double = TrackFormCalculator.RD_CALIBRATED_DRIFT_CAP,
    val minOpponentReliability: Double = TrackFormCalculator.MIN_OPPONENT_RELIABILITY,
    val uncalibratedOpponentMatches: Int = TrackFormCalculator.UNCALIBRATED_OPPONENT_MATCHES,
)

@JsonClass(generateAdapter = true)
data class CalibrationManifest(
    val exportSchemaVersion: Int = CURRENT_EXPORT_SCHEMA_VERSION,
    val exportedAtMs: Long,
    val formulaVersion: String = CalibrationMatchupSnapshotEntity.CURRENT_FORMULA_VERSION,
    val featureSchemaVersion: Int = CalibrationMatchupSnapshotEntity.CURRENT_FEATURE_SCHEMA_VERSION,
    val totalLibraryTracks: Int,
    val artistMatchupCount: Int,
    val albumMatchupCount: Int,
    val songMatchupCount: Int,
    val convergenceSnapshotCount: Int,
    val liveEntityCount: Int,
    val activeFormulaConstants: ActiveFormulaConstants = ActiveFormulaConstants(),
    val phase3Config: Phase3TuningConfig = Phase3TuningConfig(),
) {
    companion object {
        const val CURRENT_EXPORT_SCHEMA_VERSION = 1
    }
}

@JsonClass(generateAdapter = true)
data class CalibrationExportBundle(
    val manifest: CalibrationManifest,
    val matchupSnapshots: List<CalibrationMatchupSnapshotEntity>,
    val convergenceSnapshots: List<CalibrationConvergenceSnapshotEntity>,
    val liveConvergenceSnapshot: CalibrationConvergenceSnapshotEntity,
    val liveEntityMatrix: List<LiveEntityCalibrationRow>,
)

data class CalibrationExportSummary(
    val artistMatchups: Int,
    val albumMatchups: Int,
    val songMatchups: Int,
    val convergenceSnapshots: Int,
    val liveEntityRows: Int,
    val compressedBytes: Long,
)
