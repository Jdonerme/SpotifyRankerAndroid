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
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

sealed class LibrarySyncWorkerOutcome {
    abstract val eventId: Long

    data class DiffReady(
        override val eventId: Long,
        val diff: LibrarySyncDiff,
    ) : LibrarySyncWorkerOutcome()

    data class UpToDate(
        override val eventId: Long,
        val message: String,
    ) : LibrarySyncWorkerOutcome()

    data class Failed(
        override val eventId: Long,
        val message: String,
    ) : LibrarySyncWorkerOutcome()
}

/**
 * Application-scoped holder for completed Library Sync check outcomes so the review sheet
 * pops up cleanly even if the user switched apps or locked the screen while syncing.
 */
class LibrarySyncEventHolder {
    private val seq = AtomicLong(0L)
    private val _outcome = MutableStateFlow<LibrarySyncWorkerOutcome?>(null)
    val outcome: StateFlow<LibrarySyncWorkerOutcome?> = _outcome.asStateFlow()

    fun publishDiff(diff: LibrarySyncDiff) {
        _outcome.value = LibrarySyncWorkerOutcome.DiffReady(seq.incrementAndGet(), diff)
    }

    fun publishUpToDate(message: String) {
        _outcome.value = LibrarySyncWorkerOutcome.UpToDate(seq.incrementAndGet(), message)
    }

    fun publishFailure(message: String) {
        _outcome.value = LibrarySyncWorkerOutcome.Failed(seq.incrementAndGet(), message)
    }

    fun consume(eventId: Long) {
        if (_outcome.value?.eventId == eventId) {
            _outcome.value = null
        }
    }
}

/**
 * Foreground `dataSync` WorkManager worker for standalone Incremental Library Sync checks.
 * Keeps Spotify DNS/network access alive when the app is backgrounded or screen locks,
 * automatically retries transient network drops, and delivers the computed diff to
 * [LibrarySyncEventHolder] for user review before any Room DB changes are committed.
 */
class LibrarySyncWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {

    override suspend fun getForegroundInfo(): ForegroundInfo =
        SyncForegroundHelper.buildForegroundInfo(
            context = applicationContext,
            notificationId = SyncForegroundHelper.LIBRARY_SYNC_NOTIFICATION_ID,
            title = "Syncing Spotify Library",
            contentText = "Checking Tier playlists…",
        )

    override suspend fun doWork(): Result {
        val container = (applicationContext as SpotifyRankerApp).container
        val settings = container.settingsStore.current()

        runCatching {
            setForeground(getForegroundInfo())
        }

        val token = if (!settings.mockDevModeEnabled && container.authManager.authState.value.isConnected) {
            try {
                container.authManager.getValidAccessToken(settings.clientId)
            } catch (err: CancellationException) {
                throw err
            } catch (err: Exception) {
                if (SpotifyApiClient.isTransientNetworkError(err) && runAttemptCount < MAX_WORK_RETRIES) {
                    setProgress(workDataOf(KEY_PROGRESS to "Waiting for network to reconnect…"))
                    return Result.retry()
                }
                val msg = err.message ?: "Unable to refresh Spotify session."
                container.librarySyncEventHolder.publishFailure(msg)
                return Result.failure(workDataOf(KEY_ERROR to msg))
            }
        } else {
            null
        }

        return try {
            val protectedIds = container.stagedAuditCommitStore.protectedPlaylistIds()
            val diff = container.librarySyncEngine.computeDiffLiveOrCached(
                accessToken = token,
                settings = settings,
                protectedPlaylistIds = protectedIds,
                onProgress = { label ->
                    setProgress(workDataOf(KEY_PROGRESS to label))
                    runCatching {
                        setForeground(
                            SyncForegroundHelper.buildForegroundInfo(
                                context = applicationContext,
                                notificationId = SyncForegroundHelper.LIBRARY_SYNC_NOTIFICATION_ID,
                                title = "Syncing Spotify Library",
                                contentText = label,
                            ),
                        )
                    }
                },
            )

            if (diff.hadTransientNetworkFailure && runAttemptCount < MAX_WORK_RETRIES) {
                setProgress(
                    workDataOf(
                        KEY_PROGRESS to "Connection interrupted — retrying (${runAttemptCount + 1}/$MAX_WORK_RETRIES)…",
                    ),
                )
                return Result.retry()
            }

            if (!diff.hasAnyChanges) {
                val baseMsg = diff.removalsBlockedReason
                    ?: when {
                        diff.liveFetchedTierCount == 0 && diff.snapshotHitTierCount > 0 ->
                            "Rankings DB is up to date (Tier snapshots unchanged · 0 pages)."
                        else -> "Rankings DB is already up to date with your Tier playlists."
                    }
                val msg = if (diff.protectedTierLabels.isNotEmpty() && diff.removalsBlockedReason == null) {
                    "$baseMsg ${diff.protectedTierLabels.joinToString(", ")} kept local (staged edits pending)."
                } else {
                    baseMsg
                }
                container.librarySyncEventHolder.publishUpToDate(msg)
            } else {
                container.librarySyncEventHolder.publishDiff(diff)
            }
            Result.success()
        } catch (err: CancellationException) {
            throw err
        } catch (err: Exception) {
            if (SpotifyApiClient.isTransientNetworkError(err) && runAttemptCount < MAX_WORK_RETRIES) {
                setProgress(
                    workDataOf(
                        KEY_PROGRESS to "Connection interrupted — waiting for network (${runAttemptCount + 1}/$MAX_WORK_RETRIES)…",
                    ),
                )
                return Result.retry()
            }
            val msg = err.message ?: "Library Sync check failed."
            container.librarySyncEventHolder.publishFailure(msg)
            Result.failure(workDataOf(KEY_ERROR to msg))
        }
    }

    companion object {
        const val UNIQUE_WORK_NAME = "spotify_ranker_library_sync"
        private const val MAX_WORK_RETRIES = 3

        const val KEY_PROGRESS = "progress_label"
        const val KEY_ERROR = "error_message"

        fun enqueue(context: Context, allowOffline: Boolean) {
            val requestBuilder = OneTimeWorkRequestBuilder<LibrarySyncWorker>()
                .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 10, TimeUnit.SECONDS)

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
