package com.example.ui.rankings

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ArrowDownward
import androidx.compose.material.icons.outlined.ArrowUpward
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.Science
import androidx.compose.material.icons.outlined.SyncAlt
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.data.store.Phase3TuningConfig
import com.example.domain.TierSyncDirection
import com.example.domain.TierSyncSuggestion
import com.example.ui.components.AlbumArtworkThumbnail
import com.example.ui.components.StudioCard
import com.example.ui.components.formatElo
import com.example.ui.theme.LocalStudioColors
import com.example.ui.theme.MonoTabularStyle
import kotlin.math.roundToInt

/**
 * LazyColumn items for the Tier Moves section inside the Suggestions tab.
 * Surfaces songs whose pure Elo crossed an active tier cutoff plus the Extra Margin Past Cutoff
 * with enough head-to-head comparisons, allowing selective one-click Spotify sync or dismissal.
 */
fun LazyListScope.tierMovesItems(
    state: TierSyncUiState,
    tuning: Phase3TuningConfig,
    tierCount: Int,
    isMockMode: Boolean,
    isStageEditsMode: Boolean = false,
    isDbFrozen: Boolean,
    onSelectFilter: (TierMoveFilter) -> Unit,
    onToggleSelect: (String) -> Unit,
    onDismissSuggestion: (String) -> Unit,
    onRestoreDismissed: () -> Unit,
    onSelectAll: () -> Unit,
    onClearAll: () -> Unit,
    onApplySelected: () -> Unit,
    onSimulateMockMovers: () -> Unit,
    onOpenSettings: () -> Unit,
) {
    val visible = state.visibleSuggestions
    val filtered = state.filteredSuggestions
    val selectedCount = state.selectedSuggestions.size
    val promoCount = visible.count { it.direction == TierSyncDirection.PROMOTE }
    val demoCount = visible.count { it.direction == TierSyncDirection.DEMOTE }

    if (state.isApplying && state.progress != null) {
        item(key = "tm_progress") {
            val studio = LocalStudioColors.current
            val prog = state.progress
            val fraction = if (prog.totalCount > 0) {
                prog.completedCount.toFloat() / prog.totalCount.toFloat()
            } else {
                0f
            }
            StudioCard(
                containerColor = studio.emeraldContainer,
                borderColor = studio.emerald.copy(alpha = 0.45f),
                contentPadding = 14.dp,
            ) {
                Text(
                    text = "Moving ${prog.completedCount}/${prog.totalCount} · ${prog.currentTrackTitle}",
                    style = MaterialTheme.typography.titleSmall,
                    color = studio.emerald,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = prog.detail,
                    style = MonoTabularStyle.copy(fontSize = MaterialTheme.typography.labelSmall.fontSize),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(modifier = Modifier.height(8.dp))
                LinearProgressIndicator(
                    progress = { fraction },
                    color = studio.emerald,
                    trackColor = studio.borderStrong,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }

    if (!state.errorMessage.isNullOrBlank()) {
        item(key = "tm_error") {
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
                        contentDescription = "Tier move error",
                        tint = MaterialTheme.colorScheme.error,
                        modifier = Modifier.size(18.dp),
                    )
                    Text(
                        text = state.errorMessage,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onErrorContainer,
                    )
                }
            }
        }
    }

    if (state.lastResult != null) {
        item(key = "tm_result") {
            val studio = LocalStudioColors.current
            val res = state.lastResult
            val isWarning = !res.haltedEarlyReason.isNullOrBlank() || res.failedTrackMessages.isNotEmpty()
            StudioCard(
                containerColor = if (isWarning) studio.amberContainer else studio.emeraldContainer,
                borderColor = (if (isWarning) studio.amber else studio.emerald).copy(alpha = 0.45f),
                contentPadding = 14.dp,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Icon(
                        imageVector = if (isWarning) Icons.Outlined.ErrorOutline else Icons.Outlined.CheckCircle,
                        contentDescription = "Tier move result",
                        tint = if (isWarning) studio.amber else studio.emerald,
                        modifier = Modifier.size(18.dp),
                    )
                    Text(
                        text = buildString {
                            if (res.stagedForCommit) {
                                append("Staged ${res.appliedCount} move(s) for commit")
                            } else {
                                append("Moved ${res.appliedCount} song(s) between tiers")
                                if (res.usedMockData) append(" · Mock (0 API calls)")
                            }
                        },
                        style = MaterialTheme.typography.titleSmall,
                        color = if (isWarning) studio.amber else studio.emerald,
                    )
                }
                if (res.stagedForCommit) {
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = "Queued in Audit → Staged Commits. Local tiers update when you commit, or undo/discard there to restore these suggestions.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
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
                res.failedTrackMessages.take(4).forEach { msg ->
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = "• $msg",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }

    if (visible.isEmpty()) {
        item(key = "tm_empty") {
            val studio = LocalStudioColors.current
            val cutoffsSummary = buildList {
                add("T1 ${tuning.tier1Boundary.roundToInt()}")
                if (tierCount >= 3) add("T2 ${tuning.tier2Boundary.roundToInt()}")
                if (tierCount >= 4) add("T3 ${tuning.tier3Boundary.roundToInt()}")
            }.joinToString(" · ")

            StudioCard(contentPadding = 20.dp) {
                Icon(
                    imageVector = Icons.Outlined.SyncAlt,
                    contentDescription = null,
                    tint = studio.emerald,
                    modifier = Modifier.size(32.dp),
                )
                Spacer(modifier = Modifier.height(10.dp))
                Text(
                    text = when {
                        state.stagedCount > 0 -> "All Active Tier Moves Staged"
                        state.dismissedCount > 0 -> "No Active Tier Move Suggestions"
                        else -> "All Songs Fit Their Current Tiers"
                    },
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = if (state.stagedCount > 0) {
                        "${state.stagedCount} move(s) are queued in Audit → Staged Commits. Commit to apply them to Spotify and update local tiers, or cancel staged edits to bring them back here."
                    } else {
                        "Songs appear here once their pure Elo passes an active cutoff ($cutoffsSummary) " +
                            "by at least ±${tuning.hysteresisBufferElo.roundToInt()} Elo with " +
                            "${tuning.minMatchesForTierMove}+ head-to-head comparisons."
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                if (state.dismissedCount > 0) {
                    Spacer(modifier = Modifier.height(12.dp))
                    OutlinedButton(
                        onClick = onRestoreDismissed,
                        border = BorderStroke(1.dp, studio.borderStrong),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(48.dp)
                            .testTag("restore_dismissed_tier_moves_button"),
                    ) {
                        Text(
                            text = "Restore ${state.dismissedCount} Dismissed Suggestion(s)",
                            style = MaterialTheme.typography.labelLarge,
                        )
                    }
                }

                Spacer(modifier = Modifier.height(10.dp))
                OutlinedButton(
                    onClick = onOpenSettings,
                    border = BorderStroke(1.dp, studio.borderStrong),
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(48.dp)
                        .testTag("tier_moves_open_settings_button"),
                ) {
                    Icon(Icons.Rounded.Settings, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("Adjust Tier Cutoffs in Settings", style = MaterialTheme.typography.labelLarge)
                }

                if (isMockMode && !isDbFrozen) {
                    Spacer(modifier = Modifier.height(10.dp))
                    OutlinedButton(
                        onClick = onSimulateMockMovers,
                        border = BorderStroke(1.dp, studio.amber),
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = studio.amber),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(48.dp)
                            .testTag("simulate_mock_movers_button"),
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.Science,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text("Simulate Boundary Movers (Mock)", style = MaterialTheme.typography.labelLarge)
                    }
                }
            }
        }
    } else {
        item(key = "tm_summary_controls") {
            val studio = LocalStudioColors.current
            StudioCard(contentPadding = 16.dp) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "$promoCount Promote · $demoCount Demote",
                            style = MaterialTheme.typography.titleMedium,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        Spacer(modifier = Modifier.height(2.dp))
                        Text(
                            text = "Extra margin ±${tuning.hysteresisBufferElo.roundToInt()} Elo · ≥${tuning.minMatchesForTierMove} comparisons",
                            style = MonoTabularStyle.copy(fontSize = MaterialTheme.typography.labelSmall.fontSize),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Icon(
                        imageVector = Icons.Outlined.SyncAlt,
                        contentDescription = null,
                        tint = studio.emerald,
                        modifier = Modifier.size(22.dp),
                    )
                }

                if (promoCount > 0 && demoCount > 0) {
                    Spacer(modifier = Modifier.height(10.dp))
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        val chips = listOf(
                            Triple(TierMoveFilter.ALL, "All · ${visible.size}", studio.emerald),
                            Triple(TierMoveFilter.PROMOTIONS, "Promote · $promoCount", studio.emerald),
                            Triple(TierMoveFilter.DEMOTIONS, "Demote · $demoCount", studio.amber),
                        )
                        for ((filter, label, accent) in chips) {
                            FilterChip(
                                selected = state.directionFilter == filter,
                                onClick = { onSelectFilter(filter) },
                                label = { Text(label, style = MaterialTheme.typography.labelMedium) },
                                colors = FilterChipDefaults.filterChipColors(
                                    selectedContainerColor = if (filter == TierMoveFilter.DEMOTIONS) {
                                        studio.amberContainer
                                    } else {
                                        studio.emeraldContainer
                                    },
                                    selectedLabelColor = accent,
                                ),
                                modifier = Modifier.testTag("tier_moves_filter_${filter.name.lowercase()}"),
                            )
                        }
                    }
                }

                Spacer(modifier = Modifier.height(10.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    OutlinedButton(
                        onClick = onSelectAll,
                        enabled = !state.isApplying,
                        border = BorderStroke(1.dp, studio.borderStrong),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp),
                        modifier = Modifier
                            .weight(1f)
                            .height(48.dp)
                            .testTag("tier_sync_select_all"),
                    ) {
                        Text("Select All", style = MaterialTheme.typography.labelMedium)
                    }
                    OutlinedButton(
                        onClick = onClearAll,
                        enabled = !state.isApplying,
                        border = BorderStroke(1.dp, studio.borderStrong),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp),
                        modifier = Modifier
                            .weight(1f)
                            .height(48.dp)
                            .testTag("tier_sync_clear_all"),
                    ) {
                        Text("Clear", style = MaterialTheme.typography.labelMedium)
                    }
                    OutlinedButton(
                        onClick = onOpenSettings,
                        enabled = !state.isApplying,
                        border = BorderStroke(1.dp, studio.borderStrong),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp),
                        modifier = Modifier
                            .height(48.dp)
                            .testTag("tier_moves_open_settings_button"),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Settings,
                            contentDescription = "Edit Tier Cutoffs",
                            modifier = Modifier.size(16.dp),
                        )
                    }
                }

                Spacer(modifier = Modifier.height(10.dp))
                Button(
                    onClick = onApplySelected,
                    enabled = selectedCount > 0 && !state.isApplying && !isDbFrozen,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = studio.emerald,
                        contentColor = MaterialTheme.colorScheme.onPrimary,
                    ),
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(48.dp)
                        .testTag("apply_selected_tier_moves_button"),
                ) {
                    Text(
                        text = when {
                            isDbFrozen -> "Unlock DB in Settings to Sync"
                            isMockMode -> "Apply $selectedCount Move(s) in Mock Playlists"
                            isStageEditsMode -> "Stage $selectedCount Move(s) for Bulk Commit"
                            else -> "Apply $selectedCount Selected Move(s)"
                        },
                        style = MaterialTheme.typography.labelLarge,
                    )
                }
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = if (isStageEditsMode && !isMockMode) {
                        "Bulk Staging is on — queues playlist & Cumulative moves in Audit → Staged Commits (0 API calls now) and updates your local DB on commit."
                    } else {
                        "Moves songs between Tier playlists, updates affected Cumulative playlists, and syncs your local DB."
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        if (state.dismissedCount > 0) {
            item(key = "tm_restore_dismissed") {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    TextButton(
                        onClick = onRestoreDismissed,
                        modifier = Modifier.testTag("restore_dismissed_tier_moves_button"),
                    ) {
                        Text(
                            text = "Restore ${state.dismissedCount} dismissed",
                            style = MaterialTheme.typography.labelMedium,
                        )
                    }
                }
            }
        }

        items(
            items = filtered,
            key = { "tm_${it.track.trackId}" },
        ) { item ->
            val checked = !item.isLocalTrack && item.track.trackId !in state.deselectedTrackIds
            TierMoveSuggestionCard(
                item = item,
                checked = checked,
                enabled = !state.isApplying && !item.isLocalTrack,
                canDismiss = !state.isApplying,
                onToggle = { onToggleSelect(item.track.trackId) },
                onDismiss = { onDismissSuggestion(item.track.trackId) },
            )
        }
    }
}

@Composable
private fun TierMoveSuggestionCard(
    item: TierSyncSuggestion,
    checked: Boolean,
    enabled: Boolean,
    canDismiss: Boolean,
    onToggle: () -> Unit,
    onDismiss: () -> Unit,
) {
    val studio = LocalStudioColors.current
    val isPromote = item.direction == TierSyncDirection.PROMOTE
    val accent = if (isPromote) studio.emerald else studio.amber
    val track = item.track

    StudioCard(
        borderColor = if (checked) accent.copy(alpha = 0.45f) else studio.border,
        contentPadding = 10.dp,
        modifier = Modifier
            .clickable(enabled = enabled, onClick = onToggle)
            .testTag("tier_sync_row_${track.trackId}"),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Checkbox(
                checked = checked,
                onCheckedChange = { if (enabled) onToggle() },
                enabled = enabled,
                colors = CheckboxDefaults.colors(
                    checkedColor = accent,
                    checkmarkColor = MaterialTheme.colorScheme.onPrimary,
                ),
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
                Spacer(modifier = Modifier.height(3.dp))
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Icon(
                        imageVector = if (isPromote) Icons.Outlined.ArrowUpward else Icons.Outlined.ArrowDownward,
                        contentDescription = item.direction.label,
                        tint = accent,
                        modifier = Modifier.size(14.dp),
                    )
                    val cumSuffix = if (item.affectedCumulativeLabels.isNotEmpty()) {
                        " · ${item.affectedCumulativeLabels.joinToString(" ")}"
                    } else {
                        ""
                    }
                    Text(
                        text = "Tier ${item.fromTier} → Tier ${item.toTier}$cumSuffix",
                        style = MonoTabularStyle.copy(
                            fontSize = MaterialTheme.typography.labelSmall.fontSize,
                            fontWeight = FontWeight.SemiBold,
                        ),
                        color = accent,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                val signedMargin = if (isPromote) {
                    "+${item.marginPastBoundaryElo.roundToInt()}"
                } else {
                    "−${item.marginPastBoundaryElo.roundToInt()}"
                }
                Text(
                    text = if (item.isLocalTrack) {
                        "Local file — move manually in Spotify"
                    } else {
                        "Elo ${formatElo(track.elo)} ($signedMargin past ${item.boundaryElo.roundToInt()}) · ${track.matchCount}m"
                    },
                    style = MonoTabularStyle.copy(fontSize = MaterialTheme.typography.labelSmall.fontSize),
                    color = studio.muted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            IconButton(
                onClick = onDismiss,
                enabled = canDismiss,
                modifier = Modifier.testTag("tier_move_dismiss_${track.trackId}"),
            ) {
                Icon(
                    imageVector = Icons.Rounded.Close,
                    contentDescription = "Dismiss suggestion for ${track.title}",
                    tint = studio.muted,
                    modifier = Modifier.size(18.dp),
                )
            }
        }
    }
}
