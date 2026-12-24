package com.example.ui.favorites

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.WarningAmber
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
import com.example.data.db.FavoriteEntityType
import com.example.ui.theme.LocalStudioColors
import com.example.ui.theme.MonoTabularStyle
import kotlin.math.roundToInt

private enum class ReorderPreviewTab {
    MOVES,
    FINAL_ORDER,
}

/**
 * In-place LIS minimal-move playlist sorter for Favorite Albums or Favorite Artists.
 * Groups tracks belonging to the same album/artist together in Elo order while preserving
 * Spotify `added_at` timestamps via `PUT /v1/playlists/{id}/items`.
 */
@Composable
fun FavoriteEntityReorderView(
    entityType: FavoriteEntityType,
    reorderState: EntityReorderUiState,
    onRefreshPlan: () -> Unit,
    onExecutePlan: () -> Unit,
    onOpenSettings: () -> Unit = {},
    onBack: () -> Unit,
) {
    BackHandler(onBack = onBack)

    val studio = LocalStudioColors.current
    val isAlbum = entityType == FavoriteEntityType.ALBUM
    val playlistLabel = if (isAlbum) "Favorite Albums" else "Favorite Artists"
    val plan = reorderState.plan
    var selectedTab by remember(entityType) { mutableStateOf(ReorderPreviewTab.MOVES) }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background),
        contentAlignment = Alignment.TopCenter,
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .widthIn(max = 640.dp)
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            // Header
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    modifier = Modifier.weight(1f),
                ) {
                    IconButton(
                        onClick = onBack,
                        enabled = !reorderState.isExecuting,
                        modifier = Modifier.testTag("favorite_reorder_back"),
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = "Back to ${entityType.pluralLabel} Leaderboard",
                            tint = MaterialTheme.colorScheme.onSurface,
                        )
                    }
                    Column {
                        Text(
                            text = "Sort $playlistLabel",
                            style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = "In-place LIS reorder · groups by ${entityType.singularLabel.lowercase()} Elo · preserves date added",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }

                OutlinedButton(
                    onClick = onRefreshPlan,
                    enabled = !reorderState.isPlanning && !reorderState.isExecuting,
                    border = BorderStroke(1.dp, studio.borderStrong),
                    modifier = Modifier
                        .heightIn(min = 48.dp)
                        .testTag("favorite_reorder_refresh"),
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Refresh,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    Text("Refresh")
                }
            }

            // Error / unconfigured playlist banner
            if (!reorderState.errorMessage.isNullOrBlank()) {
                val mentionsSettings = reorderState.errorMessage.contains("Settings", ignoreCase = true)
                Surface(
                    shape = MaterialTheme.shapes.small,
                    color = MaterialTheme.colorScheme.errorContainer,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.5f)),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier.padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.WarningAmber,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.error,
                                modifier = Modifier.size(18.dp),
                            )
                            Text(
                                text = reorderState.errorMessage,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onErrorContainer,
                            )
                        }
                        if (mentionsSettings) {
                            OutlinedButton(
                                onClick = onOpenSettings,
                                border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.55f)),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 48.dp)
                                    .testTag("favorite_reorder_open_settings"),
                            ) {
                                Icon(
                                    imageVector = Icons.Outlined.Settings,
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp),
                                )
                                Spacer(modifier = Modifier.width(6.dp))
                                Text("Configure Playlist in Settings")
                            }
                        }
                    }
                }
            }

            // Execution result banner
            val result = reorderState.lastResult
            if (result != null) {
                val isPaused = !result.pausedEarlyReason.isNullOrBlank()
                Surface(
                    shape = MaterialTheme.shapes.small,
                    color = if (isPaused) studio.amberContainer else studio.emeraldContainer,
                    border = BorderStroke(
                        1.dp,
                        (if (isPaused) studio.amber else studio.emerald).copy(alpha = 0.45f),
                    ),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier.padding(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Icon(
                            imageVector = if (isPaused) Icons.Outlined.WarningAmber else Icons.Outlined.CheckCircle,
                            contentDescription = null,
                            tint = if (isPaused) studio.amber else studio.emerald,
                            modifier = Modifier.size(18.dp),
                        )
                        Text(
                            text = if (isPaused) {
                                "Applied ${result.appliedMoves}/${result.totalPlannedMoves} moves before pausing: ${result.pausedEarlyReason}"
                            } else {
                                "Applied ${result.appliedMoves} minimal in-place move${if (result.appliedMoves == 1) "" else "s"} — all date-added timestamps preserved!"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = if (isPaused) studio.amber else studio.emerald,
                        )
                    }
                }
            }

            // Execution progress
            val progress = reorderState.progress
            if (reorderState.isExecuting && progress != null) {
                Surface(
                    shape = MaterialTheme.shapes.medium,
                    color = MaterialTheme.colorScheme.surface,
                    border = BorderStroke(1.dp, studio.emerald.copy(alpha = 0.4f)),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier.padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text(
                                text = "Reordering $playlistLabel…",
                                style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                            Text(
                                text = "${progress.completedMoves} / ${progress.totalMoves}",
                                style = MonoTabularStyle.copy(fontSize = MaterialTheme.typography.labelMedium.fontSize),
                                color = studio.emerald,
                            )
                        }
                        LinearProgressIndicator(
                            progress = {
                                if (progress.totalMoves > 0) {
                                    progress.completedMoves.toFloat() / progress.totalMoves.toFloat()
                                } else 0f
                            },
                            color = studio.emerald,
                            trackColor = studio.surfaceElevated,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        if (progress.currentTrackTitle.isNotBlank()) {
                            Text(
                                text = "Moving: ${progress.currentTrackTitle}",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }

            if (reorderState.isPlanning) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
                    contentAlignment = Alignment.Center,
                ) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        CircularProgressIndicator(color = studio.emerald)
                        Text(
                            text = "Calculating minimal LIS moves…",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            } else if (plan != null) {
                // Summary stats
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    ReorderStatBox(
                        label = "Tracks",
                        value = plan.totalItems.toString(),
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.weight(1f),
                    )
                    ReorderStatBox(
                        label = "Kept Fixed",
                        value = plan.lisKeptCount.toString(),
                        color = studio.emerald,
                        modifier = Modifier.weight(1f),
                    )
                    ReorderStatBox(
                        label = "Moves Needed",
                        value = plan.moves.size.toString(),
                        color = if (plan.moves.isEmpty()) studio.emerald else studio.amber,
                        modifier = Modifier.weight(1f),
                    )
                }

                // Preview diff mode toggle: Planned LIS Moves vs Full Grouped Final Order
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    FilterChip(
                        selected = selectedTab == ReorderPreviewTab.MOVES,
                        onClick = { selectedTab = ReorderPreviewTab.MOVES },
                        label = {
                            Text(
                                text = "Planned Moves (${plan.moves.size})",
                                style = MaterialTheme.typography.labelMedium,
                            )
                        },
                        colors = FilterChipDefaults.filterChipColors(
                            selectedContainerColor = studio.emeraldContainer,
                            selectedLabelColor = studio.emerald,
                        ),
                        modifier = Modifier
                            .heightIn(min = 48.dp)
                            .testTag("favorite_reorder_tab_moves"),
                    )
                    FilterChip(
                        selected = selectedTab == ReorderPreviewTab.FINAL_ORDER,
                        onClick = { selectedTab = ReorderPreviewTab.FINAL_ORDER },
                        label = {
                            Text(
                                text = "Final Order (${plan.totalItems})",
                                style = MaterialTheme.typography.labelMedium,
                            )
                        },
                        colors = FilterChipDefaults.filterChipColors(
                            selectedContainerColor = studio.emeraldContainer,
                            selectedLabelColor = studio.emerald,
                        ),
                        modifier = Modifier
                            .heightIn(min = 48.dp)
                            .testTag("favorite_reorder_tab_order"),
                    )
                }

                // Preview list
                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
                    contentPadding = PaddingValues(vertical = 4.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    if (selectedTab == ReorderPreviewTab.MOVES) {
                        if (plan.moves.isEmpty()) {
                            item(key = "already_sorted") {
                                Surface(
                                    shape = MaterialTheme.shapes.medium,
                                    color = MaterialTheme.colorScheme.surface,
                                    border = BorderStroke(1.dp, studio.emerald.copy(alpha = 0.4f)),
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Column(
                                        modifier = Modifier.padding(18.dp),
                                        verticalArrangement = Arrangement.spacedBy(4.dp),
                                    ) {
                                        Text(
                                            text = "$playlistLabel is already in Elo order",
                                            style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold),
                                            color = studio.emerald,
                                        )
                                        Text(
                                            text = "All tracks are grouped by ${entityType.singularLabel.lowercase()} Elo. No Spotify moves required.",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                }
                            }
                        } else {
                            itemsIndexed(plan.moves, key = { idx, m -> "${idx}_${m.item.trackId}" }) { idx, move ->
                                val trackKey = "${move.item.originalIndex}_${move.item.trackId}"
                                val elo = plan.entityEloByTrackKey[trackKey]
                                Surface(
                                    shape = MaterialTheme.shapes.small,
                                    color = MaterialTheme.colorScheme.surface,
                                    border = BorderStroke(1.dp, studio.border),
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(horizontal = 12.dp, vertical = 10.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                                    ) {
                                        Text(
                                            text = "${idx + 1}.",
                                            style = MonoTabularStyle.copy(
                                                fontSize = MaterialTheme.typography.labelSmall.fontSize,
                                                fontWeight = FontWeight.Bold,
                                            ),
                                            color = studio.emerald,
                                        )
                                        Column(modifier = Modifier.weight(1f)) {
                                            Text(
                                                text = move.item.title,
                                                style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.SemiBold),
                                                color = MaterialTheme.colorScheme.onSurface,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                            Text(
                                                text = move.item.artist,
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                        }
                                        Column(horizontalAlignment = Alignment.End) {
                                            Text(
                                                text = "#${move.rangeStart + 1} → #${move.insertBefore + 1}",
                                                style = MonoTabularStyle.copy(
                                                    fontSize = MaterialTheme.typography.labelSmall.fontSize,
                                                    fontWeight = FontWeight.SemiBold,
                                                ),
                                                color = studio.amber,
                                            )
                                            if (elo != null) {
                                                Text(
                                                    text = "${elo.roundToInt()} Elo",
                                                    style = MonoTabularStyle.copy(
                                                        fontSize = MaterialTheme.typography.labelSmall.fontSize,
                                                    ),
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    } else {
                        itemsIndexed(
                            plan.targetOrder,
                            key = { idx, item -> "order_${idx}_${item.originalIndex}_${item.trackId}" },
                        ) { targetIdx, item ->
                            val trackKey = "${item.originalIndex}_${item.trackId}"
                            val elo = plan.entityEloByTrackKey[trackKey]
                            val moved = item.originalIndex != targetIdx
                            Surface(
                                shape = MaterialTheme.shapes.small,
                                color = MaterialTheme.colorScheme.surface,
                                border = BorderStroke(
                                    1.dp,
                                    if (moved) studio.amber.copy(alpha = 0.45f) else studio.border,
                                ),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 12.dp, vertical = 9.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                ) {
                                    Text(
                                        text = "#${targetIdx + 1}",
                                        style = MonoTabularStyle.copy(
                                            fontSize = MaterialTheme.typography.labelSmall.fontSize,
                                            fontWeight = FontWeight.Bold,
                                        ),
                                        color = if (moved) studio.amber else studio.emerald,
                                    )
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = plan.entityLabelByTrackKey[trackKey] ?: item.title,
                                            style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.SemiBold),
                                            color = MaterialTheme.colorScheme.onSurface,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        Text(
                                            text = item.artist,
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                    Column(horizontalAlignment = Alignment.End) {
                                        Text(
                                            text = elo?.let { "${it.roundToInt()} Elo" } ?: "Unranked",
                                            style = MonoTabularStyle.copy(
                                                fontSize = MaterialTheme.typography.labelSmall.fontSize,
                                                fontWeight = FontWeight.SemiBold,
                                            ),
                                            color = if (elo != null) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                        Text(
                                            text = if (moved) "was #${item.originalIndex + 1}" else "unchanged",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = if (moved) studio.amber else MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                Spacer(modifier = Modifier.height(2.dp))

                Button(
                    onClick = onExecutePlan,
                    enabled = plan.moves.isNotEmpty() && !reorderState.isExecuting && !reorderState.isPlanning,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = studio.emerald,
                        contentColor = MaterialTheme.colorScheme.onPrimary,
                    ),
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .testTag("favorite_reorder_execute"),
                ) {
                    Icon(
                        imageVector = Icons.Outlined.PlayArrow,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        if (reorderState.isExecuting) "Sorting…"
                        else "Execute ${plan.moves.size} In-Place Move${if (plan.moves.size == 1) "" else "s"}",
                    )
                }
            }
        }
    }
}

@Composable
private fun ReorderStatBox(
    label: String,
    value: String,
    color: androidx.compose.ui.graphics.Color,
    modifier: Modifier = Modifier,
) {
    val studio = LocalStudioColors.current
    Surface(
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, studio.border),
        modifier = modifier,
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = value,
                style = MonoTabularStyle.copy(
                    fontSize = MaterialTheme.typography.titleLarge.fontSize,
                    fontWeight = FontWeight.Bold,
                ),
                color = color,
            )
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}
