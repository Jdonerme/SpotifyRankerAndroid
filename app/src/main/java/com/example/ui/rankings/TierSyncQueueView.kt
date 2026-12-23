package com.example.ui.rankings

import androidx.activity.compose.BackHandler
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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.outlined.ArrowDownward
import androidx.compose.material.icons.outlined.ArrowUpward
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.Science
import androidx.compose.material.icons.outlined.SyncAlt
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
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

@Composable
fun TierSyncQueueView(
    state: TierSyncUiState,
    tuning: Phase3TuningConfig,
    isMockMode: Boolean,
    isDbFrozen: Boolean,
    onToggleSelect: (String) -> Unit,
    onSelectAll: () -> Unit,
    onClearAll: () -> Unit,
    onApplySelected: () -> Unit,
    onSimulateMockMovers: () -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val studio = LocalStudioColors.current
    BackHandler(enabled = !state.isApplying, onBack = onBack)

    val selectedCount = state.selectedSuggestions.size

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
                        enabled = !state.isApplying,
                        modifier = Modifier.testTag("tier_sync_back_button"),
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                            contentDescription = "Back to Leaderboard",
                        )
                    }
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "One-Click Tier Sync",
                            style = MaterialTheme.typography.titleLarge,
                            color = MaterialTheme.colorScheme.onBackground,
                        )
                        Text(
                            text = "Tier Change Buffer (±${tuning.hysteresisBufferElo.roundToInt()} Elo) · ≥${tuning.minMatchesForTierMove} comparisons",
                            style = MonoTabularStyle.copy(fontSize = MaterialTheme.typography.labelSmall.fontSize),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }

            // Live Batch Progress
            if (state.isApplying && state.progress != null) {
                item(key = "batch_progress") {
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
                            text = "Syncing ${prog.completedCount}/${prog.totalCount} · ${prog.currentTrackTitle}",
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

            // Error Banner
            if (!state.errorMessage.isNullOrBlank()) {
                item(key = "sync_error") {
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
                                contentDescription = "Tier sync error",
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

            // Last Batch Result Summary
            if (state.lastResult != null) {
                item(key = "sync_result") {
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
                                contentDescription = "Sync result",
                                tint = if (isWarning) studio.amber else studio.emerald,
                                modifier = Modifier.size(18.dp),
                            )
                            Text(
                                text = buildString {
                                    append("Applied ${res.appliedCount} tier move(s)")
                                    if (res.usedMockData) append(" · Mock (0 API calls)")
                                },
                                style = MaterialTheme.typography.titleSmall,
                                color = if (isWarning) studio.amber else studio.emerald,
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

            if (state.suggestions.isEmpty()) {
                item(key = "empty_queue") {
                    StudioCard(contentPadding = 20.dp) {
                        Icon(
                            imageVector = Icons.Outlined.SyncAlt,
                            contentDescription = null,
                            tint = studio.emerald,
                            modifier = Modifier.size(32.dp),
                        )
                        Spacer(modifier = Modifier.height(10.dp))
                        Text(
                            text = "All Tracks Within Their Tier Boundaries",
                            style = MaterialTheme.typography.titleMedium,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        Spacer(modifier = Modifier.height(6.dp))
                        Text(
                            text = "Tracks appear here once their pure Elo passes a tier cutoff " +
                                "(T1 ${tuning.tier1Boundary.roundToInt()} · T2 ${tuning.tier2Boundary.roundToInt()} · T3 ${tuning.tier3Boundary.roundToInt()}) " +
                                "plus the ±${tuning.hysteresisBufferElo.roundToInt()} Elo Tier Change Buffer (to prevent flip-flopping) " +
                                "with at least ${tuning.minMatchesForTierMove} comparisons.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        if (isMockMode && !isDbFrozen) {
                            Spacer(modifier = Modifier.height(14.dp))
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
                // Batch Action Controls
                item(key = "batch_controls") {
                    StudioCard(contentPadding = 14.dp) {
                        val promoCount = state.suggestions.count { it.direction == TierSyncDirection.PROMOTE }
                        val demoCount = state.suggestions.count { it.direction == TierSyncDirection.DEMOTE }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = "$promoCount Promote · $demoCount Demote",
                                style = MonoTabularStyle.copy(
                                    fontSize = MaterialTheme.typography.labelMedium.fontSize,
                                    fontWeight = FontWeight.SemiBold,
                                ),
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                TextButton(
                                    onClick = onSelectAll,
                                    enabled = !state.isApplying,
                                    modifier = Modifier.testTag("tier_sync_select_all"),
                                ) {
                                    Text("Select All", style = MaterialTheme.typography.labelMedium)
                                }
                                TextButton(
                                    onClick = onClearAll,
                                    enabled = !state.isApplying,
                                    modifier = Modifier.testTag("tier_sync_clear_all"),
                                ) {
                                    Text("Clear", style = MaterialTheme.typography.labelMedium)
                                }
                            }
                        }
                        Spacer(modifier = Modifier.height(8.dp))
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
                                text = if (isDbFrozen) {
                                    "Unlock DB in Settings to Sync"
                                } else {
                                    "Apply Selected Moves ($selectedCount)"
                                },
                                style = MaterialTheme.typography.labelLarge,
                            )
                        }
                        Spacer(modifier = Modifier.height(6.dp))
                        Text(
                            text = "Updates Tier playlists, affected Cumulative 1–2 / 1–3 playlists, and local Room DB atomically.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }

                items(
                    items = state.suggestions,
                    key = { it.track.trackId },
                ) { item ->
                    val checked = !item.isLocalTrack && item.track.trackId !in state.deselectedTrackIds
                    TierSyncSuggestionCard(
                        item = item,
                        checked = checked,
                        enabled = !state.isApplying && !item.isLocalTrack,
                        onToggle = { onToggleSelect(item.track.trackId) },
                    )
                }
            }

            item(key = "bottom_spacer") {
                Spacer(modifier = Modifier.height(24.dp))
            }
        }
    }
}

@Composable
private fun TierSyncSuggestionCard(
    item: TierSyncSuggestion,
    checked: Boolean,
    enabled: Boolean,
    onToggle: () -> Unit,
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
            horizontalArrangement = Arrangement.spacedBy(8.dp),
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
                size = 40.dp,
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
                val signedMargin = if (isPromote) "+${item.marginPastBoundaryElo.roundToInt()}" else "−${item.marginPastBoundaryElo.roundToInt()}"
                Text(
                    text = if (item.isLocalTrack) {
                        "Local file — move manually in Spotify"
                    } else {
                        "Elo ${formatElo(track.elo)} ($signedMargin past ${item.boundaryElo.roundToInt()}) · ${track.matchCount}m · RD ${track.ratingDeviation.roundToInt()}"
                    },
                    style = MonoTabularStyle.copy(fontSize = MaterialTheme.typography.labelSmall.fontSize),
                    color = studio.muted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}
