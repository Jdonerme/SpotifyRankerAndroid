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
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Undo
import androidx.compose.material.icons.outlined.CompareArrows
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.LockOpen
import androidx.compose.material.icons.outlined.MyLocation
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.DragIndicator
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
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
import com.example.domain.formatCappedPlayCount
import com.example.domain.formatCappedPlaysLabel
import com.example.ui.components.AlbumArtworkThumbnail
import com.example.ui.components.StudioCard
import com.example.ui.components.formatElo
import com.example.ui.components.formatSignedDelta
import com.example.ui.theme.LocalStudioColors
import com.example.ui.theme.MonoTabularStyle
import kotlin.math.roundToInt

/**
 * Shared drag-to-reorder controller used by Songs, Albums, and Artists leaderboards.
 *
 * Uses continuous viewport pointer tracking + quadratic velocity-scaled edge auto-scrolling
 * so dragging an item far upward above the current page (e.g., all the way to #1) stays smooth
 * and never stalls when passing viewport boundaries.
 */
@Stable
class LeaderboardDragController<T>(
    val lazyListState: LazyListState,
    private val keyOf: (T) -> String,
    private val onCommit: (snapshot: List<T>, fromIndex: Int, toIndex: Int) -> Unit,
) {
    var draggingKey by mutableStateOf<String?>(null)
        private set

    var dragOffsetY by mutableFloatStateOf(0f)
        private set

    var autoScrollSpeedPx by mutableFloatStateOf(0f)
        private set

    private var initialSnapshot: List<T> = emptyList()
    private var workingRows by mutableStateOf<List<T>?>(null)
    private var startIndex by mutableIntStateOf(-1)
    private var currentIndex by mutableIntStateOf(-1)
    private var pointerViewportY by mutableFloatStateOf(Float.NaN)
    private var draggedItemSizePx by mutableFloatStateOf(0f)

    val isDragging: Boolean
        get() = draggingKey != null

    fun activeRows(sourceRows: List<T>): List<T> =
        if (draggingKey != null) workingRows ?: sourceRows else sourceRows

    fun startDrag(
        itemKey: String,
        sourceRows: List<T>,
    ) {
        val idx = sourceRows.indexOfFirst { keyOf(it) == itemKey }
        if (idx < 0 || sourceRows.size < 2) return
        initialSnapshot = sourceRows
        workingRows = sourceRows.toList()
        startIndex = idx
        currentIndex = idx
        dragOffsetY = 0f
        autoScrollSpeedPx = 0f
        val info = lazyListState.layoutInfo.visibleItemsInfo.firstOrNull { it.key == itemKey }
        if (info != null) {
            pointerViewportY = info.offset + info.size / 2f
            draggedItemSizePx = info.size.toFloat()
        } else {
            pointerViewportY = Float.NaN
            draggedItemSizePx = 0f
        }
        draggingKey = itemKey
    }

    fun onDragDelta(deltaY: Float, edgeZonePx: Float) {
        if (draggingKey == null) return
        dragOffsetY += deltaY
        val layoutInfo = lazyListState.layoutInfo
        val viewportStart = layoutInfo.viewportStartOffset.toFloat()
        val viewportEnd = layoutInfo.viewportEndOffset.toFloat()
        if (!pointerViewportY.isNaN()) {
            pointerViewportY = (pointerViewportY + deltaY).coerceIn(viewportStart, viewportEnd)
        } else {
            val info = layoutInfo.visibleItemsInfo.firstOrNull { it.key == draggingKey }
            if (info != null) {
                draggedItemSizePx = info.size.toFloat()
                pointerViewportY = (info.offset + info.size / 2f + dragOffsetY).coerceIn(viewportStart, viewportEnd)
            }
        }
        updateAutoScrollVelocity(edgeZonePx)
        checkSwaps()
    }

    suspend fun performAutoScrollStep(edgeZonePx: Float): Boolean {
        if (draggingKey == null) return false
        updateAutoScrollVelocity(edgeZonePx)
        val speed = autoScrollSpeedPx
        if (speed == 0f) return false

        val consumed = lazyListState.scrollBy(speed)
        if (consumed != 0f) {
            // Keep the dragged row visually glued to the user's finger as the list scrolls beneath it
            dragOffsetY += consumed
            checkSwaps()
            return true
        }
        // Even at the very top/bottom scroll limit, check if remaining swaps can complete
        checkSwaps()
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
        draggingKey = null
        workingRows = null
        initialSnapshot = emptyList()
        startIndex = -1
        currentIndex = -1
        dragOffsetY = 0f
        autoScrollSpeedPx = 0f
        pointerViewportY = Float.NaN
        draggedItemSizePx = 0f
    }

    private fun updateAutoScrollVelocity(edgeZonePx: Float) {
        val layoutInfo = lazyListState.layoutInfo
        val viewportStart = layoutInfo.viewportStartOffset.toFloat()
        val viewportEnd = layoutInfo.viewportEndOffset.toFloat()
        val safeEdge = edgeZonePx.coerceAtLeast(1f)

        val draggedInfo = layoutInfo.visibleItemsInfo.firstOrNull { it.key == draggingKey }
        if (draggedInfo != null && draggedItemSizePx <= 0f) {
            draggedItemSizePx = draggedInfo.size.toFloat()
        }

        val halfHeight = (draggedItemSizePx / 2f).coerceAtLeast(0f)
        val centerY = when {
            !pointerViewportY.isNaN() -> pointerViewportY
            draggedInfo != null -> draggedInfo.offset + draggedInfo.size / 2f + dragOffsetY
            else -> {
                autoScrollSpeedPx = 0f
                return
            }
        }

        val topEdgeY = centerY - halfHeight * 0.45f
        val bottomEdgeY = centerY + halfHeight * 0.45f

        autoScrollSpeedPx = when {
            topEdgeY < viewportStart + safeEdge -> {
                val penetration = ((viewportStart + safeEdge) - topEdgeY) / safeEdge
                val norm = penetration.coerceIn(0f, 1.35f)
                -(MIN_SCROLL_SPEED_PX + (norm * norm) * MAX_SCROLL_BOOST_PX)
            }
            bottomEdgeY > viewportEnd - safeEdge -> {
                val penetration = (bottomEdgeY - (viewportEnd - safeEdge)) / safeEdge
                val norm = penetration.coerceIn(0f, 1.35f)
                MIN_SCROLL_SPEED_PX + (norm * norm) * MAX_SCROLL_BOOST_PX
            }
            else -> 0f
        }
    }

    private fun checkSwaps() {
        val activeKey = draggingKey ?: return
        val rows = workingRows ?: return
        var idx = currentIndex
        if (idx !in rows.indices) return

        val visible = lazyListState.layoutInfo.visibleItemsInfo
        val draggedInfo = visible.firstOrNull { it.key == activeKey }
        val draggedCenter = if (draggedInfo != null) {
            draggedInfo.offset + draggedInfo.size / 2f + dragOffsetY
        } else if (!pointerViewportY.isNaN()) {
            pointerViewportY
        } else {
            return
        }

        var swapped = 0
        while (swapped < MAX_SWAPS_PER_FRAME) {
            val currentList = workingRows ?: break
            var didSwap = false

            // Upward swap
            if (idx > 0) {
                val prevKey = keyOf(currentList[idx - 1])
                val prevInfo = visible.firstOrNull { it.key == prevKey }
                if (prevInfo != null) {
                    val prevCenter = prevInfo.offset + prevInfo.size / 2f
                    if (draggedCenter < prevCenter) {
                        val deltaOffset = if (draggedInfo != null) {
                            (draggedInfo.offset - prevInfo.offset).toFloat()
                        } else {
                            prevInfo.size.toFloat()
                        }
                        swapWorking(idx, idx - 1)
                        idx -= 1
                        currentIndex = idx
                        dragOffsetY += deltaOffset
                        didSwap = true
                    }
                } else if (draggedInfo == null && autoScrollSpeedPx < 0f) {
                    // Item temporarily above visible window during fast upward auto-scroll: step up smoothly
                    swapWorking(idx, idx - 1)
                    idx -= 1
                    currentIndex = idx
                    dragOffsetY = 0f
                    didSwap = true
                }
            }

            // Downward swap
            if (!didSwap && idx < currentList.lastIndex) {
                val nextKey = keyOf(currentList[idx + 1])
                val nextInfo = visible.firstOrNull { it.key == nextKey }
                if (nextInfo != null) {
                    val nextCenter = nextInfo.offset + nextInfo.size / 2f
                    if (draggedCenter > nextCenter) {
                        val deltaOffset = if (draggedInfo != null) {
                            (nextInfo.offset - draggedInfo.offset).toFloat()
                        } else {
                            nextInfo.size.toFloat()
                        }
                        swapWorking(idx, idx + 1)
                        idx += 1
                        currentIndex = idx
                        dragOffsetY -= deltaOffset
                        didSwap = true
                    }
                } else if (draggedInfo == null && autoScrollSpeedPx > 0f) {
                    swapWorking(idx, idx + 1)
                    idx += 1
                    currentIndex = idx
                    dragOffsetY = 0f
                    didSwap = true
                }
            }

            if (!didSwap) break
            swapped += 1
            // After mutating workingRows, visible offsets will update on the next layout pass
            break
        }
    }

    private fun swapWorking(from: Int, to: Int) {
        val list = workingRows?.toMutableList() ?: return
        if (from !in list.indices || to !in list.indices) return
        val item = list.removeAt(from)
        list.add(to, item)
        workingRows = list
    }

    companion object {
        private const val MIN_SCROLL_SPEED_PX = 7f
        private const val MAX_SCROLL_BOOST_PX = 42f
        private const val MAX_SWAPS_PER_FRAME = 2
    }
}

@Composable
fun <T> rememberLeaderboardDragController(
    lazyListState: LazyListState,
    keyOf: (T) -> String,
    onCommit: (snapshot: List<T>, fromIndex: Int, toIndex: Int) -> Unit,
): LeaderboardDragController<T> {
    val latestKeyOf by rememberUpdatedState(keyOf)
    val latestOnCommit by rememberUpdatedState(onCommit)
    return remember(lazyListState) {
        LeaderboardDragController(
            lazyListState = lazyListState,
            keyOf = { latestKeyOf(it) },
            onCommit = { snap, from, to -> latestOnCommit(snap, from, to) },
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
    editHintText: String? = null,
    testTagPrefix: String = "leaderboard",
    pendingChangeCount: Int = 0,
    onSaveEdits: (() -> Unit)? = null,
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
            // Standardized View Only / Edit Order segmented toggle across Songs, Albums & Artists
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
                            .testTag("${testTagPrefix}_view_only_toggle"),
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
                            .testTag("${testTagPrefix}_edit_order_toggle"),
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

            if (isEditMode && pendingChangeCount > 0 && onSaveEdits != null) {
                Button(
                    onClick = onSaveEdits,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = studio.emerald,
                        contentColor = MaterialTheme.colorScheme.onPrimary,
                    ),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                    modifier = Modifier
                        .height(48.dp)
                        .testTag("${testTagPrefix}_save_edits_button"),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Check,
                        contentDescription = "Save pending rank changes",
                        modifier = Modifier.size(16.dp),
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    Text("Save ($pendingChangeCount)", style = MaterialTheme.typography.labelMedium)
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
                        .testTag("${testTagPrefix}_undo_drag_button"),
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
                    text = editHintText ?: when {
                        pendingChangeCount > 0 ->
                            "$pendingChangeCount unsaved ${if (pendingChangeCount == 1) "move" else "moves"} · Drag more songs, or tap Save / View Only to confirm."
                        isFiltered ->
                            "Edit Order active (Pure Elo) · Drag handles to reorder within filtered matches. Changes save when you confirm."
                        else ->
                            "Edit Order active (Pure Elo) · Drag handles to reorder. Changes are staged until you confirm Save."
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = studio.emerald,
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun DraggableRankingTrackRow(
    row: RankedTrackRow,
    sortMode: RankingsSortMode,
    isEditMode: Boolean,
    showSecondaryStats: Boolean,
    showTierBadge: Boolean,
    showLocateAction: Boolean,
    isDragging: Boolean,
    dragOffsetY: Float,
    isHighlighted: Boolean,
    recentDragDelta: Double?,
    canRankSong: Boolean = true,
    onRowClick: () -> Unit,
    onRankSongClick: () -> Unit = {},
    onLocateClick: () -> Unit,
    onDragStart: () -> Unit,
    onDragDelta: (Float) -> Unit,
    onDragEnd: () -> Unit,
    onDragCancel: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var menuExpanded by remember { mutableStateOf(false) }
    val studio = LocalStudioColors.current
    val haptic = LocalHapticFeedback.current
    val entity = row.entity
    val breakdown = row.scoreBreakdown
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
            isEditMode -> studio.borderStrong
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
        contentPadding = 0.dp,
        modifier = modifier
            .zIndex(if (isDragging) 12f else 0f)
            .graphicsLayer {
                translationY = if (isDragging) dragOffsetY else 0f
                scaleX = scale
                scaleY = scale
                shadowElevation = if (isDragging) 18f else 0f
            }
            .then(
                if (!isEditMode) {
                    Modifier.clickable(onClick = onRowClick)
                } else {
                    Modifier
                },
            )
            .testTag("ranking_track_row_${entity.trackId}"),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(
                    start = if (isEditMode) 2.dp else 10.dp,
                    end = if (!isEditMode) 2.dp else 10.dp,
                    top = 10.dp,
                    bottom = 10.dp,
                ),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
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
                            modifier = Modifier.size(20.dp),
                        )
                    }
                }

                Text(
                    text = "#${row.globalRank}",
                    style = MonoTabularStyle.copy(
                        fontSize = MaterialTheme.typography.labelMedium.fontSize,
                        fontWeight = FontWeight.Bold,
                    ),
                    color = if (row.globalRank <= 10 || isDragging) studio.emerald else MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = if (isEditMode) TextAlign.Start else TextAlign.End,
                    maxLines = 1,
                    modifier = Modifier.widthIn(min = 32.dp),
                )

                Spacer(modifier = Modifier.width(6.dp))

                AlbumArtworkThumbnail(
                    imageUrl = entity.albumArtUrl,
                    contentDescription = "${entity.title} artwork",
                    size = 40.dp,
                )

                Spacer(modifier = Modifier.width(8.dp))

                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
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
                    val showCompactTier = showTierBadge && !showSecondaryStats
                    val showCompactBaseElo = showEffective && !showSecondaryStats
                    if (showCompactTier || showCompactBaseElo) {
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            if (showCompactTier) {
                                Surface(
                                    color = studio.surfaceElevated,
                                    shape = MaterialTheme.shapes.extraSmall,
                                ) {
                                    Text(
                                        text = "Tier ${entity.currentTier}",
                                        style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Medium),
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp),
                                    )
                                }
                            }
                            if (showCompactBaseElo) {
                                Text(
                                    text = "Elo ${formatElo(entity.elo)}",
                                    style = MonoTabularStyle.copy(
                                        fontSize = MaterialTheme.typography.labelSmall.fontSize,
                                        fontWeight = FontWeight.Medium,
                                    ),
                                    color = studio.muted,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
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
                } else {
                    Spacer(modifier = Modifier.width(6.dp))
                }

                Column(
                    horizontalAlignment = Alignment.End,
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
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
                        maxLines = 1,
                    )
                    if (recentDragDelta != null) {
                        val dragDeltaRounded = recentDragDelta.roundToInt()
                        val deltaColor = if (dragDeltaRounded >= 0) studio.emerald else studio.amber
                        Surface(
                            color = if (dragDeltaRounded >= 0) studio.emeraldContainer else studio.amberContainer,
                            shape = MaterialTheme.shapes.extraSmall,
                        ) {
                            Text(
                                text = formatSignedDelta(recentDragDelta),
                                style = MonoTabularStyle.copy(
                                    fontSize = MaterialTheme.typography.labelSmall.fontSize,
                                    fontWeight = FontWeight.Bold,
                                ),
                                color = deltaColor,
                                maxLines = 1,
                                modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp),
                            )
                        }
                    } else if (showEffective && dynamicDeltaRounded > 0) {
                        Surface(
                            color = studio.emeraldContainer,
                            shape = MaterialTheme.shapes.extraSmall,
                        ) {
                            Text(
                                text = formatSignedDelta(breakdown.netDynamicDelta),
                                style = MonoTabularStyle.copy(
                                    fontSize = MaterialTheme.typography.labelSmall.fontSize,
                                    fontWeight = FontWeight.Bold,
                                ),
                                color = studio.emerald,
                                maxLines = 1,
                                modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp),
                            )
                        }
                    }
                }

                if (!isEditMode) {
                    Box {
                        IconButton(
                            onClick = { menuExpanded = true },
                            modifier = Modifier.testTag("track_row_menu_${entity.trackId}"),
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.MoreVert,
                                contentDescription = "More actions for ${entity.title}",
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(18.dp),
                            )
                        }
                        DropdownMenu(
                            expanded = menuExpanded,
                            onDismissRequest = { menuExpanded = false },
                            containerColor = studio.surfaceElevated,
                        ) {
                            DropdownMenuItem(
                                text = { Text("Rank This Song") },
                                leadingIcon = {
                                    Icon(
                                        imageVector = Icons.Outlined.CompareArrows,
                                        contentDescription = null,
                                        tint = studio.emerald,
                                    )
                                },
                                enabled = canRankSong,
                                onClick = {
                                    menuExpanded = false
                                    onRankSongClick()
                                },
                                modifier = Modifier.testTag("row_menu_rank_song_${entity.trackId}"),
                            )
                            DropdownMenuItem(
                                text = { Text("Song Details") },
                                leadingIcon = {
                                    Icon(
                                        imageVector = Icons.Outlined.Info,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                },
                                onClick = {
                                    menuExpanded = false
                                    onRowClick()
                                },
                            )
                            if (showLocateAction) {
                                DropdownMenuItem(
                                    text = { Text("Locate in Full List") },
                                    leadingIcon = {
                                        Icon(
                                            imageVector = Icons.Outlined.MyLocation,
                                            contentDescription = null,
                                            tint = studio.sky,
                                        )
                                    },
                                    onClick = {
                                        menuExpanded = false
                                        onLocateClick()
                                    },
                                )
                            }
                        }
                    }
                }
            }

            // Optional secondary metadata row — cleanly wrapped across full card width so RD/matches/plays never clip!
            if (showSecondaryStats) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(
                            start = if (isEditMode) 48.dp else 0.dp,
                            end = if (!isEditMode) 8.dp else 0.dp,
                        ),
                ) {
                    if (showEffective) {
                        SecondaryStatPill("Elo ${formatElo(entity.elo)}")
                    }
                    if (showTierBadge) {
                        SecondaryStatPill("Tier ${entity.currentTier}")
                    }
                    SecondaryStatPill("RD ${entity.ratingDeviation.roundToInt()}")
                    SecondaryStatPill("${entity.matchCount} ${if (entity.matchCount == 1) "match" else "matches"}")
                    val playsLabel = when {
                        showEffective && breakdown.isOverplayed ->
                            "${formatCappedPlaysLabel(breakdown.recentPlays, recent = true)} · shielded"
                        showEffective && breakdown.recentPlays > 0 ->
                            formatCappedPlaysLabel(breakdown.recentPlays, recent = true)
                        else ->
                            formatCappedPlaysLabel(entity.playCount)
                    }
                    SecondaryStatPill(playsLabel)
                }
            }
        }
    }
}

@Composable
fun SecondaryStatPill(
    text: String,
    modifier: Modifier = Modifier,
) {
    val studio = LocalStudioColors.current
    Surface(
        color = studio.surfaceElevated,
        shape = MaterialTheme.shapes.extraSmall,
        border = BorderStroke(1.dp, studio.border),
        modifier = modifier,
    ) {
        Text(
            text = text,
            style = MonoTabularStyle.copy(fontSize = MaterialTheme.typography.labelSmall.fontSize),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TrackDetailBottomSheet(
    row: RankedTrackRow,
    showTierBadge: Boolean,
    showLocateAction: Boolean,
    canRankSong: Boolean = true,
    recentBoostWindowDays: Int = 180,
    earFatigueWindowDays: Int = 60,
    recentForm: com.example.domain.TrackRecentForm? = null,
    onRankSongClick: () -> Unit = {},
    onLocateClick: () -> Unit,
    onDismiss: () -> Unit,
) {
    val studio = LocalStudioColors.current
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val entity = row.entity
    val breakdown = row.scoreBreakdown

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surface,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp)
                .padding(bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                AlbumArtworkThumbnail(
                    imageUrl = entity.albumArtUrl,
                    contentDescription = "${entity.title} artwork",
                    size = 56.dp,
                )
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = entity.title,
                        style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = entity.artist,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (showTierBadge) {
                        Spacer(modifier = Modifier.height(4.dp))
                        SecondaryStatPill("Rank #${row.globalRank} · Tier ${entity.currentTier}")
                    } else {
                        Spacer(modifier = Modifier.height(4.dp))
                        SecondaryStatPill("Rank #${row.globalRank}")
                    }
                }
            }

            HorizontalDivider(color = studio.border)

            // Primary stat grid
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                DetailMetricTile(
                    label = "Pure Elo",
                    value = formatElo(entity.elo),
                    accentColor = studio.emerald,
                    modifier = Modifier.weight(1f),
                )
                DetailMetricTile(
                    label = "Effective",
                    value = formatElo(breakdown.effectiveScore),
                    accentColor = studio.sky,
                    modifier = Modifier.weight(1f),
                )
                DetailMetricTile(
                    label = "RD",
                    value = entity.ratingDeviation.roundToInt().toString(),
                    accentColor = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.weight(1f),
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                DetailMetricTile(
                    label = "Matches",
                    value = "${entity.matchCount}",
                    accentColor = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.weight(1f),
                )
                DetailMetricTile(
                    label = "Total Plays",
                    value = formatCappedPlayCount(entity.playCount),
                    accentColor = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.weight(1f),
                )
                val cappedRecentPlays = formatCappedPlayCount(breakdown.recentPlays)
                DetailMetricTile(
                    label = "Boost (${recentBoostWindowDays}d)",
                    value = if (breakdown.momentumBoost > 0.5) {
                        "$cappedRecentPlays (+${breakdown.momentumBoost.roundToInt()})"
                    } else {
                        cappedRecentPlays
                    },
                    accentColor = if (breakdown.momentumBoost > 0.5) studio.sky else MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.weight(1f),
                )
            }

            if (breakdown.fatiguePlays > 0 || breakdown.isOverplayed) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    val fatigueLabel = formatCappedPlaysLabel(breakdown.fatiguePlays)
                    DetailMetricTile(
                        label = "Ear Fatigue (${earFatigueWindowDays}d)",
                        value = if (breakdown.isOverplayed) {
                            "$fatigueLabel · shield on"
                        } else {
                            "$fatigueLabel · fresh"
                        },
                        accentColor = if (breakdown.isOverplayed) studio.amber else MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.weight(1f),
                    )
                }
            }

            if (recentForm != null) {
                val formAccent = when (recentForm.status) {
                    com.example.domain.FormStatus.RISING -> studio.emerald
                    com.example.domain.FormStatus.COOLING -> studio.amber
                    com.example.domain.FormStatus.STEADY -> studio.sky
                    com.example.domain.FormStatus.BUILDING -> MaterialTheme.colorScheme.onSurfaceVariant
                }
                val driftRounded = recentForm.driftAdded.roundToInt()
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    DetailMetricTile(
                        label = "Recent Form (Last 10)",
                        value = recentForm.recordSummary,
                        accentColor = formAccent,
                        modifier = Modifier.weight(1f),
                    )
                    DetailMetricTile(
                        label = "Form Status",
                        value = if (driftRounded >= 1) {
                            "${recentForm.status.label} · RD ${recentForm.effectiveRd.roundToInt()} (+$driftRounded)"
                        } else {
                            recentForm.status.label
                        },
                        accentColor = formAccent,
                        modifier = Modifier
                            .weight(1f)
                            .testTag("detail_recent_form_status"),
                    )
                }
            }

            // Plain-English RD Legend / Tooltip box
            Surface(
                shape = MaterialTheme.shapes.small,
                color = studio.surfaceElevated,
                border = BorderStroke(1.dp, studio.border),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(
                    modifier = Modifier.padding(12.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.Top,
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Info,
                        contentDescription = "About RD",
                        tint = studio.sky,
                        modifier = Modifier.size(18.dp),
                    )
                    Text(
                        text = "What is RD? Rating Deviation measures rating uncertainty from 200 (newly seeded Tiers 2–4) or 120 (pre-calibrated Tier 1) down to 45 (high confidence). As you compare this song more, RD shrinks and its Elo stabilizes — and if a song sits idle for weeks or months, RD gently drifts back up so evolving tastes stay responsive.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            Button(
                onClick = {
                    onDismiss()
                    onRankSongClick()
                },
                enabled = canRankSong,
                colors = ButtonDefaults.buttonColors(
                    containerColor = studio.emerald,
                    contentColor = MaterialTheme.colorScheme.onPrimary,
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp)
                    .testTag("detail_rank_song_button"),
            ) {
                Icon(
                    imageVector = Icons.Outlined.CompareArrows,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                )
                Spacer(modifier = Modifier.width(6.dp))
                Text("Rank This Song (Binary Search)")
            }

            if (showLocateAction) {
                OutlinedButton(
                    onClick = {
                        onDismiss()
                        onLocateClick()
                    },
                    border = BorderStroke(1.dp, studio.sky.copy(alpha = 0.6f)),
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = studio.sky),
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp),
                ) {
                    Icon(
                        imageVector = Icons.Outlined.MyLocation,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("Locate in Full Leaderboard")
                }
            }
        }
    }
}

@Composable
fun DetailMetricTile(
    label: String,
    value: String,
    accentColor: androidx.compose.ui.graphics.Color,
    modifier: Modifier = Modifier,
) {
    val studio = LocalStudioColors.current
    Surface(
        shape = MaterialTheme.shapes.small,
        color = studio.surfaceElevated,
        border = BorderStroke(1.dp, studio.border),
        modifier = modifier,
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
            )
            Text(
                text = value,
                style = MonoTabularStyle.copy(
                    fontSize = MaterialTheme.typography.titleSmall.fontSize,
                    fontWeight = FontWeight.Bold,
                ),
                color = accentColor,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

data class LeaderboardSortOption<T>(
    val value: T,
    val label: String,
    val testTag: String,
)

@Composable
fun <T> LeaderboardSortModeRow(
    options: List<LeaderboardSortOption<T>>,
    selected: T,
    onSelect: (T) -> Unit,
    modifier: Modifier = Modifier,
) {
    val studio = LocalStudioColors.current
    Row(
        modifier = modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        for (option in options) {
            FilterChip(
                selected = selected == option.value,
                onClick = { onSelect(option.value) },
                label = {
                    Text(
                        text = option.label,
                        style = MaterialTheme.typography.labelMedium,
                    )
                },
                colors = FilterChipDefaults.filterChipColors(
                    selectedContainerColor = studio.skyContainer,
                    selectedLabelColor = studio.sky,
                ),
                modifier = Modifier.testTag(option.testTag),
            )
        }
    }
}

