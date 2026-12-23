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
import com.example.data.store.EffectiveRotationConfig
import com.example.data.store.EloModifierRule
import com.example.data.store.ListenMoreConfig
import com.example.data.store.Phase3TuningConfig
import com.example.data.store.PlaylistConfig
import com.example.domain.BackupPreview
import com.example.domain.HistorySyncWorker
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

data class SettingsStatusFeedback(
    val id: Long,
    val message: String,
    val isError: Boolean = false,
    val sectionKey: String? = null,
)

data class SettingsUiState(
    val authState: SpotifyAuthState = SpotifyAuthState(),
    val settings: AppSettings = AppSettings(),
    val cacheSummary: CacheSummary = CacheSummary(),
    val trackCount: Int = 0,
    val isBusy: Boolean = false,
    val pendingImportPreview: BackupPreview? = null,
    val statusFeedback: SettingsStatusFeedback? = null,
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
    private val pendingImportPreview = MutableStateFlow<BackupPreview?>(null)
    private val statusFeedback = MutableStateFlow<SettingsStatusFeedback?>(null)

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
            statusFeedback = feedback,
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

    fun connectSpotify(activityContext: Context, clientId: String) {
        viewModelScope.launch {
            container.settingsStore.updateClientId(clientId)
            val result = container.authManager.launchSpotifyLogin(activityContext, clientId)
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
            emitStatus("Playlist IDs restored to defaults.")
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

    fun savePhase3Config(config: Phase3TuningConfig) {
        viewModelScope.launch {
            val sanitized = config.copy(
                momentumWeightW1 = config.momentumWeightW1.coerceIn(0.0, 200.0),
                overplayWeightW2 = 0.0,
                rediscoveryBoostWeight = 0.0,
                overplayLossShieldPct = config.overplayLossShieldPct.coerceIn(0.0, 90.0),
                overplayThresholdPlays = config.overplayThresholdPlays.coerceIn(1, 50),
                recencyWindowDays = config.recencyWindowDays.coerceIn(1, 3650),
                hysteresisBufferElo = config.hysteresisBufferElo.coerceIn(0.0, 200.0),
                minMatchesForTierMove = config.minMatchesForTierMove.coerceIn(1, 50),
            )
            container.settingsStore.updatePhase3Config(sanitized)
            emitStatus("Ranking & Tier Sync tuning saved.", sectionKey = "tuning")
        }
    }

    fun resetPhase3Defaults() {
        viewModelScope.launch {
            container.settingsStore.updatePhase3Config(Phase3TuningConfig())
            emitStatus("Ranking & Tier Sync tuning restored to defaults.")
        }
    }

    fun setBackgroundSyncMinutes(context: Context, minutes: Int) {
        viewModelScope.launch {
            container.settingsStore.updateBackgroundSyncMinutes(minutes)
            HistorySyncWorker.schedulePeriodic(context, minutes)
            if (minutes <= 0) {
                emitStatus("Background play sync turned off.")
            } else {
                emitStatus("Background play sync scheduled every ${minutes}m.")
            }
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
            emitStatus("Effective Score Rotation playlist & Top ${clean.topN} saved.", sectionKey = "effective_rotation")
        }
    }

    fun resetEffectiveRotationDefaults() {
        viewModelScope.launch {
            container.settingsStore.updateEffectiveRotationConfig(EffectiveRotationConfig())
            emitStatus("Effective Score Rotation restored to defaults.")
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
        viewModelScope.launch {
            container.mockDataProvider.reset()
            emitStatus("Mock playlists reset with audit discrepancies & modifiers.")
        }
    }

    fun setCacheModeEnabled(enabled: Boolean) {
        viewModelScope.launch {
            container.settingsStore.setCacheModeEnabled(enabled)
            if (enabled) {
                emitStatus("Developer Cache Mode enabled.")
            } else {
                emitStatus("Developer Cache Mode disabled.")
            }
        }
    }

    fun clearCachedPlaylists() {
        viewModelScope.launch {
            container.cacheStore.clearAll()
            emitStatus("Cleared local Developer Mode playlist cache.")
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
                        "${payload.rankingSessions.size} sessions to JSON.",
                )
            } catch (err: Exception) {
                emitStatus(err.message ?: "JSON export failed.", isError = true)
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

    fun dismissStatus() {
        statusFeedback.value = null
    }

    class Factory(private val container: AppContainer) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T =
            SettingsViewModel(container) as T
    }
}
