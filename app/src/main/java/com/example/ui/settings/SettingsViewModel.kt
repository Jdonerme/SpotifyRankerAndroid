package com.example.ui.settings

import android.app.Activity
import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.content.IntentSender
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.work.WorkInfo
import androidx.work.WorkManager
import com.example.AppContainer
import com.example.data.auth.SpotifyAuthState
import com.example.data.drive.DriveAuthOutcome
import com.example.data.drive.DriveBackupFile
import com.example.data.store.AppSettings
import com.example.data.store.CacheSummary
import com.example.data.store.EffectiveRotationConfig
import com.example.data.store.EloModifierRule
import com.example.data.store.FavoriteEntitiesConfig
import com.example.data.store.ListenMoreConfig
import com.example.data.store.Phase3TuningConfig
import com.example.data.store.PlaylistConfig
import com.example.domain.BackupPreview
import com.example.domain.DriveBackupEngine
import com.example.domain.HistorySyncWorker
import com.example.domain.ModifierRuleApplySummary
import com.example.domain.ModifierRuleProgress
import com.example.domain.ModifierRuleWorker
import com.example.domain.ModifierRuleWorkerOutcome
import com.example.domain.OfflineNotificationLoggerState
import com.example.domain.SpotifyNotificationListenerService
import com.example.domain.StagedDriveBackup
import com.example.ui.components.ArtworkCacheState
import com.example.ui.components.ArtworkPreloader
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class SettingsStatusFeedback(
    val id: Long,
    val message: String,
    val isError: Boolean = false,
    val sectionKey: String? = null,
)

enum class PendingDriveAction {
    CONNECT,
    MANUAL_BACKUP,
    AUTO_BACKUP,
    LIST_RESTORE,
}

data class DriveBackupUiState(
    val isWorking: Boolean = false,
    val isListingFiles: Boolean = false,
    val showRestorePicker: Boolean = false,
    val remoteFiles: List<DriveBackupFile> = emptyList(),
    val pendingGuardrailBackup: StagedDriveBackup? = null,
    val pendingConsentIntent: IntentSender? = null,
    val pendingConsentAction: PendingDriveAction? = null,
)

data class SettingsUiState(
    val authState: SpotifyAuthState = SpotifyAuthState(),
    val settings: AppSettings = AppSettings(),
    val cacheSummary: CacheSummary = CacheSummary(),
    val trackCount: Int = 0,
    val isBusy: Boolean = false,
    val triggeringModifierRuleId: String? = null,
    val modifierRuleProgress: ModifierRuleProgress? = null,
    val pendingImportPreview: BackupPreview? = null,
    val statusFeedback: SettingsStatusFeedback? = null,
    val driveState: DriveBackupUiState = DriveBackupUiState(),
    val offlineLoggerState: OfflineNotificationLoggerState = OfflineNotificationLoggerState(),
    val artworkCacheState: ArtworkCacheState = ArtworkCacheState(),
    val calibrationCounts: com.example.data.db.CalibrationCountsRow = com.example.data.db.CalibrationCountsRow(),
) {
    val statusMessage: String?
        get() = statusFeedback?.message

    val isStatusError: Boolean
        get() = statusFeedback?.isError == true
}

class SettingsViewModel(
    private val container: AppContainer,
) : ViewModel() {

    private val feedbackIdGen = AtomicLong(0L)
    private val isBusy = MutableStateFlow(false)
    private val triggeringModifierRuleId = MutableStateFlow<String?>(null)
    private val modifierRuleProgress = MutableStateFlow<ModifierRuleProgress?>(null)
    private val pendingImportPreview = MutableStateFlow<BackupPreview?>(null)
    private val statusFeedback = MutableStateFlow<SettingsStatusFeedback?>(null)
    private val driveUiState = MutableStateFlow(DriveBackupUiState())
    val drivePromptState: StateFlow<DriveBackupUiState> = driveUiState.asStateFlow()

    private var stagedAwaitingConsent: StagedDriveBackup? = null
    private var lastAutoCheckDayKey: String? = null
    private var lastEnqueuedModifierRule: EloModifierRule? = null

    init {
        val workManager = runCatching { WorkManager.getInstance(container.applicationContext) }.getOrNull()
        if (workManager != null) {
            viewModelScope.launch {
                var sawActiveWork = false
                workManager
                    .getWorkInfosForUniqueWorkFlow(ModifierRuleWorker.UNIQUE_WORK_NAME)
                    .collect { infos ->
                        val active = infos.firstOrNull {
                            it.state == WorkInfo.State.RUNNING || it.state == WorkInfo.State.ENQUEUED
                        }
                        if (active != null) {
                            sawActiveWork = true
                            val data = active.progress
                            val ruleId = data.getString(ModifierRuleWorker.KEY_RULE_ID)
                                ?.takeIf { it.isNotBlank() }
                                ?: triggeringModifierRuleId.value
                                ?: lastEnqueuedModifierRule?.id
                            val ruleName = data.getString(ModifierRuleWorker.KEY_RULE_NAME)
                                ?.takeIf { it.isNotBlank() }
                                ?: lastEnqueuedModifierRule?.name
                                ?: "Modifier Rule"
                            val message = data.getString(ModifierRuleWorker.KEY_PROGRESS_MESSAGE)
                                ?.takeIf { it.isNotBlank() }
                                ?: "Fetching playlist…"
                            val currentPage = data.getInt(ModifierRuleWorker.KEY_CURRENT_PAGE, 0)
                            val totalPages = data.getInt(ModifierRuleWorker.KEY_TOTAL_PAGES, 0)
                            val loadedTracks = data.getInt(ModifierRuleWorker.KEY_LOADED_TRACKS, 0)
                            val totalTracks = data.getInt(ModifierRuleWorker.KEY_TOTAL_TRACKS, 0)
                            val isMultiCall = data.getBoolean(ModifierRuleWorker.KEY_IS_MULTI_CALL, false)
                            val isRateLimited = data.getBoolean(ModifierRuleWorker.KEY_IS_RATE_LIMITED, false)

                            if (!ruleId.isNullOrBlank()) {
                                triggeringModifierRuleId.value = ruleId
                                modifierRuleProgress.value = ModifierRuleProgress(
                                    ruleId = ruleId,
                                    ruleName = ruleName,
                                    message = message,
                                    currentPage = currentPage,
                                    totalPages = totalPages,
                                    loadedTracks = loadedTracks,
                                    totalTracks = totalTracks,
                                    isMultiCall = isMultiCall,
                                    isRateLimited = isRateLimited,
                                )
                            }
                        } else if (sawActiveWork) {
                            sawActiveWork = false
                            triggeringModifierRuleId.value = null
                            modifierRuleProgress.value = null
                        }
                    }
            }
        }

        viewModelScope.launch {
            container.modifierRuleEventHolder.outcome.collect { outcome ->
                when (outcome) {
                    is ModifierRuleWorkerOutcome.Applied -> {
                        triggeringModifierRuleId.value = null
                        modifierRuleProgress.value = null
                        emitModifierRuleSummary(outcome.summary)
                        container.modifierRuleEventHolder.consume(outcome.eventId)
                    }
                    is ModifierRuleWorkerOutcome.Failed -> {
                        triggeringModifierRuleId.value = null
                        modifierRuleProgress.value = null
                        emitStatus(
                            outcome.message,
                            isError = true,
                            sectionKey = "modifiers",
                        )
                        container.modifierRuleEventHolder.consume(outcome.eventId)
                    }
                    null -> Unit
                }
            }
        }
        refreshArtworkCacheStats()
    }

    private data class CoreSettings(
        val auth: SpotifyAuthState,
        val settings: AppSettings,
        val cache: CacheSummary,
        val tracks: Int,
        val offlineLogger: OfflineNotificationLoggerState,
    )

    private data class ActivityState(
        val isBusy: Boolean,
        val triggeringRuleId: String?,
        val ruleProgress: ModifierRuleProgress?,
        val artworkCache: ArtworkCacheState,
        val calibrationCounts: com.example.data.db.CalibrationCountsRow,
    )

    private val coreFlow = combine(
        container.authManager.authState,
        container.settingsStore.settingsFlow,
        container.cacheStore.summary,
        container.rankerDao.observeTrackCount(),
        SpotifyNotificationListenerService.state,
    ) { auth, settings, cache, tracks, offlineLogger ->
        CoreSettings(auth, settings, cache, tracks, offlineLogger)
    }

    private val activityFlow = combine(
        isBusy,
        triggeringModifierRuleId,
        modifierRuleProgress,
        container.artworkPreloader.cacheState,
        container.rankerDao.observeCalibrationCounts(),
    ) { busy, triggeringId, progress, artworkCache, calCounts ->
        ActivityState(
            isBusy = busy,
            triggeringRuleId = triggeringId,
            ruleProgress = progress,
            artworkCache = artworkCache,
            calibrationCounts = calCounts,
        )
    }

    val uiState: StateFlow<SettingsUiState> = combine(
        coreFlow,
        activityFlow,
        pendingImportPreview,
        statusFeedback,
        driveUiState,
    ) { core, activity, preview, feedback, drive ->
        SettingsUiState(
            authState = core.auth,
            settings = core.settings,
            cacheSummary = core.cache,
            trackCount = core.tracks,
            isBusy = activity.isBusy,
            triggeringModifierRuleId = activity.triggeringRuleId,
            modifierRuleProgress = activity.ruleProgress,
            pendingImportPreview = preview,
            statusFeedback = feedback,
            driveState = drive,
            offlineLoggerState = core.offlineLogger,
            artworkCacheState = activity.artworkCache,
            calibrationCounts = activity.calibrationCounts,
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = SettingsUiState(),
    )

    private fun emitStatus(message: String, isError: Boolean = false, sectionKey: String? = null) {
        statusFeedback.value = SettingsStatusFeedback(
            id = feedbackIdGen.incrementAndGet(),
            message = message,
            isError = isError,
            sectionKey = sectionKey,
        )
    }

    fun saveClientId(clientId: String) {
        viewModelScope.launch {
            container.settingsStore.updateClientId(clientId)
            emitStatus("Spotify Client ID saved.", sectionKey = "client_id")
        }
    }

    fun connectSpotify(activityContext: Context, clientId: String = "") {
        viewModelScope.launch {
            val trimmedInput = com.example.data.store.sanitizeClientId(clientId)
            if (trimmedInput.isNotEmpty()) {
                container.settingsStore.updateClientId(trimmedInput)
            }
            val effectiveId = trimmedInput.ifBlank { container.settingsStore.current().effectiveClientId }
            val result = container.authManager.launchSpotifyLogin(activityContext, effectiveId)
            result.onFailure { err ->
                emitStatus(err.message ?: "Unable to open Spotify login.", isError = true)
            }
        }
    }

    fun disconnectSpotify() {
        container.authManager.disconnect()
        emitStatus("Disconnected from Spotify.")
    }

    fun setTierCount(count: Int) {
        val clamped = count.coerceIn(1, 4)
        viewModelScope.launch {
            container.settingsStore.updateTierCount(clamped)
            if (clamped == 1) {
                emitStatus("1 Tier selected — Single-Playlist Mode active.")
            } else {
                emitStatus("$clamped-Tier Hierarchy selected — Audit, Tier Moves, and Modifiers enabled.")
            }
        }
    }

    fun saveSinglePlaylistSettings(playlistId: String, seedStyle: String) {
        viewModelScope.launch {
            container.settingsStore.updateSinglePlaylistConfig(playlistId, seedStyle)
            emitStatus("Single-playlist settings saved.", sectionKey = "single_playlist")
        }
    }

    fun savePlaylistConfig(config: PlaylistConfig) {
        viewModelScope.launch {
            container.settingsStore.updatePlaylistConfig(config)
            emitStatus("Playlist IDs sanitized and saved.", sectionKey = "playlists")
        }
    }

    fun resetPlaylistDefaults() {
        viewModelScope.launch {
            container.settingsStore.updatePlaylistConfig(PlaylistConfig())
            emitStatus("Playlist IDs cleared.")
        }
    }

    fun upsertModifierRule(rule: EloModifierRule) {
        viewModelScope.launch {
            val clean = rule.sanitized()
            val current = container.settingsStore.current().modifierRules
            val exists = current.any { it.id == clean.id }
            val updated = EloModifierRule.sortByEloDelta(
                if (exists) {
                    current.map { if (it.id == clean.id) clean else it }
                } else {
                    current + clean
                },
            )
            container.settingsStore.updateModifierRules(updated)
            if (exists) {
                emitStatus("Updated modifier rule \"${clean.name}\".")
            } else {
                emitStatus("Added modifier rule \"${clean.name}\".")
            }
        }
    }

    fun deleteModifierRule(ruleId: String) {
        viewModelScope.launch {
            val current = container.settingsStore.current().modifierRules
            val removed = current.firstOrNull { it.id == ruleId }
            val updated = current.filterNot { it.id == ruleId }
            container.settingsStore.updateModifierRules(updated)
            emitStatus("Removed modifier rule \"${removed?.name ?: "Rule"}\".")
        }
    }

    fun resetModifierRulesToDefaults() {
        viewModelScope.launch {
            container.settingsStore.updateModifierRules(EloModifierRule.defaultRules())
            emitStatus("Elo modifier rules restored to defaults.")
        }
    }

    fun triggerModifierRuleNow(rule: EloModifierRule) {
        if (triggeringModifierRuleId.value != null || isBusy.value) return
        val cleanRule = rule.sanitized()
        viewModelScope.launch {
            val settings = container.settingsStore.current()
            if (settings.freezeLocalDb) {
                emitStatus(
                    "Local Room DB is frozen in Settings. Turn off \"Freeze Local Room DB\" to apply modifier rules.",
                    isError = true,
                    sectionKey = "modifiers",
                )
                return@launch
            }
            val effectiveRulePlaylistId = if (settings.mockDevModeEnabled) {
                com.example.data.mock.OfflineMockDataProvider.resolveMockModifierPlaylistId(
                    cleanRule.id,
                    cleanRule.playlistId,
                )
            } else {
                cleanRule.playlistId
            }
            if (effectiveRulePlaylistId.isBlank()) {
                emitStatus(
                    "This modifier rule has no Spotify playlist ID configured.",
                    isError = true,
                    sectionKey = "modifiers",
                )
                return@launch
            }
            val trackCount = withContext(Dispatchers.IO) { container.rankerDao.getTrackCountOnce() }
            if (trackCount <= 0) {
                emitStatus(
                    "Your Elo database is empty. Seed your database before triggering a modifier rule.",
                    isError = true,
                    sectionKey = "modifiers",
                )
                return@launch
            }

            lastEnqueuedModifierRule = cleanRule
            triggeringModifierRuleId.value = cleanRule.id
            modifierRuleProgress.value = ModifierRuleProgress(
                ruleId = cleanRule.id,
                ruleName = cleanRule.name,
                message = "Checking playlist…",
                isMultiCall = false,
            )

            val allowOffline = settings.mockDevModeEnabled || settings.cacheModeEnabled
            val enqueued = runCatching {
                ModifierRuleWorker.enqueue(
                    context = container.applicationContext,
                    rule = cleanRule,
                    allowOffline = allowOffline,
                )
                true
            }.getOrDefault(false)

            if (enqueued) return@launch

            // Fallback when WorkManager is unavailable (e.g., local unit test environment)
            try {
                val auth = container.authManager.authState.value
                val accessToken = if (!settings.mockDevModeEnabled && auth.isConnected) {
                    container.authManager.getValidAccessToken(settings.clientId)
                } else {
                    null
                }
                val summary = withContext(Dispatchers.IO) {
                    container.eloSeedingEngine.applySingleModifierRule(
                        accessToken = accessToken,
                        rule = cleanRule,
                        playlistConfig = settings.playlistConfig,
                        modifierConfig = settings.modifierConfig,
                        cacheModeEnabled = settings.cacheModeEnabled,
                        mockDevModeEnabled = settings.mockDevModeEnabled,
                        freezeLocalDb = settings.freezeLocalDb,
                        onProgress = { progress ->
                            modifierRuleProgress.value = progress
                        },
                    )
                }
                emitModifierRuleSummary(summary)
            } catch (err: Exception) {
                emitStatus(
                    err.message ?: "Failed to trigger modifier rule \"${cleanRule.name}\".",
                    isError = true,
                    sectionKey = "modifiers",
                )
            } finally {
                triggeringModifierRuleId.value = null
                modifierRuleProgress.value = null
            }
        }
    }

    private fun emitModifierRuleSummary(summary: ModifierRuleApplySummary) {
        val rounded = summary.eloDelta.roundToInt()
        val deltaText = if (rounded >= 0) "+$rounded Elo" else "$rounded Elo"
        val songWord = if (summary.updatedCount == 1) "song" else "songs"
        val details = buildList {
            if (summary.skippedTier1Count > 0) add("${summary.skippedTier1Count} Tier 1 skipped")
            if (summary.notInDatabaseCount > 0) add("${summary.notInDatabaseCount} not in DB")
        }
        val suffix = if (details.isNotEmpty()) " (${details.joinToString(", ")})" else ""
        if (summary.updatedCount == 0) {
            emitStatus(
                "No seeded songs updated for \"${summary.ruleName}\"$suffix.",
                sectionKey = "modifiers",
            )
        } else {
            emitStatus(
                "Applied \"${summary.ruleName}\" ($deltaText) to ${summary.updatedCount} $songWord$suffix.",
                sectionKey = "modifiers",
            )
        }
    }

    fun savePhase3Config(
        config: Phase3TuningConfig,
        sessionMaxBatchTracks: Int? = null,
    ) {
        viewModelScope.launch {
            val sanitized = config.copy(
                momentumWeightW1 = config.momentumWeightW1.coerceIn(0.0, 200.0),
                overplayWeightW2 = 0.0,
                rediscoveryBoostWeight = 0.0,
                overplayLossShieldPct = config.overplayLossShieldPct.coerceIn(0.0, 90.0),
                overplayThresholdPlays = config.overplayThresholdPlays.coerceIn(1, 50),
                earFatigueWindowDays = config.earFatigueWindowDays.coerceIn(1, 3650),
                recentBoostWindowDays = config.recentBoostWindowDays.coerceIn(1, 3650),
                timeDecayRatio = Phase3TuningConfig.normalizeTimeDecayRatio(config.timeDecayRatio),
                boostCurveType = Phase3TuningConfig.normalizeBoostCurve(config.boostCurveType),
                hysteresisBufferElo = config.hysteresisBufferElo.coerceIn(0.0, 200.0),
                minMatchesForTierMove = config.minMatchesForTierMove.coerceIn(1, 50),
            )
            container.settingsStore.updatePhase3Config(sanitized)
            if (sessionMaxBatchTracks != null) {
                val previousLimit = container.settingsStore.current().sessionMaxBatchTracks
                val normalizedLimit = AppSettings.normalizeSessionMaxBatchTracks(sessionMaxBatchTracks)
                if (normalizedLimit != previousLimit) {
                    container.settingsStore.setSessionMaxBatchTracks(normalizedLimit)
                    withContext(Dispatchers.IO) {
                        runCatching { container.listeningHistorySyncer.coalescePendingSessions() }
                    }
                }
            }
            emitStatus("Ranking & Tier Sync tuning saved.", sectionKey = "tuning")
        }
    }

    fun resetPhase3Defaults() {
        viewModelScope.launch {
            container.settingsStore.updatePhase3Config(Phase3TuningConfig())
            container.settingsStore.setSessionMaxBatchTracks(AppSettings.DEFAULT_SESSION_MAX_BATCH_TRACKS)
            withContext(Dispatchers.IO) {
                runCatching { container.listeningHistorySyncer.coalescePendingSessions() }
            }
            emitStatus("Ranking & Tier Sync tuning restored to defaults.")
        }
    }

    fun setSessionMaxBatchTracks(limit: Int) {
        viewModelScope.launch {
            val normalized = AppSettings.normalizeSessionMaxBatchTracks(limit)
            container.settingsStore.setSessionMaxBatchTracks(normalized)
            val rebatched = withContext(Dispatchers.IO) {
                runCatching { container.listeningHistorySyncer.coalescePendingSessions() }.getOrDefault(0)
            }
            val minBatch = com.example.domain.ListeningHistorySyncer.deriveMinBatchTracks(normalized)
            val suffix = if (rebatched > 0) " · updated pending sessions" else ""
            emitStatus(
                "Session batch limit set to $normalized songs (groups short sessions into $minBatch–$normalized)$suffix.",
                sectionKey = "tuning",
            )
        }
    }

    fun setOrderSessionAnchorCount(count: Int) {
        viewModelScope.launch {
            val normalized = AppSettings.normalizeOrderSessionAnchorCount(count)
            container.settingsStore.setOrderSessionAnchorCount(normalized)
            val msg = when (normalized) {
                0 -> "Order Session reference anchors turned off."
                1 -> "Order Session will include 1 read-only reference anchor."
                else -> "Order Session will include $normalized read-only reference anchors."
            }
            emitStatus(msg, sectionKey = "tuning")
        }
    }

    fun setBackgroundSyncMinutes(context: Context, minutes: Int) {
        viewModelScope.launch {
            val normalized = AppSettings.normalizeBackgroundSyncMinutes(minutes)
            container.settingsStore.updateBackgroundSyncMinutes(normalized)
            HistorySyncWorker.schedulePeriodic(context, normalized)
            if (normalized <= 0) {
                emitStatus("Background play sync turned off.")
            } else {
                emitStatus("Background play sync scheduled every ${AppSettings.formatSyncInterval(normalized)}.")
            }
        }
    }

    fun setOfflineNotificationLoggerEnabled(enabled: Boolean) {
        viewModelScope.launch {
            container.settingsStore.setOfflineNotificationLoggerEnabled(enabled)
            emitStatus(
                if (enabled) {
                    "Offline play logging enabled. Make sure Notification Access is granted below."
                } else {
                    "Offline play logging paused."
                },
                sectionKey = "background_sync",
            )
        }
    }

    fun saveListenMoreConfig(config: ListenMoreConfig) {
        viewModelScope.launch {
            container.settingsStore.updateListenMoreConfig(config)
            emitStatus("Discovery Queue playlist & rules saved.", sectionKey = "discovery")
        }
    }

    fun resetListenMoreDefaults() {
        viewModelScope.launch {
            container.settingsStore.updateListenMoreConfig(ListenMoreConfig())
            emitStatus("Discovery Queue rules restored to defaults.")
        }
    }

    fun saveEffectiveRotationConfig(config: EffectiveRotationConfig) {
        viewModelScope.launch {
            val clean = config.sanitized()
            container.settingsStore.updateEffectiveRotationConfig(clean)
            emitStatus("Hot Rotation playlist & Top ${clean.topN} saved.", sectionKey = "effective_rotation")
        }
    }

    fun resetEffectiveRotationDefaults() {
        viewModelScope.launch {
            container.settingsStore.updateEffectiveRotationConfig(EffectiveRotationConfig())
            emitStatus("Hot Rotation restored to defaults.")
        }
    }

    fun saveFavoriteEntitiesConfig(config: FavoriteEntitiesConfig) {
        viewModelScope.launch {
            val clean = config.sanitized()
            container.settingsStore.updateFavoriteEntitiesConfig(clean)
            emitStatus("Favorite Albums & Artists settings saved.", sectionKey = "favorite_entities")
        }
    }

    fun resetFavoriteEntitiesDefaults() {
        viewModelScope.launch {
            container.settingsStore.updateFavoriteEntitiesConfig(FavoriteEntitiesConfig())
            emitStatus("Favorite Albums & Artists settings restored to defaults.")
        }
    }

    fun setMockDevModeEnabled(enabled: Boolean) {
        viewModelScope.launch {
            container.settingsStore.setMockDevModeEnabled(enabled)
            if (enabled) {
                emitStatus("Offline Mock Dev Mode ON (0 API calls).")
            } else {
                emitStatus("Offline Mock Dev Mode OFF — Switched back to live Spotify API.")
            }
        }
    }

    fun setFreezeLocalDb(enabled: Boolean) {
        viewModelScope.launch {
            container.settingsStore.setFreezeLocalDb(enabled)
            if (enabled) {
                emitStatus("Local Room DB frozen — re-seeding is locked.")
            } else {
                emitStatus("Local Room DB unlocked — re-seeding enabled.")
            }
        }
    }

    fun resetMockDataset() {
        container.leaderboardRefreshTracker.recordExternalAction()
        viewModelScope.launch {
            container.mockDataProvider.reset()
            emitStatus("Mock playlists reset with audit discrepancies & modifiers.")
        }
    }

    fun setCacheModeEnabled(enabled: Boolean) {
        viewModelScope.launch {
            container.settingsStore.setCacheModeEnabled(enabled)
            if (enabled) {
                emitStatus("Cumulative & Liked Songs caching enabled.")
            } else {
                emitStatus("Cumulative & Liked Songs caching disabled.")
            }
        }
    }

    fun setStageEditsEnabled(enabled: Boolean) {
        viewModelScope.launch {
            container.settingsStore.setStageEditsEnabled(enabled)
            if (enabled) {
                emitStatus("Bulk edit staging enabled — fixes & moves queue for batched commit.")
            } else {
                emitStatus("Bulk edit staging disabled — fixes & moves apply immediately.")
            }
        }
    }

    fun setSkipLikedSongsAudit(skip: Boolean) {
        viewModelScope.launch {
            container.settingsStore.setSkipLikedSongsAudit(skip)
            if (skip) {
                emitStatus("Liked Songs will be skipped during Audit scans.")
            } else {
                emitStatus("Liked Songs included in Audit scans.")
            }
        }
    }

    fun clearCachedTierPlaylists() {
        container.leaderboardRefreshTracker.recordExternalAction()
        viewModelScope.launch {
            val settings = container.settingsStore.current()
            val clean = settings.playlistConfig.sanitized()
            val tierIds = buildList {
                if (clean.tier1Id.isNotBlank()) add(clean.tier1Id)
                if (settings.tierCount >= 2 && clean.tier2Id.isNotBlank()) add(clean.tier2Id)
                if (settings.tierCount >= 3 && clean.tier3Id.isNotBlank()) add(clean.tier3Id)
                if (settings.tierCount >= 4 && clean.tier4Id.isNotBlank()) add(clean.tier4Id)
            }.distinct()
            for (pid in tierIds) {
                container.cacheStore.remove(container.cacheStore.playlistKey(pid))
                container.snapshotCache.invalidate(pid)
            }
            val count = tierIds.size
            emitStatus("Cleared $count cached Tier playlist${if (count == 1) "" else "s"} — Cumulative & Liked Songs preserved.")
        }
    }

    fun clearCachedPlaylists() {
        container.leaderboardRefreshTracker.recordExternalAction()
        viewModelScope.launch {
            container.cacheStore.clearAll()
            emitStatus("Cleared local Developer Mode playlist cache.")
        }
    }

    fun refreshArtworkCacheStats() {
        viewModelScope.launch {
            runCatching {
                container.artworkPreloader.refreshStats(container.rankerDao)
            }
        }
    }

    fun warmOfflineArtworkCache() {
        if (container.artworkPreloader.cacheState.value.isWarming) return
        viewModelScope.launch {
            val result = runCatching {
                container.artworkPreloader.warmAllLibraryArtwork(
                    rankerDao = container.rankerDao,
                    silentIfOffline = false,
                )
            }.getOrElse { err ->
                emitStatus(err.message ?: "Artwork cache failed.", isError = true)
                return@launch
            }
            val sizeLabel = ArtworkPreloader.formatByteSize(result.diskSizeBytes)
            when {
                result.offlineSkipped -> emitStatus(
                    "Offline — connect to cache remaining covers (${result.alreadyCached}/${result.totalUniqueUrls} cached).",
                    isError = true,
                )
                result.totalUniqueUrls == 0 -> emitStatus("No library artwork URLs found yet.")
                result.newlyCached == 0 && result.failed == 0 -> emitStatus(
                    "All ${result.alreadyCached} covers already cached offline ($sizeLabel).",
                )
                result.failed == 0 -> emitStatus(
                    "Cached ${result.newlyCached} new cover${if (result.newlyCached == 1) "" else "s"} ($sizeLabel total).",
                )
                else -> emitStatus(
                    "Cached ${result.newlyCached} cover${if (result.newlyCached == 1) "" else "s"}; ${result.failed} failed ($sizeLabel).",
                    isError = result.newlyCached == 0,
                )
            }
        }
    }

    fun clearOfflineArtworkCache() {
        if (container.artworkPreloader.cacheState.value.isWarming) return
        viewModelScope.launch {
            runCatching {
                container.artworkPreloader.clearArtworkCache(container.rankerDao)
            }
            emitStatus("Cleared offline album artwork cache.")
        }
    }

    fun exportDatabaseToUri(contentResolver: ContentResolver, uri: Uri) {
        if (isBusy.value) return
        viewModelScope.launch {
            isBusy.value = true
            try {
                val payload = container.backupManager.exportToUri(contentResolver, uri)
                emitStatus(
                    "Exported ${payload.tracks.size} tracks, ${payload.playEvents.size} play events, " +
                        "${payload.rankingSessions.size} sessions (.json.gz).",
                )
            } catch (err: Exception) {
                emitStatus(err.message ?: "Backup export failed.", isError = true)
            } finally {
                isBusy.value = false
            }
        }
    }

    fun prepareImportFromUri(contentResolver: ContentResolver, uri: Uri) {
        if (isBusy.value) return
        viewModelScope.launch {
            isBusy.value = true
            try {
                val preview = container.backupManager.parseAndValidate(contentResolver, uri)
                pendingImportPreview.value = preview
            } catch (err: Exception) {
                emitStatus(err.message ?: "Could not parse backup JSON.", isError = true)
            } finally {
                isBusy.value = false
            }
        }
    }

    fun cancelImportPreview() {
        pendingImportPreview.value = null
    }

    fun confirmImport() {
        val preview = pendingImportPreview.value ?: return
        if (isBusy.value) return
        viewModelScope.launch {
            isBusy.value = true
            try {
                container.backupManager.applyImport(preview)
                container.sessionProgressStore.clearAll()
                pendingImportPreview.value = null
                emitStatus(
                    "Restored ${preview.trackCount} tracks, ${preview.playEventCount} play events, " +
                        "and playlist settings from backup.",
                )
            } catch (err: Exception) {
                emitStatus(err.message ?: "Database restore failed.", isError = true)
            } finally {
                isBusy.value = false
            }
        }
    }

    fun setCalibrationRecordingEnabled(enabled: Boolean) {
        viewModelScope.launch {
            container.settingsStore.setCalibrationRecordingEnabled(enabled)
            emitStatus(
                if (enabled) {
                    "Calibration telemetry recording enabled (runs quietly in background)."
                } else {
                    "Calibration telemetry recording paused."
                },
            )
        }
    }

    fun setIncludeCalibrationInBackups(enabled: Boolean) {
        viewModelScope.launch {
            container.settingsStore.setIncludeCalibrationInBackups(enabled)
            emitStatus(
                if (enabled) {
                    "Calibration telemetry will be included in local & Drive backups."
                } else {
                    "Calibration telemetry excluded from regular backups."
                },
            )
        }
    }

    fun exportCalibrationToUri(contentResolver: ContentResolver, uri: Uri) {
        if (isBusy.value) return
        viewModelScope.launch {
            isBusy.value = true
            try {
                val summary = container.calibrationExportManager.exportToUri(contentResolver, uri)
                val kb = (summary.compressedBytes / 1024.0).coerceAtLeast(0.1)
                val sizeLabel = if (kb >= 1024.0) {
                    String.format(java.util.Locale.US, "%.2f MB", kb / 1024.0)
                } else {
                    String.format(java.util.Locale.US, "%.1f KB", kb)
                }
                emitStatus(
                    "Exported calibration dataset (${summary.artistMatchups} artists, ${summary.albumMatchups} albums, " +
                        "${summary.songMatchups} songs, ${summary.liveEntityRows} live entities · $sizeLabel).",
                )
            } catch (err: Exception) {
                emitStatus(err.message ?: "Calibration export failed.", isError = true)
            } finally {
                isBusy.value = false
            }
        }
    }

    fun clearCalibrationData() {
        if (isBusy.value) return
        viewModelScope.launch {
            isBusy.value = true
            try {
                container.calibrationRecorder.clearAllData()
                emitStatus("Cleared recorded calibration & convergence data (rankings untouched).")
            } catch (err: Exception) {
                emitStatus(err.message ?: "Failed to clear calibration data.", isError = true)
            } finally {
                isBusy.value = false
            }
        }
    }

    fun dismissStatus() {
        statusFeedback.value = null
    }

    // ---- Google Drive Automatic Cloud Backups ----

    fun startDriveConnect(context: Context) {
        if (driveUiState.value.isWorking) return
        viewModelScope.launch {
            driveUiState.value = driveUiState.value.copy(isWorking = true)
            try {
                val settings = container.settingsStore.current()
                when (val outcome = container.googleDriveAuthManager.authorize(context, settings.mockDevModeEnabled)) {
                    is DriveAuthOutcome.Authorized -> {
                        completeDriveConnect(outcome.accessToken, settings.mockDevModeEnabled)
                    }
                    is DriveAuthOutcome.NeedsConsent -> {
                        driveUiState.value = driveUiState.value.copy(
                            isWorking = false,
                            pendingConsentIntent = outcome.intentSender,
                            pendingConsentAction = PendingDriveAction.CONNECT,
                        )
                    }
                    is DriveAuthOutcome.Error -> {
                        driveUiState.value = driveUiState.value.copy(isWorking = false)
                        emitStatus(outcome.message, isError = true)
                    }
                }
            } catch (err: Exception) {
                driveUiState.value = driveUiState.value.copy(isWorking = false)
                emitStatus(err.message ?: "Unable to connect Google Drive.", isError = true)
            }
        }
    }

    fun onDriveConsentResult(context: Context, resultCode: Int, data: Intent?) {
        val action = driveUiState.value.pendingConsentAction
        driveUiState.value = driveUiState.value.copy(
            pendingConsentIntent = null,
            pendingConsentAction = null,
        )
        if (resultCode != Activity.RESULT_OK) {
            container.driveBackupEngine.cleanupStagedFile(stagedAwaitingConsent)
            stagedAwaitingConsent = null
            val detailedError = if (data != null) {
                (container.googleDriveAuthManager.parseConsentResult(context, data) as? DriveAuthOutcome.Error)?.message
            } else {
                null
            }
            emitStatus(
                detailedError
                    ?: "Google Drive sign-in was canceled or blocked. Make sure an Android OAuth 2.0 Client ID for com.aistudio.spotifyranker.k7m2px + your APK SHA-1 is created in Google Cloud Console.",
                isError = true,
            )
            return
        }

        viewModelScope.launch {
            val settings = container.settingsStore.current()
            when (val outcome = container.googleDriveAuthManager.parseConsentResult(context, data)) {
                is DriveAuthOutcome.Authorized -> {
                    when (action) {
                        PendingDriveAction.CONNECT -> {
                            driveUiState.value = driveUiState.value.copy(isWorking = true)
                            completeDriveConnect(outcome.accessToken, settings.mockDevModeEnabled)
                        }
                        PendingDriveAction.MANUAL_BACKUP, PendingDriveAction.AUTO_BACKUP -> {
                            val staged = stagedAwaitingConsent
                            stagedAwaitingConsent = null
                            if (staged != null) {
                                executeStagedUploadWithToken(staged, outcome.accessToken, settings.mockDevModeEnabled)
                            }
                        }
                        PendingDriveAction.LIST_RESTORE -> {
                            fetchRemoteBackupsWithToken(outcome.accessToken, settings.mockDevModeEnabled)
                        }
                        null -> Unit
                    }
                }
                is DriveAuthOutcome.Error -> {
                    container.driveBackupEngine.cleanupStagedFile(stagedAwaitingConsent)
                    stagedAwaitingConsent = null
                    emitStatus(outcome.message, isError = true)
                }
                is DriveAuthOutcome.NeedsConsent -> {
                    container.driveBackupEngine.cleanupStagedFile(stagedAwaitingConsent)
                    stagedAwaitingConsent = null
                    emitStatus("Google Drive requires additional consent. Try connecting again.", isError = true)
                }
            }
        }
    }

    fun disconnectDrive(context: Context) {
        viewModelScope.launch {
            container.googleDriveAuthManager.clearCachedToken(context)
            container.settingsStore.updateDriveConnection(isConnected = false)
            container.driveBackupEngine.cleanupStagedFile(driveUiState.value.pendingGuardrailBackup)
            container.driveBackupEngine.cleanupStagedFile(stagedAwaitingConsent)
            stagedAwaitingConsent = null
            driveUiState.value = DriveBackupUiState()
            emitStatus("Disconnected from Google Drive.")
        }
    }

    fun saveDriveBackupPreferences(
        autoBackupEnabled: Boolean,
        warnOnCellular: Boolean,
        largeFilePromptMb: Int,
    ) {
        viewModelScope.launch {
            container.settingsStore.updateDriveBackupPreferences(
                autoBackupEnabled = autoBackupEnabled,
                warnOnCellular = warnOnCellular,
                largeFilePromptMb = largeFilePromptMb,
            )
            emitStatus("Google Drive backup rules saved.", sectionKey = "drive_backup")
        }
    }

    fun runManualDriveBackup(context: Context, bypassGuardrails: Boolean = false) {
        if (driveUiState.value.isWorking || isBusy.value) return
        viewModelScope.launch {
            driveUiState.value = driveUiState.value.copy(isWorking = true)
            try {
                val trackCount = container.rankerDao.getTrackCountOnce()
                if (trackCount <= 0) {
                    driveUiState.value = driveUiState.value.copy(isWorking = false)
                    emitStatus("Seed your Elo database before backing up to Google Drive.", isError = true)
                    return@launch
                }

                val staged = container.driveBackupEngine.stageBackup(isAutoTrigger = false)
                if (!staged.networkStatus.isOnline) {
                    container.driveBackupEngine.cleanupStagedFile(staged)
                    driveUiState.value = driveUiState.value.copy(isWorking = false)
                    emitStatus("You appear to be offline. Connect to a network to back up to Google Drive.", isError = true)
                    return@launch
                }

                if (!bypassGuardrails && staged.needsUserConfirmation) {
                    driveUiState.value = driveUiState.value.copy(
                        isWorking = false,
                        pendingGuardrailBackup = staged,
                    )
                    return@launch
                }

                authorizeAndUploadStaged(context, staged, PendingDriveAction.MANUAL_BACKUP)
            } catch (err: Exception) {
                driveUiState.value = driveUiState.value.copy(isWorking = false)
                emitStatus(err.message ?: "Google Drive backup failed.", isError = true)
            }
        }
    }

    /**
     * Triggered once per calendar day when the app opens/resumes. Runs silently when on unmetered
     * Wi-Fi and below the size threshold, or raises the Wi-Fi / large-file confirmation dialog.
     */
    fun checkAppOpenAutoBackup(context: Context) {
        val todayKey = DriveBackupEngine.formatDayKey(System.currentTimeMillis())
        if (lastAutoCheckDayKey == todayKey) return
        if (driveUiState.value.isWorking || driveUiState.value.pendingGuardrailBackup != null) return

        viewModelScope.launch {
            val eligible = runCatching { container.driveBackupEngine.isEligibleForDailyAutoBackup() }
                .getOrDefault(false)
            if (!eligible) {
                lastAutoCheckDayKey = todayKey
                return@launch
            }

            val settings = container.settingsStore.current()
            val net = container.driveBackupEngine.checkNetworkStatus()
            if (!settings.mockDevModeEnabled && !net.isOnline) {
                // Leave lastAutoCheckDayKey unset so it can retry once connectivity returns
                return@launch
            }

            lastAutoCheckDayKey = todayKey
            driveUiState.value = driveUiState.value.copy(isWorking = true)
            try {
                val staged = container.driveBackupEngine.stageBackup(isAutoTrigger = true)
                if (staged.needsUserConfirmation) {
                    driveUiState.value = driveUiState.value.copy(
                        isWorking = false,
                        pendingGuardrailBackup = staged,
                    )
                    return@launch
                }

                when (val outcome = container.googleDriveAuthManager.authorize(context, settings.mockDevModeEnabled)) {
                    is DriveAuthOutcome.Authorized -> {
                        executeStagedUploadWithToken(
                            staged = staged,
                            accessToken = outcome.accessToken,
                            mockDevModeEnabled = settings.mockDevModeEnabled,
                            silentOnSuccess = true,
                        )
                    }
                    is DriveAuthOutcome.NeedsConsent -> {
                        container.driveBackupEngine.cleanupStagedFile(staged)
                        driveUiState.value = driveUiState.value.copy(isWorking = false)
                        container.settingsStore.recordDrivePromptedDay(
                            dayKey = todayKey,
                            note = "Reconnect Google Drive in Settings to resume auto-backup",
                        )
                    }
                    is DriveAuthOutcome.Error -> {
                        container.driveBackupEngine.cleanupStagedFile(staged)
                        driveUiState.value = driveUiState.value.copy(isWorking = false)
                    }
                }
            } catch (_: Exception) {
                driveUiState.value = driveUiState.value.copy(isWorking = false)
            }
        }
    }

    fun confirmPendingDriveBackup(context: Context) {
        val staged = driveUiState.value.pendingGuardrailBackup ?: return
        driveUiState.value = driveUiState.value.copy(
            pendingGuardrailBackup = null,
            isWorking = true,
        )
        viewModelScope.launch {
            val action = if (staged.isAutoTrigger) {
                PendingDriveAction.AUTO_BACKUP
            } else {
                PendingDriveAction.MANUAL_BACKUP
            }
            authorizeAndUploadStaged(context, staged, action)
        }
    }

    fun dismissPendingDriveBackupForToday() {
        val staged = driveUiState.value.pendingGuardrailBackup ?: return
        container.driveBackupEngine.cleanupStagedFile(staged)
        driveUiState.value = driveUiState.value.copy(pendingGuardrailBackup = null)
        if (staged.isAutoTrigger) {
            val todayKey = DriveBackupEngine.formatDayKey(System.currentTimeMillis())
            val reason = when {
                staged.triggersLargeFilePrompt -> "waiting for Wi-Fi / large cellular backup"
                else -> "waiting for Wi-Fi"
            }
            viewModelScope.launch {
                container.settingsStore.recordDrivePromptedDay(
                    dayKey = todayKey,
                    note = "Auto-backup postponed ($reason)",
                )
            }
        }
    }

    fun openDriveRestorePicker(context: Context) {
        if (driveUiState.value.isWorking || driveUiState.value.isListingFiles) return
        viewModelScope.launch {
            driveUiState.value = driveUiState.value.copy(
                showRestorePicker = true,
                isListingFiles = true,
            )
            try {
                val settings = container.settingsStore.current()
                when (val outcome = container.googleDriveAuthManager.authorize(context, settings.mockDevModeEnabled)) {
                    is DriveAuthOutcome.Authorized -> {
                        fetchRemoteBackupsWithToken(outcome.accessToken, settings.mockDevModeEnabled)
                    }
                    is DriveAuthOutcome.NeedsConsent -> {
                        driveUiState.value = driveUiState.value.copy(
                            isListingFiles = false,
                            showRestorePicker = false,
                            pendingConsentIntent = outcome.intentSender,
                            pendingConsentAction = PendingDriveAction.LIST_RESTORE,
                        )
                    }
                    is DriveAuthOutcome.Error -> {
                        driveUiState.value = driveUiState.value.copy(
                            isListingFiles = false,
                            showRestorePicker = false,
                        )
                        emitStatus(outcome.message, isError = true)
                    }
                }
            } catch (err: Exception) {
                driveUiState.value = driveUiState.value.copy(
                    isListingFiles = false,
                    showRestorePicker = false,
                )
                emitStatus(err.message ?: "Unable to load Google Drive backups.", isError = true)
            }
        }
    }

    fun closeDriveRestorePicker() {
        driveUiState.value = driveUiState.value.copy(showRestorePicker = false)
    }

    fun selectDriveBackupForRestore(context: Context, file: DriveBackupFile) {
        if (isBusy.value || driveUiState.value.isWorking) return
        viewModelScope.launch {
            driveUiState.value = driveUiState.value.copy(
                showRestorePicker = false,
                isWorking = true,
            )
            isBusy.value = true
            try {
                val settings = container.settingsStore.current()
                when (val outcome = container.googleDriveAuthManager.authorize(context, settings.mockDevModeEnabled)) {
                    is DriveAuthOutcome.Authorized -> {
                        val preview = container.driveBackupEngine.downloadAndValidateBackup(
                            accessToken = outcome.accessToken,
                            file = file,
                            mockDevModeEnabled = settings.mockDevModeEnabled,
                        )
                        pendingImportPreview.value = preview
                    }
                    is DriveAuthOutcome.NeedsConsent -> {
                        emitStatus("Reconnect Google Drive in Settings before restoring.", isError = true)
                    }
                    is DriveAuthOutcome.Error -> {
                        emitStatus(outcome.message, isError = true)
                    }
                }
            } catch (err: Exception) {
                emitStatus(err.message ?: "Failed to download or validate cloud backup.", isError = true)
            } finally {
                driveUiState.value = driveUiState.value.copy(isWorking = false)
                isBusy.value = false
            }
        }
    }

    private suspend fun completeDriveConnect(accessToken: String, mockDevModeEnabled: Boolean) {
        try {
            val (email, _) = container.driveBackupEngine.verifyConnectionAndFolder(
                accessToken = accessToken,
                mockDevModeEnabled = mockDevModeEnabled,
            )
            driveUiState.value = driveUiState.value.copy(isWorking = false)
            val who = email?.let { " ($it)" }.orEmpty()
            emitStatus("Connected to Google Drive$who.")
        } catch (err: Exception) {
            driveUiState.value = driveUiState.value.copy(isWorking = false)
            emitStatus(err.message ?: "Failed to initialize Spotify Ranker Backups folder.", isError = true)
        }
    }

    private suspend fun authorizeAndUploadStaged(
        context: Context,
        staged: StagedDriveBackup,
        action: PendingDriveAction,
    ) {
        val settings = container.settingsStore.current()
        when (val outcome = container.googleDriveAuthManager.authorize(context, settings.mockDevModeEnabled)) {
            is DriveAuthOutcome.Authorized -> {
                executeStagedUploadWithToken(staged, outcome.accessToken, settings.mockDevModeEnabled)
            }
            is DriveAuthOutcome.NeedsConsent -> {
                stagedAwaitingConsent = staged
                driveUiState.value = driveUiState.value.copy(
                    isWorking = false,
                    pendingConsentIntent = outcome.intentSender,
                    pendingConsentAction = action,
                )
            }
            is DriveAuthOutcome.Error -> {
                container.driveBackupEngine.cleanupStagedFile(staged)
                driveUiState.value = driveUiState.value.copy(isWorking = false)
                emitStatus(outcome.message, isError = true)
            }
        }
    }

    private suspend fun executeStagedUploadWithToken(
        staged: StagedDriveBackup,
        accessToken: String,
        mockDevModeEnabled: Boolean,
        silentOnSuccess: Boolean = false,
    ) {
        try {
            val result = container.driveBackupEngine.uploadStagedBackup(
                staged = staged,
                accessToken = accessToken,
                mockDevModeEnabled = mockDevModeEnabled,
            )
            driveUiState.value = driveUiState.value.copy(isWorking = false)
            if (!silentOnSuccess) {
                val sizeStr = DriveBackupEngine.formatFileSize(result.uploadedFile.sizeBytes)
                val pruneStr = if (result.prunedOldCount > 0) {
                    " · cleaned ${result.prunedOldCount} old backup(s)"
                } else {
                    ""
                }
                emitStatus("Backed up $sizeStr to Google Drive$pruneStr.")
            }
        } catch (err: Exception) {
            driveUiState.value = driveUiState.value.copy(isWorking = false)
            if (!silentOnSuccess) {
                emitStatus(err.message ?: "Google Drive upload failed.", isError = true)
            }
        }
    }

    private suspend fun fetchRemoteBackupsWithToken(accessToken: String, mockDevModeEnabled: Boolean) {
        driveUiState.value = driveUiState.value.copy(
            showRestorePicker = true,
            isListingFiles = true,
        )
        try {
            val files = container.driveBackupEngine.listRemoteBackups(
                accessToken = accessToken,
                mockDevModeEnabled = mockDevModeEnabled,
            )
            driveUiState.value = driveUiState.value.copy(
                isListingFiles = false,
                remoteFiles = files,
            )
        } catch (err: Exception) {
            driveUiState.value = driveUiState.value.copy(
                isListingFiles = false,
                showRestorePicker = false,
            )
            emitStatus(err.message ?: "Failed to list Google Drive backups.", isError = true)
        }
    }

    fun setShowSecondaryStats(enabled: Boolean) {
        viewModelScope.launch {
            container.settingsStore.setShowSecondaryStats(enabled)
            emitStatus(
                if (enabled) {
                    "Showing secondary stats (RD, matches, plays) on Leaderboard cards."
                } else {
                    "Secondary leaderboard stats hidden — tap any row to inspect details."
                },
            )
        }
    }

    class Factory(private val container: AppContainer) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T =
            SettingsViewModel(container) as T
    }
}
