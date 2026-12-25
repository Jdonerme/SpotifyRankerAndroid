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
import com.example.data.store.EloModifierRule
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

sealed class ModifierRuleWorkerOutcome {
    abstract val eventId: Long
    abstract val ruleId: String

    data class Applied(
        override val eventId: Long,
        override val ruleId: String,
        val summary: ModifierRuleApplySummary,
    ) : ModifierRuleWorkerOutcome()

    data class Failed(
        override val eventId: Long,
        override val ruleId: String,
        val message: String,
    ) : ModifierRuleWorkerOutcome()
}

/**
 * Application-scoped holder for completed modifier rule apply runs so Settings displays the
 * result cleanly even if the user switched apps or navigated away while a multi-page playlist
 * was fetching in the background.
 */
class ModifierRuleEventHolder {
    private val seq = AtomicLong(0L)
    private val _outcome = MutableStateFlow<ModifierRuleWorkerOutcome?>(null)
    val outcome: StateFlow<ModifierRuleWorkerOutcome?> = _outcome.asStateFlow()

    fun publishApplied(ruleId: String, summary: ModifierRuleApplySummary) {
        _outcome.value = ModifierRuleWorkerOutcome.Applied(seq.incrementAndGet(), ruleId, summary)
    }

    fun publishFailure(ruleId: String, message: String) {
        _outcome.value = ModifierRuleWorkerOutcome.Failed(seq.incrementAndGet(), ruleId, message)
    }

    fun consume(eventId: Long) {
        if (_outcome.value?.eventId == eventId) {
            _outcome.value = null
        }
    }
}

/**
 * Foreground `dataSync` WorkManager worker for applying a single Elo modifier rule playlist.
 * Keeps Spotify network access alive in the background, retries transient network drops,
 * updates a live determinate progress notification for multi-page playlists, and publishes
 * live per-page progress to WorkManager so the Settings card renders a compact progress bar.
 */
class ModifierRuleWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {

    private fun extractRule(): EloModifierRule {
        val id = inputData.getString(KEY_RULE_ID).orEmpty()
        val name = inputData.getString(KEY_RULE_NAME).orEmpty().ifBlank { "Modifier Rule" }
        val playlistId = inputData.getString(KEY_PLAYLIST_ID).orEmpty()
        val eloDelta = inputData.getDouble(KEY_ELO_DELTA, 0.0)
        val excludeTier1 = inputData.getBoolean(KEY_EXCLUDE_TIER_1, false)
        return EloModifierRule(
            id = id,
            name = name,
            playlistId = playlistId,
            eloDelta = eloDelta,
            excludeTier1 = excludeTier1,
        ).sanitized()
    }

    private fun notificationTitleFor(rule: EloModifierRule): String {
        val rounded = rule.eloDelta.roundToInt()
        val delta = if (rounded >= 0) "+$rounded" else "$rounded"
        return "Applying \"${rule.name}\" ($delta Elo)"
    }

    override suspend fun getForegroundInfo(): ForegroundInfo {
        val rule = extractRule()
        return SyncForegroundHelper.buildForegroundInfo(
            context = applicationContext,
            notificationId = SyncForegroundHelper.MODIFIER_RULE_NOTIFICATION_ID,
            title = notificationTitleFor(rule),
            contentText = "Fetching playlist…",
        )
    }

    override suspend fun doWork(): Result {
        val container = (applicationContext as SpotifyRankerApp).container
        val settings = container.settingsStore.current()
        val rule = extractRule()
        val title = notificationTitleFor(rule)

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
                    emitProgress(
                        ModifierRuleProgress(
                            ruleId = rule.id,
                            ruleName = rule.name,
                            message = "Waiting for network to reconnect…",
                            isMultiCall = true,
                            isRateLimited = true,
                        ),
                        title = title,
                    )
                    return Result.retry()
                }
                val msg = err.message ?: "Unable to refresh Spotify session."
                container.modifierRuleEventHolder.publishFailure(rule.id, msg)
                return Result.failure(workDataOf(KEY_ERROR to msg))
            }
        } else {
            null
        }

        return try {
            val summary = container.eloSeedingEngine.applySingleModifierRule(
                accessToken = token,
                rule = rule,
                playlistConfig = settings.playlistConfig,
                modifierConfig = settings.modifierConfig,
                cacheModeEnabled = settings.cacheModeEnabled,
                mockDevModeEnabled = settings.mockDevModeEnabled,
                freezeLocalDb = settings.freezeLocalDb,
                onProgress = { progress ->
                    emitProgress(progress, title = title)
                },
            )
            container.modifierRuleEventHolder.publishApplied(rule.id, summary)
            Result.success()
        } catch (err: CancellationException) {
            throw err
        } catch (err: Exception) {
            if (SpotifyApiClient.isTransientNetworkError(err) && runAttemptCount < MAX_WORK_RETRIES) {
                emitProgress(
                    ModifierRuleProgress(
                        ruleId = rule.id,
                        ruleName = rule.name,
                        message = "Connection interrupted — retrying (${runAttemptCount + 1}/$MAX_WORK_RETRIES)…",
                        isMultiCall = true,
                        isRateLimited = true,
                    ),
                    title = title,
                )
                return Result.retry()
            }
            val msg = err.message ?: "Failed to trigger modifier rule \"${rule.name}\"."
            container.modifierRuleEventHolder.publishFailure(rule.id, msg)
            Result.failure(workDataOf(KEY_ERROR to msg))
        }
    }

    private suspend fun emitProgress(progress: ModifierRuleProgress, title: String) {
        setProgress(
            workDataOf(
                KEY_RULE_ID to progress.ruleId,
                KEY_RULE_NAME to progress.ruleName,
                KEY_PROGRESS_MESSAGE to progress.message,
                KEY_CURRENT_PAGE to progress.currentPage,
                KEY_TOTAL_PAGES to progress.totalPages,
                KEY_LOADED_TRACKS to progress.loadedTracks,
                KEY_TOTAL_TRACKS to progress.totalTracks,
                KEY_IS_MULTI_CALL to progress.isMultiCall,
                KEY_IS_RATE_LIMITED to progress.isRateLimited,
            ),
        )
        val (notifCurrent, notifMax) = when {
            progress.isRateLimited -> 0 to 0
            progress.totalTracks > 0 && progress.isMultiCall ->
                progress.loadedTracks.coerceIn(0, progress.totalTracks) to progress.totalTracks
            progress.totalPages > 1 ->
                progress.currentPage.coerceIn(0, progress.totalPages) to progress.totalPages
            else -> 0 to 0
        }
        runCatching {
            setForeground(
                SyncForegroundHelper.buildForegroundInfo(
                    context = applicationContext,
                    notificationId = SyncForegroundHelper.MODIFIER_RULE_NOTIFICATION_ID,
                    title = title,
                    contentText = progress.message,
                    progressCurrent = notifCurrent,
                    progressMax = notifMax,
                ),
            )
        }
    }

    companion object {
        const val UNIQUE_WORK_NAME = "spotify_ranker_modifier_rule_apply"
        private const val MAX_WORK_RETRIES = 3

        const val KEY_RULE_ID = "rule_id"
        const val KEY_RULE_NAME = "rule_name"
        const val KEY_PLAYLIST_ID = "playlist_id"
        const val KEY_ELO_DELTA = "elo_delta"
        const val KEY_EXCLUDE_TIER_1 = "exclude_tier_1"

        const val KEY_PROGRESS_MESSAGE = "progress_message"
        const val KEY_CURRENT_PAGE = "current_page"
        const val KEY_TOTAL_PAGES = "total_pages"
        const val KEY_LOADED_TRACKS = "loaded_tracks"
        const val KEY_TOTAL_TRACKS = "total_tracks"
        const val KEY_IS_MULTI_CALL = "is_multi_call"
        const val KEY_IS_RATE_LIMITED = "is_rate_limited"
        const val KEY_ERROR = "error_message"

        fun enqueue(
            context: Context,
            rule: EloModifierRule,
            allowOffline: Boolean,
        ) {
            val clean = rule.sanitized()
            val input = workDataOf(
                KEY_RULE_ID to clean.id,
                KEY_RULE_NAME to clean.name,
                KEY_PLAYLIST_ID to clean.playlistId,
                KEY_ELO_DELTA to clean.eloDelta,
                KEY_EXCLUDE_TIER_1 to clean.excludeTier1,
            )

            val requestBuilder = OneTimeWorkRequestBuilder<ModifierRuleWorker>()
                .setInputData(input)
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
