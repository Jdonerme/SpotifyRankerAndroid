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
import com.example.data.store.AppSettings
import java.util.concurrent.TimeUnit

/**
 * Configurable Periodic WorkManager sync for Spotify `/recently-played` (30m / 1h / 6h / 1d / Off).
 * Uses Android's battery-friendly WorkManager (compliant with Google Play Creator Program) to
 * mitigate Spotify's 50-track rolling history cap without waking up in Offline Mock Dev Mode
 * or when signed out.
 */
class HistorySyncWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val app = applicationContext as? SpotifyRankerApp ?: return Result.failure()
        val container = app.container

        val settings = container.settingsStore.current()
        if (settings.mockDevModeEnabled || settings.backgroundSyncMinutes <= 0) {
            return Result.success()
        }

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

        fun schedulePeriodic(
            context: Context,
            intervalMinutes: Int = AppSettings.DEFAULT_BACKGROUND_SYNC_MINUTES,
        ) {
            runCatching {
                val wm = WorkManager.getInstance(context.applicationContext)
                val normalized = AppSettings.normalizeBackgroundSyncMinutes(intervalMinutes)
                if (normalized <= 0) {
                    wm.cancelUniqueWork(PERIODIC_WORK_NAME)
                    return@runCatching
                }

                val safeMinutes = normalized.coerceAtLeast(15).toLong()
                val constraints = Constraints.Builder()
                    .setRequiredNetworkType(NetworkType.CONNECTED)
                    .build()

                val request = PeriodicWorkRequestBuilder<HistorySyncWorker>(safeMinutes, TimeUnit.MINUTES)
                    .setConstraints(constraints)
                    .build()

                wm.enqueueUniquePeriodicWork(
                    PERIODIC_WORK_NAME,
                    ExistingPeriodicWorkPolicy.UPDATE,
                    request,
                )
            }
        }
    }
}
