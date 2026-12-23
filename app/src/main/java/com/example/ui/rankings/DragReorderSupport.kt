package com.example.ui.rankings

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Undo
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.LockOpen
import androidx.compose.material.icons.outlined.MyLocation
import androidx.compose.material.icons.rounded.DragIndicator
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import com.example.ui.components.AlbumArtworkThumbnail
import com.example.ui.components.StudioCard
import com.example.ui.components.formatElo
import com.example.ui.components.formatSignedDelta
import com.example.ui.theme.LocalStudioColors
import com.example.ui.theme.MonoTabularStyle
import kotlin.math.roundToInt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

@Stable
class LeaderboardDragController(
    val lazyListState: LazyListState,
    private val scope: CoroutineScope,
    private val onCommit: (snapshot: List<RankedTrackRow>, fromIndex: Int, toIndex: Int) -> Unit,
) {
    var draggingTrackId by mutableStateOf<String?>(null)
        private set

    var dragOffsetY by mutableFloatStateOf(0f)
        private set

    var autoScrollSpeedPx by mutableFloatStateOf(0f)
        private set

    private var initialSnapshot: List<RankedTrackRow> = emptyList()
    private var workingRows by mutableStateOf<List<RankedTrackRow>?>(null)
    private var startIndex by mutableIntStateOf(-1)
    private var currentIndex by mutableIntStateOf(-1)

    val isDragging: Boolean
        get() = draggingTrackId != null

    fun activeRows(sourceRows: List<RankedTrackRow>): List<RankedTrackRow> =
        if (draggingTrackId != null) workingRows ?: sourceRows else sourceRows

    fun startDrag(
        trackId: String,
        sourceRows: List<RankedTrackRow>,
    ) {
        val idx = sourceRows.indexOfFirst { it.entity.trackId == trackId }
        if (idx < 0 || sourceRows.size < 2) return
        initialSnapshot = sourceRows
        workingRows = sourceRows.toList()
        startIndex = idx
        currentIndex = idx
        dragOffsetY = 0f
        autoScrollSpeedPx = 0f
        draggingTrackId = trackId
    }

    fun onDragDelta(deltaY: Float, edgeZonePx: Float) {
        if (draggingTrackId == null) return
        dragOffsetY += deltaY
        checkSwapAndAutoScroll(edgeZonePx)
    }

    suspend fun performAutoScrollStep(edgeZonePx: Float): Boolean {
        val speed = autoScrollSpeedPx
        if (draggingTrackId == null || speed == 0f) return false
        val consumed = lazyListState.scrollBy(speed)
        if (consumed != 0f) {
            checkSwapAndAutoScroll(edgeZonePx)
            return true
        }
        return false
    }

    fun finishDrag() {
        val snap = initialSnapshot
        val from = startIndex
        val to = currentIndex
        resetInternal()
        if (from >= 0 && to >= 0 && from != to && snap.isNotEmpty()) {
            onCommit(snap, from, to)
        }
    }

    fun cancelDrag() {
        resetInternal()
    }

    private fun resetInternal() {
        draggingTrackId = null
        workingRows = null
        initialSnapshot = emptyList()
        startIndex = -1
        currentIndex = -1
        dragOffsetY = 0f
        autoScrollSpeedPx = 0f
    }

    private fun checkSwapAndAutoScroll(edgeZonePx: Float) {
        val activeId = draggingTrackId ?: return
        val rows = workingRows ?: return
        val idx = currentIndex
        if (idx !in rows.indices) return

        val layoutInfo = lazyListState.layoutInfo
        val visible = layoutInfo.visibleItemsInfo
        val draggedInfo = visible.firstOrNull { it.key == activeId } ?: return

        val draggedTop = draggedInfo.offset + dragOffsetY
        val draggedBottom = draggedTop + draggedInfo.size
        val draggedCenter = draggedTop + draggedInfo.size / 2f

        // Compute edge auto-scroll velocity when holding near top or bottom of viewport
        val viewportStart = layoutInfo.viewportStartOffset.toFloat()
        val viewportEnd = layoutInfo.viewportEndOffset.toFloat()
        autoScrollSpeedPx = when {
            draggedBottom > viewportEnd - edgeZonePx -> {
                val ratio = ((draggedBottom - (viewportEnd - edgeZonePx)) / edgeZonePx).coerceIn(0.15f, 1.4f)
                ratio * 24f
            }
            draggedTop < viewportStart + edgeZonePx -> {
                val ratio = (((viewportStart + edgeZonePx) - draggedTop) / edgeZonePx).coerceIn(0.15f, 1.4f)
                -ratio * 24f
            }
            else -> 0f
        }

        // Check downward swap
        if (dragOffsetY > 0f && idx < rows.lastIndex) {
            val nextKey = rows[idx + 1].entity.trackId
            val nextInfo = visible.firstOrNull { it.key == nextKey }
            if (nextInfo != null) {
                val nextCenter = nextInfo.offset + nextInfo.size / 2f
                if (draggedCenter > nextCenter) {
                    val deltaOffset = (nextInfo.offset - draggedInfo.offset).toFloat()
                    swapWorking(idx, idx + 1)
                    currentIndex = idx + 1
                    dragOffsetY -= deltaOffset
                    return
                }
            }
        }

        // Check upward swap
        if (dragOffsetY < 0f && idx > 0) {
            val prevKey = rows[idx - 1].entity.trackId
            val prevInfo = visible.firstOrNull { it.key == prevKey }
            if (prevInfo != null) {
                val prevCenter = prevInfo.offset + prevInfo.size / 2f
                if (draggedCenter < prevCenter) {
                    val deltaOffset = (draggedInfo.offset - prevInfo.offset).toFloat()
                    swapWorking(idx, idx - 1)
                    currentIndex = idx - 1
                    dragOffsetY += deltaOffset
                    return
                }
            }
        }
    }

    private fun swapWorking(from: Int, to: Int) {
        val list = workingRows?.toMutableList() ?: return
        if (from !in list.indices || to !in list.indices) return
        val firstVisibleIndex = lazyListState.firstVisibleItemIndex
        val firstVisibleOffset = lazyListState.firstVisibleItemScrollOffset
        val item = list.removeAt(from)
        list.add(to, item)
        workingRows = list
        if (from == 0 || to == 0) {
            scope.launch {
                lazyListState.scrollToItem(firstVisibleIndex, firstVisibleOffset)
            }
        }
    }
}

@Composable
fun rememberLeaderboardDragController(
    lazyListState: LazyListState,
    scope: CoroutineScope,
    onCommit: (snapshot: List<RankedTrackRow>, fromIndex: Int, toIndex: Int) -> Unit,
): LeaderboardDragController {
    return remember(lazyListState, scope) {
        LeaderboardDragController(
            lazyListState = lazyListState,
            scope = scope,
            onCommit = onCommit,
        )
    }
}

@Composable
fun LeaderboardEditModeBar(
    isEditMode: Boolean,
    isDbFrozen: Boolean,
    canUndo: Boolean,
    isFiltered: Boolean,
    onToggleEditMode: (Boolean) -> Unit,
    onUndo: () -> Unit,
) {
    val studio = LocalStudioColors.current

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            // Segmented View Only / Edit Order safety toggle (default View Only)
            Surface(
                color = MaterialTheme.colorScheme.surface,
                shape = MaterialTheme.shapes.medium,
                border = BorderStroke(
                    1.dp,
                    if (isEditMode) studio.emerald.copy(alpha = 0.6f) else studio.borderStrong,
                ),
                modifier = Modifier.weight(1f),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(3.dp),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Surface(
                        onClick = { onToggleEditMode(false) },
                        color = if (!isEditMode) studio.surfaceElevated else MaterialTheme.colorScheme.surface,
                        shape = MaterialTheme.shapes.small,
                        modifier = Modifier
                            .weight(1f)
                            .height(48.dp)
                            .testTag("leaderboard_view_only_toggle"),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.Center,
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.Lock,
                                contentDescription = "View only mode",
                                tint = if (!isEditMode) MaterialTheme.colorScheme.onSurface else studio.muted,
                                modifier = Modifier.size(16.dp),
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(
                                text = "View Only",
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = if (!isEditMode) FontWeight.SemiBold else FontWeight.Normal,
                                color = if (!isEditMode) MaterialTheme.colorScheme.onSurface else studio.muted,
                                maxLines = 1,
                            )
                        }
                    }

                    Surface(
                        onClick = { onToggleEditMode(true) },
                        enabled = !isDbFrozen,
                        color = if (isEditMode) studio.emeraldContainer else MaterialTheme.colorScheme.surface,
                        shape = MaterialTheme.shapes.small,
                        modifier = Modifier
                            .weight(1f)
                            .height(48.dp)
                            .testTag("leaderboard_edit_order_toggle"),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.Center,
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.LockOpen,
                                contentDescription = "Edit order mode",
                                tint = when {
                                    isDbFrozen -> studio.muted.copy(alpha = 0.5f)
                                    isEditMode -> studio.emerald
                                    else -> MaterialTheme.colorScheme.onSurfaceVariant
                                },
                                modifier = Modifier.size(16.dp),
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(
                                text = "Edit Order",
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = if (isEditMode) FontWeight.SemiBold else FontWeight.Normal,
                                color = when {
                                    isDbFrozen -> studio.muted.copy(alpha = 0.5f)
                                    isEditMode -> studio.emerald
                                    else -> MaterialTheme.colorScheme.onSurfaceVariant
                                },
                                maxLines = 1,
                            )
                        }
                    }
                }
            }

            if (canUndo) {
                OutlinedButton(
                    onClick = onUndo,
                    border = BorderStroke(1.dp, studio.amber.copy(alpha = 0.55f)),
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = studio.amber),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                    modifier = Modifier
                        .height(48.dp)
                        .testTag("leaderboard_undo_drag_button"),
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Rounded.Undo,
                        contentDescription = "Undo last rank move",
                        modifier = Modifier.size(16.dp),
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    Text("Undo", style = MaterialTheme.typography.labelMedium)
                }
            }
        }

        AnimatedVisibility(
            visible = isEditMode,
            enter = fadeIn() + expandVertically(),
            exit = fadeOut() + shrinkVertically(),
        ) {
            Surface(
                color = studio.emeraldContainer.copy(alpha = 0.65f),
                shape = MaterialTheme.shapes.small,
                border = BorderStroke(1.dp, studio.emerald.copy(alpha = 0.35f)),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    text = if (isFiltered) {
                        "Edit Order active · Drag handles to rank within filtered matches, or tap Locate to jump into the full Leaderboard."
                    } else {
                        "Edit Order active · Drag handles to place a track between neighbors (midpoint + soft nudge to passed tracks)."
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = studio.emerald,
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                )
            }
        }
    }
}

@Composable
fun DraggableRankingTrackRow(
    row: RankedTrackRow,
    sortMode: RankingsSortMode,
    isEditMode: Boolean,
    showLocateAction: Boolean,
    isDragging: Boolean,
    dragOffsetY: Float,
    isHighlighted: Boolean,
    recentDragDelta: Double?,
    onLocateClick: () -> Unit,
    onDragStart: () -> Unit,
    onDragDelta: (Float) -> Unit,
    onDragEnd: () -> Unit,
    onDragCancel: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val studio = LocalStudioColors.current
    val haptic = LocalHapticFeedback.current
    val entity = row.entity
    val breakdown = row.scoreBreakdown
    val deltaRounded = entity.modifierDelta.roundToInt()
    val dynamicDeltaRounded = breakdown.netDynamicDelta.roundToInt()
    val showEffective = sortMode == RankingsSortMode.EFFECTIVE_SCORE

    val scale by animateFloatAsState(
        targetValue = if (isDragging) 1.02f else 1f,
        animationSpec = spring(stiffness = Spring.StiffnessMediumLow),
        label = "drag_row_scale",
    )
    val borderColor by animateColorAsState(
        targetValue = when {
            isDragging -> studio.emerald
            isHighlighted -> studio.emerald.copy(alpha = 0.85f)
            else -> studio.border
        },
        label = "drag_row_border",
    )
    val containerColor by animateColorAsState(
        targetValue = when {
            isDragging -> studio.surfaceElevated
            isHighlighted -> studio.emeraldContainer.copy(alpha = 0.55f)
            else -> MaterialTheme.colorScheme.surface
        },
        label = "drag_row_bg",
    )

    StudioCard(
        containerColor = containerColor,
        borderColor = borderColor,
        contentPadding = 10.dp,
        modifier = modifier
            .zIndex(if (isDragging) 12f else 0f)
            .graphicsLayer {
                translationY = if (isDragging) dragOffsetY else 0f
                scaleX = scale
                scaleY = scale
                shadowElevation = if (isDragging) 18f else 0f
            }
            .testTag("ranking_track_row_${entity.trackId}"),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (isEditMode) {
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .size(48.dp)
                        .pointerInput(entity.trackId, isEditMode) {
                            detectDragGestures(
                                onDragStart = {
                                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                    onDragStart()
                                },
                                onDrag = { change, dragAmount ->
                                    change.consume()
                                    onDragDelta(dragAmount.y)
                                },
                                onDragEnd = { onDragEnd() },
                                onDragCancel = { onDragCancel() },
                            )
                        }
                        .testTag("drag_handle_${entity.trackId}"),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.DragIndicator,
                        contentDescription = "Drag to reorder ${entity.title}",
                        tint = if (isDragging) studio.emerald else MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(22.dp),
                    )
                }
            }

            Text(
                text = "#${row.globalRank}",
                style = MonoTabularStyle.copy(
                    fontSize = MaterialTheme.typography.labelMedium.fontSize,
                    fontWeight = FontWeight.SemiBold,
                ),
                color = if (row.globalRank <= 10 || isDragging) studio.emerald else MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.End,
                maxLines = 1,
                modifier = Modifier.widthIn(min = if (isEditMode) 42.dp else 52.dp),
            )

            AlbumArtworkThumbnail(
                imageUrl = entity.albumArtUrl,
                contentDescription = "${entity.title} artwork",
                size = 40.dp,
            )

            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = entity.title,
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = entity.artist,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(modifier = Modifier.height(2.dp))
                val playsText = when {
                    showEffective && breakdown.isOverplayed ->
                        "${breakdown.recentPlays} recent · shielded"
                    showEffective && breakdown.recentPlays > 0 ->
                        "${breakdown.recentPlays} recent · ${entity.playCount} total"
                    else ->
                        "${entity.playCount} plays"
                }
                Text(
                    text = "Tier ${entity.currentTier} · RD ${entity.ratingDeviation.roundToInt()} · ${entity.matchCount}m · $playsText",
                    style = MonoTabularStyle.copy(fontSize = MaterialTheme.typography.labelSmall.fontSize),
                    color = studio.muted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            if (showLocateAction) {
                IconButton(
                    onClick = onLocateClick,
                    modifier = Modifier.testTag("locate_track_${entity.trackId}"),
                ) {
                    Icon(
                        imageVector = Icons.Outlined.MyLocation,
                        contentDescription = "Locate ${entity.title} in full leaderboard",
                        tint = studio.sky,
                        modifier = Modifier.size(20.dp),
                    )
                }
            }

            Column(horizontalAlignment = Alignment.End) {
                Text(
                    text = formatElo(if (showEffective) breakdown.effectiveScore else entity.elo),
                    style = MonoTabularStyle.copy(
                        fontSize = MaterialTheme.typography.titleMedium.fontSize,
                        fontWeight = FontWeight.Bold,
                    ),
                    color = when {
                        isDragging -> studio.emerald
                        showEffective -> studio.sky
                        else -> MaterialTheme.colorScheme.onSurface
                    },
                )
                if (recentDragDelta != null) {
                    val dragDeltaRounded = recentDragDelta.roundToInt()
                    val deltaColor = if (dragDeltaRounded >= 0) studio.emerald else studio.amber
                    Surface(
                        color = if (dragDeltaRounded >= 0) studio.emeraldContainer else studio.amberContainer,
                        shape = MaterialTheme.shapes.extraSmall,
                    ) {
                        Text(
                            text = "${formatSignedDelta(recentDragDelta)} Elo",
                            style = MonoTabularStyle.copy(
                                fontSize = MaterialTheme.typography.labelSmall.fontSize,
                                fontWeight = FontWeight.Bold,
                            ),
                            color = deltaColor,
                            modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp),
                        )
                    }
                } else if (showEffective) {
                    val subLabel = if (dynamicDeltaRounded > 0) {
                        "Elo ${formatElo(entity.elo)} · ${formatSignedDelta(breakdown.netDynamicDelta)}"
                    } else {
                        "Elo ${formatElo(entity.elo)}"
                    }
                    Text(
                        text = subLabel,
                        style = MonoTabularStyle.copy(
                            fontSize = MaterialTheme.typography.labelSmall.fontSize,
                            fontWeight = FontWeight.Medium,
                        ),
                        color = if (dynamicDeltaRounded > 0) studio.emerald else studio.muted,
                    )
                } else if (deltaRounded != 0) {
                    Text(
                        text = formatSignedDelta(entity.modifierDelta),
                        style = MonoTabularStyle.copy(
                            fontSize = MaterialTheme.typography.labelSmall.fontSize,
                            fontWeight = FontWeight.SemiBold,
                        ),
                        color = if (deltaRounded > 0) studio.emerald else studio.amber,
                    )
                }
            }
        }
    }
}
