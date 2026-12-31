package com.example.ui.rankings

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.Leaderboard
import androidx.compose.material.icons.outlined.LibraryMusic
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.SyncAlt
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.domain.ListenMoreCandidate
import com.example.domain.ListenMoreGraduation
import com.example.domain.formatCappedPlaysLabel
import com.example.domain.guide.GuideTopicId
import com.example.ui.components.AlbumArtworkThumbnail
import com.example.ui.components.StudioCard
import com.example.ui.components.formatElo
import com.example.ui.guide.InlineHelpButton
import com.example.ui.theme.LocalStudioColors
import com.example.ui.theme.MonoTabularStyle
import kotlin.math.roundToInt

/**
 * Unified Suggestions Tab:
 * - **Tier Moves** (2–4 tier setups): Suggests promotions & demotions when a song's pure Elo
 *   passes a tier cutoff + Extra Margin Past Cutoff with enough comparisons, with selective
 *   one-click Spotify sync and per-song dismissal.
 * - **Discovery**: Surfaces songs with the biggest Discovery Gap between your long-term taste
 *   rating (Elo) and recent listening, syncing selected picks into a dedicated Discovery playlist.
 */
@Composable
fun SuggestionsScreen(
    viewModel: RankingsViewModel,
    onNavigateToRankings: () -> Unit,
    onNavigateToSettings: () -> Unit,
    onReconnectSpotify: () -> Unit,
    onOpenHelp: (GuideTopicId) -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val studio = LocalStudioColors.current

    val lmState = state.listenMore
    val config = state.settings.listenMoreConfig
    val isMockMode = state.settings.mockDevModeEnabled
    val isDbFrozen = state.settings.freezeLocalDb
    val isSinglePlaylistMode = state.settings.isSinglePlaylistMode
    val activeSection = if (isSinglePlaylistMode) {
        SuggestionsSection.DISCOVERY
    } else {
        state.suggestionsSection
    }

    LaunchedEffect(
        state.allTrackCount,
        config,
        isMockMode,
        state.authState.isConnected,
    ) {
        if (state.allTrackCount > 0 && !lmState.isSyncing) {
            viewModel.refreshListenMorePlan()
        }
    }

    val plan = lmState.plan
    val tierMoveCount = state.tierSync.visibleSuggestions.size
    val discoveryCount = plan?.suggestedAdditions?.size ?: 0
    val selectedAddCount = lmState.selectedAdditions.size
    val selectedRemoveCount = lmState.selectedRemovals.size
    val totalSelected = selectedAddCount + selectedRemoveCount

    Box(
        modifier = modifier
            .fillMaxSize()
            .testTag("suggestions_screen"),
        contentAlignment = Alignment.TopCenter,
    ) {
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .widthIn(max = 720.dp),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            item(key = "header") {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Suggestions",
                            style = MaterialTheme.typography.headlineSmall,
                            color = MaterialTheme.colorScheme.onBackground,
                        )
                        Spacer(modifier = Modifier.height(2.dp))
                        Text(
                            text = when (activeSection) {
                                SuggestionsSection.TIER_MOVES ->
                                    "Tier Moves · Songs whose Elo crossed a tier cutoff"
                                SuggestionsSection.DISCOVERY ->
                                    "Discovery · Biggest gap between rating and recent listening"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    InlineHelpButton(
                        topicId = GuideTopicId.TIER_MOVES_AND_SUGGESTIONS,
                        onOpenHelp = onOpenHelp,
                        contentDescription = "Learn about Tier Moves and Discovery suggestions",
                    )
                    if (state.allTrackCount > 0 && activeSection == SuggestionsSection.DISCOVERY) {
                        IconButton(
                            onClick = { viewModel.refreshListenMorePlan() },
                            enabled = !lmState.isPlanning && !lmState.isSyncing,
                            modifier = Modifier.testTag("listen_more_refresh_button"),
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.Refresh,
                                contentDescription = "Refresh discovery suggestions",
                            )
                        }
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
            }

            if (state.allTrackCount == 0) {
                item(key = "empty_db_card") {
                    StudioCard(contentPadding = 20.dp) {
                        Icon(
                            imageVector = Icons.Outlined.Leaderboard,
                            contentDescription = null,
                            tint = studio.violet,
                            modifier = Modifier.size(34.dp),
                        )
                        Spacer(modifier = Modifier.height(10.dp))
                        Text(
                            text = "Seed Your Leaderboard First",
                            style = MaterialTheme.typography.titleMedium,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = "Suggestions need baseline Elo ratings before checking tier moves or measuring Discovery Gaps. Seed your playlists on the Leaderboard tab first.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Spacer(modifier = Modifier.height(14.dp))
                        Button(
                            onClick = onNavigateToRankings,
                            colors = ButtonDefaults.buttonColors(
                                containerColor = studio.emerald,
                                contentColor = MaterialTheme.colorScheme.onPrimary,
                            ),
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(48.dp)
                                .testTag("suggestions_go_seed_button"),
                        ) {
                            Text("Open Leaderboard to Seed", style = MaterialTheme.typography.labelLarge)
                        }
                    }
                }
            } else {
                if (!isSinglePlaylistMode) {
                    item(key = "section_switcher") {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            FilterChip(
                                selected = activeSection == SuggestionsSection.TIER_MOVES,
                                onClick = { viewModel.selectSuggestionsSection(SuggestionsSection.TIER_MOVES) },
                                leadingIcon = {
                                    Icon(
                                        imageVector = Icons.Outlined.SyncAlt,
                                        contentDescription = null,
                                        modifier = Modifier.size(16.dp),
                                    )
                                },
                                label = {
                                    Text(
                                        text = "Tier Moves ($tierMoveCount)",
                                        style = MaterialTheme.typography.labelMedium,
                                    )
                                },
                                colors = FilterChipDefaults.filterChipColors(
                                    selectedContainerColor = studio.emeraldContainer,
                                    selectedLabelColor = studio.emerald,
                                    selectedLeadingIconColor = studio.emerald,
                                ),
                                modifier = Modifier
                                    .weight(1f)
                                    .testTag("suggestions_section_tier_moves"),
                            )
                            FilterChip(
                                selected = activeSection == SuggestionsSection.DISCOVERY,
                                onClick = { viewModel.selectSuggestionsSection(SuggestionsSection.DISCOVERY) },
                                leadingIcon = {
                                    Icon(
                                        imageVector = Icons.Outlined.AutoAwesome,
                                        contentDescription = null,
                                        modifier = Modifier.size(16.dp),
                                    )
                                },
                                label = {
                                    Text(
                                        text = "Discovery ($discoveryCount)",
                                        style = MaterialTheme.typography.labelMedium,
                                    )
                                },
                                colors = FilterChipDefaults.filterChipColors(
                                    selectedContainerColor = studio.violetContainer,
                                    selectedLabelColor = studio.violet,
                                    selectedLeadingIconColor = studio.violet,
                                ),
                                modifier = Modifier
                                    .weight(1f)
                                    .testTag("suggestions_section_discovery"),
                            )
                        }
                    }
                }

                if (activeSection == SuggestionsSection.TIER_MOVES) {
                    tierMovesItems(
                        state = state.tierSync,
                        tuning = state.settings.phase3Config,
                        tierCount = state.settings.tierCount,
                        isMockMode = isMockMode,
                        isStageEditsMode = state.settings.stageEditsEnabled,
                        isDbFrozen = isDbFrozen,
                        onSelectFilter = { viewModel.setTierMoveFilter(it) },
                        onToggleSelect = { viewModel.toggleTierSyncSelection(it) },
                        onDismissSuggestion = { viewModel.dismissTierMove(it) },
                        onRestoreDismissed = { viewModel.restoreDismissedTierMoves() },
                        onSelectAll = { viewModel.selectAllTierSync() },
                        onClearAll = { viewModel.clearAllTierSync() },
                        onApplySelected = { viewModel.applySelectedTierMoves() },
                        onSimulateMockMovers = { viewModel.simulateMockBoundaryMovers() },
                        onOpenSettings = onNavigateToSettings,
                    )
                } else {
                    if (lmState.isPlanning) {
                        item(key = "planning_card") {
                            StudioCard(contentPadding = 20.dp) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                                ) {
                                    CircularProgressIndicator(
                                        modifier = Modifier.size(20.dp),
                                        strokeWidth = 2.dp,
                                        color = studio.violet,
                                    )
                                    Text(
                                        text = "Measuring Discovery Gaps across your library…",
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = MaterialTheme.colorScheme.onSurface,
                                    )
                                }
                            }
                        }
                    }

                    if (lmState.isSyncing && lmState.progress != null) {
                        item(key = "sync_progress") {
                            val prog = lmState.progress
                            val fraction = if (prog.totalOps > 0) {
                                prog.completedOps.toFloat() / prog.totalOps.toFloat()
                            } else {
                                0f
                            }
                            StudioCard(
                                containerColor = studio.violetContainer,
                                borderColor = studio.violet.copy(alpha = 0.45f),
                                contentPadding = 14.dp,
                            ) {
                                Text(
                                    text = "Updating Playlist (${prog.completedOps}/${prog.totalOps}) · ${prog.detail}",
                                    style = MaterialTheme.typography.titleSmall,
                                    color = studio.violet,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Spacer(modifier = Modifier.height(8.dp))
                                LinearProgressIndicator(
                                    progress = { fraction },
                                    color = studio.violet,
                                    trackColor = studio.borderStrong,
                                    modifier = Modifier.fillMaxWidth(),
                                )
                            }
                        }
                    }

                    if (!lmState.errorMessage.isNullOrBlank()) {
                        item(key = "error_banner") {
                            StudioCard(
                                containerColor = MaterialTheme.colorScheme.errorContainer,
                                borderColor = MaterialTheme.colorScheme.error.copy(alpha = 0.45f),
                                contentPadding = 12.dp,
                            ) {
                                Row(
                                    verticalAlignment = Alignment.Top,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    Icon(
                                        imageVector = Icons.Outlined.ErrorOutline,
                                        contentDescription = "Suggestions error",
                                        tint = MaterialTheme.colorScheme.error,
                                        modifier = Modifier.size(18.dp),
                                    )
                                    Text(
                                        text = lmState.errorMessage,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onErrorContainer,
                                        modifier = Modifier.weight(1f),
                                    )
                                }
                                Spacer(modifier = Modifier.height(10.dp))
                                OutlinedButton(
                                    onClick = onNavigateToSettings,
                                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.5f)),
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(48.dp)
                                        .testTag("suggestions_error_settings_button"),
                                ) {
                                    Icon(Icons.Rounded.Settings, contentDescription = null, modifier = Modifier.size(16.dp))
                                    Spacer(modifier = Modifier.width(6.dp))
                                    Text("Configure Discovery Playlist in Settings", style = MaterialTheme.typography.labelLarge)
                                }
                            }
                        }
                    }

                    if (lmState.lastResult != null) {
                        item(key = "result_banner") {
                            val res = lmState.lastResult
                            val hasWarn = !res.haltedEarlyReason.isNullOrBlank() || res.failedMessages.isNotEmpty()
                            StudioCard(
                                containerColor = if (hasWarn) studio.amberContainer else studio.emeraldContainer,
                                borderColor = (if (hasWarn) studio.amber else studio.emerald).copy(alpha = 0.45f),
                                contentPadding = 14.dp,
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    Icon(
                                        imageVector = if (hasWarn) Icons.Outlined.ErrorOutline else Icons.Outlined.CheckCircle,
                                        contentDescription = "Sync result",
                                        tint = if (hasWarn) studio.amber else studio.emerald,
                                        modifier = Modifier.size(18.dp),
                                    )
                                    Text(
                                        text = buildString {
                                            append("Added ${res.addedCount}, cleared ${res.removedCount}")
                                            if (res.usedMockData) append(" · Mock (0 API calls)")
                                        },
                                        style = MaterialTheme.typography.titleSmall,
                                        color = if (hasWarn) studio.amber else studio.emerald,
                                    )
                                }
                                if (!res.haltedEarlyReason.isNullOrBlank()) {
                                    Spacer(modifier = Modifier.height(6.dp))
                                    Text(
                                        text = res.haltedEarlyReason,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurface,
                                    )
                                }
                                if (res.failedMessages.isNotEmpty()) {
                                    Spacer(modifier = Modifier.height(4.dp))
                                    Text(
                                        text = res.failedMessages.take(3).joinToString("\n"),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                        }
                    }

                    if (plan != null && !lmState.isPlanning) {
                        item(key = "summary_card") {
                            StudioCard(contentPadding = 16.dp) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = plan.playlistName,
                                            style = MaterialTheme.typography.titleMedium,
                                            color = MaterialTheme.colorScheme.onSurface,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        Spacer(modifier = Modifier.height(4.dp))
                                        Text(
                                            text = "${plan.suggestedAdditions.size} to add · ${plan.suggestedRemovals.size} to remove · ${plan.currentQueueCount}/${plan.targetQueueSize} in playlist",
                                            style = MonoTabularStyle.copy(fontSize = MaterialTheme.typography.labelSmall.fontSize),
                                            color = studio.violet,
                                        )
                                        Spacer(modifier = Modifier.height(2.dp))
                                        Text(
                                            text = "Elo ≥ ${config.minEloThreshold.roundToInt()} · ${config.neglectedDays}d lookback · Clear at ${config.graduateAfterPlays}+ recent plays",
                                            style = MonoTabularStyle.copy(fontSize = MaterialTheme.typography.labelSmall.fontSize),
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                    Icon(
                                        imageVector = Icons.Outlined.AutoAwesome,
                                        contentDescription = null,
                                        tint = studio.violet,
                                        modifier = Modifier.size(24.dp),
                                    )
                                }

                                Spacer(modifier = Modifier.height(12.dp))

                                if (plan.suggestedAdditions.isNotEmpty() || plan.suggestedRemovals.isNotEmpty()) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    ) {
                                        OutlinedButton(
                                            onClick = { viewModel.selectAllListenMore() },
                                            enabled = !lmState.isSyncing,
                                            border = BorderStroke(1.dp, studio.borderStrong),
                                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp),
                                            modifier = Modifier
                                                .weight(1f)
                                                .height(48.dp)
                                                .testTag("listen_more_select_all_button"),
                                        ) {
                                            Text("Select All", style = MaterialTheme.typography.labelMedium)
                                        }
                                        OutlinedButton(
                                            onClick = { viewModel.clearAllListenMore() },
                                            enabled = !lmState.isSyncing,
                                            border = BorderStroke(1.dp, studio.borderStrong),
                                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp),
                                            modifier = Modifier
                                                .weight(1f)
                                                .height(48.dp)
                                                .testTag("listen_more_clear_all_button"),
                                        ) {
                                            Text("Clear", style = MaterialTheme.typography.labelMedium)
                                        }
                                        OutlinedButton(
                                            onClick = onNavigateToSettings,
                                            enabled = !lmState.isSyncing,
                                            border = BorderStroke(1.dp, studio.borderStrong),
                                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp),
                                            modifier = Modifier
                                                .height(48.dp)
                                                .testTag("suggestions_open_rules_button"),
                                        ) {
                                            Icon(
                                                imageVector = Icons.Rounded.Settings,
                                                contentDescription = "Edit Discovery Rules",
                                                modifier = Modifier.size(16.dp),
                                            )
                                        }
                                    }

                                    Spacer(modifier = Modifier.height(10.dp))
                                    Button(
                                        onClick = { viewModel.applyListenMoreSync() },
                                        enabled = totalSelected > 0 && !lmState.isSyncing && !isDbFrozen,
                                        colors = ButtonDefaults.buttonColors(
                                            containerColor = studio.emerald,
                                            contentColor = MaterialTheme.colorScheme.onPrimary,
                                        ),
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .height(48.dp)
                                            .testTag("listen_more_apply_sync_button"),
                                    ) {
                                        Text(
                                            text = when {
                                                isDbFrozen -> "Unlock DB in Settings to Sync"
                                                isMockMode -> "Sync $totalSelected Selection(s) in Mock Playlist"
                                                else -> "Sync $totalSelected Selection(s) to Playlist"
                                            },
                                            style = MaterialTheme.typography.labelLarge,
                                        )
                                    }
                                } else {
                                    OutlinedButton(
                                        onClick = onNavigateToSettings,
                                        border = BorderStroke(1.dp, studio.borderStrong),
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .height(48.dp)
                                            .testTag("suggestions_open_rules_button"),
                                    ) {
                                        Icon(Icons.Rounded.Settings, contentDescription = null, modifier = Modifier.size(16.dp))
                                        Spacer(modifier = Modifier.width(6.dp))
                                        Text("Adjust Discovery Rules in Settings", style = MaterialTheme.typography.labelLarge)
                                    }
                                }
                            }
                        }

                        if (plan.suggestedAdditions.isEmpty() && plan.suggestedRemovals.isEmpty()) {
                            item(key = "queue_up_to_date") {
                                StudioCard(contentPadding = 20.dp) {
                                    Icon(
                                        imageVector = Icons.Outlined.LibraryMusic,
                                        contentDescription = null,
                                        tint = studio.emerald,
                                        modifier = Modifier.size(32.dp),
                                    )
                                    Spacer(modifier = Modifier.height(8.dp))
                                    Text(
                                        text = if (plan.currentQueueCount > 0) {
                                            "Discovery Playlist Is Up to Date"
                                        } else {
                                            "No Unheard Discoveries Right Now"
                                        },
                                        style = MaterialTheme.typography.titleMedium,
                                        color = MaterialTheme.colorScheme.onSurface,
                                    )
                                    Spacer(modifier = Modifier.height(4.dp))
                                    Text(
                                        text = if (plan.currentQueueCount > 0) {
                                            "Your playlist already matches your Top ${plan.targetQueueSize} Discovery Gap songs. Changes appear here automatically as your ratings or listening history shift."
                                        } else {
                                            "No songs above ${config.minEloThreshold.roundToInt()} Elo qualified for Discovery. Lower Minimum Song Rating in Settings to broaden discovery."
                                        },
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                        }

                        if (plan.suggestedRemovals.isNotEmpty()) {
                            item(key = "removals_header") {
                                Text(
                                    text = "OUT OF TOP ${plan.targetQueueSize} OR PLAYED · READY TO CLEAR (${plan.suggestedRemovals.size})",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = studio.sky,
                                )
                            }
                            items(
                                items = plan.suggestedRemovals,
                                key = { "rem_${it.trackId}" },
                            ) { grad ->
                                val checked = grad.trackId !in lmState.deselectedRemoveIds
                                DiscoveryClearRow(
                                    graduation = grad,
                                    checked = checked,
                                    enabled = !lmState.isSyncing,
                                    onToggle = { viewModel.toggleListenMoreRemove(grad.trackId) },
                                )
                            }
                        }

                        if (plan.suggestedAdditions.isNotEmpty()) {
                            item(key = "additions_header") {
                                Text(
                                    text = "MISSING FROM TOP ${plan.targetQueueSize} · ADD TO PLAYLIST (${plan.suggestedAdditions.size})",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = studio.violet,
                                )
                            }
                            items(
                                items = plan.suggestedAdditions,
                                key = { "add_${it.track.trackId}" },
                            ) { cand ->
                                val checked = cand.track.trackId !in lmState.deselectedAddIds
                                DiscoveryCandidateRow(
                                    candidate = cand,
                                    showTier = !isSinglePlaylistMode,
                                    checked = checked,
                                    enabled = !lmState.isSyncing,
                                    onToggle = { viewModel.toggleListenMoreAdd(cand.track.trackId) },
                                )
                            }
                        }
                    }
                }
            }

            item(key = "bottom_spacer") {
                Spacer(modifier = Modifier.height(24.dp))
            }
        }
    }
}

@Composable
private fun DiscoveryClearRow(
    graduation: ListenMoreGraduation,
    checked: Boolean,
    enabled: Boolean,
    onToggle: () -> Unit,
) {
    val studio = LocalStudioColors.current
    StudioCard(
        borderColor = if (checked) studio.sky.copy(alpha = 0.5f) else studio.border,
        contentPadding = 10.dp,
        modifier = Modifier.clickable(enabled = enabled, onClick = onToggle),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Checkbox(
                checked = checked,
                onCheckedChange = { onToggle() },
                enabled = enabled,
                colors = CheckboxDefaults.colors(checkedColor = studio.sky),
                modifier = Modifier.testTag("listen_more_rem_check_${graduation.trackId}"),
            )
            AlbumArtworkThumbnail(
                imageUrl = graduation.albumArtUrl,
                contentDescription = "${graduation.title} artwork",
                size = 38.dp,
            )
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = graduation.title,
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = graduation.artist,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = graduation.reasonLabel,
                    style = MonoTabularStyle.copy(fontSize = MaterialTheme.typography.labelSmall.fontSize),
                    color = studio.sky,
                )
            }
            if (graduation.elo != null) {
                Text(
                    text = formatElo(graduation.elo),
                    style = MonoTabularStyle.copy(
                        fontSize = MaterialTheme.typography.labelMedium.fontSize,
                        fontWeight = FontWeight.SemiBold,
                    ),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun DiscoveryCandidateRow(
    candidate: ListenMoreCandidate,
    showTier: Boolean,
    checked: Boolean,
    enabled: Boolean,
    onToggle: () -> Unit,
) {
    val studio = LocalStudioColors.current
    val track = candidate.track
    StudioCard(
        borderColor = if (checked) studio.violet.copy(alpha = 0.45f) else studio.border,
        contentPadding = 10.dp,
        modifier = Modifier.clickable(enabled = enabled, onClick = onToggle),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Checkbox(
                checked = checked,
                onCheckedChange = { onToggle() },
                enabled = enabled,
                colors = CheckboxDefaults.colors(checkedColor = studio.violet),
                modifier = Modifier.testTag("listen_more_add_check_${track.trackId}"),
            )
            AlbumArtworkThumbnail(
                imageUrl = track.albumArtUrl,
                contentDescription = "${track.title} artwork",
                size = 38.dp,
            )
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = track.title,
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = track.artist,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = buildString {
                        if (showTier) append("Tier ${track.currentTier} · ")
                        append(candidate.reasonLabel)
                    },
                    style = MonoTabularStyle.copy(fontSize = MaterialTheme.typography.labelSmall.fontSize),
                    color = studio.muted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Column(horizontalAlignment = Alignment.End) {
                Text(
                    text = "Gap ${candidate.discoveryGap.roundToInt()}",
                    style = MonoTabularStyle.copy(
                        fontSize = MaterialTheme.typography.labelMedium.fontSize,
                        fontWeight = FontWeight.Bold,
                    ),
                    color = studio.violet,
                )
                Text(
                    text = "Elo ${formatElo(track.elo)}",
                    style = MonoTabularStyle.copy(fontSize = MaterialTheme.typography.labelSmall.fontSize),
                    color = studio.muted,
                )
            }
        }
    }
}
