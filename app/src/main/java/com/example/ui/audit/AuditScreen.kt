package com.example.ui.audit

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Undo
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.CloudUpload
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.FactCheck
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.Storage
import androidx.compose.material.icons.rounded.AutoFixHigh
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.domain.AuditResult
import com.example.domain.PlaylistAuditor
import com.example.domain.PlaylistFetchStatus
import com.example.domain.PlaylistManifestEntry
import com.example.ui.components.LibrarySyncReviewSheet
import com.example.ui.components.PostAuditLibrarySyncBanner
import com.example.ui.components.StudioCard
import com.example.domain.guide.GuideTopicId
import com.example.ui.components.formatTimestamp
import com.example.ui.components.rememberSyncActionWithNotificationPermission
import com.example.ui.guide.InlineHelpButton
import com.example.ui.theme.LocalStudioColors
import com.example.ui.theme.MonoTabularStyle
import java.util.Locale

@Composable
fun AuditScreen(
    viewModel: AuditViewModel,
    onNavigateToSettings: () -> Unit,
    onReconnectSpotify: () -> Unit,
    onOpenHelp: (GuideTopicId) -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val albumUpgradeState by viewModel.albumUpgradeState.collectAsStateWithLifecycle()
    val postAuditDriftDiff by viewModel.postAuditDriftDiff.collectAsStateWithLifecycle()
    val librarySyncState by viewModel.librarySyncState.collectAsStateWithLifecycle()
    val cumulativeSyncState by viewModel.cumulativeSyncState.collectAsStateWithLifecycle()
    val studio = LocalStudioColors.current
    val clipboardManager = LocalClipboardManager.current
    var manifestExpanded by rememberSaveable { mutableStateOf(false) }
    var stagedPreviewExpanded by rememberSaveable { mutableStateOf(false) }
    var showDiscardStagedDialog by remember { mutableStateOf(false) }
    var showConfirmAutoPopulateDialog by remember { mutableStateOf(false) }
    var copiedNotice by remember { mutableStateOf(false) }
    var copiedCumulativeReportNotice by remember { mutableStateOf(false) }
    val triggerAudit = rememberSyncActionWithNotificationPermission { viewModel.runAudit() }

    val effectiveBusyActionKey = state.busyActionKey ?: when {
        state.isCommittingStaged -> "__committing__"
        cumulativeSyncState.isRunning -> "__auto_populate__"
        else -> null
    }

    if (librarySyncState.pendingDiff != null) {
        LibrarySyncReviewSheet(
            state = librarySyncState,
            isDbFrozen = state.settings.freezeLocalDb,
            onToggleRemovalId = { viewModel.toggleLibrarySyncRemoval(it) },
            onSelectAllRemovals = { viewModel.setAllLibrarySyncRemovals(it) },
            onToggleCandidateRemovalKey = { viewModel.toggleLibrarySyncCandidateRemoval(it) },
            onSelectAllCandidateRemovals = { viewModel.setAllLibrarySyncCandidateRemovals(it) },
            onToggleApplyModifiers = { viewModel.setLibrarySyncApplyModifiers(it) },
            onConfirmApply = { viewModel.confirmApplyLibrarySync() },
            onDismiss = { viewModel.dismissLibrarySyncSheet() },
        )
    }

    if (showDiscardStagedDialog) {
        AlertDialog(
            onDismissRequest = { showDiscardStagedDialog = false },
            title = { Text("Discard Staged Edits?") },
            text = {
                Text(
                    "Discard all ${state.stagedActions.size} staged edit(s) and restore your local playlist cache to its state before staging?",
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showDiscardStagedDialog = false
                        viewModel.discardAllStagedEdits()
                    },
                    modifier = Modifier.testTag("confirm_discard_staged_edits_button"),
                ) {
                    Text("Discard All", color = studio.rose)
                }
            },
            dismissButton = {
                TextButton(onClick = { showDiscardStagedDialog = false }) {
                    Text("Cancel")
                }
            },
        )
    }

    if (showConfirmAutoPopulateDialog) {
        ConfirmAutoPopulateCumulativeDialog(
            settings = state.settings,
            onConfirm = {
                showConfirmAutoPopulateDialog = false
                copiedCumulativeReportNotice = false
                viewModel.autoPopulateCumulativePlaylists()
            },
            onDismiss = { showConfirmAutoPopulateDialog = false },
        )
    }

    val result = state.result
    val query = state.searchQuery.trim().lowercase(Locale.US)

    val filteredMissing = remember(result, query) {
        result?.missingFromCumulative.orEmpty().filter { item ->
            query.isEmpty() ||
                item.track.name.lowercase(Locale.US).contains(query) ||
                item.track.artists.lowercase(Locale.US).contains(query) ||
                item.track.albumName.lowercase(Locale.US).contains(query) ||
                item.targetLabel.lowercase(Locale.US).contains(query) ||
                item.sourceTiers.any { it.lowercase(Locale.US).contains(query) }
        }
    }
    val filteredExtra = remember(result, query) {
        result?.extraInCumulative.orEmpty().filter { item ->
            query.isEmpty() ||
                item.track.name.lowercase(Locale.US).contains(query) ||
                item.track.artists.lowercase(Locale.US).contains(query) ||
                item.track.albumName.lowercase(Locale.US).contains(query) ||
                item.cumulativeLabel.lowercase(Locale.US).contains(query) ||
                item.existingOtherTiers.any { it.label.lowercase(Locale.US).contains(query) }
        }
    }
    val filteredDuplicates = remember(result, query) {
        result?.duplicateAcrossTiers.orEmpty().filter { item ->
            query.isEmpty() ||
                item.track.name.lowercase(Locale.US).contains(query) ||
                item.track.artists.lowercase(Locale.US).contains(query) ||
                item.track.albumName.lowercase(Locale.US).contains(query) ||
                item.tiers.any { it.label.lowercase(Locale.US).contains(query) }
        }
    }
    val filteredVersions = remember(result, query) {
        result?.versionDuplicates.orEmpty().filter { group ->
            query.isEmpty() ||
                group.primaryTitle.lowercase(Locale.US).contains(query) ||
                group.primaryArtist.lowercase(Locale.US).contains(query) ||
                group.reasonLabel.lowercase(Locale.US).contains(query) ||
                group.occurrences.any {
                    it.tier.label.lowercase(Locale.US).contains(query) ||
                        it.track.albumName.lowercase(Locale.US).contains(query)
                }
        }
    }
    val stagedSingleTrackIds = remember(state.stagedActions) {
        state.stagedActions
            .flatMap { it.trackMigrations }
            .map { it.oldTrackId }
            .toSet()
    }
    val albumUpgradeGroups = remember(albumUpgradeState, query, stagedSingleTrackIds) {
        albumUpgradeState.visibleGroups(query, stagedSingleTrackIds)
    }

    Box(
        modifier = modifier.fillMaxSize(),
        contentAlignment = Alignment.TopCenter,
    ) {
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .widthIn(max = 720.dp),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // Header
            item(key = "header") {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Playlist Auditor",
                            style = MaterialTheme.typography.headlineSmall,
                            color = MaterialTheme.colorScheme.onBackground,
                        )
                        Spacer(modifier = Modifier.height(2.dp))
                        Text(
                            text = if (state.settings.isSinglePlaylistMode) {
                                "Single-Playlist Mode · select 2–4 tiers in Settings to audit"
                            } else {
                                "${state.settings.tierCount}-tier playlist hierarchy"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    InlineHelpButton(
                        topicId = GuideTopicId.AUDIT_ENGINE,
                        onOpenHelp = onOpenHelp,
                        contentDescription = "Learn how Playlist Audit works",
                    )
                    IconButton(
                        onClick = onNavigateToSettings,
                        modifier = Modifier.testTag("top_bar_settings_button"),
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.Settings,
                            contentDescription = "Open Settings",
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }

            // Single-Playlist Mode info banner (automatically active when Tier Count == 1)
            if (state.settings.isSinglePlaylistMode) {
                item(key = "single_playlist_mode_notice") {
                    StudioCard(
                        containerColor = studio.skyContainer,
                        borderColor = studio.sky.copy(alpha = 0.45f),
                        contentPadding = 14.dp,
                    ) {
                        Text(
                            text = "Single-Playlist Mode Active (1 Tier)",
                            style = MaterialTheme.typography.titleSmall,
                            color = studio.sky,
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = "Because 1 playlist tier is selected, the app is running in Single-Playlist Mode. Rank and sort your playlist in the Rank & Leaderboard tabs, or choose 2–4 tiers in Settings to audit a multi-tier hierarchy.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        Spacer(modifier = Modifier.height(10.dp))
                        OutlinedButton(
                            onClick = onNavigateToSettings,
                            border = BorderStroke(1.dp, studio.sky.copy(alpha = 0.6f)),
                            colors = ButtonDefaults.outlinedButtonColors(contentColor = studio.sky),
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(48.dp)
                                .testTag("audit_single_mode_settings_button"),
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Settings,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp),
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text("Configure Playlist Tiers in Settings", style = MaterialTheme.typography.labelLarge)
                        }
                    }
                }
            }

            // Control Card
            if (!state.settings.isSinglePlaylistMode) {
                item(key = "control_card") {
                    AuditControlCard(
                        state = state,
                        cumulativeSyncState = cumulativeSyncState,
                        onRunAudit = triggerAudit,
                        onSetAuditTiersOnly = { viewModel.setAuditTiersOnly(it) },
                        onSetCacheModeEnabled = { viewModel.setCacheModeEnabled(it) },
                        onSetStageEditsEnabled = { viewModel.setStageEditsEnabled(it) },
                        onRequestAutoPopulateCumulative = { showConfirmAutoPopulateDialog = true },
                        onNavigateToSettings = onNavigateToSettings,
                        onDismissError = { viewModel.dismissAuditError() },
                    )
                }
            }

            // Cumulative Auto-Populate Report Card (including Local Files Requiring Manual Action)
            val cumulativeReport = cumulativeSyncState.report
            if (cumulativeReport != null) {
                item(key = "cumulative_auto_populate_report") {
                    CumulativeAutoPopulateReportCard(
                        report = cumulativeReport,
                        copiedNotice = copiedCumulativeReportNotice,
                        onCopyReport = {
                            clipboardManager.setText(AnnotatedString(cumulativeReport.buildPlainTextReport()))
                            copiedCumulativeReportNotice = true
                        },
                        onDismiss = {
                            copiedCumulativeReportNotice = false
                            viewModel.dismissCumulativeReport()
                        },
                    )
                }
            }

            // Staged Bulk-Commit Queue Card (Developer Cache Mode edits awaiting Spotify sync)
            if (state.stagedActions.isNotEmpty()) {
                item(key = "staged_changes_card") {
                    StagedChangesCard(
                        state = state,
                        expanded = stagedPreviewExpanded,
                        onToggleExpanded = { stagedPreviewExpanded = !stagedPreviewExpanded },
                        onCommit = { viewModel.commitStagedEdits() },
                        onUndoLast = { viewModel.undoLastStagedEdit() },
                        onRequestDiscardAll = { showDiscardStagedDialog = true },
                        onNavigateToSettings = onNavigateToSettings,
                    )
                }
            }

            // Feedback banner (one-click fix result)
            if (!state.feedbackMessage.isNullOrBlank()) {
                item(key = "feedback_bar") {
                    val isErr = state.isFeedbackError
                    StudioCard(
                        containerColor = if (isErr) MaterialTheme.colorScheme.errorContainer else studio.emeraldContainer,
                        borderColor = (if (isErr) MaterialTheme.colorScheme.error else studio.emerald).copy(alpha = 0.4f),
                        contentPadding = 12.dp,
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(
                                text = state.feedbackMessage.orEmpty(),
                                style = MaterialTheme.typography.bodySmall,
                                color = if (isErr) MaterialTheme.colorScheme.onErrorContainer else studio.emerald,
                                modifier = Modifier.weight(1f),
                            )
                            IconButton(onClick = { viewModel.dismissFeedback() }) {
                                Icon(
                                    imageVector = Icons.Rounded.Close,
                                    contentDescription = "Dismiss message",
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(18.dp),
                                )
                            }
                        }
                    }
                }
            }

            // Playlist Hierarchy Manifest
            if (result != null) {
                item(key = "manifest_card") {
                    ManifestAccordionCard(
                        manifest = result.manifest,
                        expanded = manifestExpanded,
                        onToggle = { manifestExpanded = !manifestExpanded },
                    )
                }

                // Intentional Tier-Only Check Callout vs. Unexpected Partial Audit Callout
                val isIntentionalTierOnly = result.completeness.isTierOnlyAudit && result.incompletePlaylists.isEmpty()
                if (isIntentionalTierOnly) {
                    item(key = "tier_only_callout") {
                        StudioCard(
                            containerColor = studio.skyContainer,
                            borderColor = studio.sky.copy(alpha = 0.45f),
                            contentPadding = 14.dp,
                            modifier = Modifier.testTag("audit_tier_only_info_card"),
                        ) {
                            Row(
                                verticalAlignment = Alignment.Top,
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                Icon(
                                    imageVector = Icons.Outlined.FactCheck,
                                    contentDescription = "Tier-only check completed",
                                    tint = studio.sky,
                                    modifier = Modifier.size(20.dp),
                                )
                                Column {
                                    Text(
                                        text = "Tier-Only Check (Cumulative & Liked Skipped)",
                                        style = MaterialTheme.typography.titleSmall,
                                        color = studio.sky,
                                    )
                                    Spacer(modifier = Modifier.height(3.dp))
                                    Text(
                                        text = "Checked active Tier playlists for cross-tier duplicates, version matches, and album upgrades. Cumulative playlists and Liked Songs were skipped on purpose.",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurface,
                                    )
                                }
                            }
                        }
                    }
                } else if (result.isPartial) {
                    item(key = "partial_callout") {
                        StudioCard(
                            containerColor = studio.amberContainer,
                            borderColor = studio.amber.copy(alpha = 0.4f),
                            contentPadding = 14.dp,
                        ) {
                            Row(
                                verticalAlignment = Alignment.Top,
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.WarningAmber,
                                    contentDescription = "Partial audit warning",
                                    tint = studio.amber,
                                    modifier = Modifier.size(20.dp),
                                )
                                Column {
                                    Text(
                                        text = "Partial Audit Results (Zero False Positives)",
                                        style = MaterialTheme.typography.titleSmall,
                                        color = studio.amber,
                                    )
                                    if (result.completedChecks.isNotEmpty()) {
                                        Spacer(modifier = Modifier.height(4.dp))
                                        Text(
                                            text = "Evaluated: ${result.completedChecks.joinToString(" · ")}",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurface,
                                        )
                                    }
                                    if (result.incompletePlaylists.isNotEmpty()) {
                                        Spacer(modifier = Modifier.height(2.dp))
                                        Text(
                                            text = "Incomplete: ${result.incompletePlaylists.joinToString(" · ")}",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                // Findings Summary Header + 4-Column Unboxed Metrics + Copy Report
                item(key = "findings_header") {
                    FindingsSummaryCard(
                        result = result,
                        copiedNotice = copiedNotice,
                        onCopyMarkdown = {
                            viewModel.buildMarkdownReport()?.let { md ->
                                clipboardManager.setText(AnnotatedString(md))
                                copiedNotice = true
                            }
                        },
                    )
                }

                // Post-Audit Incremental Library Sync Prompt (0 extra API calls)
                val drift = postAuditDriftDiff
                if (drift != null && drift.hasVisibleChanges && !state.isRunning) {
                    item(key = "post_audit_library_sync_prompt") {
                        PostAuditLibrarySyncBanner(
                            diff = drift,
                            isDbFrozen = state.settings.freezeLocalDb,
                            isBusy = librarySyncState.isChecking || librarySyncState.isApplying,
                            onReviewClick = { viewModel.openPostAuditLibrarySync() },
                        )
                    }
                }

                // Filter Tabs + Search Input
                item(key = "filters") {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            val counts = mapOf(
                                AuditFilterTab.ALL to result.exactDiscrepancyCount,
                                AuditFilterTab.MISSING to result.missingFromCumulative.size,
                                AuditFilterTab.EXTRA to result.extraInCumulative.size,
                                AuditFilterTab.DUPLICATES to result.duplicateAcrossTiers.size,
                                AuditFilterTab.VERSION_DUPLICATES to result.versionDuplicates.size,
                                AuditFilterTab.ALBUM_UPGRADES to albumUpgradeState.unstagedActiveSingleCount(stagedSingleTrackIds),
                            )
                            for (tab in AuditFilterTab.entries) {
                                val selected = state.selectedTab == tab
                                FilterChip(
                                    selected = selected,
                                    onClick = { viewModel.selectTab(tab) },
                                    label = {
                                        Text(
                                            text = "${tab.label} · ${counts[tab] ?: 0}",
                                            style = MaterialTheme.typography.labelMedium,
                                        )
                                    },
                                    colors = FilterChipDefaults.filterChipColors(
                                        selectedContainerColor = studio.emeraldContainer,
                                        selectedLabelColor = studio.emerald,
                                    ),
                                    modifier = Modifier.testTag("audit_filter_${tab.name.lowercase()}"),
                                )
                            }
                        }

                        OutlinedTextField(
                            value = state.searchQuery,
                            onValueChange = { viewModel.updateSearchQuery(it) },
                            placeholder = {
                                Text(
                                    "Filter by track, artist, playlist, or album…",
                                    style = MaterialTheme.typography.bodyMedium,
                                )
                            },
                            leadingIcon = {
                                Icon(
                                    imageVector = Icons.Outlined.Search,
                                    contentDescription = "Search discrepancies",
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            },
                            trailingIcon = {
                                if (state.searchQuery.isNotEmpty()) {
                                    IconButton(onClick = { viewModel.updateSearchQuery("") }) {
                                        Icon(
                                            imageVector = Icons.Rounded.Close,
                                            contentDescription = "Clear search",
                                        )
                                    }
                                }
                            },
                            singleLine = true,
                            shape = MaterialTheme.shapes.medium,
                            colors = OutlinedTextFieldDefaults.colors(
                                unfocusedBorderColor = studio.borderStrong,
                                focusedBorderColor = studio.emerald,
                                unfocusedContainerColor = MaterialTheme.colorScheme.surface,
                                focusedContainerColor = MaterialTheme.colorScheme.surface,
                            ),
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("audit_search_input"),
                        )
                    }
                }

                // Clean Empty States when exact count is 0 (and not viewing Version Matches or Album Upgrades)
                val showExactEmpty = state.selectedTab != AuditFilterTab.VERSION_DUPLICATES &&
                    state.selectedTab != AuditFilterTab.ALBUM_UPGRADES &&
                    result.exactDiscrepancyCount == 0 &&
                    query.isEmpty()

                if (state.selectedTab == AuditFilterTab.ALBUM_UPGRADES) {
                    albumUpgradesSection(
                        upgradeState = albumUpgradeState,
                        groups = albumUpgradeGroups,
                        stagedSingleTrackIds = stagedSingleTrackIds,
                        isBusy = effectiveBusyActionKey != null,
                        isMockMode = state.settings.mockDevModeEnabled,
                        searchQuery = state.searchQuery,
                        onScanIncremental = { viewModel.scanForAlbumUpgrades(forceRescan = false) },
                        onRecheckRecent = { viewModel.scanRecentAlbumUpgrades() },
                        onForceRescanAll = { viewModel.scanForAlbumUpgrades(forceRescan = true) },
                        onCancelScan = { viewModel.cancelAlbumUpgradeScan() },
                        onToggleShowDismissed = { viewModel.toggleShowDismissedAlbumUpgrades() },
                        onStageSwap = { viewModel.stageSingleToAlbumSwap(it) },
                        onStageAlbum = { viewModel.stageAlbumGroupSwaps(it) },
                        onStageAll = { viewModel.stageAllAlbumUpgrades() },
                        onSetDismissed = { id, dismissed -> viewModel.setAlbumUpgradeDismissed(id, dismissed) },
                        onOpenHelp = onOpenHelp,
                    )
                } else if (showExactEmpty) {
                    item(key = "clean_state") {
                        val isCleanTierOnly = result.completeness.isTierOnlyAudit && result.incompletePlaylists.isEmpty()
                        val showAmberWarning = result.isPartial && !isCleanTierOnly
                        StudioCard(contentPadding = 20.dp) {
                            Column(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalAlignment = Alignment.CenterHorizontally,
                            ) {
                                Icon(
                                    imageVector = if (showAmberWarning) Icons.Rounded.WarningAmber else Icons.Outlined.CheckCircle,
                                    contentDescription = null,
                                    tint = if (showAmberWarning) studio.amber else studio.emerald,
                                    modifier = Modifier.size(36.dp),
                                )
                                Spacer(modifier = Modifier.height(10.dp))
                                Text(
                                    text = when {
                                        isCleanTierOnly -> "Tier Playlists Clean"
                                        result.isPartial -> "Partial Audit — No Discrepancies Found So Far"
                                        else -> "All Playlists Synced"
                                    },
                                    style = MaterialTheme.typography.titleMedium,
                                    color = MaterialTheme.colorScheme.onSurface,
                                )
                                Spacer(modifier = Modifier.height(4.dp))
                                Text(
                                    text = when {
                                        isCleanTierOnly && result.versionDuplicates.isNotEmpty() ->
                                            "Zero exact cross-tier duplicates. Review ${result.versionDuplicates.size} same-recording version matches in the Version Matches tab."
                                        isCleanTierOnly ->
                                            "Zero exact cross-tier duplicates across your active Tier playlists. Switch to Full Audit anytime to check Cumulative playlists & Liked Songs."
                                        result.isPartial ->
                                            "Completed checks are clean, but some playlists were not fully fetched."
                                        result.versionDuplicates.isNotEmpty() ->
                                            "Zero exact discrepancies. Review ${result.versionDuplicates.size} same-recording version matches in the Version Matches tab."
                                        else ->
                                            "Every configured Tier, Cumulative playlist, and Liked Songs superset is consistent."
                                    },
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                } else {
                    // Missing Section
                    if (
                        (state.selectedTab == AuditFilterTab.ALL || state.selectedTab == AuditFilterTab.MISSING) &&
                        filteredMissing.isNotEmpty()
                    ) {
                        item(key = "sec_missing") {
                            SectionLabel("Missing from Cumulative / Liked Songs", filteredMissing.size, studio.amber)
                        }
                        items(filteredMissing, key = { it.id }) { item ->
                            val resolvedSources = remember(item, result.manifest, state.settings.playlistConfig, state.settings.tierCount) {
                                PlaylistAuditor.resolveSourceTierOptions(
                                    item = item,
                                    manifest = result.manifest,
                                    config = state.settings.playlistConfig,
                                    activeTierCount = state.settings.tierCount,
                                )
                            }
                            val resolvedDemoteTarget = remember(item, result.manifest, state.settings.playlistConfig, state.settings.tierCount, resolvedSources) {
                                PlaylistAuditor.resolveDemoteTargetTier(
                                    item = item,
                                    manifest = result.manifest,
                                    config = state.settings.playlistConfig,
                                    activeTierCount = state.settings.tierCount,
                                    resolvedSources = resolvedSources,
                                )
                            }
                            MissingDiscrepancyCard(
                                item = item,
                                busyActionKey = effectiveBusyActionKey,
                                onAdd = { viewModel.fixAddMissing(item) },
                                resolvedDemoteTarget = resolvedDemoteTarget,
                                resolvedSourceTiers = resolvedSources,
                                onMoveToTier = { targetTier ->
                                    viewModel.fixMoveMissingToTier(
                                        item = item,
                                        targetTier = targetTier,
                                        resolvedSourceTiers = resolvedSources,
                                    )
                                },
                                onRemoveFromSourceTiers = {
                                    viewModel.fixRemoveMissingFromSourceTiers(
                                        item = item,
                                        resolvedSourceTiers = resolvedSources,
                                    )
                                },
                            )
                        }
                    }

                    // Extra Section
                    if (
                        (state.selectedTab == AuditFilterTab.ALL || state.selectedTab == AuditFilterTab.EXTRA) &&
                        filteredExtra.isNotEmpty()
                    ) {
                        item(key = "sec_extra") {
                            SectionLabel("Extra in Cumulative Playlists", filteredExtra.size, studio.rose)
                        }
                        items(filteredExtra, key = { it.id }) { item ->
                            ExtraDiscrepancyCard(
                                item = item,
                                busyActionKey = effectiveBusyActionKey,
                                onAddToTier = { tier -> viewModel.fixAddExtraToTier(item, tier) },
                                onMoveToTier = { tier -> viewModel.fixMoveExtraToTier(item, tier) },
                                onRemove = { viewModel.fixRemoveExtra(item) },
                            )
                        }
                    }

                    // Duplicates Section
                    if (
                        (state.selectedTab == AuditFilterTab.ALL || state.selectedTab == AuditFilterTab.DUPLICATES) &&
                        filteredDuplicates.isNotEmpty()
                    ) {
                        item(key = "sec_dup") {
                            SectionLabel("Exact Duplicates Across Tiers", filteredDuplicates.size, studio.sky)
                        }
                        items(filteredDuplicates, key = { it.id }) { item ->
                            DuplicateDiscrepancyCard(
                                item = item,
                                busyActionKey = effectiveBusyActionKey,
                                onRemoveFromTier = { tier -> viewModel.fixRemoveDuplicateFromTier(item, tier) },
                            )
                        }
                    }

                    // Same-Recording Version Duplicates Tab (Dedicated tab per spec!)
                    if (state.selectedTab == AuditFilterTab.VERSION_DUPLICATES) {
                        if (filteredVersions.isEmpty()) {
                            item(key = "ver_empty") {
                                StudioCard(contentPadding = 18.dp) {
                                    Text(
                                        text = if (query.isEmpty()) {
                                            "No same-recording version duplicates found across Tier playlists."
                                        } else {
                                            "No version matches filter \"$query\"."
                                        },
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                        } else {
                            item(key = "sec_ver") {
                                SectionLabel("Same-Recording Version Matches", filteredVersions.size, studio.violet)
                            }
                            items(filteredVersions, key = { it.id }) { group ->
                                VersionDuplicateGroupCard(
                                    group = group,
                                    busyActionKey = effectiveBusyActionKey,
                                    onRemoveOccurrence = { occ -> viewModel.fixRemoveVersionOccurrence(group, occ) },
                                )
                            }
                        }
                    }
                }
            } else if (!state.isRunning) {
                // Ready to Audit Empty State
                item(key = "ready_empty") {
                    StudioCard(contentPadding = 22.dp) {
                        Column(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.FactCheck,
                                contentDescription = null,
                                tint = studio.emerald,
                                modifier = Modifier.size(40.dp),
                            )
                            Spacer(modifier = Modifier.height(12.dp))
                            Text(
                                text = "Ready to Audit",
                                style = MaterialTheme.typography.titleMedium,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                            Spacer(modifier = Modifier.height(6.dp))
                            Text(
                                text = "Run an audit to compare Tiers 1–4 against Cumulative 1–2, Cumulative 1–3, and Liked Songs. Audits run in the background so they complete reliably even if your screen locks.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
                albumUpgradesSection(
                    upgradeState = albumUpgradeState,
                    groups = albumUpgradeGroups,
                    stagedSingleTrackIds = stagedSingleTrackIds,
                    isBusy = effectiveBusyActionKey != null,
                    isMockMode = state.settings.mockDevModeEnabled,
                    searchQuery = state.searchQuery,
                    onScanIncremental = { viewModel.scanForAlbumUpgrades(forceRescan = false) },
                    onRecheckRecent = { viewModel.scanRecentAlbumUpgrades() },
                    onForceRescanAll = { viewModel.scanForAlbumUpgrades(forceRescan = true) },
                    onCancelScan = { viewModel.cancelAlbumUpgradeScan() },
                    onToggleShowDismissed = { viewModel.toggleShowDismissedAlbumUpgrades() },
                    onStageSwap = { viewModel.stageSingleToAlbumSwap(it) },
                    onStageAlbum = { viewModel.stageAlbumGroupSwaps(it) },
                    onStageAll = { viewModel.stageAllAlbumUpgrades() },
                    onSetDismissed = { id, dismissed -> viewModel.setAlbumUpgradeDismissed(id, dismissed) },
                    onOpenHelp = onOpenHelp,
                )
            }

            item(key = "bottom_spacer") {
                Spacer(modifier = Modifier.height(24.dp))
            }
        }
    }
}

@Composable
private fun AuditControlCard(
    state: AuditUiState,
    cumulativeSyncState: CumulativeAutoPopulateUiState,
    onRunAudit: () -> Unit,
    onSetAuditTiersOnly: (Boolean) -> Unit,
    onSetCacheModeEnabled: (Boolean) -> Unit,
    onSetStageEditsEnabled: (Boolean) -> Unit,
    onRequestAutoPopulateCumulative: () -> Unit,
    onNavigateToSettings: () -> Unit,
    onDismissError: () -> Unit,
) {
    val studio = LocalStudioColors.current
    val isMockMode = state.settings.mockDevModeEnabled
    val isTiersOnly = state.settings.auditTiersOnly
    val isCacheCumulatives = state.settings.cacheModeEnabled
    val isStageEdits = state.settings.stageEditsEnabled
    val canRunFromCache = isCacheCumulatives && state.cacheSummary.playlistCount > 0
    val canRun = isMockMode || state.authState.isConnected || canRunFromCache
    val canAutoPopulate = isMockMode || state.authState.isConnected
    val cleanPlaylistConfig = state.settings.playlistConfig.sanitized()
    val missingCumulativePlaylist = cleanPlaylistConfig.cumulative12Id.isBlank() ||
        (state.settings.tierCount >= 3 && cleanPlaylistConfig.cumulative13Id.isBlank())

    StudioCard(
        borderColor = if (isMockMode) studio.amber.copy(alpha = 0.45f) else studio.border,
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = when {
                        isMockMode -> "Offline Mock Dev Mode"
                        state.authState.isConnected ->
                            "Connected${state.authState.userDisplayName?.let { " · $it" }.orEmpty()}"
                        else -> "Spotify Not Connected"
                    },
                    style = MaterialTheme.typography.titleSmall,
                    color = when {
                        isMockMode -> studio.amber
                        state.authState.isConnected -> studio.emerald
                        else -> MaterialTheme.colorScheme.onSurface
                    },
                )
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = when {
                        isMockMode -> "Deterministic mock playlists · 0 Spotify API calls"
                        isCacheCumulatives && isStageEdits ->
                            "Cumulatives cached (${state.cacheSummary.playlistCount}) · Bulk staging ON"
                        isCacheCumulatives ->
                            "Cumulatives cached (${state.cacheSummary.playlistCount}) · Instant edits"
                        isStageEdits ->
                            "Live refresh · Bulk staging ON (edits queue to commit)"
                        else -> "Live Spotify API · Instant edits · snapshot_id cached"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = when {
                        isMockMode -> studio.amber.copy(alpha = 0.9f)
                        isStageEdits -> studio.sky
                        isCacheCumulatives -> studio.emerald
                        else -> MaterialTheme.colorScheme.onSurfaceVariant
                    },
                )
            }
            if (isMockMode || isCacheCumulatives || isStageEdits) {
                Icon(
                    imageVector = Icons.Outlined.Storage,
                    contentDescription = when {
                        isMockMode -> "Offline mock mode active"
                        isStageEdits -> "Bulk edit staging active"
                        else -> "Cumulative caching active"
                    },
                    tint = when {
                        isMockMode -> studio.amber
                        isStageEdits -> studio.sky
                        else -> studio.emerald
                    },
                    modifier = Modifier.size(20.dp),
                )
            }
        }

        Spacer(modifier = Modifier.height(10.dp))

        // Quick Audit Scope Toggle (Full Audit vs. fast Tiers Only)
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            FilterChip(
                selected = !isTiersOnly,
                onClick = { onSetAuditTiersOnly(false) },
                enabled = !state.isRunning,
                label = {
                    Text(
                        text = "Full Audit",
                        style = MaterialTheme.typography.labelMedium,
                    )
                },
                colors = FilterChipDefaults.filterChipColors(
                    selectedContainerColor = studio.emeraldContainer,
                    selectedLabelColor = studio.emerald,
                ),
                modifier = Modifier
                    .height(48.dp)
                    .testTag("audit_scope_full_chip"),
            )
            FilterChip(
                selected = isTiersOnly,
                onClick = { onSetAuditTiersOnly(true) },
                enabled = !state.isRunning,
                label = {
                    Text(
                        text = "Tiers Only",
                        style = MaterialTheme.typography.labelMedium,
                    )
                },
                colors = FilterChipDefaults.filterChipColors(
                    selectedContainerColor = studio.skyContainer,
                    selectedLabelColor = studio.sky,
                ),
                modifier = Modifier
                    .height(48.dp)
                    .testTag("audit_scope_tiers_only_chip"),
            )
        }
        Spacer(modifier = Modifier.height(4.dp))
        Text(
            text = if (isTiersOnly) {
                "Checks Tiers 1–${state.settings.tierCount} only — skips Cumulative & Liked Songs."
            } else {
                "Checks Tiers, Cumulative playlists${if (state.settings.skipLikedSongsAudit) "" else ", and Liked Songs"}."
            },
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        if (!isMockMode) {
            Spacer(modifier = Modifier.height(8.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                FilterChip(
                    selected = isCacheCumulatives,
                    onClick = { onSetCacheModeEnabled(!isCacheCumulatives) },
                    enabled = !state.isRunning,
                    label = {
                        Text(
                            text = if (isCacheCumulatives) "Cache Cumulatives: ON" else "Cache Cumulatives",
                            style = MaterialTheme.typography.labelMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    },
                    colors = FilterChipDefaults.filterChipColors(
                        selectedContainerColor = studio.emeraldContainer,
                        selectedLabelColor = studio.emerald,
                    ),
                    modifier = Modifier
                        .weight(1f)
                        .height(48.dp)
                        .testTag("audit_toggle_cache_cumulatives_chip"),
                )
                FilterChip(
                    selected = isStageEdits,
                    onClick = { onSetStageEditsEnabled(!isStageEdits) },
                    enabled = !state.isRunning,
                    label = {
                        Text(
                            text = if (isStageEdits) "Bulk Stage: ON" else "Bulk Stage",
                            style = MaterialTheme.typography.labelMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    },
                    colors = FilterChipDefaults.filterChipColors(
                        selectedContainerColor = studio.skyContainer,
                        selectedLabelColor = studio.sky,
                    ),
                    modifier = Modifier
                        .weight(1f)
                        .height(48.dp)
                        .testTag("audit_toggle_stage_edits_chip"),
                )
            }
        }

        Spacer(modifier = Modifier.height(12.dp))

        if (canRun) {
            Button(
                onClick = onRunAudit,
                enabled = !state.isRunning && !cumulativeSyncState.isRunning,
                colors = ButtonDefaults.buttonColors(
                    containerColor = studio.emerald,
                    contentColor = MaterialTheme.colorScheme.onPrimary,
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp)
                    .testTag("run_audit_button"),
            ) {
                if (state.isRunning) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(18.dp),
                        strokeWidth = 2.dp,
                        color = MaterialTheme.colorScheme.onPrimary,
                    )
                    Spacer(modifier = Modifier.width(10.dp))
                    Text("Auditing Playlists…", style = MaterialTheme.typography.labelLarge)
                } else {
                    Icon(
                        imageVector = Icons.Rounded.PlayArrow,
                        contentDescription = null,
                        modifier = Modifier.size(20.dp),
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    val runLabel = when {
                        isMockMode && isTiersOnly -> "Run Mock Tier-Only Audit (0 API Calls)"
                        isMockMode -> "Run Mock Audit (0 API Calls)"
                        isTiersOnly -> "Run Tier-Only Audit"
                        else -> "Run Audit"
                    }
                    Text(
                        text = runLabel,
                        style = MaterialTheme.typography.labelLarge,
                    )
                }
            }
        } else {
            OutlinedButton(
                onClick = onNavigateToSettings,
                border = BorderStroke(1.dp, studio.emerald),
                colors = ButtonDefaults.outlinedButtonColors(contentColor = studio.emerald),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp)
                    .testTag("configure_spotify_button"),
            ) {
                Icon(
                    imageVector = Icons.Rounded.Settings,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text("Configure Spotify in Settings", style = MaterialTheme.typography.labelLarge)
            }
        }

        if (canAutoPopulate) {
            Spacer(modifier = Modifier.height(10.dp))
            OutlinedButton(
                onClick = onRequestAutoPopulateCumulative,
                enabled = !state.isRunning && !state.isCommittingStaged && !cumulativeSyncState.isRunning,
                border = BorderStroke(1.dp, studio.sky.copy(alpha = 0.65f)),
                colors = ButtonDefaults.outlinedButtonColors(contentColor = studio.sky),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp)
                    .testTag("auto_populate_cumulative_button"),
            ) {
                if (cumulativeSyncState.isRunning) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(16.dp),
                        strokeWidth = 2.dp,
                        color = studio.sky,
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text("Populating Cumulative…", style = MaterialTheme.typography.labelLarge)
                } else {
                    Icon(
                        imageVector = Icons.Rounded.AutoFixHigh,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = if (missingCumulativePlaylist) {
                            "Create & Auto-Populate Cumulative"
                        } else {
                            "Auto-Populate Cumulative from Tiers"
                        },
                        style = MaterialTheme.typography.labelLarge,
                    )
                }
            }
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = if (missingCumulativePlaylist) {
                    "Tiers are source of truth · missing Cumulative playlist(s) will be created and saved to Settings."
                } else {
                    "Syncs Cumulative playlists to match active Tiers (adds missing, removes extra, reports local files)."
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        if (cumulativeSyncState.isRunning) {
            Spacer(modifier = Modifier.height(12.dp))
            val fraction = (cumulativeSyncState.progress.completedSteps.toFloat() /
                cumulativeSyncState.progress.totalSteps.coerceAtLeast(1).toFloat()).coerceIn(0f, 1f)
            LinearProgressIndicator(
                progress = { fraction },
                color = studio.sky,
                trackColor = studio.surfaceElevated,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(6.dp),
            )
            Spacer(modifier = Modifier.height(6.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = cumulativeSyncState.progress.message.ifBlank { "Syncing cumulative playlists…" },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = "${cumulativeSyncState.progress.completedSteps} of ${cumulativeSyncState.progress.totalSteps}",
                    style = MonoTabularStyle.copy(fontSize = MaterialTheme.typography.bodySmall.fontSize),
                    color = studio.sky,
                )
            }
            if (!cumulativeSyncState.progress.rateLimitNote.isNullOrBlank()) {
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = cumulativeSyncState.progress.rateLimitNote.orEmpty(),
                    style = MaterialTheme.typography.bodySmall,
                    color = studio.amber,
                )
            }
        }

        if (state.isRunning) {
            Spacer(modifier = Modifier.height(14.dp))
            val fraction = (state.progress.completedPlaylists.toFloat() / state.progress.totalPlaylists.toFloat())
                .coerceIn(0f, 1f)
            LinearProgressIndicator(
                progress = { fraction },
                color = studio.emerald,
                trackColor = studio.surfaceElevated,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(6.dp),
            )
            Spacer(modifier = Modifier.height(8.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = buildString {
                        append(state.progress.currentLabel.ifBlank { "Starting…" })
                        if (state.progress.currentPage > 0) {
                            append(" · Page ${state.progress.currentPage} · ${state.progress.currentTracks} tracks")
                        }
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = "${state.progress.completedPlaylists} of ${state.progress.totalPlaylists}",
                    style = MonoTabularStyle.copy(fontSize = MaterialTheme.typography.bodySmall.fontSize),
                    color = studio.emerald,
                )
            }
            if (!state.progress.rateLimitNote.isNullOrBlank()) {
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = state.progress.rateLimitNote.orEmpty(),
                    style = MaterialTheme.typography.bodySmall,
                    color = studio.amber,
                )
            }
        }

        if (!state.lastError.isNullOrBlank()) {
            Spacer(modifier = Modifier.height(12.dp))
            Surface(
                shape = MaterialTheme.shapes.small,
                color = MaterialTheme.colorScheme.errorContainer,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.45f)),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 12.dp, top = 6.dp, bottom = 6.dp, end = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        imageVector = Icons.Outlined.ErrorOutline,
                        contentDescription = "Audit error",
                        tint = MaterialTheme.colorScheme.error,
                        modifier = Modifier.size(18.dp),
                    )
                    Text(
                        text = state.lastError.orEmpty(),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onErrorContainer,
                        modifier = Modifier
                            .weight(1f)
                            .padding(vertical = 4.dp),
                    )
                    IconButton(
                        onClick = onDismissError,
                        modifier = Modifier.testTag("dismiss_audit_error_button"),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Close,
                            contentDescription = "Dismiss audit error",
                            tint = MaterialTheme.colorScheme.onErrorContainer,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun StagedChangesCard(
    state: AuditUiState,
    expanded: Boolean,
    onToggleExpanded: () -> Unit,
    onCommit: () -> Unit,
    onUndoLast: () -> Unit,
    onRequestDiscardAll: () -> Unit,
    onNavigateToSettings: () -> Unit,
) {
    val studio = LocalStudioColors.current
    val plan = state.stagedCommitPlan
    val canCommitLive = state.authState.isConnected || plan.totalNetOps == 0
    val controlsEnabled = !state.isCommittingStaged && state.busyActionKey == null && !state.isRunning

    StudioCard(
        containerColor = studio.skyContainer.copy(alpha = 0.45f),
        borderColor = studio.sky.copy(alpha = 0.55f),
        contentPadding = 14.dp,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .testTag("staged_changes_card"),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "${state.stagedActions.size} Staged Edit${if (state.stagedActions.size == 1) "" else "s"} Pending Sync",
                    style = MaterialTheme.typography.titleSmall,
                    color = studio.sky,
                )
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = if (plan.totalNetOps == 0) {
                        "Staged edits cancel each other out · 0 Spotify API calls needed"
                    } else {
                        "${plan.totalNetOps} net update${if (plan.totalNetOps == 1) "" else "s"} across ${plan.affectedTargetCount} target${if (plan.affectedTargetCount == 1) "" else "s"} · ~${plan.estimatedApiCalls} batched API call${if (plan.estimatedApiCalls == 1) "" else "s"}"
                    },
                    style = MonoTabularStyle.copy(fontSize = MaterialTheme.typography.bodySmall.fontSize),
                    color = MaterialTheme.colorScheme.onSurface,
                )
            }
            IconButton(
                onClick = onToggleExpanded,
                modifier = Modifier.testTag("staged_changes_toggle_preview_button"),
            ) {
                Icon(
                    imageVector = if (expanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                    contentDescription = if (expanded) "Hide staged edits preview" else "Show staged edits preview",
                    tint = studio.sky,
                )
            }
        }

        if (plan.targetSummaries.isNotEmpty() || plan.conditionalLikedSwaps.isNotEmpty()) {
            Spacer(modifier = Modifier.height(8.dp))
            Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                for (target in plan.targetSummaries) {
                    val deltaParts = buildList {
                        if (target.addCount > 0) add("+${target.addCount}")
                        if (target.removeCount > 0) add("-${target.removeCount}")
                    }.joinToString(" / ")
                    Text(
                        text = "${target.label}: $deltaParts",
                        style = MonoTabularStyle.copy(fontSize = MaterialTheme.typography.labelSmall.fontSize),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (plan.conditionalLikedSwaps.isNotEmpty()) {
                    val count = plan.conditionalLikedSwaps.size
                    Text(
                        text = "Liked Songs: auto-swap up to $count single${if (count == 1) "" else "s"} if saved",
                        style = MonoTabularStyle.copy(fontSize = MaterialTheme.typography.labelSmall.fontSize),
                        color = studio.sky,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }

        if (expanded) {
            Spacer(modifier = Modifier.height(10.dp))
            HorizontalDivider(color = studio.sky.copy(alpha = 0.25f))
            Spacer(modifier = Modifier.height(8.dp))
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                state.stagedActions.forEachIndexed { idx, action ->
                    Text(
                        text = "${idx + 1}. ${action.summary}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }

        if (state.isCommittingStaged) {
            Spacer(modifier = Modifier.height(12.dp))
            val fraction = (state.commitProgress.completedApiCalls.toFloat() /
                state.commitProgress.totalApiCalls.coerceAtLeast(1).toFloat()).coerceIn(0f, 1f)
            LinearProgressIndicator(
                progress = { fraction },
                color = studio.sky,
                trackColor = studio.surfaceElevated,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(6.dp),
            )
            Spacer(modifier = Modifier.height(6.dp))
            Text(
                text = state.commitProgress.currentStepLabel.ifBlank { "Committing staged edits…" },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }

        Spacer(modifier = Modifier.height(12.dp))

        if (canCommitLive) {
            Button(
                onClick = onCommit,
                enabled = controlsEnabled,
                colors = ButtonDefaults.buttonColors(
                    containerColor = studio.sky,
                    contentColor = MaterialTheme.colorScheme.onPrimary,
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp)
                    .testTag("commit_staged_edits_button"),
            ) {
                if (state.isCommittingStaged) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(16.dp),
                        strokeWidth = 2.dp,
                        color = MaterialTheme.colorScheme.onPrimary,
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text("Committing to Spotify…", style = MaterialTheme.typography.labelLarge)
                } else {
                    Icon(
                        imageVector = Icons.Outlined.CloudUpload,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    val label = if (!plan.hasAnyWork) {
                        "Clear Cancelled Queue (0 API Calls)"
                    } else {
                        "Commit to Spotify (~${plan.estimatedApiCalls} API Call${if (plan.estimatedApiCalls == 1) "" else "s"})"
                    }
                    Text(
                        text = label,
                        style = MaterialTheme.typography.labelLarge,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        } else {
            OutlinedButton(
                onClick = onNavigateToSettings,
                border = BorderStroke(1.dp, studio.sky),
                colors = ButtonDefaults.outlinedButtonColors(contentColor = studio.sky),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp)
                    .testTag("staged_connect_spotify_button"),
            ) {
                Icon(
                    imageVector = Icons.Rounded.Settings,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                )
                Spacer(modifier = Modifier.width(6.dp))
                Text("Connect Spotify in Settings to Commit", style = MaterialTheme.typography.labelLarge)
            }
        }

        Spacer(modifier = Modifier.height(8.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            OutlinedButton(
                onClick = onUndoLast,
                enabled = controlsEnabled,
                border = BorderStroke(1.dp, studio.borderStrong),
                colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.onSurface),
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                modifier = Modifier
                    .weight(1f)
                    .height(48.dp)
                    .testTag("undo_last_staged_edit_button"),
            ) {
                Icon(
                    imageVector = Icons.AutoMirrored.Rounded.Undo,
                    contentDescription = null,
                    modifier = Modifier.size(16.dp),
                )
                Spacer(modifier = Modifier.width(4.dp))
                Text("Undo Last", style = MaterialTheme.typography.labelMedium, maxLines = 1)
            }

            OutlinedButton(
                onClick = onRequestDiscardAll,
                enabled = controlsEnabled,
                border = BorderStroke(1.dp, studio.rose.copy(alpha = 0.5f)),
                colors = ButtonDefaults.outlinedButtonColors(contentColor = studio.rose),
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                modifier = Modifier
                    .weight(1f)
                    .height(48.dp)
                    .testTag("discard_staged_edits_button"),
            ) {
                Icon(
                    imageVector = Icons.Rounded.DeleteOutline,
                    contentDescription = null,
                    modifier = Modifier.size(16.dp),
                )
                Spacer(modifier = Modifier.width(4.dp))
                Text("Discard All", style = MaterialTheme.typography.labelMedium, maxLines = 1)
            }
        }
    }
}

@Composable
private fun ManifestAccordionCard(
    manifest: List<PlaylistManifestEntry>,
    expanded: Boolean,
    onToggle: () -> Unit,
) {
    val studio = LocalStudioColors.current
    val totalTracks = manifest.sumOf { it.trackCount }

    StudioCard(contentPadding = 0.dp) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(onClick = onToggle)
                .padding(horizontal = 16.dp, vertical = 14.dp)
                .testTag("manifest_toggle_row"),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "Playlist Hierarchy Manifest",
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Text(
                    text = "${manifest.size} roles · $totalTracks total track entries",
                    style = MonoTabularStyle.copy(fontSize = MaterialTheme.typography.bodySmall.fontSize),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Icon(
                imageVector = if (expanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                contentDescription = if (expanded) "Collapse manifest" else "Expand manifest",
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        if (expanded) {
            HorizontalDivider(color = studio.border)
            Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp)) {
                manifest.forEachIndexed { idx, entry ->
                    if (idx > 0) {
                        HorizontalDivider(
                            color = studio.border,
                            modifier = Modifier.padding(vertical = 8.dp),
                        )
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = entry.displayLabel,
                                style = MaterialTheme.typography.titleSmall,
                                color = MaterialTheme.colorScheme.onSurface,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                text = buildString {
                                    append(entry.ruleSummary)
                                    if (!entry.statusNote.isNullOrBlank()) {
                                        append(" · ${entry.statusNote}")
                                    }
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = when (entry.status) {
                                    PlaylistFetchStatus.COMPLETED_CACHED -> studio.sky
                                    PlaylistFetchStatus.PARTIAL -> studio.amber
                                    PlaylistFetchStatus.NOT_FETCHED -> studio.rose
                                    else -> MaterialTheme.colorScheme.onSurfaceVariant
                                },
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        Spacer(modifier = Modifier.width(12.dp))
                        Text(
                            text = if (entry.status == PlaylistFetchStatus.SKIPPED_UNCONFIGURED) {
                                "—"
                            } else {
                                "${entry.trackCount}"
                            },
                            style = MonoTabularStyle.copy(
                                fontSize = MaterialTheme.typography.titleSmall.fontSize,
                                fontWeight = FontWeight.SemiBold,
                            ),
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun FindingsSummaryCard(
    result: AuditResult,
    copiedNotice: Boolean,
    onCopyMarkdown: () -> Unit,
) {
    val studio = LocalStudioColors.current
    val isMockResult = result.manifest.any { it.statusNote == "mock" }
    val cacheNote = when {
        isMockResult -> "Mock Dev Mode (0 API calls)"
        result.cachedPlaylistCount > 0 && result.livePlaylistCount == 0 ->
            "From cache / snapshot (0 item pages)"
        result.cachedPlaylistCount > 0 ->
            "${result.cachedPlaylistCount} cached, ${result.livePlaylistCount} live"
        else ->
            "${result.livePlaylistCount} live playlists"
    }

    StudioCard {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "${result.exactDiscrepancyCount} Exact Discrepancies",
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Text(
                    text = "${formatTimestamp(result.auditedAtMs)} · $cacheNote",
                    style = MonoTabularStyle.copy(fontSize = MaterialTheme.typography.bodySmall.fontSize),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            OutlinedButton(
                onClick = onCopyMarkdown,
                border = BorderStroke(1.dp, studio.borderStrong),
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                modifier = Modifier.testTag("copy_markdown_report_button"),
            ) {
                Icon(
                    imageVector = Icons.Outlined.ContentCopy,
                    contentDescription = null,
                    modifier = Modifier.size(16.dp),
                )
                Spacer(modifier = Modifier.width(6.dp))
                Text(
                    text = if (copiedNotice) "Copied" else "Copy Report",
                    style = MaterialTheme.typography.labelMedium,
                )
            }
        }

        Spacer(modifier = Modifier.height(14.dp))
        HorizontalDivider(color = studio.border)
        Spacer(modifier = Modifier.height(12.dp))

        // 4-column unboxed tabular summary metrics
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            MetricColumn("Missing", result.missingFromCumulative.size, studio.amber, Modifier.weight(1f))
            MetricColumn("Extra", result.extraInCumulative.size, studio.rose, Modifier.weight(1f))
            MetricColumn("Duplicates", result.duplicateAcrossTiers.size, studio.sky, Modifier.weight(1f))
            MetricColumn("Versions", result.versionDuplicates.size, studio.violet, Modifier.weight(1f))
        }
    }
}

@Composable
private fun MetricColumn(
    label: String,
    value: Int,
    accent: Color,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier,
        horizontalAlignment = Alignment.Start,
    ) {
        Text(
            text = value.toString(),
            style = MonoTabularStyle.copy(
                fontSize = MaterialTheme.typography.titleLarge.fontSize,
                fontWeight = FontWeight.Bold,
            ),
            color = if (value > 0) accent else MaterialTheme.colorScheme.onSurface,
        )
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun SectionLabel(title: String, count: Int, accent: Color) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 4.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.titleSmall,
            color = accent,
        )
        Text(
            text = "$count",
            style = MonoTabularStyle.copy(
                fontSize = MaterialTheme.typography.labelMedium.fontSize,
                fontWeight = FontWeight.SemiBold,
            ),
            color = accent,
        )
    }
}
