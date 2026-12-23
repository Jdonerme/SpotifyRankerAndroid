package com.example.ui.rankings

import androidx.activity.compose.BackHandler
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
import androidx.compose.material.icons.rounded.Bolt
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.ui.components.AlbumArtworkThumbnail
import com.example.ui.components.StudioCard
import com.example.ui.components.formatElo
import com.example.ui.components.formatSignedDelta
import com.example.ui.theme.LocalStudioColors
import com.example.ui.theme.MonoTabularStyle
import kotlin.math.roundToInt

private const val MAX_PREVIEW_ITEMS = 25

@Composable
fun EffectiveRotationView(
    state: EffectiveRotationUiState,
    isDbFrozen: Boolean,
    recencyWindowDays: Int,
    onRefreshPlan: () -> Unit,
    onExecuteSync: () -> Unit,
    onOpenSettings: () -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val studio = LocalStudioColors.current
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
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    IconButton(
                        onClick = onBack,
                        enabled = !state.isExecuting,
                        modifier = Modifier.testTag("effective_rotation_back_button"),
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                            contentDescription = "Back to Leaderboard",
                        )
                    }
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Effective Score Rotation",
                            style = MaterialTheme.typography.titleLarge,
                            color = MaterialTheme.colorScheme.onBackground,
                        )
                        Text(
                            text = "Top N across all tiers · Effective Score (${recencyWindowDays}d)",
                            style = MonoTabularStyle.copy(fontSize = MaterialTheme.typography.labelSmall.fontSize),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    IconButton(
                        onClick = onOpenSettings,
                        enabled = !state.isExecuting,
                        modifier = Modifier.testTag("effective_rotation_settings_button"),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Settings,
                            contentDescription = "Effective Rotation settings",
                        )
                    }
                    IconButton(
                        onClick = onRefreshPlan,
                        enabled = !state.isPlanning && !state.isExecuting,
                        modifier = Modifier.testTag("effective_rotation_refresh_button"),
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.Refresh,
                            contentDescription = "Recalculate rotation plan",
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
                                color = studio.sky,
                            )
                            Text(
                                text = "Building Top-N Effective Score Rotation plan…",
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
                    val fraction = if (prog.totalSteps > 0) {
                        (prog.completedSteps.toFloat() / prog.totalSteps.toFloat()).coerceIn(0f, 1f)
                    } else {
                        0f
                    }
                    StudioCard(
                        containerColor = studio.skyContainer,
                        borderColor = studio.sky.copy(alpha = 0.45f),
                        contentPadding = 14.dp,
                    ) {
                        Text(
                            text = "${prog.phaseLabel} (${prog.completedSteps}/${prog.totalSteps})",
                            style = MaterialTheme.typography.titleSmall,
                            color = studio.sky,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = prog.detailText,
                            style = MonoTabularStyle.copy(fontSize = MaterialTheme.typography.labelSmall.fontSize),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Spacer(modifier = Modifier.height(8.dp))
                        LinearProgressIndicator(
                            progress = { fraction },
                            color = studio.sky,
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
                                contentDescription = "Sync error",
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
                        containerColor = if (paused) studio.amberContainer else studio.skyContainer,
                        borderColor = (if (paused) studio.amber else studio.sky).copy(alpha = 0.45f),
                        contentPadding = 14.dp,
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Icon(
                                imageVector = if (paused) Icons.Outlined.ErrorOutline else Icons.Outlined.CheckCircle,
                                contentDescription = "Rotation sync status",
                                tint = if (paused) studio.amber else studio.sky,
                                modifier = Modifier.size(18.dp),
                            )
                            Text(
                                text = buildString {
                                    append("+${res.addedCount} added · −${res.removedCount} removed · ")
                                    append("${res.appliedMoves}/${res.totalPlannedMoves} moves")
                                    if (res.usedMockData) append(" · Mock")
                                },
                                style = MaterialTheme.typography.titleSmall,
                                color = if (paused) studio.amber else studio.sky,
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
                                    text = plan.playlistName,
                                    style = MaterialTheme.typography.titleMedium,
                                    color = MaterialTheme.colorScheme.onSurface,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Spacer(modifier = Modifier.height(4.dp))
                                Text(
                                    text = if (plan.isAlreadySynced) {
                                        "Synced · ${plan.targetCount} tracks in exact Effective Score order (Top ${plan.topN})"
                                    } else {
                                        "Top ${plan.topN} · ${plan.currentCount} → ${plan.targetCount} tracks · " +
                                            "+${plan.additions.size} add · −${plan.removals.size} remove · ${plan.reorderMoves.size} moves"
                                    },
                                    style = MonoTabularStyle.copy(fontSize = MaterialTheme.typography.labelSmall.fontSize),
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                Spacer(modifier = Modifier.height(2.dp))
                                Text(
                                    text = if (plan.isAlreadySynced) {
                                        "Retained tracks keep Spotify Date Added · 0 API calls needed"
                                    } else {
                                        "Retained tracks keep Spotify Date Added · ~${plan.estimatedApiCalls} Spotify API call(s)"
                                    },
                                    style = MonoTabularStyle.copy(fontSize = MaterialTheme.typography.labelSmall.fontSize),
                                    color = studio.muted,
                                )
                            }
                            Icon(
                                imageVector = Icons.Rounded.Bolt,
                                contentDescription = null,
                                tint = studio.sky,
                                modifier = Modifier.size(28.dp),
                            )
                        }

                        if (!plan.isAlreadySynced) {
                            Spacer(modifier = Modifier.height(14.dp))
                            Button(
                                onClick = onExecuteSync,
                                enabled = !state.isExecuting && !isDbFrozen,
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = studio.sky,
                                    contentColor = MaterialTheme.colorScheme.onPrimary,
                                ),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(48.dp)
                                    .testTag("execute_effective_rotation_button"),
                            ) {
                                Text(
                                    text = if (isDbFrozen) {
                                        "Unlock DB in Settings to Sync"
                                    } else if (plan.usedMockData) {
                                        "Sync Mock Effective Rotation"
                                    } else {
                                        "Sync Effective Rotation to Spotify"
                                    },
                                    style = MaterialTheme.typography.labelLarge,
                                )
                            }
                        }
                    }
                }

                // Additions preview (capped for smooth performance on Top 1000 syncs)
                if (plan.additions.isNotEmpty()) {
                    val previewAdds = plan.additions.take(MAX_PREVIEW_ITEMS)
                    item(key = "additions_header") {
                        Text(
                            text = "ENTERING TOP ${plan.topN} (+${plan.additions.size})",
                            style = MaterialTheme.typography.labelSmall,
                            color = studio.emerald,
                        )
                    }
                    items(
                        items = previewAdds,
                        key = { "add_${it.entity.trackId}" },
                    ) { item ->
                        StudioCard(contentPadding = 10.dp) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                Text(
                                    text = "#${item.targetRank}",
                                    style = MonoTabularStyle.copy(
                                        fontSize = MaterialTheme.typography.labelMedium.fontSize,
                                        fontWeight = FontWeight.Bold,
                                    ),
                                    color = studio.sky,
                                    modifier = Modifier.widthIn(min = 38.dp),
                                )
                                AlbumArtworkThumbnail(
                                    imageUrl = item.entity.albumArtUrl,
                                    contentDescription = "${item.entity.title} artwork",
                                    size = 38.dp,
                                )
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = item.entity.title,
                                        style = MaterialTheme.typography.titleSmall,
                                        color = MaterialTheme.colorScheme.onSurface,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Text(
                                        text = "${item.entity.artist} · Tier ${item.entity.currentTier}",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                                Column(horizontalAlignment = Alignment.End) {
                                    Text(
                                        text = formatElo(item.breakdown.effectiveScore),
                                        style = MonoTabularStyle.copy(
                                            fontSize = MaterialTheme.typography.labelLarge.fontSize,
                                            fontWeight = FontWeight.Bold,
                                        ),
                                        color = studio.sky,
                                    )
                                    val boost = item.breakdown.momentumBoost.roundToInt()
                                    if (boost > 0) {
                                        Text(
                                            text = formatSignedDelta(item.breakdown.momentumBoost),
                                            style = MonoTabularStyle.copy(
                                                fontSize = MaterialTheme.typography.labelSmall.fontSize,
                                            ),
                                            color = studio.emerald,
                                        )
                                    }
                                }
                            }
                        }
                    }
                    if (plan.additions.size > previewAdds.size) {
                        item(key = "additions_more") {
                            Text(
                                text = "+ ${plan.additions.size - previewAdds.size} more entering tracks batched in groups of 100",
                                style = MonoTabularStyle.copy(fontSize = MaterialTheme.typography.labelSmall.fontSize),
                                color = studio.muted,
                            )
                        }
                    }
                }

                // Removals preview
                if (plan.removals.isNotEmpty()) {
                    val previewRemovals = plan.removals.take(MAX_PREVIEW_ITEMS)
                    item(key = "removals_header") {
                        Text(
                            text = "LEAVING PLAYLIST (−${plan.removals.size})",
                            style = MaterialTheme.typography.labelSmall,
                            color = studio.amber,
                        )
                    }
                    items(
                        items = previewRemovals,
                        key = { "rem_${it.uri}" },
                    ) { rem ->
                        StudioCard(contentPadding = 10.dp) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                AlbumArtworkThumbnail(
                                    imageUrl = rem.albumArtUrl,
                                    contentDescription = "${rem.title} artwork",
                                    size = 36.dp,
                                )
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = rem.title,
                                        style = MaterialTheme.typography.titleSmall,
                                        color = MaterialTheme.colorScheme.onSurface,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Text(
                                        text = rem.artist,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Text(
                                        text = rem.reason,
                                        style = MonoTabularStyle.copy(fontSize = MaterialTheme.typography.labelSmall.fontSize),
                                        color = studio.amber,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                        }
                    }
                    if (plan.removals.size > previewRemovals.size) {
                        item(key = "removals_more") {
                            Text(
                                text = "+ ${plan.removals.size - previewRemovals.size} more tracks leaving playlist",
                                style = MonoTabularStyle.copy(fontSize = MaterialTheme.typography.labelSmall.fontSize),
                                color = studio.muted,
                            )
                        }
                    }
                }

                // LIS minimal reorder moves preview
                if (plan.reorderMoves.isNotEmpty()) {
                    val previewMoves = plan.reorderMoves.take(MAX_PREVIEW_ITEMS)
                    item(key = "moves_header") {
                        Text(
                            text = "PLANNED IN-PLACE MOVES (${plan.reorderMoves.size})",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    items(
                        items = previewMoves,
                        key = { "move_${it.stepNumber}_${it.item.originalIndex}_${it.item.uri}" },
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
                                    color = studio.sky,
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
                    if (plan.reorderMoves.size > previewMoves.size) {
                        item(key = "moves_more") {
                            Text(
                                text = "+ ${plan.reorderMoves.size - previewMoves.size} more in-place moves",
                                style = MonoTabularStyle.copy(fontSize = MaterialTheme.typography.labelSmall.fontSize),
                                color = studio.muted,
                            )
                        }
                    }
                }

                // When already synced, show the Top 20 Effective Score snapshot
                if (plan.isAlreadySynced && plan.targetTopTracks.isNotEmpty()) {
                    val topPreview = plan.targetTopTracks.take(20)
                    item(key = "top_synced_header") {
                        Text(
                            text = "TOP EFFECTIVE SCORE TRACKS (${plan.targetCount} TOTAL)",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    items(
                        items = topPreview,
                        key = { "top_${it.entity.trackId}" },
                    ) { item ->
                        StudioCard(contentPadding = 10.dp) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                Text(
                                    text = "#${item.targetRank}",
                                    style = MonoTabularStyle.copy(
                                        fontSize = MaterialTheme.typography.labelMedium.fontSize,
                                        fontWeight = FontWeight.Bold,
                                    ),
                                    color = studio.sky,
                                    modifier = Modifier.widthIn(min = 34.dp),
                                )
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = item.entity.title,
                                        style = MaterialTheme.typography.titleSmall,
                                        color = MaterialTheme.colorScheme.onSurface,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Text(
                                        text = "${item.entity.artist} · Tier ${item.entity.currentTier}",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                                Text(
                                    text = formatElo(item.breakdown.effectiveScore),
                                    style = MonoTabularStyle.copy(
                                        fontSize = MaterialTheme.typography.labelLarge.fontSize,
                                        fontWeight = FontWeight.Bold,
                                    ),
                                    color = studio.sky,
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
