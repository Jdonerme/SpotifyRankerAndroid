package com.example.ui.sessions

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CompareArrows
import androidx.compose.material.icons.outlined.History
import androidx.compose.material.icons.outlined.Leaderboard
import androidx.compose.material.icons.outlined.Reorder
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.Sync
import androidx.compose.material.icons.rounded.Bolt
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.Close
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
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.data.db.FavoriteEntityType
import com.example.data.db.RankingSessionEntity
import com.example.data.store.AppSettings
import com.example.domain.PairwiseMatchmaker
import com.example.ui.components.StudioCard
import com.example.ui.components.formatTimestamp
import com.example.ui.favorites.EntityPairwiseArenaView
import com.example.ui.favorites.FavoriteEntitiesViewModel
import com.example.ui.favorites.FavoriteEntityRankHub
import com.example.domain.guide.GuideTopicId
import com.example.ui.favorites.RankingCategorySubTabBar
import com.example.ui.favorites.RankingCategoryTab
import com.example.ui.guide.InlineHelpButton
import com.example.ui.theme.LocalStudioColors
import com.example.ui.theme.MonoTabularStyle
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SessionsScreen(
    viewModel: SessionsViewModel,
    favoriteEntitiesViewModel: FavoriteEntitiesViewModel,
    onNavigateToRankings: (RankingCategoryTab) -> Unit,
    onNavigateToSettings: () -> Unit,
    onReconnectSpotify: () -> Unit,
    onOpenHelp: (GuideTopicId) -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val songArena by viewModel.activeArenaState.collectAsStateWithLifecycle()
    val snippetState by viewModel.snippetPlaybackState.collectAsStateWithLifecycle()
    val favoriteArena by favoriteEntitiesViewModel.activeArenaState.collectAsStateWithLifecycle()
    var selectedCategory by remember { mutableStateOf(RankingCategoryTab.SONGS) }

    // Switch into Album/Artist Pairwise Arena when active (zero song-hub or favorite-hub DB flows active)
    if (favoriteArena.activeType != null) {
        EntityPairwiseArenaView(
            arena = favoriteArena,
            onVote = { favoriteEntitiesViewModel.recordEntityVote(it) },
            onSkip = { favoriteEntitiesViewModel.skipEntityMatchup() },
            onUndo = { favoriteEntitiesViewModel.undoLastEntityVote() },
            onSwitchScope = { favoriteEntitiesViewModel.switchArenaScope(it) },
            onExit = { favoriteEntitiesViewModel.exitArena() },
            onLoadEntityDetail = { favoriteEntitiesViewModel.loadEntityDetailSnapshot(it) },
        )
        return
    }

    // Switch cleanly into the Pairwise Arena or Ordered List Ranker when active
    when (songArena.mode) {
        ActiveRankingMode.QUICK_COMPARE, ActiveRankingMode.SESSION_BURST -> {
            val arenaChrome by viewModel.arenaChromeState.collectAsStateWithLifecycle()
            PairwiseArenaView(
                arena = songArena,
                snippetState = snippetState,
                tierDisplayLabels = arenaChrome.tierDisplayLabels,
                tierCounts = arenaChrome.tierCounts,
                tierCount = arenaChrome.tierCount,
                isSinglePlaylistMode = arenaChrome.isSinglePlaylistMode,
                onSwitchQuickCompareScope = { viewModel.switchQuickCompareScopeInArena(it) },
                onVote = { viewModel.recordComparison(it) },
                onSkip = { viewModel.skipCurrentMatchup() },
                onUndo = { viewModel.undoLastComparison() },
                onToggleSnippet = { viewModel.toggleTrackSnippet(it) },
                onStopSnippet = { viewModel.stopTrackSnippet() },
                onExit = { viewModel.exitArena() },
                onViewRankings = {
                    viewModel.exitArena()
                    onNavigateToRankings(RankingCategoryTab.SONGS)
                },
                onOrderSessionList = { viewModel.startPostSessionReorder() },
                onLoadTrackDetail = { viewModel.loadTrackDetailSnapshot(it) },
                modifier = modifier,
            )
            return
        }
        ActiveRankingMode.SESSION_REORDER -> {
            SessionReorderView(
                arena = songArena,
                onCommitDragMove = { snapshot, from, to ->
                    viewModel.commitReorderDraftMove(snapshot, from, to)
                },
                onResetToElo = { viewModel.resetReorderToElo() },
                onSubmit = { viewModel.submitSessionReorder() },
                onUndoReorder = { viewModel.undoLastSessionReorder() },
                onExit = { viewModel.exitArena() },
                onViewRankings = {
                    viewModel.exitArena()
                    onNavigateToRankings(RankingCategoryTab.SONGS)
                },
                modifier = modifier,
            )
            return
        }
        ActiveRankingMode.HUB -> Unit
    }

    if (selectedCategory != RankingCategoryTab.SONGS) {
        FavoriteRankHubHost(
            selectedCategory = selectedCategory,
            onSelectCategory = { selectedCategory = it },
            favoriteEntitiesViewModel = favoriteEntitiesViewModel,
            onNavigateToRankings = onNavigateToRankings,
            onNavigateToSettings = onNavigateToSettings,
            onOpenHelp = onOpenHelp,
            modifier = modifier,
        )
    } else {
        SongsRankHubHost(
            selectedCategory = selectedCategory,
            onSelectCategory = { selectedCategory = it },
            viewModel = viewModel,
            onNavigateToRankings = onNavigateToRankings,
            onNavigateToSettings = onNavigateToSettings,
            onReconnectSpotify = onReconnectSpotify,
            onOpenHelp = onOpenHelp,
            modifier = modifier,
        )
    }
}

@Composable
private fun FavoriteRankHubHost(
    selectedCategory: RankingCategoryTab,
    onSelectCategory: (RankingCategoryTab) -> Unit,
    favoriteEntitiesViewModel: FavoriteEntitiesViewModel,
    onNavigateToRankings: (RankingCategoryTab) -> Unit,
    onNavigateToSettings: () -> Unit,
    onOpenHelp: (GuideTopicId) -> Unit,
    modifier: Modifier = Modifier,
) {
    val favoriteState by favoriteEntitiesViewModel.uiState.collectAsStateWithLifecycle()
    val studio = LocalStudioColors.current
    val entityType = if (selectedCategory == RankingCategoryTab.ALBUMS) {
        FavoriteEntityType.ALBUM
    } else {
        FavoriteEntityType.ARTIST
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .testTag("sessions_hub_screen"),
        contentAlignment = Alignment.TopCenter,
    ) {
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .widthIn(max = 720.dp),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item(key = "header") {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Rank",
                            style = MaterialTheme.typography.headlineSmall,
                            color = MaterialTheme.colorScheme.onBackground,
                        )
                        Spacer(modifier = Modifier.height(2.dp))
                        Text(
                            text = when (selectedCategory) {
                                RankingCategoryTab.ALBUMS ->
                                    "${favoriteState.albums.size} albums · ${favoriteState.albumComparisonsCount} pairwise matches"
                                else ->
                                    "${favoriteState.artists.size} artists · ${favoriteState.artistComparisonsCount} pairwise matches"
                            },
                            style = MonoTabularStyle.copy(fontSize = MaterialTheme.typography.bodySmall.fontSize),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    InlineHelpButton(
                        topicId = GuideTopicId.SESSION_RANKING,
                        onOpenHelp = onOpenHelp,
                        contentDescription = "Learn about Listening Sessions and Quick Compare",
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

            item(key = "category_subtabs") {
                RankingCategorySubTabBar(
                    selected = selectedCategory,
                    onSelect = onSelectCategory,
                    testTagPrefix = "rank_subtab",
                )
            }

            val favNotice = favoriteState.notice
            if (favNotice != null) {
                item(key = "fav_notice_${favNotice.id}") {
                    StudioCard(
                        containerColor = if (favNotice.isError) MaterialTheme.colorScheme.errorContainer else studio.emeraldContainer,
                        borderColor = (if (favNotice.isError) MaterialTheme.colorScheme.error else studio.emerald).copy(alpha = 0.4f),
                        contentPadding = 12.dp,
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(
                                text = favNotice.message,
                                style = MaterialTheme.typography.bodySmall,
                                color = if (favNotice.isError) MaterialTheme.colorScheme.onErrorContainer else studio.emerald,
                                modifier = Modifier.weight(1f),
                            )
                            IconButton(onClick = { favoriteEntitiesViewModel.dismissNotice() }) {
                                Icon(
                                    imageVector = Icons.Rounded.Close,
                                    contentDescription = "Dismiss message",
                                    modifier = Modifier.size(18.dp),
                                )
                            }
                        }
                    }
                }
            }
            item(key = "favorite_rank_hub_${entityType.name}") {
                FavoriteEntityRankHub(
                    entityType = entityType,
                    state = favoriteState,
                    onSeedFavoritesOnly = {
                        favoriteEntitiesViewModel.seedFavoritesOnly(
                            wipeEntityLogs = false,
                            targetType = entityType,
                        )
                    },
                    onSelectScope = { favoriteEntitiesViewModel.selectCompareScope(entityType, it) },
                    onStartCompare = { favoriteEntitiesViewModel.startPairwiseArena(entityType, it) },
                    onOpenLeaderboard = onNavigateToRankings,
                    onNavigateToSettings = onNavigateToSettings,
                )
            }
        }
    }
}

@Composable
private fun SongsRankHubHost(
    selectedCategory: RankingCategoryTab,
    onSelectCategory: (RankingCategoryTab) -> Unit,
    viewModel: SessionsViewModel,
    onNavigateToRankings: (RankingCategoryTab) -> Unit,
    onNavigateToSettings: () -> Unit,
    onReconnectSpotify: () -> Unit,
    onOpenHelp: (GuideTopicId) -> Unit,
    modifier: Modifier = Modifier,
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val studio = LocalStudioColors.current
    val isMockMode = state.settings.mockDevModeEnabled
    val canSyncHistory = state.seededTrackCount > 0 && (
        isMockMode || (state.authState.isConnected && state.authState.hasRecentlyPlayedScope)
        )

    Box(
        modifier = modifier
            .fillMaxSize()
            .testTag("sessions_hub_screen"),
        contentAlignment = Alignment.TopCenter,
    ) {
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .widthIn(max = 720.dp),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item(key = "header") {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Rank",
                            style = MaterialTheme.typography.headlineSmall,
                            color = MaterialTheme.colorScheme.onBackground,
                        )
                        Spacer(modifier = Modifier.height(2.dp))
                        Text(
                            text = "${state.totalComparisonsCount} lifetime comparisons · Quick Compare & listening sessions",
                            style = MonoTabularStyle.copy(fontSize = MaterialTheme.typography.bodySmall.fontSize),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    InlineHelpButton(
                        topicId = GuideTopicId.SESSION_RANKING,
                        onOpenHelp = onOpenHelp,
                        contentDescription = "Learn about Listening Sessions and Quick Compare",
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

            item(key = "category_subtabs") {
                RankingCategorySubTabBar(
                    selected = selectedCategory,
                    onSelect = onSelectCategory,
                    testTagPrefix = "rank_subtab",
                )
            }

            // Status / Error Banner
            if (!state.statusMessage.isNullOrBlank()) {
                item(key = "status_banner") {
                    val isErr = state.isStatusError
                    com.example.ui.components.SwipeToDismissContainer(
                        dismissKey = state.statusMessage,
                        onDismiss = { viewModel.dismissStatus() },
                    ) {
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
                                    text = state.statusMessage.orEmpty(),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = if (isErr) MaterialTheme.colorScheme.onErrorContainer else studio.emerald,
                                    modifier = Modifier.weight(1f),
                                )
                                IconButton(onClick = { viewModel.dismissStatus() }) {
                                    Icon(
                                        imageVector = Icons.Rounded.Close,
                                        contentDescription = "Dismiss message",
                                        modifier = Modifier.size(18.dp),
                                    )
                                }
                            }
                        }
                    }
                }
            }

            // Seed prerequisite card when DB is empty
            if (state.seededTrackCount < 2) {
                item(key = "needs_seed_card") {
                    StudioCard(contentPadding = 18.dp) {
                        Icon(
                            imageVector = Icons.Outlined.Leaderboard,
                            contentDescription = null,
                            tint = studio.emerald,
                            modifier = Modifier.size(32.dp),
                        )
                        Spacer(modifier = Modifier.height(10.dp))
                        Text(
                            text = "Seed Your Elo Database First",
                            style = MaterialTheme.typography.titleMedium,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = "Quick Compare and Listening Sessions rank tracks from your local Elo database. Open Leaderboard to seed (works offline in Mock Dev Mode).",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Spacer(modifier = Modifier.height(14.dp))
                        Button(
                            onClick = { onNavigateToRankings(RankingCategoryTab.SONGS) },
                            colors = ButtonDefaults.buttonColors(
                                containerColor = studio.emerald,
                                contentColor = MaterialTheme.colorScheme.onPrimary,
                            ),
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(48.dp)
                                .testTag("sessions_go_seed_button"),
                        ) {
                            Text("Open Leaderboard to Seed", style = MaterialTheme.typography.labelLarge)
                        }
                    }
                }
            } else {
                // 1. Free-Play "Quick Compare" Card (Zero API Calls)
                item(key = "quick_compare_card") {
                    StudioCard(
                        borderColor = studio.emerald.copy(alpha = 0.4f),
                        contentPadding = 16.dp,
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.CompareArrows,
                                contentDescription = null,
                                tint = studio.emerald,
                                modifier = Modifier.size(22.dp),
                            )
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "Quick Compare",
                                    style = MaterialTheme.typography.titleMedium,
                                    color = MaterialTheme.colorScheme.onSurface,
                                )
                                Text(
                                    text = "Zero Spotify API calls · Prioritizes uncertain tracks & lets overplayed songs rest",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }

                        if (!state.settings.isSinglePlaylistMode) {
                            Spacer(modifier = Modifier.height(12.dp))
                            Text(
                                text = "Choose Scope · Rank Across All or Within a Tier",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Spacer(modifier = Modifier.height(6.dp))

                            FlowRow(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                FilterChip(
                                    selected = state.selectedQuickCompareScope == QuickCompareScope.AllTiers,
                                    onClick = { viewModel.selectQuickCompareScope(QuickCompareScope.AllTiers) },
                                    label = {
                                        Text(
                                            "All Tiers · ${state.seededTrackCount}",
                                            style = MaterialTheme.typography.labelMedium,
                                        )
                                    },
                                    colors = FilterChipDefaults.filterChipColors(
                                        selectedContainerColor = studio.emeraldContainer,
                                        selectedLabelColor = studio.emerald,
                                    ),
                                    modifier = Modifier.testTag("quick_compare_tier_all"),
                                )
                                FilterChip(
                                    selected = state.selectedQuickCompareScope == QuickCompareScope.SameTierOnly,
                                    onClick = { viewModel.selectQuickCompareScope(QuickCompareScope.SameTierOnly) },
                                    label = {
                                        Text(
                                            "Within Same Tier",
                                            style = MaterialTheme.typography.labelMedium,
                                        )
                                    },
                                    colors = FilterChipDefaults.filterChipColors(
                                        selectedContainerColor = studio.skyContainer,
                                        selectedLabelColor = studio.sky,
                                    ),
                                    modifier = Modifier.testTag("quick_compare_tier_same_only"),
                                )
                                for (tier in 1..state.settings.tierCount.coerceIn(1, 4)) {
                                    val count = state.tierCounts[tier] ?: 0
                                    if (count < 2) continue
                                    val scope = QuickCompareScope.SpecificTier(tier)
                                    FilterChip(
                                        selected = state.selectedQuickCompareScope == scope,
                                        onClick = { viewModel.selectQuickCompareScope(scope) },
                                        label = {
                                            Text(
                                                "${state.tierDisplayLabel(tier)} · $count",
                                                style = MaterialTheme.typography.labelMedium,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                        },
                                        colors = FilterChipDefaults.filterChipColors(
                                            selectedContainerColor = studio.emeraldContainer,
                                            selectedLabelColor = studio.emerald,
                                        ),
                                        modifier = Modifier.testTag("quick_compare_tier_$tier"),
                                    )
                                }
                            }
                        }

                        Spacer(modifier = Modifier.height(12.dp))

                        val startButtonLabel = if (state.settings.isSinglePlaylistMode) {
                            "Start Quick Compare"
                        } else {
                            when (val scope = state.selectedQuickCompareScope) {
                                QuickCompareScope.AllTiers -> "Quick Compare · All Tiers"
                                QuickCompareScope.SameTierOnly -> "Quick Compare · Within Same Tier"
                                is QuickCompareScope.SpecificTier ->
                                    "Quick Compare · ${state.tierDisplayLabel(scope.tier)}"
                            }
                        }

                        Button(
                            onClick = { viewModel.startQuickCompare() },
                            colors = ButtonDefaults.buttonColors(
                                containerColor = studio.emerald,
                                contentColor = MaterialTheme.colorScheme.onPrimary,
                            ),
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(48.dp)
                                .testTag("start_quick_compare_button"),
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Bolt,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp),
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(
                                text = startButtonLabel,
                                style = MaterialTheme.typography.labelLarge,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }

                // 2. Listening History Sync Card (/recently-played + 45-min background WorkManager)
                item(key = "history_sync_card") {
                    StudioCard(contentPadding = 16.dp) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "Listening History Sync",
                                    style = MaterialTheme.typography.titleMedium,
                                    color = MaterialTheme.colorScheme.onSurface,
                                )
                                Spacer(modifier = Modifier.height(2.dp))
                                Text(
                                    text = if (isMockMode) {
                                        "Offline Mock Mode · Generates 2 sample listening sessions (0 API calls)"
                                    } else if (state.settings.backgroundSyncMinutes <= 0) {
                                        "Auto-sync off · Last sync ${formatTimestamp(state.settings.lastHistorySyncMs)}"
                                    } else {
                                        "Auto-syncs every ${AppSettings.formatSyncInterval(state.settings.backgroundSyncMinutes)} · Last sync ${formatTimestamp(state.settings.lastHistorySyncMs)}"
                                    },
                                    style = MonoTabularStyle.copy(fontSize = MaterialTheme.typography.labelSmall.fontSize),
                                    color = if (isMockMode) studio.amber else MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            Icon(
                                imageVector = Icons.Outlined.History,
                                contentDescription = null,
                                tint = if (isMockMode) studio.amber else studio.sky,
                                modifier = Modifier.size(20.dp),
                            )
                        }

                        Spacer(modifier = Modifier.height(12.dp))

                        if (canSyncHistory) {
                            OutlinedButton(
                                onClick = { viewModel.syncRecentlyPlayed() },
                                enabled = !state.isSyncing,
                                border = BorderStroke(
                                    1.dp,
                                    if (isMockMode) studio.amber.copy(alpha = 0.55f) else studio.sky.copy(alpha = 0.55f),
                                ),
                                colors = ButtonDefaults.outlinedButtonColors(
                                    contentColor = if (isMockMode) studio.amber else studio.sky,
                                ),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(48.dp)
                                    .testTag("sync_history_button"),
                            ) {
                                if (state.isSyncing) {
                                    CircularProgressIndicator(
                                        modifier = Modifier.size(16.dp),
                                        strokeWidth = 2.dp,
                                    )
                                    Spacer(modifier = Modifier.width(8.dp))
                                    Text("Syncing Plays…", style = MaterialTheme.typography.labelLarge)
                                } else {
                                    Icon(
                                        imageVector = Icons.Outlined.Sync,
                                        contentDescription = null,
                                        modifier = Modifier.size(18.dp),
                                    )
                                    Spacer(modifier = Modifier.width(6.dp))
                                    Text(
                                        text = if (isMockMode) {
                                            "Load Mock Listening Sessions (0 API Calls)"
                                        } else {
                                            "Sync Recently Played Now"
                                        },
                                        style = MaterialTheme.typography.labelLarge,
                                    )
                                }
                            }
                        } else {
                            OutlinedButton(
                                onClick = onNavigateToSettings,
                                border = BorderStroke(1.dp, studio.borderStrong),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(48.dp)
                                    .testTag("sessions_configure_settings_button"),
                            ) {
                                Text("Connect Spotify or Enable Mock Mode", style = MaterialTheme.typography.labelLarge)
                            }
                        }
                    }
                }

                // 3. Pending Listening Sessions
                item(key = "pending_section_header") {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "Pending Sessions",
                            style = MaterialTheme.typography.titleSmall,
                            color = studio.emerald,
                        )
                        Text(
                            text = "${state.pendingSessions.size}",
                            style = MonoTabularStyle.copy(
                                fontSize = MaterialTheme.typography.labelMedium.fontSize,
                                fontWeight = FontWeight.SemiBold,
                            ),
                            color = studio.emerald,
                        )
                    }
                }

                if (state.pendingSessions.isEmpty()) {
                    item(key = "pending_empty") {
                        StudioCard(contentPadding = 16.dp) {
                            Text(
                                text = "No pending listening sessions yet. Tap \"${if (isMockMode) "Load Mock Listening Sessions" else "Sync Recently Played Now"}\" above or jump right into Quick Compare.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                } else {
                    items(
                        items = state.pendingSessions,
                        key = { it.session.sessionId },
                    ) { item ->
                        PendingSessionCard(
                            item = item,
                            maxBatchTracks = state.settings.sessionMaxBatchTracks,
                            onRankBurst = { viewModel.startSessionBurst(item.session.sessionId) },
                            onRankOrder = { viewModel.startSessionReorder(item.session.sessionId) },
                            onDismiss = { viewModel.dismissSession(item.session.sessionId) },
                        )
                    }
                }

                // 4. Past Sessions (Completed / Dismissed)
                if (state.pastSessions.isNotEmpty()) {
                    item(key = "past_section_header") {
                        Spacer(modifier = Modifier.height(4.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = "Session History",
                                style = MaterialTheme.typography.titleSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Text(
                                text = "${state.pastSessions.size}",
                                style = MonoTabularStyle.copy(fontSize = MaterialTheme.typography.labelMedium.fontSize),
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    items(
                        items = state.pastSessions,
                        key = { "past_${it.session.sessionId}" },
                    ) { item ->
                        PastSessionRowCard(
                            item = item,
                            onClick = { viewModel.openPastSessionDetail(item.session.sessionId) },
                        )
                    }
                }
            }

            item(key = "bottom_spacer") {
                Spacer(modifier = Modifier.height(24.dp))
            }
        }
    }

    val selectedDetail = state.selectedPastSessionDetail
    if (selectedDetail != null) {
        PastSessionDetailSheet(
            detail = selectedDetail,
            timeWindowLabel = formatSessionTimeWindow(
                selectedDetail.session.startedAt,
                selectedDetail.session.endedAt,
            ),
            onOrderList = { viewModel.orderPastSession(selectedDetail.session.sessionId) },
            onRunCardRound = { viewModel.rerankPastSessionCards(selectedDetail.session.sessionId) },
            onRestoreToPending = { viewModel.restoreDismissedSession(selectedDetail.session.sessionId) },
            onDelete = { viewModel.deletePastSession(selectedDetail.session.sessionId) },
            onDismiss = { viewModel.dismissPastSessionDetail() },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PendingSessionCard(
    item: SessionCardItem,
    maxBatchTracks: Int,
    onRankBurst: () -> Unit,
    onRankOrder: () -> Unit,
    onDismiss: () -> Unit,
) {
    val studio = LocalStudioColors.current
    val session = item.session
    val burstDone = item.savedBurstDoneCount
    val burstTotal = item.savedBurstTotalCount
    val burstRemaining = item.savedBurstRemainingCount?.takeIf { it > 0 }

    StudioCard(contentPadding = 14.dp) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = formatSessionTimeWindow(session.startedAt, session.endedAt),
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.weight(1f),
            )
            Text(
                text = "${item.previewTracks.size} tracks",
                style = MonoTabularStyle.copy(
                    fontSize = MaterialTheme.typography.labelSmall.fontSize,
                    fontWeight = FontWeight.SemiBold,
                ),
                color = studio.emerald,
            )
        }

        if (item.isInProgress) {
            Spacer(modifier = Modifier.height(6.dp))
            val badgeLabel = when {
                burstDone != null && burstTotal != null && burstRemaining != null -> {
                    val base = "In Progress · $burstDone/$burstTotal"
                    if (item.hasSavedReorderDraft) "$base · Order Draft" else base
                }
                item.hasSavedReorderDraft -> "Order Draft Saved"
                else -> "In Progress · ${session.comparisonsDone} ranked"
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Surface(
                    shape = RoundedCornerShape(6.dp),
                    color = studio.amberContainer,
                    border = BorderStroke(1.dp, studio.amber.copy(alpha = 0.4f)),
                    modifier = Modifier.testTag("session_in_progress_badge_${session.sessionId}"),
                ) {
                    Text(
                        text = badgeLabel,
                        style = MonoTabularStyle.copy(
                            fontSize = MaterialTheme.typography.labelSmall.fontSize,
                            fontWeight = FontWeight.SemiBold,
                        ),
                        color = studio.amber,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                    )
                }
                if (burstDone != null && burstTotal != null && burstTotal > 0 && burstRemaining != null) {
                    LinearProgressIndicator(
                        progress = { (burstDone.toFloat() / burstTotal.toFloat()).coerceIn(0f, 1f) },
                        color = studio.amber,
                        trackColor = studio.surfaceElevated,
                        modifier = Modifier
                            .weight(1f)
                            .height(4.dp),
                    )
                }
            }
        }

        if (item.previewTracks.isNotEmpty()) {
            Spacer(modifier = Modifier.height(6.dp))
            Text(
                text = item.previewTracks.joinToString(" · ") { it.title },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }

        Spacer(modifier = Modifier.height(12.dp))
        HorizontalDivider(color = studio.border)
        Spacer(modifier = Modifier.height(10.dp))

        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Button(
                onClick = onRankBurst,
                colors = ButtonDefaults.buttonColors(
                    containerColor = studio.emerald,
                    contentColor = MaterialTheme.colorScheme.onPrimary,
                ),
                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
                modifier = Modifier.testTag("session_rank_burst_${session.sessionId}"),
            ) {
                Icon(
                    imageVector = Icons.Outlined.CompareArrows,
                    contentDescription = null,
                    modifier = Modifier.size(16.dp),
                )
                Spacer(modifier = Modifier.width(6.dp))
                val buttonText = if (burstRemaining != null) {
                    "Resume ($burstRemaining left)"
                } else {
                    val recommendedPairs = PairwiseMatchmaker.recommendedSessionBurstCount(
                        sessionTrackCount = item.previewTracks.size,
                        maxBurstComparisons = maxBatchTracks,
                    )
                    "Rank ($recommendedPairs)"
                }
                Text(buttonText, style = MaterialTheme.typography.labelMedium)
            }

            if (item.canDragReorder) {
                OutlinedButton(
                    onClick = onRankOrder,
                    border = BorderStroke(
                        1.dp,
                        if (item.hasSavedReorderDraft) studio.amber.copy(alpha = 0.6f) else studio.sky.copy(alpha = 0.55f),
                    ),
                    colors = ButtonDefaults.outlinedButtonColors(
                        contentColor = if (item.hasSavedReorderDraft) studio.amber else studio.sky,
                    ),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                    modifier = Modifier.testTag("session_rank_order_${session.sessionId}"),
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Reorder,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = if (item.hasSavedReorderDraft) "Resume Order" else "Order List",
                        style = MaterialTheme.typography.labelMedium,
                    )
                }
            }

            OutlinedButton(
                onClick = onDismiss,
                border = BorderStroke(1.dp, studio.borderStrong),
                colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.onSurfaceVariant),
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                modifier = Modifier.testTag("session_dismiss_${session.sessionId}"),
            ) {
                Text("Dismiss", style = MaterialTheme.typography.labelMedium)
            }
        }
    }
}

@Composable
private fun PastSessionRowCard(
    item: SessionCardItem,
    onClick: () -> Unit,
) {
    val studio = LocalStudioColors.current
    val session = item.session
    val isCompleted = session.status == RankingSessionEntity.STATUS_COMPLETED

    StudioCard(
        contentPadding = 12.dp,
        modifier = Modifier
            .clickable(onClick = onClick)
            .testTag("past_session_row_${session.sessionId}"),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = formatSessionTimeWindow(session.startedAt, session.endedAt),
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Text(
                    text = "${session.trackCount} tracks · ${session.comparisonsDone} comparisons",
                    style = MonoTabularStyle.copy(fontSize = MaterialTheme.typography.labelSmall.fontSize),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Text(
                text = if (isCompleted) "Ranked" else "Dismissed",
                style = MonoTabularStyle.copy(
                    fontSize = MaterialTheme.typography.labelSmall.fontSize,
                    fontWeight = FontWeight.SemiBold,
                ),
                color = if (isCompleted) studio.emerald else studio.muted,
            )
            Spacer(modifier = Modifier.width(4.dp))
            Icon(
                imageVector = Icons.Rounded.ChevronRight,
                contentDescription = "Open session details",
                tint = studio.muted,
                modifier = Modifier.size(18.dp),
            )
        }
    }
}

private fun formatSessionTimeWindow(startMs: Long, endMs: Long): String {
    val dayFmt = SimpleDateFormat("MMM d", Locale.getDefault())
    val timeFmt = SimpleDateFormat("h:mm a", Locale.getDefault())
    val startDay = dayFmt.format(Date(startMs))
    val endDay = dayFmt.format(Date(endMs))
    if (startDay != endDay) {
        return "$startDay – $endDay"
    }
    val startStr = timeFmt.format(Date(startMs))
    val endStr = timeFmt.format(Date(endMs))
    return if (startStr == endStr) "$startDay · $startStr" else "$startDay · $startStr – $endStr"
}
