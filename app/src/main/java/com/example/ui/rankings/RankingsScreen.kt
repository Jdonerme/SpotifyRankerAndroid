package com.example.ui.rankings

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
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
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.Leaderboard
import androidx.compose.material.icons.outlined.RadioButtonUnchecked
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.SwapVert
import androidx.compose.material.icons.outlined.Sync
import androidx.compose.material.icons.outlined.SyncAlt
import androidx.compose.material.icons.rounded.Bolt
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Snackbar
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.data.db.FavoriteEntityType
import com.example.domain.SeedProgress
import com.example.domain.SeedStepStatus
import com.example.domain.SeedSummary
import com.example.ui.components.LeaderboardFastScrollOverlay
import com.example.ui.components.LibrarySyncReviewSheet
import com.example.ui.components.StudioCard
import com.example.ui.components.rememberSyncActionWithNotificationPermission
import com.example.ui.favorites.FavoriteEntitiesViewModel
import com.example.ui.favorites.FavoriteEntityLeaderboardContent
import com.example.ui.favorites.FavoriteEntityReorderView
import com.example.ui.favorites.FavoriteEntitySuggestionsView
import com.example.ui.favorites.FavoriteLeaderboardSubView
import com.example.ui.favorites.RankingCategorySubTabBar
import com.example.ui.favorites.RankingCategoryTab
import com.example.ui.theme.LocalStudioColors
import com.example.ui.theme.MonoTabularStyle
import kotlinx.coroutines.delay

@Composable
fun RankingsScreen(
    viewModel: RankingsViewModel,
    favoriteEntitiesViewModel: FavoriteEntitiesViewModel,
    selectedCategory: RankingCategoryTab,
    onSelectCategory: (RankingCategoryTab) -> Unit,
    resetToTopEpoch: Long = 0L,
    onNavigateToAudit: () -> Unit,
    onOpenTierMoveSuggestions: () -> Unit,
    onNavigateToSettings: () -> Unit,
    onReconnectSpotify: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val favoriteState by favoriteEntitiesViewModel.uiState.collectAsStateWithLifecycle()
    val librarySyncState by viewModel.librarySyncState.collectAsStateWithLifecycle()
    val liveVersionLookupState by viewModel.liveVersionLookupState.collectAsStateWithLifecycle()
    val snippetState by viewModel.snippetPlaybackState.collectAsStateWithLifecycle()
    val searchQuery by viewModel.searchQueryState.collectAsStateWithLifecycle()
    val favoriteSearchQuery by favoriteEntitiesViewModel.leaderboardSearchState.collectAsStateWithLifecycle()
    val studio = LocalStudioColors.current
    var lastHandledSubViewResetEpoch by rememberSaveable { mutableLongStateOf(resetToTopEpoch) }
    var showReseedDialog by remember { mutableStateOf(false) }
    var preserveHistoryChecked by remember { mutableStateOf(true) }
    var alsoSeedFavoritesChecked by remember { mutableStateOf(true) }
    var detailTrackRow by remember { mutableStateOf<RankedTrackRow?>(null) }
    val triggerLibrarySync = rememberSyncActionWithNotificationPermission { viewModel.checkLibrarySync() }

    LaunchedEffect(resetToTopEpoch) {
        if (resetToTopEpoch > lastHandledSubViewResetEpoch) {
            detailTrackRow = null
            if (state.subView == RankingsSubView.TIER1_AUTO_SORT ||
                state.subView == RankingsSubView.EFFECTIVE_ROTATION
            ) {
                viewModel.closeSubView()
            }
            if (favoriteState.leaderboardSubView == FavoriteLeaderboardSubView.SUGGESTIONS ||
                favoriteState.leaderboardSubView == FavoriteLeaderboardSubView.REORDER
            ) {
                favoriteEntitiesViewModel.closeLeaderboardSubView()
            }
            lastHandledSubViewResetEpoch = resetToTopEpoch
        }
    }

    val isMockMode = state.settings.mockDevModeEnabled
    val isDbFrozen = state.settings.freezeLocalDb
    val isSinglePlaylistMode = state.settings.isSinglePlaylistMode
    val canSeed = isMockMode || state.authState.isConnected ||
        (state.settings.cacheModeEnabled && state.cacheSummary.playlistCount > 0)

    if (selectedCategory != RankingCategoryTab.SONGS) {
        val activeEntityType = if (selectedCategory == RankingCategoryTab.ALBUMS) {
            FavoriteEntityType.ALBUM
        } else {
            FavoriteEntityType.ARTIST
        }
        when (favoriteState.leaderboardSubView) {
            FavoriteLeaderboardSubView.SUGGESTIONS -> {
                FavoriteEntitySuggestionsView(
                    entityType = activeEntityType,
                    state = favoriteState,
                    onApplySuggestion = { favoriteEntitiesViewModel.applySuggestion(it) },
                    onDismissSuggestion = { favoriteEntitiesViewModel.dismissSuggestion(it) },
                    onRestoreDismissed = { favoriteEntitiesViewModel.restoreDismissedSuggestions() },
                    onReconnectSpotify = onReconnectSpotify,
                    onBack = { favoriteEntitiesViewModel.closeLeaderboardSubView() },
                )
                return
            }
            FavoriteLeaderboardSubView.REORDER -> {
                FavoriteEntityReorderView(
                    entityType = activeEntityType,
                    reorderState = favoriteState.reorderState,
                    onRefreshPlan = { favoriteEntitiesViewModel.refreshReorderPlan(activeEntityType) },
                    onExecutePlan = { favoriteEntitiesViewModel.executeReorderPlan() },
                    onOpenSettings = {
                        favoriteEntitiesViewModel.closeLeaderboardSubView()
                        onNavigateToSettings()
                    },
                    onBack = { favoriteEntitiesViewModel.closeLeaderboardSubView() },
                )
                return
            }
            FavoriteLeaderboardSubView.BINARY_SEARCH_RANK -> {
                EntityBinarySearchRankView(
                    state = favoriteState.binarySearchState,
                    topSongsByKey = if (activeEntityType == FavoriteEntityType.ALBUM) {
                        favoriteState.albumTopSongsByKey
                    } else {
                        favoriteState.artistTopSongsByKey
                    },
                    scoreMetricsByKey = favoriteState.metricsFor(activeEntityType),
                    onVote = { favoriteEntitiesViewModel.voteBinarySearch(it) },
                    onSkip = { favoriteEntitiesViewModel.skipBinarySearchChallenger() },
                    onUndoStep = { favoriteEntitiesViewModel.undoBinarySearchStep() },
                    onUndoCompleted = { favoriteEntitiesViewModel.undoCompletedBinarySearch() },
                    onDoneLocate = { favoriteEntitiesViewModel.finishBinarySearchAndLocate() },
                    onCancel = { favoriteEntitiesViewModel.cancelBinarySearch() },
                    onLoadEntityDetail = { favoriteEntitiesViewModel.loadEntityDetailSnapshot(it) },
                    modifier = modifier,
                )
                return
            }
            FavoriteLeaderboardSubView.LIST -> Unit
        }
    }

    when (state.subView) {
        RankingsSubView.TIER1_AUTO_SORT -> {
            Tier1AutoSortView(
                state = state.tier1AutoSort,
                isMockMode = isMockMode,
                isDbFrozen = isDbFrozen,
                isSinglePlaylistMode = isSinglePlaylistMode,
                onSelectSortBasis = { viewModel.refreshTier1Plan(useEffectiveScore = it) },
                onRefreshPlan = { viewModel.refreshTier1Plan() },
                onExecutePlan = { viewModel.executeTier1AutoSort() },
                onSimulateMockMovers = { viewModel.simulateMockBoundaryMovers() },
                onBack = { viewModel.closeSubView() },
                modifier = modifier,
            )
            return
        }
        RankingsSubView.EFFECTIVE_ROTATION -> {
            EffectiveRotationView(
                state = state.effectiveRotation,
                isDbFrozen = isDbFrozen,
                recencyWindowDays = state.settings.phase3Config.recentBoostWindowDays,
                onRefreshPlan = { viewModel.refreshEffectiveRotationPlan() },
                onExecuteSync = { viewModel.executeEffectiveRotationSync() },
                onOpenSettings = {
                    viewModel.closeSubView()
                    onNavigateToSettings()
                },
                onBack = { viewModel.closeSubView() },
                modifier = modifier,
            )
            return
        }
        RankingsSubView.BINARY_SEARCH_RANK -> {
            BinarySearchRankView(
                state = state.binarySearchState,
                snippetState = snippetState,
                showTierBadge = !isSinglePlaylistMode,
                onVote = { viewModel.voteBinarySearch(it) },
                onSkip = { viewModel.skipBinarySearchChallenger() },
                onUndoStep = { viewModel.undoBinarySearchStep() },
                onUndoCompleted = { viewModel.undoCompletedBinarySearch() },
                onDoneLocate = { viewModel.finishBinarySearchAndLocate() },
                onCancel = { viewModel.cancelBinarySearch() },
                onToggleSnippet = { viewModel.toggleTrackSnippet(it) },
                onStopSnippet = { viewModel.stopTrackSnippet() },
                onLoadTrackDetail = { viewModel.loadTrackDetailSnapshot(it) },
                modifier = modifier,
            )
            return
        }
        RankingsSubView.LEADERBOARD -> Unit
    }

    if (librarySyncState.pendingDiff != null) {
        LibrarySyncReviewSheet(
            state = librarySyncState,
            isDbFrozen = isDbFrozen,
            onToggleRemovalId = { viewModel.toggleLibrarySyncRemoval(it) },
            onSelectAllRemovals = { viewModel.setAllLibrarySyncRemovals(it) },
            onToggleCandidateRemovalKey = { viewModel.toggleLibrarySyncCandidateRemoval(it) },
            onSelectAllCandidateRemovals = { viewModel.setAllLibrarySyncCandidateRemovals(it) },
            onToggleApplyModifiers = { viewModel.setLibrarySyncApplyModifiers(it) },
            onConfirmApply = { viewModel.confirmApplyLibrarySync() },
            onDismiss = { viewModel.dismissLibrarySyncSheet() },
        )
    }

    liveVersionLookupState?.let { lookup ->
        LiveVersionPickerSheet(
            state = lookup,
            onStageSwap = { viewModel.stageLiveVersionSwap(it) },
            onRetry = { viewModel.findLiveVersionsForTrack(lookup.track) },
            onDismiss = { viewModel.dismissLiveVersionLookup() },
        )
    }

    if (showReseedDialog) {
        AlertDialog(
            onDismissRequest = { showReseedDialog = false },
            containerColor = MaterialTheme.colorScheme.surface,
            title = {
                Text(
                    text = if (state.allTrackCount == 0) "Seed Elo Database?" else "Re-Seed Elo Database?",
                    style = MaterialTheme.typography.titleLarge,
                )
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        text = when {
                            isSinglePlaylistMode && isMockMode ->
                                "Seeds your mock single playlist (0 API calls) using your selected Single-Playlist seed style (Playlist Order: 2000 → 1600, pre-calibrated RD 120 / 15m; Neutral: 1500, RD 200 / 0m)."
                            isSinglePlaylistMode ->
                                "Fetches your configured single playlist using your selected seed style (Neutral 1500 / RD 200 or Playlist Order 2000 → 1600 / pre-calibrated RD 120, 15m)."
                            isMockMode ->
                                "Uses deterministic Offline Mock Dev Mode playlists (0 API calls) for your ${state.settings.tierCount}-tier setup and ${state.settings.modifierRules.size} modifier rule(s). Tier 1 seeds 2000 → 1600 pre-calibrated (RD 120, 15m); Tiers 2–${state.settings.tierCount} start at RD 200, 0m."
                            else ->
                                "Fetches Tiers 1–${state.settings.tierCount} and ${state.settings.modifierRules.size} modifier rule(s) to compute fresh baseline Elo ratings. Tier 1 seeds 2000 → 1600 pre-calibrated (RD 120, 15m); Tiers 2–${state.settings.tierCount} start at RD 200, 0m."
                        },
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (state.allTrackCount > 0) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Checkbox(
                                checked = preserveHistoryChecked,
                                onCheckedChange = { preserveHistoryChecked = it },
                                modifier = Modifier.testTag("reseed_preserve_history_checkbox"),
                            )
                            Spacer(modifier = Modifier.width(4.dp))
                            Text(
                                text = "Preserve listening history (PlayEvent & sessions)",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                        }
                    }
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Checkbox(
                            checked = alsoSeedFavoritesChecked,
                            onCheckedChange = { alsoSeedFavoritesChecked = it },
                            modifier = Modifier.testTag("reseed_also_favorites_checkbox"),
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                        Text(
                            text = "Also seed Favorite Albums & Artists together",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                    }
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        showReseedDialog = false
                        viewModel.seedEloDatabase(
                            wipeHistory = !preserveHistoryChecked,
                            alsoSeedFavorites = alsoSeedFavoritesChecked,
                        )
                    },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = studio.emerald,
                        contentColor = MaterialTheme.colorScheme.onPrimary,
                    ),
                    modifier = Modifier.testTag("confirm_seed_elo_button"),
                ) {
                    Text("Seed Database")
                }
            },
            dismissButton = {
                TextButton(onClick = { showReseedDialog = false }) {
                    Text("Cancel")
                }
            },
        )
    }

    val lazyListState = rememberLazyListState()
    var lastHandledSongsResetEpoch by rememberSaveable { mutableLongStateOf(resetToTopEpoch) }
    val snackbarHostState = remember { SnackbarHostState() }

    LaunchedEffect(resetToTopEpoch, selectedCategory) {
        if (resetToTopEpoch > lastHandledSongsResetEpoch) {
            detailTrackRow = null
            if (state.dragState.pendingScrollToTrackId == null) {
                lazyListState.scrollToItem(0)
            }
            lastHandledSongsResetEpoch = resetToTopEpoch
        }
    }
    val density = LocalDensity.current
    val haptic = LocalHapticFeedback.current
    val autoScrollEdgePx = remember(density) { with(density) { 112.dp.toPx() } }
    val handleMaxXPx = remember(density) { with(density) { 72.dp.toPx() } }
    val latestDisplayedTracks by rememberUpdatedState(state.displayedTracks)

    val dragController = rememberLeaderboardDragController<RankedTrackRow>(
        lazyListState = lazyListState,
        keyOf = { it.entity.trackId },
        onCommit = { snapshot, fromIndex, toIndex ->
            viewModel.stageDragReorder(snapshot, fromIndex, toIndex)
        },
        maxScrollBoostPx = LeaderboardDragController.LEADERBOARD_MAX_SCROLL_BOOST_PX,
    )

    val isEditMode = state.dragState.isEditMode && state.sortMode == RankingsSortMode.PURE_ELO && !isDbFrozen
    val isFiltered = state.searchQuery.isNotBlank() || state.selectedTier != TierFilter.ALL
    val renderedTracks = dragController.activeRows(state.displayedTracks)

    BackHandler(enabled = selectedCategory == RankingCategoryTab.SONGS && isEditMode && state.dragState.hasPendingEdits) {
        viewModel.requestOpenSaveConfirm()
    }

    LaunchedEffect(state.dragState.completedCategoryTarget) {
        val targetName = state.dragState.completedCategoryTarget ?: return@LaunchedEffect
        val targetTab = RankingCategoryTab.entries.firstOrNull { it.name == targetName }
        if (targetTab != null) {
            onSelectCategory(targetTab)
            favoriteEntitiesViewModel.closeLeaderboardSubView()
        }
        viewModel.consumeCompletedCategoryTarget()
    }

    if (state.dragState.showSaveConfirmDialog) {
        EditOrderConfirmDialog(
            moves = state.dragState.stagedMoveSummaries,
            isCommitting = state.dragState.isCommitting,
            onSave = { viewModel.confirmSaveStagedEdits() },
            onBackToEditing = { viewModel.dismissSaveConfirmAndKeepEditing() },
            onDiscard = { viewModel.discardStagedEditsAndExit() },
        )
    }

    detailTrackRow?.let { selectedRow ->
        val freshRow = remember(selectedRow, state.displayedTracks) {
            state.displayedTracks.firstOrNull { it.entity.trackId == selectedRow.entity.trackId } ?: selectedRow
        }
        var detailRecentForm by remember(freshRow.entity.trackId, freshRow.entity.matchCount) {
            mutableStateOf<com.example.domain.TrackRecentForm?>(null)
        }
        LaunchedEffect(freshRow.entity.trackId, freshRow.entity.matchCount) {
            detailRecentForm = viewModel.loadTrackRecentForm(freshRow.entity)
        }
        TrackDetailBottomSheet(
            row = freshRow,
            showTierBadge = !isSinglePlaylistMode,
            showLocateAction = isFiltered,
            canRankSong = !isDbFrozen && state.allTrackCount >= 2,
            recentBoostWindowDays = state.settings.phase3Config.recentBoostWindowDays,
            earFatigueWindowDays = state.settings.phase3Config.earFatigueWindowDays,
            recentForm = detailRecentForm,
            onRankSongClick = { viewModel.startBinarySearchRank(freshRow.entity.trackId) },
            onLocateClick = { viewModel.locateTrackInFullList(freshRow.entity.trackId) },
            onDismiss = { detailTrackRow = null },
        )
    }

    // Frame-synced velocity-scaled edge auto-scroll loop while dragging a track near top/bottom edge
    LaunchedEffect(dragController.draggingKey) {
        if (dragController.draggingKey == null) return@LaunchedEffect
        var lastFrameNanos = withFrameNanos { it }
        while (dragController.isDragging) {
            val frameNanos = withFrameNanos { it }
            val dtFactor = ((frameNanos - lastFrameNanos) / 16_666_667f).coerceIn(0.25f, 3f)
            lastFrameNanos = frameNanos
            dragController.performAutoScrollStep(autoScrollEdgePx, dtFactor)
        }
    }

    // Smooth scroll to track after "Locate in Full List" clears search/tier filters
    LaunchedEffect(
        state.dragState.pendingScrollToTrackId,
        state.displayedTracks,
        state.searchQuery,
        state.selectedTier,
    ) {
        val targetId = state.dragState.pendingScrollToTrackId ?: return@LaunchedEffect
        if (state.searchQuery.isNotEmpty() || state.selectedTier != TierFilter.ALL) return@LaunchedEffect
        val trackIndex = state.displayedTracks.indexOfFirst { it.entity.trackId == targetId }
        if (trackIndex >= 0) {
            var headerItemsBeforeTracks = 2 // header + category_subtabs
            if (state.authState.needsScopeUpgrade && !isMockMode) headerItemsBeforeTracks += 1
            if (isDbFrozen) headerItemsBeforeTracks += 1
            if (state.isSeeding && state.seedProgress != null) headerItemsBeforeTracks += 1
            if (!state.seedError.isNullOrBlank()) headerItemsBeforeTracks += 1
            if (state.lastSeedSummary != null) headerItemsBeforeTracks += 1
            // phase3_actions + controls
            headerItemsBeforeTracks += 2
            val targetLazyIndex = (headerItemsBeforeTracks + trackIndex - 2).coerceAtLeast(0)
            lazyListState.animateScrollToItem(targetLazyIndex)
            viewModel.consumePendingScroll()
        }
    }

    // Auto-fade highlight & delta pill after drop or Locate jump (keep preview delta pills visible while editing)
    LaunchedEffect(state.dragState.highlightedTrackId, state.dragState.isEditMode) {
        val highlighted = state.dragState.highlightedTrackId ?: return@LaunchedEffect
        if (state.dragState.isEditMode) return@LaunchedEffect
        delay(2600L)
        viewModel.clearRowHighlight(highlighted)
    }

    // Show Undo / informational snackbars for drag-to-rank actions (Songs)
    LaunchedEffect(state.dragState.transientNotice?.id) {
        val notice = state.dragState.transientNotice ?: return@LaunchedEffect
        snackbarHostState.currentSnackbarData?.dismiss()
        val result = snackbarHostState.showSnackbar(
            message = notice.message,
            actionLabel = if (notice.showUndoAction) "Undo" else null,
            duration = if (notice.showUndoAction) SnackbarDuration.Long else SnackbarDuration.Short,
        )
        if (result == SnackbarResult.ActionPerformed && notice.showUndoAction) {
            viewModel.undoLastDragReorder()
        } else {
            viewModel.dismissTransientNotice()
        }
    }

    // Show Undo / informational snackbars for Albums & Artists actions
    LaunchedEffect(favoriteState.notice?.id) {
        val favNotice = favoriteState.notice ?: return@LaunchedEffect
        snackbarHostState.currentSnackbarData?.dismiss()
        val result = snackbarHostState.showSnackbar(
            message = favNotice.message,
            actionLabel = if (favNotice.showUndoDrag) "Undo" else null,
            duration = if (favNotice.showUndoDrag) SnackbarDuration.Long else SnackbarDuration.Short,
        )
        if (result == SnackbarResult.ActionPerformed && favNotice.showUndoDrag) {
            favoriteEntitiesViewModel.undoLastDragReorder()
        } else {
            favoriteEntitiesViewModel.dismissNotice()
        }
    }

    Box(
        modifier = modifier.fillMaxSize(),
        contentAlignment = Alignment.TopCenter,
    ) {
        if (selectedCategory != RankingCategoryTab.SONGS) {
            val activeEntityType = if (selectedCategory == RankingCategoryTab.ALBUMS) {
                FavoriteEntityType.ALBUM
            } else {
                FavoriteEntityType.ARTIST
            }
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .widthIn(max = 720.dp)
                    .padding(horizontal = 16.dp, vertical = 16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Leaderboard",
                            style = MaterialTheme.typography.headlineSmall,
                            color = MaterialTheme.colorScheme.onBackground,
                        )
                        Spacer(modifier = Modifier.height(2.dp))
                        val entities = favoriteState.entitiesFor(activeEntityType)
                        val inPl = entities.count { it.inPlaylist }
                        Text(
                            text = "${entities.size} ${activeEntityType.pluralLabel.lowercase()} · $inPl in playlist · ${entities.size - inPl} library candidates",
                            style = MonoTabularStyle.copy(fontSize = MaterialTheme.typography.bodySmall.fontSize),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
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

                RankingCategorySubTabBar(
                    selected = selectedCategory,
                    onSelect = {
                        onSelectCategory(it)
                        favoriteEntitiesViewModel.closeLeaderboardSubView()
                    },
                    testTagPrefix = "leaderboard_subtab",
                )

                FavoriteEntityLeaderboardContent(
                    entityType = activeEntityType,
                    state = favoriteState,
                    searchQuery = favoriteSearchQuery,
                    resetToTopEpoch = resetToTopEpoch,
                    onSelectFilter = { favoriteEntitiesViewModel.selectLeaderboardFilter(it) },
                    onSelectSortMode = { favoriteEntitiesViewModel.selectLeaderboardSortMode(it) },
                    onSearchChange = { favoriteEntitiesViewModel.updateLeaderboardSearch(it) },
                    onToggleEditMode = { favoriteEntitiesViewModel.setEditMode(it) },
                    onMoveEntity = { rows, from, to ->
                        favoriteEntitiesViewModel.moveEntityInLeaderboard(activeEntityType, rows, from, to)
                    },
                    onUndoDrag = { favoriteEntitiesViewModel.undoLastDragReorder() },
                    onOpenSuggestions = { favoriteEntitiesViewModel.openSuggestionsView() },
                    onOpenReorder = { favoriteEntitiesViewModel.openReorderView(activeEntityType) },
                    onSeedFavoritesOnly = { favoriteEntitiesViewModel.seedFavoritesOnly(wipeEntityLogs = false) },
                    onManualAddCandidate = { favoriteEntitiesViewModel.manualAddCandidateToPlaylist(it) },
                    onNavigateToSettings = onNavigateToSettings,
                    onReconnectSpotify = onReconnectSpotify,
                    onRankEntity = { favoriteEntitiesViewModel.startBinarySearchRank(it) },
                    onLocateEntity = { favoriteEntitiesViewModel.locateEntityInFullList(it) },
                    onConsumePendingScroll = { favoriteEntitiesViewModel.consumePendingScroll() },
                    onClearHighlight = { favoriteEntitiesViewModel.clearHighlight(it) },
                    onLoadEntityRecentForm = { favoriteEntitiesViewModel.loadEntityRecentForm(it) },
                    onSyncEntity = { favoriteEntitiesViewModel.syncTargetedEntity(it) },
                    modifier = Modifier.weight(1f),
                )
            }
        } else {
        val songsHeaderCount = remember(
            state.authState.needsScopeUpgrade,
            isMockMode,
            isDbFrozen,
            state.isSeeding,
            state.seedProgress,
            state.seedError,
            state.lastSeedSummary,
            state.allTrackCount,
        ) {
            var count = 2 // header + category_subtabs
            if (state.authState.needsScopeUpgrade && !isMockMode) count += 1
            if (isDbFrozen) count += 1
            if (state.isSeeding && state.seedProgress != null) count += 1
            if (!state.seedError.isNullOrBlank()) count += 1
            if (state.lastSeedSummary != null) count += 1
            if (state.allTrackCount > 0) count += 2 // phase3_actions + controls
            count
        }
        Box(
            modifier = Modifier
                .fillMaxSize()
                .widthIn(max = 720.dp)
                .background(MaterialTheme.colorScheme.background)
                .clipToBounds()
                .leaderboardDragGestureHost(
                    enabled = isEditMode && state.displayedTracks.size >= 2,
                    dragController = dragController,
                    sourceRowsProvider = { latestDisplayedTracks },
                    keyOf = { it.entity.trackId },
                    handleMaxXPx = handleMaxXPx,
                    edgeZonePx = autoScrollEdgePx,
                    onDragHaptic = { haptic.performHapticFeedback(HapticFeedbackType.LongPress) },
                ),
        ) {
        LazyColumn(
            state = lazyListState,
            modifier = Modifier
                .fillMaxSize()
                .background(MaterialTheme.colorScheme.background)
                .clipToBounds(),
            contentPadding = PaddingValues(start = 16.dp, top = 16.dp, end = 20.dp, bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            // Header
            item(key = "header") {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Leaderboard",
                                style = MaterialTheme.typography.headlineSmall,
                                color = MaterialTheme.colorScheme.onBackground,
                            )
                            Spacer(modifier = Modifier.height(2.dp))
                            Text(
                                text = if (state.allTrackCount > 0) {
                                    val modeTag = if (isSinglePlaylistMode) "Single-Playlist · " else ""
                                    "$modeTag${state.allTrackCount} ranked tracks · Pure Elo & Hot Factor"
                                } else if (isSinglePlaylistMode) {
                                    "Single-Playlist Mode · Neutral 1500 or order seeding"
                                } else {
                                    "Baseline seeding & leaderboard"
                                },
                                style = MonoTabularStyle.copy(fontSize = MaterialTheme.typography.bodySmall.fontSize),
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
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
                    if (state.allTrackCount > 0 && canSeed) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Button(
                                onClick = triggerLibrarySync,
                                enabled = !state.isSeeding && !librarySyncState.isChecking && !isDbFrozen,
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = studio.emerald,
                                    contentColor = MaterialTheme.colorScheme.background,
                                ),
                                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
                                modifier = Modifier
                                    .weight(1f)
                                    .height(48.dp)
                                    .testTag("rankings_sync_library_button"),
                            ) {
                                if (librarySyncState.isChecking) {
                                    CircularProgressIndicator(
                                        strokeWidth = 2.dp,
                                        modifier = Modifier.size(16.dp),
                                        color = MaterialTheme.colorScheme.background,
                                    )
                                    Spacer(modifier = Modifier.width(8.dp))
                                    Text(
                                        text = librarySyncState.progressLabel ?: "Checking…",
                                        style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                } else {
                                    Icon(
                                        imageVector = Icons.Outlined.Sync,
                                        contentDescription = null,
                                        modifier = Modifier.size(17.dp),
                                    )
                                    Spacer(modifier = Modifier.width(6.dp))
                                    Text(
                                        text = if (isDbFrozen) "DB Frozen" else "Sync Library",
                                        style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                                        maxLines = 1,
                                    )
                                }
                            }
                            OutlinedButton(
                                onClick = {
                                    preserveHistoryChecked = true
                                    showReseedDialog = true
                                },
                                enabled = !state.isSeeding && !librarySyncState.isChecking && !isDbFrozen,
                                border = BorderStroke(1.dp, if (isDbFrozen) studio.amber.copy(alpha = 0.5f) else studio.borderStrong),
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                                modifier = Modifier
                                    .height(48.dp)
                                    .testTag("rankings_reseed_button"),
                            ) {
                                Icon(
                                    imageVector = Icons.Outlined.Refresh,
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp),
                                )
                                Spacer(modifier = Modifier.width(6.dp))
                                Text(
                                    text = "Re-Seed",
                                    style = MaterialTheme.typography.labelMedium,
                                )
                            }
                        }
                    }
                }
            }

            item(key = "category_subtabs") {
                RankingCategorySubTabBar(
                    selected = selectedCategory,
                    onSelect = { target ->
                        if (target != RankingCategoryTab.SONGS && isEditMode && state.dragState.hasPendingEdits) {
                            viewModel.requestOpenSaveConfirm(pendingCategoryName = target.name)
                        } else {
                            onSelectCategory(target)
                            favoriteEntitiesViewModel.closeLeaderboardSubView()
                        }
                    },
                    testTagPrefix = "leaderboard_subtab",
                )
            }

            if (isDbFrozen) {
                item(key = "db_frozen_notice") {
                    StudioCard(
                        containerColor = studio.amberContainer,
                        borderColor = studio.amber.copy(alpha = 0.4f),
                        contentPadding = 12.dp,
                    ) {
                        Text(
                            text = "Local Room DB is frozen in Settings — re-seeding is locked while you inspect rankings or test backups.",
                            style = MaterialTheme.typography.bodySmall,
                            color = studio.amber,
                        )
                    }
                }
            }

            // Live Seeding Progress Stepper
            if (state.isSeeding && state.seedProgress != null) {
                item(key = "seeding_stepper") {
                    SeedingStepperCard(progress = state.seedProgress!!)
                }
            }

            // Seed Error Banner
            if (!state.seedError.isNullOrBlank()) {
                item(key = "seed_error") {
                    StudioCard(
                        containerColor = MaterialTheme.colorScheme.errorContainer,
                        borderColor = MaterialTheme.colorScheme.error.copy(alpha = 0.45f),
                        contentPadding = 12.dp,
                    ) {
                        Row(
                            verticalAlignment = Alignment.Top,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.ErrorOutline,
                                contentDescription = "Seeding error",
                                tint = MaterialTheme.colorScheme.error,
                                modifier = Modifier.size(18.dp),
                            )
                            Text(
                                text = state.seedError.orEmpty(),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onErrorContainer,
                                modifier = Modifier.weight(1f),
                            )
                            IconButton(onClick = { viewModel.dismissSeedError() }) {
                                Icon(
                                    imageVector = Icons.Rounded.Close,
                                    contentDescription = "Dismiss error",
                                    modifier = Modifier.size(18.dp),
                                )
                            }
                        }
                    }
                }
            }

            // Post-Seed Summary Card + Non-Blocking Duplicate Warning
            if (state.lastSeedSummary != null) {
                item(key = "seed_summary") {
                    SeedSummaryCard(
                        summary = state.lastSeedSummary!!,
                        onDismiss = { viewModel.dismissSeedSummary() },
                        onOpenAudit = onNavigateToAudit,
                    )
                }
            }

            // Empty State when DB has no seeded tracks yet
            if (state.allTrackCount == 0 && !state.isSeeding) {
                item(key = "empty_state") {
                    RankingsEmptyStateCard(
                        canSeed = canSeed,
                        isMockMode = isMockMode,
                        isDbFrozen = isDbFrozen,
                        tierCount = state.settings.tierCount,
                        modifierRuleCount = state.settings.modifierRules.size,
                        seedStyle = state.settings.singlePlaylistSeedStyle,
                        onSeed = {
                            preserveHistoryChecked = true
                            viewModel.seedEloDatabase(
                                wipeHistory = false,
                                alsoSeedFavorites = alsoSeedFavoritesChecked,
                            )
                        },
                        alsoSeedFavorites = alsoSeedFavoritesChecked,
                        onAlsoSeedFavoritesChange = { alsoSeedFavoritesChecked = it },
                        onConfigureSettings = onNavigateToSettings,
                    )
                }
            }

            // Leaderboard Controls & Rows
            if (state.allTrackCount > 0) {
                // Phase 3 & 4 Actions: Tier Sync, Sort Tier 1 / Sort Playlist, Listen More Smart Queue
                item(key = "phase3_actions") {
                    val syncCount = state.tierSync.visibleSuggestions.size
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (!isSinglePlaylistMode) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                if (syncCount > 0) {
                                    Button(
                                        onClick = onOpenTierMoveSuggestions,
                                        colors = ButtonDefaults.buttonColors(
                                            containerColor = studio.emeraldContainer,
                                            contentColor = studio.emerald,
                                        ),
                                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                                        modifier = Modifier
                                            .weight(1f)
                                            .height(48.dp)
                                            .testTag("open_tier_sync_queue_button"),
                                    ) {
                                        Icon(
                                            imageVector = Icons.Outlined.SyncAlt,
                                            contentDescription = null,
                                            modifier = Modifier.size(16.dp),
                                        )
                                        Spacer(modifier = Modifier.width(6.dp))
                                        Text(
                                            text = "Tier Moves ($syncCount)",
                                            style = MaterialTheme.typography.labelMedium,
                                            maxLines = 1,
                                        )
                                    }
                                } else {
                                    OutlinedButton(
                                        onClick = onOpenTierMoveSuggestions,
                                        border = BorderStroke(1.dp, studio.borderStrong),
                                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                                        modifier = Modifier
                                            .weight(1f)
                                            .height(48.dp)
                                            .testTag("open_tier_sync_queue_button"),
                                    ) {
                                        Icon(
                                            imageVector = Icons.Outlined.SyncAlt,
                                            contentDescription = null,
                                            modifier = Modifier.size(16.dp),
                                        )
                                        Spacer(modifier = Modifier.width(6.dp))
                                        Text(
                                            text = "Tier Moves (0)",
                                            style = MaterialTheme.typography.labelMedium,
                                            maxLines = 1,
                                        )
                                    }
                                }

                                OutlinedButton(
                                    onClick = { viewModel.openTier1AutoSort() },
                                    border = BorderStroke(1.dp, studio.borderStrong),
                                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                                    modifier = Modifier
                                        .weight(1f)
                                        .height(48.dp)
                                        .testTag("open_tier1_autosort_button"),
                                ) {
                                    Icon(
                                        imageVector = Icons.Outlined.SwapVert,
                                        contentDescription = null,
                                        modifier = Modifier.size(16.dp),
                                    )
                                    Spacer(modifier = Modifier.width(6.dp))
                                    Text(
                                        text = "Sort Tier 1 (Elo)",
                                        style = MaterialTheme.typography.labelMedium,
                                        maxLines = 1,
                                    )
                                }
                            }

                            OutlinedButton(
                                onClick = { viewModel.openEffectiveRotation() },
                                border = BorderStroke(1.dp, studio.sky.copy(alpha = 0.55f)),
                                colors = ButtonDefaults.outlinedButtonColors(contentColor = studio.sky),
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(48.dp)
                                    .testTag("open_effective_rotation_button"),
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Bolt,
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp),
                                )
                                Spacer(modifier = Modifier.width(6.dp))
                                Text(
                                    text = "Hot Rotation · Top ${state.settings.effectiveRotationConfig.topN}",
                                    style = MaterialTheme.typography.labelMedium,
                                    maxLines = 1,
                                )
                            }
                        } else {
                            OutlinedButton(
                                onClick = { viewModel.openTier1AutoSort() },
                                border = BorderStroke(1.dp, studio.emerald.copy(alpha = 0.55f)),
                                colors = ButtonDefaults.outlinedButtonColors(contentColor = studio.emerald),
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(48.dp)
                                    .testTag("open_tier1_autosort_button"),
                            ) {
                                Icon(
                                    imageVector = Icons.Outlined.SwapVert,
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp),
                                )
                                Spacer(modifier = Modifier.width(6.dp))
                                Text(
                                    text = "Sort Playlist in Place",
                                    style = MaterialTheme.typography.labelMedium,
                                    maxLines = 1,
                                )
                            }
                        }
                    }
                }

                item(key = "controls") {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        OutlinedTextField(
                            value = searchQuery,
                            onValueChange = { viewModel.updateSearchQuery(it) },
                            placeholder = {
                                Text(
                                    "Search title, artist, album (or album:…)",
                                    style = MaterialTheme.typography.bodyMedium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            },
                            leadingIcon = {
                                Icon(
                                    imageVector = Icons.Outlined.Search,
                                    contentDescription = "Search rankings",
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            },
                            trailingIcon = {
                                if (searchQuery.isNotEmpty()) {
                                    IconButton(onClick = { viewModel.updateSearchQuery("") }) {
                                        Icon(
                                            imageVector = Icons.Rounded.Close,
                                            contentDescription = "Clear search",
                                        )
                                    }
                                } else {
                                    InlineInfoTooltipIcon(
                                        title = "Search Tips",
                                        description = "Type anything to match song titles, artists, or albums. Narrow results with tags like album:Hush, artist:Weezer, title:Pyramids, genre:Indie, or year:1990s. Combine tags freely (use quotes if needed, e.g. album:\"Channel Orange\" ocean).",
                                        contentDescription = "Search syntax tips",
                                    )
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
                                .testTag("rankings_search_input"),
                        )

                        if (!isSinglePlaylistMode) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .horizontalScroll(rememberScrollState()),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                val visibleFilters = TierFilter.entries.filter { filter ->
                                    filter.tierNumber == null || filter.tierNumber <= state.settings.tierCount
                                }
                                for (filter in visibleFilters) {
                                    val count = if (filter.tierNumber == null) {
                                        state.allTrackCount
                                    } else {
                                        state.tierCounts[filter.tierNumber] ?: 0
                                    }
                                    FilterChip(
                                        selected = state.selectedTier == filter,
                                        onClick = { viewModel.selectTier(filter) },
                                        label = {
                                            Text(
                                                text = "${filter.label} · $count",
                                                style = MaterialTheme.typography.labelMedium,
                                            )
                                        },
                                        colors = FilterChipDefaults.filterChipColors(
                                            selectedContainerColor = studio.emeraldContainer,
                                            selectedLabelColor = studio.emerald,
                                        ),
                                        modifier = Modifier.testTag("rankings_tier_${filter.name.lowercase()}"),
                                    )
                                }
                            }
                        }
                        // View-Only / Edit Order safety lock + inline Save & Undo buttons
                        LeaderboardEditModeBar(
                            isEditMode = isEditMode,
                            isDbFrozen = isDbFrozen,
                            canUndo = state.dragState.canUndo,
                            isFiltered = isFiltered,
                            onToggleEditMode = { viewModel.setEditModeEnabled(it) },
                            onUndo = { viewModel.undoLastDragReorder() },
                            pendingChangeCount = state.dragState.stagedMoveSummaries.size,
                            onSaveEdits = { viewModel.requestOpenSaveConfirm() },
                        )

                        // Phase 3 Sort Mode Toggle (Pure Elo vs Dynamic Hot Factor)
                        LeaderboardSortModeRow(
                            options = RankingsSortMode.entries.map { mode ->
                                val label = if (mode == RankingsSortMode.EFFECTIVE_SCORE) {
                                    val p3 = state.settings.phase3Config
                                    "Hot Factor (${p3.recentBoostWindowDays}d)"
                                } else {
                                    mode.label
                                }
                                LeaderboardSortOption(
                                    value = mode,
                                    label = label,
                                    testTag = "rankings_sort_${mode.name.lowercase()}",
                                )
                            },
                            selected = state.sortMode,
                            onSelect = { viewModel.selectSortMode(it) },
                        )
                    }
                }

                if (renderedTracks.isEmpty()) {
                    item(key = "no_matches") {
                        StudioCard(contentPadding = 18.dp) {
                            Text(
                                text = "No tracks match the current search or tier filter.",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                } else {
                    items(
                        items = renderedTracks,
                        key = { it.entity.trackId },
                        contentType = { "ranking_track_row" },
                    ) { row ->
                        val trackId = row.entity.trackId
                        val isRowDragging = dragController.draggingKey == trackId
                        DraggableRankingTrackRow(
                            row = row,
                            sortMode = state.sortMode,
                            isEditMode = isEditMode,
                            showSecondaryStats = state.settings.showSecondaryStats,
                            showTierBadge = !isSinglePlaylistMode,
                            showLocateAction = isFiltered,
                            isDragging = false,
                            isHighlighted = state.dragState.highlightedTrackId == trackId,
                            recentDragDelta = state.dragState.recentDeltaByTrackId[trackId],
                            canRankSong = !isDbFrozen && state.allTrackCount >= 2,
                            onRowClick = { detailTrackRow = row },
                            onRankSongClick = { viewModel.startBinarySearchRank(trackId) },
                            onLocateClick = { viewModel.locateTrackInFullList(trackId) },
                            onFindLiveVersionClick = { viewModel.findLiveVersionsForTrack(row.entity) },
                            isHiddenPlaceholder = isRowDragging,
                            modifier = if (dragController.isDragging && !isRowDragging) Modifier.animateItem() else Modifier,
                        )
                    }
                }
            }

            item(key = "bottom_spacer") {
                Spacer(modifier = Modifier.height(72.dp))
            }
        }

        FloatingDragOverlay(
            dragController = dragController,
            modifier = Modifier.padding(start = 16.dp, end = 20.dp),
        ) { activeRow, _ ->
            DraggableRankingTrackRow(
                row = activeRow,
                sortMode = state.sortMode,
                isEditMode = isEditMode,
                showSecondaryStats = state.settings.showSecondaryStats,
                showTierBadge = !isSinglePlaylistMode,
                showLocateAction = isFiltered,
                isDragging = true,
                isHighlighted = false,
                recentDragDelta = state.dragState.recentDeltaByTrackId[activeRow.entity.trackId],
                canRankSong = false,
                onRowClick = {},
                onRankSongClick = {},
                onLocateClick = {},
            )
        }

        LeaderboardFastScrollOverlay(
            lazyListState = lazyListState,
            itemCount = renderedTracks.size,
            headerItemCount = songsHeaderCount,
            isDraggingRow = dragController.isDragging,
            rankLabelForItemIndex = { idx ->
                renderedTracks.getOrNull(idx)?.let { "#${it.globalRank}" } ?: "#${idx + 1}"
            },
            testTagPrefix = "songs_leaderboard",
        )
        }
        }

        SnackbarHost(
            hostState = snackbarHostState,
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .widthIn(max = 720.dp)
                .padding(horizontal = 16.dp, vertical = 12.dp)
                .testTag("rankings_feedback_snackbar"),
        ) { data ->
            com.example.ui.components.SwipeToDismissContainer(
                dismissKey = data,
                onDismiss = { data.dismiss() },
            ) {
                Snackbar(
                    snackbarData = data,
                    containerColor = studio.surfaceElevated,
                    contentColor = MaterialTheme.colorScheme.onSurface,
                    actionColor = studio.emerald,
                )
            }
        }
    }
}

@Composable
private fun RankingsEmptyStateCard(
    canSeed: Boolean,
    isMockMode: Boolean,
    isDbFrozen: Boolean,
    tierCount: Int,
    modifierRuleCount: Int,
    seedStyle: String,
    alsoSeedFavorites: Boolean,
    onAlsoSeedFavoritesChange: (Boolean) -> Unit,
    onSeed: () -> Unit,
    onConfigureSettings: () -> Unit,
) {
    val studio = LocalStudioColors.current
    val isSinglePlaylistMode = tierCount <= 1
    StudioCard(contentPadding = 20.dp) {
        Icon(
            imageVector = Icons.Outlined.Leaderboard,
            contentDescription = null,
            tint = studio.emerald,
            modifier = Modifier.size(36.dp),
        )
        Spacer(modifier = Modifier.height(12.dp))
        Text(
            text = "Initialize Your Elo Leaderboard",
            style = MaterialTheme.typography.titleLarge,
            color = MaterialTheme.colorScheme.onSurface,
        )
        Spacer(modifier = Modifier.height(6.dp))
        Text(
            text = if (isSinglePlaylistMode) {
                "1-Tier (Single-Playlist) Mode is active — seed any single Spotify playlist and rank it head-to-head:"
            } else {
                "Seed initial taste ratings from your $tierCount-tier playlists and $modifierRuleCount configured modifier rule(s):"
            },
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(modifier = Modifier.height(12.dp))
        Text(
            text = if (isSinglePlaylistMode) {
                val styleDesc = if (seedStyle == com.example.data.store.AppSettings.SEED_STYLE_PLAYLIST_ORDER) {
                    "Playlist Order: linear 2000 (#1) → 1600 (last) · pre-calibrated (RD 120, 15m)"
                } else {
                    "Neutral Start: every song begins at 1500 Elo (RD 200)"
                }
                "$styleDesc\nChange playlist ID, seed style, or tier count (1–4) anytime in Settings."
            } else {
                buildString {
                    append("Tier 1: linear 2000 (#1) → 1600 (last) · pre-calibrated (RD 120, 15m)\n")
                    append("Tier 2: 1400")
                    if (tierCount >= 3) append(" · Tier 3: 1200")
                    if (tierCount >= 4) append(" · Tier 4: 1000")
                    append("\nPlus $modifierRuleCount customizable modifier playlist rule(s) in Settings.")
                }
            },
            style = MonoTabularStyle.copy(
                fontSize = MaterialTheme.typography.labelSmall.fontSize,
                lineHeight = MaterialTheme.typography.bodyMedium.lineHeight,
            ),
            color = MaterialTheme.colorScheme.onSurface,
        )
        Spacer(modifier = Modifier.height(10.dp))
        if (canSeed) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Checkbox(
                    checked = alsoSeedFavorites,
                    onCheckedChange = onAlsoSeedFavoritesChange,
                    modifier = Modifier.testTag("empty_seed_also_favorites_checkbox"),
                )
                Spacer(modifier = Modifier.width(4.dp))
                Text(
                    text = "Also seed Favorite Albums & Artists at once",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurface,
                )
            }
            Spacer(modifier = Modifier.height(10.dp))
            Button(
                onClick = onSeed,
                enabled = !isDbFrozen,
                colors = ButtonDefaults.buttonColors(
                    containerColor = studio.emerald,
                    contentColor = MaterialTheme.colorScheme.onPrimary,
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp)
                    .testTag("rankings_seed_cta_button"),
            ) {
                Icon(
                    imageVector = Icons.Rounded.Bolt,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                )
                Spacer(modifier = Modifier.width(6.dp))
                Text(
                    text = when {
                        isDbFrozen -> "Unlock DB in Settings to Seed"
                        isMockMode -> "Seed Mock Elo Database (0 API Calls)"
                        else -> "Seed Elo Database"
                    },
                    style = MaterialTheme.typography.labelLarge,
                )
            }
        } else {
            OutlinedButton(
                onClick = onConfigureSettings,
                border = BorderStroke(1.dp, studio.emerald),
                colors = ButtonDefaults.outlinedButtonColors(contentColor = studio.emerald),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp)
                    .testTag("rankings_configure_spotify_button"),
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
    }
}

@Composable
private fun SeedingStepperCard(progress: SeedProgress) {
    val studio = LocalStudioColors.current
    StudioCard(contentPadding = 16.dp) {
        Text(
            text = "Seeding Elo Database…",
            style = MaterialTheme.typography.titleMedium,
            color = studio.emerald,
        )
        if (!progress.rateLimitNote.isNullOrBlank()) {
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = progress.rateLimitNote,
                style = MaterialTheme.typography.bodySmall,
                color = studio.amber,
            )
        }
        Spacer(modifier = Modifier.height(10.dp))
        progress.steps.forEachIndexed { idx, step ->
            if (step.isModifier && idx > 0 && !progress.steps[idx - 1].isModifier) {
                HorizontalDivider(
                    color = studio.border,
                    modifier = Modifier.padding(vertical = 6.dp),
                )
            }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                when (step.status) {
                    SeedStepStatus.LOADING -> CircularProgressIndicator(
                        modifier = Modifier.size(16.dp),
                        strokeWidth = 2.dp,
                        color = studio.emerald,
                    )
                    SeedStepStatus.DONE_LIVE, SeedStepStatus.DONE_CACHED -> Icon(
                        imageVector = Icons.Outlined.CheckCircle,
                        contentDescription = "Complete",
                        tint = if (step.status == SeedStepStatus.DONE_CACHED) studio.sky else studio.emerald,
                        modifier = Modifier.size(16.dp),
                    )
                    SeedStepStatus.WARNING -> Icon(
                        imageVector = Icons.Rounded.WarningAmber,
                        contentDescription = "Warning",
                        tint = studio.amber,
                        modifier = Modifier.size(16.dp),
                    )
                    SeedStepStatus.FAILED -> Icon(
                        imageVector = Icons.Outlined.ErrorOutline,
                        contentDescription = "Failed",
                        tint = MaterialTheme.colorScheme.error,
                        modifier = Modifier.size(16.dp),
                    )
                    SeedStepStatus.PENDING, SeedStepStatus.SKIPPED -> Icon(
                        imageVector = Icons.Outlined.RadioButtonUnchecked,
                        contentDescription = "Pending",
                        tint = studio.muted,
                        modifier = Modifier.size(16.dp),
                    )
                }
                Text(
                    text = step.label,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.weight(1f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (!step.detail.isNullOrBlank()) {
                    Text(
                        text = step.detail,
                        style = MonoTabularStyle.copy(fontSize = MaterialTheme.typography.labelSmall.fontSize),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

@Composable
private fun SeedSummaryCard(
    summary: SeedSummary,
    onDismiss: () -> Unit,
    onOpenAudit: () -> Unit,
) {
    val studio = LocalStudioColors.current
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        StudioCard(
            containerColor = studio.emeraldContainer,
            borderColor = studio.emerald.copy(alpha = 0.4f),
            contentPadding = 14.dp,
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    text = buildString {
                        append("Seeded ${summary.totalSeededTracks} Tracks")
                        if (summary.usedMockData) append(" · Mock (0 API calls)")
                    },
                    style = MaterialTheme.typography.titleSmall,
                    color = studio.emerald,
                )
                IconButton(onClick = onDismiss) {
                    Icon(
                        imageVector = Icons.Rounded.Close,
                        contentDescription = "Dismiss summary",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(18.dp),
                    )
                }
            }
            if (summary.isSinglePlaylistMode) {
                Text(
                    text = "Single-Playlist Mode · ${summary.totalSeededTracks} tracks initialized (RD 200)",
                    style = MonoTabularStyle.copy(fontSize = MaterialTheme.typography.bodySmall.fontSize),
                    color = MaterialTheme.colorScheme.onSurface,
                )
            } else {
                Text(
                    text = "T1: ${summary.tier1Count} · T2: ${summary.tier2Count} · T3: ${summary.tier3Count}" +
                        if (summary.tier4Count > 0) " · T4: ${summary.tier4Count}" else "",
                    style = MonoTabularStyle.copy(fontSize = MaterialTheme.typography.bodySmall.fontSize),
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = "Modifiers: ${summary.totalBoostsApplied} boosts, ${summary.totalPenaltiesApplied} penalties " +
                        "(${summary.modifierMatches} matched, ${summary.modifierSkippedUnTiered} un-tiered skipped)",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (summary.modifierWarnings.isNotEmpty()) {
                Spacer(modifier = Modifier.height(6.dp))
                summary.modifierWarnings.forEach { warn ->
                    Text(
                        text = "• $warn",
                        style = MaterialTheme.typography.bodySmall,
                        color = studio.amber,
                    )
                }
            }
        }

        // Non-blocking warning banner linking to Audit tab when cross-tier duplicates exist
        if (summary.crossTierDuplicateCount > 0) {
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
                        contentDescription = "Cross-tier duplicates found",
                        tint = studio.amber,
                        modifier = Modifier.size(20.dp),
                    )
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "${summary.crossTierDuplicateCount} Cross-Tier Duplicates Assigned to Highest Tier",
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        Spacer(modifier = Modifier.height(2.dp))
                        Text(
                            text = summary.crossTierDuplicateSample.joinToString(" · "),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        TextButton(
                            onClick = onOpenAudit,
                            colors = ButtonDefaults.textButtonColors(contentColor = studio.amber),
                            modifier = Modifier.testTag("seed_duplicate_open_audit_button"),
                        ) {
                            Text("Review in Audit")
                        }
                    }
                }
            }
        }
    }
}
