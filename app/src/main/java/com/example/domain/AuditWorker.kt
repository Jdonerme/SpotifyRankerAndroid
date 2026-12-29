package com.example.domain

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.example.SpotifyRankerApp
import com.example.data.api.SpotifyApiClient
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException

/**
 * Foreground `dataSync` WorkManager worker so playlist audits keep DNS/network access alive
 * even if the screen locks or the user switches apps, automatically retrying transient network
 * interruptions and writing completed or partial snapshots directly to AuditResultStore.
 */
class AuditWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {

    override suspend fun getForegroundInfo(): ForegroundInfo =
        SyncForegroundHelper.buildForegroundInfo(
            context = applicationContext,
            notificationId = SyncForegroundHelper.AUDIT_NOTIFICATION_ID,
            title = "Auditing Spotify Playlists",
            contentText = "Preparing playlist audit…",
        )

    override suspend fun doWork(): Result {
        val container = (applicationContext as SpotifyRankerApp).container
        val settings = container.settingsStore.current()

        // Promote to a foreground dataSync service so Android does not sever DNS/network
        // when the user switches apps or locks the screen.
        runCatching {
            setForeground(getForegroundInfo())
        }

        val accessToken = if (!settings.mockDevModeEnabled && container.authManager.authState.value.isConnected) {
            try {
                container.authManager.getValidAccessToken(settings.clientId)
            } catch (err: CancellationException) {
                throw err
            } catch (err: Exception) {
                if (SpotifyApiClient.isTransientNetworkError(err) && runAttemptCount < MAX_WORK_RETRIES) {
                    setProgress(
                        workDataOf(
                            KEY_LABEL to "Waiting for network to reconnect…",
                            KEY_RATE_NOTE to "Connection interrupted — retrying automatically",
                        ),
                    )
                    return Result.retry()
                }
                val msg = err.message ?: "Unable to refresh Spotify session."
                val existingResult = container.auditResultStore.snapshot.value.result
                val errorToPersist = msg.takeUnless {
                    container.spotifyApiStatusTracker.matchesActiveIssueMessage(it)
                }
                container.auditResultStore.save(result = existingResult, error = errorToPersist)
                return Result.failure(workDataOf(KEY_ERROR to msg))
            }
        } else {
            null
        }

        val outcome = container.playlistAuditor.runAudit(
            accessToken = accessToken,
            config = settings.playlistConfig,
            tierCount = settings.tierCount,
            cacheModeEnabled = settings.cacheModeEnabled,
            mockDevModeEnabled = settings.mockDevModeEnabled,
            skipLikedSongsAudit = settings.skipLikedSongsAudit,
            auditTiersOnly = settings.auditTiersOnly,
            protectedPlaylistIds = container.stagedAuditCommitStore.protectedPlaylistIds(),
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
                val detail = buildString {
                    append(progress.currentLabel.ifBlank { "Fetching playlists…" })
                    if (progress.currentTracks > 0) {
                        append(" · ${progress.currentTracks} tracks")
                    }
                    if (!progress.rateLimitNote.isNullOrBlank()) {
                        append(" (${progress.rateLimitNote})")
                    }
                }
                runCatching {
                    setForeground(
                        SyncForegroundHelper.buildForegroundInfo(
                            context = applicationContext,
                            notificationId = SyncForegroundHelper.AUDIT_NOTIFICATION_ID,
                            title = "Auditing Spotify Playlists (${progress.completedPlaylists}/${progress.totalPlaylists})",
                            contentText = detail,
                            progressCurrent = progress.completedPlaylists,
                            progressMax = progress.totalPlaylists,
                        ),
                    )
                }
            },
        )

        if (outcome.isTransientNetworkFailure && runAttemptCount < MAX_WORK_RETRIES) {
            // Preserve any completed playlist snapshots (already saved in snapshotCache)
            // and let WorkManager automatically resume once connectivity stabilizes.
            setProgress(
                workDataOf(
                    KEY_LABEL to "Connection interrupted — resuming automatically…",
                    KEY_RATE_NOTE to "Waiting for network (retry ${runAttemptCount + 1}/$MAX_WORK_RETRIES)",
                ),
            )
            return Result.retry()
        }

        val existingResult = container.auditResultStore.snapshot.value.result
        val errorToPersist = outcome.errorMessage?.takeUnless {
            container.spotifyApiStatusTracker.matchesActiveIssueMessage(it)
        }
        container.auditResultStore.save(
            result = outcome.result ?: existingResult,
            error = errorToPersist,
        )

        return if (outcome.errorMessage != null && outcome.result == null) {
            Result.failure(workDataOf(KEY_ERROR to outcome.errorMessage))
        } else {
            Result.success()
        }
    }

    companion object {
        const val UNIQUE_WORK_NAME = "spotify_ranker_playlist_audit"
        private const val MAX_WORK_RETRIES = 3

        const val KEY_LABEL = "progress_label"
        const val KEY_PAGE = "progress_page"
        const val KEY_TRACKS = "progress_tracks"
        const val KEY_COMPLETED = "progress_completed"
        const val KEY_TOTAL = "progress_total"
        const val KEY_RATE_NOTE = "progress_rate_note"
        const val KEY_ERROR = "error_message"

        fun enqueue(context: Context, allowOffline: Boolean) {
            val requestBuilder = OneTimeWorkRequestBuilder<AuditWorker>()
                .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 10, TimeUnit.SECONDS)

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
