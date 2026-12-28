package com.example.ui.sessions

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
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
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Undo
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Done
import androidx.compose.material.icons.rounded.DragIndicator
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import com.example.data.db.TrackEloEntity
import com.example.ui.components.AlbumArtworkThumbnail
import com.example.ui.components.StudioCard
import com.example.ui.components.formatElo
import com.example.ui.components.formatSignedDelta
import com.example.ui.rankings.FloatingDragOverlay
import com.example.ui.rankings.leaderboardDragGestureHost
import com.example.ui.rankings.rememberLeaderboardDragController
import com.example.ui.theme.LocalStudioColors
import com.example.ui.theme.MonoTabularStyle
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Shared drag-to-reorder screen for listening sessions:
 * - Post-card optional finalization (any session >= 2 tracks): draft reorder starting sorted by
 *   Pure Elo; commits crossed-pair updates with cycle-resolving 0.5x flips and zero double-counting.
 * - Standalone compact 3-7 track session ordering: converts full list into balanced 1/(n-1) Elo.
 *
 * Reuses [rememberLeaderboardDragController] and mirrors the Leaderboard edit-mode card geometry,
 * drag handle affordance, spring lift, haptics, and velocity-scaled edge auto-scrolling.
 */
@Composable
fun SessionReorderView(
    arena: ArenaState,
    onCommitDragMove: (snapshot: List<TrackEloEntity>, fromIndex: Int, toIndex: Int) -> Unit,
    onResetToElo: () -> Unit,
    onSubmit: () -> Unit,
    onUndoReorder: () -> Unit,
    onExit: () -> Unit,
    onViewRankings: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val studio = LocalStudioColors.current
    val density = LocalDensity.current
    val listState = rememberLazyListState()
    var showDiscardDialog by remember { mutableStateOf(false) }

    val stats = arena.reorderDraftStats
    val isPostCard = arena.isPostCardFinalize
    val hasUnsavedDraftChanges = isPostCard && arena.completionSummary == null && stats.hasChanges

    val handleBack: () -> Unit = {
        if (hasUnsavedDraftChanges) {
            showDiscardDialog = true
        } else {
            onExit()
        }
    }

    BackHandler(onBack = handleBack)

    val dragController = rememberLeaderboardDragController<TrackEloEntity>(
        lazyListState = listState,
        keyOf = { it.trackId },
        onCommit = onCommitDragMove,
    )

    val haptic = LocalHapticFeedback.current
    val latestReorderTracks by rememberUpdatedState(arena.reorderTracks)
    val edgeZonePx = remember(density) { with(density) { 96.dp.toPx() } }
    val handleMaxXPx = remember(density) { with(density) { 72.dp.toPx() } }
    LaunchedEffect(dragController.draggingKey) {
        if (dragController.draggingKey == null) return@LaunchedEffect
        var lastFrameNanos = withFrameNanos { it }
        while (dragController.isDragging) {
            val frameNanos = withFrameNanos { it }
            val dtFactor = ((frameNanos - lastFrameNanos) / 16_666_667f).coerceIn(0.25f, 3f)
            lastFrameNanos = frameNanos
            dragController.performAutoScrollStep(edgeZonePx, dtFactor)
        }
    }

    val displayTracks = dragController.activeRows(arena.reorderTracks)

    if (showDiscardDialog) {
        AlertDialog(
            onDismissRequest = { showDiscardDialog = false },
            containerColor = studio.surfaceElevated,
            title = {
                Text(
                    text = "Discard draft order?",
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                )
            },
            text = {
                Text(
                    text = "You have ${stats.crossedPairsCount} unsaved ${if (stats.crossedPairsCount == 1) "swap" else "swaps"}. Leaving now keeps the ratings from your card votes unchanged.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showDiscardDialog = false
                        onExit()
                    },
                    modifier = Modifier.testTag("reorder_discard_confirm_button"),
                ) {
                    Text("Discard", color = studio.amber)
                }
            },
            dismissButton = {
                TextButton(onClick = { showDiscardDialog = false }) {
                    Text("Keep Editing")
                }
            },
        )
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .testTag("session_reorder_screen"),
        contentAlignment = Alignment.TopCenter,
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .widthIn(max = 720.dp),
        ) {
            // Header
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 16.dp, end = 8.dp, top = 12.dp, bottom = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = if (isPostCard) "Order Session List" else "Order Session Tracks",
                        style = MaterialTheme.typography.titleLarge,
                        color = MaterialTheme.colorScheme.onBackground,
                    )
                    val anchorCount = arena.reorderAnchorTrackIds.size
                    val sessionSongCount = (arena.reorderTracks.size - anchorCount).coerceAtLeast(0)
                    val orderSourcePhrase = when (arena.reorderOrderSource) {
                        com.example.domain.SessionOrderSource.SAVED_ORDER -> "starts in this session's saved order"
                        com.example.domain.SessionOrderSource.SESSION_VOTES -> "starts in this session's card ranking"
                        com.example.domain.SessionOrderSource.CURRENT_ELO -> "starts sorted by Pure Elo"
                    }
                    Text(
                        text = if (isPostCard) {
                            if (anchorCount > 0) {
                                "$orderSourcePhrase · $anchorCount read-only ${if (anchorCount == 1) "anchor" else "anchors"} pinned"
                            } else {
                                "Drag handles to refine · $orderSourcePhrase"
                            }
                        } else {
                            if (anchorCount > 0) {
                                "Rank $sessionSongCount session songs around $anchorCount locked ${if (anchorCount == 1) "anchor" else "anchors"}"
                            } else {
                                "Rank #1 (best) to #${arena.reorderTracks.size} · converts to balanced pairwise Elo"
                            }
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                IconButton(
                    onClick = handleBack,
                    modifier = Modifier.testTag("reorder_close_button"),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Close,
                        contentDescription = "Exit session ordering",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            val summary = arena.completionSummary
            if (summary != null) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(horizontal = 16.dp, vertical = 10.dp),
                ) {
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
                                textAlign = TextAlign.Center,
                            )
                            Spacer(modifier = Modifier.height(6.dp))
                            Text(
                                text = if (summary.comparisonsDone == 0) {
                                    "0 rating updates applied"
                                } else {
                                    "${summary.comparisonsDone} pairwise ${if (summary.comparisonsDone == 1) "update" else "updates"} applied"
                                },
                                style = MonoTabularStyle.copy(fontSize = MaterialTheme.typography.bodySmall.fontSize),
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            if (!summary.detailNote.isNullOrBlank()) {
                                Spacer(modifier = Modifier.height(4.dp))
                                Text(
                                    text = summary.detailNote,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = studio.sky,
                                    textAlign = TextAlign.Center,
                                )
                            }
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
                                Text("View Leaderboard", style = MaterialTheme.typography.labelLarge)
                            }
                            Spacer(modifier = Modifier.height(8.dp))
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                OutlinedButton(
                                    onClick = onExit,
                                    border = BorderStroke(1.dp, studio.borderStrong),
                                    modifier = Modifier
                                        .weight(1f)
                                        .height(48.dp)
                                        .testTag("reorder_done_back_button"),
                                ) {
                                    Text("Back to Rank", style = MaterialTheme.typography.labelLarge)
                                }
                                if (arena.canUndoReorder) {
                                    OutlinedButton(
                                        onClick = onUndoReorder,
                                        border = BorderStroke(1.dp, studio.amber.copy(alpha = 0.55f)),
                                        colors = ButtonDefaults.outlinedButtonColors(contentColor = studio.amber),
                                        modifier = Modifier
                                            .height(48.dp)
                                            .testTag("reorder_undo_button"),
                                    ) {
                                        Icon(
                                            imageVector = Icons.AutoMirrored.Rounded.Undo,
                                            contentDescription = null,
                                            modifier = Modifier.size(16.dp),
                                        )
                                        Spacer(modifier = Modifier.width(6.dp))
                                        Text("Undo Order", style = MaterialTheme.typography.labelLarge)
                                    }
                                }
                            }
                        }
                    }
                }
            } else {
                // Live Draft Stats Strip
                Surface(
                    color = MaterialTheme.colorScheme.surface,
                    border = BorderStroke(1.dp, studio.border),
                    shape = MaterialTheme.shapes.small,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 4.dp),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            val anchorCount = arena.reorderAnchorTrackIds.size
                            val sessionSongCount = (displayTracks.size - anchorCount).coerceAtLeast(0)
                            val summaryText = buildString {
                                append("$sessionSongCount ${if (sessionSongCount == 1) "song" else "songs"}")
                                if (anchorCount > 0) {
                                    append(" + $anchorCount ${if (anchorCount == 1) "anchor" else "anchors"}")
                                }
                                if (isPostCard) {
                                    if (!stats.hasChanges) {
                                        append(" · 0 swaps")
                                    } else {
                                        append(" · ${stats.crossedPairsCount} ${if (stats.crossedPairsCount == 1) "swap" else "swaps"}")
                                        if (stats.reversedCardFlipsCount > 0) {
                                            append(" · ${stats.reversedCardFlipsCount} card ${if (stats.reversedCardFlipsCount == 1) "flip" else "flips"}")
                                        }
                                    }
                                }
                            }
                            Text(
                                text = summaryText,
                                style = MonoTabularStyle.copy(
                                    fontSize = MaterialTheme.typography.labelMedium.fontSize,
                                    fontWeight = FontWeight.SemiBold,
                                ),
                                color = when {
                                    stats.reversedCardFlipsCount > 0 -> studio.amber
                                    stats.hasChanges -> studio.emerald
                                    anchorCount > 0 -> studio.sky
                                    else -> MaterialTheme.colorScheme.onSurfaceVariant
                                },
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            if (isPostCard && stats.hasChanges) {
                                val subParts = buildList {
                                    if (stats.freshSwapsCount > 0) add("${stats.freshSwapsCount} new")
                                    if (stats.reversedCardFlipsCount > 0) add("${stats.reversedCardFlipsCount} flipped (0.5×)")
                                    if (stats.tieBrokenCount > 0) add("${stats.tieBrokenCount} tie-break (0.5×)")
                                    if (stats.agreedSkippedCount > 0) add("${stats.agreedSkippedCount} agreed skipped")
                                }
                                if (subParts.isNotEmpty()) {
                                    Text(
                                        text = subParts.joinToString(" · "),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = studio.muted,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            } else if (anchorCount > 0) {
                                Text(
                                    text = "Anchors stay Elo-locked & don't count as matches",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = studio.muted,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                        AnimatedVisibility(
                            visible = stats.hasChanges,
                            enter = fadeIn(),
                            exit = fadeOut(),
                        ) {
                            TextButton(
                                onClick = onResetToElo,
                                modifier = Modifier.testTag("reorder_reset_button"),
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Refresh,
                                    contentDescription = null,
                                    tint = studio.sky,
                                    modifier = Modifier.size(16.dp),
                                )
                                Spacer(modifier = Modifier.width(4.dp))
                                Text(
                                    text = "Reset",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = studio.sky,
                                )
                            }
                        }
                    }
                }

                Spacer(modifier = Modifier.height(4.dp))

                // Draggable Track List (gesture hosted on parent Box so scrolling off-screen never drops cards)
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .background(MaterialTheme.colorScheme.background)
                        .clipToBounds()
                        .leaderboardDragGestureHost(
                            enabled = arena.reorderTracks.size >= 2,
                            dragController = dragController,
                            sourceRowsProvider = { latestReorderTracks },
                            keyOf = { it.trackId },
                            handleMaxXPx = handleMaxXPx,
                            edgeZonePx = edgeZonePx,
                            onDragHaptic = { haptic.performHapticFeedback(HapticFeedbackType.LongPress) },
                        ),
                ) {
                    LazyColumn(
                        state = listState,
                        modifier = Modifier
                            .fillMaxSize()
                            .background(MaterialTheme.colorScheme.background)
                            .clipToBounds()
                            .testTag("session_reorder_list"),
                        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 6.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        itemsIndexed(
                            items = displayTracks,
                            key = { _, item -> item.trackId },
                            contentType = { _, _ -> "session_reorder_row" },
                        ) { index, track ->
                            val isDragging = dragController.draggingKey == track.trackId
                            val posDelta = stats.positionDeltaByTrackId[track.trackId] ?: 0
                            val isAnchor = track.trackId in arena.reorderAnchorTrackIds
                            val isFlipped = isPostCard && !isAnchor && track.trackId in stats.flippedTrackIds

                            DraggableSessionTrackCard(
                                rank = index + 1,
                                track = track,
                                positionDelta = posDelta,
                                isFlipped = isFlipped,
                                isAnchor = isAnchor,
                                isDragging = false,
                                isHiddenPlaceholder = isDragging,
                                modifier = if (dragController.isDragging && !isDragging) Modifier.animateItem() else Modifier,
                            )
                        }
                    }

                    FloatingDragOverlay(
                        dragController = dragController,
                        modifier = Modifier.padding(horizontal = 16.dp),
                    ) { activeTrack, displayIndex ->
                        val posDelta = stats.positionDeltaByTrackId[activeTrack.trackId] ?: 0
                        val isAnchor = activeTrack.trackId in arena.reorderAnchorTrackIds
                        val isFlipped = isPostCard && !isAnchor && activeTrack.trackId in stats.flippedTrackIds
                        DraggableSessionTrackCard(
                            rank = displayIndex + 1,
                            track = activeTrack,
                            positionDelta = posDelta,
                            isFlipped = isFlipped,
                            isAnchor = isAnchor,
                            isDragging = true,
                        )
                    }
                }

                // Sticky Inset-Aware Bottom Action Bar
                Surface(
                    color = MaterialTheme.colorScheme.background,
                    tonalElevation = 2.dp,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .navigationBarsPadding(),
                    ) {
                        HorizontalDivider(color = studio.border)
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp, vertical = 12.dp),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            OutlinedButton(
                                onClick = handleBack,
                                border = BorderStroke(1.dp, studio.borderStrong),
                                modifier = Modifier
                                    .height(48.dp)
                                    .testTag("reorder_skip_button"),
                            ) {
                                Text(
                                    text = if (isPostCard) "Skip" else "Cancel",
                                    style = MaterialTheme.typography.labelLarge,
                                )
                            }
                            Button(
                                onClick = onSubmit,
                                enabled = !isPostCard || stats.hasChanges,
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = studio.emerald,
                                    contentColor = MaterialTheme.colorScheme.onPrimary,
                                ),
                                modifier = Modifier
                                    .weight(1f)
                                    .height(48.dp)
                                    .testTag("reorder_submit_button"),
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Done,
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp),
                                )
                                Spacer(modifier = Modifier.width(6.dp))
                                Text(
                                    text = if (isPostCard) {
                                        if (stats.hasChanges) "Apply Order" else "No Changes Yet"
                                    } else {
                                        "Apply Session Ranking"
                                    },
                                    style = MaterialTheme.typography.labelLarge,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun DraggableSessionTrackCard(
    rank: Int,
    track: TrackEloEntity,
    positionDelta: Int,
    isFlipped: Boolean,
    isAnchor: Boolean = false,
    isDragging: Boolean,
    isHiddenPlaceholder: Boolean = false,
    modifier: Modifier = Modifier,
) {
    val studio = LocalStudioColors.current

    val borderColor by animateColorAsState(
        targetValue = when {
            isDragging -> if (isAnchor) studio.sky else studio.emerald
            isAnchor -> studio.sky.copy(alpha = 0.55f)
            isFlipped -> studio.amber.copy(alpha = 0.65f)
            positionDelta != 0 -> studio.emerald.copy(alpha = 0.45f)
            else -> studio.borderStrong
        },
        label = "session_drag_border",
    )
    val containerColor by animateColorAsState(
        targetValue = when {
            isDragging -> studio.surfaceElevated
            isAnchor -> studio.skyContainer.copy(alpha = 0.22f)
            else -> MaterialTheme.colorScheme.surface
        },
        label = "session_drag_bg",
    )

    StudioCard(
        containerColor = containerColor,
        borderColor = borderColor,
        contentPadding = 0.dp,
        modifier = modifier
            .then(
                if (isHiddenPlaceholder) {
                    Modifier.graphicsLayer { alpha = 0f }
                } else {
                    Modifier
                },
            )
            .testTag("session_reorder_row_${track.trackId}"),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 2.dp, end = 12.dp, top = 8.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            // 48dp Drag Handle visual target (touch handled by parent Box gesture host)
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .size(48.dp)
                    .testTag("session_drag_handle_${track.trackId}"),
            ) {
                Icon(
                    imageVector = Icons.Rounded.DragIndicator,
                    contentDescription = "Drag to reorder ${track.title}",
                    tint = when {
                        isDragging -> if (isAnchor) studio.sky else studio.emerald
                        isAnchor -> studio.sky
                        else -> MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    modifier = Modifier.size(20.dp),
                )
            }

            Text(
                text = if (isAnchor) "REF" else "#$rank",
                style = MonoTabularStyle.copy(
                    fontSize = MaterialTheme.typography.labelMedium.fontSize,
                    fontWeight = FontWeight.Bold,
                ),
                color = when {
                    isAnchor -> studio.sky
                    rank == 1 || isDragging -> studio.emerald
                    else -> MaterialTheme.colorScheme.onSurfaceVariant
                },
                textAlign = TextAlign.Start,
                maxLines = 1,
                modifier = Modifier.widthIn(min = 32.dp),
            )

            Spacer(modifier = Modifier.width(6.dp))

            AlbumArtworkThumbnail(
                imageUrl = track.albumArtUrl,
                contentDescription = "${track.title} artwork",
                size = 40.dp,
            )

            Spacer(modifier = Modifier.width(10.dp))

            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = track.title,
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = track.artist,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    if (isAnchor) {
                        Surface(
                            color = studio.skyContainer,
                            border = BorderStroke(1.dp, studio.sky.copy(alpha = 0.45f)),
                            shape = MaterialTheme.shapes.extraSmall,
                            modifier = Modifier.testTag("session_anchor_badge_${track.trackId}"),
                        ) {
                            Text(
                                text = "Anchor",
                                style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                                color = studio.sky,
                                modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp),
                            )
                        }
                    } else if (isFlipped) {
                        Surface(
                            color = studio.amberContainer,
                            border = BorderStroke(1.dp, studio.amber.copy(alpha = 0.4f)),
                            shape = MaterialTheme.shapes.extraSmall,
                        ) {
                            Text(
                                text = "Flipped",
                                style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                                color = studio.amber,
                                modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp),
                            )
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.width(8.dp))

            Column(horizontalAlignment = Alignment.End) {
                Text(
                    text = formatElo(track.elo),
                    style = MonoTabularStyle.copy(
                        fontSize = MaterialTheme.typography.labelLarge.fontSize,
                        fontWeight = FontWeight.Bold,
                    ),
                    color = if (isAnchor) studio.sky else MaterialTheme.colorScheme.onSurface,
                )
                if (isAnchor) {
                    Text(
                        text = "Elo locked",
                        style = MonoTabularStyle.copy(fontSize = MaterialTheme.typography.labelSmall.fontSize),
                        color = studio.sky.copy(alpha = 0.85f),
                    )
                } else if (positionDelta != 0) {
                    val deltaColor = if (positionDelta > 0) studio.emerald else studio.sky
                    val arrow = if (positionDelta > 0) "↑" else "↓"
                    Text(
                        text = "$arrow${abs(positionDelta)}",
                        style = MonoTabularStyle.copy(
                            fontSize = MaterialTheme.typography.labelSmall.fontSize,
                            fontWeight = FontWeight.Bold,
                        ),
                        color = deltaColor,
                    )
                } else {
                    Text(
                        text = "T${track.currentTier} · ${track.ratingDeviation.roundToInt()}",
                        style = MonoTabularStyle.copy(fontSize = MaterialTheme.typography.labelSmall.fontSize),
                        color = studio.muted,
                    )
                }
            }
        }
    }
}
