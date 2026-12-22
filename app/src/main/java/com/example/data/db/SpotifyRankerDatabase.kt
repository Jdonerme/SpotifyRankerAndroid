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
    ],
    version = 2,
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

        fun create(context: Context): SpotifyRankerDatabase =
            Room.databaseBuilder(
                context.applicationContext,
                SpotifyRankerDatabase::class.java,
                DB_NAME,
            )
                .addMigrations(MIGRATION_1_2)
                .build()
    }
}
