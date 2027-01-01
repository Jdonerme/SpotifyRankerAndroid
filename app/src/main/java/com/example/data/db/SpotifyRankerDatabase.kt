package com.example.data.db

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Database(
    entities = [
        TrackEloEntity::class,
        PlayEventEntity::class,
        RankingSessionEntity::class,
        ComparisonLogEntity::class,
        PlaylistSnapshotEntity::class,
        FavoriteEntityElo::class,
        EntityComparisonLogEntity::class,
        CalibrationMatchupSnapshotEntity::class,
        CalibrationConvergenceSnapshotEntity::class,
    ],
    version = 11,
    exportSchema = false,
)
abstract class SpotifyRankerDatabase : RoomDatabase() {
    abstract fun rankerDao(): RankerDao

    companion object {
        private const val DB_NAME = "spotify_ranker.db"

        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "ALTER TABLE track_elo ADD COLUMN ratingDeviation REAL NOT NULL DEFAULT 200.0",
                )
                db.execSQL(
                    "ALTER TABLE comparison_log ADD COLUMN isTie INTEGER NOT NULL DEFAULT 0",
                )
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `playlist_snapshot` (
                        `playlistId` TEXT NOT NULL,
                        `snapshotId` TEXT NOT NULL,
                        `playlistName` TEXT,
                        `trackCount` INTEGER NOT NULL,
                        `cachedJson` TEXT NOT NULL,
                        `cachedAt` INTEGER NOT NULL,
                        PRIMARY KEY(`playlistId`)
                    )
                    """.trimIndent(),
                )
            }
        }

        val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE track_elo ADD COLUMN albumName TEXT")
                db.execSQL("ALTER TABLE track_elo ADD COLUMN albumArtist TEXT")
                db.execSQL("ALTER TABLE track_elo ADD COLUMN artistNamesSerialized TEXT")

                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `favorite_entity_elo` (
                        `entityKey` TEXT NOT NULL,
                        `entityType` TEXT NOT NULL,
                        `displayName` TEXT NOT NULL,
                        `subtitle` TEXT NOT NULL,
                        `artworkUrl` TEXT,
                        `inPlaylist` INTEGER NOT NULL,
                        `playlistPosition` INTEGER,
                        `representativeTrackId` TEXT,
                        `representativeTrackUri` TEXT,
                        `representativeTrackTitle` TEXT,
                        `elo` REAL NOT NULL,
                        `ratingDeviation` REAL NOT NULL,
                        `baseElo` REAL NOT NULL,
                        `matchCount` INTEGER NOT NULL,
                        `rankedSongCount` INTEGER NOT NULL,
                        `avgSongElo` REAL NOT NULL,
                        `updatedAt` INTEGER NOT NULL,
                        PRIMARY KEY(`entityKey`)
                    )
                    """.trimIndent(),
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_favorite_entity_elo_entityType_elo` ON `favorite_entity_elo` (`entityType`, `elo`)",
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_favorite_entity_elo_entityType_inPlaylist` ON `favorite_entity_elo` (`entityType`, `inPlaylist`)",
                )

                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `entity_comparison_log` (
                        `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        `entityType` TEXT NOT NULL,
                        `winnerEntityKey` TEXT NOT NULL,
                        `loserEntityKey` TEXT NOT NULL,
                        `isTie` INTEGER NOT NULL,
                        `winnerEloDelta` REAL NOT NULL,
                        `loserEloDelta` REAL NOT NULL,
                        `kFactor` REAL NOT NULL,
                        `createdAt` INTEGER NOT NULL
                    )
                    """.trimIndent(),
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_entity_comparison_log_entityType_createdAt` ON `entity_comparison_log` (`entityType`, `createdAt`)",
                )
            }
        }

        val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE track_elo ADD COLUMN albumId TEXT")
                db.execSQL("ALTER TABLE track_elo ADD COLUMN albumTotalTracks INTEGER")
                db.execSQL("ALTER TABLE favorite_entity_elo ADD COLUMN totalAlbumTracks INTEGER")
            }
        }

        val MIGRATION_4_5 = object : Migration(4, 5) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE track_elo ADD COLUMN isrc TEXT")
                db.execSQL("ALTER TABLE track_elo ADD COLUMN albumType TEXT")
                db.execSQL("ALTER TABLE track_elo ADD COLUMN durationMs INTEGER")
                db.execSQL("ALTER TABLE track_elo ADD COLUMN resolvedAlbumId TEXT")
                db.execSQL("ALTER TABLE track_elo ADD COLUMN resolvedAlbumName TEXT")
                db.execSQL("ALTER TABLE track_elo ADD COLUMN resolvedAlbumArtist TEXT")
                db.execSQL("ALTER TABLE track_elo ADD COLUMN resolvedAlbumTotalTracks INTEGER")
                db.execSQL("ALTER TABLE track_elo ADD COLUMN resolvedAlbumArtUrl TEXT")
            }
        }

        val MIGRATION_5_6 = object : Migration(5, 6) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_comparison_log_winnerTrackId_createdAt` ON `comparison_log` (`winnerTrackId`, `createdAt`)",
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_comparison_log_loserTrackId_createdAt` ON `comparison_log` (`loserTrackId`, `createdAt`)",
                )
            }
        }

        val MIGRATION_6_7 = object : Migration(6, 7) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE track_elo ADD COLUMN albumUpgradeCheckedAt INTEGER")
            }
        }

        val MIGRATION_7_8 = object : Migration(7, 8) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE ranking_session ADD COLUMN orderedTrackIds TEXT")
            }
        }

        val MIGRATION_8_9 = object : Migration(8, 9) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE track_elo ADD COLUMN genresSerialized TEXT")
                db.execSQL("ALTER TABLE track_elo ADD COLUMN genresManualOverride INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE track_elo ADD COLUMN genreEnrichedAt INTEGER")
                db.execSQL("ALTER TABLE track_elo ADD COLUMN releaseYear INTEGER")
                db.execSQL("ALTER TABLE track_elo ADD COLUMN peakElo REAL")
                db.execSQL("ALTER TABLE track_elo ADD COLUMN peakEloAt INTEGER")
                db.execSQL("ALTER TABLE track_elo ADD COLUMN peakRank INTEGER")
                db.execSQL("ALTER TABLE track_elo ADD COLUMN peakRankAt INTEGER")
                db.execSQL("ALTER TABLE track_elo ADD COLUMN eloHistorySerialized TEXT")
            }
        }

        val MIGRATION_9_10 = object : Migration(9, 10) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `calibration_matchup_snapshot` (
                        `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        `domain` TEXT NOT NULL,
                        `interactionMode` TEXT NOT NULL,
                        `linkedLogId` INTEGER,
                        `entityAKey` TEXT NOT NULL,
                        `entityBKey` TEXT NOT NULL,
                        `entityALabel` TEXT NOT NULL,
                        `entityBLabel` TEXT NOT NULL,
                        `outcome` TEXT NOT NULL,
                        `scoreA` REAL,
                        `scoreB` REAL,
                        `eloA` REAL NOT NULL,
                        `eloB` REAL NOT NULL,
                        `predictedWinProbByScore` REAL,
                        `predictedWinProbByElo` REAL NOT NULL,
                        `kFactor` REAL NOT NULL,
                        `eloDeltaA` REAL NOT NULL,
                        `eloDeltaB` REAL NOT NULL,
                        `decisionLatencyMs` INTEGER,
                        `formulaVersion` TEXT NOT NULL,
                        `featureSchemaVersion` INTEGER NOT NULL,
                        `sideAFeaturesJson` TEXT NOT NULL,
                        `sideBFeaturesJson` TEXT NOT NULL,
                        `createdAt` INTEGER NOT NULL
                    )
                    """.trimIndent(),
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_calibration_matchup_snapshot_domain_createdAt` ON `calibration_matchup_snapshot` (`domain`, `createdAt`)",
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_calibration_matchup_snapshot_domain_linkedLogId` ON `calibration_matchup_snapshot` (`domain`, `linkedLogId`)",
                )
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `calibration_convergence_snapshot` (
                        `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        `createdAt` INTEGER NOT NULL,
                        `triggerReason` TEXT NOT NULL,
                        `formulaVersion` TEXT NOT NULL,
                        `totalTracks` INTEGER NOT NULL,
                        `calibratedTracksPct` REAL NOT NULL,
                        `medianSongRd` REAL NOT NULL,
                        `tier1MedianRd` REAL,
                        `medianAlbumRd` REAL,
                        `medianArtistRd` REAL,
                        `meanAbsSongDeltaLast25` REAL,
                        `upsetRateLast50` REAL,
                        `top50RankChurnSincePrev` INTEGER,
                        `artistScoreVsEloSpearman` REAL,
                        `albumScoreVsEloSpearman` REAL,
                        `totalSongComparisons` INTEGER NOT NULL,
                        `totalAlbumComparisons` INTEGER NOT NULL,
                        `totalArtistComparisons` INTEGER NOT NULL,
                        `top50TrackIdsJson` TEXT NOT NULL,
                        `bottleneckJson` TEXT NOT NULL
                    )
                    """.trimIndent(),
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_calibration_convergence_snapshot_createdAt` ON `calibration_convergence_snapshot` (`createdAt`)",
                )
            }
        }

        val MIGRATION_10_11 = object : Migration(10, 11) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE track_elo ADD COLUMN songwritersSerialized TEXT")
                db.execSQL("ALTER TABLE track_elo ADD COLUMN producersSerialized TEXT")
                db.execSQL("ALTER TABLE track_elo ADD COLUMN creditsEnrichedAt INTEGER")
            }
        }

        fun create(context: Context): SpotifyRankerDatabase =
            Room.databaseBuilder(
                context.applicationContext,
                SpotifyRankerDatabase::class.java,
                DB_NAME,
            )
                .addMigrations(
                    MIGRATION_1_2,
                    MIGRATION_2_3,
                    MIGRATION_3_4,
                    MIGRATION_4_5,
                    MIGRATION_5_6,
                    MIGRATION_6_7,
                    MIGRATION_7_8,
                    MIGRATION_8_9,
                    MIGRATION_9_10,
                    MIGRATION_10_11,
                )
                .build()
    }
}
