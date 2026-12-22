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
) {
    companion object {
        const val DEFAULT_RATING_DEVIATION = 200.0
        const val MIN_RATING_DEVIATION = 45.0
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
) {
    companion object {
        const val STATUS_PENDING = "PENDING"
        const val STATUS_COMPLETED = "COMPLETED"
        const val STATUS_DISMISSED = "DISMISSED"
    }
}

@JsonClass(generateAdapter = true)
@Entity(
    tableName = "comparison_log",
    indices = [
        Index(value = ["sessionId"]),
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
