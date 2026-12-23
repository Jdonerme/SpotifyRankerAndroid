package com.example.ui.rankings

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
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
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Science
import androidx.compose.material.icons.outlined.SwapVert
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.ui.components.StudioCard
import com.example.ui.theme.LocalStudioColors
import com.example.ui.theme.MonoTabularStyle

@Composable
fun Tier1AutoSortView(
    state: Tier1AutoSortUiState,
    isMockMode: Boolean,
    isDbFrozen: Boolean,
    isSinglePlaylistMode: Boolean = false,
    onSelectSortBasis: (useEffectiveScore: Boolean) -> Unit,
    onRefreshPlan: () -> Unit,
    onExecutePlan: () -> Unit,
    onSimulateMockMovers: () -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val studio = LocalStudioColors.current
    val targetName = if (isSinglePlaylistMode) "Playlist" else "Tier 1"
    BackHandler(enabled = !state.isExecuting, onBack = onBack)

    Box(
        modifier = modifier.fillMaxSize(),
        contentAlignment = Alignment.TopCenter,
    ) {
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .widthIn(max = 720.dp),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            item(key = "header") {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    IconButton(
                        onClick = onBack,
                        enabled = !state.isExecuting,
                        modifier = Modifier.testTag("tier1_autosort_back_button"),
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                            contentDescription = "Back to Leaderboard",
                        )
                    }
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = if (isSinglePlaylistMode) {
                                "Sort Playlist"
                            } else {
                                "Sort Tier 1 (Pure Elo)"
                            },
                            style = MaterialTheme.typography.titleLarge,
                            color = MaterialTheme.colorScheme.onBackground,
                        )
                        Text(
                            text = if (isSinglePlaylistMode) {
                                "Minimal in-place moves · Keeps Spotify Date Added"
                            } else {
                                "Pure Elo · Canonical Tier 1 order · Keeps Spotify Date Added"
                            },
                            style = MonoTabularStyle.copy(fontSize = MaterialTheme.typography.labelSmall.fontSize),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    IconButton(
                        onClick = onRefreshPlan,
                        enabled = !state.isPlanning && !state.isExecuting,
                        modifier = Modifier.testTag("tier1_autosort_refresh_button"),
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.Refresh,
                            contentDescription = "Recalculate sort plan",
                        )
                    }
                }
            }

            // Sort Basis Selector: retained for Single-Playlist Mode only.
            // Multi-tier Tier 1 sorts strictly by Pure Elo; Effective Score Rotation manages the dynamic playlist.
            if (isSinglePlaylistMode) {
                item(key = "sort_basis") {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        FilterChip(
                            selected = state.useEffectiveScore,
                            onClick = { onSelectSortBasis(true) },
                            enabled = !state.isExecuting,
                            label = { Text("Sort by Effective Score", style = MaterialTheme.typography.labelMedium) },
                            colors = FilterChipDefaults.filterChipColors(
                                selectedContainerColor = studio.emeraldContainer,
                                selectedLabelColor = studio.emerald,
                            ),
                            modifier = Modifier.testTag("tier1_sort_effective_chip"),
                        )
                        FilterChip(
                            selected = !state.useEffectiveScore,
                            onClick = { onSelectSortBasis(false) },
                            enabled = !state.isExecuting,
                            label = { Text("Sort by Pure Elo", style = MaterialTheme.typography.labelMedium) },
                            colors = FilterChipDefaults.filterChipColors(
                                selectedContainerColor = studio.emeraldContainer,
                                selectedLabelColor = studio.emerald,
                            ),
                            modifier = Modifier.testTag("tier1_sort_pure_elo_chip"),
                        )
                    }
                }
            }

            if (state.isPlanning) {
                item(key = "planning_spinner") {
                    StudioCard(contentPadding = 20.dp) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(20.dp),
                                strokeWidth = 2.dp,
                                color = studio.emerald,
                            )
                            Text(
                                text = "Calculating minimal moves to sort $targetName…",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                        }
                    }
                }
            }

            if (state.isExecuting && state.progress != null) {
                item(key = "executing_progress") {
                    val prog = state.progress
                    val fraction = if (prog.totalMoves > 0) {
                        prog.completedMoves.toFloat() / prog.totalMoves.toFloat()
                    } else {
                        0f
                    }
                    StudioCard(
                        containerColor = studio.emeraldContainer,
                        borderColor = studio.emerald.copy(alpha = 0.45f),
                        contentPadding = 14.dp,
                    ) {
                        Text(
                            text = "Reordering Move ${prog.completedMoves}/${prog.totalMoves} · ${prog.currentTrackTitle}",
                            style = MaterialTheme.typography.titleSmall,
                            color = studio.emerald,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (!prog.latestSnapshotId.isNullOrBlank()) {
                            Spacer(modifier = Modifier.height(4.dp))
                            Text(
                                text = "Chained snapshot_id: ${prog.latestSnapshotId.take(24)}",
                                style = MonoTabularStyle.copy(fontSize = MaterialTheme.typography.labelSmall.fontSize),
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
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
                                contentDescription = "Reorder error",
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
                item(key = "result_banner") {
                    val res = state.lastResult
                    val paused = !res.pausedEarlyReason.isNullOrBlank()
                    StudioCard(
                        containerColor = if (paused) studio.amberContainer else studio.emeraldContainer,
                        borderColor = (if (paused) studio.amber else studio.emerald).copy(alpha = 0.45f),
                        contentPadding = 14.dp,
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Icon(
                                imageVector = if (paused) Icons.Outlined.ErrorOutline else Icons.Outlined.CheckCircle,
                                contentDescription = "Auto-sort status",
                                tint = if (paused) studio.amber else studio.emerald,
                                modifier = Modifier.size(18.dp),
                            )
                            Text(
                                text = buildString {
                                    append("Applied ${res.appliedMoves}/${res.totalPlannedMoves} minimal move(s)")
                                    if (res.usedMockData) append(" · Mock (0 API calls)")
                                },
                                style = MaterialTheme.typography.titleSmall,
                                color = if (paused) studio.amber else studio.emerald,
                            )
                        }
                        if (paused) {
                            Spacer(modifier = Modifier.height(6.dp))
                            Text(
                                text = res.pausedEarlyReason.orEmpty(),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                        }
                    }
                }
            }

            val plan = state.plan
            if (plan != null && !state.isPlanning) {
                item(key = "plan_summary") {
                    StudioCard(contentPadding = 16.dp) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = if (plan.moves.isEmpty()) {
                                        "$targetName Already in Optimal Order"
                                    } else {
                                        "${plan.moves.size} Minimal Moves Planned"
                                    },
                                    style = MaterialTheme.typography.titleMedium,
                                    color = MaterialTheme.colorScheme.onSurface,
                                )
                                Spacer(modifier = Modifier.height(4.dp))
                                Text(
                                    text = "${plan.lisKeptCount} of ${plan.totalTracks} songs already in order (untouched) · ${if (plan.usedEffectiveScore) "Effective Score" else "Pure Elo"}",
                                    style = MonoTabularStyle.copy(fontSize = MaterialTheme.typography.labelSmall.fontSize),
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                if (!plan.initialSnapshotId.isNullOrBlank()) {
                                    Spacer(modifier = Modifier.height(2.dp))
                                    Text(
                                        text = "Base snapshot_id: ${plan.initialSnapshotId.take(28)}",
                                        style = MonoTabularStyle.copy(fontSize = MaterialTheme.typography.labelSmall.fontSize),
                                        color = studio.muted,
                                    )
                                }
                            }
                            Icon(
                                imageVector = Icons.Outlined.SwapVert,
                                contentDescription = null,
                                tint = studio.emerald,
                                modifier = Modifier.size(28.dp),
                            )
                        }

                        Spacer(modifier = Modifier.height(14.dp))
                        if (plan.moves.isNotEmpty()) {
                            Button(
                                onClick = onExecutePlan,
                                enabled = !state.isExecuting && !isDbFrozen,
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = studio.emerald,
                                    contentColor = MaterialTheme.colorScheme.onPrimary,
                                ),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(48.dp)
                                    .testTag("execute_tier1_autosort_button"),
                            ) {
                                Text(
                                    text = if (isDbFrozen) {
                                        "Unlock DB in Settings to Reorder"
                                    } else if (plan.usedMockData) {
                                        "Apply ${plan.moves.size} Moves in Mock $targetName"
                                    } else {
                                        "Apply ${plan.moves.size} Minimal Moves to Spotify"
                                    },
                                    style = MaterialTheme.typography.labelLarge,
                                )
                            }
                        } else if (isMockMode && !isDbFrozen) {
                            OutlinedButton(
                                onClick = {
                                    onSimulateMockMovers()
                                    onRefreshPlan()
                                },
                                border = BorderStroke(1.dp, studio.amber),
                                colors = ButtonDefaults.outlinedButtonColors(contentColor = studio.amber),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(48.dp)
                                    .testTag("tier1_simulate_movers_button"),
                            ) {
                                Icon(
                                    imageVector = Icons.Outlined.Science,
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp),
                                )
                                Spacer(modifier = Modifier.width(8.dp))
                                Text("Simulate Elo Shifts in Mock $targetName", style = MaterialTheme.typography.labelLarge)
                            }
                        }
                    }
                }

                if (plan.moves.isNotEmpty()) {
                    item(key = "moves_header") {
                        Text(
                            text = "PLANNED IN-PLACE MOVES (${plan.moves.size})",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }

                    items(
                        items = plan.moves,
                        key = { "${it.stepNumber}_${it.item.originalIndex}_${it.item.uri}" },
                    ) { move ->
                        StudioCard(contentPadding = 10.dp) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                Text(
                                    text = "#${move.stepNumber}",
                                    style = MonoTabularStyle.copy(
                                        fontSize = MaterialTheme.typography.labelMedium.fontSize,
                                        fontWeight = FontWeight.Bold,
                                    ),
                                    color = studio.emerald,
                                    modifier = Modifier.widthIn(min = 34.dp),
                                )
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = move.item.title,
                                        style = MaterialTheme.typography.titleSmall,
                                        color = MaterialTheme.colorScheme.onSurface,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Text(
                                        text = move.item.artist,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Spacer(modifier = Modifier.height(2.dp))
                                    Text(
                                        text = "Move position #${move.rangeStart + 1} → #${move.targetRank + 1}",
                                        style = MonoTabularStyle.copy(fontSize = MaterialTheme.typography.labelSmall.fontSize),
                                        color = studio.muted,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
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
