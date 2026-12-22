package com.example.ui.audit

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.work.WorkInfo
import androidx.work.WorkManager
import com.example.AppContainer
import com.example.data.api.SpotifyApiException
import com.example.data.auth.SpotifyAuthState
import com.example.data.store.AppSettings
import com.example.data.store.CacheSummary
import com.example.domain.AuditProgress
import com.example.domain.AuditResult
import com.example.domain.AuditWorker
import com.example.domain.DuplicateTrackDiscrepancy
import com.example.domain.ExtraTrackDiscrepancy
import com.example.domain.MissingTrackDiscrepancy
import com.example.domain.PlaylistAuditor
import com.example.domain.TierOption
import com.example.domain.VersionDuplicateGroup
import com.example.domain.VersionDuplicateOccurrence
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

enum class AuditFilterTab(val label: String) {
    ALL("All"),
    MISSING("Missing"),
    EXTRA("Extra"),
    DUPLICATES("Duplicates"),
    VERSION_DUPLICATES("Version Matches"),
}

data class AuditUiState(
    val authState: SpotifyAuthState = SpotifyAuthState(),
    val settings: AppSettings = AppSettings(),
    val cacheSummary: CacheSummary = CacheSummary(),
    val isRunning: Boolean = false,
    val progress: AuditProgress = AuditProgress(),
    val result: AuditResult? = null,
    val lastError: String? = null,
    val selectedTab: AuditFilterTab = AuditFilterTab.ALL,
    val searchQuery: String = "",
    val busyActionKey: String? = null,
    val feedbackMessage: String? = null,
    val isFeedbackError: Boolean = false,
    val needsWriteReconnect: Boolean = false,
)

class AuditViewModel(
    private val appContext: Context,
    private val container: AppContainer,
) : ViewModel() {

    private val selectedTab = MutableStateFlow(AuditFilterTab.ALL)
    private val searchQuery = MutableStateFlow("")
    private val busyActionKey = MutableStateFlow<String?>(null)
    private val feedbackState = MutableStateFlow<Pair<String?, Boolean>>(null to false)
    private val writeForbiddenFlag = MutableStateFlow(false)

    private val workInfoFlow = WorkManager.getInstance(appContext)
        .getWorkInfosForUniqueWorkFlow(AuditWorker.UNIQUE_WORK_NAME)

    private data class CoreFlows(
        val auth: SpotifyAuthState,
        val settings: AppSettings,
        val cache: CacheSummary,
        val snapshotResult: AuditResult?,
        val snapshotError: String?,
        val workInfos: List<WorkInfo>,
    )

    private data class LocalControls(
        val tab: AuditFilterTab,
        val query: String,
        val busyKey: String?,
        val feedback: Pair<String?, Boolean>,
        val writeForbidden: Boolean,
    )

    private val coreFlow = combine(
        container.authManager.authState,
        container.settingsStore.settingsFlow,
        container.cacheStore.summary,
        container.auditResultStore.snapshot,
        workInfoFlow,
    ) { auth, settings, cache, snapshot, workInfos ->
        CoreFlows(
            auth = auth,
            settings = settings,
            cache = cache,
            snapshotResult = snapshot.result,
            snapshotError = snapshot.lastError,
            workInfos = workInfos,
        )
    }

    private val localFlow = combine(
        selectedTab,
        searchQuery,
        busyActionKey,
        feedbackState,
        writeForbiddenFlag,
    ) { tab, query, busyKey, feedback, writeForbidden ->
        LocalControls(
            tab = tab,
            query = query,
            busyKey = busyKey,
            feedback = feedback,
            writeForbidden = writeForbidden,
        )
    }

    val uiState: StateFlow<AuditUiState> = combine(coreFlow, localFlow) { core, local ->
        val activeWork = core.workInfos.firstOrNull {
            it.state == WorkInfo.State.RUNNING || it.state == WorkInfo.State.ENQUEUED
        }
        val isRunning = activeWork != null
        val progress = if (activeWork != null) {
            val d = activeWork.progress
            AuditProgress(
                currentLabel = d.getString(AuditWorker.KEY_LABEL).orEmpty().ifBlank { "Starting audit…" },
                currentPage = d.getInt(AuditWorker.KEY_PAGE, 0),
                currentTracks = d.getInt(AuditWorker.KEY_TRACKS, 0),
                completedPlaylists = d.getInt(AuditWorker.KEY_COMPLETED, 0),
                totalPlaylists = d.getInt(AuditWorker.KEY_TOTAL, 6).coerceAtLeast(1),
                rateLimitNote = d.getString(AuditWorker.KEY_RATE_NOTE),
            )
        } else {
            AuditProgress()
        }

        AuditUiState(
            authState = core.auth,
            settings = core.settings,
            cacheSummary = core.cache,
            isRunning = isRunning,
            progress = progress,
            result = core.snapshotResult,
            lastError = core.snapshotError,
            selectedTab = local.tab,
            searchQuery = local.query,
            busyActionKey = local.busyKey,
            feedbackMessage = local.feedback.first,
            isFeedbackError = local.feedback.second,
            needsWriteReconnect = local.writeForbidden || (core.auth.isConnected && !core.auth.hasWriteScopes),
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = AuditUiState(),
    )

    fun runAudit() {
        val currentSettings = uiState.value.settings
        viewModelScope.launch {
            container.auditResultStore.clearError()
            feedbackState.value = null to false
            AuditWorker.enqueue(
                appContext,
                allowOffline = currentSettings.cacheModeEnabled || currentSettings.mockDevModeEnabled,
            )
        }
    }

    fun selectTab(tab: AuditFilterTab) {
        selectedTab.value = tab
    }

    fun updateSearchQuery(query: String) {
        searchQuery.value = query
    }

    fun dismissFeedback() {
        feedbackState.value = null to false
    }

    fun buildMarkdownReport(): String? {
        val res = uiState.value.result ?: return null
        return PlaylistAuditor.buildMarkdownReport(res)
    }

    fun fixAddMissing(item: MissingTrackDiscrepancy) {
        executeFix(actionKey = item.id) { token, settings ->
            if (settings.mockDevModeEnabled) {
                if (item.targetPlaylistId == null) {
                    container.mockDataProvider.addTrackToLikedSongs(item.track)
                } else {
                    container.mockDataProvider.addTrackToPlaylist(
                        item.targetPlaylistId,
                        item.track,
                        settings.playlistConfig,
                    )
                }
            } else {
                if (item.targetPlaylistId == null) {
                    container.apiClient.addTrackToLikedSongs(token!!, item.track)
                    container.cacheStore.appendTrack(container.cacheStore.likedKey(), item.track)
                } else {
                    container.apiClient.addTrackToPlaylist(token!!, item.targetPlaylistId, item.track)
                    container.cacheStore.appendTrack(
                        container.cacheStore.playlistKey(item.targetPlaylistId),
                        item.track,
                    )
                    container.snapshotCache.invalidate(item.targetPlaylistId)
                }
            }
            container.auditResultStore.updateResult { current ->
                current.copy(
                    missingFromCumulative = current.missingFromCumulative.filterNot { it.id == item.id },
                )
            }
            val mockTag = if (settings.mockDevModeEnabled) " (mock)" else ""
            "Added \"${item.track.name}\" to ${item.targetLabel}$mockTag"
        }
    }

    fun fixAddExtraToTier(item: ExtraTrackDiscrepancy, tier: TierOption) {
        executeFix(actionKey = "${item.id}:add:${tier.key}") { token, settings ->
            if (settings.mockDevModeEnabled) {
                container.mockDataProvider.addTrackToPlaylist(tier.playlistId, item.track, settings.playlistConfig)
            } else {
                container.apiClient.addTrackToPlaylist(token!!, tier.playlistId, item.track)
                container.cacheStore.appendTrack(
                    container.cacheStore.playlistKey(tier.playlistId),
                    item.track,
                )
                container.snapshotCache.invalidate(tier.playlistId)
            }
            container.auditResultStore.updateResult { current ->
                current.copy(
                    extraInCumulative = current.extraInCumulative.filterNot { extra ->
                        extra.track.id == item.track.id && extra.eligibleTiers.any { it.key == tier.key }
                    },
                )
            }
            val mockTag = if (settings.mockDevModeEnabled) " (mock)" else ""
            "Added \"${item.track.name}\" to ${tier.label}$mockTag"
        }
    }

    fun fixMoveExtraToTier(item: ExtraTrackDiscrepancy, targetTier: TierOption) {
        executeFix(actionKey = "${item.id}:move:${targetTier.key}") { token, settings ->
            val fromTiers = item.existingOtherTiers
            if (settings.mockDevModeEnabled) {
                container.mockDataProvider.addTrackToPlaylist(targetTier.playlistId, item.track, settings.playlistConfig)
                for (sourceTier in fromTiers) {
                    container.mockDataProvider.removeTrackFromPlaylist(
                        sourceTier.playlistId,
                        item.track,
                        settings.playlistConfig,
                    )
                }
            } else {
                container.apiClient.addTrackToPlaylist(token!!, targetTier.playlistId, item.track)
                container.cacheStore.appendTrack(
                    container.cacheStore.playlistKey(targetTier.playlistId),
                    item.track,
                )
                container.snapshotCache.invalidate(targetTier.playlistId)

                for (sourceTier in fromTiers) {
                    container.apiClient.removeTrackFromPlaylist(token, sourceTier.playlistId, item.track)
                    container.cacheStore.removeTrack(
                        container.cacheStore.playlistKey(sourceTier.playlistId),
                        item.track,
                    )
                    container.snapshotCache.invalidate(sourceTier.playlistId)
                }
            }

            val removedTierKeys = fromTiers.map { it.key }.toSet()
            container.auditResultStore.updateResult { current ->
                val remainingExtras = current.extraInCumulative.filterNot { extra ->
                    extra.track.id == item.track.id && extra.eligibleTiers.any { it.key == targetTier.key }
                }
                val remainingDups = current.duplicateAcrossTiers.mapNotNull { dup ->
                    if (dup.track.id != item.track.id) {
                        dup
                    } else {
                        val kept = dup.tiers.filterNot { it.key in removedTierKeys }
                        if (kept.size <= 1) null else dup.copy(tiers = kept)
                    }
                }
                current.copy(
                    extraInCumulative = remainingExtras,
                    duplicateAcrossTiers = remainingDups,
                )
            }
            val fromLabel = fromTiers.joinToString(", ") { it.label }
            val mockTag = if (settings.mockDevModeEnabled) " (mock)" else ""
            "Moved \"${item.track.name}\" from $fromLabel to ${targetTier.label}$mockTag"
        }
    }

    fun fixRemoveExtra(item: ExtraTrackDiscrepancy) {
        executeFix(actionKey = "${item.id}:remove") { token, settings ->
            if (settings.mockDevModeEnabled) {
                container.mockDataProvider.removeTrackFromPlaylist(
                    item.cumulativePlaylistId,
                    item.track,
                    settings.playlistConfig,
                )
            } else {
                container.apiClient.removeTrackFromPlaylist(token!!, item.cumulativePlaylistId, item.track)
                container.cacheStore.removeTrack(
                    container.cacheStore.playlistKey(item.cumulativePlaylistId),
                    item.track,
                )
                container.snapshotCache.invalidate(item.cumulativePlaylistId)
            }
            container.auditResultStore.updateResult { current ->
                current.copy(
                    extraInCumulative = current.extraInCumulative.filterNot { it.id == item.id },
                )
            }
            val mockTag = if (settings.mockDevModeEnabled) " (mock)" else ""
            "Removed \"${item.track.name}\" from ${item.cumulativeLabel}$mockTag"
        }
    }

    fun fixRemoveDuplicateFromTier(item: DuplicateTrackDiscrepancy, tier: TierOption) {
        executeFix(actionKey = "${item.id}:remove:${tier.key}") { token, settings ->
            if (settings.mockDevModeEnabled) {
                container.mockDataProvider.removeTrackFromPlaylist(tier.playlistId, item.track, settings.playlistConfig)
            } else {
                container.apiClient.removeTrackFromPlaylist(token!!, tier.playlistId, item.track)
                container.cacheStore.removeTrack(
                    container.cacheStore.playlistKey(tier.playlistId),
                    item.track,
                )
                container.snapshotCache.invalidate(tier.playlistId)
            }
            container.auditResultStore.updateResult { current ->
                val updated = current.duplicateAcrossTiers.mapNotNull { dup ->
                    if (dup.id != item.id) {
                        dup
                    } else {
                        val remainingTiers = dup.tiers.filterNot { it.key == tier.key }
                        if (remainingTiers.size <= 1) null else dup.copy(tiers = remainingTiers)
                    }
                }
                current.copy(duplicateAcrossTiers = updated)
            }
            val mockTag = if (settings.mockDevModeEnabled) " (mock)" else ""
            "Removed \"${item.track.name}\" from ${tier.label}$mockTag"
        }
    }

    fun fixRemoveVersionOccurrence(
        group: VersionDuplicateGroup,
        occurrence: VersionDuplicateOccurrence,
    ) {
        executeFix(actionKey = "${group.id}:remove:${occurrence.occurrenceId}") { token, settings ->
            if (settings.mockDevModeEnabled) {
                container.mockDataProvider.removeTrackFromPlaylist(
                    occurrence.tier.playlistId,
                    occurrence.track,
                    settings.playlistConfig,
                )
            } else {
                container.apiClient.removeTrackFromPlaylist(token!!, occurrence.tier.playlistId, occurrence.track)
                container.cacheStore.removeTrack(
                    container.cacheStore.playlistKey(occurrence.tier.playlistId),
                    occurrence.track,
                )
                container.snapshotCache.invalidate(occurrence.tier.playlistId)
            }
            container.auditResultStore.updateResult { current ->
                val updatedGroups = current.versionDuplicates.mapNotNull { g ->
                    if (g.id != group.id) {
                        g
                    } else {
                        val remaining = g.occurrences.filterNot { it.occurrenceId == occurrence.occurrenceId }
                        val distinctRemainingIds = remaining.map { it.track.id }.toSet()
                        if (distinctRemainingIds.size < 2) null else g.copy(occurrences = remaining)
                    }
                }
                current.copy(versionDuplicates = updatedGroups)
            }
            val mockTag = if (settings.mockDevModeEnabled) " (mock)" else ""
            "Removed \"${occurrence.track.name}\" from ${occurrence.tier.label}$mockTag"
        }
    }

    private fun executeFix(
        actionKey: String,
        block: suspend (accessToken: String?, settings: AppSettings) -> String,
    ) {
        if (busyActionKey.value != null) return
        viewModelScope.launch {
            busyActionKey.value = actionKey
            try {
                val settings = container.settingsStore.current()
                val token = if (settings.mockDevModeEnabled) {
                    null
                } else {
                    container.authManager.getValidAccessToken(settings.clientId)
                }
                val successMessage = block(token, settings)
                writeForbiddenFlag.value = false
                feedbackState.value = successMessage to false
            } catch (err: SpotifyApiException) {
                if (err.status == 403) {
                    writeForbiddenFlag.value = true
                }
                feedbackState.value = (err.message ?: "Spotify write action failed.") to true
            } catch (err: Exception) {
                feedbackState.value = (err.message ?: "Action failed.") to true
            } finally {
                busyActionKey.value = null
            }
        }
    }

    class Factory(
        private val appContext: Context,
        private val container: AppContainer,
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T =
            AuditViewModel(appContext, container) as T
    }
}
