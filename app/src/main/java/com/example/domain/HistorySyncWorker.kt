package com.example.domain

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.example.SpotifyRankerApp
import java.util.concurrent.TimeUnit

/**
 * Phase 2 Periodic WorkManager sync for Spotify `/recently-played` (every 45 minutes).
 * Mitigates Spotify's 50-track rolling history cap by polling regularly in the background
 * without waking up in Offline Mock Dev Mode or when signed out.
 */
class HistorySyncWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val app = applicationContext as? SpotifyRankerApp ?: return Result.failure()
        val container = app.container

        val settings = container.settingsStore.current()
        if (settings.mockDevModeEnabled) return Result.success()

        val auth = container.authManager.authState.value
        if (!auth.isConnected || !auth.hasRecentlyPlayedScope) return Result.success()

        val seededCount = container.rankerDao.getAllTracksOnce().size
        if (seededCount == 0) return Result.success()

        return try {
            val token = container.authManager.getValidAccessToken(settings.clientId)
            container.listeningHistorySyncer.syncRecentlyPlayed(
                accessToken = token,
                mockDevModeEnabled = false,
            )
            Result.success()
        } catch (_: Exception) {
            Result.retry()
        }
    }

    companion object {
        const val PERIODIC_WORK_NAME = "spotify_ranker_history_sync_periodic"

        fun schedulePeriodic(context: Context) {
            runCatching {
                val constraints = Constraints.Builder()
                    .setRequiredNetworkType(NetworkType.CONNECTED)
                    .build()

                val request = PeriodicWorkRequestBuilder<HistorySyncWorker>(45, TimeUnit.MINUTES)
                    .setConstraints(constraints)
                    .build()

                WorkManager.getInstance(context.applicationContext).enqueueUniquePeriodicWork(
                    PERIODIC_WORK_NAME,
                    ExistingPeriodicWorkPolicy.KEEP,
                    request,
                )
            }
        }
    }
}
