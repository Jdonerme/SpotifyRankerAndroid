package com.example.ui.settings

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.example.AppContainer
import com.example.data.auth.SpotifyAuthState
import com.example.data.store.AppSettings
import com.example.data.store.CacheSummary
import com.example.data.store.EloModifierRule
import com.example.data.store.ListenMoreConfig
import com.example.data.store.Phase3TuningConfig
import com.example.data.store.PlaylistConfig
import com.example.domain.BackupPreview
import com.example.domain.HistorySyncWorker
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

data class SettingsUiState(
    val authState: SpotifyAuthState = SpotifyAuthState(),
    val settings: AppSettings = AppSettings(),
    val cacheSummary: CacheSummary = CacheSummary(),
    val trackCount: Int = 0,
    val isBusy: Boolean = false,
    val pendingImportPreview: BackupPreview? = null,
    val statusMessage: String? = null,
    val isStatusError: Boolean = false,
)

class SettingsViewModel(
    private val container: AppContainer,
) : ViewModel() {

    private val isBusy = MutableStateFlow(false)
    private val pendingImportPreview = MutableStateFlow<BackupPreview?>(null)
    private val statusFeedback = MutableStateFlow<Pair<String?, Boolean>>(null to false)

    private data class CoreSettings(
        val auth: SpotifyAuthState,
        val settings: AppSettings,
        val cache: CacheSummary,
        val tracks: Int,
    )

    private val coreFlow = combine(
        container.authManager.authState,
        container.settingsStore.settingsFlow,
        container.cacheStore.summary,
        container.rankerDao.observeTrackCount(),
    ) { auth, settings, cache, tracks ->
        CoreSettings(auth, settings, cache, tracks)
    }

    val uiState: StateFlow<SettingsUiState> = combine(
        coreFlow,
        isBusy,
        pendingImportPreview,
        statusFeedback,
    ) { core, busy, preview, feedback ->
        SettingsUiState(
            authState = core.auth,
            settings = core.settings,
            cacheSummary = core.cache,
            trackCount = core.tracks,
            isBusy = busy,
            pendingImportPreview = preview,
            statusMessage = feedback.first,
            isStatusError = feedback.second,
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = SettingsUiState(),
    )

    fun saveClientId(clientId: String) {
        viewModelScope.launch {
            container.settingsStore.updateClientId(clientId)
            statusFeedback.value = "Spotify Client ID saved." to false
        }
    }

    fun connectSpotify(activityContext: Context, clientId: String) {
        viewModelScope.launch {
            container.settingsStore.updateClientId(clientId)
            val result = container.authManager.launchSpotifyLogin(activityContext, clientId)
            result.onFailure { err ->
                statusFeedback.value = (err.message ?: "Unable to open Spotify login.") to true
            }
        }
    }

    fun disconnectSpotify() {
        container.authManager.disconnect()
        statusFeedback.value = "Disconnected from Spotify." to false
    }

    fun setTierCount(count: Int) {
        val clamped = count.coerceIn(1, 4)
        viewModelScope.launch {
            container.settingsStore.updateTierCount(clamped)
            statusFeedback.value = if (clamped == 1) {
                "1 Tier selected — Single-Playlist Mode active." to false
            } else {
                "$clamped-Tier Hierarchy selected — Audit, Tier Sync, and Modifiers enabled." to false
            }
        }
    }

    fun saveSinglePlaylistSettings(playlistId: String, seedStyle: String) {
        viewModelScope.launch {
            container.settingsStore.updateSinglePlaylistConfig(playlistId, seedStyle)
            statusFeedback.value = "Single playlist ID & seeding style saved." to false
        }
    }

    fun savePlaylistConfig(config: PlaylistConfig) {
        viewModelScope.launch {
            container.settingsStore.updatePlaylistConfig(config)
            statusFeedback.value = "Playlist IDs sanitized and saved." to false
        }
    }

    fun resetPlaylistDefaults() {
        viewModelScope.launch {
            container.settingsStore.updatePlaylistConfig(PlaylistConfig())
            statusFeedback.value = "Playlist IDs restored to defaults." to false
        }
    }

    fun upsertModifierRule(rule: EloModifierRule) {
        viewModelScope.launch {
            val clean = rule.sanitized()
            val current = container.settingsStore.current().modifierRules
            val exists = current.any { it.id == clean.id }
            val updated = if (exists) {
                current.map { if (it.id == clean.id) clean else it }
            } else {
                current + clean
            }
            container.settingsStore.updateModifierRules(updated)
            statusFeedback.value = if (exists) {
                "Updated modifier rule \"${clean.name}\"." to false
            } else {
                "Added modifier rule \"${clean.name}\"." to false
            }
        }
    }

    fun deleteModifierRule(ruleId: String) {
        viewModelScope.launch {
            val current = container.settingsStore.current().modifierRules
            val removed = current.firstOrNull { it.id == ruleId }
            val updated = current.filterNot { it.id == ruleId }
            container.settingsStore.updateModifierRules(updated)
            statusFeedback.value = "Removed modifier rule \"${removed?.name ?: "Rule"}\"." to false
        }
    }

    fun resetModifierRulesToDefaults() {
        viewModelScope.launch {
            container.settingsStore.updateModifierRules(EloModifierRule.defaultRules())
            statusFeedback.value = "Elo modifier rules restored to defaults." to false
        }
    }

    fun savePhase3Config(config: Phase3TuningConfig) {
        viewModelScope.launch {
            val sanitized = config.copy(
                momentumWeightW1 = config.momentumWeightW1.coerceIn(0.0, 200.0),
                overplayWeightW2 = 0.0,
                rediscoveryBoostWeight = 0.0,
                overplayLossShieldPct = config.overplayLossShieldPct.coerceIn(0.0, 90.0),
                overplayThresholdPlays = config.overplayThresholdPlays.coerceIn(1, 50),
                recencyWindowDays = config.recencyWindowDays.coerceIn(1, 365),
                hysteresisBufferElo = config.hysteresisBufferElo.coerceIn(0.0, 200.0),
                minMatchesForTierMove = config.minMatchesForTierMove.coerceIn(1, 50),
            )
            container.settingsStore.updatePhase3Config(sanitized)
            statusFeedback.value = "Ranking & Tier Sync tuning saved (applies immediately)." to false
        }
    }

    fun resetPhase3Defaults() {
        viewModelScope.launch {
            container.settingsStore.updatePhase3Config(Phase3TuningConfig())
            statusFeedback.value = "Ranking & Tier Sync tuning restored to defaults." to false
        }
    }

    fun setBackgroundSyncMinutes(context: Context, minutes: Int) {
        viewModelScope.launch {
            container.settingsStore.updateBackgroundSyncMinutes(minutes)
            HistorySyncWorker.schedulePeriodic(context, minutes)
            statusFeedback.value = if (minutes <= 0) {
                "Background play sync turned off (manual sync in Rank tab still works)." to false
            } else {
                "Background play sync scheduled every ${minutes}m." to false
            }
        }
    }

    fun saveListenMoreConfig(config: ListenMoreConfig) {
        viewModelScope.launch {
            container.settingsStore.updateListenMoreConfig(config)
            statusFeedback.value = "Discovery Queue playlist & rules saved." to false
        }
    }

    fun resetListenMoreDefaults() {
        viewModelScope.launch {
            container.settingsStore.updateListenMoreConfig(ListenMoreConfig())
            statusFeedback.value = "Discovery Queue rules restored to defaults." to false
        }
    }

    fun setMockDevModeEnabled(enabled: Boolean) {
        viewModelScope.launch {
            container.settingsStore.setMockDevModeEnabled(enabled)
            statusFeedback.value = if (enabled) {
                "Offline Mock Dev Mode ON — Audits, fixes, and Elo seeding now use local mock data (0 API calls)." to false
            } else {
                "Offline Mock Dev Mode OFF — Switched back to live Spotify API." to false
            }
        }
    }

    fun setFreezeLocalDb(enabled: Boolean) {
        viewModelScope.launch {
            container.settingsStore.setFreezeLocalDb(enabled)
            statusFeedback.value = if (enabled) {
                "Local Room DB frozen — re-seeding is locked." to false
            } else {
                "Local Room DB unlocked — re-seeding enabled." to false
            }
        }
    }

    fun resetMockDataset() {
        viewModelScope.launch {
            container.mockDataProvider.reset()
            statusFeedback.value = "Mock playlists reset with intentional audit discrepancies & modifiers." to false
        }
    }

    fun setCacheModeEnabled(enabled: Boolean) {
        viewModelScope.launch {
            container.settingsStore.setCacheModeEnabled(enabled)
        }
    }

    fun clearCachedPlaylists() {
        viewModelScope.launch {
            container.cacheStore.clearAll()
            statusFeedback.value = "Cleared local Developer Mode playlist cache." to false
        }
    }

    fun exportDatabaseToUri(contentResolver: ContentResolver, uri: Uri) {
        if (isBusy.value) return
        viewModelScope.launch {
            isBusy.value = true
            try {
                val payload = container.backupManager.exportToUri(contentResolver, uri)
                statusFeedback.value =
                    "Exported ${payload.tracks.size} tracks, ${payload.playEvents.size} play events, " +
                        "${payload.rankingSessions.size} sessions to JSON." to false
            } catch (err: Exception) {
                statusFeedback.value = (err.message ?: "JSON export failed.") to true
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
                statusFeedback.value = (err.message ?: "Could not parse backup JSON.") to true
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
                pendingImportPreview.value = null
                statusFeedback.value =
                    "Restored ${preview.trackCount} tracks, ${preview.playEventCount} play events, " +
                        "and playlist settings from backup." to false
            } catch (err: Exception) {
                statusFeedback.value = (err.message ?: "Database restore failed.") to true
            } finally {
                isBusy.value = false
            }
        }
    }

    fun dismissStatus() {
        statusFeedback.value = null to false
    }

    class Factory(private val container: AppContainer) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T =
            SettingsViewModel(container) as T
    }
}
