package com.example.data.db

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase

@Database(
    entities = [
        TrackEloEntity::class,
        PlayEventEntity::class,
        RankingSessionEntity::class,
        ComparisonLogEntity::class,
    ],
    version = 1,
    exportSchema = false,
)
abstract class SpotifyRankerDatabase : RoomDatabase() {
    abstract fun rankerDao(): RankerDao

    companion object {
        private const val DB_NAME = "spotify_ranker.db"

        fun create(context: Context): SpotifyRankerDatabase =
            Room.databaseBuilder(
                context.applicationContext,
                SpotifyRankerDatabase::class.java,
                DB_NAME,
            ).build()
    }
}
