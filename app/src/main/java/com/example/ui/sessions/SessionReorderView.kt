package com.example.ui.sessions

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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.rounded.ArrowDownward
import androidx.compose.material.icons.rounded.ArrowUpward
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Done
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.ui.components.AlbumArtworkThumbnail
import com.example.ui.components.StudioCard
import com.example.ui.components.formatElo
import com.example.ui.components.formatSignedDelta
import com.example.ui.theme.LocalStudioColors
import com.example.ui.theme.MonoTabularStyle
import kotlin.math.roundToInt

/**
 * Optional Phase 2 Drag-and-Drop / Ordered List Ranker for compact 3-7 track listening sessions.
 * Uses accessible 48dp Up/Down reorder buttons and submits balanced 1/(n-1) pairwise Elo updates.
 */
@Composable
fun SessionReorderView(
    arena: ArenaState,
    onMoveTrack: (fromIndex: Int, toIndex: Int) -> Unit,
    onSubmit: () -> Unit,
    onExit: () -> Unit,
    onViewRankings: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val studio = LocalStudioColors.current
    BackHandler(onBack = onExit)

    Box(
        modifier = modifier
            .fillMaxSize()
            .testTag("session_reorder_screen"),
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
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Order Session Tracks",
                            style = MaterialTheme.typography.titleLarge,
                            color = MaterialTheme.colorScheme.onBackground,
                        )
                        Text(
                            text = "Rank #1 (best) to #${arena.reorderTracks.size} · converts to balanced pairwise Elo",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    IconButton(
                        onClick = onExit,
                        modifier = Modifier.testTag("reorder_close_button"),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Close,
                            contentDescription = "Exit session ordering",
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }

            val summary = arena.completionSummary
            if (summary != null) {
                item(key = "summary") {
                    StudioCard(
                        borderColor = studio.emerald.copy(alpha = 0.45f),
                        contentPadding = 20.dp,
                    ) {
                        Column(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.CheckCircle,
                                contentDescription = null,
                                tint = studio.emerald,
                                modifier = Modifier.size(40.dp),
                            )
                            Spacer(modifier = Modifier.height(10.dp))
                            Text(
                                text = summary.modeLabel,
                                style = MaterialTheme.typography.titleLarge,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                            Spacer(modifier = Modifier.height(6.dp))
                            Text(
                                text = "${summary.comparisonsDone} balanced pairwise updates applied",
                                style = MonoTabularStyle.copy(fontSize = MaterialTheme.typography.bodySmall.fontSize),
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            if (!summary.topMoverTitle.isNullOrBlank() && summary.topMoverDelta != null) {
                                Spacer(modifier = Modifier.height(6.dp))
                                Text(
                                    text = "Top mover: ${summary.topMoverTitle} (${formatSignedDelta(summary.topMoverDelta)} Elo)",
                                    style = MonoTabularStyle.copy(fontSize = MaterialTheme.typography.bodySmall.fontSize),
                                    color = studio.emerald,
                                    textAlign = TextAlign.Center,
                                )
                            }
                            Spacer(modifier = Modifier.height(16.dp))
                            Button(
                                onClick = onViewRankings,
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = studio.emerald,
                                    contentColor = MaterialTheme.colorScheme.onPrimary,
                                ),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(48.dp)
                                    .testTag("reorder_done_view_rankings_button"),
                            ) {
                                Text("View Updated Rankings", style = MaterialTheme.typography.labelLarge)
                            }
                            Spacer(modifier = Modifier.height(8.dp))
                            OutlinedButton(
                                onClick = onExit,
                                border = BorderStroke(1.dp, studio.borderStrong),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(48.dp)
                                    .testTag("reorder_done_back_button"),
                            ) {
                                Text("Back to Sessions", style = MaterialTheme.typography.labelLarge)
                            }
                        }
                    }
                }
            } else {
                itemsIndexed(
                    items = arena.reorderTracks,
                    key = { _, item -> item.trackId },
                ) { index, track ->
                    StudioCard(contentPadding = 10.dp) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(
                                text = "#${index + 1}",
                                style = MonoTabularStyle.copy(
                                    fontSize = MaterialTheme.typography.titleSmall.fontSize,
                                    fontWeight = FontWeight.Bold,
                                ),
                                color = if (index == 0) studio.emerald else MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.width(30.dp),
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
                                    text = "${track.artist} · T${track.currentTier} · ${formatElo(track.elo)} · RD ${track.ratingDeviation.roundToInt()}",
                                    style = MonoTabularStyle.copy(fontSize = MaterialTheme.typography.labelSmall.fontSize),
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            IconButton(
                                onClick = { onMoveTrack(index, index - 1) },
                                enabled = index > 0,
                                modifier = Modifier.testTag("reorder_up_${track.trackId}"),
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.ArrowUpward,
                                    contentDescription = "Move ${track.title} up",
                                    tint = if (index > 0) studio.emerald else studio.muted,
                                )
                            }
                            IconButton(
                                onClick = { onMoveTrack(index, index + 1) },
                                enabled = index < arena.reorderTracks.lastIndex,
                                modifier = Modifier.testTag("reorder_down_${track.trackId}"),
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.ArrowDownward,
                                    contentDescription = "Move ${track.title} down",
                                    tint = if (index < arena.reorderTracks.lastIndex) {
                                        MaterialTheme.colorScheme.onSurface
                                    } else {
                                        studio.muted
                                    },
                                )
                            }
                        }
                    }
                }

                item(key = "submit_bar") {
                    Spacer(modifier = Modifier.height(6.dp))
                    Button(
                        onClick = onSubmit,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = studio.emerald,
                            contentColor = MaterialTheme.colorScheme.onPrimary,
                        ),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(48.dp)
                            .testTag("reorder_submit_button"),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Done,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Apply Session Ranking", style = MaterialTheme.typography.labelLarge)
                    }
                }
            }

            item(key = "bottom_spacer") {
                Spacer(modifier = Modifier.height(24.dp))
            }
        }
    }
}
