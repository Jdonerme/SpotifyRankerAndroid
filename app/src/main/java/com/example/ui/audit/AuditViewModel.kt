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
import com.example.data.store.StagedAuditAction
import com.example.data.store.StagedEditOp
import com.example.data.store.StagedTrackOp
import com.example.domain.AuditProgress
import com.example.domain.AuditResult
import com.example.domain.AuditWorker
import com.example.domain.DuplicateTrackDiscrepancy
import com.example.domain.ExtraTrackDiscrepancy
import com.example.domain.LibrarySyncDiff
import com.example.domain.MissingTrackDiscrepancy
import com.example.domain.PlaylistAuditor
import com.example.domain.StagedAuditCommitEngine
import com.example.domain.StagedCommitPlan
import com.example.domain.StagedCommitProgress
import com.example.domain.TierOption
import com.example.domain.VersionDuplicateGroup
import com.example.domain.VersionDuplicateOccurrence
import com.example.ui.components.LibrarySyncUiState
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.mapLatest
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
    val stagedActions: List<StagedAuditAction> = emptyList(),
    val stagedCommitPlan: StagedCommitPlan = StagedAuditCommitEngine.buildCommitPlan(emptyList()),
    val isCommittingStaged: Boolean = false,
    val commitProgress: StagedCommitProgress = StagedCommitProgress(),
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
    private val isCommittingStaged = MutableStateFlow(false)
    private val commitProgressState = MutableStateFlow(StagedCommitProgress())
    private val librarySyncRefreshTrigger = MutableStateFlow(0L)
    private val _librarySyncState = MutableStateFlow(LibrarySyncUiState())
    val librarySyncState: StateFlow<LibrarySyncUiState> = _librarySyncState.asStateFlow()

    @OptIn(ExperimentalCoroutinesApi::class)
    val postAuditDriftDiff: StateFlow<LibrarySyncDiff?> = combine(
        container.auditResultStore.snapshot,
        container.settingsStore.settingsFlow,
        container.rankerDao.observeTrackCount(),
        container.cacheStore.summary,
        librarySyncRefreshTrigger,
    ) { snapshot, settings, trackCount, _, _ ->
        Triple(snapshot.result, settings, trackCount)
    }.mapLatest { (auditResult, settings, trackCount) ->
        if (auditResult == null || auditResult.isPartial || settings.isSinglePlaylistMode || trackCount == 0) {
            null
        } else {
            runCatching {
                container.librarySyncEngine.computeDiffFromLocalCacheOnly(settings)
            }.getOrNull()?.takeIf { it.hasVisibleChanges }
        }
    }.flowOn(Dispatchers.IO).stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = null,
    )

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

    private data class StagedControls(
        val actions: List<StagedAuditAction>,
        val isCommitting: Boolean,
        val progress: StagedCommitProgress,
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

    private val stagedFlow = combine(
        container.stagedAuditCommitStore.actions,
        isCommittingStaged,
        commitProgressState,
    ) { actions, committing, progress ->
        StagedControls(
            actions = actions,
            isCommitting = committing,
            progress = progress,
        )
    }

    val uiState: StateFlow<AuditUiState> = combine(coreFlow, localFlow, stagedFlow) { core, local, staged ->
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
            stagedActions = staged.actions,
            stagedCommitPlan = StagedAuditCommitEngine.buildCommitPlan(staged.actions),
            isCommittingStaged = staged.isCommitting,
            commitProgress = staged.progress,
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
            val summary = "Add \"${item.track.name}\" to ${item.targetLabel}"
            when {
                settings.mockDevModeEnabled -> {
                    if (item.targetPlaylistId == null) {
                        container.mockDataProvider.addTrackToLikedSongs(item.track)
                    } else {
                        container.mockDataProvider.addTrackToPlaylist(
                            item.targetPlaylistId,
                            item.track,
                            settings.playlistConfig,
                        )
                    }
                }
                settings.cacheModeEnabled -> {
                    if (item.targetPlaylistId == null) {
                        container.cacheStore.appendTrack(container.cacheStore.likedKey(), item.track)
                    } else {
                        container.cacheStore.appendTrack(
                            container.cacheStore.playlistKey(item.targetPlaylistId),
                            item.track,
                        )
                    }
                    val stagedOp = StagedTrackOp(
                        op = if (item.targetPlaylistId == null) {
                            StagedEditOp.ADD_TO_LIKED_SONGS
                        } else {
                            StagedEditOp.ADD_TO_PLAYLIST
                        },
                        targetPlaylistId = item.targetPlaylistId,
                        targetLabel = item.targetLabel,
                        track = item.track,
                    )
                    container.stagedAuditCommitStore.enqueue(
                        StagedAuditAction(
                            id = UUID.randomUUID().toString(),
                            summary = summary,
                            operations = listOf(stagedOp),
                        ),
                    )
                }
                else -> {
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
            }
            container.auditResultStore.updateResult { current ->
                current.copy(
                    missingFromCumulative = current.missingFromCumulative.filterNot { it.id == item.id },
                )
            }
            when {
                settings.mockDevModeEnabled -> "Added \"${item.track.name}\" to ${item.targetLabel} (mock)"
                settings.cacheModeEnabled -> "Staged: $summary (${container.stagedAuditCommitStore.actions.value.size} pending)"
                else -> "Added \"${item.track.name}\" to ${item.targetLabel}"
            }
        }
    }

    fun fixMoveMissingToTier(
        item: MissingTrackDiscrepancy,
        targetTier: TierOption,
        resolvedSourceTiers: List<TierOption> = item.sourceTierOptions,
    ) {
        val fromTiers = resolvedSourceTiers.ifEmpty { item.sourceTierOptions }.filter { it.key != targetTier.key }
        if (fromTiers.isEmpty()) return

        executeFix(actionKey = "${item.id}:move:${targetTier.key}") { token, settings ->
            val fromLabel = fromTiers.joinToString(", ") { it.label }
            val summary = "Move \"${item.track.name}\" from $fromLabel to ${targetTier.label}"

            when {
                settings.mockDevModeEnabled -> {
                    container.mockDataProvider.addTrackToPlaylist(
                        targetTier.playlistId,
                        item.track,
                        settings.playlistConfig,
                    )
                    for (sourceTier in fromTiers) {
                        container.mockDataProvider.removeTrackFromPlaylist(
                            sourceTier.playlistId,
                            item.track,
                            settings.playlistConfig,
                        )
                    }
                }
                settings.cacheModeEnabled -> {
                    container.cacheStore.appendTrack(
                        container.cacheStore.playlistKey(targetTier.playlistId),
                        item.track,
                    )
                    val ops = buildList {
                        add(
                            StagedTrackOp(
                                op = StagedEditOp.ADD_TO_PLAYLIST,
                                targetPlaylistId = targetTier.playlistId,
                                targetLabel = targetTier.label,
                                track = item.track,
                            ),
                        )
                        for (sourceTier in fromTiers) {
                            container.cacheStore.removeTrack(
                                container.cacheStore.playlistKey(sourceTier.playlistId),
                                item.track,
                            )
                            add(
                                StagedTrackOp(
                                    op = StagedEditOp.REMOVE_FROM_PLAYLIST,
                                    targetPlaylistId = sourceTier.playlistId,
                                    targetLabel = sourceTier.label,
                                    track = item.track,
                                ),
                            )
                        }
                    }
                    container.stagedAuditCommitStore.enqueue(
                        StagedAuditAction(
                            id = UUID.randomUUID().toString(),
                            summary = summary,
                            operations = ops,
                        ),
                    )
                }
                else -> {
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
            }

            val removedTierKeys = fromTiers.map { it.key }.toSet()
            container.auditResultStore.updateResult { current ->
                val remainingMissing = current.missingFromCumulative.mapNotNull { m ->
                    val resolved = m.id == item.id || (
                        m.track.id == item.track.id && (
                            (targetTier.key == "tier3" && m.targetRoleKey == "cumulative12") ||
                                (targetTier.key == "tier4" && (m.targetRoleKey == "cumulative12" || m.targetRoleKey == "cumulative13"))
                            )
                        )
                    if (resolved) {
                        null
                    } else if (m.track.id == item.track.id) {
                        val updatedOpts = (m.sourceTierOptions.filterNot { it.key in removedTierKeys } + targetTier)
                            .distinctBy { it.key }
                        m.copy(
                            sourceTierOptions = updatedOpts,
                            sourceTiers = updatedOpts.map { it.label },
                        )
                    } else {
                        m
                    }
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
                    missingFromCumulative = remainingMissing,
                    duplicateAcrossTiers = remainingDups,
                )
            }

            when {
                settings.mockDevModeEnabled -> "Moved \"${item.track.name}\" from $fromLabel to ${targetTier.label} (mock)"
                settings.cacheModeEnabled -> "Staged: $summary (${container.stagedAuditCommitStore.actions.value.size} pending)"
                else -> "Moved \"${item.track.name}\" from $fromLabel to ${targetTier.label}"
            }
        }
    }

    fun fixRemoveMissingFromSourceTiers(
        item: MissingTrackDiscrepancy,
        resolvedSourceTiers: List<TierOption> = item.sourceTierOptions,
    ) {
        val fromTiers = resolvedSourceTiers.ifEmpty { item.sourceTierOptions }
        if (fromTiers.isEmpty()) return

        executeFix(actionKey = "${item.id}:remove_source") { token, settings ->
            val fromLabel = fromTiers.joinToString(", ") { it.label }
            val summary = "Remove \"${item.track.name}\" from $fromLabel"

            when {
                settings.mockDevModeEnabled -> {
                    for (sourceTier in fromTiers) {
                        container.mockDataProvider.removeTrackFromPlaylist(
                            sourceTier.playlistId,
                            item.track,
                            settings.playlistConfig,
                        )
                    }
                }
                settings.cacheModeEnabled -> {
                    val ops = fromTiers.map { sourceTier ->
                        container.cacheStore.removeTrack(
                            container.cacheStore.playlistKey(sourceTier.playlistId),
                            item.track,
                        )
                        StagedTrackOp(
                            op = StagedEditOp.REMOVE_FROM_PLAYLIST,
                            targetPlaylistId = sourceTier.playlistId,
                            targetLabel = sourceTier.label,
                            track = item.track,
                        )
                    }
                    container.stagedAuditCommitStore.enqueue(
                        StagedAuditAction(
                            id = UUID.randomUUID().toString(),
                            summary = summary,
                            operations = ops,
                        ),
                    )
                }
                else -> {
                    for (sourceTier in fromTiers) {
                        container.apiClient.removeTrackFromPlaylist(token!!, sourceTier.playlistId, item.track)
                        container.cacheStore.removeTrack(
                            container.cacheStore.playlistKey(sourceTier.playlistId),
                            item.track,
                        )
                        container.snapshotCache.invalidate(sourceTier.playlistId)
                    }
                }
            }

            val removedTierKeys = fromTiers.map { it.key }.toSet()
            container.auditResultStore.updateResult { current ->
                val remainingMissing = current.missingFromCumulative.mapNotNull { m ->
                    if (m.id == item.id) {
                        null
                    } else if (m.track.id == item.track.id) {
                        val keptOpts = m.sourceTierOptions.filterNot { it.key in removedTierKeys }
                        if (m.sourceTierOptions.isNotEmpty() && keptOpts.isEmpty()) {
                            null
                        } else if (keptOpts.size != m.sourceTierOptions.size) {
                            m.copy(
                                sourceTierOptions = keptOpts,
                                sourceTiers = keptOpts.map { it.label },
                            )
                        } else {
                            m
                        }
                    } else {
                        m
                    }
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
                    missingFromCumulative = remainingMissing,
                    duplicateAcrossTiers = remainingDups,
                )
            }

            when {
                settings.mockDevModeEnabled -> "Removed \"${item.track.name}\" from $fromLabel (mock)"
                settings.cacheModeEnabled -> "Staged: $summary (${container.stagedAuditCommitStore.actions.value.size} pending)"
                else -> "Removed \"${item.track.name}\" from $fromLabel"
            }
        }
    }

    fun fixAddExtraToTier(item: ExtraTrackDiscrepancy, tier: TierOption) {
        executeFix(actionKey = "${item.id}:add:${tier.key}") { token, settings ->
            val summary = "Add \"${item.track.name}\" to ${tier.label}"
            when {
                settings.mockDevModeEnabled -> {
                    container.mockDataProvider.addTrackToPlaylist(tier.playlistId, item.track, settings.playlistConfig)
                }
                settings.cacheModeEnabled -> {
                    container.cacheStore.appendTrack(
                        container.cacheStore.playlistKey(tier.playlistId),
                        item.track,
                    )
                    container.stagedAuditCommitStore.enqueue(
                        StagedAuditAction(
                            id = UUID.randomUUID().toString(),
                            summary = summary,
                            operations = listOf(
                                StagedTrackOp(
                                    op = StagedEditOp.ADD_TO_PLAYLIST,
                                    targetPlaylistId = tier.playlistId,
                                    targetLabel = tier.label,
                                    track = item.track,
                                ),
                            ),
                        ),
                    )
                }
                else -> {
                    container.apiClient.addTrackToPlaylist(token!!, tier.playlistId, item.track)
                    container.cacheStore.appendTrack(
                        container.cacheStore.playlistKey(tier.playlistId),
                        item.track,
                    )
                    container.snapshotCache.invalidate(tier.playlistId)
                }
            }
            container.auditResultStore.updateResult { current ->
                current.copy(
                    extraInCumulative = current.extraInCumulative.filterNot { extra ->
                        extra.track.id == item.track.id && extra.eligibleTiers.any { it.key == tier.key }
                    },
                )
            }
            when {
                settings.mockDevModeEnabled -> "Added \"${item.track.name}\" to ${tier.label} (mock)"
                settings.cacheModeEnabled -> "Staged: $summary (${container.stagedAuditCommitStore.actions.value.size} pending)"
                else -> "Added \"${item.track.name}\" to ${tier.label}"
            }
        }
    }

    fun fixMoveExtraToTier(item: ExtraTrackDiscrepancy, targetTier: TierOption) {
        executeFix(actionKey = "${item.id}:move:${targetTier.key}") { token, settings ->
            val fromTiers = item.existingOtherTiers
            val fromLabel = fromTiers.joinToString(", ") { it.label }
            val summary = "Move \"${item.track.name}\" from $fromLabel to ${targetTier.label}"

            when {
                settings.mockDevModeEnabled -> {
                    container.mockDataProvider.addTrackToPlaylist(targetTier.playlistId, item.track, settings.playlistConfig)
                    for (sourceTier in fromTiers) {
                        container.mockDataProvider.removeTrackFromPlaylist(
                            sourceTier.playlistId,
                            item.track,
                            settings.playlistConfig,
                        )
                    }
                }
                settings.cacheModeEnabled -> {
                    container.cacheStore.appendTrack(
                        container.cacheStore.playlistKey(targetTier.playlistId),
                        item.track,
                    )
                    val ops = buildList {
                        add(
                            StagedTrackOp(
                                op = StagedEditOp.ADD_TO_PLAYLIST,
                                targetPlaylistId = targetTier.playlistId,
                                targetLabel = targetTier.label,
                                track = item.track,
                            ),
                        )
                        for (sourceTier in fromTiers) {
                            container.cacheStore.removeTrack(
                                container.cacheStore.playlistKey(sourceTier.playlistId),
                                item.track,
                            )
                            add(
                                StagedTrackOp(
                                    op = StagedEditOp.REMOVE_FROM_PLAYLIST,
                                    targetPlaylistId = sourceTier.playlistId,
                                    targetLabel = sourceTier.label,
                                    track = item.track,
                                ),
                            )
                        }
                    }
                    container.stagedAuditCommitStore.enqueue(
                        StagedAuditAction(
                            id = UUID.randomUUID().toString(),
                            summary = summary,
                            operations = ops,
                        ),
                    )
                }
                else -> {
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
            when {
                settings.mockDevModeEnabled -> "Moved \"${item.track.name}\" from $fromLabel to ${targetTier.label} (mock)"
                settings.cacheModeEnabled -> "Staged: $summary (${container.stagedAuditCommitStore.actions.value.size} pending)"
                else -> "Moved \"${item.track.name}\" from $fromLabel to ${targetTier.label}"
            }
        }
    }

    fun fixRemoveExtra(item: ExtraTrackDiscrepancy) {
        executeFix(actionKey = "${item.id}:remove") { token, settings ->
            val summary = "Remove \"${item.track.name}\" from ${item.cumulativeLabel}"
            when {
                settings.mockDevModeEnabled -> {
                    container.mockDataProvider.removeTrackFromPlaylist(
                        item.cumulativePlaylistId,
                        item.track,
                        settings.playlistConfig,
                    )
                }
                settings.cacheModeEnabled -> {
                    container.cacheStore.removeTrack(
                        container.cacheStore.playlistKey(item.cumulativePlaylistId),
                        item.track,
                    )
                    container.stagedAuditCommitStore.enqueue(
                        StagedAuditAction(
                            id = UUID.randomUUID().toString(),
                            summary = summary,
                            operations = listOf(
                                StagedTrackOp(
                                    op = StagedEditOp.REMOVE_FROM_PLAYLIST,
                                    targetPlaylistId = item.cumulativePlaylistId,
                                    targetLabel = item.cumulativeLabel,
                                    track = item.track,
                                ),
                            ),
                        ),
                    )
                }
                else -> {
                    container.apiClient.removeTrackFromPlaylist(token!!, item.cumulativePlaylistId, item.track)
                    container.cacheStore.removeTrack(
                        container.cacheStore.playlistKey(item.cumulativePlaylistId),
                        item.track,
                    )
                    container.snapshotCache.invalidate(item.cumulativePlaylistId)
                }
            }
            container.auditResultStore.updateResult { current ->
                current.copy(
                    extraInCumulative = current.extraInCumulative.filterNot { it.id == item.id },
                )
            }
            when {
                settings.mockDevModeEnabled -> "Removed \"${item.track.name}\" from ${item.cumulativeLabel} (mock)"
                settings.cacheModeEnabled -> "Staged: $summary (${container.stagedAuditCommitStore.actions.value.size} pending)"
                else -> "Removed \"${item.track.name}\" from ${item.cumulativeLabel}"
            }
        }
    }

    fun fixRemoveDuplicateFromTier(item: DuplicateTrackDiscrepancy, tier: TierOption) {
        executeFix(actionKey = "${item.id}:remove:${tier.key}") { token, settings ->
            val summary = "Remove \"${item.track.name}\" from ${tier.label}"
            when {
                settings.mockDevModeEnabled -> {
                    container.mockDataProvider.removeTrackFromPlaylist(tier.playlistId, item.track, settings.playlistConfig)
                }
                settings.cacheModeEnabled -> {
                    container.cacheStore.removeTrack(
                        container.cacheStore.playlistKey(tier.playlistId),
                        item.track,
                    )
                    container.stagedAuditCommitStore.enqueue(
                        StagedAuditAction(
                            id = UUID.randomUUID().toString(),
                            summary = summary,
                            operations = listOf(
                                StagedTrackOp(
                                    op = StagedEditOp.REMOVE_FROM_PLAYLIST,
                                    targetPlaylistId = tier.playlistId,
                                    targetLabel = tier.label,
                                    track = item.track,
                                ),
                            ),
                        ),
                    )
                }
                else -> {
                    container.apiClient.removeTrackFromPlaylist(token!!, tier.playlistId, item.track)
                    container.cacheStore.removeTrack(
                        container.cacheStore.playlistKey(tier.playlistId),
                        item.track,
                    )
                    container.snapshotCache.invalidate(tier.playlistId)
                }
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
            when {
                settings.mockDevModeEnabled -> "Removed \"${item.track.name}\" from ${tier.label} (mock)"
                settings.cacheModeEnabled -> "Staged: $summary (${container.stagedAuditCommitStore.actions.value.size} pending)"
                else -> "Removed \"${item.track.name}\" from ${tier.label}"
            }
        }
    }

    fun fixRemoveVersionOccurrence(
        group: VersionDuplicateGroup,
        occurrence: VersionDuplicateOccurrence,
    ) {
        executeFix(actionKey = "${group.id}:remove:${occurrence.occurrenceId}") { token, settings ->
            val summary = "Remove \"${occurrence.track.name}\" from ${occurrence.tier.label}"
            when {
                settings.mockDevModeEnabled -> {
                    container.mockDataProvider.removeTrackFromPlaylist(
                        occurrence.tier.playlistId,
                        occurrence.track,
                        settings.playlistConfig,
                    )
                }
                settings.cacheModeEnabled -> {
                    container.cacheStore.removeTrack(
                        container.cacheStore.playlistKey(occurrence.tier.playlistId),
                        occurrence.track,
                    )
                    container.stagedAuditCommitStore.enqueue(
                        StagedAuditAction(
                            id = UUID.randomUUID().toString(),
                            summary = summary,
                            operations = listOf(
                                StagedTrackOp(
                                    op = StagedEditOp.REMOVE_FROM_PLAYLIST,
                                    targetPlaylistId = occurrence.tier.playlistId,
                                    targetLabel = occurrence.tier.label,
                                    track = occurrence.track,
                                ),
                            ),
                        ),
                    )
                }
                else -> {
                    container.apiClient.removeTrackFromPlaylist(token!!, occurrence.tier.playlistId, occurrence.track)
                    container.cacheStore.removeTrack(
                        container.cacheStore.playlistKey(occurrence.tier.playlistId),
                        occurrence.track,
                    )
                    container.snapshotCache.invalidate(occurrence.tier.playlistId)
                }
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
            when {
                settings.mockDevModeEnabled -> "Removed \"${occurrence.track.name}\" from ${occurrence.tier.label} (mock)"
                settings.cacheModeEnabled -> "Staged: $summary (${container.stagedAuditCommitStore.actions.value.size} pending)"
                else -> "Removed \"${occurrence.track.name}\" from ${occurrence.tier.label}"
            }
        }
    }

    fun commitStagedEdits() {
        if (isCommittingStaged.value || busyActionKey.value != null) return
        viewModelScope.launch {
            isCommittingStaged.value = true
            commitProgressState.value = StagedCommitProgress(currentStepLabel = "Preparing bulk commit…")
            feedbackState.value = null to false
            try {
                val settings = container.settingsStore.current()
                val plan = StagedAuditCommitEngine.buildCommitPlan(container.stagedAuditCommitStore.actions.value)
                if (plan.rawActionCount == 0) {
                    feedbackState.value = "No staged edits to commit." to false
                    return@launch
                }
                if (plan.totalNetOps == 0) {
                    container.stagedAuditCommitStore.clear()
                    feedbackState.value = "Staged edits cancelled each other out — queue cleared (0 Spotify API calls)." to false
                    return@launch
                }

                val token = container.authManager.getValidAccessToken(settings.clientId)
                val outcome = container.stagedAuditCommitEngine.commitAllStaged(
                    accessToken = token,
                    onProgress = { progress -> commitProgressState.value = progress },
                )
                if (outcome.isFullSuccess) {
                    writeForbiddenFlag.value = false
                    feedbackState.value =
                        "Committed ${outcome.committedTrackOps} track update(s) to Spotify in ${outcome.apiCallsMade} batched API call(s)." to false
                } else {
                    if (outcome.errorStatus == 403) {
                        writeForbiddenFlag.value = true
                    }
                    val partialNote = if (outcome.committedTrackOps > 0) {
                        " (${outcome.committedTrackOps} update(s) succeeded; ${outcome.remainingActionsCount} action(s) remain staged to retry.)"
                    } else {
                        " (${outcome.remainingActionsCount} action(s) remain staged.)"
                    }
                    feedbackState.value = "${outcome.errorMessage ?: "Bulk commit failed."}$partialNote" to true
                }
            } catch (err: SpotifyApiException) {
                if (err.status == 403) {
                    writeForbiddenFlag.value = true
                }
                feedbackState.value = (err.message ?: "Spotify bulk commit failed.") to true
            } catch (err: Exception) {
                feedbackState.value = (err.message ?: "Bulk commit failed.") to true
            } finally {
                isCommittingStaged.value = false
                commitProgressState.value = StagedCommitProgress()
            }
        }
    }

    fun undoLastStagedEdit() {
        if (isCommittingStaged.value || busyActionKey.value != null) return
        viewModelScope.launch {
            val popped = container.stagedAuditCommitStore.popLast() ?: return@launch
            container.stagedAuditCommitEngine.reverseActionInCache(popped)
            val settings = container.settingsStore.current()
            if (settings.cacheModeEnabled && !settings.mockDevModeEnabled) {
                AuditWorker.enqueue(appContext, allowOffline = true)
            }
            feedbackState.value = "Undid staged edit: ${popped.summary}" to false
        }
    }

    fun discardAllStagedEdits() {
        if (isCommittingStaged.value || busyActionKey.value != null) return
        viewModelScope.launch {
            val removed = container.stagedAuditCommitStore.clear()
            if (removed.isEmpty()) return@launch
            for (action in removed.asReversed()) {
                container.stagedAuditCommitEngine.reverseActionInCache(action)
            }
            val settings = container.settingsStore.current()
            if (settings.cacheModeEnabled && !settings.mockDevModeEnabled) {
                AuditWorker.enqueue(appContext, allowOffline = true)
            }
            feedbackState.value = "Discarded ${removed.size} staged edit(s) and restored local cache." to false
        }
    }

    private fun executeFix(
        actionKey: String,
        block: suspend (accessToken: String?, settings: AppSettings) -> String,
    ) {
        if (busyActionKey.value != null || isCommittingStaged.value) return
        viewModelScope.launch {
            busyActionKey.value = actionKey
            try {
                val settings = container.settingsStore.current()
                val token = if (settings.mockDevModeEnabled || settings.cacheModeEnabled) {
                    null
                } else {
                    container.authManager.getValidAccessToken(settings.clientId)
                }
                val successMessage = block(token, settings)
                if (!settings.cacheModeEnabled) {
                    writeForbiddenFlag.value = false
                }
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
                librarySyncRefreshTrigger.value += 1L
            }
        }
    }

    // ---- Post-Audit Incremental Library Sync ----

    fun openPostAuditLibrarySync() {
        val cur = _librarySyncState.value
        if (cur.isChecking || cur.isApplying) return
        val cachedDiff = postAuditDriftDiff.value
        if (cachedDiff != null && cachedDiff.hasAnyChanges) {
            _librarySyncState.value = LibrarySyncUiState(
                pendingDiff = cachedDiff,
                selectedRemovalIds = cachedDiff.removedTracks.map { it.trackId }.toSet(),
                selectedCandidateRemovalKeys = cachedDiff.removableCandidateEntities.map { it.entityKey }.toSet(),
                applyModifiersToNew = true,
            )
            return
        }
        viewModelScope.launch {
            _librarySyncState.value = LibrarySyncUiState(
                isChecking = true,
                progressLabel = "Preparing Library Sync…",
            )
            try {
                val settings = container.settingsStore.current()
                val token = if (!settings.mockDevModeEnabled && container.authManager.authState.value.isConnected) {
                    container.authManager.getValidAccessToken(settings.clientId)
                } else {
                    null
                }
                val diff = container.librarySyncEngine.computeDiffLiveOrCached(
                    accessToken = token,
                    settings = settings,
                    onProgress = { label ->
                        _librarySyncState.value = _librarySyncState.value.copy(progressLabel = label)
                    },
                )
                if (!diff.hasAnyChanges) {
                    _librarySyncState.value = LibrarySyncUiState()
                    feedbackState.value = "Rankings DB is already up to date with your Tier playlists." to false
                } else {
                    _librarySyncState.value = LibrarySyncUiState(
                        pendingDiff = diff,
                        selectedRemovalIds = diff.removedTracks.map { it.trackId }.toSet(),
                        selectedCandidateRemovalKeys = diff.removableCandidateEntities.map { it.entityKey }.toSet(),
                        applyModifiersToNew = true,
                    )
                }
            } catch (err: Exception) {
                _librarySyncState.value = LibrarySyncUiState()
                feedbackState.value = (err.message ?: "Failed to prepare Library Sync.") to true
            }
        }
    }

    fun toggleLibrarySyncRemoval(trackId: String) {
        val cur = _librarySyncState.value
        val next = if (trackId in cur.selectedRemovalIds) {
            cur.selectedRemovalIds - trackId
        } else {
            cur.selectedRemovalIds + trackId
        }
        _librarySyncState.value = cur.copy(selectedRemovalIds = next, errorMessage = null)
    }

    fun setAllLibrarySyncRemovals(selectAll: Boolean) {
        val cur = _librarySyncState.value
        val diff = cur.pendingDiff ?: return
        val next = if (selectAll) diff.removedTracks.map { it.trackId }.toSet() else emptySet()
        _librarySyncState.value = cur.copy(selectedRemovalIds = next, errorMessage = null)
    }

    fun toggleLibrarySyncCandidateRemoval(entityKey: String) {
        val cur = _librarySyncState.value
        val next = if (entityKey in cur.selectedCandidateRemovalKeys) {
            cur.selectedCandidateRemovalKeys - entityKey
        } else {
            cur.selectedCandidateRemovalKeys + entityKey
        }
        _librarySyncState.value = cur.copy(selectedCandidateRemovalKeys = next, errorMessage = null)
    }

    fun setAllLibrarySyncCandidateRemovals(selectAll: Boolean) {
        val cur = _librarySyncState.value
        val diff = cur.pendingDiff ?: return
        val next = if (selectAll) {
            diff.removableCandidateEntities.map { it.entityKey }.toSet()
        } else {
            emptySet()
        }
        _librarySyncState.value = cur.copy(selectedCandidateRemovalKeys = next, errorMessage = null)
    }

    fun setLibrarySyncApplyModifiers(apply: Boolean) {
        _librarySyncState.value = _librarySyncState.value.copy(applyModifiersToNew = apply)
    }

    fun dismissLibrarySyncSheet() {
        if (_librarySyncState.value.isApplying) return
        _librarySyncState.value = LibrarySyncUiState()
    }

    fun confirmApplyLibrarySync() {
        val cur = _librarySyncState.value
        val diff = cur.pendingDiff ?: return
        if (cur.isApplying) return
        viewModelScope.launch {
            _librarySyncState.value = cur.copy(isApplying = true, errorMessage = null)
            try {
                val settings = container.settingsStore.current()
                val res = container.librarySyncEngine.applyDiff(
                    diff = diff,
                    selectedRemovalIds = cur.selectedRemovalIds,
                    applyModifiersToNew = cur.applyModifiersToNew,
                    freezeLocalDb = settings.freezeLocalDb,
                    selectedCandidateRemovalKeys = cur.selectedCandidateRemovalKeys,
                    favoriteEntitiesConfig = settings.favoriteEntitiesConfig,
                )
                _librarySyncState.value = LibrarySyncUiState()
                librarySyncRefreshTrigger.value += 1L
                val parts = buildList {
                    if (res.addedCount > 0) add("+${res.addedCount} added")
                    if (res.tierChangedCount > 0) add("${res.tierChangedCount} tier moved")
                    if (res.removedCount > 0) add("${res.removedCount} removed")
                    if (res.addedCandidatesCount > 0) add("+${res.addedCandidatesCount} candidates")
                    if (res.removedCandidatesCount > 0) add("−${res.removedCandidatesCount} candidates")
                    if (isEmpty() && res.metadataUpdatedCount > 0) add("${res.metadataUpdatedCount} refreshed")
                }
                val summary = if (parts.isEmpty()) {
                    "No library changes applied."
                } else {
                    "Synced rankings DB: ${parts.joinToString(", ")} — Elo preserved."
                }
                feedbackState.value = summary to false
            } catch (err: Exception) {
                _librarySyncState.value = _librarySyncState.value.copy(
                    isApplying = false,
                    errorMessage = err.message ?: "Failed to apply Library Sync.",
                )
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
