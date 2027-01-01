package com.example.ui.audit

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.work.WorkInfo
import androidx.work.WorkManager
import com.example.AppContainer
import com.example.data.api.NormalizedTrack
import com.example.data.api.SpotifyApiException
import com.example.data.auth.SpotifyAuthState
import com.example.data.mock.OfflineMockDataProvider
import com.example.data.store.AppSettings
import com.example.data.store.CacheSummary
import com.example.data.store.PlaylistCacheCoordinator
import com.example.data.store.SingleToAlbumCandidate
import com.example.data.store.StagedAuditAction
import com.example.data.store.StagedEditOp
import com.example.data.store.StagedTrackOp
import com.example.data.store.TrackIdMigrationSpec
import com.example.domain.AlbumUpgradeGroup
import com.example.domain.AlbumUpgradeScanProgress
import com.example.domain.AlbumUpgradeScanSummary
import com.example.domain.AuditDuplicateRemovalPlanner
import com.example.domain.AuditProgress
import com.example.domain.AuditResult
import com.example.domain.AuditWorker
import com.example.domain.PlannedPlaylistRemoval
import com.example.domain.CumulativeAutoPopulateReport
import com.example.domain.CumulativeSyncProgress
import com.example.domain.DuplicateTrackDiscrepancy
import com.example.domain.ExtraTrackDiscrepancy
import com.example.domain.LibrarySyncDiff
import com.example.domain.MissingTrackDiscrepancy
import com.example.domain.PlaylistAuditor
import com.example.domain.PlaylistRole
import com.example.domain.SingleToAlbumUpgradeEngine
import com.example.domain.StagedAuditCommitEngine
import com.example.domain.StagedCommitPlan
import com.example.domain.StagedCommitProgress
import com.example.domain.TierOption
import com.example.domain.VersionDuplicateDetector
import com.example.domain.VersionDuplicateGroup
import com.example.domain.VersionDuplicateOccurrence
import com.example.ui.components.LibrarySyncUiState
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class AuditFilterTab(val label: String) {
    ALL("All"),
    MISSING("Missing"),
    EXTRA("Extra"),
    DUPLICATES("Duplicates"),
    VERSION_DUPLICATES("Version Matches"),
    ALBUM_UPGRADES("Album Upgrades"),
}

data class AlbumUpgradeUiState(
    val isScanning: Boolean = false,
    val progress: AlbumUpgradeScanProgress = AlbumUpgradeScanProgress(),
    val candidates: List<SingleToAlbumCandidate> = emptyList(),
    val checkedCount: Int = 0,
    val dismissedCount: Int = 0,
    val lastScanAtMs: Long? = null,
    val showDismissed: Boolean = false,
    val lastSummary: AlbumUpgradeScanSummary? = null,
    val errorMessage: String? = null,
) {
    val activeCandidateCount: Int
        get() = candidates.count { !it.isDismissed }

    val uniqueActiveSingleCount: Int
        get() = candidates.asSequence().filterNot { it.isDismissed }.map { it.singleTrack.id }.distinct().count()

    fun unstagedActiveSingleCount(stagedSingleIds: Set<String>): Int =
        candidates
            .asSequence()
            .filterNot { it.isDismissed || it.singleTrack.id in stagedSingleIds }
            .map { it.singleTrack.id }
            .distinct()
            .count()

    fun stagedMatchingSingleCount(stagedSingleIds: Set<String>): Int =
        if (stagedSingleIds.isEmpty()) {
            0
        } else {
            candidates
                .asSequence()
                .filter { it.singleTrack.id in stagedSingleIds }
                .map { it.singleTrack.id }
                .distinct()
                .count()
        }

    fun visibleGroups(query: String, stagedSingleIds: Set<String>): List<AlbumUpgradeGroup> {
        val q = query.trim().lowercase(java.util.Locale.US)
        val filtered = candidates.filter { c ->
            c.singleTrack.id !in stagedSingleIds &&
                (if (showDismissed) c.isDismissed else !c.isDismissed) && (
                q.isEmpty() ||
                    c.singleTrack.name.lowercase(java.util.Locale.US).contains(q) ||
                    c.singleTrack.artists.lowercase(java.util.Locale.US).contains(q) ||
                    c.singleTrack.albumName.lowercase(java.util.Locale.US).contains(q) ||
                    c.albumTrack.albumName.lowercase(java.util.Locale.US).contains(q) ||
                    c.tierLabel.lowercase(java.util.Locale.US).contains(q)
                )
        }
        return SingleToAlbumUpgradeEngine.groupCandidatesByAlbum(filtered)
    }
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

data class CumulativeAutoPopulateUiState(
    val isRunning: Boolean = false,
    val progress: CumulativeSyncProgress = CumulativeSyncProgress(),
    val report: CumulativeAutoPopulateReport? = null,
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
    private val _cumulativeSyncState = MutableStateFlow(CumulativeAutoPopulateUiState())
    val cumulativeSyncState: StateFlow<CumulativeAutoPopulateUiState> = _cumulativeSyncState.asStateFlow()

    private val isScanningUpgrades = MutableStateFlow(false)
    private val upgradeProgress = MutableStateFlow(AlbumUpgradeScanProgress())
    private val showDismissedUpgrades = MutableStateFlow(false)
    private val lastUpgradeSummary = MutableStateFlow<AlbumUpgradeScanSummary?>(null)
    private val upgradeError = MutableStateFlow<String?>(null)
    private var albumUpgradeScanJob: Job? = null

    val albumUpgradeState: StateFlow<AlbumUpgradeUiState> = combine(
        container.albumUpgradeStore.state,
        container.rankerDao.observeAlbumUpgradeCheckedCount(),
        container.rankerDao.observeAllTracks(),
        isScanningUpgrades,
        combine(upgradeProgress, showDismissedUpgrades, lastUpgradeSummary, upgradeError) { p, d, s, e ->
            AlbumUpgradeUiFlags(p, d, s, e)
        },
    ) { cachePayload, dbCheckedCount, libraryTracks, scanning, flags ->
        val eligibleCandidates = SingleToAlbumUpgradeEngine.filterEligibleCandidates(
            candidates = cachePayload.candidates,
            libraryTracks = libraryTracks,
        )
        AlbumUpgradeUiState(
            isScanning = scanning,
            progress = flags.progress,
            candidates = eligibleCandidates,
            checkedCount = maxOf(dbCheckedCount, cachePayload.checkedSingleIds.size),
            dismissedCount = eligibleCandidates
                .asSequence()
                .filter { it.isDismissed }
                .map { it.singleTrack.id }
                .distinct()
                .count(),
            lastScanAtMs = cachePayload.lastScanAtMs,
            showDismissed = flags.showDismissed,
            lastSummary = flags.summary,
            errorMessage = flags.errorMessage,
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = AlbumUpgradeUiState(),
    )

    private data class AlbumUpgradeUiFlags(
        val progress: AlbumUpgradeScanProgress,
        val showDismissed: Boolean,
        val summary: AlbumUpgradeScanSummary?,
        val errorMessage: String?,
    )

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
        if (auditResult == null || !auditResult.completeness.allActiveTiersComplete || settings.isSinglePlaylistMode || trackCount == 0) {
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

    val uiState: StateFlow<AuditUiState> = combine(
        coreFlow,
        localFlow,
        stagedFlow,
        container.spotifyApiStatusTracker.state,
    ) { core, local, staged, _ ->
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

        val visibleAuditError = core.snapshotError?.takeUnless {
            container.spotifyApiStatusTracker.matchesActiveIssueMessage(it)
        }

        AuditUiState(
            authState = core.auth,
            settings = core.settings,
            cacheSummary = core.cache,
            isRunning = isRunning,
            progress = progress,
            result = core.snapshotResult,
            lastError = visibleAuditError,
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
        container.leaderboardRefreshTracker.recordExternalAction()
        viewModelScope.launch {
            container.auditResultStore.clearError()
            feedbackState.value = null to false
            AuditWorker.enqueue(
                appContext,
                allowOffline = currentSettings.cacheModeEnabled || currentSettings.mockDevModeEnabled,
            )
        }
    }

    fun setAuditTiersOnly(tiersOnly: Boolean) {
        viewModelScope.launch {
            container.settingsStore.setAuditTiersOnly(tiersOnly)
        }
    }

    fun setCacheModeEnabled(enabled: Boolean) {
        viewModelScope.launch {
            container.settingsStore.setCacheModeEnabled(enabled)
        }
    }

    fun setStageEditsEnabled(enabled: Boolean) {
        viewModelScope.launch {
            container.settingsStore.setStageEditsEnabled(enabled)
        }
    }

    fun dismissCumulativeReport() {
        _cumulativeSyncState.value = _cumulativeSyncState.value.copy(report = null)
    }

    fun autoPopulateCumulativePlaylists() {
        if (_cumulativeSyncState.value.isRunning || isCommittingStaged.value || busyActionKey.value != null) {
            return
        }
        container.leaderboardRefreshTracker.recordExternalAction()
        viewModelScope.launch {
            _cumulativeSyncState.value = CumulativeAutoPopulateUiState(
                isRunning = true,
                progress = CumulativeSyncProgress(message = "Preparing cumulative sync…"),
                report = null,
            )
            feedbackState.value = null to false
            try {
                val settings = container.settingsStore.current()
                val token = if (settings.mockDevModeEnabled) {
                    null
                } else {
                    container.authManager.getValidAccessToken(settings.clientId)
                }
                val protectedIds = container.stagedAuditCommitStore.actions.value
                    .flatMap { it.operations }
                    .mapNotNull { it.targetPlaylistId?.takeIf(String::isNotBlank) }
                    .toSet()

                val report = container.cumulativeSyncEngine.autoPopulate(
                    accessToken = token,
                    settings = settings,
                    protectedPlaylistIds = protectedIds,
                    onProgress = { progress ->
                        _cumulativeSyncState.value = _cumulativeSyncState.value.copy(progress = progress)
                    },
                )
                writeForbiddenFlag.value = false
                _cumulativeSyncState.value = CumulativeAutoPopulateUiState(
                    isRunning = false,
                    report = report,
                )

                // Prune resolved non-local cumulative discrepancies from the latest Audit snapshot
                val syncedRoleKeys = report.items
                    .filter { it.isSuccess }
                    .map { it.role.key }
                    .toSet()
                if (syncedRoleKeys.isNotEmpty()) {
                    container.auditResultStore.updateResult { current ->
                        current.copy(
                            missingFromCumulative = current.missingFromCumulative.filterNot { m ->
                                m.targetRoleKey in syncedRoleKeys && !VersionDuplicateDetector.isLocalTrack(m.track)
                            },
                            extraInCumulative = current.extraInCumulative.filterNot { e ->
                                e.cumulativeRoleKey in syncedRoleKeys && !VersionDuplicateDetector.isLocalTrack(e.track)
                            },
                        )
                    }
                }

                val summaryParts = buildList {
                    if (report.createdCount > 0) {
                        add("created ${report.createdCount} playlist${if (report.createdCount == 1) "" else "s"} & saved to Settings")
                    }
                    if (report.totalAdded > 0) add("+${report.totalAdded} added")
                    if (report.totalRemoved > 0) add("-${report.totalRemoved} removed")
                    val localCount = report.allLocalFileActions.size
                    if (localCount > 0) add("$localCount local file${if (localCount == 1) "" else "s"} need manual action")
                }
                val message = when {
                    report.hasErrors -> "Cumulative sync finished with errors — review report below."
                    summaryParts.isEmpty() -> "Cumulative playlists are already in sync with your Tiers."
                    else -> "Cumulative sync complete: ${summaryParts.joinToString(" · ")}."
                }
                feedbackState.value = message to report.hasErrors
            } catch (err: CancellationException) {
                _cumulativeSyncState.value = CumulativeAutoPopulateUiState()
                throw err
            } catch (err: SpotifyApiException) {
                if (err.status == 403) {
                    writeForbiddenFlag.value = true
                }
                _cumulativeSyncState.value = CumulativeAutoPopulateUiState()
                if (!container.spotifyApiStatusTracker.isAlreadySurfacedGlobally(err)) {
                    feedbackState.value = (err.message ?: "Cumulative auto-populate failed.") to true
                }
            } catch (err: Exception) {
                _cumulativeSyncState.value = CumulativeAutoPopulateUiState()
                if (!container.spotifyApiStatusTracker.matchesActiveIssueMessage(err.message)) {
                    feedbackState.value = (err.message ?: "Cumulative auto-populate failed.") to true
                }
            }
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

    fun dismissAuditError() {
        viewModelScope.launch {
            container.auditResultStore.clearError()
        }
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
                settings.stageEditsEnabled -> {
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
                        container.playlistCacheCoordinator.onRemoteLikedSongsAdded(listOf(item.track))
                    } else {
                        val newSnap = container.apiClient.addTrackToPlaylist(token!!, item.targetPlaylistId, item.track)
                        container.playlistCacheCoordinator.onRemoteTracksAdded(
                            playlistId = item.targetPlaylistId,
                            addedTracks = listOf(item.track),
                            newSnapshotId = newSnap,
                            playlistName = item.targetLabel,
                        )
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
                settings.stageEditsEnabled -> "Staged: $summary (${container.stagedAuditCommitStore.actions.value.size} pending)"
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
            val tracksByPlaylistId = loadLocalTracksForCleanup(settings)
            val extraCumulativeRemovals = AuditDuplicateRemovalPlanner.planCumulativeCleanupForTierMove(
                track = item.track,
                removedTiers = fromTiers,
                targetTier = targetTier,
                settings = settings,
                tracksByPlaylistId = tracksByPlaylistId,
            )
            val fromLabel = fromTiers.joinToString(", ") { it.label }
            val extraLabel = if (extraCumulativeRemovals.isNotEmpty()) {
                " & clean ${extraCumulativeRemovals.joinToString(", ") { it.playlistLabel }}"
            } else {
                ""
            }
            val summary = "Move \"${item.track.name}\" from $fromLabel to ${targetTier.label}$extraLabel"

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
                    for (rem in extraCumulativeRemovals) {
                        for (trackToRemove in rem.tracksToRemove) {
                            container.mockDataProvider.removeTrackFromPlaylist(
                                rem.playlistId,
                                trackToRemove,
                                settings.playlistConfig,
                            )
                        }
                    }
                }
                settings.stageEditsEnabled -> {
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
                        for (rem in extraCumulativeRemovals) {
                            for (trackToRemove in rem.tracksToRemove) {
                                container.cacheStore.removeTrack(
                                    container.cacheStore.playlistKey(rem.playlistId),
                                    trackToRemove,
                                )
                                add(
                                    StagedTrackOp(
                                        op = StagedEditOp.REMOVE_FROM_PLAYLIST,
                                        targetPlaylistId = rem.playlistId,
                                        targetLabel = rem.playlistLabel,
                                        track = trackToRemove,
                                    ),
                                )
                            }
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
                    val addSnap = container.apiClient.addTrackToPlaylist(token!!, targetTier.playlistId, item.track)
                    container.playlistCacheCoordinator.onRemoteTracksAdded(
                        playlistId = targetTier.playlistId,
                        addedTracks = listOf(item.track),
                        newSnapshotId = addSnap,
                        playlistName = targetTier.label,
                    )

                    for (sourceTier in fromTiers) {
                        val remSnap = container.apiClient.removeTrackFromPlaylist(token, sourceTier.playlistId, item.track)
                        container.playlistCacheCoordinator.onRemoteTracksRemoved(
                            playlistId = sourceTier.playlistId,
                            removedTracks = listOf(item.track),
                            newSnapshotId = remSnap,
                        )
                    }
                    for (rem in extraCumulativeRemovals) {
                        for (trackToRemove in rem.tracksToRemove) {
                            val remSnap = container.apiClient.removeTrackFromPlaylist(token, rem.playlistId, trackToRemove)
                            container.playlistCacheCoordinator.onRemoteTracksRemoved(
                                playlistId = rem.playlistId,
                                removedTracks = listOf(trackToRemove),
                                newSnapshotId = remSnap,
                            )
                        }
                    }
                }
            }

            val removedTierKeys = fromTiers.map { it.key }.toSet()
            val cleanedCumulativeIds = extraCumulativeRemovals.map { it.playlistId }.toSet()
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
                val remainingExtras = current.extraInCumulative.filterNot { extra ->
                    extra.track.id == item.track.id && extra.cumulativePlaylistId in cleanedCumulativeIds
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
                    extraInCumulative = remainingExtras,
                    duplicateAcrossTiers = remainingDups,
                )
            }

            when {
                settings.mockDevModeEnabled -> "Moved \"${item.track.name}\" from $fromLabel to ${targetTier.label}$extraLabel (mock)"
                settings.stageEditsEnabled -> "Staged: $summary (${container.stagedAuditCommitStore.actions.value.size} pending)"
                else -> "Moved \"${item.track.name}\" from $fromLabel to ${targetTier.label}$extraLabel"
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
            val tracksByPlaylistId = loadLocalTracksForCleanup(settings)
            val plannedRemovals = AuditDuplicateRemovalPlanner.planSourceTiersRemoval(
                track = item.track,
                removedTiers = fromTiers,
                settings = settings,
                tracksByPlaylistId = tracksByPlaylistId,
            )
            val targetLabels = plannedRemovals.joinToString(", ") { it.playlistLabel }
            val summary = "Remove \"${item.track.name}\" from $targetLabels"

            applyPlannedPlaylistRemovals(
                removals = plannedRemovals,
                summary = summary,
                token = token,
                settings = settings,
            )

            val removedTierKeys = fromTiers.map { it.key }.toSet()
            val removedPlaylistIds = plannedRemovals.map { it.playlistId }.toSet()
            val removedKeys = PlaylistCacheCoordinator.buildTrackIdentityKeys(listOf(item.track))
            container.auditResultStore.updateResult { current ->
                val remainingMissing = current.missingFromCumulative.mapNotNull { m ->
                    if (m.id == item.id) {
                        null
                    } else if (PlaylistCacheCoordinator.matchesAnyIdentityKey(m.track, removedKeys)) {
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
                val remainingExtras = current.extraInCumulative.filterNot { extra ->
                    PlaylistCacheCoordinator.matchesAnyIdentityKey(extra.track, removedKeys) &&
                        extra.cumulativePlaylistId in removedPlaylistIds
                }
                val remainingDups = current.duplicateAcrossTiers.mapNotNull { dup ->
                    if (!PlaylistCacheCoordinator.matchesAnyIdentityKey(dup.track, removedKeys)) {
                        dup
                    } else {
                        val kept = dup.tiers.filterNot { it.key in removedTierKeys }
                        if (kept.size <= 1) null else dup.copy(tiers = kept)
                    }
                }
                current.copy(
                    missingFromCumulative = remainingMissing,
                    extraInCumulative = remainingExtras,
                    duplicateAcrossTiers = remainingDups,
                )
            }

            when {
                settings.mockDevModeEnabled -> "Removed \"${item.track.name}\" from $targetLabels (mock)"
                settings.stageEditsEnabled -> "Staged: $summary (${container.stagedAuditCommitStore.actions.value.size} pending)"
                else -> "Removed \"${item.track.name}\" from $targetLabels"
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
                settings.stageEditsEnabled -> {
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
                    val addSnap = container.apiClient.addTrackToPlaylist(token!!, tier.playlistId, item.track)
                    container.playlistCacheCoordinator.onRemoteTracksAdded(
                        playlistId = tier.playlistId,
                        addedTracks = listOf(item.track),
                        newSnapshotId = addSnap,
                        playlistName = tier.label,
                    )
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
                settings.stageEditsEnabled -> "Staged: $summary (${container.stagedAuditCommitStore.actions.value.size} pending)"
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
                settings.stageEditsEnabled -> {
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
                    val addSnap = container.apiClient.addTrackToPlaylist(token!!, targetTier.playlistId, item.track)
                    container.playlistCacheCoordinator.onRemoteTracksAdded(
                        playlistId = targetTier.playlistId,
                        addedTracks = listOf(item.track),
                        newSnapshotId = addSnap,
                        playlistName = targetTier.label,
                    )

                    for (sourceTier in fromTiers) {
                        val remSnap = container.apiClient.removeTrackFromPlaylist(token, sourceTier.playlistId, item.track)
                        container.playlistCacheCoordinator.onRemoteTracksRemoved(
                            playlistId = sourceTier.playlistId,
                            removedTracks = listOf(item.track),
                            newSnapshotId = remSnap,
                        )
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
                settings.stageEditsEnabled -> "Staged: $summary (${container.stagedAuditCommitStore.actions.value.size} pending)"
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
                settings.stageEditsEnabled -> {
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
                    val remSnap = container.apiClient.removeTrackFromPlaylist(token!!, item.cumulativePlaylistId, item.track)
                    container.playlistCacheCoordinator.onRemoteTracksRemoved(
                        playlistId = item.cumulativePlaylistId,
                        removedTracks = listOf(item.track),
                        newSnapshotId = remSnap,
                    )
                }
            }
            container.auditResultStore.updateResult { current ->
                current.copy(
                    extraInCumulative = current.extraInCumulative.filterNot { it.id == item.id },
                )
            }
            when {
                settings.mockDevModeEnabled -> "Removed \"${item.track.name}\" from ${item.cumulativeLabel} (mock)"
                settings.stageEditsEnabled -> "Staged: $summary (${container.stagedAuditCommitStore.actions.value.size} pending)"
                else -> "Removed \"${item.track.name}\" from ${item.cumulativeLabel}"
            }
        }
    }

    fun fixRemoveDuplicateFromTier(item: DuplicateTrackDiscrepancy, tier: TierOption) {
        executeFix(actionKey = "${item.id}:remove:${tier.key}") { token, settings ->
            val tracksByPlaylistId = loadLocalTracksForCleanup(settings)
            val remainingTiers = item.tiers.filterNot { it.key == tier.key }
            val plannedRemovals = AuditDuplicateRemovalPlanner.planExactDuplicateRemoval(
                track = item.track,
                removedTier = tier,
                remainingTiers = remainingTiers,
                settings = settings,
                tracksByPlaylistId = tracksByPlaylistId,
            )
            val targetLabels = plannedRemovals.joinToString(", ") { it.playlistLabel }
            val summary = "Remove \"${item.track.name}\" from $targetLabels"

            applyPlannedPlaylistRemovals(
                removals = plannedRemovals,
                summary = summary,
                token = token,
                settings = settings,
            )

            val removedPlaylistIds = plannedRemovals.map { it.playlistId }.toSet()
            val removedKeys = PlaylistCacheCoordinator.buildTrackIdentityKeys(listOf(item.track))
            val remainingTierKeys = remainingTiers.map { it.key }.toSet()
            container.auditResultStore.updateResult { current ->
                val updatedDups = current.duplicateAcrossTiers.mapNotNull { dup ->
                    if (dup.id != item.id) {
                        dup
                    } else {
                        val kept = dup.tiers.filterNot { it.key == tier.key }
                        if (kept.size <= 1) null else dup.copy(tiers = kept)
                    }
                }
                val updatedExtras = current.extraInCumulative.filterNot { extra ->
                    PlaylistCacheCoordinator.matchesAnyIdentityKey(extra.track, removedKeys) &&
                        extra.cumulativePlaylistId in removedPlaylistIds
                }
                val updatedMissing = current.missingFromCumulative.mapNotNull { m ->
                    if (!PlaylistCacheCoordinator.matchesAnyIdentityKey(m.track, removedKeys)) {
                        m
                    } else {
                        val keptOpts = m.sourceTierOptions.filterNot { it.key == tier.key }
                        val resolvedByCumulativeRule = (m.targetRoleKey == "cumulative12" &&
                            remainingTierKeys.none { it == "tier1" || it == "tier2" }) ||
                            (m.targetRoleKey == "cumulative13" &&
                                remainingTierKeys.none { it == "tier1" || it == "tier2" || it == "tier3" })
                        if (resolvedByCumulativeRule || (m.sourceTierOptions.isNotEmpty() && keptOpts.isEmpty())) {
                            null
                        } else if (keptOpts.size != m.sourceTierOptions.size) {
                            m.copy(
                                sourceTierOptions = keptOpts,
                                sourceTiers = keptOpts.map { it.label },
                            )
                        } else {
                            m
                        }
                    }
                }
                current.copy(
                    duplicateAcrossTiers = updatedDups,
                    extraInCumulative = updatedExtras,
                    missingFromCumulative = updatedMissing,
                )
            }
            when {
                settings.mockDevModeEnabled -> "Removed \"${item.track.name}\" from $targetLabels (mock)"
                settings.stageEditsEnabled -> "Staged: $summary (${container.stagedAuditCommitStore.actions.value.size} pending)"
                else -> "Removed \"${item.track.name}\" from $targetLabels"
            }
        }
    }

    fun fixRemoveVersionOccurrence(
        group: VersionDuplicateGroup,
        occurrence: VersionDuplicateOccurrence,
    ) {
        executeFix(actionKey = "${group.id}:remove:${occurrence.occurrenceId}") { token, settings ->
            val tracksByPlaylistId = loadLocalTracksForCleanup(settings)
            val plannedRemovals = AuditDuplicateRemovalPlanner.planVersionDuplicateRemoval(
                group = group,
                removedOccurrence = occurrence,
                settings = settings,
                tracksByPlaylistId = tracksByPlaylistId,
            )
            val targetLabels = plannedRemovals.joinToString(", ") { it.playlistLabel }
            val summary = "Remove \"${occurrence.track.name}\" from $targetLabels"

            applyPlannedPlaylistRemovals(
                removals = plannedRemovals,
                summary = summary,
                token = token,
                settings = settings,
            )

            val removedPlaylistIds = plannedRemovals.map { it.playlistId }.toSet()
            val removedKeys = PlaylistCacheCoordinator.buildTrackIdentityKeys(listOf(occurrence.track))
            val remainingSameTrackTierKeys = group.occurrences
                .filter { occ ->
                    occ.occurrenceId != occurrence.occurrenceId &&
                        PlaylistCacheCoordinator.matchesAnyIdentityKey(occ.track, removedKeys)
                }
                .map { it.tier.key }
                .toSet()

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
                val updatedDups = current.duplicateAcrossTiers.mapNotNull { dup ->
                    if (!PlaylistCacheCoordinator.matchesAnyIdentityKey(dup.track, removedKeys)) {
                        dup
                    } else {
                        val kept = dup.tiers.filterNot { it.playlistId in removedPlaylistIds }
                        if (kept.size <= 1) null else dup.copy(tiers = kept)
                    }
                }
                val updatedExtras = current.extraInCumulative.filterNot { extra ->
                    PlaylistCacheCoordinator.matchesAnyIdentityKey(extra.track, removedKeys) &&
                        extra.cumulativePlaylistId in removedPlaylistIds
                }
                val updatedMissing = current.missingFromCumulative.mapNotNull { m ->
                    if (!PlaylistCacheCoordinator.matchesAnyIdentityKey(m.track, removedKeys)) {
                        m
                    } else if (remainingSameTrackTierKeys.isEmpty()) {
                        null
                    } else {
                        val keptOpts = m.sourceTierOptions.filterNot { it.playlistId in removedPlaylistIds }
                        val resolvedByCumulativeRule = (m.targetRoleKey == "cumulative12" &&
                            remainingSameTrackTierKeys.none { it == "tier1" || it == "tier2" }) ||
                            (m.targetRoleKey == "cumulative13" &&
                                remainingSameTrackTierKeys.none { it == "tier1" || it == "tier2" || it == "tier3" })
                        if (resolvedByCumulativeRule || (m.sourceTierOptions.isNotEmpty() && keptOpts.isEmpty())) {
                            null
                        } else if (keptOpts.size != m.sourceTierOptions.size) {
                            m.copy(
                                sourceTierOptions = keptOpts,
                                sourceTiers = keptOpts.map { it.label },
                            )
                        } else {
                            m
                        }
                    }
                }
                current.copy(
                    versionDuplicates = updatedGroups,
                    duplicateAcrossTiers = updatedDups,
                    extraInCumulative = updatedExtras,
                    missingFromCumulative = updatedMissing,
                )
            }
            when {
                settings.mockDevModeEnabled -> "Removed \"${occurrence.track.name}\" from $targetLabels (mock)"
                settings.stageEditsEnabled -> "Staged: $summary (${container.stagedAuditCommitStore.actions.value.size} pending)"
                else -> "Removed \"${occurrence.track.name}\" from $targetLabels"
            }
        }
    }

    private suspend fun loadLocalTracksForCleanup(settings: AppSettings): Map<String, List<NormalizedTrack>> {
        val playlists = AuditDuplicateRemovalPlanner.collectConfiguredAppPlaylistsForCleanup(settings)
        val result = LinkedHashMap<String, List<NormalizedTrack>>(playlists.size)
        if (settings.mockDevModeEnabled) {
            val clean = settings.playlistConfig.sanitized()
            val effective = OfflineMockDataProvider.resolveMockPlaylistConfig(clean)
            for ((pid, _) in playlists) {
                val tracks = resolveMockTracksForPlaylist(pid, settings, clean, effective)
                if (tracks != null) {
                    result[pid] = tracks
                }
            }
            return result
        }
        for ((pid, _) in playlists) {
            val localTracks = container.playlistCacheCoordinator.getFreshestLocalTracks(
                playlistId = pid,
                preferCacheStoreForStagedEdits = true,
            )
            if (localTracks != null) {
                result[pid] = localTracks
            }
        }
        return result
    }

    private suspend fun resolveMockTracksForPlaylist(
        pid: String,
        settings: AppSettings,
        clean: com.example.data.store.PlaylistConfig,
        effective: com.example.data.store.PlaylistConfig,
    ): List<NormalizedTrack>? {
        if (settings.isSinglePlaylistMode && pid == settings.effectiveSinglePlaylistId.trim()) {
            return container.mockDataProvider.getMockSinglePlaylist().tracks
        }
        val role = when (pid) {
            clean.tier1Id, effective.tier1Id -> PlaylistRole.TIER_1
            clean.tier2Id, effective.tier2Id -> PlaylistRole.TIER_2
            clean.tier3Id, effective.tier3Id -> PlaylistRole.TIER_3
            clean.tier4Id, effective.tier4Id -> PlaylistRole.TIER_4
            clean.cumulative12Id, effective.cumulative12Id -> PlaylistRole.CUMULATIVE_12
            clean.cumulative13Id, effective.cumulative13Id -> PlaylistRole.CUMULATIVE_13
            else -> null
        }
        if (role != null) return container.mockDataProvider.getAuditPlaylist(role).tracks
        if (pid == settings.listenMoreConfig.sanitized().targetPlaylistId) {
            return container.mockDataProvider.getListenMoreTracks()
        }
        if (pid == settings.effectiveRotationConfig.sanitized().targetPlaylistId) {
            return container.mockDataProvider.getEffectiveRotationTracks()
        }
        if (pid == settings.favoriteEntitiesConfig.sanitized().favoriteAlbumsPlaylistId) {
            return container.mockDataProvider.getFavoritePlaylistTracks(isAlbum = true)
        }
        if (pid == settings.favoriteEntitiesConfig.sanitized().favoriteArtistsPlaylistId) {
            return container.mockDataProvider.getFavoritePlaylistTracks(isAlbum = false)
        }
        return container.mockDataProvider.getPlaylistByConfiguredId(
            playlistId = pid,
            playlistConfig = clean,
            modifierConfig = settings.modifierConfig.sanitized(),
        )?.tracks
    }

    private suspend fun applyPlannedPlaylistRemovals(
        removals: List<PlannedPlaylistRemoval>,
        summary: String,
        token: String?,
        settings: AppSettings,
    ) {
        when {
            settings.mockDevModeEnabled -> {
                for (rem in removals) {
                    for (trackToRemove in rem.tracksToRemove) {
                        container.mockDataProvider.removeTrackFromPlaylist(
                            rem.playlistId,
                            trackToRemove,
                            settings.playlistConfig,
                        )
                    }
                }
            }
            settings.stageEditsEnabled -> {
                val ops = buildList {
                    for (rem in removals) {
                        for (trackToRemove in rem.tracksToRemove) {
                            container.cacheStore.removeTrack(
                                container.cacheStore.playlistKey(rem.playlistId),
                                trackToRemove,
                            )
                            add(
                                StagedTrackOp(
                                    op = StagedEditOp.REMOVE_FROM_PLAYLIST,
                                    targetPlaylistId = rem.playlistId,
                                    targetLabel = rem.playlistLabel,
                                    track = trackToRemove,
                                ),
                            )
                        }
                    }
                }
                if (ops.isNotEmpty()) {
                    container.stagedAuditCommitStore.enqueue(
                        StagedAuditAction(
                            id = UUID.randomUUID().toString(),
                            summary = summary,
                            operations = ops,
                        ),
                    )
                }
            }
            else -> {
                for (rem in removals) {
                    for (trackToRemove in rem.tracksToRemove) {
                        val remSnap = container.apiClient.removeTrackFromPlaylist(
                            token!!,
                            rem.playlistId,
                            trackToRemove,
                        )
                        container.playlistCacheCoordinator.onRemoteTracksRemoved(
                            playlistId = rem.playlistId,
                            removedTracks = listOf(trackToRemove),
                            newSnapshotId = remSnap,
                        )
                    }
                }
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
                if (!plan.hasAnyWork) {
                    container.stagedAuditCommitStore.clear()
                    feedbackState.value = "Staged edits cancelled each other out — queue cleared (0 Spotify API calls)." to false
                    return@launch
                }

                if (settings.mockDevModeEnabled) {
                    val actions = container.stagedAuditCommitStore.actions.value
                    for (action in actions) {
                        for (op in action.operations) {
                            when (op.op) {
                                StagedEditOp.ADD_TO_PLAYLIST -> {
                                    val pid = op.targetPlaylistId ?: continue
                                    container.mockDataProvider.addTrackToPlaylist(pid, op.track, settings.playlistConfig)
                                }
                                StagedEditOp.REMOVE_FROM_PLAYLIST -> {
                                    val pid = op.targetPlaylistId ?: continue
                                    container.mockDataProvider.removeTrackFromPlaylist(pid, op.track, settings.playlistConfig)
                                }
                                StagedEditOp.ADD_TO_LIKED_SONGS -> {
                                    container.mockDataProvider.addTrackToLikedSongs(op.track)
                                }
                                StagedEditOp.REMOVE_FROM_LIKED_SONGS -> {
                                    container.mockDataProvider.removeTrackFromLikedSongs(op.track)
                                }
                            }
                        }
                    }
                    var mockLikedSwaps = 0
                    for (spec in plan.conditionalLikedSwaps) {
                        val oldTrack = spec.oldTrack ?: continue
                        if (container.mockDataProvider.isTrackInLikedSongs(spec.oldTrackId)) {
                            container.mockDataProvider.addTrackToLikedSongs(spec.newTrack)
                            container.mockDataProvider.removeTrackFromLikedSongs(oldTrack)
                            mockLikedSwaps += 1
                        }
                    }
                    val allMigrations = actions.flatMap { it.trackMigrations }.distinctBy { it.oldTrackId }
                    val migratedCount = container.stagedAuditCommitEngine.applyTrackMigrations(allMigrations)
                    val allTierUpdates = actions.flatMap { it.tierUpdates }
                    container.stagedAuditCommitEngine.applyTierUpdates(allTierUpdates)
                    if (migratedCount > 0) {
                        runCatching {
                            container.favoriteEntitySeedingEngine.repairLegacyEntitiesAndRefreshFromLibrary(
                                settings.favoriteEntitiesConfig,
                            )
                        }
                    }
                    container.stagedAuditCommitStore.clear()
                    val likedNote = if (mockLikedSwaps > 0) ", $mockLikedSwaps swapped in Liked Songs" else ""
                    val migrateNote = if (migratedCount > 0) {
                        " ($migratedCount track(s) migrated with Elo & history preserved$likedNote)"
                    } else if (mockLikedSwaps > 0) {
                        " ($mockLikedSwaps swapped in Liked Songs)"
                    } else {
                        ""
                    }
                    feedbackState.value = "Committed ${plan.totalNetOps} staged edit(s) in Mock Mode$migrateNote." to false
                    return@launch
                }

                val token = container.authManager.getValidAccessToken(settings.clientId)
                val outcome = container.stagedAuditCommitEngine.commitAllStaged(
                    accessToken = token,
                    onProgress = { progress -> commitProgressState.value = progress },
                )
                if (outcome.migratedTrackCount > 0) {
                    runCatching {
                        container.favoriteEntitySeedingEngine.repairLegacyEntitiesAndRefreshFromLibrary(
                            settings.favoriteEntitiesConfig,
                        )
                    }
                }
                if (outcome.isFullSuccess) {
                    writeForbiddenFlag.value = false
                    val likedNote = if (outcome.likedSongsSwappedCount > 0) {
                        ", ${outcome.likedSongsSwappedCount} swapped in Liked Songs"
                    } else {
                        ""
                    }
                    val migrateNote = if (outcome.migratedTrackCount > 0) {
                        " (${outcome.migratedTrackCount} track(s) migrated with Elo & history preserved$likedNote.)"
                    } else if (outcome.likedSongsSwappedCount > 0) {
                        " (${outcome.likedSongsSwappedCount} swapped in Liked Songs.)"
                    } else {
                        ""
                    }
                    feedbackState.value =
                        "Committed ${outcome.committedTrackOps} track update(s) to Spotify in ${outcome.apiCallsMade} batched API call(s).$migrateNote" to false
                } else {
                    if (outcome.errorStatus == 403) {
                        writeForbiddenFlag.value = true
                    }
                    val partialNote = if (outcome.committedTrackOps > 0) {
                        " (${outcome.committedTrackOps} update(s) succeeded; ${outcome.remainingActionsCount} action(s) remain staged to retry.)"
                    } else {
                        " (${outcome.remainingActionsCount} action(s) remain staged.)"
                    }
                    if (outcome.committedTrackOps > 0 || !container.spotifyApiStatusTracker.matchesActiveIssueMessage(outcome.errorMessage)) {
                        feedbackState.value = "${outcome.errorMessage ?: "Bulk commit failed."}$partialNote" to true
                    }
                }
            } catch (err: SpotifyApiException) {
                if (err.status == 403) {
                    writeForbiddenFlag.value = true
                }
                if (!container.spotifyApiStatusTracker.isAlreadySurfacedGlobally(err)) {
                    feedbackState.value = (err.message ?: "Spotify bulk commit failed.") to true
                }
            } catch (err: Exception) {
                if (!container.spotifyApiStatusTracker.matchesActiveIssueMessage(err.message)) {
                    feedbackState.value = (err.message ?: "Bulk commit failed.") to true
                }
            } finally {
                isCommittingStaged.value = false
                commitProgressState.value = StagedCommitProgress()
            }
        }
    }

    // ---- Single-to-Album Upgrades ----

    fun scanRecentAlbumUpgrades() {
        val cutoffYear = java.util.Calendar.getInstance().get(java.util.Calendar.YEAR) - 1
        scanForAlbumUpgrades(forceRescan = false, recentOnlyCutoffYear = cutoffYear)
    }

    fun scanForAlbumUpgrades(
        forceRescan: Boolean,
        recentOnlyCutoffYear: Int? = null,
    ) {
        if (isScanningUpgrades.value) return
        albumUpgradeScanJob = viewModelScope.launch {
            isScanningUpgrades.value = true
            upgradeError.value = null
            upgradeProgress.value = AlbumUpgradeScanProgress(
                phaseLabel = if (recentOnlyCutoffYear != null) {
                    "Checking recent singles ($recentOnlyCutoffYear+)…"
                } else {
                    "Starting album scan…"
                },
            )
            try {
                val settings = container.settingsStore.current()
                val token = if (settings.mockDevModeEnabled) {
                    null
                } else {
                    runCatching { container.authManager.getValidAccessToken(settings.clientId) }.getOrNull()
                }
                val summary = container.singleToAlbumUpgradeEngine.runScan(
                    accessToken = token,
                    settings = settings,
                    forceRescan = forceRescan,
                    recentOnlyCutoffYear = recentOnlyCutoffYear,
                    onProgress = { prog -> upgradeProgress.value = prog },
                )
                runCatching {
                    container.favoriteEntitySeedingEngine.repairLegacyEntitiesAndRefreshFromLibrary(
                        settings.favoriteEntitiesConfig,
                    )
                }
                lastUpgradeSummary.value = summary
                val msg = buildString {
                    append("Found ${summary.totalCandidates} single(s) with album versions")
                    if (summary.apiCallsMade > 0) {
                        append(" (${summary.apiCallsMade} API call${if (summary.apiCallsMade == 1) "" else "s"}")
                        if (summary.skippedAlreadyChecked > 0) {
                            append(", ${summary.skippedAlreadyChecked} cached skipped")
                        }
                        append(")")
                    } else if (summary.skippedAlreadyChecked > 0) {
                        append(" (0 API calls · ${summary.skippedAlreadyChecked} cached in DB)")
                    } else {
                        append(" (0 API calls)")
                    }
                    if (summary.resolvedAlbumsUpdatedInDb > 0) {
                        append(". Grouped ${summary.resolvedAlbumsUpdatedInDb} track(s) into their parent albums.")
                    } else {
                        append(".")
                    }
                }
                feedbackState.value = msg to false
            } catch (_: CancellationException) {
                feedbackState.value = "Album scan paused — checked songs saved to DB so you can resume without repeating API calls." to false
            } catch (err: SpotifyApiException) {
                if (err.status == 403) writeForbiddenFlag.value = true
                if (!container.spotifyApiStatusTracker.isAlreadySurfacedGlobally(err)) {
                    upgradeError.value = err.message ?: "Spotify search failed during album scan."
                    feedbackState.value = upgradeError.value to true
                }
            } catch (err: Exception) {
                if (!container.spotifyApiStatusTracker.matchesActiveIssueMessage(err.message)) {
                    upgradeError.value = err.message ?: "Album upgrade scan failed."
                    feedbackState.value = upgradeError.value to true
                }
            } finally {
                isScanningUpgrades.value = false
                upgradeProgress.value = AlbumUpgradeScanProgress()
                albumUpgradeScanJob = null
            }
        }
    }

    fun cancelAlbumUpgradeScan() {
        albumUpgradeScanJob?.cancel()
    }

    fun toggleShowDismissedAlbumUpgrades() {
        showDismissedUpgrades.value = !showDismissedUpgrades.value
    }

    fun setAlbumUpgradeDismissed(singleTrackId: String, dismissed: Boolean) {
        viewModelScope.launch {
            val updated = container.albumUpgradeStore.setDismissed(singleTrackId, dismissed)
            if (dismissed) {
                runCatching {
                    container.rankerDao.markAlbumUpgradeChecked(
                        listOf(singleTrackId),
                        System.currentTimeMillis(),
                    )
                }
            } else if (showDismissedUpgrades.value && updated.candidates.none { it.isDismissed }) {
                showDismissedUpgrades.value = false
            }
        }
    }

    fun stageSingleToAlbumSwap(candidate: SingleToAlbumCandidate) {
        if (candidate.isDismissed) {
            viewModelScope.launch {
                val updated = container.albumUpgradeStore.setDismissed(candidate.singleTrack.id, false)
                if (showDismissedUpgrades.value && updated.candidates.none { it.isDismissed }) {
                    showDismissedUpgrades.value = false
                }
            }
        }
        stageAlbumUpgradeCandidates(
            candidates = listOf(candidate),
            label = "Swap \"${candidate.singleTrack.name}\" to ${candidate.albumTrack.albumName}",
        )
    }

    fun stageAlbumGroupSwaps(group: AlbumUpgradeGroup) {
        val stagedIds = currentStagedSingleIds()
        val eligible = group.activeCandidates.filterNot { it.singleTrack.id in stagedIds }
        if (eligible.isEmpty()) return
        stageAlbumUpgradeCandidates(
            candidates = eligible,
            label = "Upgrade ${eligible.map { it.singleTrack.id }.distinct().size} single(s) to ${group.albumName}",
        )
    }

    fun stageAllAlbumUpgrades() {
        val stagedIds = currentStagedSingleIds()
        val eligible = albumUpgradeState.value.candidates
            .filterNot { it.isDismissed || it.singleTrack.id in stagedIds }
        if (eligible.isEmpty()) return
        stageAlbumUpgradeCandidates(
            candidates = eligible,
            label = "Upgrade ${eligible.map { it.singleTrack.id }.distinct().size} single(s) to studio albums",
        )
    }

    private fun currentStagedSingleIds(): Set<String> =
        container.stagedAuditCommitStore.actions.value
            .flatMap { it.trackMigrations }
            .map { it.oldTrackId }
            .toSet()

    private fun stageAlbumUpgradeCandidates(
        candidates: List<SingleToAlbumCandidate>,
        label: String,
    ) {
        if (isCommittingStaged.value || busyActionKey.value != null) return
        viewModelScope.launch {
            busyActionKey.value = "stage_album_swap"
            try {
                val settings = container.settingsStore.current()
                val token = if (settings.mockDevModeEnabled || settings.cacheModeEnabled) {
                    null
                } else {
                    runCatching { container.authManager.getValidAccessToken(settings.clientId) }.getOrNull()
                }
                val protectedIds = container.stagedAuditCommitStore.protectedPlaylistIds()
                val plan = withContext(Dispatchers.IO) {
                    container.albumSwapPlanner.buildSwapAction(
                        candidates = candidates,
                        label = label,
                        settings = settings,
                        accessToken = token,
                        protectedPlaylistIds = protectedIds,
                    )
                } ?: return@launch

                container.stagedAuditCommitStore.enqueue(plan.action)
                val pendingCount = container.stagedAuditCommitStore.actions.value.size
                val playlistSummary = when (plan.touchedPlaylistLabels.size) {
                    0 -> " + Liked Songs"
                    1 -> " in ${plan.touchedPlaylistLabels.first()} + Liked Songs"
                    else -> " across ${plan.touchedPlaylistLabels.size} playlists (${plan.touchedPlaylistLabels.joinToString(", ")}) + Liked Songs"
                }
                feedbackState.value = "Staged: $label$playlistSummary ($pendingCount pending) — Elo & history kept on commit." to false
            } catch (err: CancellationException) {
                throw err
            } catch (err: Exception) {
                feedbackState.value = (err.message ?: "Could not stage album swap.") to true
            } finally {
                busyActionKey.value = null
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
                val token = if (settings.mockDevModeEnabled || settings.stageEditsEnabled) {
                    null
                } else {
                    container.authManager.getValidAccessToken(settings.clientId)
                }
                val successMessage = block(token, settings)
                if (!settings.stageEditsEnabled) {
                    writeForbiddenFlag.value = false
                }
                feedbackState.value = successMessage to false
            } catch (err: SpotifyApiException) {
                if (err.status == 403) {
                    writeForbiddenFlag.value = true
                }
                if (!container.spotifyApiStatusTracker.isAlreadySurfacedGlobally(err)) {
                    feedbackState.value = (err.message ?: "Spotify write action failed.") to true
                }
            } catch (err: Exception) {
                if (!container.spotifyApiStatusTracker.matchesActiveIssueMessage(err.message)) {
                    feedbackState.value = (err.message ?: "Action failed.") to true
                }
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
                if (!container.spotifyApiStatusTracker.isAlreadySurfacedGlobally(err) &&
                    !container.spotifyApiStatusTracker.matchesActiveIssueMessage(err.message)
                ) {
                    feedbackState.value = (err.message ?: "Failed to prepare Library Sync.") to true
                }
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
                val token = if (settings.mockDevModeEnabled) {
                    null
                } else {
                    runCatching { container.authManager.getValidAccessToken(settings.clientId) }.getOrNull()
                }
                val res = container.librarySyncEngine.applyDiff(
                    diff = diff,
                    selectedRemovalIds = cur.selectedRemovalIds,
                    applyModifiersToNew = cur.applyModifiersToNew,
                    freezeLocalDb = settings.freezeLocalDb,
                    selectedCandidateRemovalKeys = cur.selectedCandidateRemovalKeys,
                    favoriteEntitiesConfig = settings.favoriteEntitiesConfig,
                    accessToken = token,
                    settings = settings,
                )
                _librarySyncState.value = LibrarySyncUiState()
                librarySyncRefreshTrigger.value += 1L
                val parts = buildList {
                    if (res.addedCount > 0) add("+${res.addedCount} added")
                    if (res.tierChangedCount > 0) add("${res.tierChangedCount} tier moved")
                    if (res.removedCount > 0) add("${res.removedCount} removed")
                    if (res.addedCandidatesCount > 0) add("+${res.addedCandidatesCount} candidates")
                    if (res.removedCandidatesCount > 0) add("−${res.removedCandidatesCount} candidates")
                    if (res.linkedSinglesCount > 0) add("${res.linkedSinglesCount} single(s) linked to new album")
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
