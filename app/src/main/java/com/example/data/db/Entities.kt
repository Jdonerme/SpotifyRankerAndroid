package com.example.data.db

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey
import com.squareup.moshi.JsonClass

@JsonClass(generateAdapter = true)
@Entity(
    tableName = "track_elo",
    indices = [
        Index(value = ["currentTier"]),
        Index(value = ["elo"]),
    ],
)
data class TrackEloEntity(
    @PrimaryKey val trackId: String,
    val uri: String,
    val title: String,
    val artist: String,
    val albumArtUrl: String? = null,
    val albumName: String? = null,
    val albumArtist: String? = null,
    val albumId: String? = null,
    val albumTotalTracks: Int? = null,
    val isrc: String? = null,
    val albumType: String? = null,
    val durationMs: Long? = null,
    val resolvedAlbumId: String? = null,
    val resolvedAlbumName: String? = null,
    val resolvedAlbumArtist: String? = null,
    val resolvedAlbumTotalTracks: Int? = null,
    val resolvedAlbumArtUrl: String? = null,
    val albumUpgradeCheckedAt: Long? = null,
    val artistNamesSerialized: String? = null,
    val currentTier: Int,
    val tier1Position: Int? = null,
    val elo: Double,
    val ratingDeviation: Double = DEFAULT_RATING_DEVIATION,
    val baseElo: Double,
    val modifierDelta: Double = 0.0,
    val matchCount: Int = 0,
    val playCount: Int = 0,
    val lastPlayedAt: Long? = null,
    val updatedAt: Long,
    val genresSerialized: String? = null,
    val genresManualOverride: Boolean = false,
    val genreEnrichedAt: Long? = null,
    val releaseYear: Int? = null,
    val peakElo: Double? = null,
    val peakEloAt: Long? = null,
    val peakRank: Int? = null,
    val peakRankAt: Long? = null,
    val eloHistorySerialized: String? = null,
    val songwritersSerialized: String? = null,
    val producersSerialized: String? = null,
    val creditsEnrichedAt: Long? = null,
) {
    fun parsedGenres(): List<String> =
        genresSerialized
            ?.split('\n')
            ?.map { it.trim() }
            ?.filter { it.isNotEmpty() }
            ?.distinctBy { it.lowercase() }
            ?: emptyList()

    fun parsedSongwriters(): List<String> =
        songwritersSerialized
            ?.split('\n')
            ?.map { it.trim() }
            ?.filter { it.isNotEmpty() }
            ?.distinctBy { it.lowercase() }
            ?: emptyList()

    fun parsedProducers(): List<String> =
        producersSerialized
            ?.split('\n')
            ?.map { it.trim() }
            ?.filter { it.isNotEmpty() }
            ?.distinctBy { it.lowercase() }
            ?: emptyList()

    fun parsedAllCredits(): List<String> =
        (parsedSongwriters() + parsedProducers()).distinctBy { it.lowercase() }

    val effectivePeakElo: Double
        get() = maxOf(peakElo ?: elo, elo)

    companion object {
        const val DEFAULT_RATING_DEVIATION = 200.0
        const val MIN_RATING_DEVIATION = 45.0

        fun encodeGenres(genres: Iterable<String>): String? {
            val clean = genres
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .distinctBy { it.lowercase() }
                .take(8)
            return if (clean.isEmpty()) null else clean.joinToString("\n")
        }

        fun encodeCredits(names: Iterable<String>, maxCount: Int = 24): String? {
            val clean = names
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .distinctBy { it.lowercase() }
                .take(maxCount)
            return if (clean.isEmpty()) null else clean.joinToString("\n")
        }

        fun parseReleaseYear(rawDate: String?): Int? {
            val trimmed = rawDate?.trim().orEmpty()
            if (trimmed.length < 4) return null
            val year = trimmed.substring(0, 4).toIntOrNull() ?: return null
            return year.takeIf { it in 1900..2100 }
        }
    }
}

@JsonClass(generateAdapter = true)
@Entity(
    tableName = "play_event",
    indices = [
        Index(value = ["trackId"]),
        Index(value = ["playedAt"]),
        Index(value = ["sessionId"]),
        Index(value = ["trackId", "playedAt"]),
    ],
)
data class PlayEventEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    val trackId: String,
    val playedAt: Long,
    val sessionId: String? = null,
    val source: String = SOURCE_SPOTIFY_API,
    val isRanked: Boolean = false,
) {
    companion object {
        const val SOURCE_SPOTIFY_API = "SPOTIFY_API"
        const val SOURCE_SPOTIFY_BROADCAST = "SPOTIFY_BROADCAST"
        const val SOURCE_NOTIFICATION_LISTENER = "NOTIFICATION_LISTENER"
    }
}

@JsonClass(generateAdapter = true)
@Entity(
    tableName = "ranking_session",
    indices = [
        Index(value = ["status"]),
    ],
)
data class RankingSessionEntity(
    @PrimaryKey val sessionId: String,
    val startedAt: Long,
    val endedAt: Long,
    val status: String = STATUS_PENDING,
    val trackCount: Int = 0,
    val comparisonsDone: Int = 0,
    val orderedTrackIds: String? = null,
) {
    fun parsedOrderedTrackIds(): List<String> =
        orderedTrackIds
            ?.split('\n')
            ?.map { it.trim() }
            ?.filter { it.isNotEmpty() }
            ?.distinct()
            ?: emptyList()

    companion object {
        const val STATUS_PENDING = "PENDING"
        const val STATUS_COMPLETED = "COMPLETED"
        const val STATUS_DISMISSED = "DISMISSED"

        fun encodeOrderedTrackIds(trackIds: List<String>): String? {
            val clean = trackIds.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
            return if (clean.isEmpty()) null else clean.joinToString("\n")
        }
    }
}

@JsonClass(generateAdapter = true)
@Entity(
    tableName = "comparison_log",
    indices = [
        Index(value = ["sessionId"]),
        Index(value = ["winnerTrackId", "createdAt"]),
        Index(value = ["loserTrackId", "createdAt"]),
    ],
)
data class ComparisonLogEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    val sessionId: String? = null,
    val winnerTrackId: String,
    val loserTrackId: String,
    val isTie: Boolean = false,
    val winnerEloDelta: Double,
    val loserEloDelta: Double,
    val kFactor: Double,
    val createdAt: Long,
)

@JsonClass(generateAdapter = true)
@Entity(tableName = "playlist_snapshot")
data class PlaylistSnapshotEntity(
    @PrimaryKey val playlistId: String,
    val snapshotId: String,
    val playlistName: String? = null,
    val trackCount: Int,
    val cachedJson: String,
    val cachedAt: Long,
)

enum class FavoriteEntityType(val dbValue: String, val pluralLabel: String, val singularLabel: String) {
    ALBUM("ALBUM", "Albums", "Album"),
    ARTIST("ARTIST", "Artists", "Artist");

    companion object {
        fun fromDbValue(value: String): FavoriteEntityType =
            entries.firstOrNull { it.dbValue.equals(value, ignoreCase = true) } ?: ALBUM
    }
}

@JsonClass(generateAdapter = true)
@Entity(
    tableName = "favorite_entity_elo",
    indices = [
        Index(value = ["entityType", "elo"]),
        Index(value = ["entityType", "inPlaylist"]),
    ],
)
data class FavoriteEntityElo(
    @PrimaryKey val entityKey: String,
    val entityType: String,
    val displayName: String,
    val subtitle: String = "",
    val artworkUrl: String? = null,
    val inPlaylist: Boolean = false,
    val playlistPosition: Int? = null,
    val representativeTrackId: String? = null,
    val representativeTrackUri: String? = null,
    val representativeTrackTitle: String? = null,
    val elo: Double,
    val ratingDeviation: Double = DEFAULT_RATING_DEVIATION,
    val baseElo: Double,
    val matchCount: Int = 0,
    val rankedSongCount: Int = 0,
    val totalAlbumTracks: Int? = null,
    val avgSongElo: Double = 0.0,
    val updatedAt: Long,
) {
    val type: FavoriteEntityType
        get() = FavoriteEntityType.fromDbValue(entityType)

    companion object {
        const val DEFAULT_RATING_DEVIATION = 200.0
        const val CANDIDATE_RATING_DEVIATION = 220.0
        const val MIN_RATING_DEVIATION = 45.0
    }
}

@JsonClass(generateAdapter = true)
@Entity(
    tableName = "entity_comparison_log",
    indices = [
        Index(value = ["entityType", "createdAt"]),
    ],
)
data class EntityComparisonLogEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    val entityType: String,
    val winnerEntityKey: String,
    val loserEntityKey: String,
    val isTie: Boolean = false,
    val winnerEloDelta: Double,
    val loserEloDelta: Double,
    val kFactor: Double,
    val createdAt: Long,
)

@JsonClass(generateAdapter = true)
@Entity(
    tableName = "calibration_matchup_snapshot",
    indices = [
        Index(value = ["domain", "createdAt"]),
        Index(value = ["domain", "linkedLogId"]),
    ],
)
data class CalibrationMatchupSnapshotEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    val domain: String,
    val interactionMode: String,
    val linkedLogId: Long? = null,
    val entityAKey: String,
    val entityBKey: String,
    val entityALabel: String,
    val entityBLabel: String,
    val outcome: String,
    val scoreA: Double? = null,
    val scoreB: Double? = null,
    val eloA: Double,
    val eloB: Double,
    val predictedWinProbByScore: Double? = null,
    val predictedWinProbByElo: Double,
    val kFactor: Double,
    val eloDeltaA: Double,
    val eloDeltaB: Double,
    val decisionLatencyMs: Long? = null,
    val formulaVersion: String,
    val featureSchemaVersion: Int = CURRENT_FEATURE_SCHEMA_VERSION,
    val sideAFeaturesJson: String,
    val sideBFeaturesJson: String,
    val createdAt: Long,
) {
    companion object {
        const val DOMAIN_ARTIST = "ARTIST"
        const val DOMAIN_ALBUM = "ALBUM"
        const val DOMAIN_SONG = "SONG"

        const val MODE_QUICK_COMPARE = "QUICK_COMPARE"
        const val MODE_BINARY_SEARCH = "BINARY_SEARCH"
        const val MODE_SESSION_RANK = "SESSION_RANK"
        const val MODE_DRAG_REORDER = "DRAG_REORDER"

        const val OUTCOME_A_WIN = "A_WIN"
        const val OUTCOME_B_WIN = "B_WIN"
        const val OUTCOME_TIE = "TIE"

        const val CURRENT_FEATURE_SCHEMA_VERSION = 1
        const val CURRENT_FORMULA_VERSION = "artist_v2|album_v2|elo_v3"
    }
}

@JsonClass(generateAdapter = true)
@Entity(
    tableName = "calibration_convergence_snapshot",
    indices = [
        Index(value = ["createdAt"]),
    ],
)
data class CalibrationConvergenceSnapshotEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    val createdAt: Long,
    val triggerReason: String,
    val formulaVersion: String,
    val totalTracks: Int,
    val calibratedTracksPct: Double,
    val medianSongRd: Double,
    val tier1MedianRd: Double? = null,
    val medianAlbumRd: Double? = null,
    val medianArtistRd: Double? = null,
    val meanAbsSongDeltaLast25: Double? = null,
    val upsetRateLast50: Double? = null,
    val top50RankChurnSincePrev: Int? = null,
    val artistScoreVsEloSpearman: Double? = null,
    val albumScoreVsEloSpearman: Double? = null,
    val totalSongComparisons: Int,
    val totalAlbumComparisons: Int,
    val totalArtistComparisons: Int,
    val top50TrackIdsJson: String,
    val bottleneckJson: String,
) {
    companion object {
        const val TRIGGER_PERIODIC_25 = "PERIODIC_25"
        const val TRIGGER_DAILY_24H = "DAILY_24H"
        const val TRIGGER_MANUAL_EXPORT = "MANUAL_EXPORT"
    }
}

