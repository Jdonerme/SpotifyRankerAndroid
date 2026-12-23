package com.example.domain

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.example.SpotifyRankerApp

/**
 * WorkManager background worker so playlist audits finish reliably even if the screen locks
 * or the user switches apps, writing completed or partial snapshots directly to AuditResultStore.
 */
class AuditWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val container = (applicationContext as SpotifyRankerApp).container
        val settings = container.settingsStore.current()

        val accessToken = if (!settings.mockDevModeEnabled && container.authManager.authState.value.isConnected) {
            runCatching { container.authManager.getValidAccessToken(settings.clientId) }.getOrNull()
        } else {
            null
        }

        val outcome = container.playlistAuditor.runAudit(
            accessToken = accessToken,
            config = settings.playlistConfig,
            tierCount = settings.tierCount,
            cacheModeEnabled = settings.cacheModeEnabled,
            mockDevModeEnabled = settings.mockDevModeEnabled,
            onProgress = { progress ->
                setProgress(
                    workDataOf(
                        KEY_LABEL to progress.currentLabel,
                        KEY_PAGE to progress.currentPage,
                        KEY_TRACKS to progress.currentTracks,
                        KEY_COMPLETED to progress.completedPlaylists,
                        KEY_TOTAL to progress.totalPlaylists,
                        KEY_RATE_NOTE to progress.rateLimitNote,
                    ),
                )
            },
        )

        container.auditResultStore.save(
            result = outcome.result,
            error = outcome.errorMessage,
        )

        return if (outcome.errorMessage != null && outcome.result == null) {
            Result.failure(workDataOf(KEY_ERROR to outcome.errorMessage))
        } else {
            Result.success()
        }
    }

    companion object {
        const val UNIQUE_WORK_NAME = "spotify_ranker_playlist_audit"

        const val KEY_LABEL = "progress_label"
        const val KEY_PAGE = "progress_page"
        const val KEY_TRACKS = "progress_tracks"
        const val KEY_COMPLETED = "progress_completed"
        const val KEY_TOTAL = "progress_total"
        const val KEY_RATE_NOTE = "progress_rate_note"
        const val KEY_ERROR = "error_message"

        fun enqueue(context: Context, allowOffline: Boolean) {
            val requestBuilder = OneTimeWorkRequestBuilder<AuditWorker>()
            // Only require live network when both Developer Cache Mode and Offline Mock Dev Mode are OFF
            if (!allowOffline) {
                requestBuilder.setConstraints(
                    Constraints.Builder()
                        .setRequiredNetworkType(NetworkType.CONNECTED)
                        .build(),
                )
            }
            WorkManager.getInstance(context).enqueueUniqueWork(
                UNIQUE_WORK_NAME,
                ExistingWorkPolicy.KEEP,
                requestBuilder.build(),
            )
        }
    }
}
